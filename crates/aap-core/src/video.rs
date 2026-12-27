//! Sans-I/O AAP video channel state machine.
//!
//! Owned and fed by [`crate::session::Session`]. Handles:
//! 1. Sending `SETUP_REQUEST` with the chosen video config index once the
//!    video channel opens.
//! 2. Handling `SETUP_RESPONSE`: closing on non-OK status, storing
//!    `max_unacked` (clamping `0` to `1`), and requesting video focus.
//! 3. Handling `VIDEO_FOCUS_INDICATION`: starting a new session on `FOCUSED`
//!    (`START_INDICATION`, `VideoStarted`, `KeyframeNeeded`, `VideoWindow`) and
//!    pausing on `UNFOCUSED` (`STOP_INDICATION`, `VideoPaused`, `VideoWindow`).
//! 4. Credit-window pacing via `AV_MEDIA_ACK_INDICATION`: tracks `in_flight`
//!    frames against `max_unacked`, rejects out-of-window or unfocused frames
//!    without dropping or queuing silently, and sends codec config (SPS/PPS)
//!    without consuming credits.
//!    Head units on newer protocol versions send no acknowledgements
//!    ([`VideoChannel::expect_no_acks`]); there a frame counts as in flight
//!    until the transport has written it, so a slow connection still holds the
//!    phone back.
//! 5. Restarting the stream on request ([`VideoChannel::restart`]): it stops,
//!    and [`RESTART_GAP`] later starts again with a new session id, without
//!    giving up video focus. [`VideoChannel::recover`] does the same when the
//!    phone's encoder failed.
//! 6. Asking for focus back while the head unit shows its own screen
//!    ([`VideoChannel::projected_focus_request`]).

use std::fmt;
use std::time::{Duration, Instant};

use aap_proto::wifi;
use bytes::Bytes;
use prost::Message as _;

use crate::av::{self, AvMessage, FocusKind};
use crate::error::SessionError;
use crate::framing::MessageFlags;
use crate::session::{CloseCause, SessionEvent, SessionOutput, SessionState, VideoConfigInfo};
use crate::wire_fields::hex;
use crate::writer::{OutgoingMessage, Priority};

/// How long a restart leaves between stopping the stream and starting the next
/// one. The head unit gets time to put its decoder away, and frames the old
/// encoder still had on their way die out instead of landing in the new
/// stream ahead of its keyframe.
pub const RESTART_GAP: Duration = Duration::from_millis(500);

/// Lifecycle state of the sans-I/O [`VideoChannel`] state machine.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VideoState {
    /// `SETUP_REQUEST` sent; waiting for `SETUP_RESPONSE`.
    AwaitingSetupResponse,
    /// `SETUP_RESPONSE` OK and `VIDEO_FOCUS_REQUEST` sent; waiting for focus.
    AwaitingFocus,
    /// Focused and streaming; `START_INDICATION` sent and frames accepted up to `max_unacked`.
    Focused,
    /// Focus lost; paused until a subsequent `VIDEO_FOCUS_INDICATION(FOCUSED)`.
    Unfocused,
    /// Stopped by [`VideoChannel::restart`] or [`VideoChannel::recover`] while focused; the next
    /// [`VideoChannel::tick`] at or after `start_at` starts a new stream.
    Restarting {
        /// When the new stream may start.
        start_at: Instant,
    },
    /// Permanently closed (setup failed or session closed/shutting down).
    Closed,
}

impl fmt::Display for VideoState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let name = match self {
            Self::AwaitingSetupResponse => "AwaitingSetupResponse",
            Self::AwaitingFocus => "AwaitingFocus",
            Self::Focused => "Focused",
            Self::Unfocused => "Unfocused",
            Self::Restarting { .. } => "Restarting",
            Self::Closed => "Closed",
        };
        f.write_str(name)
    }
}

/// Why [`VideoChannel`] starts a stream.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum StartCause {
    /// The head unit gave video focus, asked for or not.
    Focus { unrequested: bool },
    /// [`VideoChannel::restart`], after its gap.
    Restart,
}

/// Reason a producer-submitted [`crate::session::SessionInput::VideoFrame`] was
/// rejected without closing the session.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum VideoRejectReason {
    /// Video channel has not started yet, is unfocused, or the session is closing.
    NotReady,
    /// All `max_unacked` credits are currently in flight.
    WindowFull {
        /// Frames currently awaiting acknowledgement.
        in_flight: u32,
        /// Maximum unacknowledged frames allowed by the head unit.
        max_unacked: u32,
    },
}

impl fmt::Display for VideoRejectReason {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::NotReady => f.write_str("video channel not ready or unfocused"),
            Self::WindowFull {
                in_flight,
                max_unacked,
            } => write!(
                f,
                "video window full ({in_flight}/{max_unacked} frames in flight)"
            ),
        }
    }
}

/// Result of feeding one incoming video-channel message into [`VideoChannel`].
#[derive(Debug, Clone)]
pub struct VideoStep {
    /// Outgoing wire messages and application events produced by this step.
    pub outputs: Vec<SessionOutput>,
    /// If set, the video channel encountered a fatal error (such as setup
    /// failure) and the owning [`crate::session::Session`] must close with this
    /// cause.
    pub close: Option<CloseCause>,
}

impl VideoStep {
    const fn empty() -> Self {
        Self {
            outputs: Vec::new(),
            close: None,
        }
    }
}

/// Sans-I/O video channel state machine owned by [`crate::session::Session`].
#[derive(Debug)]
pub struct VideoChannel {
    channel: u8,
    config_index: u32,
    config: VideoConfigInfo,
    state: VideoState,
    max_unacked: u32,
    // TODO: verify against DHU: session id scheme in START_INDICATION
    // (monotonic positive integer starting at 1 vs starting at 0).
    next_session_id: i32,
    current_session_id: Option<i32>,
    in_flight: u32,
    last_emitted_available: u32,
    /// Whether the head unit acknowledges frames. If not, `in_flight` counts
    /// the frames the transport hasn't written yet, whichever stream they
    /// belong to, so it carries over from one stream to the next.
    acks: bool,
    /// Latest focus the head unit announced before `SETUP_RESPONSE` arrived.
    /// Applied once setup completes instead of being thrown away.
    early_focus: Option<FocusKind>,
    /// Whether an ACK with a non-matching session id was already logged for
    /// the current START session.
    session_mismatch_logged: bool,
}

impl VideoChannel {
    /// Creates a new [`VideoChannel`] upon `CHANNEL_OPEN_RESPONSE(OK)` and
    /// immediately produces the encrypted `SETUP_REQUEST` for `config_index`.
    #[must_use]
    pub fn open(
        channel: u8,
        config_index: u32,
        config: VideoConfigInfo,
    ) -> (Self, Vec<SessionOutput>) {
        let video = Self {
            channel,
            config_index,
            config,
            state: VideoState::AwaitingSetupResponse,
            max_unacked: 0,
            next_session_id: 1,
            current_session_id: None,
            in_flight: 0,
            last_emitted_available: 0,
            acks: true,
            early_focus: None,
            session_mismatch_logged: false,
        };
        // Field 1 of SETUP_REQUEST is the media codec type, not the config
        // index (see `av::media_codec`). The config index goes in START.
        let setup_req = video.control_msg(&AvMessage::SetupRequest(wifi::AvChannelSetupRequest {
            config_index: video.config.codec.to_wire(),
        }));
        (video, vec![SessionOutput::Send(setup_req)])
    }

    /// The head unit won't acknowledge frames: a credit comes back when the
    /// frame is written ([`Self::on_frame_written`]). Called right after
    /// [`Self::open`].
    pub fn expect_no_acks(&mut self) {
        self.acks = false;
    }

    /// Whether the head unit acknowledges frames.
    #[must_use]
    pub const fn acks(&self) -> bool {
        self.acks
    }

    /// The transport wrote a frame. That frees its credit if the head unit
    /// doesn't acknowledge frames, and means nothing otherwise.
    pub fn on_frame_written(&mut self) -> Vec<SessionOutput> {
        let mut outputs = Vec::new();
        if !self.acks {
            self.in_flight = self.in_flight.saturating_sub(1);
            self.emit_window_if_changed(&mut outputs);
        }
        outputs
    }

    /// Forgets the frames of a stream that is over: the head unit won't
    /// acknowledge them any more. Without acknowledgements they are still
    /// waiting to be written.
    const fn forget_in_flight(&mut self) {
        if self.acks {
            self.in_flight = 0;
        }
    }

