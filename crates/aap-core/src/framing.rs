//! AAP frame encoding, decoding and message reassembly. Pure code, no I/O.
//!
//! Wire format, one frame:
//! - byte 0: channel id
//! - byte 1: flags. Bits 0-1 give the fragment kind (`0b11` single,
//!   `0b01` first, `0b00` middle, `0b10` last), `0x04` marks a control
//!   message on a non-control channel, `0x08` marks an encrypted payload.
//! - bytes 2-3: payload length, big-endian u16
//! - bytes 4-7: only on a *first* fragment, total message length, big-endian u32
//! - payload
//!
//! Requirements:
//! - Model the fragment kind as an enum (e.g. `Single`, `First { total_len }`,
//!   `Middle`, `Last`) so the flags and header length can never disagree.
//! - Never truncate with `as u16`. A payload over 65,535 bytes is an error
//!   (or is split before it gets here).
//! - The decoder is a stream decoder: feed it bytes from 16 KB reads and it
//!   yields whole frames. A frame can span reads, and one read can hold
//!   several frames.
//! - The reassembler joins fragments per channel and caps the total length
//!   it will buffer, so a hostile `total_len` can't exhaust memory.
//! - Each encoded frame is written with its own `write()` call. Never
//!   coalesce frames into one write.
//! - Unit tests for every fragment kind, plus the `fuzz/` target must run
//!   the decoder and reassembler on arbitrary bytes without panicking.

use std::collections::HashMap;

use bytes::{Buf, BufMut, Bytes, BytesMut};

use crate::error::{FragmentOrderError, FramingError};

/// Maximum payload size of a single AAP frame (`u16::MAX`, 65,535 bytes).
pub const MAX_FRAME_PAYLOAD: usize = u16::MAX as usize;

/// Default maximum payload bytes per fragment when splitting a message.
///
/// Matches the 16 KB USB accessory request buffer size.
pub const DEFAULT_MAX_FRAGMENT_SIZE: usize = 16_384;

/// Default maximum reassembled message size (1 MiB).
pub const DEFAULT_MAX_MESSAGE_SIZE: usize = 1024 * 1024;

const BASE_HEADER_LEN: usize = 4;
const FIRST_HEADER_LEN: usize = 8;

/// Upper bound on initial `BytesMut` pre-allocation when a `First` fragment
/// arrives, so a small frame declaring a large `total_len` cannot force a
/// large allocation before the bytes actually arrive.
const INITIAL_REASSEMBLY_CAP: usize = 65_536;

/// Wire-format bit positions for the flags byte.
pub(crate) mod wire_flags {
    pub const FRAG_FIRST_BIT: u8 = 0b0000_0001;
    pub const FRAG_LAST_BIT: u8 = 0b0000_0010;
    pub const CONTROL_BIT: u8 = 0b0000_0100;
    pub const ENCRYPTED_BIT: u8 = 0b0000_1000;
    pub const VALID_MASK: u8 = FRAG_FIRST_BIT | FRAG_LAST_BIT | CONTROL_BIT | ENCRYPTED_BIT;
}

/// Fragment position of an AAP frame within a message.
///
/// Modeling the fragment kind as an enum ensures the fragment flag bits
/// (`0b00`..=`0b11`) and the presence of the 4-byte `total_len` header field
/// can never disagree.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameKind {
    /// Complete message in a single frame (`0b11`).
    Single,
    /// First fragment of a multi-frame message (`0b01`), carrying the total
    /// reassembled message length in bytes.
    First {
        /// Total length of the complete message across all fragments.
        total_len: u32,
    },
    /// Intermediate fragment of a multi-frame message (`0b00`).
    Middle,
    /// Final fragment of a multi-frame message (`0b10`).
    Last,
}

impl FrameKind {
    /// Returns the wire header length in bytes for this frame kind.
    #[must_use]
    pub const fn header_len(self) -> usize {
        match self {
            Self::First { .. } => FIRST_HEADER_LEN,
            Self::Single | Self::Middle | Self::Last => BASE_HEADER_LEN,
        }
    }

    const fn fragment_bits(self) -> u8 {
        match self {
            Self::Middle => 0,
            Self::First { .. } => wire_flags::FRAG_FIRST_BIT,
            Self::Last => wire_flags::FRAG_LAST_BIT,
            Self::Single => wire_flags::FRAG_FIRST_BIT | wire_flags::FRAG_LAST_BIT,
        }
    }
}

/// Non-fragment flags carried on an AAP frame or reassembled message.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct MessageFlags {
    /// Marks a control message on a non-control channel (`0x04`).
    pub control: bool,
    /// Marks an encrypted payload (`0x08`).
    pub encrypted: bool,
}

impl MessageFlags {
    /// Creates a new [`MessageFlags`] value.
    #[must_use]
    pub const fn new(control: bool, encrypted: bool) -> Self {
        Self { control, encrypted }
    }

    const fn to_wire_bits(self) -> u8 {
        let mut bits = 0u8;
        if self.control {
            bits |= wire_flags::CONTROL_BIT;
        }
        if self.encrypted {
            bits |= wire_flags::ENCRYPTED_BIT;
        }
        bits
    }
}

