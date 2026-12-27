//! Plain-Rust session host driving `aap-core` for the Android shell.
//!
//! All real session logic lives here so it can be exercised and tested on the
//! host without a JVM. The JNI module in [`crate`] is only a thin FFI adapter
//! over [`IdentityStore`], [`SessionHost`], and [`HostEvents`].

use std::fmt;
use std::io;
#[cfg(any(target_os = "linux", target_os = "android"))]
use std::net::Shutdown;
#[cfg(any(target_os = "linux", target_os = "android"))]
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use aap_core::driver_display::DriverDisplayEvent;
use aap_core::error::{TlsError, TransportError};
use aap_core::events::{EventReceiver, EventSender, event_channel};
pub use aap_core::input::{KeyPress, TouchAction, TouchInput, TouchPointer};
use aap_core::navigation::{Arrival, NavigationClaim, Turn, TurnDistance};
use aap_core::runner::run_session;
use aap_core::session::{
    CloseCause, CoveredEdges, Session, SessionConfig, SessionEnd, SessionEvent, SessionInput,
    SessionState, VideoCodec, VideoConfigInfo, VideoFps, VideoResolution,
};
use aap_core::tls::TlsBackend;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend, next_identity};
#[cfg(unix)]
pub use aap_core::transport::UsbLink;
use aap_core::transport::{CloseReason, Transport, TransportConfig, new_shared_tls};
#[cfg(any(target_os = "linux", target_os = "android"))]
use aap_core::transport::{SharedTls, TransportHandle};
use aap_core::video::VideoRejectReason;
use bytes::Bytes;
use thiserror::Error;

#[cfg(any(target_os = "linux", target_os = "android"))]
use crate::desk::DeskListener;

/// Poll interval for non-blocking `accept()` in desk mode so [`SessionHost::stop`]
/// interrupts listening promptly.
#[cfg(any(target_os = "linux", target_os = "android"))]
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

    /// Failed to start the blocking transport threads.
    #[error("failed to start transport: {0}")]
    Transport(#[from] TransportError),

    /// Underlying OS I/O or thread-spawn error.
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),

    /// Attempted to submit video after the session closed.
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
        self.next_index = next_identity(&self.identities, failed_index);
    }
}

/// The negotiated video stream, passed to [`HostEvents::on_video_started`].
///
/// `margin_width` and `margin_height` are the pixels of the stream the head
/// unit does not show, `margin_left` of them left of the picture and
/// `margin_top` above it. Content should be laid out in the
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
    /// Horizontal pixels it crops on the left.
    pub margin_left: u32,
    /// Vertical pixels it crops at the top.
    pub margin_top: u32,
    /// Screen density in dots per inch.
    pub dpi: u32,
    /// Whether the head unit set up for H.265 rather than H.264.
    pub h265: bool,
}

impl VideoStart {
    fn new(config: &VideoConfigInfo, max_unacked: u32) -> Self {
        let (width, height) = resolution_dimensions(config.resolution);
        Self {
            width,
            height,
            fps: resolve_fps(config.fps),
            max_unacked,
            margin_width: config.margin_width,
            margin_height: config.margin_height,
            margin_left: config.margin_left,
            margin_top: config.margin_top,
            dpi: config.dpi,
            h265: config.codec == VideoCodec::H265,
        }
    }
}

impl fmt::Display for VideoStart {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{} {}x{} @ {} fps (max_unacked={}, margins {}x{} from {},{}, {} dpi)",
            if self.h265 { "H.265" } else { "H.264" },
            self.width,
            self.height,
            self.fps,
            self.max_unacked,
            self.margin_width,
            self.margin_height,
            self.margin_left,
            self.margin_top,
            self.dpi
        )
    }
}

