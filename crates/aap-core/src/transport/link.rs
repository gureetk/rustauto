//! A USB accessory connection that outlives the sessions on it.
//!
//! A blocked `read()` on the accessory can't be interrupted, and nobody can
//! open the accessory again while the fd is open (see the parent module). If
//! each session read the accessory on a thread of its own, one that ended
//! with the cable still in would leave that thread behind, blocked: the head
//! unit's next `VERSION_REQUEST` would go to a session that's gone, and only
//! a replug would help.
//!
//! So [`UsbLink`] reads the accessory on one thread until it's unplugged, and
//! hands the bytes to the session that's attached. When a session ends, the
//! next one waits on the same connection for the head unit to start over.
//!
//! What goes to whom is decided in [`Inbox`], which has no threads or I/O.

use std::collections::VecDeque;
use std::fmt;
use std::fs::File;
use std::io::{self, Read, Write};
use std::os::fd::OwnedFd;
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError, Weak};
use std::thread;

use bytes::{Bytes, BytesMut};

use super::{READ_BUF_SIZE, StartedOver};
use crate::control::{CONTROL_CHANNEL_ID, msg_id};
use crate::error::TransportError;
use crate::framing::wire_flags;

/// Unread bytes a session can have waiting before the link stops reading, so
/// a session that's slow to read slows the head unit down instead of filling
/// memory.
const MAX_QUEUED: usize = 1024 * 1024;

/// Bytes kept for the next session while none is attached: the head unit's
/// `VERSION_REQUEST`. It sends nothing else until it gets an answer.
const MAX_UNCLAIMED: usize = 64 * 1024;

/// A USB accessory connection, kept open from one session to the next until
/// the cable comes out.
///
/// [`Transport::spawn_on_link`](super::Transport::spawn_on_link) runs a
/// session's transport on it. Ending that transport doesn't close the
/// connection, so the next one can be spawned at once. It waits for the head
/// unit's next `VERSION_REQUEST`; whatever is still arriving from the session
/// before is skipped. A `VERSION_REQUEST` that comes while a session is
/// running means the head unit has given up on it: that session ends with
/// [`CloseReason::StartedOver`](super::CloseReason::StartedOver), and the
/// request is kept for the next one, as is one that comes while no session is
/// attached.
///
/// Dropping the link lets go of the connection: the fd closes once no session
/// is attached and the head unit sends something or is unplugged.
///
/// # Why `ParcelFileDescriptor.detachFd()` and never `dup().detachFd()`
///
/// Linux's USB accessory driver (`f_accessory.c`) rejects any subsequent
/// `open()` with `EBUSY` until the **last** file descriptor referencing the
/// open file description is closed and the driver's `release()` runs. If
/// Kotlin calls `dup().detachFd()`, Kotlin's original `ParcelFileDescriptor`
/// keeps a copy open (often until garbage collection), blocking the next
/// replug with `EBUSY`.
///
/// Kotlin must instead call `ParcelFileDescriptor.detachFd()` directly on the
/// original descriptor and pass the resulting fd to [`Self::new`]. Rust wraps
/// that single fd in one `Arc<File>`, which the thread that reads the
/// accessory owns. A session's writer borrows it for each `write()`. No
/// `dup()` occurs, and the fd closes **exactly once**.
pub struct UsbLink {
    shared: Arc<Shared>,
}

impl UsbLink {
    /// Takes sole ownership of a detached USB accessory [`OwnedFd`] and starts
    /// the thread that reads it. What comes before the first session is
    /// attached is kept for it.
    pub fn new(fd: OwnedFd) -> Result<Self, TransportError> {
        let file = Arc::new(File::from(fd));
        let link = Self {
            shared: Arc::new(Shared {
                file: Arc::downgrade(&file),
                state: Mutex::new(State {
                    inbox: Inbox::default(),
                    end: None,
                    released: false,
                }),
                changed: Condvar::new(),
                writing: Mutex::new(()),
            }),
        };
        let accessory = Accessory {
            shared: Arc::clone(&link.shared),
            file: Some(file),
            end: None,
        };
        thread::Builder::new()
            .name("aap-usb".to_owned())
            .spawn(move || accessory.read_until_unplugged())?;
        Ok(link)
    }

