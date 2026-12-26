//! Numbers about the video stream for the log, so a frozen or lagging car
//! screen can be put down to the phone, the head unit or the car app.
//!
//! Every [`REPORT_INTERVAL`] while video is focused, the session logs how
//! many frames the phone sent, how long the head unit took to acknowledge
//! them and the last keepalive round trip. Separately it warns once when the
//! phone has sent nothing for [`IDLE_WARNING`] although the head unit has
//! room (the stall warning covers the opposite case: the head unit stopped
//! acknowledging). While the head unit shows its own screen it logs that the
//! session is still up every [`NATIVE_INTERVAL`]. Sans-I/O: every call takes
//! the current [`Instant`].

use std::collections::VecDeque;
use std::fmt;
use std::time::{Duration, Instant};

/// How often the summary line is logged while video is focused.
pub const REPORT_INTERVAL: Duration = Duration::from_secs(10);

/// How long the phone may send nothing, with room in the window, before it
/// is logged as idle.
pub const IDLE_WARNING: Duration = Duration::from_secs(3);

/// How often the session says it's still up while the head unit shows its
/// own screen.
pub const NATIVE_INTERVAL: Duration = Duration::from_secs(30);

/// Most send times remembered; matches the largest window worth tracking.
const MAX_TRACKED: usize = 256;

/// One summary line's numbers. [`fmt::Display`] gives the log text.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Report {
    /// How long the numbers cover.
    pub span: Duration,
    /// Frames (and codec configs) sent in that time.
    pub frames: u32,
    /// Bytes of video sent in that time.
    pub bytes: u64,
    /// Whether the head unit acknowledges frames. If not, `acked` and the
    /// waits are about the frames written to the connection.
    pub acks: bool,
    /// Frames the head unit acknowledged in that time.
    pub acked: u32,
    /// Average time from sending a frame to its acknowledgement.
    pub wait_avg: Option<Duration>,
    /// Longest such time.
    pub wait_max: Option<Duration>,
    /// Frames sent and not yet acknowledged at the end.
    pub in_flight: u32,
    /// The head unit's window.
    pub max_unacked: u32,
    /// Last keepalive ping round trip, if one completed.
    pub ping: Option<Duration>,
}

impl fmt::Display for Report {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let secs = self.span.as_secs_f64().max(0.001);
        if self.frames == 0 {
            write!(f, "video: no frames sent in {secs:.1} s")?;
        } else {
            #[allow(clippy::cast_precision_loss)]
            let fps = f64::from(self.frames) / secs;
            #[allow(clippy::cast_precision_loss)]
            let kbit = self.bytes as f64 * 8.0 / 1000.0 / secs;
            write!(
                f,
                "video: {} frames in {secs:.1} s ({fps:.1} fps, {kbit:.0} kbit/s)",
                self.frames
            )?;
        }
        let done = if self.acks {
            "the car confirmed"
        } else {
            "written to the car:"
        };
        write!(f, "; {done} {}", self.acked)?;
        if let (Some(avg), Some(max)) = (self.wait_avg, self.wait_max) {
            write!(
                f,
                " after {} ms on average, slowest {} ms",
                avg.as_millis(),
                max.as_millis()
            )?;
        }
        write!(f, "; {} of {} waiting", self.in_flight, self.max_unacked)?;
        if let Some(ping) = self.ping {
            write!(f, "; ping {} ms", ping.as_millis())?;
        }
        Ok(())
    }
}

/// Rolling video numbers kept by the session.
#[derive(Debug, Default)]
pub struct VideoStats {
    window_start: Option<Instant>,
    frames: u32,
    bytes: u64,
    acked: u32,
    wait_sum: Duration,
    wait_max: Option<Duration>,
    sent_at: VecDeque<Instant>,
    last_frame_at: Option<Instant>,
    idle_logged: bool,
    ping: Option<Duration>,
    /// Since when the head unit has shown its own screen, and when that was
    /// last logged.
    native_since: Option<Instant>,
    native_logged_at: Option<Instant>,
}

impl VideoStats {
    /// Video focus was granted: a new stream starts now.
    pub fn started(&mut self, now: Instant) {
        self.reset_window(now);
        self.sent_at.clear();
        self.last_frame_at = Some(now);
        self.idle_logged = false;
    }

