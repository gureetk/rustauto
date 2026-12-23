//! Plain-Rust session host driving `aap-core` for the Android shell.
//!
//! All real session logic lives here so it can be exercised and tested on the
//! host without a JVM. The JNI module in [`crate`] is only a thin FFI adapter
//! over [`IdentityStore`], [`SessionHost`], and [`HostEvents`].

use std::fmt;
use std::io;
use std::net::{SocketAddr, TcpListener};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, PoisonError, mpsc};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use aap_core::control::{self, CONTROL_CHANNEL_ID, ControlMessage};
use aap_core::error::{TlsError, TransportError};
use aap_core::framing;
pub use aap_core::input::{KeyPress, TouchAction, TouchInput, TouchPointer};
use aap_core::runner::{
    CommandSender, SessionObserver, command_channel, run_session_with_observer_and_commands,
};
use aap_core::session::{
    CloseCause, Session, SessionConfig, SessionEvent, SessionInput, SessionState, VideoFps,
    VideoResolution,
};
use aap_core::tls::TlsBackend;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
#[cfg(unix)]
pub use aap_core::transport::UsbLink;
use aap_core::transport::{CloseReason, Transport, TransportConfig, new_shared_tls};
use bytes::Bytes;
use thiserror::Error;

/// Poll interval for non-blocking `accept()` in TCP desk mode so [`SessionHost::stop`]
/// interrupts listening promptly.
const ACCEPT_POLL_INTERVAL: Duration = Duration::from_millis(25);

/// Local shutdown timeout matching `rustauto-desk` so stopping always finishes
/// promptly even if a peer ignores `SHUTDOWN_REQUEST`.
const HOST_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(2);

/// Default fallback video dimensions (480p) when a head unit advertises an
/// unrecognized [`VideoResolution`].
pub const DEFAULT_VIDEO_DIMENSIONS: (u32, u32) = (800, 480);

/// Default fallback frame rate when a head unit advertises an unrecognized
/// [`VideoFps`].
pub const DEFAULT_VIDEO_FPS: u32 = 30;

/// Status code reported by head units (including Google's DHU) when rejecting
/// the phone certificate in `AUTH_COMPLETE`.
const AUTH_STATUS_CERT_REJECTED: i32 = -3;

/// Errors returned by [`IdentityStore`] and [`SessionHost`].
#[derive(Debug, Error)]
pub enum HostError {
    /// Attempted to start a session before any certificate/key pair was imported.
    #[error("no phone identity imported; import a certificate and private key first")]
    NoIdentities,

    /// Failed to parse or validate an imported PEM certificate/key pair.
    #[error("failed to import identity '{label}': {source}")]
    ImportIdentity {
        /// Human-readable identity label.
        label: String,
        /// Underlying TLS import/validation failure.
        #[source]
        source: TlsError,
    },

    /// Underlying TLS backend configuration error.
    #[error(transparent)]
    Tls(#[from] TlsError),

    /// Failed to bind the localhost TCP listener for desk mode.
    #[error("failed to bind TCP listener on {addr}: {source}")]
    Bind {
        /// Listen address that could not be bound.
        addr: SocketAddr,
        /// Underlying OS I/O error.
        #[source]
        source: io::Error,
    },

    /// Failed to start the blocking transport threads.
    #[error("failed to start transport: {0}")]
    Transport(#[from] TransportError),

    /// Underlying OS I/O or thread-spawn error.
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),

    /// Attempted to submit video after the session closed (or before a TCP peer connected).
    #[error("session is closed")]
    SessionClosed,
}

/// Maps a [`VideoResolution`] to `(width, height)` in pixels without panicking.
///
/// Known resolutions, landscape and portrait, come from
/// [`VideoResolution::dimensions`]. Unknown wire values log a warning and
/// fall back to [`DEFAULT_VIDEO_DIMENSIONS`] (`800x480`).
#[must_use]
pub fn resolution_dimensions(resolution: VideoResolution) -> (u32, u32) {
    resolution.dimensions().unwrap_or_else(|| {
        tracing::warn!(
            raw_resolution = resolution.to_wire(),
            fallback_width = DEFAULT_VIDEO_DIMENSIONS.0,
            fallback_height = DEFAULT_VIDEO_DIMENSIONS.1,
            "unrecognized VideoResolution; falling back to default dimensions"
        );
        DEFAULT_VIDEO_DIMENSIONS
    })
}

/// Maps a [`VideoFps`] to a positive frames-per-second integer without panicking.
///
/// Unknown wire values log a warning and fall back to [`DEFAULT_VIDEO_FPS`] (`30`).
#[must_use]
pub fn resolve_fps(fps: VideoFps) -> u32 {
    match fps.as_u32() {
        Some(v) => v,
        None => {
            tracing::warn!(
                fps = ?fps,
                fallback_fps = DEFAULT_VIDEO_FPS,
                "unrecognized VideoFps; falling back to default fps"
            );
            DEFAULT_VIDEO_FPS
        }
    }
}

/// Imports and validates one phone certificate chain + private key from PEM bytes.
///
/// Validates X.509 v1/v3 structure and certificate/key public-key match via
/// [`PhoneIdentity::from_pem`]. Never logs private key contents.
pub fn import_identity_pem(
    cert_pem: &[u8],
    key_pem: &[u8],
    label: String,
) -> Result<PhoneIdentity, HostError> {
    let identity = PhoneIdentity::from_pem(cert_pem, key_pem, label.clone()).map_err(|source| {
        HostError::ImportIdentity {
            label: label.clone(),
            source,
        }
    })?;
    let info = identity.cert_info();
    tracing::info!(
        label = %identity.label(),
        x509_version = info.version,
        chain_len = identity.chain_len(),
        subject = %info.subject,
        not_before = %info.validity.not_before_display,
        not_after = %info.validity.not_after_display,
        "imported phone identity '{}'",
        identity.label()
    );
    Ok(identity)
}

/// In-memory collection of imported [`PhoneIdentity`] entries with rotation
/// support when a head unit rejects a certificate.
#[derive(Debug, Default)]
pub struct IdentityStore {
    identities: Vec<PhoneIdentity>,
    next_index: usize,
}

impl IdentityStore {
    /// Creates an empty [`IdentityStore`].
    #[must_use]
    pub const fn new() -> Self {
        Self {
            identities: Vec::new(),
            next_index: 0,
        }
    }

