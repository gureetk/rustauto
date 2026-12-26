//! The single writer.
//!
//! TLS 1.2 records carry sequence numbers, so ciphertext must hit the wire in
//! the order it was encrypted. Therefore:
//! - Producers (session logic, the JNI video path) enqueue **plaintext**
//!   messages into per-priority queues: control ahead of input, audio, and
//!   video.
//! - One writer thread takes the highest-priority message, splits it into
//!   frames, encrypts each frame at write time, and writes each frame with
//!   its own `write_all()` call.
//! - All fragments of one message go out back to back; never interleave
//!   fragments of different messages.
//! - Video data is copied once into the queue inside the JNI call. Don't
//!   keep pointers into MediaCodec buffers after they are released.

use std::collections::VecDeque;
use std::fmt;
use std::io::Write;
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::time::{Duration, Instant};

use bytes::Bytes;

use crate::av;
use crate::error::{TlsError, TransportError};
use crate::framing::{self, Frame, MessageFlags};
use crate::transport::SharedTls;

/// Default maximum queued messages for [`Priority::Control`].
pub const DEFAULT_CONTROL_QUEUE_LEN: usize = 64;

/// Default maximum queued messages for [`Priority::Input`].
pub const DEFAULT_INPUT_QUEUE_LEN: usize = 64;

/// Default maximum queued messages for [`Priority::Audio`].
pub const DEFAULT_AUDIO_QUEUE_LEN: usize = 64;

/// Default maximum queued messages for [`Priority::Video`].
///
/// Kept large enough that normal `max_unacked` values never hit the writer cap;
/// the runner also raises this dynamically via
/// [`WriterHandle::ensure_video_limit`] once `SETUP_RESPONSE` reports
/// `max_unacked`.
pub const DEFAULT_VIDEO_QUEUE_LEN: usize = 64;

/// Scheduling priority for outgoing AAP messages, ordered highest first.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Priority {
    /// Control channel and session management messages (highest priority).
    Control,
    /// Input and sensor channel messages.
    Input,
    /// Audio channel messages.
    Audio,
    /// Video channel frames, and the messages that must stay in order with
    /// them: stream start and stop, and the goodbye (lowest priority).
    Video,
}

impl Priority {
    /// All priorities in strict scheduling order (highest to lowest).
    pub const ALL: [Self; 4] = [Self::Control, Self::Input, Self::Audio, Self::Video];
}

impl fmt::Display for Priority {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Control => f.write_str("control"),
            Self::Input => f.write_str("input"),
            Self::Audio => f.write_str("audio"),
            Self::Video => f.write_str("video"),
        }
    }
}

/// Per-priority capacity caps for [`WriterQueue`].
///
/// Enqueuing onto a full priority lane returns [`TransportError::QueueFull`]
/// immediately without blocking or silently dropping messages.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct QueueLimits {
    /// Maximum queued messages for [`Priority::Control`].
    pub control: usize,
    /// Maximum queued messages for [`Priority::Input`].
    pub input: usize,
    /// Maximum queued messages for [`Priority::Audio`].
    pub audio: usize,
    /// Maximum queued messages for [`Priority::Video`].
    pub video: usize,
}

impl Default for QueueLimits {
    fn default() -> Self {
        Self {
            control: DEFAULT_CONTROL_QUEUE_LEN,
            input: DEFAULT_INPUT_QUEUE_LEN,
            audio: DEFAULT_AUDIO_QUEUE_LEN,
            video: DEFAULT_VIDEO_QUEUE_LEN,
        }
    }
}

impl QueueLimits {
    /// Creates [`QueueLimits`] with the same maximum length for every priority.
    #[must_use]
    pub const fn uniform(max_len: usize) -> Self {
        Self {
            control: max_len,
            input: max_len,
            audio: max_len,
            video: max_len,
        }
    }

