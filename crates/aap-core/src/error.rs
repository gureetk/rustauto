//! Error types for `aap-core`.
//!
//! Use `thiserror` enums, one per layer where it helps (framing, TLS,
//! transport), plus a top-level `Error` that wraps them with `#[from]`.
//! No `Box<dyn Error>`, no `unwrap()` on data that came from the head unit:
//! malformed input must become an error, never a panic.

use std::fmt;

use thiserror::Error;

/// Top-level error type for `aap-core`.
#[derive(Debug, Error)]
pub enum Error {
    /// Framing, decoding, splitting, or reassembly error.
    #[error(transparent)]
    Framing(#[from] FramingError),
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
