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
use bytes::Bytes;

use crate::av::{self, AvMessage};
use crate::control::{self, CONTROL_CHANNEL_ID, ControlMessage, VersionStatus, msg_id};
use crate::driver_display::{self, DriverDisplay, DriverDisplayEvent};
use crate::error::{SessionError, TlsError, TransportError};
use crate::framing::{self, MessageFlags};
use crate::input::{self, InputMessage, KeyInput, TouchInput};
use crate::navigation::{self, Arrival, NavigationClaim, NavigationFocus, Turn, TurnDistance};
use crate::sensor::{self, SensorKind, SensorMessage};
use crate::tls::{ClientHelloInfo, TlsBackend};
use crate::transport::{CloseReason, SharedTls};
use crate::video::{VideoChannel, VideoRejectReason, VideoState};
use crate::video_stats::{Report, VideoStats};
use crate::wire_fields::{channel_descriptor_bytes, channel_descriptor_field_numbers, hex};
use crate::writer::{OutgoingMessage, Priority};

// No version is refused, because Google's phone app doesn't refuse any either.
// A 1.x request is echoed (confirmed with DHU 2.0, which requests 1.7 and
// accepts 1.7). A newer one gets 6.1, which is what the phone app's 2026
// releases answer to 6.1; an older one gets 1.7.
// See https://github.com/andreknieriem/open-headunit/pull/1220.
const LEGACY_MAJOR_VERSION: u16 = 1;
const NEWEST_LEGACY_VERSION: (u16, u16) = (1, 7);
const NEWEST_VERSION: (u16, u16) = (6, 1);
/// The first version whose head units take turns as [`navigation::turn`] and
/// [`navigation::turn_distance`]. Older ones have other messages for them.
const FIRST_TURN_VERSION: (u16, u16) = (1, 6);
/// How often the next turn is sent, unless the head unit asks for less.
const TURN_INTERVAL: Duration = Duration::from_secs(1);

// Head units that ask for this major version or newer don't acknowledge media.
const ACKLESS_MAJOR_VERSION: u16 = 6;

// Confirmed with DHU 2.0: priority 0 is accepted for sensor, input, audio,
// mic and video channels.
const DEFAULT_CHANNEL_OPEN_PRIORITY: i32 = 0;

// DHU 2.0 pings us every second and answered our 5 s pings in under 10 ms.
// Shutdown timeout not yet exercised against a real head unit.
const DEFAULT_PING_INTERVAL: Duration = Duration::from_secs(5);
const DEFAULT_PING_TIMEOUT: Duration = Duration::from_secs(10);
const DEFAULT_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(3);

// What head units (including Google's DHU) send in AUTH_COMPLETE when they
// reject the phone's certificate.
const AUTH_STATUS_CERT_REJECTED: i32 = -3;

// How long to wait for every CHANNEL_OPEN_RESPONSE before carrying on without
// the channels that stayed silent. Not yet measured against a real head unit;
// the DHU answers all of them within milliseconds.
const CHANNEL_OPEN_TIMEOUT: Duration = Duration::from_secs(3);

// How long the whole setup may take, from the head unit's version request to
// its answer to the video setup. More than the 10 s under which the app counts
// a session as short and, after three in a row, stops waiting for the car
// (`WaitForCar.kt`).
const SETUP_TIMEOUT: Duration = Duration::from_secs(15);

// How long the head unit may leave the request for its screen unanswered
// before that is logged.
const VIDEO_FOCUS_WARNING: Duration = Duration::from_secs(5);

// How long the video window may stay full before it is reported as stalled.
const VIDEO_STALL_WARNING: Duration = Duration::from_secs(2);

// `display_type` of the screen behind the steering wheel.
const DISPLAY_TYPE_CLUSTER: u32 = 1;

/// Configuration for a [`Session`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionConfig {
    /// Device name sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_name: String,
    /// Device brand sent in `SERVICE_DISCOVERY_REQUEST`.
    pub device_brand: String,
    /// Zero-based index into the [`TlsBackend`]'s imported phone identities.
    pub identity_index: usize,
    /// Zero-based index into the video channel's advertised `video_configs`
    /// sent in `START_INDICATION`. If rustauto doesn't know that one's size or
    /// frame rate, it takes the first one it does know.
    pub video_config_index: usize,
    /// Interval between phone-initiated `PING_REQUEST` messages while `Ready`.
    pub ping_interval: Duration,
    /// Maximum time to wait for a `PING_RESPONSE` before closing the session.
    pub ping_timeout: Duration,
    /// Maximum time to wait for a `SHUTDOWN_RESPONSE` after phone-initiated shutdown.
    pub shutdown_timeout: Duration,
    /// Hardware keys (Android key codes) to ask the head unit for, such as
    /// [`input::WHEEL_KEYCODES`]. Only the ones its input channel lists are
    /// bound ([`input::keys_to_bind`]); empty binds none, leaving every key
    /// with the car.
    pub keycodes: Vec<u32>,
    /// Whether the video source can send H.265 to a head unit that asks for
    /// it. If not, a config for H.264 is used, if there is one.
    pub h265: bool,
    /// Whether to use the driver display too, if the head unit offers one
    /// ([`HeadUnitInfo::driver_display_channel`]). Otherwise it's left to the
    /// car.
    pub driver_display: bool,
    /// Cars whose own [`Self::keycodes`] and [`Self::driver_display`] replace
    /// the two above, picked once the head unit has said which car it is.
    pub car_options: Vec<CarOptions>,
}

/// What one car ([`HeadUnitInfo::identity`]) is asked for.
#[derive(Clone, PartialEq, Eq)]
pub struct CarOptions {
    /// The car's [`HeadUnitInfo::identity`].
    pub identity: String,
    /// Its [`SessionConfig::keycodes`].
    pub keycodes: Vec<u32>,
    /// Its [`SessionConfig::driver_display`].
    pub driver_display: bool,
}

/// Leaves out the identity, which holds the car's serial number, so that a
/// logged configuration doesn't.
impl std::fmt::Debug for CarOptions {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("CarOptions")
            .field("keycodes", &self.keycodes)
            .field("driver_display", &self.driver_display)
            .finish_non_exhaustive()
    }
}

