//! Blocking session runner that wires a [`crate::transport::Transport`] to a
//! sans-I/O [`Session`].
//!
//! This module is the thin imperative shell around [`crate::session`]: it owns
//! the system clock (`Instant::now()`), drives periodic [`SessionInput::Tick`]
//! inputs with `recv_timeout`, forwards outgoing plaintext messages to
//! [`WriterHandle`], forwards [`SessionEvent`]s to the application, and shuts
//! down and joins the transport before returning the [`CloseCause`].
//!
//! Incoming messages and the app's commands (such as
//! [`SessionInput::VideoFrame`]) arrive on one [`event_channel`].
//!
//! [`event_channel`]: crate::events::event_channel

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{RecvTimeoutError, Sender};
use std::time::{Duration, Instant};

use crate::driver_display::DriverDisplayEvent;
use crate::error::{SessionError, TransportError};
use crate::events::{Event, EventReceiver};
use crate::framing;
use crate::session::{
    CloseCause, Session, SessionConfig, SessionEvent, SessionInput, SessionOutput,
};
use crate::transport::{CloseReason, TransportEvent, TransportHandle};
use crate::video::VideoRejectReason;
use crate::writer::{OutgoingMessage, WriterHandle};

/// Default tick interval used by [`run_session`] to drive session timers
/// (ping keepalive and shutdown timeout).
pub const DEFAULT_TICK_INTERVAL: Duration = Duration::from_millis(100);

/// Lower bound on the tick interval so small test timeouts never busy-spin.
const MIN_TICK_INTERVAL: Duration = Duration::from_millis(10);

/// Maximum time to wait for final outgoing messages (such as `SHUTDOWN_RESPONSE`
/// or `VERSION_RESPONSE` mismatch) to be written before closing the writer queue.
const FINAL_FLUSH_TIMEOUT: Duration = Duration::from_secs(1);

/// Extra headroom added above `max_unacked` when sizing the writer's video
/// queue, so codec config frames (`AV_MEDIA_INDICATION`) never hit `QueueFull`.
const VIDEO_QUEUE_HEADROOM: usize = 16;

/// Optional hooks for observing the messages and events of a running session
/// without altering protocol state. They run on the session's own thread.
pub trait SessionObserver {
    /// Called for every incoming [`framing::Message`] right before it is passed
    /// to [`Session::handle`].
    fn on_incoming(&mut self, _msg: &framing::Message, _now: Instant) {}

    /// Called for every outgoing [`OutgoingMessage`] right before it is
    /// enqueued onto the single writer.
    fn on_outgoing(&mut self, _msg: &OutgoingMessage, _now: Instant) {}

    /// Called for every [`SessionEvent`] right before it is sent to the app.
    fn on_event(&mut self, _event: &SessionEvent, _now: Instant) {}
}

impl SessionObserver for () {}

/// Runs a [`Session`] to completion on the transport behind `handle`, which
/// sends what it receives to `events`.
///
/// - Drives [`SessionInput::Tick`] with `Instant::now()` at least every
///   [`DEFAULT_TICK_INTERVAL`].
/// - Forwards every [`SessionOutput::Send`] to `handle.writer()` and every
///   [`SessionOutput::Event`] to `app_tx`.
/// - Says goodbye to the head unit ([`SessionInput::Shutdown`]) within a tick
///   of `stop` being set, which a signal handler may do too.
/// - A rejected [`SessionInput::VideoFrame`] is delivered as
///   [`SessionEvent::VideoFrameRejected`] without closing the session.
/// - On [`SessionOutput::Close`], a [`crate::error::SessionError`], a writer
///   enqueue failure, or [`TransportEvent::Closed`], flushes any final outgoing
///   reply, calls [`TransportHandle::shutdown`] and [`TransportHandle::join`],
///   and returns the [`CloseCause`].
pub fn run_session<O: SessionObserver>(
    handle: TransportHandle,
    events: EventReceiver,
    mut session: Session,
    app_tx: Sender<SessionEvent>,
    stop: &AtomicBool,
    observer: &mut O,
) -> CloseCause {
    let writer = handle.writer();
    let (cause, flush_writer) = run_loop(&events, &mut session, &writer, &app_tx, stop, observer);

    // Commands fail from here on, and a reader waiting for room stops.
    drop(events);

    if flush_writer && !writer.flush(FINAL_FLUSH_TIMEOUT) {
        tracing::warn!(
            timeout_ms = FINAL_FLUSH_TIMEOUT.as_millis(),
            "timed out flushing final outgoing message before closing transport"
        );
    }

    handle.shutdown();
    if let Err(err) = handle.join() {
        tracing::warn!(error = %err, "transport join failed during session teardown");
    }

    cause
}

/// Returns why the session ended, and whether its last messages still have to
/// be written.
fn run_loop<O: SessionObserver>(
    events: &EventReceiver,
    session: &mut Session,
    writer: &WriterHandle,
    app_tx: &Sender<SessionEvent>,
    stop: &AtomicBool,
    observer: &mut O,
) -> (CloseCause, bool) {
    let tick_interval = effective_tick_interval(session.config());
    let mut last_tick = Instant::now();
    let mut stopping = false;

    loop {
        let input = if !stopping && stop.load(Ordering::Acquire) {
            stopping = true;
            Some(SessionInput::Shutdown)
        } else {
            match events.recv_timeout(tick_interval.saturating_sub(last_tick.elapsed())) {
                Ok(Event::Transport(TransportEvent::Message(msg))) => {
                    observer.on_incoming(&msg, Instant::now());
                    Some(SessionInput::Message(msg))
                }
                Ok(Event::Command(input)) => Some(input),
                Err(RecvTimeoutError::Timeout) => None,
                Ok(Event::Transport(TransportEvent::Closed(reason))) => {
                    session.log_last_heard(Instant::now());
                    return closed(app_tx, observer, CloseCause::Transport(reason));
                }
                Err(RecvTimeoutError::Disconnected) => {
                    return closed(app_tx, observer, CloseCause::Transport(CloseReason::Eof));
                }
            }
        };

        let now = Instant::now();
        let tick_due = now.saturating_duration_since(last_tick) >= tick_interval;
        if tick_due {
            last_tick = now;
        }
        for input in input
            .into_iter()
            .chain(tick_due.then_some(SessionInput::Tick))
        {
            if let StepOutcome::Stop(cause, flush) =
                drive_session(session, input, now, writer, app_tx, observer)
            {
                return (cause, flush);
            }
        }
    }
}