    /// Imports a certificate and key PEM pair and stores it under `label`.
    ///
    /// If an identity with the same `label` already exists, it is replaced in
    /// place so re-importing on app startup is idempotent; distinct labels are
    /// appended so multiple identities can be configured and rotated across
    /// reconnects.
    pub fn import_pem(
        &mut self,
        cert_pem: &[u8],
        key_pem: &[u8],
        label: String,
    ) -> Result<usize, HostError> {
        let identity = import_identity_pem(cert_pem, key_pem, label)?;
        if let Some(existing_idx) = self
            .identities
            .iter()
            .position(|existing| existing.label() == identity.label())
        {
            if let Some(slot) = self.identities.get_mut(existing_idx) {
                *slot = identity;
            }
            return Ok(existing_idx);
        }
        let idx = self.identities.len();
        self.identities.push(identity);
        Ok(idx)
    }

    /// Number of imported identities.
    #[must_use]
    pub fn len(&self) -> usize {
        self.identities.len()
    }

    /// Returns `true` if no identity has been imported yet.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.identities.is_empty()
    }

    /// Returns imported identities in order.
    #[must_use]
    pub fn identities(&self) -> &[PhoneIdentity] {
        &self.identities
    }

    /// When the leaf certificate imported as `label` expires, in seconds since
    /// the Unix epoch, or `None` if there's no such identity.
    #[must_use]
    pub fn not_after(&self, label: &str) -> Option<i64> {
        self.identities
            .iter()
            .find(|identity| identity.label() == label)
            .map(|identity| identity.cert_info().validity.not_after)
    }

    /// Clears all imported identities and resets the rotation cursor.
    pub fn clear(&mut self) {
        self.identities.clear();
        self.next_index = 0;
    }

    /// Snapshots the currently imported identities and next rotation index for
    /// starting a new session.
    pub fn snapshot_for_session(&self) -> Result<(Vec<PhoneIdentity>, usize), HostError> {
        if self.identities.is_empty() {
            return Err(HostError::NoIdentities);
        }
        let index = self.next_index % self.identities.len();
        Ok((self.identities.clone(), index))
    }

    /// Advances the rotation cursor after a head unit rejects `failed_index`
    /// with a TLS alert or `AUTH_COMPLETE` failure.
    pub fn rotate_after_auth_rejection(&mut self, failed_index: usize) {
        if self.identities.len() > 1 {
            let next = (failed_index.saturating_add(1)) % self.identities.len();
            self.next_index = next;
            let next_label = self
                .identities
                .get(next)
                .map_or("<unknown>", PhoneIdentity::label);
            tracing::warn!(
                previous_identity = failed_index,
                next_identity = next,
                next_label = %next_label,
                "certificate rejected by head unit; next session will try identity #{next} ('{next_label}')"
            );
        }
    }
}

/// The negotiated video stream, passed to [`HostEvents::on_video_started`].
///
/// `margin_width` and `margin_height` are the pixels of the stream the head
/// unit does not show (half on each side). Content should be laid out in the
/// inner `(width - margin_width) x (height - margin_height)` area. `dpi` is the
/// head unit's screen density; `0` means the head unit didn't say.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VideoStart {
    /// Stream width in pixels.
    pub width: u32,
    /// Stream height in pixels.
    pub height: u32,
    /// Frames per second.
    pub fps: u32,
    /// Most frames the head unit accepts without an ACK.
    pub max_unacked: u32,
    /// Horizontal pixels the head unit crops, in total.
    pub margin_width: u32,
    /// Vertical pixels the head unit crops, in total.
    pub margin_height: u32,
    /// Screen density in dots per inch.
    pub dpi: u32,
}

