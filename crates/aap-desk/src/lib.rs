//! Desktop test server library (`rustauto-desk`) playing the Android Auto
//! phone side over TCP so Google's Desktop Head Unit (DHU) can connect directly.

pub mod args;
pub mod summary;

use std::collections::BTreeMap;
use std::fs;
use std::io;
use std::net::{SocketAddr, TcpListener};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use aap_core::control::{self, CONTROL_CHANNEL_ID, ControlMessage, VersionStatus, msg_id};
use aap_core::error::{TlsError, TransportError};
use aap_core::framing;
use aap_core::runner::{SessionObserver, run_session_with_observer};
use aap_core::session::{
    CloseCause, HeadUnitInfo, Session, SessionConfig, SessionEvent, SessionState,
};
use aap_core::tls::ClientHelloInfo;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_core::transport::{SharedTls, Transport, TransportConfig, new_shared_tls};
use aap_core::writer::OutgoingMessage;
use thiserror::Error;

use crate::args::{DeskArgs, IdentityPaths};
use crate::summary::{
    SessionSummary, format_auth_status, format_channel_open_status, format_channel_type,
    format_close_cause, format_iana_list, format_video_config,
};

/// Non-blocking accept poll interval so Ctrl+C / stop flags interrupt promptly.
const ACCEPT_POLL_INTERVAL: Duration = Duration::from_millis(25);

/// Local shutdown timeout used by `rustauto-desk` so Ctrl+C always finishes
/// within 3 seconds even if the peer ignores `SHUTDOWN_REQUEST`.
const DESK_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(2);

/// Errors returned by the `aap-desk` library.
#[derive(Debug, Error)]
pub enum DeskError {
    /// Failed to read a certificate or private key file from disk.
    #[error("failed to read {kind} file '{}': {source}", path.display())]
    ReadFile {
        /// File role (`"certificate"` or `"private key"`).
        kind: &'static str,
        /// Path that could not be read.
        path: PathBuf,
        /// Underlying I/O error.
        #[source]
        source: io::Error,
    },

    /// Failed to import a certificate/key pair into a [`PhoneIdentity`].
    #[error("failed to import identity #{index} (cert '{}', key '{}'): {source}", cert.display(), key.display())]
    ImportIdentity {
        /// Zero-based identity index.
        index: usize,
        /// Certificate path.
        cert: PathBuf,
        /// Private key path.
        key: PathBuf,
        /// Underlying TLS import error.
        #[source]
        source: TlsError,
    },

    /// Underlying TLS backend error.
    #[error(transparent)]
    Tls(#[from] TlsError),

    /// Failed to bind or accept on the TCP listener.
    #[error("TCP listener error on {addr}: {source}")]
    Listener {
        /// Listen address.
        addr: SocketAddr,
        /// Underlying I/O error.
        #[source]
        source: io::Error,
    },

    /// Underlying I/O error on an accepted socket or listener configuration.
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),