/// A single AAP wire frame.
///
/// The `encrypted` flag is carried through as metadata; this layer performs no
/// encryption or decryption.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    /// Logical channel identifier.
    pub channel: u8,
    /// Fragment position (and total message length for `First` fragments).
    pub kind: FrameKind,
    /// Marks a control message on a non-control channel (`0x04`).
    pub control: bool,
    /// Marks an encrypted payload (`0x08`).
    pub encrypted: bool,
    /// Frame payload bytes (at most [`MAX_FRAME_PAYLOAD`] bytes on the wire).
    pub payload: Bytes,
}

impl Frame {
    /// Returns the non-fragment flags of this frame.
    #[must_use]
    pub const fn flags(&self) -> MessageFlags {
        MessageFlags {
            control: self.control,
            encrypted: self.encrypted,
        }
    }

    /// Encodes this frame into a single contiguous buffer suitable for one
    /// `write()` call.
    ///
    /// Returns [`FramingError::PayloadTooLarge`] if `self.payload.len()`
    /// exceeds [`MAX_FRAME_PAYLOAD`] (65,535 bytes).
    pub fn encode(&self) -> Result<Bytes, FramingError> {
        let payload_len =
            u16::try_from(self.payload.len()).map_err(|_| FramingError::PayloadTooLarge {
                len: self.payload.len(),
                max: MAX_FRAME_PAYLOAD,
            })?;

        let header_len = self.kind.header_len();
        let total_wire_len = header_len.saturating_add(self.payload.len());
        let mut buf = BytesMut::with_capacity(total_wire_len);

        let flags_byte = self.kind.fragment_bits() | self.flags().to_wire_bits();
        buf.put_u8(self.channel);
        buf.put_u8(flags_byte);
        buf.put_u16(payload_len);
        if let FrameKind::First { total_len } = self.kind {
            buf.put_u32(total_len);
        }
        buf.put_slice(&self.payload);

        Ok(buf.freeze())
    }
}

/// Streaming decoder that turns arbitrary byte chunks into complete [`Frame`]s.
///
/// Handles frames split across pushes (including headers split mid-way) and
/// multiple frames coalesced into a single push.
#[derive(Debug, Default)]
pub struct FrameDecoder {
    buf: BytesMut,
}

impl FrameDecoder {
    /// Creates an empty [`FrameDecoder`].
    #[must_use]
    pub fn new() -> Self {
        Self {
            buf: BytesMut::new(),
        }
    }

    /// Appends incoming wire bytes to the decoder's internal buffer.
    pub fn push(&mut self, bytes: &[u8]) {
        self.buf.extend_from_slice(bytes);
    }

    /// Returns the number of unconsumed bytes currently buffered.
    #[must_use]
    pub fn buffered_len(&self) -> usize {
        self.buf.len()
    }

    /// Drops all buffered bytes, resetting the decoder state.
    pub fn clear(&mut self) {
        self.buf.clear();
    }

    /// Attempts to decode the next complete frame from the buffer.
    ///
    /// - Returns `Ok(Some(frame))` when a full frame is available.
    /// - Returns `Ok(None)` when more bytes are needed.
    /// - Returns `Err(FramingError)` if the buffered header is invalid.
    pub fn next_frame(&mut self) -> Result<Option<Frame>, FramingError> {
        let Some(base_header) = self.buf.get(..BASE_HEADER_LEN) else {
            return Ok(None);
        };
        let [channel, raw_flags, len_hi, len_lo] = match base_header {
            [c, f, hi, lo] => [*c, *f, *hi, *lo],
            _ => return Ok(None),
        };

        if raw_flags & !wire_flags::VALID_MASK != 0 {
            return Err(FramingError::UnknownFlags { flags: raw_flags });
        }

        let control = (raw_flags & wire_flags::CONTROL_BIT) != 0;
        let encrypted = (raw_flags & wire_flags::ENCRYPTED_BIT) != 0;
        let is_first_bit = (raw_flags & wire_flags::FRAG_FIRST_BIT) != 0;
        let is_last_bit = (raw_flags & wire_flags::FRAG_LAST_BIT) != 0;

        let payload_len = usize::from(u16::from_be_bytes([len_hi, len_lo]));

        let kind = match (is_first_bit, is_last_bit) {
            (false, false) => FrameKind::Middle,
            (false, true) => FrameKind::Last,
            (true, true) => FrameKind::Single,
            (true, false) => {
                let Some(total_len_slice) = self.buf.get(BASE_HEADER_LEN..FIRST_HEADER_LEN) else {
                    return Ok(None);
                };
                let total_len = match total_len_slice {
                    [b0, b1, b2, b3] => u32::from_be_bytes([*b0, *b1, *b2, *b3]),
                    _ => return Ok(None),
                };
                FrameKind::First { total_len }
            }
        };

        let header_len = kind.header_len();
        let frame_len = header_len.saturating_add(payload_len);
        if self.buf.len() < frame_len {
            return Ok(None);
        }

        self.buf.advance(header_len);
        let payload = self.buf.split_to(payload_len).freeze();

        Ok(Some(Frame {
            channel,
            kind,
            control,
            encrypted,
            payload,
        }))
    }
}