    /// `false` once the accessory is unplugged or reading it failed.
    #[must_use]
    pub fn is_alive(&self) -> bool {
        self.shared.lock().end.is_none()
    }

    /// Makes a new session the one that gets the head unit's bytes.
    pub(super) fn attach(&self) -> Result<Attached, TransportError> {
        let id = {
            let mut state = self.shared.lock();
            if let Some(end) = &state.end {
                return Err(TransportError::Io(end.to_error()));
            }
            state.inbox.attach()
        };
        let closer = Arc::clone(&self.shared);
        Ok(Attached {
            reader: LinkReader {
                shared: Arc::clone(&self.shared),
                id,
            },
            writer: LinkWriter {
                shared: Arc::clone(&self.shared),
                id,
            },
            closer: Box::new(move || closer.detach(id)),
        })
    }
}

impl fmt::Debug for UsbLink {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let state = self.shared.lock();
        f.debug_struct("UsbLink")
            .field("inbox", &state.inbox)
            .field("end", &state.end)
            .finish_non_exhaustive()
    }
}

impl Drop for UsbLink {
    fn drop(&mut self) {
        self.shared.lock().released = true;
    }
}

/// What a session's transport runs on.
pub(super) struct Attached {
    pub(super) reader: LinkReader,
    pub(super) writer: LinkWriter,
    /// Ends the session's part in the link, which unblocks `reader`.
    pub(super) closer: Box<dyn FnOnce() + Send>,
}

/// One session's read half of a [`UsbLink`].
pub(super) struct LinkReader {
    shared: Arc<Shared>,
    id: u64,
}

impl Read for LinkReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let mut state = self.shared.lock();
        loop {
            let was_full = state.inbox.is_full();
            match state.inbox.read(self.id, buf) {
                Inbound::Bytes(n) => {
                    drop(state);
                    if was_full {
                        self.shared.changed.notify_all();
                    }
                    return Ok(n);
                }
                Inbound::StartedOver => return Err(io::Error::other(StartedOver)),
                Inbound::Detached => return Ok(0),
                Inbound::Nothing => {}
            }
            match &state.end {
                Some(End::Eof) => return Ok(0),
                Some(end) => return Err(end.to_error()),
                None => state = self.shared.wait(state),
            }
        }
    }
}

impl Drop for LinkReader {
    /// A session that stopped reading must not hold up the link.
    fn drop(&mut self) {
        self.shared.detach(self.id);
    }
}

/// One session's write half of a [`UsbLink`].
pub(super) struct LinkWriter {
    shared: Arc<Shared>,
    id: u64,
}

impl Write for LinkWriter {
    /// Fails once the head unit has started over with a newer session.
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        // Until the accessory has taken the bytes, so that a session that's
        // still finishing its last message and the next one's first can't mix.
        let _writing = self
            .shared
            .writing
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        let file = self.shared.file_for(self.id)?;
        (&*file).write(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

struct Shared {
    /// The accessory, for the writers. The thread that reads it owns it.
    file: Weak<File>,
    state: Mutex<State>,
    /// Something in `state` changed that a thread may be waiting for.
    changed: Condvar,
    /// Held for each `write()`.
    writing: Mutex<()>,
}

struct State {
    inbox: Inbox,
    end: Option<End>,
    /// The [`UsbLink`] was dropped: no more sessions will come.
    released: bool,
}

impl Shared {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn wait<'a>(&self, state: MutexGuard<'a, State>) -> MutexGuard<'a, State> {
        self.changed
            .wait(state)
            .unwrap_or_else(PoisonError::into_inner)
    }

    fn detach(&self, id: u64) {
        self.lock().inbox.detach(id);
        self.changed.notify_all();
    }

    /// Takes in what one `read()` returned, once there's room for it. `false`
    /// if nobody needs the connection any more.
    fn deliver(&self, chunk: &[u8]) -> bool {
        let mut state = self.lock();
        while state.inbox.is_full() {
            state = self.wait(state);
        }
        if state.released && state.inbox.sessions.is_empty() {
            return false;
        }
        state.inbox.push(chunk);
        drop(state);
        self.changed.notify_all();
        true
    }

