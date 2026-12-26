//! rustauto protocol core: the phone side of the Android Auto Protocol.
//!
//! Layout (each module documents its contract; read `AGENTS.md` first):
//! - [`error`]: the crate's `thiserror` error types.
//! - [`framing`]: AAP frame encode/decode and message reassembly. Pure, no I/O.
//! - [`tls`]: TLS 1.2 server behind a backend trait (rustls now, OpenSSL later).
//! - [`control`]: control channel messages (version, TLS handshake, discovery, ping, bye).
//! - [`av`]: AV channel messages (setup, focus, start/stop, media, ACKs).
//! - [`video`]: sans-I/O video channel state machine and credit window.
//! - [`driver_display`]: the car's second screen, behind the steering wheel.
//! - [`navigation`]: messages about who navigates, the car or the phone.
//! - [`input`]: input channel messages (touch events, key bindings).
//! - [`sensor`]: sensor channel messages (night mode).
//! - [`session`]: the session state machine. Pure, no I/O.
//! - [`events`]: the channel a running session gets messages and commands on.
//! - [`runner`]: blocking loop wiring a [`transport::Transport`] to a [`session::Session`].
//! - [`writer`]: single writer with per-priority plaintext queues; encrypts at write time.
//! - [`transport`]: sole owner of the USB accessory fd; blocking reader and writer threads.

pub mod av;
pub mod control;
pub mod driver_display;
pub mod error;
pub mod events;
pub mod framing;
pub mod input;
pub mod navigation;
pub mod runner;
pub mod sensor;
pub mod session;
pub mod tls;
pub mod transport;
pub mod video;
pub mod video_stats;
mod wire_fields;
pub mod writer;
