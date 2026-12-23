//! Error types for `aap-core`.
//!
//! Use `thiserror` enums, one per layer where it helps (framing, TLS,
//! transport), plus a top-level `Error` that wraps them with `#[from]`.
//! No `Box<dyn Error>`, no `unwrap()` on data that came from the head unit:
//! malformed input must become an error, never a panic.

use std::fmt;
use std::io;

use thiserror::Error;

use crate::session::SessionState;
use crate::writer::Priority;

/// Top-level error type for `aap-core`.
#[derive(Debug, Error)]
pub enum Error {
    /// Framing, decoding, splitting, or reassembly error.
    #[error(transparent)]
    Framing(#[from] FramingError),

    /// TLS configuration, identity import, handshake, or record crypto error.
    #[error(transparent)]
    Tls(#[from] TlsError),

    /// Transport, writer queue, or blocking I/O error.
    #[error(transparent)]
    Transport(#[from] TransportError),

    /// Control message decoding or session state machine error.
    #[error(transparent)]
    Session(#[from] SessionError),
}

/// Specific fragment ordering violation observed during message reassembly.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FragmentOrderError {
    /// A `Middle` fragment arrived when no fragmented message was in progress.
    MiddleWithoutFirst,
    /// A `Last` fragment arrived when no fragmented message was in progress.
    LastWithoutFirst,
    /// A `First` fragment arrived while another fragmented message was already in progress.
    FirstWhileInProgress,
    /// A `Single` frame arrived while a fragmented message was already in progress.
    SingleWhileInProgress,
}

impl fmt::Display for FragmentOrderError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::MiddleWithoutFirst => f.write_str("middle fragment without preceding first"),
            Self::LastWithoutFirst => f.write_str("last fragment without preceding first"),
            Self::FirstWhileInProgress => {
                f.write_str("first fragment while another message is in progress")
            }
            Self::SingleWhileInProgress => {
                f.write_str("single frame while a fragmented message is in progress")
            }
        }
    }
}

/// Errors produced while encoding, decoding, splitting, or reassembling AAP frames.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum FramingError {
    /// A single frame payload exceeded the 16-bit wire length limit (65,535 bytes).
    #[error("frame payload length {len} exceeds maximum {max}")]
    PayloadTooLarge {
        /// Actual payload length in bytes.
        len: usize,
        /// Maximum allowed frame payload length in bytes.
        max: usize,
    },

    /// A frame header carried reserved/unknown flag bits outside `0x0F`.
    #[error("unknown frame flags byte: 0x{flags:02x}")]
    UnknownFlags {
        /// Raw flags byte from the wire.
        flags: u8,
    },

    /// A message exceeded the configured maximum size (or `u32::MAX`).
    #[error("message length {len} exceeds maximum {max}")]
    MessageTooLarge {
        /// Declared or actual message length in bytes.
        len: usize,
        /// Maximum allowed message length in bytes.
        max: usize,
    },

    /// Too much was announced in messages on several channels that aren't
    /// complete yet.
    #[error("unfinished messages add up to {len} bytes, more than {max}")]
    TooMuchUnfinished {
        /// Declared length of all unfinished messages in bytes.
        len: usize,
        /// Maximum allowed in bytes.
        max: usize,
    },

    /// A fragment arrived out of order for a channel's current reassembly state.
    #[error("out-of-order fragment on channel {channel}: {kind}")]
    OutOfOrderFragment {
        /// Channel id the fragment arrived on.
        channel: u8,
        /// Specific ordering violation.
        kind: FragmentOrderError,
    },

    /// A continuation fragment's flags disagreed with the `First` fragment of the message.
    #[error(
        "fragment flags mismatch on channel {channel}: expected (control={expected_control}, encrypted={expected_encrypted}), got (control={actual_control}, encrypted={actual_encrypted})"
    )]
    FlagMismatch {
        /// Channel id the fragment arrived on.
        channel: u8,
        /// Control flag from the `First` fragment.
        expected_control: bool,
        /// Encrypted flag from the `First` fragment.
        expected_encrypted: bool,
        /// Control flag from the mismatched fragment.
        actual_control: bool,
        /// Encrypted flag from the mismatched fragment.
        actual_encrypted: bool,
    },

    /// The reassembled payload length did not match `total_len` from the `First` fragment.
    #[error("reassembled length mismatch on channel {channel}: expected {expected}, got {actual}")]
    LengthMismatch {
        /// Channel id of the message.
        channel: u8,
        /// `total_len` declared in the `First` fragment.
        expected: usize,
        /// Actual accumulated or final payload length in bytes.
        actual: usize,
    },

    /// Configured maximum fragment size for splitting was `0` or exceeded 65,535 bytes.
    #[error("invalid max fragment size {size}: must be in 1..={max}")]
    InvalidFragmentSize {
        /// Requested maximum fragment size.
        size: usize,
        /// Upper bound (`MAX_FRAME_PAYLOAD`).
        max: usize,
    },
}

/// Errors produced by the TLS layer (certificate import, backend setup,
/// handshake, encryption, and decryption).
#[derive(Debug, Error)]
pub enum TlsError {
    /// No PEM certificate block was found in the provided certificate bytes.
    #[error("no certificate found in PEM input")]
    NoCertificate,

    /// No PEM private key block was found in the provided key bytes.
    #[error("no private key found in PEM input")]
    NoPrivateKey,