/// Application callbacks invoked sequentially on one dedicated event thread.
pub trait HostEvents: Send + 'static {
    /// Session transitioned to a new state (e.g. `"Ready"`, `"Closed"`).
    fn on_state_changed(&mut self, state: &str);
    /// Head unit completed service discovery. `identity` is
    /// [`aap_core::session::HeadUnitInfo::identity`]. `touch_width` and
    /// `touch_height` are its touch screen's coordinate space, or 0 if it
    /// advertised no touch screen.
    fn on_head_unit_info(
        &mut self,
        name: &str,
        model: &str,
        identity: &str,
        touch_width: u32,
        touch_height: u32,
    );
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
    /// The head unit taking its screen back does that to the last frames; a
    /// full window ([`VideoRejectReason::WindowFull`]) shouldn't happen.
    fn on_frame_rejected(&mut self, reason: &VideoRejectReason);
    /// The head unit shows the driver display's stream: like
    /// [`Self::on_video_started`], for [`SessionHost::submit_driver_display`],
    /// and `covered` is what the car draws over it.
    fn on_driver_display_started(&mut self, _video: &VideoStart, _covered: CoveredEdges) {}
    /// Like [`Self::on_keyframe_needed`], for the driver display.
    fn on_driver_display_keyframe_needed(&mut self) {}
    /// The head unit shows something of its own on the driver display.
    fn on_driver_display_paused(&mut self) {}
    /// Like [`Self::on_video_window`], for the driver display.
    fn on_driver_display_window(&mut self, _available: u32) {}
    /// Like [`Self::on_frame_rejected`], for the driver display.
    fn on_driver_display_frame_rejected(&mut self, _reason: &VideoRejectReason) {}
    /// The driver display can't be used in this session.
    fn on_driver_display_unavailable(&mut self) {}
    /// A touch on the head unit's screen, in its touch screen's coordinates.
    fn on_touch(&mut self, touch: &TouchInput);
    /// A bound hardware key ([`SessionConfig::keycodes`]) went down or up.
    fn on_key(&mut self, _key: &KeyPress) {}
    /// The car switched between day (`false`) and night (`true`), or
    /// reported it for the first time.
    fn on_night_mode(&mut self, night: bool);
    /// Session ended permanently: what kind of ending it was, and the cause in
    /// words for display and logs.
    fn on_closed(&mut self, end: SessionEnd, cause: &str);
}

