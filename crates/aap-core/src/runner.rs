//! Blocking session runner that wires a [`crate::transport::Transport`] to a
//! sans-I/O [`Session`].
//!
//! This module is the thin imperative shell around [`crate::session`]: it owns
//! the system clock (`Instant::now()`), drives periodic [`SessionInput::Tick`]
//! inputs with `recv_timeout`, forwards outgoing plaintext messages to
//! [`WriterHandle`], forwards [`SessionEvent`]s to the application, and shuts
//! down and joins the transport before returning the [`CloseCause`].
//!
//! Producers on other threads can inject [`SessionInput`] commands (such as
//! [`SessionInput::VideoFrame`]) promptly via [`command_channel`] and
//! [`run_session_with_commands`] / [`run_session_with_observer_and_commands`],
//! which merge transport events and producer commands onto a single blocking
//! channel with no busy loop and no added command latency.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SendError, Sender};
use std::thread;
use std::time::{Duration, Instant};

use crate::error::{SessionError, TransportError};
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

/// Optional hooks for observing wire-level messages flowing through a running
/// session without altering protocol state.
pub trait SessionObserver {
    /// Called for every incoming [`framing::Message`] right before it is passed
    /// to [`Session::handle`].
    fn on_incoming(&mut self, _msg: &framing::Message, _now: Instant) {}

    /// Called for every outgoing [`OutgoingMessage`] right before it is
    /// enqueued onto the single writer.
    fn on_outgoing(&mut self, _msg: &OutgoingMessage, _now: Instant) {}
}

struct NoopObserver;

impl SessionObserver for NoopObserver {}

#[derive(Debug)]
enum RunnerEvent {
    Transport(TransportEvent),
    Command(SessionInput),
    TransportDisconnected,
}

/// Cloneable sender for injecting [`SessionInput`] commands into a running
/// session loop from another thread without waiting for the tick interval.
///
/// Created via [`command_channel`]. Commands are sent directly onto the
/// runner's unified blocking channel with zero intermediate thread hops.
#[derive(Debug, Clone)]
pub struct CommandSender {
    tx: Sender<RunnerEvent>,
}

impl CommandSender {
    /// Submits `input` to the running session loop immediately.
    ///
    /// Returns `Err(SendError(input))` if the session loop has already exited.
    pub fn send(&self, input: SessionInput) -> Result<(), SendError<SessionInput>> {
        self.tx
            .send(RunnerEvent::Command(input))
            .map_err(|err| match err.0 {
                RunnerEvent::Command(orig) => SendError(orig),
                RunnerEvent::Transport(_) | RunnerEvent::TransportDisconnected => {
                    SendError(SessionInput::Tick)
                }
            })
    }
}

/// Receiver end of [`command_channel`], consumed by
/// [`run_session_with_commands`] or [`run_session_with_observer_and_commands`].
#[derive(Debug)]
pub struct CommandReceiver {
    merged_tx: Sender<RunnerEvent>,
    merged_rx: Receiver<RunnerEvent>,
}

/// Creates a `(CommandSender, CommandReceiver)` pair for submitting
/// [`SessionInput`] commands into a running session loop from another thread.
#[must_use]
pub fn command_channel() -> (CommandSender, CommandReceiver) {
    let (tx, rx) = mpsc::channel();
    (
        CommandSender { tx: tx.clone() },
        CommandReceiver {
            merged_tx: tx,
            merged_rx: rx,
        },
    )
}

/// Runs a [`Session`] to completion against a live [`TransportHandle`] and its
/// incoming [`TransportEvent`] stream.
///
/// - Uses `events.recv_timeout(...)` with a short tick interval (at most
///   [`DEFAULT_TICK_INTERVAL`], 100 ms) to drive [`SessionInput::Tick`] using
///   `Instant::now()`.
/// - Forwards every [`SessionOutput::Send`] to `handle.writer()` and every
///   [`SessionOutput::Event`] to `app_tx`.
/// - On [`SessionOutput::Close`], a [`crate::error::SessionError`], a writer
///   enqueue failure, or [`TransportEvent::Closed`], flushes any final outgoing
///   reply, calls [`TransportHandle::shutdown`] and [`TransportHandle::join`],
///   and returns the [`CloseCause`].
pub fn run_session(
    handle: TransportHandle,
    events: Receiver<TransportEvent>,
    session: Session,
    app_tx: Sender<SessionEvent>,
) -> CloseCause {
    run_session_with_observer_and_commands(
        handle,
        events,
        session,
        app_tx,
        None,
        None,
        &mut NoopObserver,
    )
}

