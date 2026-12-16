//! Sans-I/O AAP session state machine.
//!
//! Pure protocol logic: takes decoded [`framing::Message`]s, ticks, and
//! shutdown requests in (along with an explicit `now: Instant` from the caller)
//! and returns outgoing plaintext [`writer::OutgoingMessage`]s, app
//! [`SessionEvent`]s, and [`CloseCause`] transitions out. Holds no threads,
//! owns no file descriptors, and never reads the system clock.
//!
//! States:
//! `AwaitingVersion` -> `TlsHandshake` -> `AwaitingAuthComplete` ->
//! `ServiceDiscovery` -> `OpeningChannels` -> `Ready` -> `ShuttingDown` ->
//! `Closed`.

use std::collections::BTreeMap;
use std::fmt;
use std::sync::Arc;
use std::time::{Duration, Instant};

use aap_proto::wifi;

use crate::control::{self, CONTROL_CHANNEL_ID, ControlMessage, VersionStatus, msg_id};
use crate::error::{SessionError, TlsError, TransportError};
use crate::framing::{self, MessageFlags};
use crate::tls::{ClientHelloInfo, TlsBackend};
use crate::transport::{CloseReason, SharedTls};
use crate::writer::{OutgoingMessage, Priority};

// TODO: verify against DHU: currently accept any major == 1 and echo the HU's
// minor version (answering 1.0 with status 0xFFFF on mismatch).
const SUPPORTED_MAJOR_VERSION: u16 = 1;
const FALLBACK_MINOR_VERSION: u16 = 0;

// TODO: verify against DHU: confirm ChannelOpenRequest.priority = 0 is accepted
// across all channel types.
const DEFAULT_CHANNEL_OPEN_PRIORITY: i32 = 0;

// TODO: verify against DHU: confirm default keepalive and shutdown timeouts.
const DEFAULT_PING_INTERVAL: Duration = Duration::from_secs(5);
const DEFAULT_PING_TIMEOUT: Duration = Duration::from_secs(10);
const DEFAULT_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(3);

/// Configuration for a [`Session`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionConfig {
    /// Device name sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_name: String,
    /// Device brand sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_brand: String,
    /// Zero-based index into the [`TlsBackend`]'s imported phone identities.
    pub identity_index: usize,
    /// Interval between phone-initiated `PING_REQUEST` messages while `Ready`.
    pub ping_interval: Duration,
    /// Maximum time to wait for a `PING_RESPONSE` before closing the session.
    pub ping_timeout: Duration,
    /// Maximum time to wait for a `SHUTDOWN_RESPONSE` after phone-initiated shutdown.
    pub shutdown_timeout: Duration,
}

impl Default for SessionConfig {
    fn default() -> Self {
        Self {
            device_name: "rustauto".to_owned(),
            device_brand: "rustauto".to_owned(),
            identity_index: 0,
            ping_interval: DEFAULT_PING_INTERVAL,
            ping_timeout: DEFAULT_PING_TIMEOUT,
            shutdown_timeout: DEFAULT_SHUTDOWN_TIMEOUT,
        }
    }
}

/// Lifecycle state of an AAP [`Session`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SessionState {
    /// Waiting for the head unit's plaintext `VERSION_REQUEST`.
    AwaitingVersion,
    /// Performing the TLS 1.2 handshake inside plaintext `SSL_HANDSHAKE` frames.
    TlsHandshake,
    /// TLS handshake finished; waiting for `AUTH_COMPLETE` from the head unit.
    AwaitingAuthComplete,
    /// Sent encrypted `SERVICE_DISCOVERY_REQUEST`; waiting for `SERVICE_DISCOVERY_RESPONSE`.
    ServiceDiscovery,
    /// Sent `CHANNEL_OPEN_REQUEST` for supported channels; waiting for all answers.
    OpeningChannels,
    /// All supported channels have answered; session is active and keepalive pings run.
    Ready,
    /// Phone sent `SHUTDOWN_REQUEST`; waiting for `SHUTDOWN_RESPONSE` or timeout.
    ShuttingDown,
    /// Session is permanently closed.
    Closed,
}

impl fmt::Display for SessionState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let name = match self {
            Self::AwaitingVersion => "AwaitingVersion",
            Self::TlsHandshake => "TlsHandshake",
            Self::AwaitingAuthComplete => "AwaitingAuthComplete",
            Self::ServiceDiscovery => "ServiceDiscovery",
            Self::OpeningChannels => "OpeningChannels",
            Self::Ready => "Ready",
            Self::ShuttingDown => "ShuttingDown",
            Self::Closed => "Closed",
        };
        f.write_str(name)
    }
}

/// Inputs fed into [`Session::handle`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionInput {
    /// A reassembled incoming AAP message (decrypted by transport if encrypted).
    Message(framing::Message),
    /// Periodic timer tick driven by the caller's clock.
    Tick,
    /// Request a graceful phone-initiated shutdown.
    Shutdown,
}

/// Reason a session ended.
#[derive(Debug, Clone)]
pub enum CloseCause {
    /// Head unit requested an unsupported protocol major version.
    VersionMismatch {
        /// Major version requested by the head unit.
        major: u16,
        /// Minor version requested by the head unit.
        minor: u16,
    },
    /// Head unit sent a fatal TLS alert during the handshake.
    ///
    /// Includes `identity_index` so the app can reconnect and retry with the
    /// next imported phone certificate.
    TlsAlert {
        /// Identity index that was presented when the alert arrived.
        identity_index: usize,
        /// Alert description reported by the head unit (e.g. `UnknownCA`).
        description: String,
    },
    /// Head unit reported a non-OK status in `AUTH_COMPLETE`.
    AuthFailed {
        /// Raw status code from `AuthCompleteIndication`.
        status: i32,
    },
    /// Head unit failed to open the required video channel.
    VideoChannelFailed {
        /// Video channel id that failed to open.
        channel: u8,
    },
    /// No `PING_RESPONSE` arrived within `ping_timeout`.
    PingTimeout,
    /// Head unit initiated shutdown via `SHUTDOWN_REQUEST`.
    PeerShutdown {
        /// Raw shutdown reason from `ShutdownRequest`.
        reason: i32,
    },
    /// Phone initiated shutdown and completed cleanly.
    LocalShutdown,
    /// Phone initiated shutdown and `shutdown_timeout` elapsed without a reply.
    ShutdownTimeout,
    /// Underlying transport closed or failed.
    Transport(CloseReason),
    /// Session state machine or control decoder encountered a protocol error.
    ProtocolError(Arc<SessionError>),
}