/// The [`SessionConfig`] to start from for a [`SessionHost`].
#[must_use]
pub fn host_config() -> SessionConfig {
    SessionConfig {
        shutdown_timeout: HOST_SHUTDOWN_TIMEOUT,
        h265: true,
        ..SessionConfig::default()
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
/// - [`SessionHost::submit_video`] and [`SessionHost::stop`] are thread-safe (`Send + Sync`) and non-blocking.
/// - All [`HostEvents`] callbacks run sequentially on one dedicated
///   `"rustauto-events"` thread.
/// - Dropping a [`SessionHost`] signals graceful local shutdown without blocking
///   the caller thread (so Android callers never block the UI thread); tests and
///   blocking callers can call [`SessionHost::join`] to wait for full teardown.
pub struct SessionHost {
    stop: Arc<AtomicBool>,
    events: EventSender,
    worker: Option<JoinHandle<()>>,
}

impl fmt::Debug for SessionHost {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("SessionHost")
            .field("stopped", &self.stop.load(Ordering::Acquire))
            .field("has_worker", &self.worker.is_some())
            .finish()
    }
}

impl SessionHost {
    /// Waits for one head unit on `listener` and runs an AAP session with it.
    /// `on_auth_rejected` is called if the head unit rejects the presented
    /// certificate.
    #[cfg(any(target_os = "linux", target_os = "android"))]
    pub fn start_desk<E: HostEvents>(
        listener: DeskListener,
        identities: Vec<PhoneIdentity>,
        config: SessionConfig,
        events: E,
        on_auth_rejected: Option<AuthRejectionHook>,
    ) -> Result<Self, HostError> {
        let backend = build_backend(identities, config.identity_index)?;

        let stop = Arc::new(AtomicBool::new(false));
        let (event_tx, event_rx) = event_channel();
        let (app_tx, app_rx) = mpsc::channel();
        let event_thread = spawn_event_thread(app_rx, events)?;

        let worker_stop = Arc::clone(&stop);
        let worker_event_tx = event_tx.clone();
        let worker = thread::Builder::new()
            .name("rustauto-session".to_owned())
            .spawn(move || {
                run_desk_worker(
                    listener,
                    backend,
                    config,
                    app_tx,
                    event_thread,
                    worker_stop,
                    worker_event_tx,
                    event_rx,
                    on_auth_rejected,
                );
            })?;

        Ok(Self {
            stop,
            events: event_tx,
            worker: Some(worker),
        })
    }

    /// Runs an AAP session on a USB accessory connection. The connection
    /// outlives it: once it's over, or while it's finishing, another session
    /// can be started on the same `link`. That one waits for the head unit to
    /// start over ([`UsbLink`]), and says so with state `"TlsHandshake"`.
    /// `on_auth_rejected` is called if the head unit rejects the presented
    /// certificate.
    #[cfg(unix)]
    pub fn start_usb<E: HostEvents>(
        link: &UsbLink,
        identities: Vec<PhoneIdentity>,
        config: SessionConfig,
        events: E,
        on_auth_rejected: Option<AuthRejectionHook>,
    ) -> Result<Self, HostError> {
        let backend = build_backend(identities, config.identity_index)?;
        let tls = new_shared_tls();
        let (event_tx, event_rx) = event_channel();
        let handle = Transport::spawn_on_link(
            link,
            Arc::clone(&tls),
            TransportConfig::default(),
            event_tx.clone(),
        )?;

        let stop = Arc::new(AtomicBool::new(false));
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
        let mut handle_guard = ShutdownOnDrop(Some(handle));
        let worker = thread::Builder::new()
            .name("rustauto-session".to_owned())
            .spawn(move || {
                let Some(handle) = handle_guard.0.take() else {
                    return;
                };
                run_active_session(
                    handle,
                    event_rx,
                    tls,
                    backend,
                    config,
                    app_tx,
                    event_thread,
                    worker_stop,
                    on_auth_rejected,
                );
            })
            .map_err(HostError::Io)?;

        Ok(Self {
            stop,
            events: event_tx,
            worker: Some(worker),
        })
    }

    /// Submits an H.264 access unit or codec config as
    /// [`SessionInput::VideoFrame`], without copying it. Non-blocking.
    pub fn submit_video(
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

    /// [`Self::submit_video`] for the driver display, once it has started.
    pub fn submit_driver_display(
        &self,
        data: Bytes,
        timestamp_us: u64,
        codec_config: bool,
    ) -> Result<(), HostError> {
        self.send(SessionInput::DriverDisplayFrame {
            data,
            timestamp_us,
            codec_config,
        })
    }

    /// Tells the head unit whether the phone navigates. Non-blocking.
    pub fn set_navigation(&self, claim: NavigationClaim) -> Result<(), HostError> {
        self.send(SessionInput::Navigation(claim))
    }

    /// Tells the head unit the next turn and how far it is, or that there's
    /// none. Non-blocking.
    pub fn set_turn(&self, turn: Option<(Turn, TurnDistance)>) -> Result<(), HostError> {
        self.send(SessionInput::Turn(turn.map(Box::new)))
    }

    /// Sets the end of the route that goes with the next turn. Non-blocking.
    pub fn set_arrival(&self, arrival: Option<Arrival>) -> Result<(), HostError> {
        self.send(SessionInput::Arrival(arrival))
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

    /// Restarts the video stream because the phone's encoder failed. Ignored
    /// unless it's streaming, so it never takes the screen from the head
    /// unit. [`HostEvents::on_video_started`] follows about half a second
    /// later. Non-blocking.
    pub fn recover_video(&self) -> Result<(), HostError> {
        self.send(SessionInput::RecoverVideo)
    }

    /// [`Self::recover_video`] for the driver display.
    pub fn recover_driver_display(&self) -> Result<(), HostError> {
        self.send(SessionInput::RecoverDriverDisplay)
    }

    fn send(&self, input: SessionInput) -> Result<(), HostError> {
        self.events
            .command(input)
            .map_err(|_| HostError::SessionClosed)
    }

    /// Requests a graceful local shutdown (identical to `rustauto-desk`'s
    /// `Ctrl+C` path). Non-blocking and idempotent; the session notices within
    /// [`DEFAULT_TICK_INTERVAL`](aap_core::runner::DEFAULT_TICK_INTERVAL).
    pub fn stop(&self) {
        self.stop.store(true, Ordering::Release);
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
                events.on_closed(SessionEnd::Failed, "session ended");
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
            // Not its name, model or maker: the logs get shared, and they say
            // what the driver's car is. The app shows them on the phone.
            tracing::info!(
                channels = info.channels.len(),
                "head unit discovered: {} channels",
                info.channels.len()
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
                let size = cfg.resolution.dimensions().map_or_else(
                    || "unknown size".to_owned(),
                    |(width, height)| format!("{width}x{height}"),
                );
                let fps = cfg
                    .fps
                    .as_u32()
                    .map_or_else(|| "unknown".to_owned(), |fps| fps.to_string());
                tracing::info!(
                    index,
                    resolution_wire = cfg.resolution.to_wire(),
                    fps_wire = cfg.fps.to_wire(),
                    "head unit video config {index}: {size} @ {fps} fps \
                     {:?} (wire resolution {}, fps {}), margins {}x{} from {},{}, {} dpi",
                    cfg.codec,
                    cfg.resolution.to_wire(),
                    cfg.fps.to_wire(),
                    cfg.margin_width,
                    cfg.margin_height,
                    cfg.margin_left,
                    cfg.margin_top,
                    cfg.dpi
                );
            }
            events.on_head_unit_info(
                &info.name,
                &info.model,
                &info.identity(),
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
            let video = VideoStart::new(&config, max_unacked);
            tracing::info!("video started: {video}");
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
            tracing::warn!(reason = %reason, "video frame rejected: {reason}");
            events.on_frame_rejected(&reason);
        }
        SessionEvent::DriverDisplay(event) => dispatch_driver_display_event(events, event),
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
                events.on_closed(cause.end(), &text);
            }
        }
    }
}

fn dispatch_driver_display_event<E: HostEvents>(events: &mut E, event: DriverDisplayEvent) {
    match event {
        DriverDisplayEvent::Started {
            config,
            max_unacked,
        } => {
            let video = VideoStart::new(&config, max_unacked);
            tracing::info!(
                "driver display started: {video}, the car covers {} left, {} top, {} right, {} bottom",
                config.covered.left,
                config.covered.top,
                config.covered.right,
                config.covered.bottom
            );
            events.on_driver_display_started(&video, config.covered);
        }
        DriverDisplayEvent::KeyframeNeeded => events.on_driver_display_keyframe_needed(),
        DriverDisplayEvent::Paused => {
            tracing::info!("driver display paused");
            events.on_driver_display_paused();
        }
        DriverDisplayEvent::Window { available } => events.on_driver_display_window(available),
        DriverDisplayEvent::FrameRejected { reason } => {
            tracing::warn!("driver display frame rejected: {reason}");
            events.on_driver_display_frame_rejected(&reason);
        }
        DriverDisplayEvent::Unavailable { reason } => {
            tracing::warn!("can't use the driver display: {reason}");
            events.on_driver_display_unavailable();
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn spawn_desk_transport(
    stream: UnixStream,
    tls: SharedTls,
    events: EventSender,
) -> Result<TransportHandle, TransportError> {
    let reader = stream.try_clone()?;
    let closing = stream.try_clone()?;
    let closer = Box::new(move || {
        if let Err(err) = closing.shutdown(Shutdown::Both) {
            tracing::debug!(error = %err, "desk mode: closing the socket failed");
        }
    });
    Transport::spawn_with_closer(
        reader,
        stream,
        tls,
        TransportConfig::default(),
        closer,
        events,
    )
}

#[cfg(any(target_os = "linux", target_os = "android"))]
#[allow(clippy::too_many_arguments)]
fn run_desk_worker(
    listener: DeskListener,
    backend: Arc<RustlsBackend>,
    config: SessionConfig,
    app_tx: mpsc::Sender<SessionEvent>,
    event_thread: JoinHandle<()>,
    stop: Arc<AtomicBool>,
    event_tx: EventSender,
    event_rx: EventReceiver,
    on_auth_rejected: Option<AuthRejectionHook>,
) {
    tracing::info!(
        identity_index = config.identity_index,
        identities = backend.identities().len(),
        "desk mode: waiting for a head unit over adb"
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
            Ok(stream) => {
                tracing::info!("desk mode: a head unit connected over adb");
                break stream;
            }
            Err(err) if err.kind() == io::ErrorKind::WouldBlock => {
                thread::sleep(ACCEPT_POLL_INTERVAL);
            }
            Err(err) if err.kind() == io::ErrorKind::Interrupted => {}
            Err(err) => {
                tracing::error!(error = %err, "desk mode: accept failed");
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

    let tls = new_shared_tls();
    let handle = match spawn_desk_transport(stream, Arc::clone(&tls), event_tx) {
        Ok(handle) => handle,
        Err(err) => {
            tracing::error!(error = %err, "desk mode: failed to start the transport");
            let cause = CloseCause::Transport(CloseReason::WriterFailed(Arc::new(err)));
            let _ = app_tx.send(SessionEvent::StateChanged(SessionState::Closed));
            let _ = app_tx.send(SessionEvent::Closed(cause));
            drop(app_tx);
            let _ = event_thread.join();
            return;
        }
    };

    run_active_session(
        handle,
        event_rx,
        tls,
        backend,
        config,
        app_tx,
        event_thread,
        stop,
        on_auth_rejected,
    );
}

#[allow(clippy::too_many_arguments)]
fn run_active_session(
    handle: aap_core::transport::TransportHandle,
    event_rx: EventReceiver,
    tls: aap_core::transport::SharedTls,
    backend: Arc<RustlsBackend>,
    config: SessionConfig,
    app_tx: mpsc::Sender<SessionEvent>,
    event_thread: JoinHandle<()>,
    stop: Arc<AtomicBool>,
    on_auth_rejected: Option<AuthRejectionHook>,
) {
    let identity_index = config.identity_index;
    let session = Session::new(config, Arc::clone(&backend) as Arc<dyn TlsBackend>, tls);

    let cause = run_session(handle, event_rx, session, app_tx, &stop, &mut ());

    if cause.certificate_rejected() {
        if let Some(hook) = on_auth_rejected {
            hook(identity_index);
        }
    }

    if event_thread.join().is_err() {
        tracing::warn!("rustauto event dispatch thread panicked during teardown");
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
