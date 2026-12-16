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