/// Application callbacks invoked sequentially on one dedicated event thread.
pub trait HostEvents: Send + 'static {
    /// Session transitioned to a new state (e.g. `"Ready"`, `"Closed"`).
    fn on_state_changed(&mut self, state: &str);
    /// Head unit completed service discovery. `touch_width` and
    /// `touch_height` are its touch screen's coordinate space, or 0 if it
    /// advertised no touch screen.
    fn on_head_unit_info(&mut self, name: &str, model: &str, touch_width: u32, touch_height: u32);
    /// Video focus was granted and `START_INDICATION` was sent.
    fn on_video_started(&mut self, video: &VideoStart);
    /// Producer must supply a keyframe (IDR), preceded by codec config if needed.
    fn on_keyframe_needed(&mut self);
    /// Video focus was lost; producer must stop submitting new frames.
    fn on_video_paused(&mut self);
    /// The head unit switched to its own screen, by itself or because of
    /// [`SessionHost::exit_to_native`]; `transient` if it says that's only
    /// for a moment. [`Self::on_video_started`] follows when it gives the
    /// screen back.
    fn on_native_screen(&mut self, _transient: bool) {}
    /// Available video credit window (`max_unacked - in_flight`) changed.
    fn on_video_window(&mut self, available: u32);
    /// A submitted video frame was rejected without closing the session.
    fn on_frame_rejected(&mut self, reason: &str);
    /// A touch on the head unit's screen, in its touch screen's coordinates.
    fn on_touch(&mut self, touch: &TouchInput);
    /// A bound hardware key ([`HostConfig::keycodes`]) went down or up.
    fn on_key(&mut self, _key: &KeyPress) {}
    /// The car switched between day (`false`) and night (`true`), or
    /// reported it for the first time.
    fn on_night_mode(&mut self, night: bool);
    /// Session ended permanently with a human-readable cause.
    fn on_closed(&mut self, cause: &str);
}

/// Runtime configuration for a [`SessionHost`] session.
#[derive(Debug, Clone)]
pub struct HostConfig {
    /// Device name sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_name: String,
    /// Device brand sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_brand: String,
    /// Zero-based index into the supplied identities to present during TLS.
    pub identity_index: usize,
    /// Zero-based index into the head unit's advertised `video_configs` sent in
    /// `START_INDICATION`.
    pub video_config_index: usize,
    /// Keepalive ping interval passed to [`SessionConfig`].
    pub ping_interval: Duration,
    /// Keepalive ping timeout passed to [`SessionConfig`].
    pub ping_timeout: Duration,
    /// Local shutdown timeout passed to [`SessionConfig`].
    pub shutdown_timeout: Duration,
    /// Hardware keys to bind, passed to [`SessionConfig`].
    pub keycodes: Vec<u32>,
}

impl Default for HostConfig {
    fn default() -> Self {
        let defaults = SessionConfig::default();
        Self {
            device_name: defaults.device_name,
            device_brand: defaults.device_brand,
            identity_index: 0,
            video_config_index: defaults.video_config_index,
            ping_interval: defaults.ping_interval,
            ping_timeout: defaults.ping_timeout,
            shutdown_timeout: HOST_SHUTDOWN_TIMEOUT,
            keycodes: defaults.keycodes,
        }
    }
}

impl HostConfig {
    fn to_session_config(&self) -> SessionConfig {
        SessionConfig {
            device_name: self.device_name.clone(),
            device_brand: self.device_brand.clone(),
            identity_index: self.identity_index,
            video_config_index: self.video_config_index,
            ping_interval: self.ping_interval,
            ping_timeout: self.ping_timeout,
            shutdown_timeout: self.shutdown_timeout,
            keycodes: self.keycodes.clone(),
        }
    }
}

/// Optional callback notified when a session closes due to TLS alert or
/// `AUTH_COMPLETE` failure so multi-identity callers can rotate.
pub type AuthRejectionHook = Box<dyn FnOnce(usize) + Send>;

/// Running AAP session host managing the session worker thread, dedicated event
/// dispatch thread, and cross-thread video frame submission channel.
///
/// # Threading
///
/// - [`SessionHost::submit_video`], [`SessionHost::submit_video_bytes`], and
///   [`SessionHost::stop`] are thread-safe (`Send + Sync`) and non-blocking.
/// - All [`HostEvents`] callbacks run sequentially on one dedicated
///   `"rustauto-events"` thread.
/// - Dropping a [`SessionHost`] signals graceful local shutdown without blocking
///   the caller thread (so Android callers never block the UI thread); tests and
///   blocking callers can call [`SessionHost::join`] to wait for full teardown.
pub struct SessionHost {
    stop: Arc<AtomicBool>,
    cmd_tx: Arc<Mutex<Option<CommandSender>>>,
    local_addr: Option<SocketAddr>,
    worker: Option<JoinHandle<()>>,
}

impl fmt::Debug for SessionHost {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("SessionHost")
            .field("stopped", &self.stop.load(Ordering::Acquire))
            .field("local_addr", &self.local_addr)
            .field("has_worker", &self.worker.is_some())
            .finish()
    }
}

impl SessionHost {
    /// Binds `127.0.0.1:port`, accepts one TCP head-unit connection, and runs
    /// an AAP session over [`Transport::spawn_tcp`].
    ///
    /// Pass `port == 0` in tests to bind an ephemeral localhost port and inspect
    /// it via [`Self::local_addr`].
    pub fn start_tcp<E: HostEvents>(
        port: u16,
        identities: Vec<PhoneIdentity>,
        config: HostConfig,
        events: E,
    ) -> Result<Self, HostError> {
        Self::start_tcp_with_hook(port, identities, config, events, None)
    }