    /// Returns the configured queue capacity for `priority`.
    #[must_use]
    pub const fn for_priority(&self, priority: Priority) -> usize {
        match priority {
            Priority::Control => self.control,
            Priority::Input => self.input,
            Priority::Audio => self.audio,
            Priority::Video => self.video,
        }
    }
}

/// A plaintext outgoing AAP message queued for transmission.
///
/// `payload` is plaintext beginning with the 2-byte big-endian AAP message ID.
/// Fragmentation and (when `flags.encrypted` is set) TLS encryption happen on
/// the single writer thread right before writing each frame.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OutgoingMessage {
    /// Logical AAP channel identifier.
    pub channel: u8,
    /// Non-fragment message flags (`control`, `encrypted`).
    pub flags: MessageFlags,
    /// Scheduling priority for this message.
    pub priority: Priority,
    /// Plaintext payload bytes, beginning with the message ID.
    pub payload: Bytes,
}

#[derive(Debug)]
struct QueueState {
    limits: QueueLimits,
    control: VecDeque<OutgoingMessage>,
    input: VecDeque<OutgoingMessage>,
    audio: VecDeque<OutgoingMessage>,
    video: VecDeque<OutgoingMessage>,
    in_flight: bool,
    closed: bool,
}

impl QueueState {
    fn new(limits: QueueLimits) -> Self {
        Self {
            limits,
            control: VecDeque::new(),
            input: VecDeque::new(),
            audio: VecDeque::new(),
            video: VecDeque::new(),
            in_flight: false,
            closed: false,
        }
    }

    fn queue_mut(&mut self, priority: Priority) -> &mut VecDeque<OutgoingMessage> {
        match priority {
            Priority::Control => &mut self.control,
            Priority::Input => &mut self.input,
            Priority::Audio => &mut self.audio,
            Priority::Video => &mut self.video,
        }
    }

    fn is_empty(&self) -> bool {
        self.control.is_empty()
            && self.input.is_empty()
            && self.audio.is_empty()
            && self.video.is_empty()
    }

    fn pop_highest(&mut self) -> Option<OutgoingMessage> {
        self.control
            .pop_front()
            .or_else(|| self.input.pop_front())
            .or_else(|| self.audio.pop_front())
            .or_else(|| self.video.pop_front())
    }

    fn clear_and_count(&mut self) -> usize {
        let dropped = self
            .control
            .len()
            .saturating_add(self.input.len())
            .saturating_add(self.audio.len())
            .saturating_add(self.video.len());
        self.control.clear();
        self.input.clear();
        self.audio.clear();
        self.video.clear();
        dropped
    }
}

#[derive(Debug)]
struct QueueShared {
    state: Mutex<QueueState>,
    notify: Condvar,
    drained: Condvar,
}

/// Producer handle for enqueuing plaintext messages into a [`WriterQueue`].
///
/// Cheap to clone and safe to share across threads (session logic, JNI video
/// path, transport shutdown).
#[derive(Debug, Clone)]
pub struct WriterHandle {
    inner: Arc<QueueShared>,
}

impl WriterHandle {
    /// Enqueues `msg` onto its priority lane without blocking.
    ///
    /// Returns [`TransportError::Closed`] if the queue has been closed,
    /// [`TransportError::QueueFull`] if that priority's queue is at its cap, or
    /// [`TransportError::LockPoisoned`] if the queue lock was poisoned.
    pub fn send(&self, msg: OutgoingMessage) -> Result<(), TransportError> {
        let mut state = self
            .inner
            .state
            .lock()
            .map_err(|_| TransportError::LockPoisoned)?;

        if state.closed {
            return Err(TransportError::Closed);
        }

        let priority = msg.priority;
        let limit = state.limits.for_priority(priority);
        let queue = state.queue_mut(priority);
        if queue.len() >= limit {
            return Err(TransportError::QueueFull { priority });
        }

        queue.push_back(msg);
        self.inner.notify.notify_one();
        Ok(())
    }