/// The connection ended, so there's nothing left to write.
fn closed<O: SessionObserver>(
    app_tx: &Sender<SessionEvent>,
    observer: &mut O,
    cause: CloseCause,
) -> (CloseCause, bool) {
    let event = SessionEvent::Closed(cause.clone());
    emit(app_tx, observer, event, Instant::now());
    (cause, false)
}

/// Shows `event` to the observer and sends it to the app, which may have
/// stopped listening.
fn emit<O: SessionObserver>(
    app_tx: &Sender<SessionEvent>,
    observer: &mut O,
    event: SessionEvent,
    now: Instant,
) {
    observer.on_event(&event, now);
    let _ = app_tx.send(event);
}

enum StepOutcome {
    Continue,
    Stop(CloseCause, bool),
}

fn drive_session<O: SessionObserver>(
    session: &mut Session,
    input: SessionInput,
    now: Instant,
    writer: &WriterHandle,
    app_tx: &Sender<SessionEvent>,
    observer: &mut O,
) -> StepOutcome {
    let is_video_frame = matches!(input, SessionInput::VideoFrame { .. });
    let outputs = match session.handle(input, now) {
        Ok(outputs) => outputs,
        Err(SessionError::VideoNotReady) if is_video_frame => {
            let event = SessionEvent::VideoFrameRejected {
                reason: VideoRejectReason::NotReady,
            };
            emit(app_tx, observer, event, now);
            return StepOutcome::Continue;
        }
        Err(SessionError::VideoWindowFull {
            in_flight,
            max_unacked,
        }) if is_video_frame => {
            let event = SessionEvent::VideoFrameRejected {
                reason: VideoRejectReason::WindowFull {
                    in_flight,
                    max_unacked,
                },
            };
            emit(app_tx, observer, event, now);
            return StepOutcome::Continue;
        }
        Err(err) => {
            // Tell the head unit we're leaving, so it drops projection now
            // rather than holding the last frame until it times out.
            let mut said_goodbye = false;
            if let Some(msg) = session.goodbye() {
                tracing::warn!(error = %err, "ending the session on an error; telling the head unit");
                observer.on_outgoing(&msg, now);
                said_goodbye = writer.send(msg).is_ok();
            }
            let cause = CloseCause::ProtocolError(Arc::new(err));
            emit(app_tx, observer, SessionEvent::Closed(cause.clone()), now);
            return StepOutcome::Stop(cause, said_goodbye);
        }
    };

    let mut sent_any = false;
    let mut close_cause = None;
    let mut writer_err = None;

    for output in outputs {
        match output {
            SessionOutput::Send(msg) => {
                if writer_err.is_none() {
                    observer.on_outgoing(&msg, now);
                    match writer.send(msg) {
                        Ok(()) => sent_any = true,
                        Err(err) => writer_err = Some(err),
                    }
                }
            }
            SessionOutput::Event(event) => {
                if matches!(
                    event,
                    SessionEvent::VideoStarted { .. }
                        | SessionEvent::DriverDisplay(DriverDisplayEvent::Started { .. })
                ) {
                    let min_video_queue = usize::try_from(session.max_video_in_flight())
                        .unwrap_or(usize::MAX)
                        .saturating_add(VIDEO_QUEUE_HEADROOM);
                    writer.ensure_video_limit(min_video_queue);
                }
                emit(app_tx, observer, event, now);
            }
            SessionOutput::Close(cause) => {
                close_cause = Some(cause);
            }
        }
    }

    if let Some(cause) = close_cause {
        if let Some(err) = writer_err {
            tracing::debug!(
                error = %err,
                "failed to enqueue final session message while closing"
            );
            return StepOutcome::Stop(cause, false);
        }
        return StepOutcome::Stop(cause, sent_any);
    }

    if let Some(err) = writer_err {
        if matches!(err, TransportError::Closed) {
            // The queue is closed because the transport is already stopping
            // (e.g. the peer hung up right after this message). The transport
            // always emits exactly one `Closed` event with the real reason,
            // so keep looping and report that instead of a misleading
            // "writer queue is closed".
            tracing::debug!("writer queue already closed; waiting for transport close reason");
            return StepOutcome::Continue;
        }
        let cause = CloseCause::Transport(CloseReason::WriterFailed(Arc::new(err)));
        emit(app_tx, observer, SessionEvent::Closed(cause.clone()), now);
        return StepOutcome::Stop(cause, false);
    }

    StepOutcome::Continue
}

fn effective_tick_interval(config: &SessionConfig) -> Duration {
    let mut tick = DEFAULT_TICK_INTERVAL;
    for candidate in [
        config.ping_interval / 2,
        config.ping_timeout / 2,
        config.shutdown_timeout / 2,
    ] {
        if !candidate.is_zero() && candidate < tick {
            tick = candidate;
        }
    }
    tick.max(MIN_TICK_INTERVAL)
}
