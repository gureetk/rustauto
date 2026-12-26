//! The car's second screen, behind the steering wheel.
//!
//! Newer head units offer it as a video channel of its own (`display_type` 1)
//! with its own setup, focus and frames, so it's a second [`VideoChannel`].
//! Nothing that goes wrong with it may end the session: the main screen is
//! what the driver needs, so a refusal is logged and reported as
//! [`DriverDisplayEvent::Unavailable`].

use std::time::{Duration, Instant};

use bytes::Bytes;

use crate::error::SessionError;
use crate::session::{SessionEvent, SessionOutput, SessionState, VideoConfigInfo};
use crate::video::{VideoChannel, VideoRejectReason, VideoState};

// How long the head unit may leave the request for the driver display
// unanswered before that is logged.
const FOCUS_WARNING: Duration = Duration::from_secs(5);

/// News about the driver display. They mean what the [`SessionEvent`]s of the
/// main screen's video do.
#[derive(Debug, Clone)]
pub enum DriverDisplayEvent {
    /// The head unit shows it: send pictures.
    Started {
        /// Negotiated video configuration for the stream.
        config: VideoConfigInfo,
        /// Effective `max_unacked` credit window (`>= 1`).
        max_unacked: u32,
    },
    /// The next frame has to be a keyframe.
    KeyframeNeeded,
    /// The head unit shows something of its own there: stop sending.
    Paused,
    /// The number of free frame credits changed.
    Window {
        /// Number of free credits currently available.
        available: u32,
    },
    /// A frame for it wasn't sent.
    FrameRejected {
        /// Why the frame was rejected.
        reason: VideoRejectReason,
    },
    /// It can't be used in this session.
    Unavailable {
        /// Why, for logs.
        reason: String,
    },
}

/// The driver display's channel in a running session.
#[derive(Debug)]
pub(crate) struct DriverDisplay {
    channel: u8,
    /// `None` until the head unit has opened the channel, and once it's unusable.
    video: Option<VideoChannel>,
    /// Since when the request for the screen has been unanswered, and whether
    /// that was already logged.
    asked_since: Option<Instant>,
    silence_logged: bool,
}

impl DriverDisplay {
    pub(crate) const fn new(channel: u8) -> Self {
        Self {
            channel,
            video: None,
            asked_since: None,
            silence_logged: false,
        }
    }

    pub(crate) const fn channel(&self) -> u8 {
        self.channel
    }

    /// Most frames that can be on their way to it at once.
    pub(crate) fn max_unacked(&self) -> u32 {
        self.video
            .as_ref()
            .and_then(VideoChannel::max_unacked)
            .unwrap_or(0)
    }

    /// The head unit opened the channel: sets it up for `config`.
    pub(crate) fn open(
        &mut self,
        config_index: u32,
        config: VideoConfigInfo,
        acks: bool,
    ) -> Vec<SessionOutput> {
        let (mut video, outputs) = VideoChannel::open(self.channel, config_index, config);
        if !acks {
            video.expect_no_acks();
        }
        self.video = Some(video);
        outputs
    }

    /// Gives up on it for this session.
    pub(crate) fn unavailable(&mut self, reason: impl Into<String>) -> SessionOutput {
        self.video = None;
        unavailable(reason)
    }

    pub(crate) fn handle_message(
        &mut self,
        payload: &[u8],
        state: SessionState,
    ) -> Result<Vec<SessionOutput>, SessionError> {
        let Some(video) = self.video.as_mut() else {
            return Ok(Vec::new());
        };
        let step = video.handle_message(payload, state)?;
        let mut outputs = translate(step.outputs);
        if let Some(cause) = step.close {
            outputs.push(self.unavailable(cause.to_string()));
        }
        Ok(outputs)
    }