impl Default for SessionConfig {
    fn default() -> Self {
        Self {
            device_name: "rustauto".to_owned(),
            device_brand: "rustauto".to_owned(),
            identity_index: 0,
            video_config_index: 0,
            ping_interval: DEFAULT_PING_INTERVAL,
            ping_timeout: DEFAULT_PING_TIMEOUT,
            shutdown_timeout: DEFAULT_SHUTDOWN_TIMEOUT,
            keycodes: Vec::new(),
            h265: false,
            driver_display: false,
            car_options: Vec::new(),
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
    /// Submit an encoded H.264 or H.265 Annex B access unit or codec config
    /// to the active video channel.
    VideoFrame {
        /// Raw Annex B payload (SPS/PPS when `codec_config` is `true`, otherwise one access unit).
        data: Bytes,
        /// Monotonic presentation timestamp in microseconds (unused for `codec_config`).
        timestamp_us: u64,
        /// `true` to send as `AV_MEDIA_INDICATION` without consuming a credit;
        /// `false` to send as `AV_MEDIA_WITH_TIMESTAMP_INDICATION` consuming one credit.
        codec_config: bool,
    },
    /// [`Self::VideoFrame`] for the driver display
    /// ([`SessionConfig::driver_display`]).
    DriverDisplayFrame {
        /// Raw Annex B payload, as for [`Self::VideoFrame`].
        data: Bytes,
        /// Monotonic presentation timestamp in microseconds.
        timestamp_us: u64,
        /// Whether it's codec config rather than a frame.
        codec_config: bool,
    },
    /// The transport finished writing a [`Self::VideoFrame`] or
    /// [`Self::DriverDisplayFrame`]. It says so for every one, in order; the
    /// session only needs it when the head unit doesn't acknowledge frames.
    VideoWritten {
        /// The video channel it went to.
        channel: u8,
    },
    /// Tell the head unit whether the phone navigates. Can come at any time:
    /// before `Ready` it's kept until then.
    Navigation(NavigationClaim),
    /// The phone's next turn and how far it is, or `None` without one. The
    /// head unit gets it again and again while [`NavigationClaim::Route`]
    /// holds, as Android Auto does, but no more often than it asked for.
    Turn(Option<Box<(Turn, TurnDistance)>>),
    /// The end of the phone's route, or `None` if it isn't known. Goes with
    /// [`Self::Turn`].
    Arrival(Option<Arrival>),
    /// Ask the head unit to show its own screen instead of rustauto's (the
    /// rail's exit button). The head unit answers with video focus loss, and
    /// gives focus back when the driver picks Android Auto again.
    ExitToNative,
    /// Ask the head unit to show rustauto again instead of its own screen:
    /// the way back from [`Self::ExitToNative`], or from a head unit that
    /// switched by itself. It answers with video focus, or keeps its screen.
    /// Ignored unless video is waiting for focus.
    ReturnFromNative,
    /// Get the picture back on a car screen that's stuck (the Restart picture
    /// button). While video is streaming, stop it and start it again with a
    /// new session id and a fresh keyframe; while the head unit is showing
    /// its own screen, ask for it back like [`Self::ReturnFromNative`]. The
    /// connection and everything else carry on. Ignored before the video
    /// channel is set up.
    RestartVideo,
    /// The phone's encoder for the main screen failed: restart the stream as
    /// [`Self::RestartVideo`] does, so a new encoder starts. Unlike that one
    /// it never asks for the screen, so it can't interrupt what the head unit
    /// shows of its own. Ignored unless video is streaming.
    RecoverVideo,
    /// [`Self::RecoverVideo`] for the driver display.
    RecoverDriverDisplay,
}

/// Reason a session ended.
#[derive(Debug, Clone)]
pub enum CloseCause {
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
    /// Configured video config index was not advertised by the head unit.
    VideoConfigUnavailable {
        /// Video channel id.
        channel: u8,
        /// Requested zero-based video config index.
        requested_index: usize,
        /// Number of video configs advertised by the head unit.
        available: usize,
    },
    /// Every video config the head unit advertised has a size rustauto doesn't
    /// know.
    VideoSizesUnknown {
        /// Raw `video_resolution` of each config, in order.
        resolutions: Vec<i32>,
    },
    /// Head unit rejected video channel setup (`AVChannelSetupResponse`).
    VideoSetupFailed {
        /// Video channel id.
        channel: u8,
        /// Raw `media_status` from `AVChannelSetupResponse`.
        status: i32,
    },
    /// Head unit asked for a session but didn't get through the setup in time.
    SetupTimeout {
        /// What the head unit still had to do.
        waiting_for: &'static str,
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

/// What kind of ending a [`CloseCause`] is, for the app to act on. The text of
/// the cause is only for display and logs.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SessionEnd {
    /// Something went wrong.
    Failed,
    /// The phone ended it, whether or not the head unit answered the goodbye.
    PhoneStopped,
    /// The head unit said goodbye.
    CarStopped,
    /// The cable came out, or the car was switched off.
    Disconnected,
    /// The head unit started over on the same connection.
    StartedOver,
}

impl SessionEnd {
    /// The number the app gets, the same as in `SessionEnd.kt`.
    #[must_use]
    pub const fn code(self) -> i32 {
        match self {
            Self::Failed => 0,
            Self::PhoneStopped => 1,
            Self::CarStopped => 2,
            Self::Disconnected => 3,
            Self::StartedOver => 4,
        }
    }
}

impl CloseCause {
    /// What kind of ending this is.
    #[must_use]
    pub const fn end(&self) -> SessionEnd {
        match self {
            Self::LocalShutdown | Self::ShutdownTimeout => SessionEnd::PhoneStopped,
            Self::PeerShutdown { .. } => SessionEnd::CarStopped,
            Self::Transport(CloseReason::Disconnected | CloseReason::Eof) => {
                SessionEnd::Disconnected
            }
            Self::Transport(CloseReason::StartedOver) => SessionEnd::StartedOver,
            _ => SessionEnd::Failed,
        }
    }

    /// Whether the head unit turned down the phone's certificate, so the next
    /// session should offer another one ([`next_identity`]).
    ///
    /// [`next_identity`]: crate::tls::rustls_backend::next_identity
    #[must_use]
    pub const fn certificate_rejected(&self) -> bool {
        matches!(self, Self::TlsAlert { .. } | Self::AuthFailed { .. })
    }
}

impl fmt::Display for CloseCause {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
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
            Self::VideoConfigUnavailable {
                channel,
                requested_index,
                available,
            } => write!(
                f,
                "video channel {channel} has no config at index {requested_index} (advertised {available})"
            ),
            Self::VideoSizesUnknown { resolutions } => write!(
                f,
                "head unit only offers video sizes rustauto doesn't know (resolution numbers {resolutions:?})"
            ),
            Self::VideoSetupFailed { channel, status } => {
                write!(f, "video channel {channel} setup failed (status={status})")
            }
            Self::SetupTimeout { waiting_for } => write!(
                f,
                "head unit stopped answering while connecting (no {waiting_for} within {} s)",
                SETUP_TIMEOUT.as_secs()
            ),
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
    /// Video focus was granted and `START_INDICATION` was sent.
    VideoStarted {
        /// Negotiated video configuration for the stream.
        config: VideoConfigInfo,
        /// Effective `max_unacked` credit window (`>= 1`).
        max_unacked: u32,
    },
    /// Video producer must supply a keyframe (IDR), preceded by codec config.
    KeyframeNeeded,
    /// Video focus was lost; producer must pause sending frames.
    VideoPaused,
    /// The head unit switched from rustauto to its own screen, by itself or
    /// because of [`SessionInput::ExitToNative`]. [`Self::VideoStarted`]
    /// follows when it gives the screen back.
    NativeScreen {
        /// The head unit says it's only for a moment ([`av::NATIVE_TRANSIENT`]).
        transient: bool,
    },
    /// Available video credit window (`max_unacked - in_flight`) changed.
    VideoWindow {
        /// Number of free credits currently available.
        available: u32,
    },
    /// A producer-submitted [`SessionInput::VideoFrame`] was rejected without
    /// closing the session.
    VideoFrameRejected {
        /// Why the frame was rejected.
        reason: VideoRejectReason,
    },
    /// News about the driver display ([`SessionConfig::driver_display`]).
    DriverDisplay(DriverDisplayEvent),
    /// A touch on the head unit's screen, in its touch screen's coordinates
    /// ([`HeadUnitInfo::touch_screen`]).
    Touch(TouchInput),
    /// Presses of the hardware keys bound with [`SessionConfig::keycodes`].
    Keys(KeyInput),
    /// The car switched between day and night (its light sensor or
    /// headlights), or reported it for the first time. Sent only when the
    /// value changes.
    NightMode {
        /// `true` at night.
        night: bool,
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
///
/// Wire values follow Android Auto's `VideoCodecResolutionType`
/// (`VIDEO_800x480 = 1` to `VIDEO_2160x3840 = 9`); 6 to 9 are portrait.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VideoResolution {
    /// 800x480 (wire value 1).
    R480p,
    /// 1280x720 (wire value 2).
    R720p,
    /// 1920x1080 (wire value 3).
    R1080p,
    /// 2560x1440 (wire value 4).
    R1440p,
    /// 3840x2160 (wire value 5).
    R2160p,
    /// Portrait 720x1280 (wire value 6).
    R720pPortrait,
    /// Portrait 1080x1920 (wire value 7).
    R1080pPortrait,
    /// Portrait 1440x2560 (wire value 8).
    R1440pPortrait,
    /// Portrait 2160x3840 (wire value 9).
    R2160pPortrait,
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
            5 => Self::R2160p,
            6 => Self::R720pPortrait,
            7 => Self::R1080pPortrait,
            8 => Self::R1440pPortrait,
            9 => Self::R2160pPortrait,
            other => Self::Unknown(other),
        }
    }

    /// Returns the raw wire value, the inverse of [`Self::from_wire`].
    #[must_use]
    pub const fn to_wire(self) -> i32 {
        match self {
            Self::R480p => 1,
            Self::R720p => 2,
            Self::R1080p => 3,
            Self::R1440p => 4,
            Self::R2160p => 5,
            Self::R720pPortrait => 6,
            Self::R1080pPortrait => 7,
            Self::R1440pPortrait => 8,
            Self::R2160pPortrait => 9,
            Self::Unknown(raw) => raw,
        }
    }

    /// Returns `(width, height)` in pixels, or `None` for an unknown value.
    #[must_use]
    pub const fn dimensions(self) -> Option<(u32, u32)> {
        match self {
            Self::R480p => Some((800, 480)),
            Self::R720p => Some((1280, 720)),
            Self::R1080p => Some((1920, 1080)),
            Self::R1440p => Some((2560, 1440)),
            Self::R2160p => Some((3840, 2160)),
            Self::R720pPortrait => Some((720, 1280)),
            Self::R1080pPortrait => Some((1080, 1920)),
            Self::R1440pPortrait => Some((1440, 2560)),
            Self::R2160pPortrait => Some((2160, 3840)),
            Self::Unknown(_) => None,
        }
    }
}

/// Frame rate advertised in a head unit's `VideoConfig`.
///
/// Android Auto's `VideoFrameRateType` numbers 60 fps as 1 and 30 fps as 2,
/// the reverse of the old aasdk proto this crate started from.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VideoFps {
    /// 30 fps (wire value 2).
    Fps30,
    /// 60 fps (wire value 1).
    Fps60,
    /// Unrecognized or `NONE` wire frame rate value.
    Unknown(i32),
}

impl VideoFps {
    /// Parses a raw protobuf `VideoFPS.Enum` wire integer.
    #[must_use]
    pub const fn from_wire(raw: i32) -> Self {
        match raw {
            1 => Self::Fps60,
            2 => Self::Fps30,
            other => Self::Unknown(other),
        }
    }

    /// The raw protobuf `VideoFPS.Enum` wire integer.
    #[must_use]
    pub const fn to_wire(self) -> i32 {
        match self {
            Self::Fps60 => 1,
            Self::Fps30 => 2,
            Self::Unknown(raw) => raw,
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

/// Video codec a head unit's `VideoConfig` asks for.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VideoCodec {
    /// H.264, also when the head unit doesn't say (wire value 3).
    H264,
    /// H.265 (wire value 7).
    H265,
    /// A codec rustauto can't send.
    Unknown(u32),
}

impl VideoCodec {
    /// Parses a raw `MediaCodecType` wire integer; `None` if it was left out.
    #[must_use]
    pub const fn from_wire(raw: Option<u32>) -> Self {
        match raw {
            None | Some(av::media_codec::VIDEO_H264_BP) => Self::H264,
            Some(av::media_codec::VIDEO_H265) => Self::H265,
            Some(other) => Self::Unknown(other),
        }
    }

    /// The raw `MediaCodecType` wire integer.
    #[must_use]
    pub const fn to_wire(self) -> u32 {
        match self {
            Self::H264 => av::media_codec::VIDEO_H264_BP,
            Self::H265 => av::media_codec::VIDEO_H265,
            Self::Unknown(raw) => raw,
        }
    }
}

/// How many pixels in from each side of the shown picture (the stream without
/// its margins) a head unit may cover with something of its own, such as the
/// gauges on a driver display. Zero if it doesn't say.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct CoveredEdges {
    /// From the left.
    pub left: u32,
    /// From the top.
    pub top: u32,
    /// From the right.
    pub right: u32,
    /// From the bottom.
    pub bottom: u32,
}

impl CoveredEdges {
    fn from_config(config: &wifi::VideoConfig) -> Self {
        config
            .ui_config
            .as_ref()
            .and_then(|ui| ui.content_insets.as_ref())
            .map_or_else(Self::default, |insets| Self {
                left: insets.left(),
                top: insets.top(),
                right: insets.right(),
                bottom: insets.bottom(),
            })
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
    /// How much of `margin_width` is left of the picture.
    pub margin_left: u32,
    /// How much of `margin_height` is above the picture.
    pub margin_top: u32,
    /// The edges of the shown picture the head unit draws over itself.
    pub covered: CoveredEdges,
    /// Display density in DPI.
    pub dpi: u32,
    /// Optional additional color/pixel depth value.
    pub additional_depth: Option<u32>,
    /// Codec the stream must be in.
    pub codec: VideoCodec,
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
    Navigation {
        /// How long the head unit wants between two updates.
        min_interval: Duration,
    },
    /// Media playback metadata channel.
    MediaInfo,
    /// OEM vendor extension channel (not opened by default).
    VendorExtension {
        /// Extension name advertised by the head unit.
        name: String,
    },
    /// Wireless projection setup channel.
    Wifi,
    /// Unrecognized channel descriptor. `detail` says what was seen (the
    /// raw AV stream type, or the descriptor's protobuf field numbers), so a
    /// log from a real head unit shows what to add support for.
    Unknown {
        /// Human-readable description of the unrecognized descriptor.
        detail: String,
    },
}

impl ChannelType {
    /// Returns `true` if the session should send `CHANNEL_OPEN_REQUEST` for
    /// this channel type during startup.
    #[must_use]
    pub const fn should_open(&self) -> bool {
        // Opens every advertised channel except vendor extensions, unknown
        // descriptors, and the Bluetooth and Wi-Fi setup channels. We never
        // drive pairing or wireless setup, and opening those channels on a
        // car can start flows on its side that then wait on us forever.
        !matches!(
            self,
            Self::VendorExtension { .. } | Self::Unknown { .. } | Self::Bluetooth | Self::Wifi
        )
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
    /// Which display a video channel is for (0 main, 1 instrument cluster,
    /// 2 auxiliary), if the head unit says.
    pub display_type: Option<u32>,
    /// The codec an audio channel takes (one of [`av::media_codec`]).
    pub audio_codec: Option<u32>,
    /// The touch screen touches are read against: the first one not marked
    /// secondary, or the first one if all are ([`ChannelInfo::touch_screens`]).
    pub touch_screen: Option<TouchScreenSize>,
    /// Every touch screen listed on an input channel, in the head unit's order.
    pub touch_screens: Vec<TouchScreenInfo>,
    /// Hardware keys (Android key codes) advertised on an input channel.
    pub keycodes: Vec<u32>,
    /// Sensors advertised on a sensor channel (empty for other channels).
    pub sensors: Vec<SensorKind>,
}

/// Size of the head unit's touch screen coordinate space, from its input
/// channel's `touch_screen_config`. Usually the visible part of the video
/// (the stream minus its margins).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct TouchScreenSize {
    /// Width in touch coordinates.
    pub width: u32,
    /// Height in touch coordinates.
    pub height: u32,
}

/// One touch screen listed on a head unit's input channel.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct TouchScreenInfo {
    /// Its coordinate space.
    pub size: TouchScreenSize,
    /// `TouchScreenType` wire value (1 capacitive, 2 resistive, 3 infrared), if sent.
    pub kind: Option<i32>,
    /// Whether the head unit marks it as a secondary screen.
    pub secondary: bool,
}

impl TouchScreenInfo {
    /// The screen touches are read against: the first one not marked
    /// secondary, or the first one if every screen is.
    #[must_use]
    pub fn primary(screens: &[Self]) -> Option<Self> {
        screens
            .iter()
            .find(|screen| !screen.secondary)
            .or_else(|| screens.first())
            .copied()
    }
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
    /// Tells this car apart from others, the same at every connection: what
    /// it says about its make, model, year, serial number and head unit,
    /// without control characters. Not for logs.
    #[must_use]
    pub fn identity(&self) -> String {
        [
            &self.manufacturer,
            &self.model,
            &self.car_model,
            &self.car_year,
            &self.car_serial,
        ]
        .map(|part| part.chars().filter(|c| !c.is_control()).collect::<String>())
        .join("|")
    }