    /// The accessory, if session `id` may write to it.
    fn file_for(&self, id: u64) -> io::Result<Arc<File>> {
        let state = self.lock();
        match state.inbox.write_access(id) {
            WriteAccess::Granted => {}
            WriteAccess::StartedOver => return Err(io::Error::other(StartedOver)),
            WriteAccess::Denied => return Err(io::ErrorKind::BrokenPipe.into()),
        }
        if let Some(end) = &state.end {
            return Err(end.to_error());
        }
        self.file
            .upgrade()
            .ok_or_else(|| io::ErrorKind::BrokenPipe.into())
    }
}

/// Owns the accessory on the thread that reads it.
struct Accessory {
    shared: Arc<Shared>,
    file: Option<Arc<File>>,
    end: Option<End>,
}

impl Accessory {
    fn read_until_unplugged(mut self) {
        let mut buf = vec![0u8; READ_BUF_SIZE];
        let end = loop {
            let Some(file) = self.file.as_deref() else {
                return;
            };
            match (&*file).read(&mut buf) {
                Ok(0) => break End::Eof,
                Ok(n) => {
                    let chunk = buf.get(..n).unwrap_or_default();
                    if !self.shared.deliver(chunk) {
                        tracing::debug!("USB link: nobody needs the connection any more");
                        break End::Eof;
                    }
                }
                Err(err) if err.kind() == io::ErrorKind::Interrupted => {}
                Err(err) => break End::from(err),
            }
        };
        self.end = Some(end);
    }
}

impl Drop for Accessory {
    /// Runs when reading ends for any reason, a panic or a thread that
    /// couldn't be started included.
    fn drop(&mut self) {
        let end = self.end.take().unwrap_or_else(|| End::Other {
            kind: io::ErrorKind::Other,
            message: "the USB reader thread failed".to_owned(),
        });
        {
            let mut state = self.shared.lock();
            // Closed before anyone hears of the end, so that whoever does can
            // open the accessory again.
            drop(self.file.take());
            state.end = Some(end);
        }
        self.shared.changed.notify_all();
    }
}

/// Why the accessory can't be read any more, to tell every session that asks.
#[derive(Debug, Clone, PartialEq, Eq)]
enum End {
    Eof,
    Os(i32),
    Other {
        kind: io::ErrorKind,
        message: String,
    },
}

impl End {
    fn to_error(&self) -> io::Error {
        match self {
            Self::Eof => io::ErrorKind::BrokenPipe.into(),
            Self::Os(code) => io::Error::from_raw_os_error(*code),
            Self::Other { kind, message } => io::Error::new(*kind, message.clone()),
        }
    }
}

impl From<io::Error> for End {
    fn from(err: io::Error) -> Self {
        match err.raw_os_error() {
            Some(code) => Self::Os(code),
            None => Self::Other {
                kind: err.kind(),
                message: err.to_string(),
            },
        }
    }
}