impl fmt::Display for CloseCause {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::VersionMismatch { major, minor } => {
                write!(f, "version mismatch (head unit requested {major}.{minor})")
            }
            Self::TlsAlert {
                identity_index,
                description,
            } => write!(
                f,
                "TLS alert '{description}' for phone identity index {identity_index}"
            ),
            Self::AuthFailed { status } => {
                write!(f, "head unit rejected authentication (status={status})")
            }
            Self::VideoChannelFailed { channel } => {
                write!(f, "video channel {channel} failed to open")
            }
            Self::PingTimeout => f.write_str("keepalive ping timed out"),
            Self::PeerShutdown { reason } => {
                write!(f, "head unit requested shutdown (reason={reason})")
            }
            Self::LocalShutdown => f.write_str("local shutdown complete"),
            Self::ShutdownTimeout => f.write_str("local shutdown timed out waiting for response"),
            Self::Transport(reason) => write!(f, "transport closed: {reason}"),
            Self::ProtocolError(err) => write!(f, "protocol error: {err}"),
        }
    }
}

/// Notifications emitted by [`Session`] for the application layer.
#[derive(Debug, Clone)]
pub enum SessionEvent {
    /// The session transitioned to a new [`SessionState`].
    StateChanged(SessionState),
    /// TLS `ClientHello` metadata observed from the head unit.
    ClientHello(ClientHelloInfo),
    /// Parsed head unit capabilities and channels from `SERVICE_DISCOVERY_RESPONSE`.
    HeadUnit(HeadUnitInfo),
    /// A requested channel answered `CHANNEL_OPEN_RESPONSE` with `OK`.
    ChannelOpened {
        /// Logical channel id that opened.
        channel: u8,
    },
    /// A requested channel answered `CHANNEL_OPEN_RESPONSE` with `FAIL`.
    ChannelFailed {
        /// Logical channel id that failed to open.
        channel: u8,
    },
    /// The session closed for the given [`CloseCause`].
    Closed(CloseCause),
}

/// Actions returned by [`Session::handle`].
#[derive(Debug, Clone)]
pub enum SessionOutput {
    /// Enqueue a plaintext message on the single writer.
    Send(OutgoingMessage),
    /// Deliver an event to the application layer.
    Event(SessionEvent),
    /// Terminate the session and transport for the given [`CloseCause`].
    Close(CloseCause),
}

/// Video resolution advertised in a head unit's `VideoConfig`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VideoResolution {
    /// 800x480 (`_480p`, wire value 1).
    R480p,
    /// 1280x720 (`_720p`, wire value 2).
    R720p,
    /// 1920x1080 (`_1080p`, wire value 3).
    R1080p,
    /// 2560x1440 (`_1440p`, wire value 4).
    R1440p,
    /// Wire value 5 (`_720p_p` in `Wifi.proto`; TODO: verify against DHU whether 5 is 4K or portrait 720p).
    R720pPortrait,
    /// Wire value 6 (`_1080pp` in `Wifi.proto`; TODO: verify against DHU).
    R1080pPortrait,
    /// Wire value 7 (`_108s0p_p` in `Wifi.proto`; TODO: verify against DHU).
    R1080pPortraitAlt,
    /// Unrecognized or `NONE` wire resolution value.
    Unknown(i32),
}

impl VideoResolution {
    /// Parses a raw protobuf `VideoResolution.Enum` wire integer.
    #[must_use]
    pub const fn from_wire(raw: i32) -> Self {
        match raw {
            1 => Self::R480p,
            2 => Self::R720p,
            3 => Self::R1080p,
            4 => Self::R1440p,
            5 => Self::R720pPortrait,
            6 => Self::R1080pPortrait,
            7 => Self::R1080pPortraitAlt,
            other => Self::Unknown(other),
        }
    }

    /// Returns `(width, height)` in pixels for well-known landscape resolutions.
    #[must_use]
    pub const fn dimensions(self) -> Option<(u32, u32)> {
        match self {
            Self::R480p => Some((800, 480)),
            Self::R720p => Some((1280, 720)),
            Self::R1080p => Some((1920, 1080)),
            Self::R1440p => Some((2560, 1440)),
            Self::R720pPortrait
            | Self::R1080pPortrait
            | Self::R1080pPortraitAlt
            | Self::Unknown(_) => None,
        }
    }
}

/// Frame rate advertised in a head unit's `VideoConfig`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VideoFps {
    /// 30 fps (wire value 1).
    Fps30,
    /// 60 fps (wire value 2).
    Fps60,
    /// Unrecognized or `NONE` wire frame rate value.
    Unknown(i32),
}

impl VideoFps {
    /// Parses a raw protobuf `VideoFPS.Enum` wire integer.
    #[must_use]
    pub const fn from_wire(raw: i32) -> Self {
        match raw {
            1 => Self::Fps30,
            2 => Self::Fps60,
            other => Self::Unknown(other),
        }
    }