    /// Returns the video channel of the main display, or the first one if
    /// none is marked as that.
    #[must_use]
    pub fn video_channel(&self) -> Option<&ChannelInfo> {
        let mut screens = self
            .channels
            .iter()
            .filter(|ch| matches!(ch.kind, ChannelType::Video));
        let first = screens.clone().next();
        screens
            .find(|ch| matches!(ch.display_type, None | Some(0)))
            .or(first)
    }

    /// Returns the video channel of the driver display (the instrument
    /// cluster), if the head unit offers one.
    #[must_use]
    pub fn driver_display_channel(&self) -> Option<&ChannelInfo> {
        let main = self.video_channel().map(|ch| ch.id);
        self.channels.iter().find(|ch| {
            matches!(ch.kind, ChannelType::Video)
                && ch.display_type == Some(DISPLAY_TYPE_CLUSTER)
                && main != Some(ch.id)
        })
    }

    /// Returns the hardware keys (Android key codes) of every input channel.
    #[must_use]
    pub fn keycodes(&self) -> Vec<u32> {
        self.channels
            .iter()
            .filter(|ch| matches!(ch.kind, ChannelType::Input))
            .flat_map(|ch| ch.keycodes.iter().copied())
            .collect()
    }

    /// Returns the touch screen size of the first input channel that has one.
    #[must_use]
    pub fn touch_screen(&self) -> Option<TouchScreenSize> {
        self.channels
            .iter()
            .filter(|ch| matches!(ch.kind, ChannelType::Input))
            .find_map(|ch| ch.touch_screen)
    }