    /// Same as [`Self::start_tcp`], with an optional [`AuthRejectionHook`] fired
    /// if the head unit rejects the presented certificate.
    pub fn start_tcp_with_hook<E: HostEvents>(
        port: u16,
        identities: Vec<PhoneIdentity>,
        config: HostConfig,
        events: E,
        on_auth_rejected: Option<AuthRejectionHook>,
    ) -> Result<Self, HostError> {
        let backend = build_backend(identities, config.identity_index)?;
        let bind_addr = SocketAddr::from(([127, 0, 0, 1], port));
        let listener = TcpListener::bind(bind_addr).map_err(|source| HostError::Bind {
            addr: bind_addr,
            source,
        })?;
        let local_addr = listener.local_addr()?;
        listener.set_nonblocking(true)?;

        let stop = Arc::new(AtomicBool::new(false));
        let cmd_slot: Arc<Mutex<Option<CommandSender>>> = Arc::new(Mutex::new(None));
        let (app_tx, app_rx) = mpsc::channel();
        let event_thread = spawn_event_thread(app_rx, events)?;

        let worker_stop = Arc::clone(&stop);
        let worker_cmd_slot = Arc::clone(&cmd_slot);
        let worker = thread::Builder::new()
            .name("rustauto-session".to_owned())
            .spawn(move || {
                run_tcp_worker(
                    listener,
                    local_addr,
                    backend,
                    config,
                    app_tx,
                    event_thread,
                    worker_stop,
                    worker_cmd_slot,
                    on_auth_rejected,
                );
            })?;

        Ok(Self {
            stop,
            cmd_tx: cmd_slot,
            local_addr: Some(local_addr),
            worker: Some(worker),
        })
    }

    /// Runs an AAP session on a USB accessory connection. The connection
    /// outlives it: once it's over, or while it's finishing, another session
    /// can be started on the same `link`. That one waits for the head unit to
    /// start over ([`UsbLink`]), and says so with state `"TlsHandshake"`.
    #[cfg(unix)]
    pub fn start_usb<E: HostEvents>(
        link: &UsbLink,
        identities: Vec<PhoneIdentity>,
        config: HostConfig,
        events: E,
    ) -> Result<Self, HostError> {
        Self::start_usb_with_hook(link, identities, config, events, None)
    }

    /// Same as [`Self::start_usb`], with an optional [`AuthRejectionHook`]
    /// fired if the head unit rejects the presented certificate.
    #[cfg(unix)]
    pub fn start_usb_with_hook<E: HostEvents>(
        link: &UsbLink,
        identities: Vec<PhoneIdentity>,
        config: HostConfig,
        events: E,
        on_auth_rejected: Option<AuthRejectionHook>,
    ) -> Result<Self, HostError> {
        let backend = build_backend(identities, config.identity_index)?;
        let tls = new_shared_tls();
        let (handle, transport_rx) =
            Transport::spawn_on_link(link, Arc::clone(&tls), TransportConfig::default())?;

        let stop = Arc::new(AtomicBool::new(false));
        let (cmd_tx, cmd_rx) = command_channel();
        let cmd_slot = Arc::new(Mutex::new(Some(cmd_tx)));
        let (app_tx, app_rx) = mpsc::channel();

        let event_thread = match spawn_event_thread(app_rx, events) {
            Ok(thread) => thread,
            Err(err) => {
                handle.shutdown();
                let _ = handle.join();
                return Err(err);
            }
        };

        let worker_stop = Arc::clone(&stop);
        let worker_cmd_slot = Arc::clone(&cmd_slot);
        let mut handle_guard = ShutdownOnDrop(Some(handle));
        let worker = thread::Builder::new()
            .name("rustauto-session".to_owned())
            .spawn(move || {
                let Some(handle) = handle_guard.0.take() else {
                    return;
                };
                run_active_session(
                    handle,
                    transport_rx,
                    tls,
                    backend,
                    config,
                    app_tx,
                    event_thread,
                    worker_stop,
                    worker_cmd_slot,
                    cmd_rx,
                    on_auth_rejected,
                );
            })
            .map_err(HostError::Io)?;

        Ok(Self {
            stop,
            cmd_tx: cmd_slot,
            local_addr: None,
            worker: Some(worker),
        })
    }

    /// Bound TCP listener address for sessions started with [`Self::start_tcp`].
    #[must_use]
    pub const fn local_addr(&self) -> Option<SocketAddr> {
        self.local_addr
    }

    /// Copies `data` once into [`Bytes`] and submits [`SessionInput::VideoFrame`]
    /// through the session's [`CommandSender`]. Never drops a frame on purpose.
    pub fn submit_video(
        &self,
        data: &[u8],
        timestamp_us: u64,
        codec_config: bool,
    ) -> Result<(), HostError> {
        self.submit_video_bytes(Bytes::copy_from_slice(data), timestamp_us, codec_config)
    }

    /// Submits already-owned [`Bytes`] as [`SessionInput::VideoFrame`] through
    /// the session's [`CommandSender`] with zero additional copies.
    pub fn submit_video_bytes(
        &self,
        data: Bytes,
        timestamp_us: u64,
        codec_config: bool,
    ) -> Result<(), HostError> {
        self.send(SessionInput::VideoFrame {
            data,
            timestamp_us,
            codec_config,
        })
    }

    /// Asks the head unit to show its own screen (the rail's exit button).
    /// Ignored unless video is streaming. Non-blocking.
    pub fn exit_to_native(&self) -> Result<(), HostError> {
        self.send(SessionInput::ExitToNative)
    }

    /// Asks the head unit to show rustauto again instead of its own screen.
    /// If it agrees, [`HostEvents::on_video_started`] follows. Ignored unless
    /// video is waiting for the screen. Non-blocking.
    pub fn return_from_native(&self) -> Result<(), HostError> {
        self.send(SessionInput::ReturnFromNative)
    }