    /// Failed to spawn the TCP transport.
    #[error(transparent)]
    Transport(#[from] TransportError),
}

/// Runtime configuration for [`run_desk_listener`].
#[derive(Debug, Clone)]
pub struct DeskConfig {
    /// Device name sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_name: String,
    /// Device brand sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_brand: String,
    /// Log a header line for every received AAP message.
    pub verbose: bool,
    /// Exit after the first session instead of looping.
    pub once: bool,
    /// Optional cap on the total number of sessions (used by tests).
    pub max_sessions: Option<usize>,
    /// Keepalive ping interval passed to [`SessionConfig`].
    pub ping_interval: Duration,
    /// Keepalive ping timeout passed to [`SessionConfig`].
    pub ping_timeout: Duration,
    /// Local shutdown timeout passed to [`SessionConfig`].
    pub shutdown_timeout: Duration,
}

impl DeskConfig {
    /// Builds a [`DeskConfig`] from parsed CLI [`DeskArgs`].
    #[must_use]
    pub fn from_args(args: &DeskArgs) -> Self {
        let defaults = SessionConfig::default();
        Self {
            device_name: args.device_name.clone(),
            device_brand: args.device_brand.clone(),
            verbose: args.verbose,
            once: args.once,
            max_sessions: None,
            ping_interval: defaults.ping_interval,
            ping_timeout: defaults.ping_timeout,
            shutdown_timeout: DESK_SHUTDOWN_TIMEOUT,
        }
    }
}

/// Loads every `(cert, key)` pair with [`PhoneIdentity::from_pem`], logging
/// each identity's label, X.509 version, subject, and validity window.
///
/// Expired or not-yet-valid certificates produce a warning and are still
/// accepted.
pub fn load_identities(paths: &[IdentityPaths]) -> Result<Vec<PhoneIdentity>, DeskError> {
    let mut identities = Vec::with_capacity(paths.len());
    let now_unix = now_unix_secs();

    for (index, pair) in paths.iter().enumerate() {
        let cert_pem = fs::read(&pair.cert).map_err(|source| DeskError::ReadFile {
            kind: "certificate",
            path: pair.cert.clone(),
            source,
        })?;
        let key_pem = fs::read(&pair.key).map_err(|source| DeskError::ReadFile {
            kind: "private key",
            path: pair.key.clone(),
            source,
        })?;

        let label = pair
            .cert
            .file_name()
            .and_then(|s| s.to_str())
            .map_or_else(|| pair.cert.display().to_string(), str::to_owned);

        let identity = PhoneIdentity::from_pem(&cert_pem, &key_pem, label).map_err(|source| {
            DeskError::ImportIdentity {
                index,
                cert: pair.cert.clone(),
                key: pair.key.clone(),
                source,
            }
        })?;

        log_loaded_identity(index, &identity, now_unix);
        identities.push(identity);
    }

    Ok(identities)
}

/// Logs one loaded [`PhoneIdentity`]'s metadata and warns if it is expired or
/// not yet valid.
pub fn log_loaded_identity(index: usize, identity: &PhoneIdentity, now_unix: Option<i64>) {
    let info = identity.cert_info();
    tracing::info!(
        identity_index = index,
        label = %identity.label(),
        x509_version = info.version,
        chain_len = identity.chain_len(),
        subject = %info.subject,
        not_before = %info.validity.not_before_display,
        not_after = %info.validity.not_after_display,
        "loaded phone identity #{index}: '{}' (X.509 v{}, subject={}, valid {} .. {})",
        identity.label(),
        info.version,
        info.subject,
        info.validity.not_before_display,
        info.validity.not_after_display,
    );

    if let Some(now) = now_unix {
        if now > info.validity.not_after {
            tracing::warn!(
                identity_index = index,
                label = %identity.label(),
                not_after = %info.validity.not_after_display,
                "identity #{index} ('{}') is EXPIRED (not_after={}); continuing anyway",
                identity.label(),
                info.validity.not_after_display
            );
        } else if now < info.validity.not_before {
            tracing::warn!(
                identity_index = index,
                label = %identity.label(),
                not_before = %info.validity.not_before_display,
                "identity #{index} ('{}') is NOT YET VALID (not_before={}); continuing anyway",
                identity.label(),
                info.validity.not_before_display
            );
        }
    }
}

/// Loads configured identities, binds the requested TCP listen address, and
/// runs the desk session loop until stopped (via `stop` or `--once`).
pub fn run_desk_server(
    args: &DeskArgs,
    stop: &AtomicBool,
) -> Result<Vec<SessionSummary>, DeskError> {
    let identities = load_identities(&args.identities)?;
    let backend = Arc::new(RustlsBackend::new(identities)?);
    let listener = TcpListener::bind(args.listen).map_err(|source| DeskError::Listener {
        addr: args.listen,
        source,
    })?;
    let config = DeskConfig::from_args(args);
    run_desk_listener(listener, backend, config, stop)
}

/// Runs the sequential TCP accept-and-session loop on an already-bound
/// [`TcpListener`].
///
/// Accepts one connection at a time, runs `Transport::spawn_tcp` + `Session` +
/// `run_session_with_observer`, logs all diagnostics live, and prints a
/// `SESSION SUMMARY` block after each session. If a session ends with
/// [`CloseCause::TlsAlert`] or [`CloseCause::AuthFailed`], the next connection
/// advances to the next identity index (wrapping around).
pub fn run_desk_listener(
    listener: TcpListener,
    backend: Arc<RustlsBackend>,
    config: DeskConfig,
    stop: &AtomicBool,
) -> Result<Vec<SessionSummary>, DeskError> {
    let listen_addr = listener.local_addr()?;
    listener.set_nonblocking(true)?;

    let identity_count = backend.identities().len();
    if identity_count == 0 {
        return Err(DeskError::Tls(TlsError::NoIdentities));
    }

    tracing::info!(
        listen = %listen_addr,
        identities = identity_count,
        device_name = %config.device_name,
        device_brand = %config.device_brand,
        verbose = config.verbose,
        once = config.once,
        "listening for Desktop Head Unit connections on {listen_addr}"
    );

    let mut identity_index = 0usize;
    let mut summaries = Vec::new();

    loop {
        if stop.load(Ordering::Acquire) {
            tracing::info!("shutdown requested; stopping accept loop");
            break;
        }
        if config
            .max_sessions
            .is_some_and(|limit| summaries.len() >= limit)
        {
            break;
        }

        let (stream, peer_addr) = match listener.accept() {
            Ok(accepted) => accepted,
            Err(err) if err.kind() == io::ErrorKind::WouldBlock => {
                thread::sleep(ACCEPT_POLL_INTERVAL);
                continue;
            }
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(DeskError::Io(err)),
        };

        // Accepted streams can inherit non-blocking mode from the listener on
        // BSD/macOS; Transport::spawn_tcp expects a blocking TcpStream.
        stream.set_nonblocking(false)?;

        let Some(identity) = backend.identities().get(identity_index) else {
            return Err(DeskError::Tls(TlsError::InvalidIdentityIndex {
                index: identity_index,
                count: identity_count,
            }));
        };
        let identity_label = identity.label().to_owned();
        let identity_x509_version = identity.cert_info().version;

        tracing::info!(
            peer = %peer_addr,
            identity_index,
            label = %identity_label,
            x509_version = identity_x509_version,
            "accepted connection from {peer_addr}; trying identity #{identity_index} ('{identity_label}', X.509 v{identity_x509_version})"
        );

        let tls = new_shared_tls();
        let (handle, transport_rx) =
            Transport::spawn_tcp(stream, Arc::clone(&tls), TransportConfig::default())?;

        let session_cfg = SessionConfig {
            device_name: config.device_name.clone(),
            device_brand: config.device_brand.clone(),
            identity_index,
            ping_interval: config.ping_interval,
            ping_timeout: config.ping_timeout,
            shutdown_timeout: config.shutdown_timeout,
        };
        let session = Session::new(
            session_cfg,
            Arc::clone(&backend) as Arc<dyn aap_core::tls::TlsBackend>,
            Arc::clone(&tls),
        );

        let (app_tx, app_rx) = mpsc::channel();
        let ready_flag = Arc::new(AtomicBool::new(false));
        let client_hello_logged = Arc::new(AtomicBool::new(false));
        let event_ready_flag = Arc::clone(&ready_flag);
        let event_ch_logged = Arc::clone(&client_hello_logged);
        let event_thread = thread::Builder::new()
            .name("desk-events".to_owned())
            .spawn(move || collect_session_events(app_rx, &event_ready_flag, &event_ch_logged))?;

        let mut observer = DeskObserver::new(tls, config.verbose, ready_flag, client_hello_logged);
        let cause = run_session_with_observer(
            handle,
            transport_rx,
            session,
            app_tx,
            Some(stop),
            &mut observer,
        );

        let event_report = event_thread.join().unwrap_or_default();

        let client_hello = event_report.client_hello.or(observer.client_hello);

        let summary = SessionSummary {
            peer_addr,
            identity_index,
            identity_label,
            identity_x509_version,
            reached_ready: event_report.reached_ready,
            version_request: observer.version_request,
            version_response: observer.version_response,
            client_hello,
            auth_complete_status: observer.auth_complete_status,
            head_unit: event_report.head_unit,
            channel_open_responses: observer.channel_open_responses,
            hu_ping_timestamps: observer.hu_ping_timestamps,
            our_ping_rtts: observer.our_ping_rtts,
            close_cause: cause.clone(),
        };

        tracing::info!(
            peer = %peer_addr,
            cause = %format_close_cause(&cause),
            "session ended: {}",
            format_close_cause(&cause)
        );
        println!("\n{}\n", summary.render());

        let should_rotate = matches!(
            cause,
            CloseCause::TlsAlert { .. } | CloseCause::AuthFailed { .. }
        );
        if should_rotate {
            let next_index = (identity_index + 1) % identity_count;
            let next_label = backend
                .identities()
                .get(next_index)
                .map_or("<unknown>", PhoneIdentity::label);
            tracing::warn!(
                previous_identity = identity_index,
                next_identity = next_index,
                next_label = %next_label,
                "TLS alert or AUTH_COMPLETE failure; next connection will use identity #{next_index} ('{next_label}')"
            );
            identity_index = next_index;
        }

        summaries.push(summary);

        if config.once || stop.load(Ordering::Acquire) {
            break;
        }
    }

    Ok(summaries)
}

#[derive(Default)]
struct EventReport {
    reached_ready: bool,
    client_hello: Option<ClientHelloInfo>,
    head_unit: Option<HeadUnitInfo>,
}

fn collect_session_events(
    app_rx: mpsc::Receiver<SessionEvent>,
    ready_flag: &AtomicBool,
    client_hello_logged: &AtomicBool,
) -> EventReport {
    let mut report = EventReport::default();

    for event in app_rx {
        match event {
            SessionEvent::StateChanged(state) => {
                tracing::info!(state = %state, "session state -> {state}");
                if state == SessionState::Ready {
                    report.reached_ready = true;
                    ready_flag.store(true, Ordering::Release);
                }
            }
            SessionEvent::ClientHello(info) => {
                if !client_hello_logged.swap(true, Ordering::AcqRel) {
                    log_client_hello(&info);
                }
                report.client_hello = Some(info);
            }
            SessionEvent::HeadUnit(info) => {
                log_head_unit_info(&info);
                report.head_unit = Some(info);
            }
            SessionEvent::ChannelOpened { channel } => {
                tracing::info!(channel, "channel {channel} opened (OK)");
            }
            SessionEvent::ChannelFailed { channel } => {
                tracing::warn!(channel, "channel {channel} failed to open");
            }
            SessionEvent::Closed(cause) => {
                tracing::debug!(cause = %format_close_cause(&cause), "received SessionEvent::Closed");
            }
        }
    }

    report
}

struct DeskObserver {
    tls: SharedTls,
    verbose: bool,
    reached_ready: Arc<AtomicBool>,
    client_hello_logged: Arc<AtomicBool>,
    version_request: Option<(u16, u16)>,
    version_response: Option<(u16, u16, VersionStatus)>,
    client_hello: Option<ClientHelloInfo>,
    auth_complete_status: Option<i32>,
    channel_open_responses: Vec<(u8, i32)>,
    hu_ping_timestamps: Vec<i64>,
    pending_phone_pings: BTreeMap<i64, Instant>,
    our_ping_rtts: Vec<(i64, Duration)>,
}

impl DeskObserver {
    fn new(
        tls: SharedTls,
        verbose: bool,
        reached_ready: Arc<AtomicBool>,
        client_hello_logged: Arc<AtomicBool>,
    ) -> Self {
        Self {
            tls,
            verbose,
            reached_ready,
            client_hello_logged,
            version_request: None,
            version_response: None,
            client_hello: None,
            auth_complete_status: None,
            channel_open_responses: Vec::new(),
            hu_ping_timestamps: Vec::new(),
            pending_phone_pings: BTreeMap::new(),
            our_ping_rtts: Vec::new(),
        }
    }