    /// Sends a frame, or says why not.
    pub(crate) fn submit_frame(
        &mut self,
        data: Bytes,
        timestamp_us: u64,
        codec_config: bool,
    ) -> Vec<SessionOutput> {
        let result = match self.video.as_mut() {
            Some(video) => video.submit_frame(data, timestamp_us, codec_config),
            None => Err(SessionError::VideoNotReady),
        };
        let reason = match result {
            Ok(outputs) => return translate(outputs),
            Err(SessionError::VideoWindowFull {
                in_flight,
                max_unacked,
            }) => VideoRejectReason::WindowFull {
                in_flight,
                max_unacked,
            },
            Err(_) => VideoRejectReason::NotReady,
        };
        vec![event(DriverDisplayEvent::FrameRejected { reason })]
    }

    pub(crate) fn on_frame_written(&mut self) -> Vec<SessionOutput> {
        self.video
            .as_mut()
            .map(|video| translate(video.on_frame_written()))
            .unwrap_or_default()
    }

    /// Restarts the stream because the phone's encoder failed. Leaves out
    /// [`DriverDisplayEvent::Paused`], which says the head unit shows
    /// something else.
    pub(crate) fn recover(&mut self, now: Instant) -> Vec<SessionOutput> {
        let mut outputs = self
            .video
            .as_mut()
            .map(|video| video.recover(now))
            .unwrap_or_default();
        outputs.retain(|output| !matches!(output, SessionOutput::Event(SessionEvent::VideoPaused)));
        translate(outputs)
    }

    /// Starts the stream again after [`Self::recover`], and logs once when the
    /// head unit doesn't answer the request for the screen.
    pub(crate) fn tick(&mut self, now: Instant) -> Vec<SessionOutput> {
        self.check_focus(now);
        self.video
            .as_mut()
            .map(|video| translate(video.tick(now)))
            .unwrap_or_default()
    }

    fn check_focus(&mut self, now: Instant) {
        if self.video.as_ref().map(VideoChannel::state) != Some(VideoState::AwaitingFocus) {
            self.asked_since = None;
            self.silence_logged = false;
            return;
        }
        let since = *self.asked_since.get_or_insert(now);
        let waited = now.saturating_duration_since(since);
        if !self.silence_logged && waited >= FOCUS_WARNING {
            self.silence_logged = true;
            tracing::warn!(
                channel = self.channel,
                "the head unit hasn't answered the request for the driver display for {} s; still waiting",
                waited.as_secs()
            );
        }
    }

    /// Stops the stream because the session is ending.
    pub(crate) fn stop(&mut self) -> Vec<SessionOutput> {
        self.video
            .as_mut()
            .map(|video| translate(video.stop()))
            .unwrap_or_default()
    }

    pub(crate) fn mark_closed(&mut self) {
        if let Some(video) = self.video.as_mut() {
            video.mark_closed();
        }
    }
}

/// Says that there is no driver display to use, and why.
pub(crate) fn unavailable(reason: impl Into<String>) -> SessionOutput {
    event(DriverDisplayEvent::Unavailable {
        reason: reason.into(),
    })
}

const fn event(event: DriverDisplayEvent) -> SessionOutput {
    SessionOutput::Event(SessionEvent::DriverDisplay(event))
}

/// Turns a [`VideoChannel`]'s events, which are about the main screen, into
/// the driver display's.
fn translate(outputs: Vec<SessionOutput>) -> Vec<SessionOutput> {
    outputs
        .into_iter()
        .map(|output| match output {
            SessionOutput::Event(SessionEvent::VideoStarted {
                config,
                max_unacked,
            }) => event(DriverDisplayEvent::Started {
                config,
                max_unacked,
            }),
            SessionOutput::Event(SessionEvent::KeyframeNeeded) => {
                event(DriverDisplayEvent::KeyframeNeeded)
            }
            SessionOutput::Event(SessionEvent::VideoPaused | SessionEvent::NativeScreen { .. }) => {
                event(DriverDisplayEvent::Paused)
            }
            SessionOutput::Event(SessionEvent::VideoWindow { available }) => {
                event(DriverDisplayEvent::Window { available })
            }
            other => other,
        })
        .collect()
}
