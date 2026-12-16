//! Paced H.264 video producer thread and live video statistics for `aap-desk`.
//!
//! Feeds a parsed Annex B clip ([`crate::annexb::ParsedStream`]) into a running
//! session via [`aap_core::runner::CommandSender`]:
//! - Waits for `VideoStarted` / `KeyframeNeeded`, sends SPS+PPS codec config
//!   (`codec_config: true`, which uses one credit like a frame), then streams
//!   access units starting at the next IDR at the configured frame rate with
//!   monotonic microsecond timestamps.
//! - Loops the clip seamlessly.
//! - Paces strictly to the head unit's credit window (`VideoWindow`): waits on
//!   a `Condvar` when 0 credits are available (no busy loop) and never skips a
//!   due frame, except after `KeyframeNeeded` where it skips forward to the
//!   next IDR.
//! - Stops cleanly on `VideoPaused` (waiting for focus return) and exits on
//!   session close.

use std::io;
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use aap_core::runner::CommandSender;
use aap_core::session::{SessionInput, VideoConfigInfo};

use crate::annexb::ParsedStream;

const FALLBACK_FPS: u32 = 30;

#[derive(Debug)]
struct VideoControlState {
    fps_override: Option<u32>,
    streaming: bool,
    fps: u32,
    session_window: u32,
    prev_reported_window: u32,
    unprocessed_sends: u32,
    needs_keyframe: bool,
    pending_start_keyframe: bool,
    closed: bool,
}

impl VideoControlState {
    const fn effective_credits(&self) -> u32 {
        self.session_window.saturating_sub(self.unprocessed_sends)
    }
}

/// Shared synchronization handle between the desk session event loop and the
/// video producer thread.
#[derive(Debug, Clone)]
pub struct VideoControl {
    inner: Arc<(Mutex<VideoControlState>, Condvar)>,
}

impl VideoControl {
    /// Creates a new paused [`VideoControl`] with an optional CLI `--fps` override.
    #[must_use]
    pub fn new(fps_override: Option<u32>) -> Self {
        Self {
            inner: Arc::new((
                Mutex::new(VideoControlState {
                    fps_override,
                    streaming: false,
                    fps: fps_override.unwrap_or(FALLBACK_FPS).max(1),
                    session_window: 0,
                    prev_reported_window: 0,
                    unprocessed_sends: 0,
                    needs_keyframe: false,
                    pending_start_keyframe: false,
                    closed: false,
                }),
                Condvar::new(),
            )),
        }
    }

    /// Handles [`aap_core::session::SessionEvent::VideoStarted`].
    ///
    /// Returns the effective frame rate selected for streaming.
    pub fn on_video_started(&self, config: &VideoConfigInfo, max_unacked: u32) -> u32 {
        let mut state = self.lock();
        let fps = state
            .fps_override
            .or_else(|| config.fps.as_u32())
            .unwrap_or(FALLBACK_FPS)
            .max(1);
        state.streaming = true;
        state.fps = fps;
        state.session_window = max_unacked;
        state.prev_reported_window = max_unacked;
        state.unprocessed_sends = 0;
        state.needs_keyframe = true;
        state.pending_start_keyframe = true;
        self.inner.1.notify_all();
        fps
    }

    /// Handles [`aap_core::session::SessionEvent::KeyframeNeeded`].
    pub fn on_keyframe_needed(&self) {
        let mut state = self.lock();
        if state.pending_start_keyframe {
            // Paired with the immediately preceding `VideoStarted`; already queued.
            state.pending_start_keyframe = false;
            return;
        }
        state.needs_keyframe = true;
        self.inner.1.notify_all();
    }

    /// Handles [`aap_core::session::SessionEvent::VideoPaused`].
    pub fn on_video_paused(&self) {
        let mut state = self.lock();
        state.streaming = false;
        state.session_window = 0;
        state.prev_reported_window = 0;
        state.unprocessed_sends = 0;
        state.pending_start_keyframe = false;
        self.inner.1.notify_all();
    }

    /// Handles [`aap_core::session::SessionEvent::VideoWindow`].
    pub fn on_video_window(&self, available: u32) {
        let mut state = self.lock();
        if !state.streaming {
            return;
        }
        if available < state.prev_reported_window {
            let consumed = state.prev_reported_window.saturating_sub(available);
            state.unprocessed_sends = state.unprocessed_sends.saturating_sub(consumed);
        }
        state.prev_reported_window = available;
        state.session_window = available;
        if state.effective_credits() > 0 {
            self.inner.1.notify_all();
        }
    }