    fn capture_client_hello_from_tls(&mut self) {
        if self.client_hello.is_some() {
            return;
        }
        if let Ok(guard) = self.tls.lock() {
            if let Some(info) = guard.as_ref().and_then(|s| s.client_hello()) {
                if !self.client_hello_logged.swap(true, Ordering::AcqRel) {
                    log_client_hello(&info);
                }
                self.client_hello = Some(info);
            }
        }
    }
}

impl SessionObserver for DeskObserver {
    fn on_incoming(&mut self, msg: &framing::Message, now: Instant) {
        let raw_id = peek_msg_id(&msg.payload);
        if self.verbose {
            let id_display = match raw_id {
                Some(id) => format!("0x{id:04x}"),
                None => "<short>".to_owned(),
            };
            tracing::info!(
                channel = msg.channel,
                control = msg.flags.control,
                encrypted = msg.flags.encrypted,
                msg_id = %id_display,
                payload_len = msg.payload.len(),
                "RX ch={} flags=(control={}, encrypted={}) id={} len={}",
                msg.channel,
                msg.flags.control,
                msg.flags.encrypted,
                id_display,
                msg.payload.len()
            );
        }

        if msg.channel == CONTROL_CHANNEL_ID {
            let Ok(decoded) = control::decode(&msg.payload) else {
                return;
            };
            match decoded {
                ControlMessage::VersionRequest { major, minor } => {
                    self.version_request = Some((major, minor));
                    tracing::info!(major, minor, "head unit VERSION_REQUEST: {major}.{minor}");
                }
                ControlMessage::AuthComplete(ind) => {
                    self.auth_complete_status = Some(ind.status);
                    let formatted = format_auth_status(ind.status);
                    if ind.status == 0 {
                        tracing::info!(status = ind.status, "AUTH_COMPLETE: {formatted}");
                    } else {
                        tracing::warn!(status = ind.status, "AUTH_COMPLETE: {formatted}");
                    }
                }
                ControlMessage::PingRequest(req) => {
                    self.hu_ping_timestamps.push(req.timestamp);
                    tracing::info!(
                        timestamp = req.timestamp,
                        "head unit PING_REQUEST: timestamp={}",
                        req.timestamp
                    );
                }
                ControlMessage::PingResponse(resp) => {
                    if let Some(sent_at) = self.pending_phone_pings.remove(&resp.timestamp) {
                        let rtt = now.saturating_duration_since(sent_at);
                        self.our_ping_rtts.push((resp.timestamp, rtt));
                        tracing::info!(
                            timestamp = resp.timestamp,
                            rtt_ms = format_args!("{:.2}", rtt.as_secs_f64() * 1000.0),
                            "our PING_RESPONSE: timestamp={} rtt={:.2}ms",
                            resp.timestamp,
                            rtt.as_secs_f64() * 1000.0
                        );
                    } else {
                        tracing::info!(
                            timestamp = resp.timestamp,
                            "PING_RESPONSE: timestamp={} (no matching pending ping)",
                            resp.timestamp
                        );
                    }
                }
                _ => {}
            }
        } else if (msg.flags.control || !self.reached_ready.load(Ordering::Acquire))
            && raw_id == Some(msg_id::CHANNEL_OPEN_RESPONSE)
        {
            if let Ok(ControlMessage::ChannelOpenResponse(resp)) = control::decode(&msg.payload) {
                self.channel_open_responses.push((msg.channel, resp.status));
                tracing::info!(
                    channel = msg.channel,
                    status = resp.status,
                    "CHANNEL_OPEN_RESPONSE ch {}: {}",
                    msg.channel,
                    format_channel_open_status(resp.status)
                );
            }
        }
    }