    /// Gets the picture back on a stuck car screen (the Restart picture
    /// button): stops the video stream and starts it again, or asks for the
    /// screen like [`Self::return_from_native`] while the head unit is
    /// showing its own. The events of a restart are
    /// [`HostEvents::on_video_paused`], then [`HostEvents::on_video_started`]
    /// about half a second later. Non-blocking.
    pub fn restart_video(&self) -> Result<(), HostError> {
        self.send(SessionInput::RestartVideo)
    }

    /// Hands `input` to the session through its [`CommandSender`].
    fn send(&self, input: SessionInput) -> Result<(), HostError> {
        let sender = {
            let guard = self.cmd_tx.lock().unwrap_or_else(PoisonError::into_inner);
            guard.clone()
        };
        let Some(sender) = sender else {
            return Err(HostError::SessionClosed);
        };
        sender.send(input).map_err(|_| HostError::SessionClosed)
    }

    /// Requests a graceful local shutdown (identical to `rustauto-desk`'s
    /// `Ctrl+C` path). Non-blocking and idempotent.
    pub fn stop(&self) {
        self.stop.store(true, Ordering::Release);
        let sender = {
            let guard = self.cmd_tx.lock().unwrap_or_else(PoisonError::into_inner);
            guard.clone()
        };
        if let Some(sender) = sender {
            let _ = sender.send(SessionInput::Shutdown);
        }
    }

    /// Blocks until the session worker thread and event thread have finished.
    pub fn join(mut self) {
        if let Some(worker) = self.worker.take() {
            if worker.join().is_err() {
                tracing::warn!("rustauto session worker thread panicked");
            }
        }
    }
}

impl Drop for SessionHost {
    fn drop(&mut self) {
        // Signal graceful shutdown without blocking the dropping thread (e.g.
        // Android's main thread calling `nativeRelease`). The background worker
        // owns the transport/fd and finishes tearing down and closing it once.
        self.stop();
    }
}

#[cfg(unix)]
struct ShutdownOnDrop(Option<aap_core::transport::TransportHandle>);

#[cfg(unix)]
impl Drop for ShutdownOnDrop {
    fn drop(&mut self) {
        if let Some(handle) = self.0.take() {
            handle.shutdown();
            let _ = handle.join();
        }
    }
}

fn build_backend(
    identities: Vec<PhoneIdentity>,
    identity_index: usize,
) -> Result<Arc<RustlsBackend>, HostError> {
    if identities.is_empty() {
        return Err(HostError::NoIdentities);
    }
    if identity_index >= identities.len() {
        return Err(HostError::Tls(TlsError::InvalidIdentityIndex {
            index: identity_index,
            count: identities.len(),
        }));
    }
    Ok(Arc::new(RustlsBackend::new(identities)?))
}

fn spawn_event_thread<E: HostEvents>(
    app_rx: mpsc::Receiver<SessionEvent>,
    mut events: E,
) -> Result<JoinHandle<()>, HostError> {
    thread::Builder::new()
        .name("rustauto-events".to_owned())
        .spawn(move || {
            let mut closed_sent = false;
            while let Ok(event) = app_rx.recv() {
                dispatch_session_event(&mut events, event, &mut closed_sent);
            }
            if !closed_sent {
                events.on_closed("session ended");
            }
        })
        .map_err(HostError::Io)
}