/// Sorts what the head unit sends by session.
///
/// Works on chunks: what one `read()` returned. That's one USB transfer, so a
/// `VERSION_REQUEST` always starts a chunk. A head unit may send the frame
/// header and the rest separately, so a chunk that could be the beginning of
/// one is held back until the next.
#[derive(Debug, Default)]
struct Inbox {
    stage: Stage,
    /// The session the bytes are for.
    current: Option<u64>,
    /// Every session that hasn't detached yet, including those that are only
    /// finishing their last messages.
    sessions: Vec<Attachment>,
    /// The session that may write. It keeps the right after it ends, to say
    /// goodbye, until the head unit starts over.
    writer: Option<u64>,
    last_id: u64,
    queue: VecDeque<Bytes>,
    queued: usize,
    /// Too few bytes to tell whether they begin a `VERSION_REQUEST`.
    held: Bytes,
    /// Bytes skipped since the last session ended.
    skipped: usize,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
enum Stage {
    /// Nothing has ended yet, so there's nothing to skip: the first session
    /// gets every byte.
    #[default]
    First,
    /// A session ended. Everything is skipped until a `VERSION_REQUEST`.
    Leftovers,
    /// The head unit sent `VERSION_REQUEST` and nothing since.
    Asked,
    /// The head unit went on from there.
    Running,
}

#[derive(Debug)]
struct Attachment {
    id: u64,
    /// The head unit started over while this session was the current one.
    started_over: bool,
}

/// What [`Inbox::read`] has for a session.
#[derive(Debug, PartialEq, Eq)]
enum Inbound {
    Bytes(usize),
    /// Nothing yet, or never again because a newer session took over.
    Nothing,
    StartedOver,
    Detached,
}

#[derive(Debug, PartialEq, Eq)]
enum WriteAccess {
    Granted,
    StartedOver,
    Denied,
}

impl Inbox {
    /// Makes a new session the current one and returns its id.
    fn attach(&mut self) -> u64 {
        self.last_id = self.last_id.wrapping_add(1);
        let id = self.last_id;
        match (self.stage, self.current) {
            (Stage::First, _) => self.writer = Some(id),
            // The head unit is already waiting for an answer.
            (Stage::Asked | Stage::Running, None) => self.writer = Some(id),
            // It has only just asked: the session this one replaces hasn't
            // read the request yet.
            (Stage::Asked, Some(_)) if !self.queue.is_empty() => self.writer = Some(id),
            // The bytes in the queue were for the session this one replaces.
            (Stage::Asked | Stage::Running, Some(_)) => self.skip_to_next_start(),
            (Stage::Leftovers, _) => {}
        }
        if self.stage == Stage::Leftovers {
            tracing::info!("USB link: waiting for the head unit to start over");
        }
        self.current = Some(id);
        self.sessions.push(Attachment {
            id,
            started_over: false,
        });
        id
    }

    /// Session `id` is done reading.
    fn detach(&mut self, id: u64) {
        self.sessions.retain(|session| session.id != id);
        if self.current == Some(id) {
            self.current = None;
            self.skip_to_next_start();
        }
    }

    /// Takes in one chunk.
    fn push(&mut self, chunk: &[u8]) {
        if self.held.is_empty() {
            self.sort(Bytes::copy_from_slice(chunk));
            return;
        }
        let held = std::mem::take(&mut self.held);
        let mut joined = BytesMut::with_capacity(held.len().saturating_add(chunk.len()));
        joined.extend_from_slice(&held);
        joined.extend_from_slice(chunk);
        if Start::of(&joined) == Start::No {
            self.accept(held);
            self.sort(Bytes::copy_from_slice(chunk));
        } else {
            self.sort(joined.freeze());
        }
    }

    fn sort(&mut self, bytes: Bytes) {
        match Start::of(&bytes) {
            Start::Yes => self.start(bytes),
            Start::Partly => self.held = bytes,
            Start::No => self.accept(bytes),
        }
    }

    /// The head unit starts a session: `bytes` begin with `VERSION_REQUEST`.
    fn start(&mut self, bytes: Bytes) {
        match (self.stage, self.current) {
            // One that asks again before anything else hasn't had its answer
            // yet; the same session gives it.
            (Stage::First | Stage::Leftovers | Stage::Asked, Some(id)) => self.writer = Some(id),
            (Stage::Running, Some(id)) => {
                tracing::warn!("USB link: the head unit started over; ending its last session");
                for session in self.sessions.iter_mut().filter(|session| session.id == id) {
                    session.started_over = true;
                }
                self.current = None;
                self.writer = None;
                self.clear();
            }
            // Only the newest is worth an answer.
            (_, None) => {
                tracing::info!(
                    "USB link: the head unit wants to start; keeping it for the next session"
                );
                self.writer = None;
                self.clear();
            }
        }
        if self.skipped > 0 {
            tracing::info!(
                bytes = self.skipped,
                "USB link: skipped {} bytes left over from the last session",
                self.skipped
            );
            self.skipped = 0;
        }
        self.stage = Stage::Asked;
        self.enqueue(bytes);
    }