    fn on_outgoing(&mut self, msg: &OutgoingMessage, now: Instant) {
        if msg.channel != CONTROL_CHANNEL_ID {
            return;
        }
        let Ok(decoded) = control::decode(&msg.payload) else {
            return;
        };
        match decoded {
            ControlMessage::VersionResponse {
                major,
                minor,
                status,
            } => {
                self.version_response = Some((major, minor, status));
                tracing::info!(
                    major,
                    minor,
                    status = ?status,
                    status_hex = format_args!("0x{:04x}", status.to_wire()),
                    "phone VERSION_RESPONSE: {major}.{minor} ({status:?}, 0x{:04x})",
                    status.to_wire()
                );
            }
            ControlMessage::SslHandshake(_) => {
                // Capture ClientHello metadata as soon as the server produces its
                // handshake flight, so it is preserved even if the peer replies
                // with a fatal TLS alert on the next message.
                self.capture_client_hello_from_tls();
            }
            ControlMessage::PingRequest(req) => {
                self.pending_phone_pings.insert(req.timestamp, now);
                tracing::debug!(
                    timestamp = req.timestamp,
                    "phone PING_REQUEST sent: timestamp={}",
                    req.timestamp
                );
            }
            _ => {}
        }
    }
}

fn log_client_hello(info: &ClientHelloInfo) {
    tracing::info!(
        server_name = info.server_name.as_deref().unwrap_or("<none>"),
        cipher_suites = %format_iana_list(&info.cipher_suites),
        signature_schemes = %format_iana_list(&info.signature_schemes),
        "ClientHello: server_name={}, cipher_suites=[{}], signature_schemes=[{}]",
        info.server_name.as_deref().unwrap_or("<none>"),
        format_iana_list(&info.cipher_suites),
        format_iana_list(&info.signature_schemes),
    );
}

fn log_head_unit_info(info: &HeadUnitInfo) {
    tracing::info!(
        name = %info.name,
        manufacturer = %info.manufacturer,
        model = %info.model,
        car_model = %info.car_model,
        car_year = %info.car_year,
        car_serial = %info.car_serial,
        left_hand_drive = info.left_hand_drive,
        sw_build = %info.sw_build,
        sw_version = %info.sw_version,
        channels = info.channels.len(),
        "HeadUnitInfo: name={:?}, manufacturer={:?}, model={:?}, car_model={:?}, car_year={:?}, lhd={}, sw={}/{}",
        info.name,
        info.manufacturer,
        info.model,
        info.car_model,
        info.car_year,
        info.left_hand_drive,
        info.sw_version,
        info.sw_build,
    );

    for ch in &info.channels {
        tracing::info!(
            channel = ch.id,
            kind = %format_channel_type(&ch.kind),
            "  channel {}: {}",
            ch.id,
            format_channel_type(&ch.kind)
        );
        for (idx, vc) in ch.video_configs.iter().enumerate() {
            tracing::info!(
                channel = ch.id,
                config_index = idx,
                "    video_config[{idx}]: {}",
                format_video_config(vc)
            );
        }
    }
}

fn peek_msg_id(payload: &[u8]) -> Option<u16> {
    let [hi, lo, ..] = payload else {
        return None;
    };
    Some(u16::from_be_bytes([*hi, *lo]))
}

fn now_unix_secs() -> Option<i64> {
    match SystemTime::now().duration_since(UNIX_EPOCH) {
        Ok(dur) => i64::try_from(dur.as_secs()).ok(),
        Err(err) => i64::try_from(err.duration().as_secs())
            .ok()
            .and_then(i64::checked_neg),
    }
}