    /// Logical AAP channel id of this video channel.
    #[must_use]
    pub const fn channel(&self) -> u8 {
        self.channel
    }

    /// Zero-based index of the chosen video config, sent in `START_INDICATION`.
    #[must_use]
    pub const fn config_index(&self) -> u32 {
        self.config_index
    }

    /// Chosen video configuration advertised by the head unit.
    #[must_use]
    pub const fn config(&self) -> &VideoConfigInfo {
        &self.config
    }

    /// Current [`VideoState`].
    #[must_use]
    pub const fn state(&self) -> VideoState {
        self.state
    }

    /// Negotiated `max_unacked` credit window once `SETUP_RESPONSE(OK)` has
    /// arrived (`>= 1`), or `None` before setup completes.
    #[must_use]
    pub const fn max_unacked(&self) -> Option<u32> {
        if self.max_unacked == 0 {
            None
        } else {
            Some(self.max_unacked)
        }
    }

    /// Active `START_INDICATION` session id while focused, if any.
    #[must_use]
    pub const fn current_session_id(&self) -> Option<i32> {
        self.current_session_id
    }

    /// Number of currently unacknowledged media frames in flight.
    #[must_use]
    pub const fn in_flight(&self) -> u32 {
        self.in_flight
    }

    /// Whether the stream is focused with every credit in flight, so no frame
    /// can go out until the head unit acknowledges one.
    #[must_use]
    pub const fn window_is_full(&self) -> bool {
        matches!(self.state, VideoState::Focused) && self.in_flight >= self.max_unacked
    }

    /// Number of free frame credits currently available (`0` when not focused).
    #[must_use]
    pub const fn available_credits(&self) -> u32 {
        if matches!(self.state, VideoState::Focused) {
            self.max_unacked.saturating_sub(self.in_flight)
        } else {
            0
        }
    }