    /// Anything but the start of a session.
    fn accept(&mut self, bytes: Bytes) {
        match self.stage {
            Stage::Leftovers => {
                self.skipped = self.skipped.saturating_add(bytes.len());
                return;
            }
            Stage::First => {}
            Stage::Asked | Stage::Running => self.stage = Stage::Running,
        }
        self.enqueue(bytes);
        if self.current.is_none() && self.queued > MAX_UNCLAIMED {
            tracing::warn!("USB link: too much from the head unit with no session; skipping it");
            self.skip_to_next_start();
        }
    }

    /// Reads the next bytes for session `id` into `buf`.
    fn read(&mut self, id: u64, buf: &mut [u8]) -> Inbound {
        let Some(session) = self.sessions.iter().find(|session| session.id == id) else {
            return Inbound::Detached;
        };
        if session.started_over {
            return Inbound::StartedOver;
        }
        if self.current != Some(id) {
            return Inbound::Nothing;
        }
        let Some(chunk) = self.queue.front_mut() else {
            return Inbound::Nothing;
        };
        let bytes = chunk.split_to(chunk.len().min(buf.len()));
        if chunk.is_empty() {
            self.queue.pop_front();
        }
        self.queued = self.queued.saturating_sub(bytes.len());
        if let Some(to) = buf.get_mut(..bytes.len()) {
            to.copy_from_slice(&bytes);
        }
        Inbound::Bytes(bytes.len())
    }

    fn write_access(&self, id: u64) -> WriteAccess {
        if self.writer == Some(id) {
            WriteAccess::Granted
        } else if self
            .sessions
            .iter()
            .any(|session| session.id == id && session.started_over)
        {
            WriteAccess::StartedOver
        } else {
            WriteAccess::Denied
        }
    }

    /// The current session has too much unread to take in more.
    fn is_full(&self) -> bool {
        self.current.is_some() && self.queued >= MAX_QUEUED
    }

    fn enqueue(&mut self, bytes: Bytes) {
        self.queued = self.queued.saturating_add(bytes.len());
        self.queue.push_back(bytes);
    }

    fn clear(&mut self) {
        self.queue.clear();
        self.queued = 0;
    }

    fn skip_to_next_start(&mut self) {
        self.clear();
        self.stage = Stage::Leftovers;
    }
}

/// Whether a chunk begins with a `VERSION_REQUEST`, the first message of
/// every session: a plaintext message in a single frame on the control
/// channel. No other message has its id, and encrypted ones never look like
/// it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Start {
    Yes,
    No,
    /// So far, but there are too few bytes to tell.
    Partly,
}

impl Start {
    fn of(bytes: &[u8]) -> Self {
        const SINGLE: u8 = wire_flags::FRAG_FIRST_BIT | wire_flags::FRAG_LAST_BIT;
        /// The message id and two version numbers.
        const MIN_LEN: u8 = 6;
        let [id_high, id_low] = msg_id::VERSION_REQUEST.to_be_bytes();
        match bytes {
            [channel, ..] if *channel != CONTROL_CHANNEL_ID => Self::No,
            [_, flags, ..] if *flags & !wire_flags::CONTROL_BIT != SINGLE => Self::No,
            [_, _, len_high, ..] if *len_high != 0 => Self::No,
            [_, _, _, len_low, ..] if *len_low < MIN_LEN => Self::No,
            [_, _, _, _, id, ..] if *id != id_high => Self::No,
            [_, _, _, _, _, id, ..] if *id != id_low => Self::No,
            [_, _, _, _, _, _, ..] => Self::Yes,
            _ => Self::Partly,
        }
    }
}

#[cfg(test)]
mod tests {
    use proptest::prelude::*;

    use super::*;

    /// `VERSION_REQUEST` 1.6, as one USB transfer.
    const START: &[u8] = &[0x00, 0x03, 0x00, 0x06, 0x00, 0x01, 0x00, 0x01, 0x00, 0x06];
    /// An encrypted control frame.
    const TRAFFIC: &[u8] = &[0x00, 0x0b, 0x00, 0x04, 0x17, 0x03, 0x03, 0x00];
    /// A plaintext ping, which a head unit may send in two transfers.
    const PING: &[u8] = &[0x00, 0x03, 0x00, 0x06, 0x00, 0x0b, 0x08, 0x90, 0xa1, 0x0f];