/// A complete reassembled AAP message.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Message {
    /// Logical channel identifier.
    pub channel: u8,
    /// Non-fragment message flags (`control`, `encrypted`).
    pub flags: MessageFlags,
    /// Complete message payload bytes.
    pub payload: Bytes,
}

#[derive(Debug)]
struct InProgress {
    flags: MessageFlags,
    expected_len: usize,
    buf: BytesMut,
}

/// Per-channel reassembler that turns incoming [`Frame`]s into complete [`Message`]s.
///
/// Caps the maximum message size it will accept so a hostile `total_len`
/// cannot exhaust memory.
#[derive(Debug)]
pub struct Reassembler {
    max_message_size: usize,
    channels: HashMap<u8, InProgress>,
}

impl Default for Reassembler {
    fn default() -> Self {
        Self::new(DEFAULT_MAX_MESSAGE_SIZE)
    }
}

impl Reassembler {
    /// Creates a new [`Reassembler`] that rejects any message larger than
    /// `max_message_size` bytes, and more than twice that in unfinished
    /// messages on different channels.
    #[must_use]
    pub fn new(max_message_size: usize) -> Self {
        Self {
            max_message_size,
            channels: HashMap::new(),
        }
    }

    /// Returns the configured maximum message size in bytes.
    #[must_use]
    pub const fn max_message_size(&self) -> usize {
        self.max_message_size
    }

    /// Drops any in-progress fragmented message for `channel`.
    pub fn clear_channel(&mut self, channel: u8) {
        self.channels.remove(&channel);
    }

    /// Drops all in-progress fragmented messages across all channels.
    pub fn clear(&mut self) {
        self.channels.clear();
    }

    /// Feeds one decoded [`Frame`] into the reassembler.
    ///
    /// Returns `Ok(Some(message))` when a complete message finishes, `Ok(None)`
    /// when more fragments are expected, or `Err(FramingError)` if the frame
    /// violates the configured size cap, fragment ordering, flag consistency,
    /// or declared `total_len`.
    pub fn push(&mut self, frame: Frame) -> Result<Option<Message>, FramingError> {
        let channel = frame.channel;
        let flags = frame.flags();

        match frame.kind {
            FrameKind::Single => {
                if self.channels.remove(&channel).is_some() {
                    return Err(FramingError::OutOfOrderFragment {
                        channel,
                        kind: FragmentOrderError::SingleWhileInProgress,
                    });
                }
                if frame.payload.len() > self.max_message_size {
                    return Err(FramingError::MessageTooLarge {
                        len: frame.payload.len(),
                        max: self.max_message_size,
                    });
                }
                Ok(Some(Message {
                    channel,
                    flags,
                    payload: frame.payload,
                }))
            }
            FrameKind::First { total_len } => {
                if self.channels.remove(&channel).is_some() {
                    return Err(FramingError::OutOfOrderFragment {
                        channel,
                        kind: FragmentOrderError::FirstWhileInProgress,
                    });
                }

                let expected_len =
                    usize::try_from(total_len).map_err(|_| FramingError::MessageTooLarge {
                        len: usize::MAX,
                        max: self.max_message_size,
                    })?;

                if expected_len > self.max_message_size {
                    return Err(FramingError::MessageTooLarge {
                        len: expected_len,
                        max: self.max_message_size,
                    });
                }

                let unfinished = self.channels.values().fold(expected_len, |sum, entry| {
                    sum.saturating_add(entry.expected_len)
                });
                let max_unfinished = self.max_message_size.saturating_mul(2);
                if unfinished > max_unfinished {
                    return Err(FramingError::TooMuchUnfinished {
                        len: unfinished,
                        max: max_unfinished,
                    });
                }

                if frame.payload.len() > expected_len {
                    return Err(FramingError::LengthMismatch {
                        channel,
                        expected: expected_len,
                        actual: frame.payload.len(),
                    });
                }

                let initial_cap = expected_len
                    .min(INITIAL_REASSEMBLY_CAP)
                    .max(frame.payload.len());
                let mut buf = BytesMut::with_capacity(initial_cap);
                buf.extend_from_slice(&frame.payload);

                self.channels.insert(
                    channel,
                    InProgress {
                        flags,
                        expected_len,
                        buf,
                    },
                );
                Ok(None)
            }
            FrameKind::Middle => {
                let Some(entry) = self.channels.get_mut(&channel) else {
                    return Err(FramingError::OutOfOrderFragment {
                        channel,
                        kind: FragmentOrderError::MiddleWithoutFirst,
                    });
                };

                if entry.flags != flags {
                    let expected = entry.flags;
                    self.channels.remove(&channel);
                    return Err(FramingError::FlagMismatch {
                        channel,
                        expected_control: expected.control,
                        expected_encrypted: expected.encrypted,
                        actual_control: flags.control,
                        actual_encrypted: flags.encrypted,
                    });
                }

                let new_len = entry.buf.len().saturating_add(frame.payload.len());
                if new_len > entry.expected_len {
                    let expected = entry.expected_len;
                    self.channels.remove(&channel);
                    return Err(FramingError::LengthMismatch {
                        channel,
                        expected,
                        actual: new_len,
                    });
                }

                entry.buf.extend_from_slice(&frame.payload);
                Ok(None)
            }
            FrameKind::Last => {
                let Some(mut entry) = self.channels.remove(&channel) else {
                    return Err(FramingError::OutOfOrderFragment {
                        channel,
                        kind: FragmentOrderError::LastWithoutFirst,
                    });
                };

                if entry.flags != flags {
                    return Err(FramingError::FlagMismatch {
                        channel,
                        expected_control: entry.flags.control,
                        expected_encrypted: entry.flags.encrypted,
                        actual_control: flags.control,
                        actual_encrypted: flags.encrypted,
                    });
                }

                let actual = entry.buf.len().saturating_add(frame.payload.len());
                if actual != entry.expected_len {
                    return Err(FramingError::LengthMismatch {
                        channel,
                        expected: entry.expected_len,
                        actual,
                    });
                }

                entry.buf.extend_from_slice(&frame.payload);
                Ok(Some(Message {
                    channel,
                    flags: entry.flags,
                    payload: entry.buf.freeze(),
                }))
            }
        }
    }
}