    /// Ensures the [`Priority::Video`] queue capacity is at least `min_cap`.
    ///
    /// Called once video setup negotiates `max_unacked` so the writer queue
    /// never rejects frames before the credit window does.
    pub fn ensure_video_limit(&self, min_cap: usize) {
        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        if state.limits.video < min_cap {
            state.limits.video = min_cap;
        }
    }

    /// Waits up to `timeout` for all currently queued and in-flight messages to
    /// finish writing, or for the queue to close.
    ///
    /// Returns `true` if the writer became idle or closed before `timeout`
    /// elapsed, or `false` on timeout.
    #[must_use]
    pub fn flush(&self, timeout: Duration) -> bool {
        let deadline = Instant::now().checked_add(timeout);
        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(PoisonError::into_inner);

        while !state.closed && (!state.is_empty() || state.in_flight) {
            let remaining = match deadline {
                Some(end) => end.saturating_duration_since(Instant::now()),
                None => timeout,
            };
            if remaining.is_zero() {
                return false;
            }
            let (next_state, wait_res) = self
                .inner
                .drained
                .wait_timeout(state, remaining)
                .unwrap_or_else(PoisonError::into_inner);
            state = next_state;
            if wait_res.timed_out() && !state.closed && (!state.is_empty() || state.in_flight) {
                return false;
            }
        }
        true
    }

    /// Marks the queue closed and wakes the writer thread.
    ///
    /// Subsequent [`Self::send`] calls fail with [`TransportError::Closed`].
    /// If the writer thread is currently mid-message, it finishes writing all
    /// remaining fragments of that message before exiting and dropping any
    /// still-queued messages.
    pub fn close(&self) {
        let mut state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        state.closed = true;
        self.inner.notify.notify_all();
        self.inner.drained.notify_all();
    }

    /// Returns `true` if the queue has been marked closed.
    #[must_use]
    pub fn is_closed(&self) -> bool {
        let state = self
            .inner
            .state
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        state.closed
    }
}

/// Consumer side of the prioritized plaintext writer queue.
///
/// Intentionally not `Clone`: only a single writer thread may own and drain a
/// [`WriterQueue`], guaranteeing that TLS record encryption order always equals
/// wire write order.
#[derive(Debug)]
pub struct WriterQueue {
    inner: Arc<QueueShared>,
}

impl WriterQueue {
    /// Creates a new empty [`WriterQueue`] with per-priority `limits`.
    #[must_use]
    pub fn new(limits: QueueLimits) -> Self {
        Self {
            inner: Arc::new(QueueShared {
                state: Mutex::new(QueueState::new(limits)),
                notify: Condvar::new(),
                drained: Condvar::new(),
            }),
        }
    }

    /// Creates a cloneable [`WriterHandle`] bound to this queue.
    #[must_use]
    pub fn handle(&self) -> WriterHandle {
        WriterHandle {
            inner: Arc::clone(&self.inner),
        }
    }

    /// Runs the single-writer loop on the current thread until the queue is
    /// closed or an encryption, framing, or write error occurs.
    ///
    /// - Always pops from the highest non-empty priority (`Control`, `Input`,
    ///   `Audio`, `Video`), FIFO within each priority.
    /// - Splits each message with [`framing::split_message`] (16,384-byte
    ///   fragments) and writes all fragments of a message back to back before
    ///   popping the next message.
    /// - Holds the [`SharedTls`] lock only around `encrypt()`, never across I/O.
    /// - On any error, closes the queue, drops and logs remaining queued
    ///   messages, and returns the error.
    /// - On normal close, finishes any message already in flight, drops and
    ///   logs remaining queued messages, and returns `Ok(())`.
    pub fn run<W: Write>(self, writer: W, tls: SharedTls) -> Result<(), TransportError> {
        self.run_with(writer, tls, |_| {})
    }

