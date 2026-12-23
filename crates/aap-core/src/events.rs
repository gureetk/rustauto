//! The one channel a running session listens on: what its transport receives,
//! and what the app asks of it.
//!
//! Incoming messages may only take up so much memory. The transport's reader
//! waits when they do, which slows the head unit down. The app's commands never
//! wait, so they can be sent from any thread.

use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SendError, Sender};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use crate::framing::Message;
use crate::session::SessionInput;
use crate::transport::{CloseReason, TransportEvent};

/// Memory that messages the session hasn't handled yet may take up. A message
/// is at most half of it by default
/// ([`crate::framing::DEFAULT_MAX_MESSAGE_SIZE`]).
const MAX_WAITING: usize = 2 * 1024 * 1024;

/// Something for a running session to handle.
#[derive(Debug)]
pub enum Event {
    /// From the head unit, or the end of the connection.
    Transport(TransportEvent),
    /// From the app.
    Command(SessionInput),
}

/// Creates the channel for one session.
#[must_use]
pub fn event_channel() -> (EventSender, EventReceiver) {
    let (tx, rx) = mpsc::channel();
    let room = Arc::new(Room::default());
    (
        EventSender {
            tx,
            room: Arc::clone(&room),
        },
        EventReceiver { rx, room },
    )
}

/// Sends a session its events. Clone it for each thread that does.
#[derive(Debug, Clone)]
pub struct EventSender {
    tx: Sender<Event>,
    room: Arc<Room>,
}

impl EventSender {
    /// Hands the app's `input` to the session without waiting. Gives it back
    /// if the session is over.
    pub fn command(&self, input: SessionInput) -> Result<(), SendError<SessionInput>> {
        self.tx
            .send(Event::Command(input))
            .map_err(|err| match err.0 {
                Event::Command(input) => SendError(input),
                Event::Transport(_) => SendError(SessionInput::Tick),
            })
    }

    /// Passes on a message there is [`Room`] for. `false` if the session is over.
    pub(crate) fn message(&self, message: Message) -> bool {
        self.tx
            .send(Event::Transport(TransportEvent::Message(message)))
            .is_ok()
    }

    /// Passes on that the transport stopped.
    pub(crate) fn closed(&self, reason: CloseReason) {
        let _ = self
            .tx
            .send(Event::Transport(TransportEvent::Closed(reason)));
    }

    pub(crate) fn room(&self) -> Arc<Room> {
        Arc::clone(&self.room)
    }
}

/// Where a session gets its events. Dropping it ends the wait of a transport
/// that has no room for the next message.
#[derive(Debug)]
pub struct EventReceiver {
    rx: Receiver<Event>,
    room: Arc<Room>,
}

impl EventReceiver {
    /// Waits up to `timeout` for the next event.
    pub fn recv_timeout(&self, timeout: Duration) -> Result<Event, RecvTimeoutError> {
        let event = self.rx.recv_timeout(timeout)?;
        if let Event::Transport(TransportEvent::Message(message)) = &event {
            self.room.give_back(message);
        }
        Ok(event)
    }
}

impl Drop for EventReceiver {
    fn drop(&mut self) {
        self.room.close();
    }
}

/// Counts the memory that waiting messages take up.
#[derive(Debug, Default)]
pub(crate) struct Room {
    state: Mutex<RoomState>,
    changed: Condvar,
}

#[derive(Debug, Default)]
struct RoomState {
    used: usize,
    closed: bool,
}

impl Room {
    /// Waits until `message` fits, or nothing else is waiting. `false` once
    /// the session or its transport is over.
    pub(crate) fn wait_for(&self, message: &Message) -> bool {
        let size = Self::size(message);
        let mut state = self.lock();
        while !state.closed && state.used > 0 && state.used.saturating_add(size) > MAX_WAITING {
            state = self
                .changed
                .wait(state)
                .unwrap_or_else(PoisonError::into_inner);
        }
        state.used = state.used.saturating_add(size);
        !state.closed
    }

    /// Ends every wait, now and later.
    pub(crate) fn close(&self) {
        self.lock().closed = true;
        self.changed.notify_all();
    }

    fn give_back(&self, message: &Message) {
        let mut state = self.lock();
        state.used = state.used.saturating_sub(Self::size(message));
        drop(state);
        self.changed.notify_all();
    }

    /// Counts the event itself too, or empty messages would be free.
    fn size(message: &Message) -> usize {
        message.payload.len().saturating_add(size_of::<Event>())
    }

    fn lock(&self) -> MutexGuard<'_, RoomState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[cfg(test)]
mod tests {
    use std::thread;

    use bytes::Bytes;

    use super::*;
    use crate::framing::MessageFlags;

    const TIMEOUT: Duration = Duration::from_secs(5);

    fn message(len: usize) -> Message {
        Message {
            channel: 1,
            flags: MessageFlags::default(),
            payload: Bytes::from(vec![0; len]),
        }
    }

    /// Sends messages of `len` bytes until one has to wait and is turned away.
    fn send_until_closed(tx: &EventSender, len: usize) -> usize {
        let room = tx.room();
        let mut sent = 0;
        loop {
            let next = message(len);
            if !room.wait_for(&next) {
                return sent;
            }
            assert!(tx.message(next));
            sent += 1;
        }
    }

    #[test]
    fn a_flood_waits_for_the_session_and_commands_do_not() {
        let (tx, rx) = event_channel();
        let flood = {
            let tx = tx.clone();
            thread::spawn(move || send_until_closed(&tx, 1024))
        };
        while tx.room.lock().used + 2 * 1024 < MAX_WAITING {
            thread::yield_now();
        }
        // Full, or one message short of it: a command still goes through.
        tx.command(SessionInput::Shutdown).expect("session runs");

        let mut messages = 0;
        loop {
            match rx.recv_timeout(TIMEOUT).expect("an event") {
                Event::Command(SessionInput::Shutdown) => break,
                Event::Transport(TransportEvent::Message(_)) => messages += 1,
                other => panic!("unexpected {other:?}"),
            }
        }
        assert!(messages * 1024 <= MAX_WAITING, "{messages} messages waited");

        // Taking messages out made room for more, and dropping the receiver
        // ends the wait.
        drop(rx);
        let sent = flood.join().expect("flood thread");
        assert!(sent >= messages);
    }

    #[test]
    fn empty_messages_take_up_room_too() {
        let (tx, rx) = event_channel();
        let flood = thread::spawn(move || send_until_closed(&tx, 0));
        while rx.room.lock().used + 2 * size_of::<Event>() < MAX_WAITING {
            thread::yield_now();
        }
        rx.room.close();
        let sent = flood.join().expect("flood thread");
        assert!(sent <= MAX_WAITING / size_of::<Event>());
    }

    #[test]
    fn a_message_larger_than_the_limit_passes_when_nothing_else_waits() {
        let (tx, rx) = event_channel();
        let big = message(MAX_WAITING + 1);
        assert!(tx.room.wait_for(&big));
        assert!(tx.message(big));
        assert!(rx.recv_timeout(TIMEOUT).is_ok());
        assert_eq!(rx.room.lock().used, 0);
    }
}