    /// Everything waiting for session `id`.
    fn drain(inbox: &mut Inbox, id: u64) -> Vec<u8> {
        let mut all = Vec::new();
        let mut buf = [0u8; 7];
        while let Inbound::Bytes(n) = inbox.read(id, &mut buf) {
            all.extend_from_slice(buf.get(..n).expect("read length"));
        }
        all
    }

    fn state_of(inbox: &mut Inbox, id: u64) -> Inbound {
        inbox.read(id, &mut [0u8; 64])
    }

    /// An inbox whose first session ran and ended.
    fn after_a_session() -> Inbox {
        let mut inbox = Inbox::default();
        let first = inbox.attach();
        inbox.push(START);
        inbox.push(TRAFFIC);
        inbox.detach(first);
        inbox
    }

    #[test]
    fn tells_a_version_request_from_everything_else() {
        assert_eq!(Start::of(START), Start::Yes);
        // Marked as a control message, and from a head unit that adds to it.
        assert_eq!(Start::of(&[0, 7, 0, 6, 0, 1, 0, 1, 0, 6]), Start::Yes);
        assert_eq!(Start::of(&[0, 3, 0, 8, 0, 1, 0, 1, 0, 6, 0, 1]), Start::Yes);
        // Together with whatever follows it.
        assert_eq!(Start::of(&[START, TRAFFIC].concat()), Start::Yes);

        for len in 0..6 {
            let part = START.get(..len).expect("a part");
            assert_eq!(Start::of(part), Start::Partly, "{part:?}");
        }

        for other in [
            TRAFFIC,
            PING,
            // Another channel, a fragment, encrypted, too long, too short.
            &[1, 3, 0, 6, 0, 1, 0, 1, 0, 6],
            &[0, 1, 0, 6, 0, 0, 0, 6, 0, 1, 0, 1, 0, 6],
            &[0, 11, 0, 6, 0, 1, 0, 1, 0, 6],
            &[0, 3, 1, 6, 0, 1, 0, 1, 0, 6],
            &[0, 3, 0, 5, 0, 1, 0, 1, 0],
            // The other plaintext messages: TLS handshake, AUTH_COMPLETE.
            &[0, 3, 0, 6, 0, 3, 22, 3, 3, 0],
            &[0, 3, 0, 6, 0, 4, 8, 0, 0, 0],
        ] {
            assert_eq!(Start::of(other), Start::No, "{other:?}");
        }
    }

    #[test]
    fn the_first_session_gets_every_byte() {
        let mut inbox = Inbox::default();
        let first = inbox.attach();
        assert_eq!(inbox.write_access(first), WriteAccess::Granted);
        assert_eq!(state_of(&mut inbox, first), Inbound::Nothing);

        for chunk in [TRAFFIC, START, TRAFFIC, PING] {
            inbox.push(chunk);
        }
        assert_eq!(
            drain(&mut inbox, first),
            [TRAFFIC, START, TRAFFIC, PING].concat()
        );
        assert_eq!(state_of(&mut inbox, first), Inbound::Nothing);
        assert_eq!(inbox.queued, 0);
    }

    #[test]
    fn the_next_session_starts_at_the_head_units_next_version_request() {
        let mut inbox = after_a_session();
        inbox.push(TRAFFIC);
        let second = inbox.attach();
        inbox.push(PING);
        assert_eq!(state_of(&mut inbox, second), Inbound::Nothing);
        assert_eq!(inbox.write_access(second), WriteAccess::Denied);

        inbox.push(START);
        assert_eq!(inbox.write_access(second), WriteAccess::Granted);
        inbox.push(TRAFFIC);
        assert_eq!(drain(&mut inbox, second), [START, TRAFFIC].concat());
    }