    /// [`Self::run`], calling `video_written` with the channel after each video
    /// frame or codec config is written.
    pub(crate) fn run_with<W: Write>(
        self,
        mut writer: W,
        tls: SharedTls,
        video_written: impl Fn(u8),
    ) -> Result<(), TransportError> {
        loop {
            let msg = match self.pop_next() {
                Ok(NextAction::Message(msg)) => msg,
                Ok(NextAction::Closed) => {
                    let dropped = close_and_drain(&self.inner);
                    log_exit_dropped(dropped, None);
                    return Ok(());
                }
                Err(err) => {
                    let dropped = close_and_drain(&self.inner);
                    log_exit_dropped(dropped, Some(&err));
                    return Err(err);
                }
            };

            let channel = msg.channel;
            let is_video = msg.priority == Priority::Video && av::is_media(&msg.payload);
            if let Err(err) = write_message(&mut writer, &tls, msg) {
                let dropped = close_and_drain(&self.inner);
                log_exit_dropped(dropped, Some(&err));
                return Err(err);
            }

            let mut state = self
                .inner
                .state
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            state.in_flight = false;
            if state.is_empty() {
                self.inner.drained.notify_all();
            }
            drop(state);
            if is_video {
                video_written(channel);
            }
        }
    }

    fn pop_next(&self) -> Result<NextAction, TransportError> {
        let mut state = self
            .inner
            .state
            .lock()
            .map_err(|_| TransportError::LockPoisoned)?;

        loop {
            if state.closed {
                return Ok(NextAction::Closed);
            }
            if let Some(msg) = state.pop_highest() {
                state.in_flight = true;
                return Ok(NextAction::Message(msg));
            }
            state = self
                .inner
                .notify
                .wait(state)
                .map_err(|_| TransportError::LockPoisoned)?;
        }
    }
}

enum NextAction {
    Message(OutgoingMessage),
    Closed,
}

fn write_message<W: Write>(
    writer: &mut W,
    tls: &SharedTls,
    msg: OutgoingMessage,
) -> Result<(), TransportError> {
    let frames = framing::split_message(msg.channel, msg.flags, msg.payload)?;

    for frame in frames {
        let wire_frame = if frame.encrypted {
            let ciphertext = encrypt_payload(tls, &frame.payload)?;
            // Keep `FrameKind::First { total_len }` as the plaintext message
            // length from `split_message` (TODO: verify against DHU).
            Frame {
                payload: ciphertext,
                ..frame
            }
        } else {
            frame
        };

        let encoded = wire_frame.encode()?;
        writer.write_all(&encoded)?;
    }

    Ok(())
}

fn encrypt_payload(tls: &SharedTls, plaintext: &[u8]) -> Result<Bytes, TransportError> {
    let mut guard = tls.lock().map_err(|_| TransportError::LockPoisoned)?;
    let Some(session) = guard.as_mut() else {
        return Err(TransportError::NoTlsSession);
    };
    if session.is_handshaking() {
        return Err(TransportError::Tls(TlsError::HandshakeNotComplete));
    }
    let ciphertext = session.encrypt(plaintext)?;
    Ok(ciphertext)
}

fn close_and_drain(inner: &QueueShared) -> usize {
    let mut state = inner.state.lock().unwrap_or_else(PoisonError::into_inner);
    state.closed = true;
    state.in_flight = false;
    let dropped = state.clear_and_count();
    inner.notify.notify_all();
    inner.drained.notify_all();
    dropped
}

fn log_exit_dropped(dropped: usize, err: Option<&TransportError>) {
    match (dropped, err) {
        (0, None) => tracing::debug!("writer thread exited cleanly with 0 dropped messages"),
        (n, None) => tracing::info!(
            dropped = n,
            "writer thread exited on close; dropped remaining queued messages"
        ),
        (n, Some(err)) => tracing::warn!(
            dropped = n,
            error = %err,
            "writer thread stopped on error; dropped remaining queued messages"
        ),
    }
}