/// Splits a message payload into AAP frames using [`DEFAULT_MAX_FRAGMENT_SIZE`]
/// (16,384 bytes per fragment).
pub fn split_message(
    channel: u8,
    flags: MessageFlags,
    payload: Bytes,
) -> Result<Vec<Frame>, FramingError> {
    split_message_with_max_size(channel, flags, payload, DEFAULT_MAX_FRAGMENT_SIZE)
}

/// Splits a message payload into one or more AAP frames, each carrying at most
/// `max_fragment_size` payload bytes.
///
/// - Payloads up to `max_fragment_size` bytes (including empty payloads) yield
///   a single [`FrameKind::Single`] frame.
/// - Larger payloads yield [`FrameKind::First`], zero or more
///   [`FrameKind::Middle`], and [`FrameKind::Last`].
///
/// Returns [`FramingError::InvalidFragmentSize`] if `max_fragment_size` is `0`
/// or exceeds [`MAX_FRAME_PAYLOAD`], or [`FramingError::MessageTooLarge`] if
/// `payload.len()` exceeds `u32::MAX`.
pub fn split_message_with_max_size(
    channel: u8,
    flags: MessageFlags,
    payload: Bytes,
    max_fragment_size: usize,
) -> Result<Vec<Frame>, FramingError> {
    if max_fragment_size == 0 || max_fragment_size > MAX_FRAME_PAYLOAD {
        return Err(FramingError::InvalidFragmentSize {
            size: max_fragment_size,
            max: MAX_FRAME_PAYLOAD,
        });
    }

    let total = payload.len();
    if total <= max_fragment_size {
        return Ok(vec![Frame {
            channel,
            kind: FrameKind::Single,
            control: flags.control,
            encrypted: flags.encrypted,
            payload,
        }]);
    }

    let total_len = u32::try_from(total).map_err(|_| FramingError::MessageTooLarge {
        len: total,
        max: usize::try_from(u32::MAX).unwrap_or(usize::MAX),
    })?;

    let frame_count = total.div_ceil(max_fragment_size);
    let mut frames = Vec::with_capacity(frame_count);
    let mut offset = 0usize;

    while offset < total {
        let end = offset.saturating_add(max_fragment_size).min(total);
        let kind = if offset == 0 {
            FrameKind::First { total_len }
        } else if end == total {
            FrameKind::Last
        } else {
            FrameKind::Middle
        };

        frames.push(Frame {
            channel,
            kind,
            control: flags.control,
            encrypted: flags.encrypted,
            payload: payload.slice(offset..end),
        });
        offset = end;
    }

    Ok(frames)
}

#[cfg(test)]
mod tests {
    use proptest::prelude::*;

    use super::*;
    use crate::error::Error;

    fn decode_one(wire: &[u8]) -> Result<Option<Frame>, FramingError> {
        let mut decoder = FrameDecoder::new();
        decoder.push(wire);
        let frame = decoder.next_frame()?;
        assert_eq!(decoder.buffered_len(), 0);
        Ok(frame)
    }

    #[test]
    fn encode_decode_single_frame_wire_layout() {
        let frame = Frame {
            channel: 3,
            kind: FrameKind::Single,
            control: false,
            encrypted: false,
            payload: Bytes::from_static(b"hello"),
        };

        let wire = frame.encode().expect("single frame encodes");
        assert_eq!(
            &wire[..],
            &[3, 0x03, 0x00, 0x05, b'h', b'e', b'l', b'l', b'o']
        );

        let decoded = decode_one(&wire).expect("decodes").expect("complete frame");
        assert_eq!(decoded, frame);
    }

    #[test]
    fn encode_decode_first_frame_wire_layout() {
        let frame = Frame {
            channel: 7,
            kind: FrameKind::First {
                total_len: 0x0102_0304,
            },
            control: true,
            encrypted: true,
            payload: Bytes::from_static(&[0xAA, 0xBB]),
        };

        let wire = frame.encode().expect("first frame encodes");
        assert_eq!(
            &wire[..],
            &[
                7,
                0x01 | 0x04 | 0x08,
                0x00,
                0x02,
                0x01,
                0x02,
                0x03,
                0x04,
                0xAA,
                0xBB,
            ]
        );

        let decoded = decode_one(&wire).expect("decodes").expect("complete frame");
        assert_eq!(decoded, frame);
    }