    /// Every touch screen on the head unit's input channels, in order.
    #[must_use]
    pub fn touch_screens(&self) -> Vec<TouchScreenInfo> {
        self.channels
            .iter()
            .filter(|ch| matches!(ch.kind, ChannelType::Input))
            .flat_map(|ch| ch.touch_screens.iter().copied())
            .collect()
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

/// The channel for turn-by-turn data and its minimum interval, if it's open.
fn open_navigation_channel(channels: &BTreeMap<u8, TrackedChannel>) -> Option<(u8, Duration)> {
    channels.iter().find_map(|(&id, channel)| match channel {
        TrackedChannel {
            kind: ChannelType::Navigation { min_interval },
            state: ChannelState::Open,
        } => Some((id, *min_interval)),
        _ => None,
    })
}

#[derive(Debug, Clone, Copy)]
struct PendingPing {
    timestamp: i64,
    sent_at: Instant,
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
    /// Whether the version the head unit asked for has it acknowledge video.
    video_acks: bool,
    /// When the head unit last sent anything.
    last_heard: Option<Instant>,
    head_unit: Option<HeadUnitInfo>,
    channels: BTreeMap<u8, TrackedChannel>,
    video: Option<VideoChannel>,
    /// The driver display, once its channel was asked for.
    driver_display: Option<DriverDisplay>,
    /// What the app wants the head unit to know about navigation, and what
    /// it has been told.
    navigation: NavigationClaim,
    navigation_told: NavigationClaim,
    /// The next turn and the route's end, the turn it was last told, and when
    /// to tell it again.
    turn: Option<Box<(Turn, TurnDistance)>>,
    arrival: Option<Arrival>,
    turn_told: Option<Turn>,
    next_turn_at: Option<Instant>,
    ready_at: Option<Instant>,
    next_ping_at: Option<Instant>,
    pending_ping: Option<PendingPing>,
    /// When the head unit last sent anything other than a `PING_RESPONSE`.
    last_heard_at: Option<Instant>,
    shutdown_deadline: Option<Instant>,
    /// When the setup has to be over. `None` before the head unit's version
    /// request, which may take as long as it likes, and once setup is done.
    setup_deadline: Option<Instant>,
    /// When to stop waiting for unanswered `CHANNEL_OPEN_REQUEST`s.
    channel_open_deadline: Option<Instant>,
    /// Since when the request for the head unit's screen has been unanswered,
    /// and whether that was already logged.
    video_focus_asked_since: Option<Instant>,
    video_focus_silence_logged: bool,
    /// Since when the video window has been full, and whether that stall was
    /// already logged.
    video_full_since: Option<Instant>,
    video_stall_logged: bool,
    /// Frame, ACK and ping numbers for the periodic video log line.
    video_stats: VideoStats,
    night: Option<bool>,
}

impl fmt::Debug for Session {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Session")
            .field("state", &self.state)
            .field("identity_index", &self.config.identity_index)
            .field("tls_installed", &self.tls_installed)
            .field("negotiated_version", &self.negotiated_version)
            .field("channels", &self.channels)
            .field("video", &self.video)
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
            video_acks: true,
            last_heard: None,
            head_unit: None,
            channels: BTreeMap::new(),
            video: None,
            driver_display: None,
            navigation: NavigationClaim::None,
            navigation_told: NavigationClaim::None,
            turn: None,
            arrival: None,
            turn_told: None,
            next_turn_at: None,
            ready_at: None,
            next_ping_at: None,
            pending_ping: None,
            last_heard_at: None,
            shutdown_deadline: None,
            setup_deadline: None,
            channel_open_deadline: None,
            video_focus_asked_since: None,
            video_focus_silence_logged: false,
            video_full_since: None,
            video_stall_logged: false,
            video_stats: VideoStats::default(),
            night: None,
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

    /// Returns the active [`VideoChannel`] state machine once the video channel
    /// has opened.
    #[must_use]
    pub const fn video(&self) -> Option<&VideoChannel> {
        self.video.as_ref()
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
            SessionInput::Message(msg) => {
                self.last_heard = Some(now);
                self.handle_message(msg, now)
            }
            SessionInput::Tick => Ok(self.handle_tick(now)),
            SessionInput::Shutdown => Ok(self.handle_local_shutdown(now)),
            SessionInput::VideoFrame {
                data,
                timestamp_us,
                codec_config,
            } => self.handle_video_frame(data, timestamp_us, codec_config, now),
            SessionInput::DriverDisplayFrame {
                data,
                timestamp_us,
                codec_config,
            } => Ok(self
                .driver_display
                .as_mut()
                .map(|display| display.submit_frame(data, timestamp_us, codec_config))
                .unwrap_or_default()),
            SessionInput::VideoWritten { channel } => Ok(self.handle_video_written(channel, now)),
            SessionInput::Navigation(claim) => {
                self.navigation = claim;
                if claim != NavigationClaim::Route {
                    self.turn = None;
                    self.arrival = None;
                }
                let mut outputs = Vec::new();
                self.tell_navigation(&mut outputs);
                Ok(outputs)
            }
            SessionInput::Turn(turn) => {
                self.turn = turn;
                let mut outputs = Vec::new();
                self.tell_turn(now, &mut outputs);
                Ok(outputs)
            }
            SessionInput::Arrival(arrival) => {
                self.arrival = arrival;
                Ok(Vec::new())
            }
            SessionInput::ExitToNative => Ok(self.handle_exit_to_native()),
            SessionInput::ReturnFromNative => Ok(self.handle_return_from_native()),
            SessionInput::RestartVideo => Ok(self.handle_restart_video(now)),
            SessionInput::RecoverVideo => Ok(self.handle_recover_video(now)),
            SessionInput::RecoverDriverDisplay => Ok(self
                .driver_display
                .as_mut()
                .map(|display| display.recover(now))
                .unwrap_or_default()),
        }
    }

    /// Logs when the head unit last sent something, for when the connection
    /// is lost: whether it went quiet first, or was talking until the end.
    pub(crate) fn log_last_heard(&self, now: Instant) {
        let ago = |since: Instant| now.saturating_duration_since(since);
        let text = last_heard_text(
            self.last_heard.map(ago),
            self.pending_ping.map(|ping| ago(ping.sent_at)),
            self.video_stats.last_ping(),
        );
        tracing::info!(state = %self.state, "connection ended: {text}");
    }

    /// Most video frames that can be on their way at once, for both screens.
    #[must_use]
    pub fn max_video_in_flight(&self) -> u32 {
        let main = self.video.as_ref().and_then(VideoChannel::max_unacked);
        let driver = self
            .driver_display
            .as_ref()
            .map_or(0, DriverDisplay::max_unacked);
        main.unwrap_or(0).saturating_add(driver)
    }

    /// Whether `channel` is the driver display's.
    fn is_driver_display(&self, channel: u8) -> bool {
        self.driver_display
            .as_ref()
            .is_some_and(|display| display.channel() == channel)
    }

    fn handle_driver_display_message(
        &mut self,
        payload: &[u8],
    ) -> Result<Vec<SessionOutput>, SessionError> {
        let state = self.state;
        self.driver_display
            .as_mut()
            .map_or_else(|| Ok(Vec::new()), |d| d.handle_message(payload, state))
    }

    /// The head unit answered the request to open the driver display.
    fn on_driver_display_opened(&mut self, opened: bool) -> Vec<SessionOutput> {
        let configs = self
            .head_unit
            .as_ref()
            .and_then(HeadUnitInfo::driver_display_channel)
            .map_or(&[][..], |ch| ch.video_configs.as_slice());
        let config = choose_video_config(configs, 0, self.config.h265);
        let Some(display) = self.driver_display.as_mut() else {
            return Vec::new();
        };
        match config {
            _ if !opened => vec![display.unavailable("the head unit refused to open it")],
            None => vec![display.unavailable("it has no video size rustauto knows")],
            Some((index, config)) => display.open(index, config, self.video_acks),
        }
    }

    /// Tells the head unit what changed about navigation since it was last
    /// told, once the channels are open.
    fn tell_navigation(&mut self, outputs: &mut Vec<SessionOutput>) {
        if self.state != SessionState::Ready || self.navigation == self.navigation_told {
            return;
        }
        let before = self.navigation_told;
        let now = self.navigation;
        self.navigation_told = now;
        tracing::info!(before = ?before, now = ?now, "telling the head unit about navigation: {now:?}");
        let mut send = |channel, payload| {
            outputs.push(SessionOutput::Send(OutgoingMessage {
                channel,
                flags: MessageFlags::new(false, true),
                priority: Priority::Control,
                payload,
            }));
        };
        if before == NavigationClaim::None {
            let request = navigation::focus_request(NavigationFocus::Phone);
            send(CONTROL_CHANNEL_ID, request);
        }
        let route = now == NavigationClaim::Route;
        if route != (before == NavigationClaim::Route) {
            self.turn_told = None;
            self.next_turn_at = None;
            if let Some((channel, _)) = open_navigation_channel(&self.channels) {
                send(channel, navigation::status(route));
            }
        }
        if now == NavigationClaim::None {
            let request = navigation::focus_request(NavigationFocus::Car);
            send(CONTROL_CHANNEL_ID, request);
        }
    }

    /// Tells the head unit the next turn each time its interval has passed,
    /// changed or not: its driver display may have started since the last time.
    fn tell_turn(&mut self, now: Instant, outputs: &mut Vec<SessionOutput>) {
        if self.navigation_told != NavigationClaim::Route
            || (self.turn.is_none() && self.turn_told.is_none())
            || self.next_turn_at.is_some_and(|next| now < next)
            || self.negotiated_version < Some(FIRST_TURN_VERSION)
        {
            return;
        }
        let Some((channel, min_interval)) = open_navigation_channel(&self.channels) else {
            return;
        };
        let mut send = |payload| {
            outputs.push(SessionOutput::Send(OutgoingMessage {
                channel,
                flags: MessageFlags::new(false, true),
                priority: Priority::Control,
                payload,
            }));
        };
        let turn = self.turn.as_ref().map(|told| &told.0);
        let arrival = self.arrival.as_ref();
        if turn != self.turn_told.as_ref() {
            let arrival = arrival.is_some();
            tracing::info!(
                ?turn,
                arrival,
                "telling the head unit about the next turn: {turn:?}, arrival known: {arrival}"
            );
        }
        send(navigation::turn(turn, arrival));
        if let Some((turn, distance)) = self.turn.as_deref() {
            send(navigation::turn_distance(turn, distance, arrival));
        }
        self.turn_told = turn.cloned();
        self.next_turn_at = now.checked_add(min_interval.max(TURN_INTERVAL));
    }

    fn handle_exit_to_native(&mut self) -> Vec<SessionOutput> {
        if self.state != SessionState::Ready {
            tracing::debug!(state = %self.state, "ignoring exit to the car's screen before Ready");
            return Vec::new();
        }
        match self
            .video
            .as_ref()
            .and_then(VideoChannel::native_focus_request)
        {
            Some(msg) => {
                tracing::info!("asking the head unit to show its own screen");
                vec![SessionOutput::Send(msg)]
            }
            None => {
                tracing::debug!("ignoring exit to the car's screen while video is not focused");
                Vec::new()
            }
        }
    }

    fn handle_return_from_native(&self) -> Vec<SessionOutput> {
        let request = self
            .video
            .as_ref()
            .and_then(VideoChannel::projected_focus_request);
        match request {
            Some(msg) => {
                tracing::info!("asking the head unit to show rustauto again");
                vec![SessionOutput::Send(msg)]
            }
            None => {
                tracing::info!("not asking for the screen: video isn't waiting for it");
                Vec::new()
            }
        }
    }

    fn handle_restart_video(&mut self, now: Instant) -> Vec<SessionOutput> {
        let outputs = self
            .video
            .as_mut()
            .map(|video| video.restart(now))
            .unwrap_or_default();
        if outputs.is_empty() {
            // Nothing to restart: perhaps the head unit is showing its own screen.
            return self.handle_return_from_native();
        }
        self.on_video_restarting();
        outputs
    }

    fn handle_recover_video(&mut self, now: Instant) -> Vec<SessionOutput> {
        let outputs = self
            .video
            .as_mut()
            .map(|video| video.recover(now))
            .unwrap_or_default();
        if !outputs.is_empty() {
            self.on_video_restarting();
        }
        outputs
    }

    fn on_video_restarting(&mut self) {
        self.video_stats.stopped();
        // A full window, perhaps what the driver wants to clear, goes with
        // the old stream: no frame was acknowledged.
        self.video_full_since = None;
        self.video_stall_logged = false;
    }

    /// Whether `channel` is an open input channel.
    fn is_open_input(&self, channel: u8) -> bool {
        self.channels.get(&channel).is_some_and(|ch| {
            ch.state == ChannelState::Open && matches!(ch.kind, ChannelType::Input)
        })
    }

    /// Whether `channel` is an open sensor channel.
    fn is_open_sensor(&self, channel: u8) -> bool {
        self.channels.get(&channel).is_some_and(|ch| {
            ch.state == ChannelState::Open && matches!(ch.kind, ChannelType::Sensor)
        })
    }

    /// The configured keys that input channel `channel` lists.
    fn keys_to_bind(&self, channel: u8) -> Vec<u32> {
        let supported = self
            .head_unit
            .as_ref()
            .and_then(|hu| hu.channels.iter().find(|ch| ch.id == channel))
            .map_or(&[][..], |ch| ch.keycodes.as_slice());
        input::keys_to_bind(supported, &self.config.keycodes)
    }

    /// Whether the head unit advertised `kind` on sensor channel `channel`.
    fn advertises_sensor(&self, channel: u8, kind: SensorKind) -> bool {
        self.head_unit.as_ref().is_some_and(|hu| {
            hu.channels
                .iter()
                .any(|ch| ch.id == channel && ch.sensors.contains(&kind))
        })
    }

    /// Handles a message on an open sensor channel. Night mode readings
    /// become [`SessionEvent::NightMode`] when the value changes; anything
    /// else, including a bad message, is logged and dropped.
    fn handle_sensor_message(&mut self, channel: u8, payload: &[u8]) -> Vec<SessionOutput> {
        match sensor::decode(payload) {
            Ok(SensorMessage::Event { night: Some(night) }) => {
                if self.night == Some(night) {
                    return Vec::new();
                }
                self.night = Some(night);
                tracing::info!(
                    channel,
                    night,
                    "car night mode: {}",
                    if night { "night" } else { "day" }
                );
                vec![SessionOutput::Event(SessionEvent::NightMode { night })]
            }
            Ok(SensorMessage::Event { night: None }) => {
                tracing::trace!(channel, "ignoring sensor readings without night mode");
                Vec::new()
            }
            Ok(SensorMessage::StartResponse { status }) => {
                if status == wifi::status::Enum::Ok as i32 {
                    tracing::info!(channel, "sensor start accepted");
                } else {
                    tracing::warn!(channel, status, "head unit refused a sensor start request");
                }
                Vec::new()
            }
            Ok(SensorMessage::Unknown { id }) => {
                tracing::debug!(
                    channel,
                    id = format_args!("0x{id:04x}"),
                    "ignoring unknown sensor message"
                );
                Vec::new()
            }
            Err(err) => {
                tracing::warn!(channel, error = %err, "dropping malformed sensor message");
                Vec::new()
            }
        }
    }

    /// Handles a message on an open input channel. A bad touch from the head
    /// unit is logged and dropped; it never closes the session.
    fn handle_input_message(channel: u8, payload: &[u8]) -> Vec<SessionOutput> {
        match input::decode(payload) {
            Ok(InputMessage::Touch(touch)) => {
                vec![SessionOutput::Event(SessionEvent::Touch(touch))]
            }
            Ok(InputMessage::Keys(keys)) => {
                if keys.other > 0 {
                    tracing::debug!(channel, events = keys.other, "ignoring knob events");
                }
                if keys.keys.is_empty() {
                    return Vec::new();
                }
                vec![SessionOutput::Event(SessionEvent::Keys(keys))]
            }
            Ok(InputMessage::BindingResponse { status }) => {
                if status == wifi::status::Enum::Ok as i32 {
                    tracing::info!(channel, "input binding accepted");
                } else {
                    tracing::warn!(channel, status, "head unit refused the input binding");
                }
                Vec::new()
            }
            Ok(InputMessage::Unknown { id }) => {
                tracing::debug!(
                    channel,
                    id = format_args!("0x{id:04x}"),
                    "ignoring unknown input message"
                );
                Vec::new()
            }
            Err(err) => {
                tracing::warn!(channel, error = %err, "dropping malformed input message");
                Vec::new()
            }
        }
    }

    fn handle_message(
        &mut self,
        msg: framing::Message,
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        match self.state {
            SessionState::AwaitingVersion => self.on_message_awaiting_version(msg, now),
            SessionState::TlsHandshake => self.on_message_tls_handshake(msg, now),
            SessionState::AwaitingAuthComplete => self.on_message_awaiting_auth_complete(msg),
            SessionState::ServiceDiscovery => self.on_message_service_discovery(msg, now),
            SessionState::OpeningChannels | SessionState::Ready => {
                let state = self.state;
                let channel = msg.channel;
                let is_pong = channel == CONTROL_CHANNEL_ID
                    && peek_msg_id(&msg.payload).ok() == Some(msg_id::PING_RESPONSE);
                if !is_pong {
                    self.last_heard_at = Some(now);
                }
                if channel == CONTROL_CHANNEL_ID
                    && msg.flags.encrypted
                    && let Ok(Some(focus)) = navigation::decode_focus_response(&msg.payload)
                {
                    tracing::info!(focus = ?focus, "the head unit says who navigates: {focus:?}");
                    return Ok(Vec::new());
                }
                let result = if state == SessionState::Ready {
                    self.on_message_ready(msg, now)
                } else {
                    self.on_message_opening_channels(msg, now)
                };
                match result {
                    // Once the channels are being opened the car may already
                    // be projecting, so one odd message from the head unit
                    // must not end the session: the car keeps showing the last
                    // frame, gives up on the phone and restarts its projection
                    // stack. Log it and carry on, as a phone would. A message
                    // that should have been encrypted is dropped the same way;
                    // it is never acted on.
                    Err(
                        err @ (SessionError::UnexpectedMessage { .. }
                        | SessionError::Decode { .. }
                        | SessionError::UnencryptedMessage { .. }),
                    ) => {
                        tracing::warn!(
                            state = %state,
                            channel,
                            error = %err,
                            "ignoring a head unit message we can't handle"
                        );
                        Ok(Vec::new())
                    }
                    other => other,
                }
            }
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
        now: Instant,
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
                Ok(self.answer_version_request(major, minor, now))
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

    fn answer_version_request(
        &mut self,
        major: u16,
        minor: u16,
        now: Instant,
    ) -> Vec<SessionOutput> {
        tracing::info!(major, minor, "head unit VERSION_REQUEST {major}.{minor}");
        // A head unit that asks again is starting over, and gets the full time.
        self.setup_deadline = now.checked_add(SETUP_TIMEOUT);
        let mut outputs = Vec::new();
        let answer = match major {
            0 => NEWEST_LEGACY_VERSION,
            LEGACY_MAJOR_VERSION => (major, minor),
            _ => NEWEST_VERSION,
        };
        if answer != (major, minor) {
            tracing::warn!(
                "unfamiliar protocol version {major}.{minor}; answering {}.{} and carrying on",
                answer.0,
                answer.1
            );
        }
        self.negotiated_version = Some(answer);
        self.video_acks = major < ACKLESS_MAJOR_VERSION;
        outputs.push(SessionOutput::Send(control_outgoing(
            ControlMessage::VersionResponse {
                major: answer.0,
                minor: answer.1,
                status: VersionStatus::Match,
            },
            false,
        )));
        if self.state != SessionState::TlsHandshake {
            self.transition_to(SessionState::TlsHandshake, &mut outputs);
        }
        outputs
    }

    fn on_message_tls_handshake(
        &mut self,
        msg: framing::Message,
        now: Instant,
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
            // A head unit that asks again before it starts TLS missed the
            // answer, or gave up waiting for it: the phone may have answered
            // a request that had been waiting for a while.
            ControlMessage::VersionRequest { major, minor } if !self.tls_installed => {
                tracing::info!("the head unit asks for the version again; answering again");
                return Ok(self.answer_version_request(major, minor, now));
            }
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
            tracing::info!("AUTH_COMPLETE: OK");
            outputs.push(SessionOutput::Send(control_outgoing(
                ControlMessage::ServiceDiscoveryRequest(wifi::ServiceDiscoveryRequest {
                    device_name: self.config.device_name.clone(),
                    device_brand: self.config.device_brand.clone(),
                }),
                true,
            )));
            self.transition_to(SessionState::ServiceDiscovery, &mut outputs);
        } else {
            tracing::warn!(
                status = indication.status,
                "AUTH_COMPLETE failed (status {}{})",
                indication.status,
                if indication.status == AUTH_STATUS_CERT_REJECTED {
                    ": head unit rejected the phone certificate"
                } else {
                    ""
                }
            );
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
                let info = parse_head_unit_info(&resp, msg.payload.get(2..).unwrap_or_default());
                let mut outputs = Vec::new();
                outputs.push(SessionOutput::Event(SessionEvent::HeadUnit(info.clone())));

                let identity = info.identity();
                if let Some(car) = self
                    .config
                    .car_options
                    .iter()
                    .find(|car| car.identity == identity)
                {
                    self.config.keycodes.clone_from(&car.keycodes);
                    self.config.driver_display = car.driver_display;
                }

                let mut to_open = Vec::new();
                self.channels.clear();
                self.video = None;
                self.driver_display = None;
                let main_screen = info.video_channel().map(|ch| ch.id);
                let driver_display = if self.config.driver_display {
                    let id = info.driver_display_channel().map(|ch| ch.id);
                    if id.is_none() {
                        outputs.push(driver_display::unavailable("the head unit offers none"));
                    }
                    id
                } else {
                    None
                };
                for ch in &info.channels {
                    if !ch.kind.should_open() {
                        continue;
                    }
                    if matches!(ch.kind, ChannelType::Video)
                        && main_screen != Some(ch.id)
                        && driver_display != Some(ch.id)
                    {
                        // Opening it without ever setting it up would leave
                        // the head unit with a half-open screen.
                        tracing::info!(
                            channel = ch.id,
                            display_type = ch.display_type,
                            "leaving the car's other screen (channel {}) to the car",
                            ch.id
                        );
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
                self.driver_display = driver_display.map(DriverDisplay::new);

                if to_open.is_empty() {
                    self.enter_ready(now, &mut outputs);
                } else {
                    self.channel_open_deadline = now.checked_add(CHANNEL_OPEN_TIMEOUT);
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
            ControlMessage::PingRequest(req) => Ok(vec![ping_reply(&req)]),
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
            if self
                .video
                .as_ref()
                .is_some_and(|v| v.channel() == msg.channel)
            {
                return self.handle_video_message(&msg.payload, now);
            }
            if self.is_driver_display(msg.channel) {
                return self.handle_driver_display_message(&msg.payload);
            }
            if self.is_open_input(msg.channel) {
                return Ok(Self::handle_input_message(msg.channel, &msg.payload));
            }
            if self.is_open_sensor(msg.channel) {
                return Ok(self.handle_sensor_message(msg.channel, &msg.payload));
            }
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
                ControlMessage::PingRequest(req) => Ok(vec![ping_reply(&req)]),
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
                let is_driver_display = self
                    .driver_display
                    .as_ref()
                    .is_some_and(|display| display.channel() == msg.channel);
                let is_video = matches!(tracked.kind, ChannelType::Video) && !is_driver_display;
                let is_input = matches!(tracked.kind, ChannelType::Input);
                let is_sensor = matches!(tracked.kind, ChannelType::Sensor);
                let is_audio = matches!(tracked.kind, ChannelType::Audio { .. });
                if resp.status == wifi::status::Enum::Ok as i32 {
                    tracked.state = ChannelState::Open;
                    outputs.push(SessionOutput::Event(SessionEvent::ChannelOpened {
                        channel: msg.channel,
                    }));
                    if is_input {
                        let keys = self.keys_to_bind(msg.channel);
                        if !keys.is_empty() {
                            tracing::info!(channel = msg.channel, ?keys, "binding the car's keys");
                        }
                        outputs.push(SessionOutput::Send(OutgoingMessage {
                            channel: msg.channel,
                            flags: MessageFlags::new(false, true),
                            priority: Priority::Input,
                            payload: input::binding_request(&keys),
                        }));
                    }
                    if is_sensor && self.advertises_sensor(msg.channel, SensorKind::Night) {
                        tracing::info!(channel = msg.channel, "asking the car for night mode");
                        outputs.push(SessionOutput::Send(OutgoingMessage {
                            channel: msg.channel,
                            flags: MessageFlags::new(false, true),
                            priority: Priority::Input,
                            payload: sensor::start_request(SensorKind::Night),
                        }));
                    }
                    if is_audio {
                        // A phone sets up every audio channel it opens, even
                        // if it never plays through it, so the head unit is
                        // not left with a half-open audio sink. rustauto sends
                        // no audio; the SETUP_RESPONSE is logged and ignored.
                        // The codec has to be the one the channel takes.
                        let codec = self
                            .head_unit
                            .as_ref()
                            .and_then(|hu| hu.channels.iter().find(|c| c.id == msg.channel))
                            .and_then(|c| c.audio_codec)
                            .unwrap_or(av::media_codec::AUDIO_PCM);
                        outputs.push(SessionOutput::Send(OutgoingMessage {
                            channel: msg.channel,
                            flags: MessageFlags::new(false, true),
                            priority: Priority::Control,
                            payload: av::encode(&AvMessage::SetupRequest(
                                wifi::AvChannelSetupRequest {
                                    config_index: codec,
                                },
                            )),
                        }));
                    }
                    if is_video && self.video.is_none() {
                        let configs = self
                            .head_unit
                            .as_ref()
                            .and_then(|hu| hu.channels.iter().find(|c| c.id == msg.channel))
                            .map_or(&[][..], |c| c.video_configs.as_slice());
                        let requested_index = self.config.video_config_index;
                        let Some((config_index_u32, chosen_config)) =
                            choose_video_config(configs, requested_index, self.config.h265)
                        else {
                            let cause = if requested_index < configs.len() {
                                CloseCause::VideoSizesUnknown {
                                    resolutions: configs
                                        .iter()
                                        .map(|config| config.resolution.to_wire())
                                        .collect(),
                                }
                            } else {
                                CloseCause::VideoConfigUnavailable {
                                    channel: msg.channel,
                                    requested_index,
                                    available: configs.len(),
                                }
                            };
                            self.close_with_goodbye(cause, &mut outputs);
                            return Ok(outputs);
                        };
                        let (mut video, setup_outputs) =
                            VideoChannel::open(msg.channel, config_index_u32, chosen_config);
                        if !self.video_acks {
                            tracing::info!(
                                "this protocol version has no video acknowledgements; pacing by what is written"
                            );
                            video.expect_no_acks();
                        }
                        self.video = Some(video);
                        outputs.extend(setup_outputs);
                    }
                } else {
                    tracked.state = ChannelState::Failed;
                    outputs.push(SessionOutput::Event(SessionEvent::ChannelFailed {
                        channel: msg.channel,
                    }));
                    if is_video {
                        self.close_with_goodbye(
                            CloseCause::VideoChannelFailed {
                                channel: msg.channel,
                            },
                            &mut outputs,
                        );
                        return Ok(outputs);
                    }
                }

                if is_driver_display {
                    let opened = resp.status == wifi::status::Enum::Ok as i32;
                    outputs.extend(self.on_driver_display_opened(opened));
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

        // Route channel-specific non-control messages on the video channel to
        // `VideoChannel` and input channels to the touch handler; log and ignore
        // other non-control channels (audio, sensor) rather than mis-decoding
        // overlapping channel-local ids.
        if msg.channel != CONTROL_CHANNEL_ID && !msg.flags.control {
            if self
                .video
                .as_ref()
                .is_some_and(|v| v.channel() == msg.channel)
            {
                return self.handle_video_message(&msg.payload, now);
            }
            if self.is_driver_display(msg.channel) {
                return self.handle_driver_display_message(&msg.payload);
            }
            if self.is_open_input(msg.channel) {
                return Ok(Self::handle_input_message(msg.channel, &msg.payload));
            }
            if self.is_open_sensor(msg.channel) {
                return Ok(self.handle_sensor_message(msg.channel, &msg.payload));
            }
            let id = peek_msg_id(&msg.payload)?;
            if open_navigation_channel(&self.channels).is_some_and(|(ch, _)| ch == msg.channel) {
                tracing::info!("the head unit says 0x{id:04x} on the navigation channel");
                return Ok(Vec::new());
            }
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
            ControlMessage::PingRequest(req) => Ok(vec![ping_reply(&req)]),
            ControlMessage::PingResponse(resp) => {
                match self.pending_ping {
                    Some(pending) if pending.timestamp == resp.timestamp => {
                        self.video_stats
                            .ping(now.saturating_duration_since(pending.sent_at));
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

    fn handle_video_message(
        &mut self,
        payload: &[u8],
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        let state = self.state;
        let Some(video) = self.video.as_mut() else {
            return Ok(Vec::new());
        };
        let in_flight_before = video.in_flight();
        let step = video.handle_message(payload, state)?;
        let in_flight_after = video.in_flight();
        let started = step
            .outputs
            .iter()
            .any(|out| matches!(out, SessionOutput::Event(SessionEvent::VideoStarted { .. })));
        let paused = step
            .outputs
            .iter()
            .any(|out| matches!(out, SessionOutput::Event(SessionEvent::VideoPaused)));
        if started {
            self.video_stats.started(now);
        } else if paused {
            self.video_stats.stopped();
        } else if in_flight_after < in_flight_before {
            self.video_stats
                .acked(now, in_flight_before - in_flight_after);
        }
        let mut outputs = step.outputs;
        if let Some(cause) = step.close {
            self.close_with_goodbye(cause, &mut outputs);
        }
        Ok(outputs)
    }

    fn handle_video_frame(
        &mut self,
        data: Bytes,
        timestamp_us: u64,
        codec_config: bool,
        now: Instant,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        if !matches!(
            self.state,
            SessionState::OpeningChannels | SessionState::Ready
        ) {
            return Err(SessionError::VideoNotReady);
        }
        let Some(video) = self.video.as_mut() else {
            return Err(SessionError::VideoNotReady);
        };
        let len = data.len();
        let outputs = video.submit_frame(data, timestamp_us, codec_config)?;
        if outputs.is_empty() {
            // Discarded during a restart.
            return Ok(outputs);
        }
        if let Some(idle_for) = self.video_stats.frame_sent(now, len) {
            tracing::info!(
                idle_ms = idle_for.as_millis(),
                "video is moving again: the phone sent a frame after {} ms",
                idle_for.as_millis()
            );
        }
        Ok(outputs)
    }

    fn handle_video_written(&mut self, channel: u8, now: Instant) -> Vec<SessionOutput> {
        if let Some(display) = self
            .driver_display
            .as_mut()
            .filter(|display| display.channel() == channel)
        {
            return display.on_frame_written();
        }
        let Some(video) = self.video.as_mut().filter(|video| !video.acks()) else {
            return Vec::new();
        };
        self.video_stats.acked(now, 1);
        video.on_frame_written()
    }

    /// Logs the periodic video summary, and warns once when the phone has
    /// sent no frame for a while although the head unit has room: then the
    /// freeze is on the phone's side (drawing or encoding), not the car's.
    fn log_video_stats(&mut self, now: Instant) {
        let Some(video) = self.video.as_ref() else {
            return;
        };
        let focused = video.state() == VideoState::Focused;
        if let Some(idle_for) = self.video_stats.idle(now, focused, video.window_is_full()) {
            tracing::warn!(
                channel = video.channel(),
                idle_ms = idle_for.as_millis(),
                in_flight = video.in_flight(),
                "video idle: the phone has sent no frame for {} ms although the car has room for {}",
                idle_for.as_millis(),
                video.available_credits()
            );
        }
        let max_unacked = video.max_unacked().unwrap_or(0);
        if let Some(report) = self
            .video_stats
            .report(now, focused, video.in_flight(), max_unacked)
        {
            let report = Report {
                acks: video.acks(),
                ..report
            };
            tracing::info!(channel = video.channel(), "{report}");
        }
        let native = video.state() == VideoState::Unfocused;
        if let Some(shown_for) = self.video_stats.native(now, native) {
            tracing::info!(
                ping_ms = self.video_stats.last_ping().map(|ping| ping.as_millis()),
                "the head unit has shown its own screen for {} s; still connected",
                shown_for.as_secs()
            );
        }
    }

    /// Logs once when the video window has been full for
    /// [`VIDEO_STALL_WARNING`]: the head unit has stopped acknowledging
    /// frames, so the picture is frozen although the session is still up.
    fn check_video_stall(&mut self, now: Instant) {
        let Some(video) = self.video.as_ref().filter(|v| v.window_is_full()) else {
            if self.video_stall_logged {
                tracing::info!("video is moving again; the head unit took a frame");
            }
            self.video_full_since = None;
            self.video_stall_logged = false;
            return;
        };
        let since = *self.video_full_since.get_or_insert(now);
        let stalled_for = now.saturating_duration_since(since);
        if !self.video_stall_logged && stalled_for >= VIDEO_STALL_WARNING {
            self.video_stall_logged = true;
            tracing::warn!(
                channel = video.channel(),
                in_flight = video.in_flight(),
                max_unacked = video.max_unacked(),
                stalled_ms = stalled_for.as_millis(),
                quiet_ms = self
                    .last_heard
                    .map(|heard| now.saturating_duration_since(heard).as_millis()),
                acks = video.acks(),
                "video stalled: the head unit has not taken a frame, so no new frames can be sent"
            );
        }
    }

    /// Logs once when the head unit has left the request for its screen
    /// unanswered for [`VIDEO_FOCUS_WARNING`]. The session carries on: the
    /// driver may have chosen the car's own screen.
    fn check_video_focus(&mut self, now: Instant) {
        let Some(video) = self
            .video
            .as_ref()
            .filter(|v| v.state() == VideoState::AwaitingFocus)
        else {
            self.video_focus_asked_since = None;
            self.video_focus_silence_logged = false;
            return;
        };
        let since = *self.video_focus_asked_since.get_or_insert(now);
        let waited = now.saturating_duration_since(since);
        if !self.video_focus_silence_logged && waited >= VIDEO_FOCUS_WARNING {
            self.video_focus_silence_logged = true;
            tracing::warn!(
                channel = video.channel(),
                "the head unit hasn't answered the request for its screen for {} s; still waiting",
                waited.as_secs()
            );
        }
    }

    /// What the setup is waiting for the head unit to do, or `None` when it
    /// hasn't started or is done. It's done when the head unit has answered
    /// the video setup, which can be before or after `Ready`.
    fn setup_waiting_for(&self) -> Option<&'static str> {
        match self.state {
            SessionState::TlsHandshake => Some("secure handshake"),
            SessionState::AwaitingAuthComplete => Some("sign-in result"),
            SessionState::ServiceDiscovery => Some("service list"),
            SessionState::OpeningChannels | SessionState::Ready => match &self.video {
                Some(video) => (video.state() == VideoState::AwaitingSetupResponse)
                    .then_some("answer to the video setup"),
                None => (self.state == SessionState::OpeningChannels)
                    .then_some("answer to opening the video channel"),
            },
            SessionState::AwaitingVersion | SessionState::ShuttingDown | SessionState::Closed => {
                None
            }
        }
    }

    /// Ends the session when the head unit went quiet during the setup, so
    /// that the app can wait for it to start again.
    fn check_setup_deadline(&mut self, now: Instant, outputs: &mut Vec<SessionOutput>) {
        let Some(waiting_for) = self.setup_waiting_for() else {
            self.setup_deadline = None;
            return;
        };
        if self.setup_deadline.is_some_and(|deadline| now >= deadline) {
            self.close_with_goodbye(CloseCause::SetupTimeout { waiting_for }, outputs);
        }
    }

    /// Stops waiting for channels that never answered `CHANNEL_OPEN_REQUEST`.
    /// Without video there is nothing to show, so that still ends the
    /// session; any other silent channel is written off and the session
    /// becomes Ready with the rest.
    fn give_up_on_silent_channels(&mut self, now: Instant, outputs: &mut Vec<SessionOutput>) {
        let mut video_missing = None;
        let driver_display = self.driver_display.as_ref().map(DriverDisplay::channel);
        for (&id, tracked) in &mut self.channels {
            if tracked.state != ChannelState::Opening {
                continue;
            }
            tracing::warn!(
                channel = id,
                kind = ?tracked.kind,
                "head unit never answered CHANNEL_OPEN_REQUEST; carrying on without this channel"
            );
            tracked.state = ChannelState::Failed;
            outputs.push(SessionOutput::Event(SessionEvent::ChannelFailed {
                channel: id,
            }));
            if driver_display == Some(id) {
                let reason = "the head unit didn't answer the request to open it";
                outputs.push(driver_display::unavailable(reason));
            } else if matches!(tracked.kind, ChannelType::Video) {
                video_missing.get_or_insert(id);
            }
        }
        if let Some(channel) = video_missing {
            self.close_with_goodbye(CloseCause::VideoChannelFailed { channel }, outputs);
        } else {
            self.enter_ready(now, outputs);
        }
    }

    fn handle_tick(&mut self, now: Instant) -> Vec<SessionOutput> {
        let mut outputs = Vec::new();
        if let Some(video) = self.video.as_mut() {
            let restarted = video.tick(now);
            if !restarted.is_empty() {
                self.video_stats.started(now);
                outputs.extend(restarted);
            }
        }
        if let Some(display) = self.driver_display.as_mut() {
            outputs.extend(display.tick(now));
        }
        self.check_video_focus(now);
        self.check_video_stall(now);
        self.log_video_stats(now);
        self.tell_turn(now, &mut outputs);
        match self.state {
            SessionState::OpeningChannels => {
                if self
                    .channel_open_deadline
                    .is_some_and(|deadline| now >= deadline)
                {
                    self.give_up_on_silent_channels(now, &mut outputs);
                }
            }
            SessionState::Ready => {
                if let Some(pending) = self.pending_ping {
                    let heard_recently = self.last_heard_at.is_some_and(|heard| {
                        now.saturating_duration_since(heard) < self.config.ping_timeout
                    });
                    if now >= pending.deadline && heard_recently {
                        // The head unit is still talking (its own pings, video
                        // ACKs) but didn't answer ours, or answered with a
                        // timestamp we don't recognise. It's alive, so ping
                        // again rather than end a working session.
                        tracing::warn!(
                            timestamp = pending.timestamp,
                            "no PING_RESPONSE in time but the head unit is still sending; pinging again"
                        );
                        self.pending_ping = None;
                        self.next_ping_at = Some(now);
                    } else if now >= pending.deadline {
                        self.close_with(CloseCause::PingTimeout, &mut outputs);
                    }
                } else if self.next_ping_at.is_some_and(|next| now >= next) {
                    // Milliseconds, matching the head unit's own pings (the DHU
                    // sends a millisecond counter and echoes ours unchanged).
                    let elapsed = self
                        .ready_at
                        .map_or(Duration::ZERO, |start| now.saturating_duration_since(start));
                    let timestamp = i64::try_from(elapsed.as_millis()).unwrap_or(i64::MAX);
                    let deadline = now.checked_add(self.config.ping_timeout).unwrap_or(now);

                    self.pending_ping = Some(PendingPing {
                        timestamp,
                        sent_at: now,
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
            | SessionState::Closed => {}
        }
        self.check_setup_deadline(now, &mut outputs);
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
                if let Some(video) = self.video.as_mut() {
                    outputs.extend(video.stop());
                }
                if let Some(display) = self.driver_display.as_mut() {
                    outputs.extend(display.stop());
                }
                self.pending_ping = None;
                self.next_ping_at = None;
                self.shutdown_deadline = now.checked_add(self.config.shutdown_timeout);

                outputs.push(SessionOutput::Send(shutdown_request()));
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

    /// The `SHUTDOWN_REQUEST` to send before ending the session on an error,
    /// or `None` when the head unit can't read one yet (before authentication)
    /// or was already told. Without it the car keeps the last frame on screen
    /// until it times out and restarts projection.
    #[must_use]
    pub fn goodbye(&self) -> Option<OutgoingMessage> {
        matches!(
            self.state,
            SessionState::ServiceDiscovery | SessionState::OpeningChannels | SessionState::Ready
        )
        .then(shutdown_request)
    }

    /// Like [`Self::close_with`], but tells the head unit first.
    fn close_with_goodbye(&mut self, cause: CloseCause, outputs: &mut Vec<SessionOutput>) {
        if let Some(msg) = self.goodbye() {
            outputs.push(SessionOutput::Send(msg));
        }
        self.close_with(cause, outputs);
    }

    fn enter_ready(&mut self, now: Instant, outputs: &mut Vec<SessionOutput>) {
        self.channel_open_deadline = None;
        self.ready_at = Some(now);
        self.pending_ping = None;
        self.next_ping_at = now.checked_add(self.config.ping_interval);
        self.transition_to(SessionState::Ready, outputs);
        self.tell_navigation(outputs);
    }

    fn transition_to(&mut self, next: SessionState, outputs: &mut Vec<SessionOutput>) {
        self.state = next;
        outputs.push(SessionOutput::Event(SessionEvent::StateChanged(next)));
    }

    fn close_with(&mut self, cause: CloseCause, outputs: &mut Vec<SessionOutput>) {
        if let Some(video) = self.video.as_mut() {
            video.mark_closed();
        }
        if let Some(display) = self.driver_display.as_mut() {
            display.mark_closed();
        }
        self.pending_ping = None;
        self.next_ping_at = None;
        self.shutdown_deadline = None;
        self.setup_deadline = None;
        self.channel_open_deadline = None;
        self.transition_to(SessionState::Closed, outputs);
        outputs.push(SessionOutput::Event(SessionEvent::Closed(cause.clone())));
        outputs.push(SessionOutput::Close(cause));
    }
}

/// How long ago the head unit last sent anything, how long a ping has gone
/// without an answer, and how long the last answer took.
fn last_heard_text(
    heard: Option<Duration>,
    unanswered: Option<Duration>,
    round_trip: Option<Duration>,
) -> String {
    let Some(heard) = heard else {
        return "the car had sent nothing in this session".to_owned();
    };
    let mut text = format!("the car last sent something {} ms ago", heard.as_millis());
    if let Some(waited) = unanswered {
        text += &format!(
            "; no answer yet to a ping from {} ms ago",
            waited.as_millis()
        );
    }
    if let Some(took) = round_trip {
        text += &format!("; the last answer took {} ms", took.as_millis());
    }
    text
}

enum HandshakeStepError {
    Alert { description: String },
    Tls(TlsError),
}

/// The video config to use, with its index: the one at `requested` if rustauto
/// can send its codec and knows its size and frame rate, otherwise the first
/// one like that. An unknown frame rate is still better than no picture, an
/// unknown size isn't: the head unit would get a stream of another size than
/// it set up for.
///
/// If rustauto can send none of the codecs, the config comes back with H.264,
/// which every head unit is meant to decode.
fn choose_video_config(
    configs: &[VideoConfigInfo],
    requested: usize,
    h265: bool,
) -> Option<(u32, VideoConfigInfo)> {
    configs.get(requested)?;
    let size_known = |config: &VideoConfigInfo| config.resolution.dimensions().is_some();
    let all_known = |config: &VideoConfigInfo| size_known(config) && config.fps.as_u32().is_some();
    let can_send = |config: &VideoConfigInfo| match config.codec {
        VideoCodec::H264 => true,
        VideoCodec::H265 => h265,
        VideoCodec::Unknown(_) => false,
    };
    // The requested one first, then the rest in the head unit's order.
    let find = |suits: &dyn Fn(&VideoConfigInfo) -> bool| {
        std::iter::once(requested)
            .chain(0..configs.len())
            .find_map(|index| Some((index, configs.get(index).filter(|c| suits(c))?)))
    };
    let (index, config) = find(&|c| can_send(c) && all_known(c))
        .or_else(|| find(&|c| can_send(c) && size_known(c)))
        .or_else(|| find(&all_known))
        .or_else(|| find(&size_known))?;
    if index != requested {
        tracing::warn!(
            requested,
            chosen = index,
            "rustauto can't send video config {requested}, or doesn't know its size or frame rate; using config {index}"
        );
    }
    let mut config = config.clone();
    if !can_send(&config) {
        tracing::warn!(
            codec = ?config.codec,
            "the head unit asks for a video codec rustauto can't send; sending H.264, which it may not show"
        );
        config.codec = VideoCodec::H264;
    }
    Some((u32::try_from(index).ok()?, config))
}

fn control_outgoing(msg: ControlMessage, encrypted: bool) -> OutgoingMessage {
    // Channel 0 control messages use control=false (MESSAGE_TYPE_SPECIFIC),
    // while CHANNEL_OPEN_REQUEST on non-zero channels sets control=true.
    // Confirmed with DHU 2.0.
    OutgoingMessage {
        channel: CONTROL_CHANNEL_ID,
        flags: MessageFlags::new(false, encrypted),
        priority: Priority::Control,
        payload: control::encode(&msg),
    }
}

/// The goodbye. It goes behind the frames still queued (and the STOP after
/// them) rather than ahead: the head unit shouldn't get video after it.
fn shutdown_request() -> OutgoingMessage {
    OutgoingMessage {
        priority: Priority::Video,
        ..control_outgoing(
            ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
                reason: wifi::shutdown_reason::Enum::Quit as i32,
            }),
            true,
        )
    }
}

/// The answer to the head unit's ping.
fn ping_reply(request: &wifi::PingRequest) -> SessionOutput {
    SessionOutput::Send(control_outgoing(
        ControlMessage::PingResponse(wifi::PingResponse {
            timestamp: request.timestamp,
        }),
        true,
    ))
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

fn parse_head_unit_info(resp: &wifi::ServiceDiscoveryResponse, raw: &[u8]) -> HeadUnitInfo {
    // prost drops fields our .proto doesn't know, so scan the raw bytes for
    // each descriptor's field numbers to describe unrecognized channels.
    let raw_fields = channel_descriptor_field_numbers(raw);
    let raw_descriptors = channel_descriptor_bytes(raw);
    let mut channels = Vec::with_capacity(resp.channels.len());
    for (index, desc) in resp.channels.iter().enumerate() {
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
        let fields = raw_fields.get(index).map_or(&[][..], Vec::as_slice);
        let (kind, video_configs) = parse_channel_descriptor(desc, fields);
        if matches!(
            kind,
            ChannelType::Input | ChannelType::Video | ChannelType::Navigation { .. }
        ) {
            // These descriptors hold only sizes, rates, key codes and what
            // turn data the car takes. The raw bytes show fields this crate doesn't read yet
            // (newer video config fields, touch screen extras), which is
            // what a car whose picture or touches are off needs.
            if let Some(bytes) = raw_descriptors.get(index) {
                tracing::info!(
                    channel = id,
                    kind = ?kind,
                    "head unit channel {id} descriptor: {}",
                    hex(bytes)
                );
            }
        }
        let touch_screens: Vec<TouchScreenInfo> = desc
            .input_channel
            .as_ref()
            .map(|input| {
                input
                    .touch_screen_config
                    .iter()
                    .map(|cfg| TouchScreenInfo {
                        size: TouchScreenSize {
                            width: cfg.width,
                            height: cfg.height,
                        },
                        kind: cfg.r#type,
                        secondary: cfg.is_secondary.unwrap_or(false),
                    })
                    .collect()
            })
            .unwrap_or_default();
        let touch_screen = TouchScreenInfo::primary(&touch_screens).map(|screen| screen.size);
        channels.push(ChannelInfo {
            id,
            kind,
            video_configs,
            display_type: desc.av_channel.as_ref().and_then(|av| av.display_type),
            audio_codec: desc
                .av_channel
                .as_ref()
                .and_then(|av| u32::try_from(av.stream_type).ok())
                .filter(|codec| {
                    matches!(
                        *codec,
                        av::media_codec::AUDIO_PCM
                            | av::media_codec::AUDIO_AAC_LC
                            | av::media_codec::AUDIO_AAC_LC_ADTS
                    )
                }),
            touch_screen,
            touch_screens,
            keycodes: desc
                .input_channel
                .as_ref()
                .map(|input| input.supported_keycodes.clone())
                .unwrap_or_default(),
            sensors: desc
                .sensor_channel
                .as_ref()
                .map(|ch| {
                    ch.sensors
                        .iter()
                        .map(|s| SensorKind::from_wire(s.r#type))
                        .collect()
                })
                .unwrap_or_default(),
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

/// The pixels of the stream a head unit doesn't show.
#[derive(Debug, PartialEq, Eq)]
struct Margins {
    width: u32,
    height: u32,
    left: u32,
    top: u32,
}

impl Margins {
    /// Newer head units give each side its own margin. Older ones only give
    /// totals, and show the middle of the stream.
    fn from_config(config: &wifi::VideoConfig) -> Self {
        let sides = config
            .ui_config
            .as_ref()
            .and_then(|ui| ui.margins.as_ref())
            .map(|m| (m.left(), m.right(), m.top(), m.bottom()))
            .filter(|sides| *sides != (0, 0, 0, 0));
        match sides {
            Some((left, right, top, bottom)) => Self {
                width: left.saturating_add(right),
                height: top.saturating_add(bottom),
                left,
                top,
            },
            None => Self {
                width: config.margin_width,
                height: config.margin_height,
                left: config.margin_width / 2,
                top: config.margin_height / 2,
            },
        }
    }
}

fn parse_channel_descriptor(
    desc: &wifi::ChannelDescriptor,
    raw_fields: &[u32],
) -> (ChannelType, Vec<VideoConfigInfo>) {
    if desc.sensor_channel.is_some() {
        return (ChannelType::Sensor, Vec::new());
    }
    if let Some(ref av) = desc.av_channel {
        // Video if the stream type says so, or if video configs are present
        // (newer head units may send a codec value here instead).
        if av.stream_type == wifi::av_stream_type::Enum::Video as i32
            || !av.video_configs.is_empty()
        {
            let video_configs = av
                .video_configs
                .iter()
                .map(|cfg| {
                    let margins = Margins::from_config(cfg);
                    VideoConfigInfo {
                        resolution: VideoResolution::from_wire(cfg.video_resolution),
                        fps: VideoFps::from_wire(cfg.video_fps),
                        margin_width: margins.width,
                        margin_height: margins.height,
                        margin_left: margins.left,
                        margin_top: margins.top,
                        covered: CoveredEdges::from_config(cfg),
                        dpi: cfg.dpi,
                        additional_depth: cfg.additional_depth,
                        codec: VideoCodec::from_wire(cfg.video_codec_type),
                    }
                })
                .collect();
            return (ChannelType::Video, video_configs);
        }
        if av.stream_type == wifi::av_stream_type::Enum::Audio as i32
            || av.audio_type.is_some()
            || !av.audio_configs.is_empty()
        {
            return (
                ChannelType::Audio {
                    audio_type: av.audio_type.map(AudioStreamType::from_wire),
                },
                Vec::new(),
            );
        }
        return (
            ChannelType::Unknown {
                detail: format!(
                    "av_channel with stream_type={} and no audio or video configs",
                    av.stream_type
                ),
            },
            Vec::new(),
        );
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
    if let Some(navigation) = &desc.navigation_channel {
        let min_interval = Duration::from_millis(navigation.minimum_interval_ms.into());
        return (ChannelType::Navigation { min_interval }, Vec::new());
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
    (
        ChannelType::Unknown {
            detail: format!("no recognized service; descriptor fields {raw_fields:?}"),
        },
        Vec::new(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn says_when_the_car_was_last_heard() {
        let ms = |n| Some(Duration::from_millis(n));
        assert_eq!(
            last_heard_text(None, None, None),
            "the car had sent nothing in this session"
        );
        assert_eq!(
            last_heard_text(ms(40), None, ms(1)),
            "the car last sent something 40 ms ago; the last answer took 1 ms"
        );
        assert_eq!(
            last_heard_text(ms(4900), ms(3000), None),
            "the car last sent something 4900 ms ago; no answer yet to a ping from 3000 ms ago"
        );
    }

    #[test]
    fn only_real_failures_end_as_failed() {
        let ends = [
            (CloseCause::LocalShutdown, SessionEnd::PhoneStopped),
            (CloseCause::ShutdownTimeout, SessionEnd::PhoneStopped),
            (
                CloseCause::PeerShutdown { reason: 1 },
                SessionEnd::CarStopped,
            ),
            (
                CloseCause::Transport(CloseReason::Disconnected),
                SessionEnd::Disconnected,
            ),
            (
                CloseCause::Transport(CloseReason::Eof),
                SessionEnd::Disconnected,
            ),
            (
                CloseCause::Transport(CloseReason::StartedOver),
                SessionEnd::StartedOver,
            ),
            (CloseCause::PingTimeout, SessionEnd::Failed),
            (CloseCause::AuthFailed { status: -3 }, SessionEnd::Failed),
            (
                CloseCause::Transport(CloseReason::NoTlsSession),
                SessionEnd::Failed,
            ),
            (
                CloseCause::ProtocolError(Arc::new(SessionError::VideoNotReady)),
                SessionEnd::Failed,
            ),
        ];
        for (cause, end) in ends {
            assert_eq!(cause.end(), end, "{cause}");
        }
    }

    #[test]
    fn margins_are_split_evenly_unless_the_head_unit_gives_each_side() {
        let config = |sides: Option<[u32; 4]>| wifi::VideoConfig {
            video_resolution: 3,
            video_fps: 1,
            margin_width: 640,
            margin_height: 280,
            dpi: 160,
            additional_depth: None,
            video_codec_type: None,
            ui_config: sides.map(|[top, bottom, left, right]| wifi::UiConfig {
                margins: Some(wifi::Insets {
                    top: Some(top),
                    bottom: Some(bottom),
                    left: Some(left),
                    right: Some(right),
                }),
                content_insets: None,
                car_elements: Vec::new(),
            }),
        };
        let margins = |width, height, left, top| Margins {
            width,
            height,
            left,
            top,
        };
        let cases = [
            (None, margins(640, 280, 320, 140)),
            (Some([0; 4]), margins(640, 280, 320, 140)),
            // The picture in the top left corner.
            (Some([0, 280, 0, 640]), margins(640, 280, 0, 0)),
            (Some([80, 200, 40, 600]), margins(640, 280, 40, 80)),
            (Some([0, 0, u32::MAX, 1]), margins(u32::MAX, 0, u32::MAX, 0)),
        ];
        for (sides, expected) in cases {
            assert_eq!(Margins::from_config(&config(sides)), expected, "{sides:?}");
        }
    }

    #[test]
    fn ui_config_margins_are_read_from_the_wire() {
        use prost::Message as _;
        // ui_config (11) { margins (1) { top 0, bottom 280, left 0, right 640 },
        // and a field this crate doesn't read }.
        let wire = [
            0x5a, 0x0e, 0x0a, 0x0a, 0x08, 0x00, 0x10, 0x98, 0x02, 0x18, 0x00, 0x20, 0x80, 0x05,
            0x20, 0x00,
        ];
        let config = wifi::VideoConfig::decode(&wire[..]).expect("decodes");
        assert_eq!(
            Margins::from_config(&config),
            Margins {
                width: 640,
                height: 280,
                left: 0,
                top: 0,
            }
        );
    }

    #[test]
    fn the_edges_a_car_draws_over_are_read_from_the_wire() {
        use prost::Message as _;
        // ui_config (11) as a driver display may have it: { margins (1)
        // { bottom 360 }, content insets (2) { top 120, bottom 120, left 500,
        // right 500 }, and two fields this crate doesn't read }.
        let wire = [
            0x5a, 0x25, 0x0a, 0x09, 0x08, 0x00, 0x10, 0xe8, 0x02, 0x18, 0x00, 0x20, 0x00, 0x12,
            0x0a, 0x08, 0x78, 0x10, 0x78, 0x18, 0xf4, 0x03, 0x20, 0xf4, 0x03, 0x1a, 0x0a, 0x08,
            0x78, 0x10, 0x78, 0x18, 0xf4, 0x03, 0x20, 0xf4, 0x03, 0x20, 0x02,
        ];
        let config = wifi::VideoConfig::decode(&wire[..]).expect("decodes");
        assert_eq!(
            CoveredEdges::from_config(&config),
            CoveredEdges {
                left: 500,
                top: 120,
                right: 500,
                bottom: 120,
            }
        );
        assert_eq!(
            CoveredEdges::from_config(&wifi::VideoConfig::default()),
            CoveredEdges::default()
        );
    }

    #[test]
    fn a_video_config_in_a_codec_rustauto_can_send_is_preferred() {
        // MediaCodecType of each config, whether rustauto can send H.265, and
        // the chosen index and codec.
        type Case<'a> = (&'a [Option<u32>], bool, u32, VideoCodec);
        let cases: [Case; 8] = [
            (&[None, Some(7)], true, 0, VideoCodec::H264),
            (&[Some(3), Some(7)], true, 0, VideoCodec::H264),
            (&[Some(7), Some(7)], true, 0, VideoCodec::H265),
            (&[Some(7), Some(3)], true, 0, VideoCodec::H265),
            (&[Some(7), Some(3)], false, 1, VideoCodec::H264),
            (&[Some(6), Some(7)], true, 1, VideoCodec::H265),
            // Nothing it can send: H.264 all the same.
            (&[Some(7), Some(7)], false, 0, VideoCodec::H264),
            (&[Some(5)], true, 0, VideoCodec::H264),
        ];
        for (codecs, h265, index, codec) in cases {
            let configs: Vec<VideoConfigInfo> = codecs
                .iter()
                .map(|&raw| VideoConfigInfo {
                    resolution: VideoResolution::R1080p,
                    fps: VideoFps::Fps60,
                    margin_width: 0,
                    margin_height: 0,
                    margin_left: 0,
                    margin_top: 0,
                    covered: CoveredEdges::default(),
                    dpi: 160,
                    additional_depth: None,
                    codec: VideoCodec::from_wire(raw),
                })
                .collect();
            let chosen = choose_video_config(&configs, 0, h265).expect("a config");
            assert_eq!((chosen.0, chosen.1.codec), (index, codec), "{codecs:?}");
        }
    }

    #[test]
    fn a_video_config_with_unknown_numbers_is_passed_over() {
        let configs = |wire: &[(i32, i32)]| -> Vec<VideoConfigInfo> {
            wire.iter()
                .map(|&(resolution, fps)| VideoConfigInfo {
                    resolution: VideoResolution::from_wire(resolution),
                    fps: VideoFps::from_wire(fps),
                    margin_width: 0,
                    margin_height: 0,
                    margin_left: 0,
                    margin_top: 0,
                    covered: CoveredEdges::default(),
                    dpi: 160,
                    additional_depth: None,
                    codec: VideoCodec::H264,
                })
                .collect()
        };
        // (resolution, fps) of each config, the requested index, the chosen one.
        type Case<'a> = (&'a [(i32, i32)], usize, Option<u32>);
        let cases: [Case; 9] = [
            (&[(1, 2), (2, 2)], 0, Some(0)),
            (&[(1, 2), (2, 2)], 1, Some(1)),
            (&[(77, 2), (2, 2)], 0, Some(1)),
            (&[(1, 9), (77, 2), (2, 1)], 0, Some(2)),
            (&[(1, 2), (77, 2)], 1, Some(0)),
            // An unknown frame rate only when there's nothing better.
            (&[(77, 2), (2, 9)], 0, Some(1)),
            (&[(77, 2), (0, 1)], 0, None),
            (&[(1, 2)], 1, None),
            (&[], 0, None),
        ];
        for (wire, requested, expected) in cases {
            let configs = configs(wire);
            let chosen = choose_video_config(&configs, requested, true);
            assert_eq!(chosen.as_ref().map(|c| c.0), expected, "{wire:?}");
            if let Some((index, config)) = chosen {
                let index = usize::try_from(index).expect("small");
                assert_eq!(Some(&config), configs.get(index));
            }
        }
    }

    #[test]
    fn video_resolutions_follow_android_autos_numbering() {
        // VideoCodecResolutionType: 1-5 landscape up to 4K, 6-9 portrait.
        let expected = [
            (1, VideoResolution::R480p, (800, 480)),
            (2, VideoResolution::R720p, (1280, 720)),
            (3, VideoResolution::R1080p, (1920, 1080)),
            (4, VideoResolution::R1440p, (2560, 1440)),
            (5, VideoResolution::R2160p, (3840, 2160)),
            (6, VideoResolution::R720pPortrait, (720, 1280)),
            (7, VideoResolution::R1080pPortrait, (1080, 1920)),
            (8, VideoResolution::R1440pPortrait, (1440, 2560)),
            (9, VideoResolution::R2160pPortrait, (2160, 3840)),
        ];
        for (wire, resolution, size) in expected {
            assert_eq!(VideoResolution::from_wire(wire), resolution, "wire {wire}");
            assert_eq!(resolution.to_wire(), wire);
            assert_eq!(resolution.dimensions(), Some(size), "wire {wire}");
        }
        for wire in [0, 10, -1, i32::MAX] {
            assert_eq!(
                VideoResolution::from_wire(wire),
                VideoResolution::Unknown(wire)
            );
            assert_eq!(VideoResolution::Unknown(wire).to_wire(), wire);
            assert_eq!(VideoResolution::Unknown(wire).dimensions(), None);
        }
    }

    fn input_descriptor(screens: Vec<wifi::TouchScreenConfig>) -> wifi::ServiceDiscoveryResponse {
        wifi::ServiceDiscoveryResponse {
            channels: vec![wifi::ChannelDescriptor {
                channel_id: 4,
                input_channel: Some(wifi::InputChannel {
                    supported_keycodes: vec![3],
                    touch_screen_config: screens,
                    touch_pad_config: Vec::new(),
                }),
                ..Default::default()
            }],
            ..Default::default()
        }
    }

    fn screen(width: u32, height: u32, secondary: Option<bool>) -> wifi::TouchScreenConfig {
        wifi::TouchScreenConfig {
            width,
            height,
            r#type: Some(1),
            is_secondary: secondary,
        }
    }

    #[test]
    fn every_touch_screen_is_read_and_the_primary_one_is_used() {
        use prost::Message as _;
        // Made-up sizes. Read as a single field, protobuf merged the two
        // screens and kept the last one; now the first non-secondary wins.
        let resp = input_descriptor(vec![screen(1600, 600, Some(true)), screen(1024, 400, None)]);
        let info = parse_head_unit_info(&resp, &resp.encode_to_vec());
        assert_eq!(
            info.touch_screen(),
            Some(TouchScreenSize {
                width: 1024,
                height: 400
            })
        );
        let screens = info.touch_screens();
        assert_eq!(screens.len(), 2);
        assert!(
            screens
                .first()
                .is_some_and(|s| s.secondary && s.kind == Some(1))
        );

        // Two screens with no flags: the first one, not the last.
        let resp = input_descriptor(vec![screen(1024, 400, None), screen(1600, 600, None)]);
        let info = parse_head_unit_info(&resp, &resp.encode_to_vec());
        assert_eq!(info.touch_screen().map(|s| s.width), Some(1024));

        // Every screen marked secondary: still the first.
        let resp = input_descriptor(vec![
            screen(1600, 600, Some(true)),
            screen(1024, 400, Some(true)),
        ]);
        let info = parse_head_unit_info(&resp, &resp.encode_to_vec());
        assert_eq!(info.touch_screen().map(|s| s.width), Some(1600));

        // None at all.
        let resp = input_descriptor(Vec::new());
        let info = parse_head_unit_info(&resp, &resp.encode_to_vec());
        assert_eq!(info.touch_screen(), None);
        assert!(info.touch_screens().is_empty());
    }

    #[test]
    fn descriptor_bytes_are_split_per_channel_and_hex_is_lowercase() {
        use prost::Message as _;
        let resp = input_descriptor(vec![screen(1024, 400, None)]);
        let raw = resp.encode_to_vec();
        let descriptors = channel_descriptor_bytes(&raw);
        let expected = resp.channels.first().map(prost::Message::encode_to_vec);
        assert_eq!(descriptors.len(), 1);
        assert_eq!(descriptors.first().map(|d| d.to_vec()), expected);
        assert_eq!(hex(&[0x00, 0x0a, 0xff]), "000aff");
    }

    #[test]
    fn video_frame_rates_follow_android_autos_numbering() {
        // VideoFrameRateType: VIDEO_FPS_60 = 1, VIDEO_FPS_30 = 2. A head unit
        // that sends 2 wants 30 fps, not 60.
        for (wire, fps, hz) in [(1, VideoFps::Fps60, 60), (2, VideoFps::Fps30, 30)] {
            assert_eq!(VideoFps::from_wire(wire), fps, "wire {wire}");
            assert_eq!(fps.to_wire(), wire);
            assert_eq!(fps.as_u32(), Some(hz));
        }
        assert_eq!(
            wifi::video_fps::Enum::_30 as i32,
            VideoFps::Fps30.to_wire(),
            "the proto and VideoFps must agree"
        );
        assert_eq!(wifi::video_fps::Enum::_60 as i32, VideoFps::Fps60.to_wire());
        for wire in [0, 3, -1, i32::MAX] {
            assert_eq!(VideoFps::from_wire(wire), VideoFps::Unknown(wire));
            assert_eq!(VideoFps::Unknown(wire).to_wire(), wire);
            assert_eq!(VideoFps::Unknown(wire).as_u32(), None);
        }
    }

    #[test]
    fn portrait_video_config_parses_to_a_portrait_size() {
        let desc = wifi::ChannelDescriptor {
            channel_id: 3,
            av_channel: Some(wifi::AvChannel {
                stream_type: wifi::av_stream_type::Enum::Video as i32,
                video_configs: vec![wifi::VideoConfig {
                    video_resolution: wifi::video_resolution::Enum::_720pPortrait as i32,
                    video_fps: 1,
                    margin_width: 0,
                    margin_height: 0,
                    dpi: 160,
                    additional_depth: None,
                    video_codec_type: None,
                    ui_config: None,
                }],
                ..Default::default()
            }),
            ..Default::default()
        };
        let (kind, configs) = parse_channel_descriptor(&desc, &[1, 3]);
        assert_eq!(kind, ChannelType::Video);
        let config = configs.first().expect("one video config");
        assert_eq!(config.resolution, VideoResolution::R720pPortrait);
        assert_eq!(config.resolution.dimensions(), Some((720, 1280)));
    }

    #[test]
    fn av_channel_with_video_configs_is_video_whatever_the_stream_type() {
        let desc = wifi::ChannelDescriptor {
            channel_id: 2,
            av_channel: Some(wifi::AvChannel {
                stream_type: 7,
                video_configs: vec![wifi::VideoConfig {
                    video_resolution: 2,
                    video_fps: 1,
                    margin_width: 0,
                    margin_height: 0,
                    dpi: 160,
                    additional_depth: None,
                    video_codec_type: None,
                    ui_config: None,
                }],
                ..Default::default()
            }),
            ..Default::default()
        };
        let (kind, configs) = parse_channel_descriptor(&desc, &[1, 3]);
        assert_eq!(kind, ChannelType::Video);
        assert_eq!(configs.len(), 1);
    }

    #[test]
    fn unknown_descriptor_reports_stream_type_or_fields() {
        let av = wifi::ChannelDescriptor {
            channel_id: 2,
            av_channel: Some(wifi::AvChannel {
                stream_type: 7,
                ..Default::default()
            }),
            ..Default::default()
        };
        let (kind, _) = parse_channel_descriptor(&av, &[1, 3]);
        assert!(
            matches!(&kind, ChannelType::Unknown { detail } if detail.contains("stream_type=7")),
            "{kind:?}"
        );

        let none = wifi::ChannelDescriptor {
            channel_id: 2,
            ..Default::default()
        };
        let (kind, _) = parse_channel_descriptor(&none, &[1, 21]);
        assert!(
            matches!(&kind, ChannelType::Unknown { detail } if detail.contains("[1, 21]")),
            "{kind:?}"
        );
    }
}