    /// Returns the numeric frame rate in frames per second, if known.
    #[must_use]
    pub const fn as_u32(self) -> Option<u32> {
        match self {
            Self::Fps30 => Some(30),
            Self::Fps60 => Some(60),
            Self::Unknown(_) => None,
        }
    }
}

/// Plain Rust representation of one advertised video configuration.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoConfigInfo {
    /// Target video resolution.
    pub resolution: VideoResolution,
    /// Target frame rate.
    pub fps: VideoFps,
    /// Horizontal margin in pixels.
    pub margin_width: u32,
    /// Vertical margin in pixels.
    pub margin_height: u32,
    /// Display density in DPI.
    pub dpi: u32,
    /// Optional additional color/pixel depth value.
    pub additional_depth: Option<u32>,
}

/// Audio stream usage advertised on an audio [`ChannelType`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum AudioStreamType {
    /// Voice guidance / speech (`SPEECH`, 1).
    Speech,
    /// System sounds (`SYSTEM`, 2).
    System,
    /// Media audio (`MEDIA`, 3).
    Media,
    /// Alarm audio (`ALARM`, 4).
    Alarm,
    /// Unrecognized or `NONE` wire value.
    Unknown(i32),
}

impl AudioStreamType {
    /// Parses a raw protobuf `AudioType.Enum` wire integer.
    #[must_use]
    pub const fn from_wire(raw: i32) -> Self {
        match raw {
            1 => Self::Speech,
            2 => Self::System,
            3 => Self::Media,
            4 => Self::Alarm,
            other => Self::Unknown(other),
        }
    }
}

/// Advertised type of a channel in `SERVICE_DISCOVERY_RESPONSE`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ChannelType {
    /// Vehicle sensor channel.
    Sensor,
    /// Video projection output channel (`AVStreamType::VIDEO`).
    Video,
    /// Audio output channel (`AVStreamType::AUDIO`).
    Audio {
        /// Optional audio stream category (speech, system, media, alarm).
        audio_type: Option<AudioStreamType>,
    },
    /// Touch / hardware button input channel.
    Input,
    /// Microphone / audio input channel (`AVInputChannel`).
    AvInput,
    /// Bluetooth pairing channel.
    Bluetooth,
    /// Instrument cluster navigation turn-by-turn channel.
    Navigation,
    /// Media playback metadata channel.
    MediaInfo,
    /// OEM vendor extension channel (not opened by default).
    VendorExtension {
        /// Extension name advertised by the head unit.
        name: String,
    },
    /// Wireless projection setup channel.
    Wifi,
    /// Unrecognized channel descriptor.
    Unknown,
}

impl ChannelType {
    /// Returns `true` if the session should send `CHANNEL_OPEN_REQUEST` for
    /// this channel type during startup.
    #[must_use]
    pub const fn should_open(&self) -> bool {
        // TODO: verify against DHU: currently opens every advertised channel
        // except vendor-extension (and unknown descriptors).
        !matches!(self, Self::VendorExtension { .. } | Self::Unknown)
    }
}

/// Plain Rust description of one channel advertised by the head unit.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChannelInfo {
    /// Logical AAP channel id (`1..=255`).
    pub id: u8,
    /// Channel kind.
    pub kind: ChannelType,
    /// Video configurations advertised on this channel (populated for video channels).
    pub video_configs: Vec<VideoConfigInfo>,
}

/// Plain Rust summary parsed from the head unit's `SERVICE_DISCOVERY_RESPONSE`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HeadUnitInfo {
    /// Head unit display name (`head_unit_name`).
    pub name: String,
    /// Vehicle model (`car_model`).
    pub car_model: String,
    /// Vehicle model year (`car_year`).
    pub car_year: String,
    /// Vehicle serial identifier (`car_serial`).
    pub car_serial: String,
    /// Whether the vehicle is left-hand drive (`left_hand_drive_vehicle`).
    pub left_hand_drive: bool,
    /// Head unit manufacturer (`headunit_manufacturer`).
    pub manufacturer: String,
    /// Head unit model (`headunit_model`).
    pub model: String,
    /// Head unit software build (`sw_build`).
    pub sw_build: String,
    /// Head unit software version (`sw_version`).
    pub sw_version: String,
    /// Whether the head unit can play native media during voice recognition.
    pub can_play_native_media_during_vr: bool,
    /// Optional flag indicating the head unit hides the clock overlay.
    pub hide_clock: Option<bool>,
    /// Channels advertised by the head unit.
    pub channels: Vec<ChannelInfo>,
}

impl HeadUnitInfo {
    /// Returns the first advertised video channel, if any.
    #[must_use]
    pub fn video_channel(&self) -> Option<&ChannelInfo> {
        self.channels
            .iter()
            .find(|ch| matches!(ch.kind, ChannelType::Video))
    }

    /// Returns the video configs of the first advertised video channel, or an
    /// empty slice if none was advertised.
    #[must_use]
    pub fn video_configs(&self) -> &[VideoConfigInfo] {
        self.video_channel()
            .map_or(&[], |ch| ch.video_configs.as_slice())
    }
}

/// Open state of one requested channel tracked by [`Session`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ChannelState {
    /// `CHANNEL_OPEN_REQUEST` sent; awaiting `CHANNEL_OPEN_RESPONSE`.
    Opening,
    /// Head unit answered `OK`.
    Open,
    /// Head unit answered `FAIL` (or another non-OK status).
    Failed,
}

#[derive(Debug, Clone)]
struct TrackedChannel {
    kind: ChannelType,
    state: ChannelState,
}

#[derive(Debug, Clone, Copy)]
struct PendingPing {
    timestamp: i64,
    deadline: Instant,
}