    /// The `VIDEO_FOCUS_REQUEST` that asks the head unit to show its own
    /// screen (native focus), or `None` unless this channel is focused.
    ///
    /// `focus_mode` 2 is `UNFOCUSED` in the vendored proto (`NATIVE` in newer
    /// protocol notes); `focus_reason` 2 is `UNK_2` (`LAUNCH_NATIVE`). The head
    /// unit answers with a `VIDEO_FOCUS_INDICATION` that pauses the stream.
    #[must_use]
    pub fn native_focus_request(&self) -> Option<OutgoingMessage> {
        if self.state != VideoState::Focused {
            return None;
        }
        Some(
            self.control_msg(&AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
                disp_index: None,
                focus_mode: wifi::video_focus_mode::Enum::Unfocused as i32,
                focus_reason: wifi::video_focus_reason::Enum::Unk2 as i32,
            })),
        )
    }

    /// The `VIDEO_FOCUS_REQUEST` that asks the head unit to show rustauto
    /// again (projected focus), or `None` unless this channel is waiting for
    /// focus: the head unit is showing its own screen, or hasn't answered the
    /// first request yet.
    ///
    /// It's the same request that starts video after setup. A head unit that
    /// agrees answers with a `VIDEO_FOCUS_INDICATION` that starts a new
    /// stream; one that doesn't keeps its own screen.
    #[must_use]
    pub fn projected_focus_request(&self) -> Option<OutgoingMessage> {
        matches!(
            self.state,
            VideoState::Unfocused | VideoState::AwaitingFocus
        )
        .then(|| self.control_msg(&Self::projected_focus()))
    }

    fn projected_focus() -> AvMessage {
        // TODO: verify against DHU: whether VIDEO_FOCUS_REQUEST accepts
        // focus_reason = NONE (0) and disp_index = None (or requires disp_index = Some(0)).
        AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
            disp_index: None,
            focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
            focus_reason: wifi::video_focus_reason::Enum::None as i32,
        })
    }

    /// Stops the stream and, [`RESTART_GAP`] later, starts it again
    /// ([`Self::tick`]) with a new session id and a new encoder, for a head
    /// unit whose picture is stuck. Focus is kept, and nothing else in the
    /// session changes.
    ///
    /// Also asks for projected focus, in case the head unit is showing
    /// something else while it still counts rustauto as focused. One that is
    /// showing rustauto answers with the focus it already gave.
    ///
    /// Returns no outputs (and does nothing) unless this channel is focused,
    /// so asking again during the gap is ignored.
    pub fn restart(&mut self, now: Instant) -> Vec<SessionOutput> {
        let mut outputs = self.recover(now);
        if !outputs.is_empty() {
            outputs.push(SessionOutput::Send(
                self.media_msg(&Self::projected_focus()),
            ));
        }
        outputs
    }

    /// [`Self::restart`] without the request for focus, for a restart nobody
    /// pressed a button for: the head unit may be showing its backup camera
    /// while it still counts rustauto as focused.
    pub fn recover(&mut self, now: Instant) -> Vec<SessionOutput> {
        if self.state != VideoState::Focused {
            return Vec::new();
        }
        tracing::info!(
            channel = self.channel,
            session = self.current_session_id,
            in_flight = self.in_flight,
            "restarting the picture: stopping the video stream"
        );
        self.state = VideoState::Restarting {
            start_at: now.checked_add(RESTART_GAP).unwrap_or(now),
        };
        self.current_session_id = None;
        self.forget_in_flight();
        let mut outputs = vec![
            SessionOutput::Send(self.stop_msg()),
            SessionOutput::Event(SessionEvent::VideoPaused),
        ];
        self.emit_window_if_changed(&mut outputs);
        outputs
    }

    /// Starts the new stream once a [`Self::restart`]'s gap is over. Called on
    /// every session tick; returns no outputs otherwise.
    pub fn tick(&mut self, now: Instant) -> Vec<SessionOutput> {
        match self.state {
            VideoState::Restarting { start_at } if now >= start_at => {
                self.start_session(StartCause::Restart)
            }
            _ => Vec::new(),
        }
    }

    /// Feeds one incoming decrypted channel-specific (`control = false`) video
    /// message payload into the state machine.
    pub fn handle_message(
        &mut self,
        payload: &[u8],
        session_state: SessionState,
    ) -> Result<VideoStep, SessionError> {
        let decoded = av::decode(payload)?;
        match decoded {
            AvMessage::SetupResponse(resp) => self.on_setup_response(resp, session_state),
            AvMessage::VideoFocusIndication(ind) => Ok(self.on_focus_indication(ind)),
            AvMessage::MediaAck(ack) => Ok(self.on_media_ack(ack)),
            AvMessage::UpdateUiConfigRequest(config) => Ok(self.on_ui_config_request(config)),
            // Only the phone sends these; nothing to act on.
            AvMessage::UpdateUiConfigReply(_) => Ok(VideoStep::empty()),
            AvMessage::Unknown { id, .. } => {
                tracing::warn!(
                    channel = self.channel,
                    id = format_args!("0x{id:04x}"),
                    "ignoring unknown AV message id on video channel"
                );
                Ok(VideoStep::empty())
            }
            other => Err(SessionError::UnexpectedMessage {
                state: session_state,
                id: other.id(),
            }),
        }
    }

    /// Submits one H.264 Annex B access unit or codec config (`SPS`/`PPS`) to
    /// the video channel.
    ///
    /// - Returns [`SessionError::VideoNotReady`] before focus/start or while
    ///   unfocused/closed.
    /// - During a restart's gap, returns no outputs: the frame comes from the
    ///   encoder the restart is replacing, so it goes with its stream.
    /// - Both codec config and frames consume one credit, because head units
    ///   ACK `AV_MEDIA_INDICATION` as well as timestamped media. Either returns
    ///   [`SessionError::VideoWindowFull`] if `in_flight >= max_unacked`,
    ///   never dropping or silently queuing.
    /// - Codec config (`codec_config == true`) goes out as
    ///   `AV_MEDIA_INDICATION` (`0x0001`); frames go out as
    ///   `AV_MEDIA_WITH_TIMESTAMP_INDICATION` (`0x0000`). Either emits
    ///   [`SessionEvent::VideoWindow`] when the free credit count changes.
    pub fn submit_frame(
        &mut self,
        data: Bytes,
        timestamp_us: u64,
        codec_config: bool,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        if matches!(self.state, VideoState::Restarting { .. }) {
            tracing::debug!(
                channel = self.channel,
                "discarding a frame of the stream that is being restarted"
            );
            return Ok(Vec::new());
        }
        if self.state != VideoState::Focused {
            return Err(SessionError::VideoNotReady);
        }

        if self.in_flight >= self.max_unacked {
            return Err(SessionError::VideoWindowFull {
                in_flight: self.in_flight,
                max_unacked: self.max_unacked,
            });
        }

        self.in_flight = self.in_flight.saturating_add(1);
        let msg = if codec_config {
            self.media_msg(&AvMessage::MediaIndication { data })
        } else {
            self.media_msg(&AvMessage::MediaWithTimestamp { timestamp_us, data })
        };
        let mut outputs = vec![SessionOutput::Send(msg)];
        self.emit_window_if_changed(&mut outputs);
        Ok(outputs)
    }

    /// Stops video streaming (e.g. during graceful local shutdown), emitting
    /// `STOP_INDICATION` and `VideoPaused` if currently focused.
    pub fn stop(&mut self) -> Vec<SessionOutput> {
        let mut outputs = Vec::new();
        if self.state == VideoState::Focused {
            outputs.push(SessionOutput::Send(self.stop_msg()));
            self.state = VideoState::Closed;
            self.current_session_id = None;
            self.forget_in_flight();
            outputs.push(SessionOutput::Event(SessionEvent::VideoPaused));
            self.emit_window_if_changed(&mut outputs);
        } else {
            self.state = VideoState::Closed;
            self.current_session_id = None;
            self.forget_in_flight();
        }
        outputs
    }

    /// Marks the video channel permanently closed without emitting wire frames
    /// (called when the owning session closes).
    pub fn mark_closed(&mut self) {
        self.state = VideoState::Closed;
        self.current_session_id = None;
        self.forget_in_flight();
    }

    fn on_setup_response(
        &mut self,
        resp: wifi::AvChannelSetupResponse,
        session_state: SessionState,
    ) -> Result<VideoStep, SessionError> {
        if self.state != VideoState::AwaitingSetupResponse {
            return Err(SessionError::UnexpectedMessage {
                state: session_state,
                id: av::msg_id::SETUP_RESPONSE,
            });
        }

        if resp.media_status != wifi::av_channel_setup_status::Enum::Ok as i32 {
            tracing::warn!(
                channel = self.channel,
                media_status = resp.media_status,
                max_unacked = resp.max_unacked,
                configs = ?resp.configs,
                "video SETUP_RESPONSE failed; closing session"
            );
            self.state = VideoState::Closed;
            return Ok(VideoStep {
                outputs: Vec::new(),
                close: Some(CloseCause::VideoSetupFailed {
                    channel: self.channel,
                    status: resp.media_status,
                }),
            });
        }

        let max_unacked = if resp.max_unacked == 0 {
            tracing::warn!(
                channel = self.channel,
                "head unit reported max_unacked=0 in video SETUP_RESPONSE; treating as 1"
            );
            1
        } else {
            resp.max_unacked
        };

        tracing::info!(
            channel = self.channel,
            media_status = resp.media_status,
            max_unacked,
            configs = ?resp.configs,
            "video SETUP_RESPONSE OK (max_unacked={max_unacked})"
        );

        self.max_unacked = max_unacked;
        self.state = VideoState::AwaitingFocus;

        if !resp.configs.is_empty() && !resp.configs.contains(&self.config_index) {
            tracing::warn!(
                channel = self.channel,
                chosen = self.config_index,
                accepted = ?resp.configs,
                "head unit's SETUP_RESPONSE does not list our chosen video config"
            );
        }

        match self.early_focus.take() {
            Some(FocusKind::Projected) => {
                // The head unit already put projection on screen: start now
                // rather than asking for focus it has already given.
                tracing::info!(
                    channel = self.channel,
                    "applying video focus (projected) received before SETUP_RESPONSE"
                );
                return Ok(VideoStep {
                    outputs: self.start_session(StartCause::Focus { unrequested: true }),
                    close: None,
                });
            }
            Some(FocusKind::Native) => {
                // The head unit is showing its own UI. Respect that and wait
                // for it to hand projection to us.
                tracing::info!(
                    channel = self.channel,
                    "head unit reported native focus before SETUP_RESPONSE; waiting for focus"
                );
                self.state = VideoState::Unfocused;
                return Ok(VideoStep {
                    outputs: vec![SessionOutput::Event(SessionEvent::NativeScreen {
                        transient: false,
                    })],
                    close: None,
                });
            }
            Some(FocusKind::Unknown) | None => {}
        }

        Ok(VideoStep {
            outputs: vec![SessionOutput::Send(
                self.control_msg(&Self::projected_focus()),
            )],
            close: None,
        })
    }

    fn on_focus_indication(&mut self, ind: wifi::VideoFocusIndication) -> VideoStep {
        if self.state == VideoState::Closed {
            return VideoStep::empty();
        }
        let kind = FocusKind::from_mode(ind.focus_mode);
        if kind == FocusKind::Unknown {
            tracing::warn!(
                channel = self.channel,
                focus_mode = ind.focus_mode,
                unrequested = ind.unrequested,
                "ignoring VIDEO_FOCUS_INDICATION with unrecognized focus_mode"
            );
            return VideoStep::empty();
        }
        if self.state == VideoState::AwaitingSetupResponse {
            tracing::info!(
                channel = self.channel,
                focus_mode = ind.focus_mode,
                unrequested = ind.unrequested,
                "VIDEO_FOCUS_INDICATION before SETUP_RESPONSE; will apply after setup"
            );
            self.early_focus = Some(kind);
            return VideoStep::empty();
        }

        match kind {
            FocusKind::Projected if self.state == VideoState::Focused => {
                // A head unit may grant focus unrequested and then again in
                // reply to our VIDEO_FOCUS_REQUEST, or switch between
                // projected (1) and projected-without-input (4). Restarting
                // would send a second START_INDICATION and reset the credit
                // count while frames are still unacknowledged, so the window
                // could be exceeded.
                tracing::debug!(
                    channel = self.channel,
                    focus_mode = ind.focus_mode,
                    unrequested = ind.unrequested,
                    "ignoring repeated projected VIDEO_FOCUS_INDICATION while already focused"
                );
                VideoStep::empty()
            }
            FocusKind::Projected if matches!(self.state, VideoState::Restarting { .. }) => {
                tracing::debug!(
                    channel = self.channel,
                    focus_mode = ind.focus_mode,
                    unrequested = ind.unrequested,
                    "ignoring projected VIDEO_FOCUS_INDICATION during a restart; the stream is about to start"
                );
                VideoStep::empty()
            }
            FocusKind::Projected => VideoStep {
                outputs: self.start_session(StartCause::Focus {
                    unrequested: ind.unrequested,
                }),
                close: None,
            },
            FocusKind::Native => VideoStep {
                outputs: self.pause(ind.focus_mode, ind.unrequested),
                close: None,
            },
            FocusKind::Unknown => VideoStep::empty(),
        }
    }

    /// Newer head units send the margins and insets to draw with once video
    /// has focus, and expect the phone to confirm them. The ones from service
    /// discovery stay in use; the log has the bytes in case they differ.
    fn on_ui_config_request(&self, config: Bytes) -> VideoStep {
        let elements = wifi::UiConfig::decode(config.clone())
            .map(|ui| ui.car_elements)
            .ok();
        tracing::info!(
            channel = self.channel,
            ?elements,
            "head unit UI config: {}; confirming it",
            hex(&config)
        );
        if config.is_empty() || self.state == VideoState::Closed {
            return VideoStep::empty();
        }
        VideoStep {
            // Behind the START it belongs to.
            outputs: vec![SessionOutput::Send(
                self.media_msg(&AvMessage::UpdateUiConfigReply(config)),
            )],
            close: None,
        }
    }

    fn start_session(&mut self, cause: StartCause) -> Vec<SessionOutput> {
        let session_id = self.allocate_session_id();
        self.current_session_id = Some(session_id);
        self.forget_in_flight();
        self.state = VideoState::Focused;
        self.session_mismatch_logged = false;

        let start = AvMessage::StartIndication(wifi::AvChannelStartIndication {
            session: session_id,
            config: self.config_index,
        });
        match cause {
            StartCause::Focus { unrequested } => {
                tracing::info!(
                    channel = self.channel,
                    session = session_id,
                    config = self.config_index,
                    codec = ?self.config.codec,
                    max_unacked = self.max_unacked,
                    unrequested,
                    "video focus granted; starting video session {session_id}"
                );
            }
            StartCause::Restart => {
                tracing::info!(
                    channel = self.channel,
                    session = session_id,
                    config = self.config_index,
                    max_unacked = self.max_unacked,
                    "restarting the picture: starting video session {session_id}"
                );
            }
        }

        let mut outputs = vec![
            // In the same queue as the previous stream's frames and STOP, which
            // must go first.
            SessionOutput::Send(self.media_msg(&start)),
            SessionOutput::Event(SessionEvent::VideoStarted {
                config: self.config.clone(),
                max_unacked: self.max_unacked,
            }),
            SessionOutput::Event(SessionEvent::KeyframeNeeded),
        ];
        if self.available_credits() == 0 {
            // The previous stream's frames still take up the whole window,
            // which VideoStarted presents as free.
            outputs.push(SessionOutput::Event(SessionEvent::VideoWindow {
                available: 0,
            }));
        }
        self.emit_window_if_changed(&mut outputs);
        outputs
    }

    fn pause(&mut self, focus_mode: i32, unrequested: bool) -> Vec<SessionOutput> {
        let was_focused = self.state == VideoState::Focused;
        let was_awaiting_focus = self.state == VideoState::AwaitingFocus;
        let was_unfocused = self.state == VideoState::Unfocused;
        self.state = VideoState::Unfocused;
        self.current_session_id = None;
        self.forget_in_flight();

        tracing::info!(
            channel = self.channel,
            focus_mode,
            unrequested,
            was_focused,
            "video focus lost (head unit showing native UI)"
        );

        let mut outputs = Vec::new();
        if was_focused {
            // TODO: verify against DHU: whether STOP_INDICATION should be
            // sent when losing focus on a native VIDEO_FOCUS_INDICATION.
            outputs.push(SessionOutput::Send(self.stop_msg()));
        }
        if was_focused || was_awaiting_focus {
            outputs.push(SessionOutput::Event(SessionEvent::VideoPaused));
        }
        if !was_unfocused {
            outputs.push(SessionOutput::Event(SessionEvent::NativeScreen {
                transient: focus_mode == av::NATIVE_TRANSIENT,
            }));
        }
        self.emit_window_if_changed(&mut outputs);
        outputs
    }

    fn on_media_ack(&mut self, ack: wifi::AvMediaAckIndication) -> VideoStep {
        if !self.acks {
            // Its credits already came back when the frames were written.
            tracing::debug!(
                channel = self.channel,
                session = ack.session,
                value = ack.value,
                "ignoring AV_MEDIA_ACK_INDICATION: this protocol version doesn't use them"
            );
            return VideoStep::empty();
        }
        if self.state != VideoState::Focused {
            tracing::debug!(
                channel = self.channel,
                session = ack.session,
                value = ack.value,
                state = %self.state,
                "ignoring AV_MEDIA_ACK_INDICATION while video is not focused"
            );
            return VideoStep::empty();
        }

        if let Some(current) = self.current_session_id
            && ack.session >= 1
            && ack.session < current
        {
            // A late ACK for an earlier START session: its frames were already
            // written off when that session ended.
            tracing::debug!(
                channel = self.channel,
                current_session = current,
                ack_session = ack.session,
                value = ack.value,
                "ignoring AV_MEDIA_ACK_INDICATION for an earlier video session"
            );
            return VideoStep::empty();
        }
        if self.current_session_id != Some(ack.session) {
            // The DHU (2.0) ACKs codec config (AV_MEDIA_INDICATION) with
            // session 0 rather than the START session id. Ignoring that ACK
            // leaks a credit for the whole session; with max_unacked = 2 the
            // stream then stalls on the first frame the head unit holds. ACKs
            // only arrive while focused and in_flight is reset on every START,
            // so count the credit and log once per session. ACKs for earlier
            // sessions we issued are dropped above.
            if !self.session_mismatch_logged {
                self.session_mismatch_logged = true;
                tracing::info!(
                    channel = self.channel,
                    expected_session = ?self.current_session_id,
                    actual_session = ack.session,
                    value = ack.value,
                    "AV_MEDIA_ACK_INDICATION carries a different session id; counting it anyway (logged once per session)"
                );
            }
        }

        // An ACK always acknowledges at least one frame. A head unit that
        // leaves the count out (it decodes as 0) would otherwise never hand a
        // credit back, and the stream would stop for good once the window
        // filled.
        let acked = ack.value.max(1);
        if acked > self.in_flight {
            tracing::warn!(
                channel = self.channel,
                session = ack.session,
                ack_value = ack.value,
                in_flight = self.in_flight,
                "AV_MEDIA_ACK_INDICATION value exceeded in_flight; saturating to 0"
            );
        }

        self.in_flight = self.in_flight.saturating_sub(acked);
        let mut outputs = Vec::new();
        self.emit_window_if_changed(&mut outputs);
        VideoStep {
            outputs,
            close: None,
        }
    }

    fn allocate_session_id(&mut self) -> i32 {
        let id = self.next_session_id;
        // TODO: verify against DHU: session id scheme in START_INDICATION
        // (monotonic positive integer starting at 1 vs starting at 0).
        self.next_session_id = self.next_session_id.checked_add(1).unwrap_or(1);
        id
    }

    fn emit_window_if_changed(&mut self, outputs: &mut Vec<SessionOutput>) {
        let available = self.available_credits();
        if available != self.last_emitted_available {
            self.last_emitted_available = available;
            outputs.push(SessionOutput::Event(SessionEvent::VideoWindow {
                available,
            }));
        }
    }

    fn control_msg(&self, msg: &AvMessage) -> OutgoingMessage {
        OutgoingMessage {
            channel: self.channel,
            flags: MessageFlags::new(false, true),
            priority: Priority::Control,
            payload: av::encode(msg),
        }
    }

    /// `STOP_INDICATION`, behind the frames still queued rather than ahead of
    /// them: a frame arriving after STOP belongs to no stream, or to the next.
    fn stop_msg(&self) -> OutgoingMessage {
        self.media_msg(&AvMessage::StopIndication(wifi::AvChannelStopIndication {}))
    }

    /// A message that must keep its place among the frames: the frames
    /// themselves, and the START and STOP around them.
    fn media_msg(&self, msg: &AvMessage) -> OutgoingMessage {
        OutgoingMessage {
            channel: self.channel,
            flags: MessageFlags::new(false, true),
            priority: Priority::Video,
            payload: av::encode(msg),
        }
    }
}