fn dispatch_session_event<E: HostEvents>(
    events: &mut E,
    event: SessionEvent,
    closed_sent: &mut bool,
) {
    match event {
        SessionEvent::StateChanged(state) => {
            let text = state.to_string();
            tracing::info!(state = %text, "session state -> {text}");
            events.on_state_changed(&text);
        }
        SessionEvent::ClientHello(info) => {
            tracing::debug!(
                server_name = ?info.server_name,
                cipher_suite_count = info.cipher_suites.len(),
                "ClientHello captured"
            );
        }
        SessionEvent::HeadUnit(info) => {
            tracing::info!(
                name = %info.name,
                model = %info.model,
                manufacturer = %info.manufacturer,
                channels = info.channels.len(),
                "head unit discovered: '{}' ({})",
                info.name,
                info.model
            );
            let touch = info.touch_screen();
            match touch {
                Some(size) => tracing::info!(
                    width = size.width,
                    height = size.height,
                    "head unit touch screen: {}x{}",
                    size.width,
                    size.height
                ),
                None => tracing::info!("head unit advertised no touch screen"),
            }
            let screens = info.touch_screens();
            if screens.len() > 1 || screens.iter().any(|s| s.kind.is_some() || s.secondary) {
                for (index, screen) in screens.iter().enumerate() {
                    tracing::info!(
                        index,
                        width = screen.size.width,
                        height = screen.size.height,
                        kind = ?screen.kind,
                        secondary = screen.secondary,
                        "head unit touch screen {index}: {}x{}{}",
                        screen.size.width,
                        screen.size.height,
                        if screen.secondary { " (secondary)" } else { "" }
                    );
                }
            }
            let keycodes = info.keycodes();
            tracing::info!(?keycodes, "head unit keys: {keycodes:?}");
            for (index, cfg) in info.video_configs().iter().enumerate() {
                let (width, height) = resolution_dimensions(cfg.resolution);
                tracing::info!(
                    index,
                    resolution_wire = cfg.resolution.to_wire(),
                    fps_wire = cfg.fps.to_wire(),
                    "head unit video config {index}: {width}x{height} @ {} fps \
                     (wire resolution {}, fps {}), margins {}x{}, {} dpi",
                    resolve_fps(cfg.fps),
                    cfg.resolution.to_wire(),
                    cfg.fps.to_wire(),
                    cfg.margin_width,
                    cfg.margin_height,
                    cfg.dpi
                );
            }
            events.on_head_unit_info(
                &info.name,
                &info.model,
                touch.map_or(0, |t| t.width),
                touch.map_or(0, |t| t.height),
            );
        }
        SessionEvent::ChannelOpened { channel } => {
            tracing::info!(channel, "channel {channel} opened");
        }
        SessionEvent::ChannelFailed { channel } => {
            tracing::warn!(channel, "channel {channel} failed to open");
        }
        SessionEvent::VideoStarted {
            config,
            max_unacked,
        } => {
            let (width, height) = resolution_dimensions(config.resolution);
            let video = VideoStart {
                width,
                height,
                fps: resolve_fps(config.fps),
                max_unacked,
                margin_width: config.margin_width,
                margin_height: config.margin_height,
                dpi: config.dpi,
            };
            tracing::info!(
                width,
                height,
                fps = video.fps,
                max_unacked,
                margin_width = video.margin_width,
                margin_height = video.margin_height,
                dpi = video.dpi,
                "video started: {width}x{height} @ {} fps (max_unacked={max_unacked}, margins {}x{}, {} dpi)",
                video.fps,
                video.margin_width,
                video.margin_height,
                video.dpi
            );
            events.on_video_started(&video);
        }
        SessionEvent::KeyframeNeeded => {
            tracing::info!("video keyframe requested");
            events.on_keyframe_needed();
        }
        SessionEvent::VideoPaused => {
            tracing::info!("video paused");
            events.on_video_paused();
        }
        SessionEvent::NativeScreen { transient } => {
            events.on_native_screen(transient);
        }
        SessionEvent::VideoWindow { available } => {
            events.on_video_window(available);
        }
        SessionEvent::VideoFrameRejected { reason } => {
            let text = reason.to_string();
            tracing::warn!(reason = %text, "video frame rejected: {text}");
            events.on_frame_rejected(&text);
        }
        SessionEvent::Touch(touch) => {
            tracing::debug!(
                action = ?touch.action,
                pointers = touch.pointers.len(),
                "touch from head unit"
            );
            events.on_touch(&touch);
        }
        SessionEvent::Keys(keys) => {
            for key in &keys.keys {
                tracing::info!(
                    code = key.code,
                    down = key.down,
                    long_press = key.long_press,
                    "key {} {}{}",
                    key.code,
                    if key.down { "down" } else { "up" },
                    if key.long_press { " (long press)" } else { "" }
                );
                events.on_key(key);
            }
        }
        SessionEvent::NightMode { night } => {
            events.on_night_mode(night);
        }
        SessionEvent::Closed(cause) => {
            if !*closed_sent {
                *closed_sent = true;
                let text = cause.to_string();
                tracing::info!(cause = %text, "session closed: {text}");
                events.on_closed(&text);
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn run_tcp_worker(
    listener: TcpListener,
    local_addr: SocketAddr,
    backend: Arc<RustlsBackend>,
    config: HostConfig,
    app_tx: mpsc::Sender<SessionEvent>,
    event_thread: JoinHandle<()>,
    stop: Arc<AtomicBool>,
    cmd_slot: Arc<Mutex<Option<CommandSender>>>,
    on_auth_rejected: Option<AuthRejectionHook>,
) {
    tracing::info!(
        listen = %local_addr,
        identity_index = config.identity_index,
        identities = backend.identities().len(),
        "listening for head unit TCP connection on {local_addr}"
    );

    let stream = loop {
        if stop.load(Ordering::Acquire) {
            tracing::info!("stop requested before head unit connected");
            let _ = app_tx.send(SessionEvent::StateChanged(SessionState::Closed));
            let _ = app_tx.send(SessionEvent::Closed(CloseCause::LocalShutdown));
            drop(app_tx);
            let _ = event_thread.join();
            return;
        }

        match listener.accept() {
            Ok((stream, peer_addr)) => {
                tracing::info!(peer = %peer_addr, "accepted TCP head unit connection");
                break stream;
            }
            Err(err) if err.kind() == io::ErrorKind::WouldBlock => {
                thread::sleep(ACCEPT_POLL_INTERVAL);
            }
            Err(err) if err.kind() == io::ErrorKind::Interrupted => {}
            Err(err) => {
                tracing::error!(error = %err, "TCP accept failed");
                let cause = CloseCause::Transport(CloseReason::Io {
                    kind: err.kind(),
                    message: err.to_string(),
                });
                let _ = app_tx.send(SessionEvent::StateChanged(SessionState::Closed));
                let _ = app_tx.send(SessionEvent::Closed(cause));
                drop(app_tx);
                let _ = event_thread.join();
                return;
            }
        }
    };

    // Close the listening socket as soon as one connection is accepted so a
    // second connection cannot queue up while this session runs.
    drop(listener);

    if let Err(err) = stream.set_nonblocking(false) {
        tracing::error!(error = %err, "failed to configure accepted TCP stream as blocking");
        let cause = CloseCause::Transport(CloseReason::Io {
            kind: err.kind(),
            message: err.to_string(),
        });
        let _ = app_tx.send(SessionEvent::StateChanged(SessionState::Closed));
        let _ = app_tx.send(SessionEvent::Closed(cause));
        drop(app_tx);
        let _ = event_thread.join();
        return;
    }

    let tls = new_shared_tls();
    let (handle, transport_rx) =
        match Transport::spawn_tcp(stream, Arc::clone(&tls), TransportConfig::default()) {
            Ok(pair) => pair,
            Err(err) => {
                tracing::error!(error = %err, "failed to spawn TCP transport");
                let cause = CloseCause::Transport(CloseReason::WriterFailed(Arc::new(err)));
                let _ = app_tx.send(SessionEvent::StateChanged(SessionState::Closed));
                let _ = app_tx.send(SessionEvent::Closed(cause));
                drop(app_tx);
                let _ = event_thread.join();
                return;
            }
        };

    let (cmd_tx, cmd_rx) = command_channel();
    {
        let mut guard = cmd_slot.lock().unwrap_or_else(PoisonError::into_inner);
        *guard = Some(cmd_tx);
    }

    run_active_session(
        handle,
        transport_rx,
        tls,
        backend,
        config,
        app_tx,
        event_thread,
        stop,
        cmd_slot,
        cmd_rx,
        on_auth_rejected,
    );
}

#[allow(clippy::too_many_arguments)]
fn run_active_session(
    handle: aap_core::transport::TransportHandle,
    transport_rx: mpsc::Receiver<aap_core::transport::TransportEvent>,
    tls: aap_core::transport::SharedTls,
    backend: Arc<RustlsBackend>,
    config: HostConfig,
    app_tx: mpsc::Sender<SessionEvent>,
    event_thread: JoinHandle<()>,
    stop: Arc<AtomicBool>,
    cmd_slot: Arc<Mutex<Option<CommandSender>>>,
    cmd_rx: aap_core::runner::CommandReceiver,
    on_auth_rejected: Option<AuthRejectionHook>,
) {
    let identity_index = config.identity_index;
    let session = Session::new(
        config.to_session_config(),
        Arc::clone(&backend) as Arc<dyn TlsBackend>,
        tls,
    );

    let mut observer = HostObserver;
    let cause = run_session_with_observer_and_commands(
        handle,
        transport_rx,
        session,
        app_tx,
        Some(&stop),
        Some(cmd_rx),
        &mut observer,
    );

    // Clear the command sender immediately so further video submissions fail fast.
    {
        let mut guard = cmd_slot.lock().unwrap_or_else(PoisonError::into_inner);
        *guard = None;
    }

    if matches!(
        cause,
        CloseCause::TlsAlert { .. } | CloseCause::AuthFailed { .. }
    ) {
        if let Some(hook) = on_auth_rejected {
            hook(identity_index);
        }
    }

    if event_thread.join().is_err() {
        tracing::warn!("rustauto event dispatch thread panicked during teardown");
    }
}

struct HostObserver;

impl SessionObserver for HostObserver {
    fn on_incoming(&mut self, msg: &framing::Message, _now: Instant) {
        if msg.channel != CONTROL_CHANNEL_ID || msg.flags.control {
            return;
        }
        if let Ok(decoded) = control::decode(&msg.payload) {
            match decoded {
                ControlMessage::VersionRequest { major, minor } => {
                    tracing::info!(major, minor, "head unit VERSION_REQUEST {major}.{minor}");
                }
                ControlMessage::AuthComplete(ind) => {
                    if ind.status == AUTH_STATUS_CERT_REJECTED {
                        tracing::warn!(
                            status = ind.status,
                            "AUTH_COMPLETE: head unit rejected phone certificate (status -3)"
                        );
                    } else if ind.status != 0 {
                        tracing::warn!(
                            status = ind.status,
                            "AUTH_COMPLETE failed (status {})",
                            ind.status
                        );
                    } else {
                        tracing::info!("AUTH_COMPLETE: OK");
                    }
                }
                _ => {}
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const RSA_V1_CERT: &[u8] = include_bytes!("../../aap-core/tests/fixtures/rsa_v1_cert.pem");
    const RSA_V1_KEY: &[u8] = include_bytes!("../../aap-core/tests/fixtures/rsa_v1_key.pem");
    const ECDSA_V1_CERT: &[u8] = include_bytes!("../../aap-core/tests/fixtures/ecdsa_v1_cert.pem");
    const ECDSA_V1_KEY: &[u8] = include_bytes!("../../aap-core/tests/fixtures/ecdsa_v1_key.pem");
    const EXPIRED_V1_CERT: &[u8] =
        include_bytes!("../../aap-core/tests/fixtures/expired_v1_cert.pem");
    const EXPIRED_V1_KEY: &[u8] =
        include_bytes!("../../aap-core/tests/fixtures/expired_v1_key.pem");
    const MISMATCHED_KEY: &[u8] =
        include_bytes!("../../aap-core/tests/fixtures/mismatched_key.pem");

    #[test]
    fn resolution_dimensions_maps_known_and_unknown_without_panicking() {
        assert_eq!(resolution_dimensions(VideoResolution::R480p), (800, 480));
        assert_eq!(resolution_dimensions(VideoResolution::R720p), (1280, 720));
        assert_eq!(resolution_dimensions(VideoResolution::R1080p), (1920, 1080));
        assert_eq!(resolution_dimensions(VideoResolution::R1440p), (2560, 1440));
        assert_eq!(resolution_dimensions(VideoResolution::R2160p), (3840, 2160));
        assert_eq!(
            resolution_dimensions(VideoResolution::R720pPortrait),
            (720, 1280)
        );
        assert_eq!(
            resolution_dimensions(VideoResolution::R1080pPortrait),
            (1080, 1920)
        );
        assert_eq!(
            resolution_dimensions(VideoResolution::R1440pPortrait),
            (1440, 2560)
        );
        assert_eq!(
            resolution_dimensions(VideoResolution::R2160pPortrait),
            (2160, 3840)
        );
        // A head unit asking for portrait 720p (wire 6) gets a 720x1280 stream.
        assert_eq!(
            resolution_dimensions(VideoResolution::from_wire(6)),
            (720, 1280)
        );
        assert_eq!(
            resolution_dimensions(VideoResolution::Unknown(0)),
            DEFAULT_VIDEO_DIMENSIONS
        );
        assert_eq!(
            resolution_dimensions(VideoResolution::Unknown(99)),
            DEFAULT_VIDEO_DIMENSIONS
        );
        assert_eq!(
            resolution_dimensions(VideoResolution::Unknown(-1)),
            DEFAULT_VIDEO_DIMENSIONS
        );
    }

    #[test]
    fn resolve_fps_maps_known_and_unknown_without_panicking() {
        assert_eq!(resolve_fps(VideoFps::Fps30), 30);
        assert_eq!(resolve_fps(VideoFps::Fps60), 60);
        assert_eq!(resolve_fps(VideoFps::Unknown(0)), DEFAULT_VIDEO_FPS);
        assert_eq!(resolve_fps(VideoFps::Unknown(99)), DEFAULT_VIDEO_FPS);
    }

    #[test]
    fn not_after_is_the_expiry_of_the_certificate_with_that_label() {
        let mut store = IdentityStore::new();
        assert_eq!(store.not_after("phone"), None);

        store
            .import_pem(EXPIRED_V1_CERT, EXPIRED_V1_KEY, "phone".to_owned())
            .expect("import");
        // 2021-01-01T00:00:00Z, as `openssl x509 -enddate` gives it.
        assert_eq!(store.not_after("phone"), Some(1_609_459_200));
        assert_eq!(store.not_after("other"), None);

        // The next import under the same label takes its place.
        store
            .import_pem(RSA_V1_CERT, RSA_V1_KEY, "phone".to_owned())
            .expect("import");
        assert!(store.not_after("phone") > Some(1_609_459_200));
    }

    #[test]
    fn identity_import_errors_are_clear_and_do_not_modify_store() {
        let mut store = IdentityStore::new();

        // Empty / invalid certificate PEM.
        let err = store
            .import_pem(b"not a cert", RSA_V1_KEY, "bad-cert".to_owned())
            .expect_err("bad cert PEM must fail");
        let msg = err.to_string();
        assert!(msg.contains("bad-cert"), "{msg}");
        assert!(store.is_empty());

        // Missing private key PEM.
        let err = store
            .import_pem(RSA_V1_CERT, b"not a key", "bad-key".to_owned())
            .expect_err("bad key PEM must fail");
        let msg = err.to_string();
        assert!(msg.contains("bad-key"), "{msg}");
        assert!(store.is_empty());

        // Key does not match certificate.
        let err = store
            .import_pem(RSA_V1_CERT, MISMATCHED_KEY, "mismatch".to_owned())
            .expect_err("mismatched key must fail");
        let msg = err.to_string();
        assert!(msg.contains("mismatch"), "{msg}");
        assert!(
            msg.to_ascii_lowercase().contains("match")
                || msg.to_ascii_lowercase().contains("mismatch"),
            "{msg}"
        );
        assert!(store.is_empty());

        // Snapshot before any valid import returns NoIdentities.
        assert!(matches!(
            store.snapshot_for_session(),
            Err(HostError::NoIdentities)
        ));
    }

    #[test]
    fn identity_store_supports_multiple_identities_replacement_and_rotation() {
        let mut store = IdentityStore::new();
        assert_eq!(
            store
                .import_pem(RSA_V1_CERT, RSA_V1_KEY, "primary".to_owned())
                .expect("import rsa"),
            0
        );
        assert_eq!(
            store
                .import_pem(ECDSA_V1_CERT, ECDSA_V1_KEY, "backup".to_owned())
                .expect("import ecdsa"),
            1
        );
        assert_eq!(store.len(), 2);

        // Re-importing with the same label replaces in place instead of growing.
        assert_eq!(
            store
                .import_pem(RSA_V1_CERT, RSA_V1_KEY, "primary".to_owned())
                .expect("re-import primary"),
            0
        );
        assert_eq!(store.len(), 2);

        let (ids, idx) = store.snapshot_for_session().expect("snapshot 0");
        assert_eq!(ids.len(), 2);
        assert_eq!(idx, 0);

        store.rotate_after_auth_rejection(0);
        let (_, idx) = store.snapshot_for_session().expect("snapshot 1");
        assert_eq!(idx, 1);

        store.rotate_after_auth_rejection(1);
        let (_, idx) = store.snapshot_for_session().expect("snapshot 2");
        assert_eq!(idx, 0);
    }
}