/// Sans-I/O Android Auto Protocol session state machine.
pub struct Session {
    config: SessionConfig,
    backend: Arc<dyn TlsBackend>,
    tls: SharedTls,
    state: SessionState,
    tls_installed: bool,
    negotiated_version: Option<(u16, u16)>,
    head_unit: Option<HeadUnitInfo>,
    channels: BTreeMap<u8, TrackedChannel>,
    ready_at: Option<Instant>,
    next_ping_at: Option<Instant>,
    pending_ping: Option<PendingPing>,
    shutdown_deadline: Option<Instant>,
}

impl fmt::Debug for Session {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Session")
            .field("state", &self.state)
            .field("identity_index", &self.config.identity_index)
            .field("tls_installed", &self.tls_installed)
            .field("negotiated_version", &self.negotiated_version)
            .field("channels", &self.channels)
            .finish()
    }
}

impl Session {
    /// Creates a new [`Session`] in [`SessionState::AwaitingVersion`].
    #[must_use]
    pub fn new(config: SessionConfig, backend: Arc<dyn TlsBackend>, tls: SharedTls) -> Self {
        Self {
            config,
            backend,
            tls,
            state: SessionState::AwaitingVersion,
            tls_installed: false,
            negotiated_version: None,
            head_unit: None,
            channels: BTreeMap::new(),
            ready_at: None,
            next_ping_at: None,
            pending_ping: None,
            shutdown_deadline: None,
        }
    }

    /// Returns the current [`SessionState`].
    #[must_use]
    pub const fn state(&self) -> SessionState {
        self.state
    }

    /// Returns the session configuration.
    #[must_use]
    pub const fn config(&self) -> &SessionConfig {
        &self.config
    }

    /// Returns the negotiated `(major, minor)` AAP version, if version
    /// exchange succeeded.
    #[must_use]
    pub const fn negotiated_version(&self) -> Option<(u16, u16)> {
        self.negotiated_version
    }

    /// Returns the parsed [`HeadUnitInfo`], if service discovery completed.
    #[must_use]
    pub const fn head_unit(&self) -> Option<&HeadUnitInfo> {
        self.head_unit.as_ref()
    }

    /// Returns the current [`ChannelState`] of a requested channel, if tracked.
    #[must_use]
    pub fn channel_state(&self, channel: u8) -> Option<ChannelState> {
        self.channels.get(&channel).map(|ch| ch.state)
    }

    /// Processes a single [`SessionInput`] at caller-provided time `now` and
    /// returns any resulting [`SessionOutput`]s.
    ///
    /// Malformed payloads and out-of-state messages return a [`SessionError`]
    /// and never panic.
    pub fn handle(
        &mut self,
        input: SessionInput,
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        match input {
            SessionInput::Message(msg) => self.handle_message(msg, now),
            SessionInput::Tick => Ok(self.handle_tick(now)),
            SessionInput::Shutdown => Ok(self.handle_local_shutdown(now)),
        }
    }

    fn handle_message(
        &mut self,
        msg: framing::Message,
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        match self.state {
            SessionState::AwaitingVersion => self.on_message_awaiting_version(msg),
            SessionState::TlsHandshake => self.on_message_tls_handshake(msg),
            SessionState::AwaitingAuthComplete => self.on_message_awaiting_auth_complete(msg),
            SessionState::ServiceDiscovery => self.on_message_service_discovery(msg, now),
            SessionState::OpeningChannels => self.on_message_opening_channels(msg, now),
            SessionState::Ready => self.on_message_ready(msg, now),
            SessionState::ShuttingDown => self.on_message_shutting_down(msg),
            SessionState::Closed => {
                let id = peek_msg_id(&msg.payload)?;
                Err(SessionError::UnexpectedMessage {
                    state: SessionState::Closed,
                    id,
                })
            }
        }
    }

    fn on_message_awaiting_version(
        &mut self,
        msg: framing::Message,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        if msg.channel != CONTROL_CHANNEL_ID {
            let id = peek_msg_id(&msg.payload)?;
            return Err(SessionError::UnexpectedMessage {
                state: self.state,
                id,
            });
        }
        if msg.flags.encrypted {
            let id = peek_msg_id(&msg.payload)?;
            return Err(SessionError::UnexpectedMessage {
                state: self.state,
                id,
            });
        }

        let decoded = control::decode(&msg.payload)?;
        match decoded {
            ControlMessage::VersionRequest { major, minor } => {
                let mut outputs = Vec::new();
                // TODO: verify against DHU: accept HU major 1 and echo HU's minor
                // with status 0x0000; otherwise answer 1.0 with status 0xFFFF and close.
                if major == SUPPORTED_MAJOR_VERSION {
                    self.negotiated_version = Some((SUPPORTED_MAJOR_VERSION, minor));
                    outputs.push(SessionOutput::Send(control_outgoing(
                        ControlMessage::VersionResponse {
                            major: SUPPORTED_MAJOR_VERSION,
                            minor,
                            status: VersionStatus::Match,
                        },
                        false,
                    )));
                    self.transition_to(SessionState::TlsHandshake, &mut outputs);
                } else {
                    outputs.push(SessionOutput::Send(control_outgoing(
                        ControlMessage::VersionResponse {
                            major: SUPPORTED_MAJOR_VERSION,
                            minor: FALLBACK_MINOR_VERSION,
                            status: VersionStatus::Mismatch,
                        },
                        false,
                    )));
                    self.close_with(CloseCause::VersionMismatch { major, minor }, &mut outputs);
                }
                Ok(outputs)
            }
            ControlMessage::Unknown { id, .. } => {
                log_unknown_message(self.state, msg.channel, id);
                Ok(Vec::new())
            }
            other => Err(SessionError::UnexpectedMessage {
                state: self.state,
                id: other.id(),
            }),
        }
    }