    #[test]
    fn a_version_request_between_sessions_is_kept_for_the_next() {
        let mut inbox = after_a_session();
        inbox.push(TRAFFIC);
        inbox.push(START);
        // The head unit gave up waiting and asks again: only the newest counts.
        let newer: &[u8] = &[0, 3, 0, 6, 0, 1, 0, 1, 0, 7];
        inbox.push(newer);
        inbox.push(TRAFFIC);

        let second = inbox.attach();
        assert_eq!(inbox.write_access(second), WriteAccess::Granted);
        assert_eq!(drain(&mut inbox, second), [newer, TRAFFIC].concat());
    }

    #[test]
    fn a_head_unit_that_talks_on_with_no_session_is_skipped() {
        for mut inbox in [Inbox::default(), after_a_session()] {
            inbox.push(START);
            let chunk = [0x17u8; 16_384];
            for _ in 0..5 {
                inbox.push(&chunk);
            }
            assert_eq!(inbox.queued, 0);

            let next = inbox.attach();
            assert_eq!(state_of(&mut inbox, next), Inbound::Nothing);
            inbox.push(START);
            assert_eq!(drain(&mut inbox, next), START);
        }

        // Nor does it pile up before anything has made sense.
        let mut inbox = Inbox::default();
        for _ in 0..5 {
            inbox.push(&[0x17u8; 16_384]);
        }
        assert_eq!(inbox.queued, 0);
    }

    #[test]
    fn what_comes_before_the_first_session_is_kept_for_it() {
        let mut inbox = Inbox::default();
        inbox.push(START);
        let first = inbox.attach();
        assert_eq!(inbox.write_access(first), WriteAccess::Granted);
        inbox.push(TRAFFIC);
        assert_eq!(drain(&mut inbox, first), [START, TRAFFIC].concat());
    }

    #[test]
    fn starting_over_ends_the_running_session_and_keeps_the_request() {
        let mut inbox = Inbox::default();
        let first = inbox.attach();
        inbox.push(START);
        inbox.push(TRAFFIC);
        inbox.push(START);

        assert_eq!(state_of(&mut inbox, first), Inbound::StartedOver);
        assert_eq!(inbox.write_access(first), WriteAccess::StartedOver);

        // It doesn't matter which comes first, the end of the old session or
        // the new one.
        let second = inbox.attach();
        inbox.detach(first);
        assert_eq!(state_of(&mut inbox, first), Inbound::Detached);
        assert_eq!(inbox.write_access(first), WriteAccess::Denied);
        assert_eq!(inbox.write_access(second), WriteAccess::Granted);
        assert_eq!(drain(&mut inbox, second), START);
    }

    #[test]
    fn asking_again_before_anything_else_is_for_the_same_session() {
        let mut inbox = Inbox::default();
        let first = inbox.attach();
        inbox.push(START);
        inbox.push(START);
        assert_eq!(drain(&mut inbox, first), [START, START].concat());
        inbox.push(TRAFFIC);
        assert_eq!(drain(&mut inbox, first), TRAFFIC);
        assert_eq!(inbox.write_access(first), WriteAccess::Granted);
    }

    #[test]
    fn an_ended_session_can_say_goodbye_until_the_head_unit_starts_over() {
        let mut inbox = Inbox::default();
        let first = inbox.attach();
        inbox.push(START);
        inbox.push(TRAFFIC);

        // The next session may be waiting before the first has let go.
        let second = inbox.attach();
        assert_eq!(state_of(&mut inbox, first), Inbound::Nothing);
        assert_eq!(state_of(&mut inbox, second), Inbound::Nothing);
        assert_eq!(inbox.write_access(first), WriteAccess::Granted);
        assert_eq!(inbox.write_access(second), WriteAccess::Denied);
        inbox.detach(first);
        assert_eq!(inbox.write_access(first), WriteAccess::Granted);

        inbox.push(START);
        assert_eq!(inbox.write_access(first), WriteAccess::Denied);
        assert_eq!(inbox.write_access(second), WriteAccess::Granted);
        assert_eq!(drain(&mut inbox, second), START);
    }