#[cfg(test)]
mod tests {
    use aap_proto::wifi;
    use bytes::Bytes;

    use super::*;
    use crate::session::{VideoCodec, VideoFps, VideoResolution};

    fn sample_config() -> VideoConfigInfo {
        VideoConfigInfo {
            resolution: VideoResolution::R480p,
            fps: VideoFps::Fps30,
            margin_width: 0,
            margin_height: 0,
            margin_left: 0,
            margin_top: 0,
            covered: crate::session::CoveredEdges::default(),
            dpi: 160,
            additional_depth: None,
            codec: VideoCodec::H264,
        }
    }

    fn sends(outputs: &[SessionOutput]) -> Vec<&OutgoingMessage> {
        outputs
            .iter()
            .filter_map(|o| match o {
                SessionOutput::Send(m) => Some(m),
                _ => None,
            })
            .collect()
    }

    fn events(outputs: &[SessionOutput]) -> Vec<&SessionEvent> {
        outputs
            .iter()
            .filter_map(|o| match o {
                SessionOutput::Event(e) => Some(e),
                _ => None,
            })
            .collect()
    }

    fn setup_and_focus(max_unacked: u32) -> (VideoChannel, i32) {
        let (mut video, open_out) = VideoChannel::open(2, 0, sample_config());
        let open_sends = sends(&open_out);
        assert_eq!(open_sends.len(), 1);
        let setup_msg = open_sends.first().expect("setup req");
        assert_eq!(setup_msg.channel, 2);
        assert!(!setup_msg.flags.control);
        assert!(setup_msg.flags.encrypted);
        assert_eq!(setup_msg.priority, Priority::Control);
        assert_eq!(
            av::decode(&setup_msg.payload).expect("decode"),
            AvMessage::SetupRequest(wifi::AvChannelSetupRequest {
                config_index: av::media_codec::VIDEO_H264_BP,
            })
        );

        let setup_resp = av::encode(&AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
            media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
            max_unacked,
            configs: vec![0],
        }));
        let step = video
            .handle_message(&setup_resp, SessionState::Ready)
            .expect("setup response");
        assert!(step.close.is_none());
        assert_eq!(video.state(), VideoState::AwaitingFocus);

        let focus_sends = sends(&step.outputs);
        assert_eq!(focus_sends.len(), 1);
        let focus_req = focus_sends.first().expect("focus req");
        assert_eq!(focus_req.priority, Priority::Control);
        assert!(!focus_req.flags.control);
        assert!(focus_req.flags.encrypted);
        assert_eq!(
            av::decode(&focus_req.payload).expect("decode"),
            AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
                disp_index: None,
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                focus_reason: wifi::video_focus_reason::Enum::None as i32,
            })
        );

        let focus_ind = av::encode(&AvMessage::VideoFocusIndication(
            wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                unrequested: false,
            },
        ));
        let focus_step = video
            .handle_message(&focus_ind, SessionState::Ready)
            .expect("focus indication");
        assert!(focus_step.close.is_none());
        assert_eq!(video.state(), VideoState::Focused);

        let start_sends = sends(&focus_step.outputs);
        assert_eq!(start_sends.len(), 1);
        let start_msg = start_sends.first().expect("start ind");
        assert_eq!(start_msg.priority, Priority::Video);
        let AvMessage::StartIndication(start) =
            av::decode(&start_msg.payload).expect("decode start")
        else {
            panic!("expected StartIndication");
        };
        assert_eq!(start.config, 0);

        let expected_max = max_unacked.max(1);
        let evs = events(&focus_step.outputs);
        assert_eq!(evs.len(), 3);
        assert!(matches!(
            evs.first(),
            Some(SessionEvent::VideoStarted { config, max_unacked })
                if *config == sample_config() && *max_unacked == expected_max
        ));
        assert!(matches!(evs.get(1), Some(SessionEvent::KeyframeNeeded)));
        assert!(matches!(
            evs.get(2),
            Some(SessionEvent::VideoWindow { available }) if *available == expected_max
        ));

        (video, start.session)
    }

    #[test]
    fn setup_names_the_codec_of_the_chosen_config() {
        let config = VideoConfigInfo {
            codec: VideoCodec::H265,
            ..sample_config()
        };
        let (_, outputs) = VideoChannel::open(1, 0, config);
        assert_eq!(
            av::decode(&sends(&outputs).first().expect("setup").payload).expect("decode"),
            AvMessage::SetupRequest(wifi::AvChannelSetupRequest { config_index: 7 })
        );
    }

    #[test]
    fn a_ui_config_is_confirmed_behind_the_start() {
        let (mut video, _) = setup_and_focus(2);
        let config = [0x0a, 0x02, 0x20, 0x00];
        let request = av::encode(&AvMessage::UpdateUiConfigRequest(Bytes::copy_from_slice(
            &config,
        )));
        let step = video
            .handle_message(&request, SessionState::Ready)
            .expect("ui config");
        assert!(step.close.is_none());
        let sent = sends(&step.outputs);
        assert_eq!(sent.len(), 1);
        let reply = sent.first().expect("reply");
        assert_eq!(reply.priority, Priority::Video);
        assert_eq!(&reply.payload[..], &[0x80, 0x0a, 0x0a, 0x02, 0x20, 0x00]);

        // Without a config there is nothing to confirm.
        let step = video
            .handle_message(&[0x80, 0x09], SessionState::Ready)
            .expect("empty ui config");
        assert!(step.outputs.is_empty());
    }

    #[test]
    fn a_ui_config_lists_what_the_car_draws_itself() {
        for wire in [&[0x28, 0x01, 0x28, 0x05][..], &[0x2a, 0x02, 0x01, 0x05]] {
            let ui = wifi::UiConfig::decode(wire).expect("decodes");
            assert_eq!(ui.car_elements, [1, 5]);
        }
    }

    /// The request for `focus_mode`, 1 being projected.
    fn focus_request(focus_mode: i32) -> AvMessage {
        AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
            disp_index: None,
            focus_mode,
            focus_reason: 0,
        })
    }

    fn focus_ind(mode: i32, unrequested: bool) -> Vec<u8> {
        av::encode(&AvMessage::VideoFocusIndication(
            wifi::VideoFocusIndication {
                focus_mode: mode,
                unrequested,
            },
        ))
        .to_vec()
    }

    fn ok_setup_resp(max_unacked: u32) -> Vec<u8> {
        av::encode(&AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
            media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
            max_unacked,
            configs: vec![0, 1],
        }))
        .to_vec()
    }

    fn decoded_sends(outputs: &[SessionOutput]) -> Vec<AvMessage> {
        sends(outputs)
            .iter()
            .map(|m| av::decode(&m.payload).expect("decode"))
            .collect()
    }

    #[test]
    fn setup_request_sends_h264_codec_type_and_start_sends_config_index() {
        // DHU 2.0 rejects SETUP field 1 = 0 ("gal.Setup ... missing required
        // fields"); field 1 is the codec type, and the config index belongs
        // in START.
        let (mut video, open_out) = VideoChannel::open(2, 1, sample_config());
        assert_eq!(
            decoded_sends(&open_out),
            vec![AvMessage::SetupRequest(wifi::AvChannelSetupRequest {
                config_index: av::media_codec::VIDEO_H264_BP,
            })]
        );
        video
            .handle_message(&ok_setup_resp(4), SessionState::Ready)
            .expect("setup");
        let step = video
            .handle_message(&focus_ind(1, false), SessionState::Ready)
            .expect("focus");
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::StartIndication(wifi::AvChannelStartIndication {
                config: 1,
                ..
            })]
        ));
    }

    #[test]
    fn focus_mode_classification() {
        assert_eq!(FocusKind::from_mode(1), FocusKind::Projected);
        assert_eq!(FocusKind::from_mode(4), FocusKind::Projected);
        assert_eq!(FocusKind::from_mode(2), FocusKind::Native);
        assert_eq!(FocusKind::from_mode(3), FocusKind::Native);
        assert_eq!(FocusKind::from_mode(0), FocusKind::Unknown);
        assert_eq!(FocusKind::from_mode(9), FocusKind::Unknown);
    }

    #[test]
    fn projected_focus_before_setup_response_starts_once_setup_completes() {
        // Seen on DHU 2.0: unrequested focus 4 then 1 while setup is pending.
        let (mut video, _) = VideoChannel::open(2, 0, sample_config());
        for mode in [4, 1, 4] {
            let step = video
                .handle_message(&focus_ind(mode, true), SessionState::Ready)
                .expect("early focus");
            assert!(step.outputs.is_empty());
            assert_eq!(video.state(), VideoState::AwaitingSetupResponse);
        }

        let step = video
            .handle_message(&ok_setup_resp(4), SessionState::Ready)
            .expect("setup");
        assert!(step.close.is_none());
        assert_eq!(video.state(), VideoState::Focused);
        // START straight away, with no VIDEO_FOCUS_REQUEST.
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::StartIndication(_)]
        ));
        assert!(matches!(
            events(&step.outputs).as_slice(),
            [
                SessionEvent::VideoStarted { max_unacked: 4, .. },
                SessionEvent::KeyframeNeeded,
                SessionEvent::VideoWindow { available: 4 },
            ]
        ));
        let session = video.current_session_id();

        // The head unit's later FOCUSED reply must not restart the session.
        let again = video
            .handle_message(&focus_ind(1, false), SessionState::Ready)
            .expect("focus again");
        assert!(again.outputs.is_empty());
        assert_eq!(video.current_session_id(), session);
    }

    #[test]
    fn native_focus_before_setup_response_waits_without_requesting_focus() {
        let (mut video, _) = VideoChannel::open(2, 0, sample_config());
        video
            .handle_message(&focus_ind(1, true), SessionState::Ready)
            .expect("early projected");
        video
            .handle_message(&focus_ind(2, true), SessionState::Ready)
            .expect("early native");

        let step = video
            .handle_message(&ok_setup_resp(4), SessionState::Ready)
            .expect("setup");
        assert!(sends(&step.outputs).is_empty());
        assert!(matches!(
            events(&step.outputs).as_slice(),
            [SessionEvent::NativeScreen { transient: false }]
        ));
        assert_eq!(video.state(), VideoState::Unfocused);

        let step = video
            .handle_message(&focus_ind(1, true), SessionState::Ready)
            .expect("projected");
        assert_eq!(video.state(), VideoState::Focused);
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::StartIndication(_)]
        ));
    }

    #[test]
    fn unknown_focus_before_setup_is_ignored_and_focus_is_requested() {
        let (mut video, _) = VideoChannel::open(2, 0, sample_config());
        video
            .handle_message(&focus_ind(9, true), SessionState::Ready)
            .expect("unknown");
        let step = video
            .handle_message(&ok_setup_resp(4), SessionState::Ready)
            .expect("setup");
        assert_eq!(video.state(), VideoState::AwaitingFocus);
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::VideoFocusRequest(_)]
        ));
    }

    #[test]
    fn projected_without_input_keeps_streaming_and_native_transient_pauses() {
        let (mut video, session) = setup_and_focus(3);
        video
            .submit_frame(Bytes::from_static(b"frame"), 1, false)
            .expect("frame");

        let step = video
            .handle_message(&focus_ind(4, true), SessionState::Ready)
            .expect("mode 4");
        assert!(step.outputs.is_empty());
        assert_eq!(video.state(), VideoState::Focused);
        assert_eq!(video.current_session_id(), Some(session));
        assert_eq!(video.in_flight(), 1);

        let step = video
            .handle_message(&focus_ind(3, true), SessionState::Ready)
            .expect("mode 3");
        assert_eq!(video.state(), VideoState::Unfocused);
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::StopIndication(_)]
        ));
        assert!(matches!(
            events(&step.outputs).as_slice(),
            [
                SessionEvent::VideoPaused,
                SessionEvent::NativeScreen { transient: true },
                SessionEvent::VideoWindow { available: 0 },
            ]
        ));

        let step = video
            .handle_message(&focus_ind(4, true), SessionState::Ready)
            .expect("mode 4 again");
        assert_eq!(video.state(), VideoState::Focused);
        assert_ne!(video.current_session_id(), Some(session));
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::StartIndication(_)]
        ));
    }

    #[test]
    fn repeated_focus_grant_does_not_restart_or_reset_credits() {
        let (mut video, session) = setup_and_focus(2);
        video
            .submit_frame(Bytes::from_static(b"frame"), 1, false)
            .expect("first frame");
        assert_eq!(video.in_flight(), 1);

        let again = av::encode(&AvMessage::VideoFocusIndication(
            wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                unrequested: true,
            },
        ));
        let step = video
            .handle_message(&again, SessionState::Ready)
            .expect("repeated focus");
        assert!(step.outputs.is_empty(), "no new START or events expected");
        assert_eq!(video.current_session_id(), Some(session));
        assert_eq!(video.in_flight(), 1);
        assert_eq!(video.available_credits(), 1);
    }

    #[test]
    fn happy_path_setup_focus_codec_config_frames_and_acks() {
        let (mut video, session_id) = setup_and_focus(3);
        assert_eq!(video.max_unacked(), Some(3));
        assert_eq!(video.available_credits(), 3);

        // Codec config goes out as AV_MEDIA_INDICATION with Priority::Video
        // and consumes one credit (head units ACK it like a frame).
        let sps_pps = Bytes::from_static(&[0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xce]);
        let cc_out = video
            .submit_frame(sps_pps.clone(), 0, true)
            .expect("codec config accepted");
        assert!(matches!(
            events(&cc_out).as_slice(),
            [SessionEvent::VideoWindow { available: 2 }]
        ));
        assert_eq!(video.in_flight(), 1);
        assert_eq!(video.available_credits(), 2);
        let cc_msg = sends(&cc_out).first().copied().expect("cc msg");
        assert_eq!(cc_msg.channel, 2);
        assert!(!cc_msg.flags.control);
        assert!(cc_msg.flags.encrypted);
        assert_eq!(cc_msg.priority, Priority::Video);
        assert_eq!(
            av::decode(&cc_msg.payload).expect("decode cc"),
            AvMessage::MediaIndication { data: sps_pps }
        );

        // Frame 1 consumes 1 credit -> available 1.
        let f1 = Bytes::from_static(&[0, 0, 0, 1, 0x65, 0x88]);
        let out1 = video
            .submit_frame(f1.clone(), 1_000, false)
            .expect("frame 1 accepted");
        assert_eq!(video.in_flight(), 2);
        assert_eq!(video.available_credits(), 1);
        let m1 = sends(&out1).first().copied().expect("frame 1 msg");
        assert_eq!(m1.priority, Priority::Video);
        assert_eq!(
            av::decode(&m1.payload).expect("decode f1"),
            AvMessage::MediaWithTimestamp {
                timestamp_us: 1_000,
                data: f1,
            }
        );
        assert!(matches!(
            events(&out1).as_slice(),
            [SessionEvent::VideoWindow { available: 1 }]
        ));

        // Frame 2 fills the window -> available 0.
        let f2 = Bytes::from_static(&[0, 0, 0, 1, 0x41, 0x9a]);
        let out2 = video
            .submit_frame(f2, 34_333, false)
            .expect("frame 2 accepted");
        assert_eq!(video.in_flight(), 3);
        assert_eq!(video.available_credits(), 0);
        assert!(matches!(
            events(&out2).as_slice(),
            [SessionEvent::VideoWindow { available: 0 }]
        ));

        // ACK with value 1 frees 1 credit -> available 1.
        let ack1 = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session_id,
            value: 1,
        }));
        let ack_step = video
            .handle_message(&ack1, SessionState::Ready)
            .expect("ack 1");
        assert_eq!(video.in_flight(), 2);
        assert_eq!(video.available_credits(), 1);
        assert!(matches!(
            events(&ack_step.outputs).as_slice(),
            [SessionEvent::VideoWindow { available: 1 }]
        ));
    }

    #[test]
    fn max_unacked_zero_is_treated_as_one() {
        let (mut video, _session_id) = setup_and_focus(0);
        assert_eq!(video.max_unacked(), Some(1));
        assert_eq!(video.available_credits(), 1);

        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 10, false)
            .expect("first frame fits");
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]), 20, false),
            Err(SessionError::VideoWindowFull {
                in_flight: 1,
                max_unacked: 1,
            })
        ));
    }

    #[test]
    fn window_accounting_with_ack_value_gt_one_and_saturating() {
        let (mut video, session_id) = setup_and_focus(5);

        for i in 0u64..4 {
            video
                .submit_frame(
                    Bytes::from_static(&[0, 0, 1, 0x65, 0x88]),
                    i * 33_333,
                    false,
                )
                .expect("frame fits");
        }
        assert_eq!(video.in_flight(), 4);
        assert_eq!(video.available_credits(), 1);

        // Batch ACK of 3 frames -> in_flight goes 4 -> 1, available goes 1 -> 4.
        let ack3 = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session_id,
            value: 3,
        }));
        let step = video
            .handle_message(&ack3, SessionState::Ready)
            .expect("ack 3");
        assert_eq!(video.in_flight(), 1);
        assert_eq!(video.available_credits(), 4);
        assert!(matches!(
            events(&step.outputs).as_slice(),
            [SessionEvent::VideoWindow { available: 4 }]
        ));

        // Over-ACK of 5 when only 1 is in flight saturates to 0 -> available 5.
        let ack5 = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session_id,
            value: 5,
        }));
        let step2 = video
            .handle_message(&ack5, SessionState::Ready)
            .expect("saturating ack");
        assert_eq!(video.in_flight(), 0);
        assert_eq!(video.available_credits(), 5);
        assert!(matches!(
            events(&step2.outputs).as_slice(),
            [SessionEvent::VideoWindow { available: 5 }]
        ));

        // Another ACK when in_flight is already 0 does not emit a duplicate VideoWindow event.
        let ack_extra = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session_id,
            value: 1,
        }));
        let step3 = video
            .handle_message(&ack_extra, SessionState::Ready)
            .expect("extra ack");
        assert!(step3.outputs.is_empty());
    }

    #[test]
    fn ack_with_other_session_id_still_frees_credits() {
        // DHU 2.0 ACKs codec config with session 0 while the START session is 1.
        let (mut video, session_id) = setup_and_focus(2);
        video
            .submit_frame(Bytes::from_static(&[0, 0, 0, 1, 0x67]), 0, true)
            .expect("codec config");
        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 100, false)
            .expect("frame 1");
        assert_eq!(video.in_flight(), 2);
        assert_eq!(video.available_credits(), 0);

        let zero_ack = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: 0,
            value: 1,
        }));
        let step = video
            .handle_message(&zero_ack, SessionState::Ready)
            .expect("session 0 ack");
        assert_eq!(video.in_flight(), 1);
        assert_eq!(video.available_credits(), 1);
        assert!(matches!(
            events(&step.outputs).as_slice(),
            [SessionEvent::VideoWindow { available: 1 }]
        ));

        let ack = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session_id,
            value: 1,
        }));
        video
            .handle_message(&ack, SessionState::Ready)
            .expect("matching ack");
        assert_eq!(video.in_flight(), 0);
        assert_eq!(video.available_credits(), 2);
    }

    #[test]
    fn ack_without_a_count_frees_one_credit() {
        // A head unit that leaves the count out sends a value that decodes as 0.
        let (mut video, session_id) = setup_and_focus(1);
        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 100, false)
            .expect("frame");
        assert!(video.window_is_full());

        let ack = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session_id,
            value: 0,
        }));
        video
            .handle_message(&ack, SessionState::Ready)
            .expect("ack without a count");
        assert_eq!(video.in_flight(), 0);
        assert!(!video.window_is_full());
    }

    #[test]
    fn frames_rejected_before_start_when_window_full_and_when_unfocused() {
        // Before setup response -> VideoNotReady.
        let (mut video, _) = VideoChannel::open(2, 0, sample_config());
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[1, 2, 3]), 0, false),
            Err(SessionError::VideoNotReady)
        ));
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[1, 2, 3]), 0, true),
            Err(SessionError::VideoNotReady)
        ));

        // After SETUP_RESPONSE but before VIDEO_FOCUS_INDICATION -> VideoNotReady.
        let setup_resp = av::encode(&AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
            media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
            max_unacked: 1,
            configs: vec![0],
        }));
        video
            .handle_message(&setup_resp, SessionState::Ready)
            .expect("setup ok");
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[1, 2, 3]), 0, false),
            Err(SessionError::VideoNotReady)
        ));

        // Grant focus, fill window -> VideoWindowFull (but codec config still allowed).
        let focus_on = av::encode(&AvMessage::VideoFocusIndication(
            wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                unrequested: false,
            },
        ));
        video
            .handle_message(&focus_on, SessionState::Ready)
            .expect("focus on");
        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 100, false)
            .expect("frame 1");
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]), 200, false),
            Err(SessionError::VideoWindowFull {
                in_flight: 1,
                max_unacked: 1,
            })
        ));
        // Codec config also needs a credit.
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[0, 0, 1, 0x67, 0x42]), 0, true),
            Err(SessionError::VideoWindowFull {
                in_flight: 1,
                max_unacked: 1,
            })
        ));

        // Lose focus -> VideoNotReady.
        let focus_off = av::encode(&AvMessage::VideoFocusIndication(
            wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Unfocused as i32,
                unrequested: true,
            },
        ));
        video
            .handle_message(&focus_off, SessionState::Ready)
            .expect("focus off");
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 300, false),
            Err(SessionError::VideoNotReady)
        ));
        assert!(matches!(
            video.submit_frame(Bytes::from_static(&[0, 0, 1, 0x67, 0x42]), 0, true),
            Err(SessionError::VideoNotReady)
        ));
    }

    #[test]
    fn focus_lost_then_regained_sends_new_start_and_keyframe_needed() {
        let (mut video, session1) = setup_and_focus(3);
        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 100, false)
            .expect("frame 1");
        assert_eq!(video.in_flight(), 1);
        assert_eq!(video.available_credits(), 2);

        // Lose focus.
        let focus_off = av::encode(&AvMessage::VideoFocusIndication(
            wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Unfocused as i32,
                unrequested: true,
            },
        ));
        let pause_step = video
            .handle_message(&focus_off, SessionState::Ready)
            .expect("unfocused");
        assert_eq!(video.state(), VideoState::Unfocused);
        assert_eq!(video.available_credits(), 0);
        assert!(matches!(
            events(&pause_step.outputs).as_slice(),
            [
                SessionEvent::VideoPaused,
                SessionEvent::NativeScreen { transient: false },
                SessionEvent::VideoWindow { available: 0 }
            ]
        ));
        let stop_sends = sends(&pause_step.outputs);
        assert_eq!(stop_sends.len(), 1);
        assert_eq!(
            av::decode(&stop_sends.first().expect("stop").payload).expect("decode stop"),
            AvMessage::StopIndication(wifi::AvChannelStopIndication {})
        );

        // Regain focus (unrequested = true) -> new session id, START_INDICATION,
        // VideoStarted, KeyframeNeeded, VideoWindow { available: 3 }.
        let focus_on = av::encode(&AvMessage::VideoFocusIndication(
            wifi::VideoFocusIndication {
                focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
                unrequested: true,
            },
        ));
        let resume_step = video
            .handle_message(&focus_on, SessionState::Ready)
            .expect("regained focus");
        assert_eq!(video.state(), VideoState::Focused);
        assert_eq!(video.in_flight(), 0);
        assert_eq!(video.available_credits(), 3);

        let start_sends = sends(&resume_step.outputs);
        assert_eq!(start_sends.len(), 1);
        let AvMessage::StartIndication(start2) =
            av::decode(&start_sends.first().expect("start2").payload).expect("decode start2")
        else {
            panic!("expected StartIndication on focus regain");
        };
        assert_ne!(start2.session, session1);
        assert_eq!(start2.config, 0);

        let evs = events(&resume_step.outputs);
        assert!(matches!(
            evs.as_slice(),
            [
                SessionEvent::VideoStarted { max_unacked: 3, .. },
                SessionEvent::KeyframeNeeded,
                SessionEvent::VideoWindow { available: 3 },
            ]
        ));

        // Stale ACK for session1 must be ignored now that session2 is active.
        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 500, false)
            .expect("frame in session2");
        assert_eq!(video.in_flight(), 1);
        let stale_ack = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session1,
            value: 1,
        }));
        let stale_step = video
            .handle_message(&stale_ack, SessionState::Ready)
            .expect("stale ack ignored");
        assert!(stale_step.outputs.is_empty());
        assert_eq!(video.in_flight(), 1);
    }

    #[test]
    fn without_acks_a_written_frame_frees_its_credit() {
        let (mut video, session) = setup_and_focus(2);
        video.expect_no_acks();
        let frame = Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]);
        for ts in [100, 200] {
            video.submit_frame(frame.clone(), ts, false).expect("room");
        }
        assert!(video.window_is_full());
        assert!(matches!(
            video.submit_frame(frame.clone(), 300, false),
            Err(SessionError::VideoWindowFull { .. })
        ));

        // A head unit that acknowledges them anyway changes nothing.
        let ack = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session,
            value: 2,
        }));
        let step = video
            .handle_message(&ack, SessionState::Ready)
            .expect("ack ignored");
        assert!(step.outputs.is_empty());
        assert!(video.window_is_full());

        assert!(matches!(
            events(&video.on_frame_written()).as_slice(),
            [SessionEvent::VideoWindow { available: 1 }]
        ));
        video.submit_frame(frame, 300, false).expect("room again");
    }

    #[test]
    fn without_acks_unwritten_frames_still_count_after_a_restart() {
        let t0 = Instant::now();
        let (mut video, _) = setup_and_focus(2);
        video.expect_no_acks();
        let frame = Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]);
        for ts in [100, 200] {
            video.submit_frame(frame.clone(), ts, false).expect("room");
        }

        video.restart(t0);
        let out = video.tick(t0 + RESTART_GAP);
        assert!(matches!(
            events(&out).as_slice(),
            [
                SessionEvent::VideoStarted { .. },
                SessionEvent::KeyframeNeeded,
                SessionEvent::VideoWindow { available: 0 }
            ]
        ));
        for available in [1, 2] {
            assert!(matches!(
                events(&video.on_frame_written()).as_slice(),
                [SessionEvent::VideoWindow { available: now }] if *now == available
            ));
        }
        assert!(video.on_frame_written().is_empty());
    }

    #[test]
    fn with_acks_a_written_frame_is_still_in_flight() {
        let (mut video, _) = setup_and_focus(2);
        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]), 100, false)
            .expect("room");
        assert!(video.on_frame_written().is_empty());
        assert_eq!(video.in_flight(), 1);
    }

    #[test]
    fn restart_stops_the_stream_and_starts_a_new_one_after_the_gap() {
        let t0 = Instant::now();
        let (mut video, session1) = setup_and_focus(2);
        // The window is full: the head unit stopped confirming frames.
        for ts in [100, 200] {
            video
                .submit_frame(Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]), ts, false)
                .expect("frame");
        }
        assert!(video.window_is_full());

        let out = video.restart(t0);
        assert_eq!(
            decoded_sends(&out),
            vec![
                AvMessage::StopIndication(wifi::AvChannelStopIndication {}),
                focus_request(1),
            ]
        );
        assert!(matches!(
            events(&out).as_slice(),
            [SessionEvent::VideoPaused]
        ));
        assert_eq!(video.available_credits(), 0);
        assert!(!video.window_is_full());

        // During the gap: the old encoder's last frames are discarded without
        // an error, its late ACKs count for nothing, and a second press or a
        // repeated focus grant changes nothing.
        for codec_config in [false, true] {
            let late = video
                .submit_frame(
                    Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]),
                    300,
                    codec_config,
                )
                .expect("a frame of the old stream is no error");
            assert!(late.is_empty());
        }
        assert!(video.restart(t0 + RESTART_GAP / 2).is_empty());
        let ack = av::encode(&AvMessage::MediaAck(wifi::AvMediaAckIndication {
            session: session1,
            value: 2,
        }));
        for msg in [ack.to_vec(), focus_ind(1, false)] {
            let step = video
                .handle_message(&msg, SessionState::Ready)
                .expect("message during the gap");
            assert!(step.outputs.is_empty());
        }
        assert!(video.tick(t0).is_empty());
        assert!(
            video
                .tick(t0 + RESTART_GAP - Duration::from_millis(1))
                .is_empty()
        );

        // After it: a new session id, an empty window, and a keyframe.
        let out = video.tick(t0 + RESTART_GAP);
        assert_eq!(video.state(), VideoState::Focused);
        let session2 = video.current_session_id().expect("new session");
        assert!(session2 > session1);
        assert_eq!(
            decoded_sends(&out),
            vec![AvMessage::StartIndication(wifi::AvChannelStartIndication {
                session: session2,
                config: 0,
            })]
        );
        assert!(matches!(
            events(&out).as_slice(),
            [
                SessionEvent::VideoStarted { max_unacked: 2, .. },
                SessionEvent::KeyframeNeeded,
                SessionEvent::VideoWindow { available: 2 },
            ]
        ));
        assert!(
            video.tick(t0 + RESTART_GAP * 2).is_empty(),
            "starts only once"
        );

        // An ACK for the old stream that arrives even later frees nothing.
        video
            .submit_frame(Bytes::from_static(&[0, 0, 1, 0x65, 0x88]), 400, false)
            .expect("first frame of the new stream");
        video
            .handle_message(&ack, SessionState::Ready)
            .expect("late ack");
        assert_eq!(video.in_flight(), 1);
    }

    #[test]
    fn restart_keeps_stop_and_start_in_order_with_the_frames() {
        // Control messages overtake queued video. A frame that arrived after
        // STOP, or a START that overtook it, would confuse the head unit.
        let t0 = Instant::now();
        let (mut video, _) = setup_and_focus(2);
        let mut out = video.restart(t0);
        out.extend(video.tick(t0 + RESTART_GAP));
        assert!(matches!(
            decoded_sends(&out).as_slice(),
            [
                AvMessage::StopIndication(_),
                AvMessage::VideoFocusRequest(_),
                AvMessage::StartIndication(_)
            ]
        ));
        assert!(sends(&out).iter().all(|m| m.priority == Priority::Video));
    }

    #[test]
    fn restart_does_nothing_unless_video_is_streaming() {
        let t0 = Instant::now();
        let (mut video, _) = VideoChannel::open(2, 0, sample_config());
        assert!(video.restart(t0).is_empty());
        video
            .handle_message(&ok_setup_resp(2), SessionState::Ready)
            .expect("setup");
        assert!(video.restart(t0).is_empty());
        assert_eq!(video.state(), VideoState::AwaitingFocus);

        // The head unit is showing its own screen: it isn't ours to restart.
        let (mut video, _) = setup_and_focus(2);
        video
            .handle_message(&focus_ind(2, true), SessionState::Ready)
            .expect("native");
        assert!(video.restart(t0).is_empty());
        assert_eq!(video.state(), VideoState::Unfocused);

        video.mark_closed();
        assert!(video.restart(t0).is_empty());
        assert!(video.tick(t0 + RESTART_GAP).is_empty());
    }

    #[test]
    fn recovering_restarts_the_stream_without_asking_for_the_screen() {
        let t0 = Instant::now();
        let (mut video, session1) = setup_and_focus(2);
        let out = video.recover(t0);
        assert_eq!(
            decoded_sends(&out),
            vec![AvMessage::StopIndication(wifi::AvChannelStopIndication {})]
        );
        assert!(video.recover(t0).is_empty(), "already restarting");
        let out = video.tick(t0 + RESTART_GAP);
        assert!(matches!(
            decoded_sends(&out).as_slice(),
            [AvMessage::StartIndication(_)]
        ));
        assert!(video.current_session_id() > Some(session1));

        // The head unit is showing its own screen, such as a camera.
        video
            .handle_message(&focus_ind(2, true), SessionState::Ready)
            .expect("native");
        assert!(video.recover(t0).is_empty());
        assert_eq!(video.state(), VideoState::Unfocused);
    }

    #[test]
    fn losing_focus_or_stopping_during_a_restart_calls_it_off() {
        let t0 = Instant::now();
        let (mut video, _) = setup_and_focus(2);
        video.restart(t0);
        let step = video
            .handle_message(&focus_ind(2, true), SessionState::Ready)
            .expect("native");
        // STOP and VideoPaused already went out.
        assert!(sends(&step.outputs).is_empty());
        assert!(matches!(
            events(&step.outputs).as_slice(),
            [SessionEvent::NativeScreen { transient: false }]
        ));
        assert_eq!(video.state(), VideoState::Unfocused);
        assert!(video.tick(t0 + RESTART_GAP).is_empty());
        // It starts when the head unit gives focus back, as usual.
        let step = video
            .handle_message(&focus_ind(1, true), SessionState::Ready)
            .expect("projected");
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::StartIndication(_)]
        ));

        video.restart(t0);
        assert!(video.stop().is_empty());
        assert_eq!(video.state(), VideoState::Closed);
        assert!(video.tick(t0 + RESTART_GAP).is_empty());
    }

    #[test]
    fn the_screen_can_be_asked_for_only_while_waiting_for_it() {
        let (mut video, _) = VideoChannel::open(2, 0, sample_config());
        assert!(video.projected_focus_request().is_none(), "before setup");
        video
            .handle_message(&ok_setup_resp(2), SessionState::Ready)
            .expect("setup");
        // The first request may have been lost on the head unit: ask again.
        assert!(video.projected_focus_request().is_some());

        video
            .handle_message(&focus_ind(1, false), SessionState::Ready)
            .expect("projected");
        assert!(video.projected_focus_request().is_none(), "streaming");

        // The head unit switches to its own screen by itself, says so twice,
        // and is asked for the screen back.
        let step = video
            .handle_message(&focus_ind(2, true), SessionState::Ready)
            .expect("native");
        assert!(matches!(
            events(&step.outputs).as_slice(),
            [
                SessionEvent::VideoPaused,
                SessionEvent::NativeScreen { transient: false },
                SessionEvent::VideoWindow { available: 0 },
            ]
        ));
        let step = video
            .handle_message(&focus_ind(2, false), SessionState::Ready)
            .expect("native again");
        assert!(step.outputs.is_empty());
        let request = video.projected_focus_request().expect("a request");
        assert_eq!(request.channel, 2);
        assert_eq!(request.priority, Priority::Control);
        assert_eq!(
            av::decode(&request.payload).expect("AV message"),
            focus_request(1)
        );

        // It agrees, and video starts as it does the first time.
        let step = video
            .handle_message(&focus_ind(1, false), SessionState::Ready)
            .expect("projected");
        assert!(matches!(
            decoded_sends(&step.outputs).as_slice(),
            [AvMessage::StartIndication(_)]
        ));
        assert!(video.projected_focus_request().is_none());

        video.mark_closed();
        assert!(video.projected_focus_request().is_none(), "closed");
    }

    #[test]
    fn setup_failure_closes_session_with_video_setup_failed() {
        let (mut video, _) = VideoChannel::open(2, 1, sample_config());
        let fail_resp = av::encode(&AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
            media_status: wifi::av_channel_setup_status::Enum::Fail as i32,
            max_unacked: 0,
            configs: Vec::new(),
        }));
        let step = video
            .handle_message(&fail_resp, SessionState::Ready)
            .expect("setup failure handled cleanly");
        assert_eq!(video.state(), VideoState::Closed);
        assert!(step.outputs.is_empty());
        assert!(matches!(
            step.close,
            Some(CloseCause::VideoSetupFailed {
                channel: 2,
                status: 1,
            })
        ));
    }
}