    fn on_message_tls_handshake(
        &mut self,
        msg: framing::Message,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        if msg.channel != CONTROL_CHANNEL_ID || msg.flags.encrypted {
            let id = peek_msg_id(&msg.payload)?;
            return Err(SessionError::UnexpectedMessage {
                state: self.state,
                id,
            });
        }

        let decoded = control::decode(&msg.payload)?;
        let tls_bytes = match decoded {
            ControlMessage::SslHandshake(bytes) => bytes,
            ControlMessage::Unknown { id, .. } => {
                log_unknown_message(self.state, msg.channel, id);
                return Ok(Vec::new());
            }
            other => {
                return Err(SessionError::UnexpectedMessage {
                    state: self.state,
                    id: other.id(),
                });
            }
        };

        let mut new_session = if !self.tls_installed {
            Some(self.backend.new_session(self.config.identity_index)?)
        } else {
            None
        };

        // Hold SharedTls only for the in-memory install / feed / take_outgoing calls.
        let step_result = {
            let mut guard = self.tls.lock().map_err(|_| TransportError::LockPoisoned)?;
            if let Some(created) = new_session.take() {
                *guard = Some(created);
                self.tls_installed = true;
            }
            let Some(tls_session) = guard.as_mut() else {
                return Err(SessionError::Transport(TransportError::NoTlsSession));
            };

            match tls_session.feed_handshake(&tls_bytes) {
                Ok(()) => {
                    let outgoing = tls_session.take_outgoing()?;
                    let still_handshaking = tls_session.is_handshaking();
                    Ok((outgoing, still_handshaking))
                }
                Err(TlsError::Alert { description }) => {
                    // Clear the failed TLS session so it cannot be reused.
                    *guard = None;
                    Err(HandshakeStepError::Alert { description })
                }
                Err(err) => {
                    *guard = None;
                    Err(HandshakeStepError::Tls(err))
                }
            }
        };

        let mut outputs = Vec::new();
        match step_result {
            Ok((outgoing, still_handshaking)) => {
                if !outgoing.is_empty() {
                    outputs.push(SessionOutput::Send(control_outgoing(
                        ControlMessage::SslHandshake(outgoing),
                        false,
                    )));
                }
                if !still_handshaking {
                    self.transition_to(SessionState::AwaitingAuthComplete, &mut outputs);
                }
                Ok(outputs)
            }
            Err(HandshakeStepError::Alert { description }) => {
                self.close_with(
                    CloseCause::TlsAlert {
                        identity_index: self.config.identity_index,
                        description,
                    },
                    &mut outputs,
                );
                Ok(outputs)
            }
            Err(HandshakeStepError::Tls(err)) => Err(SessionError::Tls(err)),
        }
    }

    fn on_message_awaiting_auth_complete(
        &mut self,
        msg: framing::Message,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        if msg.channel != CONTROL_CHANNEL_ID {
            let id = peek_msg_id(&msg.payload)?;
            return Err(SessionError::UnexpectedMessage {
                state: self.state,
                id,
            });
        }

        // AUTH_COMPLETE is accepted either plaintext or encrypted.
        let decoded = control::decode(&msg.payload)?;
        let indication = match decoded {
            ControlMessage::AuthComplete(ind) => ind,
            ControlMessage::Unknown { id, .. } => {
                log_unknown_message(self.state, msg.channel, id);
                return Ok(Vec::new());
            }
            other => {
                return Err(SessionError::UnexpectedMessage {
                    state: self.state,
                    id: other.id(),
                });
            }
        };

        // Require a completed TLS handshake and capture ClientHelloInfo.
        let client_hello = {
            let guard = self.tls.lock().map_err(|_| TransportError::LockPoisoned)?;
            let Some(tls_session) = guard.as_ref() else {
                return Err(SessionError::Tls(TlsError::HandshakeNotComplete));
            };
            if tls_session.is_handshaking() {
                return Err(SessionError::Tls(TlsError::HandshakeNotComplete));
            }
            tls_session.client_hello()
        };

        let mut outputs = Vec::new();
        if let Some(info) = client_hello {
            outputs.push(SessionOutput::Event(SessionEvent::ClientHello(info)));
        }

        if indication.status == wifi::AuthCompleteIndicationStatus::Ok as i32 {
            outputs.push(SessionOutput::Send(control_outgoing(
                ControlMessage::ServiceDiscoveryRequest(wifi::ServiceDiscoveryRequest {
                    device_name: self.config.device_name.clone(),
                    device_brand: self.config.device_brand.clone(),
                }),
                true,
            )));
            self.transition_to(SessionState::ServiceDiscovery, &mut outputs);
        } else {
            self.close_with(
                CloseCause::AuthFailed {
                    status: indication.status,
                },
                &mut outputs,
            );
        }

        Ok(outputs)
    }