    /// Video stopped (focus lost, paused or closed): nothing is owed.
    pub fn stopped(&mut self) {
        self.window_start = None;
        self.sent_at.clear();
        self.last_frame_at = None;
        self.idle_logged = false;
    }

    /// A frame of `len` bytes went to the head unit. Returns how long the
    /// phone had been idle if that was logged, so the session can say the
    /// stream is moving again.
    pub fn frame_sent(&mut self, now: Instant, len: usize) -> Option<Duration> {
        self.frames = self.frames.saturating_add(1);
        self.bytes = self
            .bytes
            .saturating_add(u64::try_from(len).unwrap_or(u64::MAX));
        if self.sent_at.len() >= MAX_TRACKED {
            self.sent_at.pop_front();
        }
        self.sent_at.push_back(now);
        let idle_for = self
            .last_frame_at
            .filter(|_| self.idle_logged)
            .map(|last| now.saturating_duration_since(last));
        self.idle_logged = false;
        self.last_frame_at = Some(now);
        idle_for
    }

    /// The head unit acknowledged `count` frames, oldest first.
    pub fn acked(&mut self, now: Instant, count: u32) {
        for _ in 0..count {
            let Some(sent) = self.sent_at.pop_front() else {
                break;
            };
            let wait = now.saturating_duration_since(sent);
            self.acked = self.acked.saturating_add(1);
            self.wait_sum = self.wait_sum.saturating_add(wait);
            self.wait_max = Some(self.wait_max.map_or(wait, |max| max.max(wait)));
        }
    }

    /// A keepalive ping came back after `rtt`.
    pub const fn ping(&mut self, rtt: Duration) {
        self.ping = Some(rtt);
    }

    /// The last keepalive ping's round trip, if one completed.
    #[must_use]
    pub const fn last_ping(&self) -> Option<Duration> {
        self.ping
    }

    /// Returns how long the head unit has shown its own screen (`shown`),
    /// every [`NATIVE_INTERVAL`] while it does.
    pub fn native(&mut self, now: Instant, shown: bool) -> Option<Duration> {
        if !shown {
            self.native_since = None;
            self.native_logged_at = None;
            return None;
        }
        let since = *self.native_since.get_or_insert(now);
        let logged_at = *self.native_logged_at.get_or_insert(now);
        if now.saturating_duration_since(logged_at) < NATIVE_INTERVAL {
            return None;
        }
        self.native_logged_at = Some(now);
        Some(now.saturating_duration_since(since))
    }

    /// Returns how long the phone has sent nothing, once, when that passes
    /// [`IDLE_WARNING`] while video is `focused` and the window has room.
    pub fn idle(&mut self, now: Instant, focused: bool, window_full: bool) -> Option<Duration> {
        if !focused || window_full || self.idle_logged {
            return None;
        }
        let idle_for = now.saturating_duration_since(self.last_frame_at?);
        if idle_for < IDLE_WARNING {
            return None;
        }
        self.idle_logged = true;
        Some(idle_for)
    }

    /// The summary for the last [`REPORT_INTERVAL`], when one has passed
    /// while video is `focused`; the counts then start again.
    pub fn report(
        &mut self,
        now: Instant,
        focused: bool,
        in_flight: u32,
        max_unacked: u32,
    ) -> Option<Report> {
        if !focused {
            return None;
        }
        let Some(start) = self.window_start else {
            self.reset_window(now);
            return None;
        };
        let span = now.saturating_duration_since(start);
        if span < REPORT_INTERVAL {
            return None;
        }
        let wait_avg = (self.acked > 0).then(|| self.wait_sum / self.acked);
        let report = Report {
            span,
            frames: self.frames,
            bytes: self.bytes,
            acks: true,
            acked: self.acked,
            wait_avg,
            wait_max: self.wait_max,
            in_flight,
            max_unacked,
            ping: self.ping,
        };
        self.reset_window(now);
        Some(report)
    }