    /// Handles [`aap_core::session::SessionEvent::VideoFrameRejected`].
    pub fn on_video_frame_rejected(&self) {
        let mut state = self.lock();
        state.unprocessed_sends = state.unprocessed_sends.saturating_sub(1);
        if state.streaming && state.effective_credits() > 0 {
            self.inner.1.notify_all();
        }
    }

    /// Signals the producer thread to exit permanently.
    pub fn on_closed(&self) {
        let mut state = self.lock();
        state.closed = true;
        state.streaming = false;
        self.inner.1.notify_all();
    }

    fn lock(&self) -> std::sync::MutexGuard<'_, VideoControlState> {
        self.inner.0.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

/// Spawns the background `"desk-video"` producer thread that streams `stream`
/// into `cmd_tx` according to `control`.
pub fn spawn_video_producer(
    stream: Arc<ParsedStream>,
    control: VideoControl,
    cmd_tx: CommandSender,
) -> io::Result<JoinHandle<()>> {
    thread::Builder::new()
        .name("desk-video".to_owned())
        .spawn(move || run_video_producer(&stream, &control, &cmd_tx))
}

fn run_video_producer(stream: &ParsedStream, control: &VideoControl, cmd_tx: &CommandSender) {
    if stream.access_units.is_empty() {
        tracing::warn!("video producer started with empty access-unit list; exiting");
        return;
    }

    let epoch = Instant::now();
    let mut au_index = 0usize;
    let mut next_frame_at: Option<Instant> = None;

    loop {
        // Phase 1: wait until streaming with at least one credit available, or closed.
        let need_keyframe = {
            let mut state = control.lock();
            loop {
                if state.closed {
                    return;
                }
                if !state.streaming {
                    next_frame_at = None;
                }
                if state.streaming && state.effective_credits() > 0 {
                    break;
                }
                state = control
                    .inner
                    .1
                    .wait(state)
                    .unwrap_or_else(PoisonError::into_inner);
            }
            if state.needs_keyframe {
                state.needs_keyframe = false;
                true
            } else {
                false
            }
        };

        // Phase 2: on start / KeyframeNeeded, send codec config and seek forward to the next IDR.
        if need_keyframe {
            if let Some(ref cc) = stream.codec_config {
                // Codec config uses a credit like a frame: head units ACK it.
                // Phase 1 guaranteed at least one free credit.
                {
                    let mut state = control.lock();
                    state.unprocessed_sends = state.unprocessed_sends.saturating_add(1);
                }
                if cmd_tx
                    .send(SessionInput::VideoFrame {
                        data: cc.clone(),
                        timestamp_us: 0,
                        codec_config: true,
                    })
                    .is_err()
                {
                    return;
                }
            }
            let Some(idr_idx) = stream.next_idr_index(au_index) else {
                tracing::warn!("video stream contains no IDR access units; stopping producer");
                return;
            };
            au_index = idr_idx;
            next_frame_at = None;
        }

        // Phase 3: pace to the configured FPS without busy-looping, waking early
        // if paused, closed, or another KeyframeNeeded arrives.
        if let Some(due) = next_frame_at {
            let now = Instant::now();
            if now < due {
                let wait = due.saturating_duration_since(now);
                let state = control.lock();
                if state.closed {
                    return;
                }
                if !state.streaming || state.needs_keyframe {
                    continue;
                }
                let _ = control
                    .inner
                    .1
                    .wait_timeout(state, wait)
                    .unwrap_or_else(PoisonError::into_inner);
                continue;
            }
        }

        // Phase 4: reserve one credit under lock and send the next access unit.
        let fps = {
            let mut state = control.lock();
            if state.closed {
                return;
            }
            if !state.streaming || state.effective_credits() == 0 || state.needs_keyframe {
                continue;
            }
            state.unprocessed_sends = state.unprocessed_sends.saturating_add(1);
            state.fps.max(1)
        };

        let Some(au) = stream.access_units.get(au_index) else {
            return;
        };
        let send_time = Instant::now();
        let timestamp_us = u64::try_from(send_time.saturating_duration_since(epoch).as_micros())
            .unwrap_or(u64::MAX);

        if cmd_tx
            .send(SessionInput::VideoFrame {
                data: au.data.clone(),
                timestamp_us,
                codec_config: false,
            })
            .is_err()
        {
            return;
        }

        au_index = au_index.saturating_add(1) % stream.access_units.len();

        let frame_interval = Duration::from_nanos(1_000_000_000u64 / u64::from(fps));
        next_frame_at = Some(match next_frame_at {
            Some(prev_due) if send_time.saturating_duration_since(prev_due) <= frame_interval => {
                prev_due.checked_add(frame_interval).unwrap_or(send_time)
            }
            _ => send_time.checked_add(frame_interval).unwrap_or(send_time),
        });
    }
}