    fn on_message_service_discovery(
        &mut self,
        msg: framing::Message,
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        require_encrypted(self.state, &msg)?;

        if msg.channel != CONTROL_CHANNEL_ID {
            let id = peek_msg_id(&msg.payload)?;
            return Err(SessionError::UnexpectedMessage {
                state: self.state,
                id,
            });
        }

        let decoded = control::decode(&msg.payload)?;
        match decoded {
            ControlMessage::ServiceDiscoveryResponse(resp) => {
                let info = parse_head_unit_info(&resp);
                let mut outputs = Vec::new();
                outputs.push(SessionOutput::Event(SessionEvent::HeadUnit(info.clone())));

                let mut to_open = Vec::new();
                self.channels.clear();
                for ch in &info.channels {
                    if !ch.kind.should_open() {
                        continue;
                    }
                    if self.channels.contains_key(&ch.id) {
                        tracing::warn!(
                            channel = ch.id,
                            "ignoring duplicate channel id in SERVICE_DISCOVERY_RESPONSE"
                        );
                        continue;
                    }
                    self.channels.insert(
                        ch.id,
                        TrackedChannel {
                            kind: ch.kind.clone(),
                            state: ChannelState::Opening,
                        },
                    );
                    to_open.push(ch.id);
                }

                self.head_unit = Some(info);

                if to_open.is_empty() {
                    self.enter_ready(now, &mut outputs);
                } else {
                    self.transition_to(SessionState::OpeningChannels, &mut outputs);
                    for channel_id in to_open {
                        outputs.push(SessionOutput::Send(OutgoingMessage {
                            channel: channel_id,
                            flags: MessageFlags::new(true, true),
                            priority: Priority::Control,
                            payload: control::encode(&ControlMessage::ChannelOpenRequest(
                                wifi::ChannelOpenRequest {
                                    priority: DEFAULT_CHANNEL_OPEN_PRIORITY,
                                    channel_id: i32::from(channel_id),
                                },
                            )),
                        }));
                    }
                }

                Ok(outputs)
            }
            ControlMessage::PingRequest(req) => Ok(vec![SessionOutput::Send(control_outgoing(
                ControlMessage::PingResponse(wifi::PingResponse {
                    timestamp: req.timestamp,
                }),
                true,
            ))]),
            ControlMessage::ShutdownRequest(req) => Ok(self.handle_peer_shutdown(req.reason)),
            ControlMessage::Unknown { id, .. } => {
                log_unknown_message(self.state, msg.channel, id);
                Ok(Vec::new())
            }
            other => Err(SessionError::UnexpectedMessage {
                state: self.state,
                id: other.id(),
            }),
        }
    }

    fn on_message_opening_channels(
        &mut self,
        msg: framing::Message,
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        require_encrypted(self.state, &msg)?;

        if msg.channel != CONTROL_CHANNEL_ID
            && !msg.flags.control
            && self
                .channels
                .get(&msg.channel)
                .is_some_and(|ch| ch.state == ChannelState::Open)
        {
            let id = peek_msg_id(&msg.payload)?;
            tracing::debug!(
                channel = msg.channel,
                id = format_args!("0x{id:04x}"),
                len = msg.payload.len(),
                "ignoring channel-specific message on already-open channel while OpeningChannels"
            );
            return Ok(Vec::new());
        }

        let decoded = control::decode(&msg.payload)?;
        if msg.channel == CONTROL_CHANNEL_ID {
            return match decoded {
                ControlMessage::PingRequest(req) => {
                    Ok(vec![SessionOutput::Send(control_outgoing(
                        ControlMessage::PingResponse(wifi::PingResponse {
                            timestamp: req.timestamp,
                        }),
                        true,
                    ))])
                }
                ControlMessage::ShutdownRequest(req) => Ok(self.handle_peer_shutdown(req.reason)),
                ControlMessage::Unknown { id, .. } => {
                    log_unknown_message(self.state, msg.channel, id);
                    Ok(Vec::new())
                }
                other => Err(SessionError::UnexpectedMessage {
                    state: self.state,
                    id: other.id(),
                }),
            };
        }

        match decoded {
            ControlMessage::ChannelOpenResponse(resp) => {
                let Some(tracked) = self.channels.get_mut(&msg.channel) else {
                    return Err(SessionError::UnexpectedMessage {
                        state: self.state,
                        id: msg_id::CHANNEL_OPEN_RESPONSE,
                    });
                };
                if tracked.state != ChannelState::Opening {
                    return Err(SessionError::UnexpectedMessage {
                        state: self.state,
                        id: msg_id::CHANNEL_OPEN_RESPONSE,
                    });
                }

                let mut outputs = Vec::new();
                if resp.status == wifi::status::Enum::Ok as i32 {
                    tracked.state = ChannelState::Open;
                    outputs.push(SessionOutput::Event(SessionEvent::ChannelOpened {
                        channel: msg.channel,
                    }));
                } else {
                    tracked.state = ChannelState::Failed;
                    let is_video = matches!(tracked.kind, ChannelType::Video);
                    outputs.push(SessionOutput::Event(SessionEvent::ChannelFailed {
                        channel: msg.channel,
                    }));
                    if is_video {
                        self.close_with(
                            CloseCause::VideoChannelFailed {
                                channel: msg.channel,
                            },
                            &mut outputs,
                        );
                        return Ok(outputs);
                    }
                }

                let all_answered = self
                    .channels
                    .values()
                    .all(|ch| ch.state != ChannelState::Opening);
                if all_answered {
                    self.enter_ready(now, &mut outputs);
                }
                Ok(outputs)
            }
            ControlMessage::Unknown { id, .. } => {
                log_unknown_message(self.state, msg.channel, id);
                Ok(Vec::new())
            }
            other => Err(SessionError::UnexpectedMessage {
                state: self.state,
                id: other.id(),
            }),
        }
    }