    #[test]
    fn encode_decode_middle_frame_wire_layout() {
        let frame = Frame {
            channel: 2,
            kind: FrameKind::Middle,
            control: true,
            encrypted: false,
            payload: Bytes::from_static(&[1, 2, 3]),
        };

        let wire = frame.encode().expect("middle frame encodes");
        assert_eq!(&wire[..], &[2, 0x04, 0x00, 0x03, 1, 2, 3]);

        let decoded = decode_one(&wire).expect("decodes").expect("complete frame");
        assert_eq!(decoded, frame);
    }

    #[test]
    fn encode_decode_last_frame_wire_layout() {
        let frame = Frame {
            channel: 9,
            kind: FrameKind::Last,
            control: false,
            encrypted: true,
            payload: Bytes::from_static(&[0xFF]),
        };

        let wire = frame.encode().expect("last frame encodes");
        assert_eq!(&wire[..], &[9, 0x02 | 0x08, 0x00, 0x01, 0xFF]);

        let decoded = decode_one(&wire).expect("decodes").expect("complete frame");
        assert_eq!(decoded, frame);
    }

    #[test]
    fn encode_decode_empty_payload_all_kinds() {
        let kinds = [
            FrameKind::Single,
            FrameKind::First { total_len: 0 },
            FrameKind::Middle,
            FrameKind::Last,
        ];
        for kind in kinds {
            let frame = Frame {
                channel: 0,
                kind,
                control: false,
                encrypted: false,
                payload: Bytes::new(),
            };
            let wire = frame.encode().expect("empty payload encodes");
            assert_eq!(wire.len(), kind.header_len());
            let decoded = decode_one(&wire).expect("decodes").expect("complete frame");
            assert_eq!(decoded, frame);
        }
    }

    #[test]
    fn payload_65535_boundary() {
        let max_payload = Bytes::from(vec![0x5A; MAX_FRAME_PAYLOAD]);
        let frame = Frame {
            channel: 4,
            kind: FrameKind::Single,
            control: false,
            encrypted: true,
            payload: max_payload,
        };

        let wire = frame.encode().expect("65,535-byte payload encodes");
        assert_eq!(wire.len(), BASE_HEADER_LEN + MAX_FRAME_PAYLOAD);
        assert_eq!(wire.get(2..4), Some(&[0xFF, 0xFF][..]));

        let decoded = decode_one(&wire).expect("decodes").expect("complete frame");
        assert_eq!(decoded, frame);

        let oversized = Frame {
            channel: 4,
            kind: FrameKind::Single,
            control: false,
            encrypted: false,
            payload: Bytes::from(vec![0u8; MAX_FRAME_PAYLOAD + 1]),
        };
        assert_eq!(
            oversized.encode(),
            Err(FramingError::PayloadTooLarge {
                len: MAX_FRAME_PAYLOAD + 1,
                max: MAX_FRAME_PAYLOAD,
            })
        );
    }

    #[test]
    fn decoder_handles_byte_by_byte_splits_including_first_header() {
        let frame = Frame {
            channel: 5,
            kind: FrameKind::First { total_len: 100 },
            control: true,
            encrypted: false,
            payload: Bytes::from_static(b"abcdef"),
        };
        let wire = frame.encode().expect("encodes");
        let mut decoder = FrameDecoder::new();

        // Push empty slice first.
        decoder.push(&[]);
        assert_eq!(decoder.next_frame(), Ok(None));

        // Push every byte except the last one; decoder must always ask for more.
        let split_point = wire.len() - 1;
        for byte in &wire[..split_point] {
            decoder.push(&[*byte]);
            assert_eq!(decoder.next_frame(), Ok(None));
        }

        // Push final byte; frame completes.
        decoder.push(&wire[split_point..]);
        assert_eq!(decoder.next_frame(), Ok(Some(frame)));
        assert_eq!(decoder.next_frame(), Ok(None));
        assert_eq!(decoder.buffered_len(), 0);
    }

    #[test]
    fn decoder_handles_multiple_coalesced_frames_in_one_push() {
        let frames = vec![
            Frame {
                channel: 0,
                kind: FrameKind::Single,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"one"),
            },
            Frame {
                channel: 1,
                kind: FrameKind::First { total_len: 9 },
                control: false,
                encrypted: true,
                payload: Bytes::from_static(b"two"),
            },
            Frame {
                channel: 1,
                kind: FrameKind::Middle,
                control: false,
                encrypted: true,
                payload: Bytes::from_static(b"thr"),
            },
            Frame {
                channel: 1,
                kind: FrameKind::Last,
                control: false,
                encrypted: true,
                payload: Bytes::from_static(b"eee"),
            },
        ];

        let mut coalesced = BytesMut::new();
        for f in &frames {
            coalesced.extend_from_slice(&f.encode().expect("encodes"));
        }

        let mut decoder = FrameDecoder::new();
        decoder.push(&coalesced);

        let mut decoded = Vec::new();
        while let Some(f) = decoder.next_frame().expect("decodes") {
            decoded.push(f);
        }