/// Runs a [`Session`] like [`run_session`], additionally polling `shutdown`
/// each tick so the caller can trigger a graceful local shutdown
/// ([`SessionInput::Shutdown`]) from another thread or signal handler.
pub fn run_session_with_shutdown(
    handle: TransportHandle,
    events: Receiver<TransportEvent>,
    session: Session,
    app_tx: Sender<SessionEvent>,
    shutdown: &AtomicBool,
) -> CloseCause {
    run_session_with_observer_and_commands(
        handle,
        events,
        session,
        app_tx,
        Some(shutdown),
        None,
        &mut NoopObserver,
    )
}

/// Runs a [`Session`] with a [`CommandReceiver`] (created via
/// [`command_channel`]) so other threads can submit [`SessionInput`] commands
/// such as [`SessionInput::VideoFrame`] immediately without waiting for the
/// runner's tick interval.
///
/// Transport events and commands are merged onto one blocking channel. Errors
/// from a [`SessionInput::VideoFrame`] command are delivered as
/// [`SessionEvent::VideoFrameRejected`] without closing the session.
pub fn run_session_with_commands(
    handle: TransportHandle,
    events: Receiver<TransportEvent>,
    session: Session,
    app_tx: Sender<SessionEvent>,
    commands: CommandReceiver,
) -> CloseCause {
    run_session_with_observer_and_commands(
        handle,
        events,
        session,
        app_tx,
        None,
        Some(commands),
        &mut NoopObserver,
    )
}

/// Runs a [`Session`] with an optional local `shutdown` flag and a
/// [`SessionObserver`] that receives callbacks for every incoming and outgoing
/// message.
pub fn run_session_with_observer<O: SessionObserver>(
    handle: TransportHandle,
    events: Receiver<TransportEvent>,
    session: Session,
    app_tx: Sender<SessionEvent>,
    shutdown: Option<&AtomicBool>,
    observer: &mut O,
) -> CloseCause {
    run_session_with_observer_and_commands(
        handle, events, session, app_tx, shutdown, None, observer,
    )
}

/// Runs a [`Session`] with an optional local `shutdown` flag, optional
/// cross-thread [`CommandReceiver`], and a [`SessionObserver`].
pub fn run_session_with_observer_and_commands<O: SessionObserver>(
    handle: TransportHandle,
    events: Receiver<TransportEvent>,
    mut session: Session,
    app_tx: Sender<SessionEvent>,
    shutdown: Option<&AtomicBool>,
    commands: Option<CommandReceiver>,
    observer: &mut O,
) -> CloseCause {
    let writer = handle.writer();
    let tick_interval = effective_tick_interval(session.config());
    let mut last_tick = Instant::now();
    let mut shutdown_sent = false;

    let (cause, flush_writer, bridge_thread) = match commands {
        None => {
            let (cause, flush) = run_loop_transport_only(
                &events,
                &mut session,
                &writer,
                &app_tx,
                shutdown,
                observer,
                tick_interval,
                &mut last_tick,
                &mut shutdown_sent,
            );
            (cause, flush, None)
        }
        Some(CommandReceiver {
            merged_tx,
            merged_rx,
        }) => {
            let bridge = match thread::Builder::new()
                .name("aap-runner-bridge".to_owned())
                .spawn(move || {
                    while let Ok(ev) = events.recv() {
                        let is_closed = matches!(ev, TransportEvent::Closed(_));
                        if merged_tx.send(RunnerEvent::Transport(ev)).is_err() || is_closed {
                            return;
                        }
                    }
                    let _ = merged_tx.send(RunnerEvent::TransportDisconnected);
                }) {
                Ok(join) => join,
                Err(err) => {
                    let cause = CloseCause::Transport(CloseReason::Io {
                        kind: err.kind(),
                        message: format!("failed to spawn runner bridge thread: {err}"),
                    });
                    let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
                    handle.shutdown();
                    let _ = handle.join();
                    return cause;
                }
            };

            let (cause, flush) = run_loop_merged(
                &merged_rx,
                &mut session,
                &writer,
                &app_tx,
                shutdown,
                observer,
                tick_interval,
                &mut last_tick,
                &mut shutdown_sent,
            );
            // Drop the merged receiver before tearing down transport so any
            // subsequent producer commands fail promptly and the bridge exits
            // as soon as transport closes `events`.
            drop(merged_rx);
            (cause, flush, Some(bridge))
        }
    };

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

    if let Some(bridge) = bridge_thread {
        if bridge.join().is_err() {
            tracing::warn!("runner transport bridge thread panicked during teardown");
        }
    }

    cause
}