    fn on_message_ready(
        &mut self,
        msg: framing::Message,
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        require_encrypted(self.state, &msg)?;

        // Channel-specific non-control messages (video, audio, input, sensor)
        // are not handled in this PR; log and ignore rather than mis-decoding
        // overlapping channel-local ids (e.g. AV_MEDIA_INDICATION 0x0001).
        if msg.channel != CONTROL_CHANNEL_ID && !msg.flags.control {
            let id = peek_msg_id(&msg.payload)?;
            tracing::debug!(
                channel = msg.channel,
                id = format_args!("0x{id:04x}"),
                len = msg.payload.len(),
                "ignoring unhandled channel-specific message while Ready"
            );
            return Ok(Vec::new());
        }

        let decoded = control::decode(&msg.payload)?;
        if msg.channel != CONTROL_CHANNEL_ID {
            return match decoded {
                ControlMessage::Unknown { id, .. } => {
                    log_unknown_message(self.state, msg.channel, id);
                    Ok(Vec::new())
                }
                other => Err(SessionError::UnexpectedMessage {
                    state: self.state,
                    id: other.id(),
                }),
            };
        }

        match decoded {
            ControlMessage::PingRequest(req) => Ok(vec![SessionOutput::Send(control_outgoing(
                ControlMessage::PingResponse(wifi::PingResponse {
                    timestamp: req.timestamp,
                }),
                true,
            ))]),
            ControlMessage::PingResponse(resp) => {
                match self.pending_ping {
                    Some(pending) if pending.timestamp == resp.timestamp => {
                        self.pending_ping = None;
                        self.next_ping_at = now.checked_add(self.config.ping_interval);
                    }
                    Some(pending) => {
                        tracing::warn!(
                            expected = pending.timestamp,
                            actual = resp.timestamp,
                            "ignoring PING_RESPONSE with mismatched timestamp"
                        );
                    }
                    None => {
                        tracing::debug!(
                            timestamp = resp.timestamp,
                            "ignoring unsolicited PING_RESPONSE"
                        );
                    }
                }
                Ok(Vec::new())
            }
            ControlMessage::ShutdownRequest(req) => Ok(self.handle_peer_shutdown(req.reason)),
            ControlMessage::Unknown { id, .. } => {
                log_unknown_message(self.state, msg.channel, id);
                Ok(Vec::new())
            }
            other => Err(SessionError::UnexpectedMessage {
                state: self.state,
                id: other.id(),
            }),
        }
    }

    fn on_message_shutting_down(
        &mut self,
        msg: framing::Message,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        require_encrypted(self.state, &msg)?;

        if msg.channel != CONTROL_CHANNEL_ID {
            let id = peek_msg_id(&msg.payload)?;
            tracing::debug!(
                channel = msg.channel,
                id = format_args!("0x{id:04x}"),
                "ignoring in-flight non-control message while ShuttingDown"
            );
            return Ok(Vec::new());
        }

        let decoded = control::decode(&msg.payload)?;
        match decoded {
            ControlMessage::ShutdownResponse(_) => {
                let mut outputs = Vec::new();
                self.close_with(CloseCause::LocalShutdown, &mut outputs);
                Ok(outputs)
            }
            ControlMessage::ShutdownRequest(req) => Ok(self.handle_peer_shutdown(req.reason)),
            other => {
                tracing::debug!(
                    id = format_args!("0x{:04x}", other.id()),
                    "ignoring in-flight control message while ShuttingDown"
                );
                Ok(Vec::new())
            }
        }
    }

    fn handle_tick(&mut self, now: Instant) -> Vec<SessionOutput> {
        let mut outputs = Vec::new();
        match self.state {
            SessionState::Ready => {
                if let Some(pending) = self.pending_ping {
                    if now >= pending.deadline {
                        self.close_with(CloseCause::PingTimeout, &mut outputs);
                    }
                } else if self.next_ping_at.is_some_and(|next| now >= next) {
                    // TODO: verify against DHU whether PingRequest.timestamp is
                    // expected in microseconds or milliseconds (currently
                    // elapsed microseconds since entering Ready).
                    let elapsed = self
                        .ready_at
                        .map_or(Duration::ZERO, |start| now.saturating_duration_since(start));
                    let timestamp = i64::try_from(elapsed.as_micros()).unwrap_or(i64::MAX);
                    let deadline = now.checked_add(self.config.ping_timeout).unwrap_or(now);

                    self.pending_ping = Some(PendingPing {
                        timestamp,
                        deadline,
                    });
                    self.next_ping_at = None;

                    outputs.push(SessionOutput::Send(control_outgoing(
                        ControlMessage::PingRequest(wifi::PingRequest { timestamp }),
                        true,
                    )));
                }
            }
            SessionState::ShuttingDown => {
                if self
                    .shutdown_deadline
                    .is_some_and(|deadline| now >= deadline)
                {
                    self.close_with(CloseCause::ShutdownTimeout, &mut outputs);
                }
            }
            SessionState::AwaitingVersion
            | SessionState::TlsHandshake
            | SessionState::AwaitingAuthComplete
            | SessionState::ServiceDiscovery
            | SessionState::OpeningChannels
            | SessionState::Closed => {}
        }
        outputs
    }

    fn handle_local_shutdown(&mut self, now: Instant) -> Vec<SessionOutput> {
        let mut outputs = Vec::new();
        match self.state {
            SessionState::Closed | SessionState::ShuttingDown => {}
            SessionState::AwaitingVersion
            | SessionState::TlsHandshake
            | SessionState::AwaitingAuthComplete => {
                self.close_with(CloseCause::LocalShutdown, &mut outputs);
            }
            SessionState::ServiceDiscovery
            | SessionState::OpeningChannels
            | SessionState::Ready => {
                self.pending_ping = None;
                self.next_ping_at = None;
                self.shutdown_deadline = now.checked_add(self.config.shutdown_timeout);

                outputs.push(SessionOutput::Send(control_outgoing(
                    ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
                        reason: wifi::shutdown_reason::Enum::Quit as i32,
                    }),
                    true,
                )));
                self.transition_to(SessionState::ShuttingDown, &mut outputs);
            }
        }
        outputs
    }

    fn handle_peer_shutdown(&mut self, reason: i32) -> Vec<SessionOutput> {
        let mut outputs = Vec::new();
        outputs.push(SessionOutput::Send(control_outgoing(
            ControlMessage::ShutdownResponse(wifi::ShutdownResponse {}),
            true,
        )));
        self.close_with(CloseCause::PeerShutdown { reason }, &mut outputs);
        outputs
    }

    fn enter_ready(&mut self, now: Instant, outputs: &mut Vec<SessionOutput>) {
        self.ready_at = Some(now);
        self.pending_ping = None;
        self.next_ping_at = now.checked_add(self.config.ping_interval);
        self.transition_to(SessionState::Ready, outputs);
    }

    fn transition_to(&mut self, next: SessionState, outputs: &mut Vec<SessionOutput>) {
        self.state = next;
        outputs.push(SessionOutput::Event(SessionEvent::StateChanged(next)));
    }

    fn close_with(&mut self, cause: CloseCause, outputs: &mut Vec<SessionOutput>) {
        self.pending_ping = None;
        self.next_ping_at = None;
        self.shutdown_deadline = None;
        self.transition_to(SessionState::Closed, outputs);
        outputs.push(SessionOutput::Event(SessionEvent::Closed(cause.clone())));
        outputs.push(SessionOutput::Close(cause));
    }
}