    fn reset_window(&mut self, now: Instant) {
        self.window_start = Some(now);
        self.frames = 0;
        self.bytes = 0;
        self.acked = 0;
        self.wait_sum = Duration::ZERO;
        self.wait_max = None;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ms(n: u64) -> Duration {
        Duration::from_millis(n)
    }

    #[test]
    fn a_report_counts_frames_acks_and_waits() {
        let t0 = Instant::now();
        let mut stats = VideoStats::default();
        stats.started(t0);
        assert_eq!(stats.report(t0 + ms(5_000), true, 0, 4), None);
        stats.frame_sent(t0 + ms(1_000), 10_000);
        stats.frame_sent(t0 + ms(1_033), 20_000);
        stats.acked(t0 + ms(1_013), 1);
        stats.acked(t0 + ms(1_083), 1);
        // More ACKs than frames are ignored, not counted.
        stats.acked(t0 + ms(1_100), 3);
        stats.ping(ms(9));
        let report = stats.report(t0 + ms(10_000), true, 0, 4).expect("report");
        assert_eq!(report.frames, 2);
        assert_eq!(report.bytes, 30_000);
        assert_eq!(report.acked, 2);
        assert_eq!(report.wait_avg, Some(Duration::from_micros(31_500)));
        assert_eq!(report.wait_max, Some(ms(50)));
        assert_eq!(
            report.to_string(),
            "video: 2 frames in 10.0 s (0.2 fps, 24 kbit/s); the car confirmed 2 after 31 ms on average, slowest 50 ms; 0 of 4 waiting; ping 9 ms"
        );
        let unacked = Report {
            acks: false,
            wait_avg: None,
            ..report
        };
        assert_eq!(
            unacked.to_string(),
            "video: 2 frames in 10.0 s (0.2 fps, 24 kbit/s); written to the car: 2; 0 of 4 waiting; ping 9 ms"
        );
        // The counts start again.
        let next = stats.report(t0 + ms(20_000), true, 0, 4).expect("report");
        assert_eq!(next.frames, 0);
        assert_eq!(
            next.to_string(),
            "video: no frames sent in 10.0 s; the car confirmed 0; 0 of 4 waiting; ping 9 ms"
        );
    }

    #[test]
    fn nothing_is_reported_while_video_is_not_focused() {
        let t0 = Instant::now();
        let mut stats = VideoStats::default();
        stats.started(t0);
        assert_eq!(stats.report(t0 + ms(30_000), false, 0, 4), None);
        stats.stopped();
        // Focus comes back: the first call starts a window.
        assert_eq!(stats.report(t0 + ms(40_000), true, 0, 4), None);
        assert!(stats.report(t0 + ms(50_000), true, 0, 4).is_some());
    }

    #[test]
    fn idle_is_logged_once_and_only_with_room_in_the_window() {
        let t0 = Instant::now();
        let mut stats = VideoStats::default();
        stats.started(t0);
        assert_eq!(stats.idle(t0 + ms(2_000), true, false), None);
        // Window full: that's the head unit's stall, not the phone's.
        assert_eq!(stats.idle(t0 + ms(4_000), true, true), None);
        assert_eq!(stats.idle(t0 + ms(4_000), false, false), None);
        assert_eq!(stats.idle(t0 + ms(4_000), true, false), Some(ms(4_000)));
        assert_eq!(stats.idle(t0 + ms(6_000), true, false), None);
        // The next frame says how long it was.
        assert_eq!(stats.frame_sent(t0 + ms(7_000), 100), Some(ms(7_000)));
        assert_eq!(stats.frame_sent(t0 + ms(7_033), 100), None);
        // Never started: no idle warning.
        let mut fresh = VideoStats::default();
        assert_eq!(fresh.idle(t0 + ms(60_000), true, false), None);
    }

    #[test]
    fn the_head_units_own_screen_is_logged_every_interval_until_it_goes() {
        let t0 = Instant::now();
        let mut stats = VideoStats::default();
        assert_eq!(stats.native(t0, false), None);
        assert_eq!(stats.native(t0, true), None);
        assert_eq!(stats.native(t0 + ms(29_900), true), None);
        assert_eq!(stats.native(t0 + ms(30_000), true), Some(ms(30_000)));
        assert_eq!(stats.native(t0 + ms(30_100), true), None);
        assert_eq!(stats.native(t0 + ms(60_000), true), Some(ms(60_000)));
        // It gives the screen back, and takes it again later.
        assert_eq!(stats.native(t0 + ms(70_000), false), None);
        assert_eq!(stats.native(t0 + ms(80_000), true), None);
        assert_eq!(stats.native(t0 + ms(110_000), true), Some(ms(30_000)));
    }
}