#[allow(clippy::too_many_arguments)]
fn run_loop_transport_only<O: SessionObserver>(
    events: &Receiver<TransportEvent>,
    session: &mut Session,
    writer: &WriterHandle,
    app_tx: &Sender<SessionEvent>,
    shutdown: Option<&AtomicBool>,
    observer: &mut O,
    tick_interval: Duration,
    last_tick: &mut Instant,
    shutdown_sent: &mut bool,
) -> (CloseCause, bool) {
    loop {
        if let Some(stop) =
            check_shutdown_flag(shutdown, shutdown_sent, session, writer, app_tx, observer)
        {
            return stop;
        }

        let wait = tick_interval.saturating_sub(last_tick.elapsed());
        match events.recv_timeout(wait) {
            Ok(TransportEvent::Message(msg)) => {
                let now = Instant::now();
                observer.on_incoming(&msg, now);
                if let StepOutcome::Stop(cause, flush) = drive_session(
                    session,
                    SessionInput::Message(msg),
                    now,
                    writer,
                    app_tx,
                    observer,
                ) {
                    return (cause, flush);
                }

                if let Some(stop) = maybe_drive_tick(
                    now,
                    tick_interval,
                    last_tick,
                    session,
                    writer,
                    app_tx,
                    observer,
                ) {
                    return stop;
                }
            }
            Ok(TransportEvent::Closed(reason)) => {
                let cause = CloseCause::Transport(reason);
                let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
                return (cause, false);
            }
            Err(RecvTimeoutError::Timeout) => {
                let now = Instant::now();
                *last_tick = now;
                if let Some(stop) =
                    check_shutdown_flag(shutdown, shutdown_sent, session, writer, app_tx, observer)
                {
                    return stop;
                }
                if let StepOutcome::Stop(cause, flush) =
                    drive_session(session, SessionInput::Tick, now, writer, app_tx, observer)
                {
                    return (cause, flush);
                }
            }
            Err(RecvTimeoutError::Disconnected) => {
                let cause = CloseCause::Transport(CloseReason::Eof);
                let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
                return (cause, false);
            }
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn run_loop_merged<O: SessionObserver>(
    merged_rx: &Receiver<RunnerEvent>,
    session: &mut Session,
    writer: &WriterHandle,
    app_tx: &Sender<SessionEvent>,
    shutdown: Option<&AtomicBool>,
    observer: &mut O,
    tick_interval: Duration,
    last_tick: &mut Instant,
    shutdown_sent: &mut bool,
) -> (CloseCause, bool) {
    loop {
        if let Some(stop) =
            check_shutdown_flag(shutdown, shutdown_sent, session, writer, app_tx, observer)
        {
            return stop;
        }

        let wait = tick_interval.saturating_sub(last_tick.elapsed());
        match merged_rx.recv_timeout(wait) {
            Ok(RunnerEvent::Transport(TransportEvent::Message(msg))) => {
                let now = Instant::now();
                observer.on_incoming(&msg, now);
                if let StepOutcome::Stop(cause, flush) = drive_session(
                    session,
                    SessionInput::Message(msg),
                    now,
                    writer,
                    app_tx,
                    observer,
                ) {
                    return (cause, flush);
                }

                if let Some(stop) = maybe_drive_tick(
                    now,
                    tick_interval,
                    last_tick,
                    session,
                    writer,
                    app_tx,
                    observer,
                ) {
                    return stop;
                }
            }
            Ok(RunnerEvent::Transport(TransportEvent::Closed(reason))) => {
                let cause = CloseCause::Transport(reason);
                let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
                return (cause, false);
            }
            Ok(RunnerEvent::Command(cmd)) => {
                let now = Instant::now();
                if let SessionInput::Message(ref msg) = cmd {
                    observer.on_incoming(msg, now);
                }
                if let StepOutcome::Stop(cause, flush) =
                    drive_session(session, cmd, now, writer, app_tx, observer)
                {
                    return (cause, flush);
                }

                if let Some(stop) = maybe_drive_tick(
                    now,
                    tick_interval,
                    last_tick,
                    session,
                    writer,
                    app_tx,
                    observer,
                ) {
                    return stop;
                }
            }
            Ok(RunnerEvent::TransportDisconnected) | Err(RecvTimeoutError::Disconnected) => {
                let cause = CloseCause::Transport(CloseReason::Eof);
                let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
                return (cause, false);
            }
            Err(RecvTimeoutError::Timeout) => {
                let now = Instant::now();
                *last_tick = now;
                if let Some(stop) =
                    check_shutdown_flag(shutdown, shutdown_sent, session, writer, app_tx, observer)
                {
                    return stop;
                }
                if let StepOutcome::Stop(cause, flush) =
                    drive_session(session, SessionInput::Tick, now, writer, app_tx, observer)
                {
                    return (cause, flush);
                }
            }
        }
    }
}

fn check_shutdown_flag<O: SessionObserver>(
    shutdown: Option<&AtomicBool>,
    shutdown_sent: &mut bool,
    session: &mut Session,
    writer: &WriterHandle,
    app_tx: &Sender<SessionEvent>,
    observer: &mut O,
) -> Option<(CloseCause, bool)> {
    if !*shutdown_sent && shutdown.is_some_and(|flag| flag.load(Ordering::Acquire)) {
        *shutdown_sent = true;
        let now = Instant::now();
        if let StepOutcome::Stop(cause, flush) = drive_session(
            session,
            SessionInput::Shutdown,
            now,
            writer,
            app_tx,
            observer,
        ) {
            return Some((cause, flush));
        }
    }
    None
}

fn maybe_drive_tick<O: SessionObserver>(
    now: Instant,
    tick_interval: Duration,
    last_tick: &mut Instant,
    session: &mut Session,
    writer: &WriterHandle,
    app_tx: &Sender<SessionEvent>,
    observer: &mut O,
) -> Option<(CloseCause, bool)> {
    if now.saturating_duration_since(*last_tick) >= tick_interval {
        *last_tick = now;
        if let StepOutcome::Stop(cause, flush) =
            drive_session(session, SessionInput::Tick, now, writer, app_tx, observer)
        {
            return Some((cause, flush));
        }
    }
    None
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
            let _ = app_tx.send(SessionEvent::VideoFrameRejected {
                reason: VideoRejectReason::NotReady,
            });
            return StepOutcome::Continue;
        }
        Err(SessionError::VideoWindowFull {
            in_flight,
            max_unacked,
        }) if is_video_frame => {
            let _ = app_tx.send(SessionEvent::VideoFrameRejected {
                reason: VideoRejectReason::WindowFull {
                    in_flight,
                    max_unacked,
                },
            });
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
            let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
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
                if let SessionEvent::VideoStarted { max_unacked, .. } = &event {
                    let min_video_queue = usize::try_from(*max_unacked)
                        .unwrap_or(usize::MAX)
                        .saturating_add(VIDEO_QUEUE_HEADROOM);
                    writer.ensure_video_limit(min_video_queue);
                }
                let _ = app_tx.send(event);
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
        let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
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