    /// Failed to parse the private key PEM input.
    #[error("failed to parse private key PEM: {0}")]
    PrivateKeyParse(String),

    /// The loaded private key did not expose a public key for certificate matching.
    #[error("private key did not expose a public key for certificate matching")]
    PublicKeyUnavailable,

    /// The imported private key does not match the leaf certificate's public key.
    #[error("private key does not match leaf certificate public key")]
    KeyMismatch,

    /// Failed to parse the certificate PEM or X.509 DER structure.
    #[error("failed to parse certificate: {0}")]
    CertParse(String),

    /// Attempted to construct a TLS backend with zero phone identities.
    #[error("at least one phone identity is required")]
    NoIdentities,

    /// Requested an identity index outside the configured identities list.
    #[error("invalid identity index {index} (configured identities: {count})")]
    InvalidIdentityIndex {
        /// Requested zero-based identity index.
        index: usize,
        /// Total number of configured identities.
        count: usize,
    },

    /// Attempted to encrypt or decrypt application data before the handshake finished.
    #[error("TLS handshake is not complete")]
    HandshakeNotComplete,

    /// Attempted to feed handshake bytes after the handshake already completed.
    #[error("TLS handshake is already complete")]
    HandshakeAlreadyComplete,

    /// Received a fatal TLS alert from the peer.
    #[error("received TLS alert from peer: {description}")]
    Alert {
        /// Alert description reported by the peer (e.g. `BadCertificate`).
        description: String,
    },

    /// The peer closed the TLS session with a `close_notify` alert.
    #[error("peer closed TLS session (close_notify)")]
    CloseNotify,

    /// Underlying `rustls` protocol or crypto error.
    #[error("rustls error: {0}")]
    Rustls(#[from] rustls::Error),

    /// Unexpected in-memory buffer I/O error while driving the TLS state machine.
    #[error("TLS buffer I/O error: {0}")]
    Io(String),
}

/// Errors produced by the single writer and blocking transport layer.
#[derive(Debug, Error)]
pub enum TransportError {
    /// The outgoing queue for `priority` has reached its configured capacity.
    #[error("writer queue full for priority {priority}")]
    QueueFull {
        /// Priority lane whose queue is full.
        priority: Priority,
    },

    /// The writer queue has been closed and will not accept new messages.
    #[error("writer queue is closed")]
    Closed,

    /// An encrypted frame was queued or received with no TLS session installed.
    #[error("no TLS session installed for encrypted frame")]
    NoTlsSession,

    /// A shared lock (TLS slot, writer queue, or event hub) was poisoned.
    #[error("shared transport lock was poisoned")]
    LockPoisoned,

    /// Underlying blocking I/O or thread spawn error.
    #[error("transport I/O error: {0}")]
    Io(#[from] io::Error),

    /// TLS encryption, decryption, or handshake state error.
    #[error(transparent)]
    Tls(#[from] TlsError),

    /// AAP frame encoding, decoding, splitting, or reassembly error.
    #[error(transparent)]
    Framing(#[from] FramingError),

    /// A transport worker thread panicked before completing.
    #[error("transport {thread} thread panicked")]
    ThreadPanicked {
        /// Name of the panicked worker thread (`"reader"` or `"writer"`).
        thread: &'static str,
    },
}

/// Errors produced by control message decoding and the session state machine.
#[derive(Debug, Error)]
pub enum SessionError {
    /// Received a valid message that is not allowed in the current session state.
    #[error("unexpected message 0x{id:04x} in state {state}")]
    UnexpectedMessage {
        /// Session state when the message arrived.
        state: SessionState,
        /// Big-endian 16-bit AAP message id.
        id: u16,
    },

    /// Received a plaintext message after TLS encryption became mandatory.
    #[error("unencrypted message 0x{id:04x} on channel {channel} in state {state}")]
    UnencryptedMessage {
        /// Session state when the message arrived.
        state: SessionState,
        /// Channel id the message arrived on.
        channel: u8,
        /// Big-endian 16-bit AAP message id.
        id: u16,
    },

    /// Failed to decode a message id, raw integer fields, or protobuf payload.
    #[error("message decode error{}: {detail}", FormatOptMsgId(*.id))]
    Decode {
        /// 16-bit message id, if at least 2 bytes were present.
        id: Option<u16>,
        /// Human-readable decode failure reason.
        detail: String,
    },

    /// Attempted to submit a video frame before the video channel started or while unfocused.
    #[error("video channel is not ready to accept frames")]
    VideoNotReady,

    /// Attempted to submit a video frame when all `max_unacked` credits are already in flight.
    #[error("video credit window is full ({in_flight}/{max_unacked} frames in flight)")]
    VideoWindowFull {
        /// Frames currently awaiting acknowledgement.
        in_flight: u32,
        /// Maximum unacknowledged frames allowed by the head unit.
        max_unacked: u32,
    },

    /// Underlying TLS layer error.
    #[error(transparent)]
    Tls(#[from] TlsError),

    /// Underlying transport or writer queue error.
    #[error(transparent)]
    Transport(#[from] TransportError),
}

struct FormatOptMsgId(Option<u16>);

impl fmt::Display for FormatOptMsgId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self.0 {
            Some(id) => write!(f, " (id 0x{id:04x})"),
            None => Ok(()),
        }
    }
}