enum HandshakeStepError {
    Alert { description: String },
    Tls(TlsError),
}

fn control_outgoing(msg: ControlMessage, encrypted: bool) -> OutgoingMessage {
    // TODO: verify against DHU: channel 0 control messages use control=false
    // (MESSAGE_TYPE_SPECIFIC), while CHANNEL_OPEN_REQUEST on non-zero channels
    // sets control=true.
    OutgoingMessage {
        channel: CONTROL_CHANNEL_ID,
        flags: MessageFlags::new(false, encrypted),
        priority: Priority::Control,
        payload: control::encode(&msg),
    }
}

fn peek_msg_id(payload: &[u8]) -> Result<u16, SessionError> {
    let [hi, lo, ..] = payload else {
        return Err(SessionError::Decode {
            id: None,
            detail: format!(
                "message shorter than 2-byte message id ({} bytes)",
                payload.len()
            ),
        });
    };
    Ok(u16::from_be_bytes([*hi, *lo]))
}

fn require_encrypted(state: SessionState, msg: &framing::Message) -> Result<(), SessionError> {
    if msg.flags.encrypted {
        return Ok(());
    }
    let id = peek_msg_id(&msg.payload)?;
    Err(SessionError::UnencryptedMessage {
        state,
        channel: msg.channel,
        id,
    })
}

fn log_unknown_message(state: SessionState, channel: u8, id: u16) {
    tracing::warn!(
        state = %state,
        channel,
        id = format_args!("0x{id:04x}"),
        "ignoring unknown control message id"
    );
}

fn parse_head_unit_info(resp: &wifi::ServiceDiscoveryResponse) -> HeadUnitInfo {
    let mut channels = Vec::with_capacity(resp.channels.len());
    for desc in &resp.channels {
        let Ok(id) = u8::try_from(desc.channel_id) else {
            tracing::warn!(
                channel_id = desc.channel_id,
                "ignoring channel descriptor with out-of-range channel_id"
            );
            continue;
        };
        if id == CONTROL_CHANNEL_ID {
            tracing::warn!("ignoring channel descriptor for reserved control channel 0");
            continue;
        }
        let (kind, video_configs) = parse_channel_descriptor(desc);
        channels.push(ChannelInfo {
            id,
            kind,
            video_configs,
        });
    }

    HeadUnitInfo {
        name: resp.head_unit_name.clone(),
        car_model: resp.car_model.clone(),
        car_year: resp.car_year.clone(),
        car_serial: resp.car_serial.clone(),
        left_hand_drive: resp.left_hand_drive_vehicle,
        manufacturer: resp.headunit_manufacturer.clone(),
        model: resp.headunit_model.clone(),
        sw_build: resp.sw_build.clone(),
        sw_version: resp.sw_version.clone(),
        can_play_native_media_during_vr: resp.can_play_native_media_during_vr,
        hide_clock: resp.hide_clock,
        channels,
    }
}

fn parse_channel_descriptor(desc: &wifi::ChannelDescriptor) -> (ChannelType, Vec<VideoConfigInfo>) {
    if desc.sensor_channel.is_some() {
        return (ChannelType::Sensor, Vec::new());
    }
    if let Some(ref av) = desc.av_channel {
        if av.stream_type == wifi::av_stream_type::Enum::Video as i32 {
            let video_configs = av
                .video_configs
                .iter()
                .map(|cfg| VideoConfigInfo {
                    resolution: VideoResolution::from_wire(cfg.video_resolution),
                    fps: VideoFps::from_wire(cfg.video_fps),
                    margin_width: cfg.margin_width,
                    margin_height: cfg.margin_height,
                    dpi: cfg.dpi,
                    additional_depth: cfg.additional_depth,
                })
                .collect();
            return (ChannelType::Video, video_configs);
        }
        if av.stream_type == wifi::av_stream_type::Enum::Audio as i32 {
            return (
                ChannelType::Audio {
                    audio_type: av.audio_type.map(AudioStreamType::from_wire),
                },
                Vec::new(),
            );
        }
        return (ChannelType::Unknown, Vec::new());
    }
    if desc.input_channel.is_some() {
        return (ChannelType::Input, Vec::new());
    }
    if desc.av_input_channel.is_some() {
        return (ChannelType::AvInput, Vec::new());
    }
    if desc.bluetooth_channel.is_some() {
        return (ChannelType::Bluetooth, Vec::new());
    }
    if desc.navigation_channel.is_some() {
        return (ChannelType::Navigation, Vec::new());
    }
    if desc.media_info_channel.is_some() {
        return (ChannelType::MediaInfo, Vec::new());
    }
    if let Some(ref vendor) = desc.vendor_extension_channel {
        return (
            ChannelType::VendorExtension {
                name: vendor.name.clone(),
            },
            Vec::new(),
        );
    }
    if desc.wifi_channel.is_some() {
        return (ChannelType::Wifi, Vec::new());
    }
    (ChannelType::Unknown, Vec::new())
}
