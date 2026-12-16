//! Blocking session runner that wires a [`crate::transport::Transport`] to a
//! sans-I/O [`Session`].
//!
//! This module is the thin imperative shell around [`crate::session`]: it owns
//! the system clock (`Instant::now()`), drives periodic [`SessionInput::Tick`]
//! inputs with `recv_timeout`, forwards outgoing plaintext messages to
//! [`WriterHandle`], forwards [`SessionEvent`]s to the application, and shuts
//! down and joins the transport before returning the [`CloseCause`].

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender};
use std::time::{Duration, Instant};

use crate::error::TransportError;
use crate::framing;
use crate::session::{
    CloseCause, Session, SessionConfig, SessionEvent, SessionInput, SessionOutput,
};
use crate::transport::{CloseReason, TransportEvent, TransportHandle};
use crate::writer::{OutgoingMessage, WriterHandle};

/// Default tick interval used by [`run_session`] to drive session timers
/// (ping keepalive and shutdown timeout).
pub const DEFAULT_TICK_INTERVAL: Duration = Duration::from_millis(100);

/// Lower bound on the tick interval so small test timeouts never busy-spin.
const MIN_TICK_INTERVAL: Duration = Duration::from_millis(10);

/// Maximum time to wait for final outgoing messages (such as `SHUTDOWN_RESPONSE`
/// or `VERSION_RESPONSE` mismatch) to be written before closing the writer queue.
const FINAL_FLUSH_TIMEOUT: Duration = Duration::from_secs(1);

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
    run_session_with_observer(handle, events, session, app_tx, None, &mut NoopObserver)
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
    run_session_with_observer(
        handle,
        events,
        session,
        app_tx,
        Some(shutdown),
        &mut NoopObserver,
    )
}

/// Runs a [`Session`] with an optional local `shutdown` flag and a
/// [`SessionObserver`] that receives callbacks for every incoming and outgoing
/// message.
pub fn run_session_with_observer<O: SessionObserver>(
    handle: TransportHandle,
    events: Receiver<TransportEvent>,
    mut session: Session,
    app_tx: Sender<SessionEvent>,
    shutdown: Option<&AtomicBool>,
    observer: &mut O,
) -> CloseCause {
    let writer = handle.writer();
    let tick_interval = effective_tick_interval(session.config());
    let mut last_tick = Instant::now();
    let mut shutdown_sent = false;

    let (cause, flush_writer) = loop {
        if !shutdown_sent && shutdown.is_some_and(|flag| flag.load(Ordering::Acquire)) {
            shutdown_sent = true;
            let now = Instant::now();
            if let StepOutcome::Stop(cause, flush) = drive_session(
                &mut session,
                SessionInput::Shutdown,
                now,
                &writer,
                &app_tx,
                observer,
            ) {
                break (cause, flush);
            }
        }

        let wait = tick_interval.saturating_sub(last_tick.elapsed());
        match events.recv_timeout(wait) {
            Ok(TransportEvent::Message(msg)) => {
                let now = Instant::now();
                observer.on_incoming(&msg, now);
                if let StepOutcome::Stop(cause, flush) = drive_session(
                    &mut session,
                    SessionInput::Message(msg),
                    now,
                    &writer,
                    &app_tx,
                    observer,
                ) {
                    break (cause, flush);
                }

                if now.saturating_duration_since(last_tick) >= tick_interval {
                    last_tick = now;
                    if let StepOutcome::Stop(cause, flush) = drive_session(
                        &mut session,
                        SessionInput::Tick,
                        now,
                        &writer,
                        &app_tx,
                        observer,
                    ) {
                        break (cause, flush);
                    }
                }
            }
            Ok(TransportEvent::Closed(reason)) => {
                let cause = CloseCause::Transport(reason);
                let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
                break (cause, false);
            }
            Err(RecvTimeoutError::Timeout) => {
                let now = Instant::now();
                last_tick = now;
                if !shutdown_sent && shutdown.is_some_and(|flag| flag.load(Ordering::Acquire)) {
                    shutdown_sent = true;
                    if let StepOutcome::Stop(cause, flush) = drive_session(
                        &mut session,
                        SessionInput::Shutdown,
                        now,
                        &writer,
                        &app_tx,
                        observer,
                    ) {
                        break (cause, flush);
                    }
                }
                if let StepOutcome::Stop(cause, flush) = drive_session(
                    &mut session,
                    SessionInput::Tick,
                    now,
                    &writer,
                    &app_tx,
                    observer,
                ) {
                    break (cause, flush);
                }
            }
            Err(RecvTimeoutError::Disconnected) => {
                let cause = CloseCause::Transport(CloseReason::Eof);
                let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
                break (cause, false);
            }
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

    cause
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
    let outputs = match session.handle(input, now) {
        Ok(outputs) => outputs,
        Err(err) => {
            let cause = CloseCause::ProtocolError(Arc::new(err));
            let _ = app_tx.send(SessionEvent::Closed(cause.clone()));
            return StepOutcome::Stop(cause, false);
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