        assert_eq!(decoded, frames);
        assert_eq!(decoder.buffered_len(), 0);
    }

    #[test]
    fn decoder_rejects_unknown_flag_bits() {
        for bad_flags in [0x10u8, 0x20, 0x40, 0x80, 0xF3, 0xFF] {
            let mut decoder = FrameDecoder::new();
            decoder.push(&[0, bad_flags, 0, 0]);
            assert_eq!(
                decoder.next_frame(),
                Err(FramingError::UnknownFlags { flags: bad_flags })
            );
            decoder.clear();
            assert_eq!(decoder.buffered_len(), 0);
        }
    }

    #[test]
    fn reassembler_round_trip_with_interleaved_channels() {
        let mut reassembler = Reassembler::new(1024);

        let ch1_frames = split_message_with_max_size(
            1,
            MessageFlags::new(false, true),
            Bytes::from_static(b"abcdefghij"),
            4,
        )
        .expect("splits ch1");
        assert_eq!(ch1_frames.len(), 3);

        let ch2_frames = split_message_with_max_size(
            2,
            MessageFlags::new(true, false),
            Bytes::from_static(b"0123456"),
            4,
        )
        .expect("splits ch2");
        assert_eq!(ch2_frames.len(), 2);

        assert_eq!(reassembler.push(ch1_frames[0].clone()), Ok(None));
        assert_eq!(reassembler.push(ch2_frames[0].clone()), Ok(None));
        assert_eq!(reassembler.push(ch1_frames[1].clone()), Ok(None));

        let msg2 = reassembler
            .push(ch2_frames[1].clone())
            .expect("ch2 completes")
            .expect("ch2 message");
        assert_eq!(
            msg2,
            Message {
                channel: 2,
                flags: MessageFlags::new(true, false),
                payload: Bytes::from_static(b"0123456"),
            }
        );

        let msg1 = reassembler
            .push(ch1_frames[2].clone())
            .expect("ch1 completes")
            .expect("ch1 message");
        assert_eq!(
            msg1,
            Message {
                channel: 1,
                flags: MessageFlags::new(false, true),
                payload: Bytes::from_static(b"abcdefghij"),
            }
        );
    }

    #[test]
    fn reassembler_rejects_total_len_over_max() {
        let mut reassembler = Reassembler::new(100);
        let first = Frame {
            channel: 1,
            kind: FrameKind::First { total_len: 101 },
            control: false,
            encrypted: false,
            payload: Bytes::from_static(b"abc"),
        };
        assert_eq!(
            reassembler.push(first),
            Err(FramingError::MessageTooLarge { len: 101, max: 100 })
        );

        let huge_single = Frame {
            channel: 1,
            kind: FrameKind::Single,
            control: false,
            encrypted: false,
            payload: Bytes::from(vec![0u8; 101]),
        };
        assert_eq!(
            reassembler.push(huge_single),
            Err(FramingError::MessageTooLarge { len: 101, max: 100 })
        );
    }

    #[test]
    fn reassembler_limits_unfinished_messages_across_channels() {
        let first = |channel, total_len| Frame {
            channel,
            kind: FrameKind::First { total_len },
            control: false,
            encrypted: false,
            payload: Bytes::from_static(b"x"),
        };
        let mut reassembler = Reassembler::new(100);
        assert_eq!(reassembler.push(first(1, 100)), Ok(None));
        assert_eq!(reassembler.push(first(2, 90)), Ok(None));
        assert_eq!(
            reassembler.push(first(3, 11)),
            Err(FramingError::TooMuchUnfinished { len: 201, max: 200 })
        );
        // One that's finished or dropped makes room.
        reassembler.clear_channel(1);
        assert_eq!(reassembler.push(first(3, 11)), Ok(None));
    }

    #[test]
    fn reassembler_rejects_out_of_order_fragments() {
        let mut reassembler = Reassembler::new(1024);

        // Middle without First.
        assert_eq!(
            reassembler.push(Frame {
                channel: 2,
                kind: FrameKind::Middle,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"x"),
            }),
            Err(FramingError::OutOfOrderFragment {
                channel: 2,
                kind: FragmentOrderError::MiddleWithoutFirst,
            })
        );

        // Last without First.
        assert_eq!(
            reassembler.push(Frame {
                channel: 2,
                kind: FrameKind::Last,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"x"),
            }),
            Err(FramingError::OutOfOrderFragment {
                channel: 2,
                kind: FragmentOrderError::LastWithoutFirst,
            })
        );

        // First while already in progress.
        assert_eq!(
            reassembler.push(Frame {
                channel: 2,
                kind: FrameKind::First { total_len: 10 },
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"12345"),
            }),
            Ok(None)
        );
        assert_eq!(
            reassembler.push(Frame {
                channel: 2,
                kind: FrameKind::First { total_len: 10 },
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"abcde"),
            }),
            Err(FramingError::OutOfOrderFragment {
                channel: 2,
                kind: FragmentOrderError::FirstWhileInProgress,
            })
        );

        // Single while already in progress.
        assert_eq!(
            reassembler.push(Frame {
                channel: 2,
                kind: FrameKind::First { total_len: 10 },
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"12345"),
            }),
            Ok(None)
        );
        assert_eq!(
            reassembler.push(Frame {
                channel: 2,
                kind: FrameKind::Single,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"solo"),
            }),
            Err(FramingError::OutOfOrderFragment {
                channel: 2,
                kind: FragmentOrderError::SingleWhileInProgress,
            })
        );

        // Channel recovered cleanly after error.
        let ok_msg = reassembler
            .push(Frame {
                channel: 2,
                kind: FrameKind::Single,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"clean"),
            })
            .expect("channel recovers")
            .expect("complete");
        assert_eq!(ok_msg.payload, Bytes::from_static(b"clean"));
    }

    #[test]
    fn reassembler_rejects_length_mismatches() {
        let mut reassembler = Reassembler::new(1024);

        // First payload alone exceeds declared total_len.
        assert_eq!(
            reassembler.push(Frame {
                channel: 3,
                kind: FrameKind::First { total_len: 2 },
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"abc"),
            }),
            Err(FramingError::LengthMismatch {
                channel: 3,
                expected: 2,
                actual: 3,
            })
        );

        // Middle pushes accumulated length past declared total_len.
        assert_eq!(
            reassembler.push(Frame {
                channel: 3,
                kind: FrameKind::First { total_len: 5 },
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"abc"),
            }),
            Ok(None)
        );
        assert_eq!(
            reassembler.push(Frame {
                channel: 3,
                kind: FrameKind::Middle,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"def"),
            }),
            Err(FramingError::LengthMismatch {
                channel: 3,
                expected: 5,
                actual: 6,
            })
        );

        // Last ends shorter than total_len.
        assert_eq!(
            reassembler.push(Frame {
                channel: 3,
                kind: FrameKind::First { total_len: 10 },
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"abc"),
            }),
            Ok(None)
        );
        assert_eq!(
            reassembler.push(Frame {
                channel: 3,
                kind: FrameKind::Last,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"def"),
            }),
            Err(FramingError::LengthMismatch {
                channel: 3,
                expected: 10,
                actual: 6,
            })
        );

        // Last ends longer than total_len.
        assert_eq!(
            reassembler.push(Frame {
                channel: 3,
                kind: FrameKind::First { total_len: 5 },
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"abc"),
            }),
            Ok(None)
        );
        assert_eq!(
            reassembler.push(Frame {
                channel: 3,
                kind: FrameKind::Last,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"def"),
            }),
            Err(FramingError::LengthMismatch {
                channel: 3,
                expected: 5,
                actual: 6,
            })
        );
    }

    #[test]
    fn reassembler_rejects_flag_mismatch_between_fragments() {
        let mut reassembler = Reassembler::new(1024);
        assert_eq!(
            reassembler.push(Frame {
                channel: 4,
                kind: FrameKind::First { total_len: 6 },
                control: false,
                encrypted: true,
                payload: Bytes::from_static(b"abc"),
            }),
            Ok(None)
        );
        assert_eq!(
            reassembler.push(Frame {
                channel: 4,
                kind: FrameKind::Last,
                control: false,
                encrypted: false,
                payload: Bytes::from_static(b"def"),
            }),
            Err(FramingError::FlagMismatch {
                channel: 4,
                expected_control: false,
                expected_encrypted: true,
                actual_control: false,
                actual_encrypted: false,
            })
        );
    }

    #[test]
    fn split_message_default_and_boundaries() {
        let flags = MessageFlags::new(false, true);

        // Empty -> single frame.
        let empty = split_message(0, flags, Bytes::new()).expect("splits empty");
        assert_eq!(empty.len(), 1);
        assert_eq!(empty[0].kind, FrameKind::Single);
        assert!(empty[0].payload.is_empty());

        // Exactly DEFAULT_MAX_FRAGMENT_SIZE (16,384) -> single frame.
        let exact = split_message(0, flags, Bytes::from(vec![1u8; DEFAULT_MAX_FRAGMENT_SIZE]))
            .expect("splits exact default");
        assert_eq!(exact.len(), 1);
        assert_eq!(exact[0].kind, FrameKind::Single);
        assert_eq!(exact[0].payload.len(), DEFAULT_MAX_FRAGMENT_SIZE);

        // One byte over default -> First + Last.
        let over = split_message(
            0,
            flags,
            Bytes::from(vec![2u8; DEFAULT_MAX_FRAGMENT_SIZE + 1]),
        )
        .expect("splits over default");
        assert_eq!(over.len(), 2);
        assert_eq!(
            over[0].kind,
            FrameKind::First {
                total_len: u32::try_from(DEFAULT_MAX_FRAGMENT_SIZE + 1).expect("fits in u32"),
            }
        );
        assert_eq!(over[0].payload.len(), DEFAULT_MAX_FRAGMENT_SIZE);
        assert_eq!(over[1].kind, FrameKind::Last);
        assert_eq!(over[1].payload.len(), 1);

        // 65,536 bytes split at MAX_FRAME_PAYLOAD (65,535) -> First(65,535) + Last(1).
        let big_payload = Bytes::from(vec![0x77; MAX_FRAME_PAYLOAD + 1]);
        let big_frames =
            split_message_with_max_size(6, flags, big_payload.clone(), MAX_FRAME_PAYLOAD)
                .expect("splits 65,536 bytes");
        assert_eq!(big_frames.len(), 2);
        let mut decoder = FrameDecoder::new();
        let mut reassembler = Reassembler::default();
        for f in big_frames {
            decoder.push(&f.encode().expect("encodes"));
        }
        let mut out = None;
        while let Some(f) = decoder.next_frame().expect("decodes") {
            out = reassembler.push(f).expect("reassembles");
        }
        assert_eq!(
            out,
            Some(Message {
                channel: 6,
                flags,
                payload: big_payload,
            })
        );

        // Invalid fragment sizes.
        assert_eq!(
            split_message_with_max_size(0, flags, Bytes::new(), 0),
            Err(FramingError::InvalidFragmentSize {
                size: 0,
                max: MAX_FRAME_PAYLOAD,
            })
        );
        assert_eq!(
            split_message_with_max_size(0, flags, Bytes::new(), MAX_FRAME_PAYLOAD + 1),
            Err(FramingError::InvalidFragmentSize {
                size: MAX_FRAME_PAYLOAD + 1,
                max: MAX_FRAME_PAYLOAD,
            })
        );
    }

    #[test]
    fn framing_error_converts_into_top_level_error() {
        let err: Error = FramingError::UnknownFlags { flags: 0x80 }.into();
        assert!(matches!(
            err,
            Error::Framing(FramingError::UnknownFlags { flags: 0x80 })
        ));
    }

    fn arb_frame_kind() -> impl Strategy<Value = FrameKind> {
        prop_oneof![
            Just(FrameKind::Single),
            any::<u32>().prop_map(|total_len| FrameKind::First { total_len }),
            Just(FrameKind::Middle),
            Just(FrameKind::Last),
        ]
    }

    fn arb_frame() -> impl Strategy<Value = Frame> {
        (
            any::<u8>(),
            arb_frame_kind(),
            any::<bool>(),
            any::<bool>(),
            prop::collection::vec(any::<u8>(), 0..=2048),
        )
            .prop_map(|(channel, kind, control, encrypted, payload)| Frame {
                channel,
                kind,
                control,
                encrypted,
                payload: Bytes::from(payload),
            })
    }

    proptest! {
        #[test]
        fn proptest_frame_encode_decode_roundtrip(
            frames in prop::collection::vec(arb_frame(), 1..=8),
            chunk_sizes in prop::collection::vec(0usize..=64, 1..=64),
        ) {
            let mut wire = BytesMut::new();
            for frame in &frames {
                let encoded = frame.encode().expect("valid frame encodes");
                wire.extend_from_slice(&encoded);
            }

            let mut decoder = FrameDecoder::new();
            let mut decoded = Vec::new();
            let mut offset = 0usize;

            for step in chunk_sizes {
                if offset >= wire.len() {
                    break;
                }
                let end = offset.saturating_add(step).min(wire.len());
                decoder.push(&wire[offset..end]);
                offset = end;

                while let Some(frame) = decoder.next_frame().expect("valid wire decodes") {
                    decoded.push(frame);
                }
            }
            if offset < wire.len() {
                decoder.push(&wire[offset..]);
                while let Some(frame) = decoder.next_frame().expect("valid wire decodes") {
                    decoded.push(frame);
                }
            }

            prop_assert_eq!(decoder.buffered_len(), 0);
            prop_assert_eq!(decoded, frames);
        }

        #[test]
        fn proptest_split_encode_decode_reassemble_roundtrip(
            channel in any::<u8>(),
            control in any::<bool>(),
            encrypted in any::<bool>(),
            payload in prop::collection::vec(any::<u8>(), 0..=4096),
            max_fragment_size in 1usize..=512,
            chunk_sizes in prop::collection::vec(1usize..=128, 1..=32),
        ) {
            let flags = MessageFlags::new(control, encrypted);
            let payload_bytes = Bytes::from(payload);

            let frames = split_message_with_max_size(
                channel,
                flags,
                payload_bytes.clone(),
                max_fragment_size,
            ).expect("valid split");

            let mut wire = BytesMut::new();
            for frame in &frames {
                prop_assert!(frame.payload.len() <= max_fragment_size);
                wire.extend_from_slice(&frame.encode().expect("encodes"));
            }

            let mut decoder = FrameDecoder::new();
            let mut reassembler = Reassembler::new(payload_bytes.len().max(1));
            let mut completed = Vec::new();
            let mut offset = 0usize;
            let mut chunk_iter = chunk_sizes.iter().copied().cycle();

            while offset < wire.len() {
                let step = chunk_iter.next().unwrap_or(1);
                let end = offset.saturating_add(step).min(wire.len());
                decoder.push(&wire[offset..end]);
                offset = end;

                while let Some(frame) = decoder.next_frame().expect("decodes") {
                    if let Some(msg) = reassembler.push(frame).expect("reassembles") {
                        completed.push(msg);
                    }
                }
            }

            prop_assert_eq!(decoder.buffered_len(), 0);
            prop_assert_eq!(completed.len(), 1);
            prop_assert_eq!(
                completed.into_iter().next(),
                Some(Message {
                    channel,
                    flags,
                    payload: payload_bytes,
                })
            );
        }
    }
}