    #[test]
    fn a_replaced_session_leaves_a_request_it_hasnt_read_to_the_next() {
        let mut inbox = after_a_session();
        let second = inbox.attach();
        inbox.push(START);
        let third = inbox.attach();
        assert_eq!(state_of(&mut inbox, second), Inbound::Nothing);
        assert_eq!(inbox.write_access(second), WriteAccess::Denied);
        assert_eq!(inbox.write_access(third), WriteAccess::Granted);
        assert_eq!(drain(&mut inbox, third), START);

        // The third is answering it, so the fourth waits for another.
        let fourth = inbox.attach();
        inbox.push(TRAFFIC);
        assert_eq!(state_of(&mut inbox, fourth), Inbound::Nothing);
        inbox.push(START);
        assert_eq!(drain(&mut inbox, fourth), START);
    }

    #[test]
    fn a_version_request_in_pieces_is_put_together() {
        for split in 1..START.len() {
            let mut inbox = after_a_session();
            let second = inbox.attach();
            inbox.push(TRAFFIC);
            let (head, tail) = START.split_at(split);
            inbox.push(head);
            inbox.push(tail);
            assert_eq!(drain(&mut inbox, second), START, "split at {split}");
        }
    }

    #[test]
    fn a_frame_header_on_its_own_reaches_the_running_session() {
        let mut inbox = Inbox::default();
        let first = inbox.attach();
        inbox.push(START);
        inbox.push(TRAFFIC);
        let (header, payload) = PING.split_at(4);
        inbox.push(header);
        inbox.push(payload);
        inbox.push(header);
        inbox.push(payload);
        assert_eq!(
            drain(&mut inbox, first),
            [START, TRAFFIC, PING, PING].concat()
        );

        // A new start right after a lone header still counts.
        inbox.push(header);
        inbox.push(START);
        assert_eq!(state_of(&mut inbox, first), Inbound::StartedOver);
    }

    #[test]
    fn a_full_queue_holds_up_the_link_only_while_a_session_is_reading() {
        let mut inbox = Inbox::default();
        let first = inbox.attach();
        inbox.push(START);
        let chunk = vec![0x17u8; 16_384];
        while !inbox.is_full() {
            inbox.push(&chunk);
        }
        assert!(inbox.queued >= MAX_QUEUED);
        let mut buf = vec![0u8; 32_768];
        while inbox.is_full() {
            assert!(matches!(inbox.read(first, &mut buf), Inbound::Bytes(_)));
        }

        inbox.push(&chunk);
        inbox.detach(first);
        assert!(!inbox.is_full());
        assert_eq!(inbox.queued, 0);
    }

    proptest! {
        /// Chunks of any content and size reach the first session as they are.
        #[test]
        fn nothing_is_lost_or_reordered(
            chunks in prop::collection::vec(prop::collection::vec(0u8..8, 0..12), 0..40)
        ) {
            let mut inbox = Inbox::default();
            let first = inbox.attach();
            let mut got = Vec::new();
            for chunk in &chunks {
                inbox.push(chunk);
                got.extend(drain(&mut inbox, first));
            }
            let sent = chunks.concat();
            prop_assume!(state_of(&mut inbox, first) != Inbound::StartedOver);
            prop_assert_eq!(&got, &sent[..got.len()]);
            prop_assert_eq!(got.len() + inbox.held.len(), sent.len());
        }

        /// Any order of events leaves the counters right and never panics.
        #[test]
        fn any_order_of_events_keeps_its_books(
            events in prop::collection::vec((0u8..6, prop::collection::vec(0u8..8, 0..12)), 0..60)
        ) {
            let mut inbox = Inbox::default();
            let mut ids = vec![inbox.attach()];
            for (event, bytes) in events {
                match event {
                    0 => ids.push(inbox.attach()),
                    1 => {
                        if !ids.is_empty() {
                            inbox.detach(ids.remove(0));
                        }
                    }
                    2 => inbox.push(START),
                    _ => inbox.push(&bytes),
                }
                prop_assert_eq!(inbox.queued, inbox.queue.iter().map(Bytes::len).sum::<usize>());
                prop_assert!(inbox.sessions.len() == ids.len());
                // At most one session may write, and only the newest reads.
                for id in ids.iter().rev().skip(1) {
                    let state = state_of(&mut inbox, *id);
                    prop_assert!(!matches!(state, Inbound::Bytes(_)), "{state:?}");
                }
            }
        }
    }
}
