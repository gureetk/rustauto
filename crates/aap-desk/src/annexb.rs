//! Total, panic-free H.264 Annex B byte-stream parser for `aap-desk`.
//!
//! Splits an Annex B byte stream on 3-byte (`00 00 01`) and 4-byte
//! (`00 00 00 01`) start codes into NAL units, groups NAL units into H.264
//! access units, and extracts SPS+PPS separately as codec config.
//!
//! Access-unit boundary rule:
//! - A new AU starts at a slice NAL (type 1 non-IDR or type 5 IDR) whose
//!   `first_mb_in_slice` (Exp-Golomb `ue(v)` at the start of the slice header
//!   RBSP) is `0`, once the current AU already contains a slice.
//! - A new AU also starts at an SPS (7), PPS (8), or AUD (9) appearing after a
//!   slice.

use bytes::{BufMut, Bytes, BytesMut};

/// Bundled 800x480 @ 30 fps Constrained Baseline H.264 test pattern clip.
pub const BUNDLED_TEST_PATTERN: &[u8] = include_bytes!("../assets/testpattern-800x480-30fps.h264");

/// H.264 NAL unit type: coded slice of a non-IDR picture.
pub const NAL_NON_IDR_SLICE: u8 = 1;
/// H.264 NAL unit type: coded slice of an IDR picture.
pub const NAL_IDR_SLICE: u8 = 5;
/// H.264 NAL unit type: Supplemental Enhancement Information (SEI).
pub const NAL_SEI: u8 = 6;
/// H.264 NAL unit type: Sequence Parameter Set (SPS).
pub const NAL_SPS: u8 = 7;
/// H.264 NAL unit type: Picture Parameter Set (PPS).
pub const NAL_PPS: u8 = 8;
/// H.264 NAL unit type: Access Unit Delimiter (AUD).
pub const NAL_AUD: u8 = 9;

const START_CODE_4: [u8; 4] = [0x00, 0x00, 0x00, 0x01];

/// One NAL unit sliced out of an H.264 Annex B byte stream.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NalUnit<'a> {
    /// Length of the preceding Annex B start code (`3` or `4`).
    pub start_code_len: usize,
    /// Raw slice from the start code through the end of this NAL unit.
    pub with_start_code: &'a [u8],
    /// NAL payload starting with the 1-byte NAL header (excluding start code).
    pub payload: &'a [u8],
}

impl NalUnit<'_> {
    /// Returns the 5-bit H.264 `nal_unit_type` from the first payload byte.
    #[must_use]
    pub fn nal_type(&self) -> Option<u8> {
        self.payload.first().map(|hdr| hdr & 0x1F)
    }

    /// Parses `first_mb_in_slice` (`ue(v)`) from the slice header of a coded
    /// slice NAL (type 1 or 5).
    ///
    /// Returns `None` for non-slice NAL types, truncated payloads, or malformed
    /// Exp-Golomb bit sequences.
    #[must_use]
    pub fn first_mb_in_slice(&self) -> Option<u32> {
        let nal_type = self.nal_type()?;
        if !matches!(nal_type, NAL_NON_IDR_SLICE | NAL_IDR_SLICE) {
            return None;
        }
        let slice_header_ebsp = self.payload.get(1..)?;
        read_ue_golomb_ebsp(slice_header_ebsp)
    }
}

/// One grouped H.264 access unit (coded picture) in Annex B format.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AccessUnit {
    /// Concatenated Annex B NAL units (including start codes) for this frame.
    pub data: Bytes,
    /// `true` if this access unit contains an IDR slice (NAL unit type 5).
    pub is_idr: bool,
}

/// Result of parsing an H.264 Annex B byte stream.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedStream {
    /// First SPS + first PPS concatenated with 4-byte Annex B start codes, if
    /// both SPS and PPS were present in the stream.
    pub codec_config: Option<Bytes>,
    /// Access units in stream order.
    pub access_units: Vec<AccessUnit>,
}

impl ParsedStream {
    /// Returns the index of the next IDR access unit at or after `from`
    /// (wrapping around to index 0), or `None` if the stream contains no IDR.
    #[must_use]
    pub fn next_idr_index(&self, from: usize) -> Option<usize> {
        let len = self.access_units.len();
        if len == 0 {
            return None;
        }
        let start = from % len;
        for offset in 0..len {
            let idx = (start + offset) % len;
            if self.access_units.get(idx).is_some_and(|au| au.is_idr) {
                return Some(idx);
            }
        }
        None
    }
}

/// Splits an H.264 Annex B byte stream into non-empty [`NalUnit`] slices on
/// 3-byte (`00 00 01`) and 4-byte (`00 00 00 01`) start codes.
///
/// Total and panic-free: leading bytes before the first start code and empty
/// NAL payloads (such as consecutive start codes or a trailing start code at
/// EOF) are ignored.
#[must_use]
pub fn split_nal_units(data: &[u8]) -> Vec<NalUnit<'_>> {
    let mut starts: Vec<(usize, usize)> = Vec::new();
    let mut i = 0usize;
    while i.saturating_add(2) < data.len() {
        let Some(rest) = data.get(i..) else {
            break;
        };
        if rest.starts_with(&START_CODE_4) {
            starts.push((i, 4));
            i = i.saturating_add(4);
        } else if rest.starts_with(&[0x00, 0x00, 0x01]) {
            starts.push((i, 3));
            i = i.saturating_add(3);
        } else {
            i = i.saturating_add(1);
        }
    }

    let mut nals = Vec::with_capacity(starts.len());
    for (idx, &(sc_start, sc_len)) in starts.iter().enumerate() {
        let nal_end = starts
            .get(idx.saturating_add(1))
            .map_or(data.len(), |&(next_start, _)| next_start);
        let payload_start = sc_start.saturating_add(sc_len);
        let Some(with_start_code) = data.get(sc_start..nal_end) else {
            continue;
        };
        let Some(payload) = data.get(payload_start..nal_end) else {
            continue;
        };
        if payload.is_empty() {
            continue;
        }
        nals.push(NalUnit {
            start_code_len: sc_len,
            with_start_code,
            payload,
        });
    }

    nals
}

/// Parses an H.264 Annex B byte stream into access units and extracts SPS+PPS
/// separately as `codec_config`.
///
/// Total and panic-free on arbitrary bytes.
#[must_use]
pub fn parse_stream(data: &[u8]) -> ParsedStream {
    let nals = split_nal_units(data);

    let mut first_sps: Option<&[u8]> = None;
    let mut first_pps: Option<&[u8]> = None;

    let mut access_units = Vec::new();
    let mut current = BytesMut::new();
    let mut has_slice = false;
    let mut is_idr = false;

    for nal in nals {
        let Some(nal_type) = nal.nal_type() else {
            continue;
        };

        if nal_type == NAL_SPS && first_sps.is_none() {
            first_sps = Some(nal.payload);
        } else if nal_type == NAL_PPS && first_pps.is_none() {
            first_pps = Some(nal.payload);
        }

        let is_slice = matches!(nal_type, NAL_NON_IDR_SLICE | NAL_IDR_SLICE);
        let is_prefix_delim = matches!(nal_type, NAL_SPS | NAL_PPS | NAL_AUD);

        let starts_new_au = if is_slice {
            has_slice && nal.first_mb_in_slice() == Some(0)
        } else if is_prefix_delim {
            has_slice
        } else {
            false
        };

        if starts_new_au {
            access_units.push(AccessUnit {
                data: current.split().freeze(),
                is_idr,
            });
            has_slice = false;
            is_idr = false;
        }

        current.extend_from_slice(nal.with_start_code);
        if is_slice {
            has_slice = true;
            if nal_type == NAL_IDR_SLICE {
                is_idr = true;
            }
        }
    }

    if has_slice && !current.is_empty() {
        access_units.push(AccessUnit {
            data: current.freeze(),
            is_idr,
        });
    }

    let codec_config = match (first_sps, first_pps) {
        (Some(sps), Some(pps)) => {
            let cap = 8usize.saturating_add(sps.len()).saturating_add(pps.len());
            let mut buf = BytesMut::with_capacity(cap);
            buf.put_slice(&START_CODE_4);
            buf.put_slice(sps);
            buf.put_slice(&START_CODE_4);
            buf.put_slice(pps);
            Some(buf.freeze())
        }
        _ => None,
    };

    ParsedStream {
        codec_config,
        access_units,
    }
}

/// Parses an unsigned Exp-Golomb integer `ue(v)` from H.264 EBSP bytes
/// (removing `0x00 0x00 0x03` emulation-prevention bytes on the fly).
fn read_ue_golomb_ebsp(ebsp: &[u8]) -> Option<u32> {
    let mut reader = RbspBitReader::new(ebsp);
    let mut leading_zeros = 0u32;
    loop {
        let bit = reader.read_bit()?;
        if bit != 0 {
            break;
        }
        leading_zeros = leading_zeros.checked_add(1)?;
        if leading_zeros > 31 {
            return None;
        }
    }

    if leading_zeros == 0 {
        return Some(0);
    }

    let mut suffix = 0u64;
    for _ in 0..leading_zeros {
        let bit = u64::from(reader.read_bit()?);
        suffix = (suffix << 1) | bit;
    }

    let base = (1u64 << leading_zeros).checked_sub(1)?;
    let value = base.checked_add(suffix)?;
    u32::try_from(value).ok()
}

struct RbspBitReader<'a> {
    ebsp: &'a [u8],
    byte_pos: usize,
    zero_run: u8,
    current_byte: u8,
    bits_left: u8,
}

impl<'a> RbspBitReader<'a> {
    const fn new(ebsp: &'a [u8]) -> Self {
        Self {
            ebsp,
            byte_pos: 0,
            zero_run: 0,
            current_byte: 0,
            bits_left: 0,
        }
    }

    fn next_rbsp_byte(&mut self) -> Option<u8> {
        loop {
            let &byte = self.ebsp.get(self.byte_pos)?;
            self.byte_pos = self.byte_pos.saturating_add(1);
            if self.zero_run >= 2 && byte == 0x03 {
                // Skip emulation_prevention_three_byte per H.264 7.3.1.
                self.zero_run = 0;
                continue;
            }
            if byte == 0x00 {
                self.zero_run = self.zero_run.saturating_add(1);
            } else {
                self.zero_run = 0;
            }
            return Some(byte);
        }
    }

    fn read_bit(&mut self) -> Option<u8> {
        if self.bits_left == 0 {
            self.current_byte = self.next_rbsp_byte()?;
            self.bits_left = 8;
        }
        self.bits_left -= 1;
        Some((self.current_byte >> self.bits_left) & 1)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Encodes a slice payload whose `first_mb_in_slice` is `first_mb` into an
    /// H.264 slice NAL payload (`[nal_hdr, ...ue(first_mb)...]`).
    fn make_slice_nal(nal_hdr: u8, first_mb: u32) -> Vec<u8> {
        let code_num = u64::from(first_mb) + 1;
        let bits = 64 - code_num.leading_zeros();
        let leading_zeros = usize::try_from(bits - 1).expect("leading_zeros fits in usize");
        let mut bit_buf = vec![0u8; leading_zeros];
        for shift in (0..bits).rev() {
            bit_buf.push(((code_num >> shift) & 1) as u8);
        }
        // Pad to byte boundary with a stop bit + zeros.
        bit_buf.push(1);
        while !bit_buf.len().is_multiple_of(8) {
            bit_buf.push(0);
        }
        let mut out = vec![nal_hdr];
        for chunk in bit_buf.chunks_exact(8) {
            let mut b = 0u8;
            for &bit in chunk {
                b = (b << 1) | bit;
            }
            out.push(b);
        }
        out
    }

    #[test]
    fn splits_3_and_4_byte_start_codes_and_ignores_leading_garbage_and_empty_nals() {
        let mut data = Vec::new();
        data.extend_from_slice(&[0xAA, 0xBB]); // garbage before first start code
        data.extend_from_slice(&[0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0]); // 4-byte SPS
        data.extend_from_slice(&[0x00, 0x00, 0x01, 0x68, 0xCE]); // 3-byte PPS
        data.extend_from_slice(&[0x00, 0x00, 0x01]); // empty NAL (immediately followed by 4-byte SC)
        data.extend_from_slice(&[0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x80]); // 4-byte IDR
        data.extend_from_slice(&[0x00, 0x00, 0x01]); // trailing start code with no payload

        let nals = split_nal_units(&data);
        assert_eq!(nals.len(), 3);

        let n0 = nals.first().expect("nal 0");
        assert_eq!(n0.start_code_len, 4);
        assert_eq!(n0.nal_type(), Some(NAL_SPS));
        assert_eq!(n0.payload, &[0x67, 0x42, 0xC0]);

        let n1 = nals.get(1).expect("nal 1");
        assert_eq!(n1.start_code_len, 3);
        assert_eq!(n1.nal_type(), Some(NAL_PPS));
        assert_eq!(n1.payload, &[0x68, 0xCE]);

        let n2 = nals.get(2).expect("nal 2");
        assert_eq!(n2.start_code_len, 4);
        assert_eq!(n2.nal_type(), Some(NAL_IDR_SLICE));
        assert_eq!(n2.payload, &[0x65, 0x88, 0x80]);
    }

    #[test]
    fn ue_golomb_decodes_values_emulation_prevention_and_rejects_malformed() {
        for v in [0u32, 1, 2, 3, 4, 6, 15, 120, 1024, 65_535] {
            let nal = make_slice_nal(0x65, v);
            let unit = NalUnit {
                start_code_len: 4,
                with_start_code: &nal,
                payload: &nal,
            };
            assert_eq!(unit.first_mb_in_slice(), Some(v), "failed for v={v}");
        }

        // Emulation prevention byte: 0x00 0x00 0x03 0x01 -> RBSP 0x00 0x00 0x01 ...
        // 16 zeros + 7 zeros + 1 => leading_zeros=23, followed by 23 zero bits (3 bytes).
        let ebsp = [0x00, 0x00, 0x03, 0x01, 0x00, 0x00, 0x03, 0x00, 0x00];
        // Wait: 0x00, 0x00, (skip 0x03), 0x01 -> 23 leading zeros, then 1, then 24 bits of zeros -> suffix = 0 -> (1<<23)-1.
        assert_eq!(read_ue_golomb_ebsp(&ebsp), Some((1 << 23) - 1));

        // Truncated or >31 leading zeros -> None (never panics).
        assert_eq!(read_ue_golomb_ebsp(&[]), None);
        assert_eq!(read_ue_golomb_ebsp(&[0x00; 16]), None);
        assert_eq!(read_ue_golomb_ebsp(&[0x01]), None); // 7 leading zeros, 1, then EOF before 7 suffix bits
    }

    #[test]
    fn groups_multi_slice_frames_and_splits_on_first_mb_zero_and_sps_pps_aud() {
        let sps = [0x67, 0x42, 0xC0, 0x1F];
        let pps = [0x68, 0xCE, 0x3C, 0x80];
        let aud = [0x09, 0x10];
        let idr_s0 = make_slice_nal(0x65, 0);
        let idr_s1 = make_slice_nal(0x65, 45);
        let p_s0 = make_slice_nal(0x41, 0);
        let p_s1 = make_slice_nal(0x41, 90);
        let p_next = make_slice_nal(0x41, 0);

        let mut stream = Vec::new();
        // AU 0: SPS + PPS + 2-slice IDR
        for nal in [
            sps.as_slice(),
            pps.as_slice(),
            idr_s0.as_slice(),
            idr_s1.as_slice(),
        ] {
            stream.extend_from_slice(&START_CODE_4);
            stream.extend_from_slice(nal);
        }
        // AU 1: 2-slice non-IDR (starts directly on slice with first_mb=0)
        for nal in [p_s0.as_slice(), p_s1.as_slice()] {
            stream.extend_from_slice(&[0, 0, 1]);
            stream.extend_from_slice(nal);
        }
        // AU 2: AUD + non-IDR (starts on AUD after previous slice)
        for nal in [aud.as_slice(), p_next.as_slice()] {
            stream.extend_from_slice(&START_CODE_4);
            stream.extend_from_slice(nal);
        }
        // AU 3: SPS + PPS + IDR (starts on SPS after previous slice)
        for nal in [sps.as_slice(), pps.as_slice(), idr_s0.as_slice()] {
            stream.extend_from_slice(&START_CODE_4);
            stream.extend_from_slice(nal);
        }

        let parsed = parse_stream(&stream);
        assert_eq!(parsed.access_units.len(), 4);

        let cc = parsed.codec_config.as_ref().expect("SPS+PPS codec config");
        let cc_nals = split_nal_units(cc);
        assert_eq!(cc_nals.len(), 2);
        assert_eq!(cc_nals.first().map(|n| n.payload), Some(sps.as_slice()));
        assert_eq!(cc_nals.get(1).map(|n| n.payload), Some(pps.as_slice()));

        // AU 0: SPS + PPS + IDR slice 0 + IDR slice 1.
        let au0 = parsed.access_units.first().expect("au 0");
        assert!(au0.is_idr);
        assert_eq!(split_nal_units(&au0.data).len(), 4);

        // AU 1: P slice 0 + P slice 1.
        let au1 = parsed.access_units.get(1).expect("au 1");
        assert!(!au1.is_idr);
        assert_eq!(split_nal_units(&au1.data).len(), 2);

        // AU 2: AUD + P.
        let au2 = parsed.access_units.get(2).expect("au 2");
        assert!(!au2.is_idr);
        let au2_nals = split_nal_units(&au2.data);
        assert_eq!(au2_nals.len(), 2);
        assert_eq!(au2_nals.first().and_then(NalUnit::nal_type), Some(NAL_AUD));

        // AU 3: SPS + PPS + IDR.
        let au3 = parsed.access_units.get(3).expect("au 3");
        assert!(au3.is_idr);
        assert_eq!(split_nal_units(&au3.data).len(), 3);

        // next_idr_index wraps cleanly.
        assert_eq!(parsed.next_idr_index(0), Some(0));
        assert_eq!(parsed.next_idr_index(1), Some(3));
        assert_eq!(parsed.next_idr_index(3), Some(3));
        assert_eq!(parsed.next_idr_index(4), Some(0));
    }

    #[test]
    fn empty_or_header_only_stream_returns_no_access_units() {
        let empty = parse_stream(&[]);
        assert!(empty.codec_config.is_none());
        assert!(empty.access_units.is_empty());
        assert_eq!(empty.next_idr_index(0), None);

        let headers_only = parse_stream(&[0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xCE]);
        assert!(headers_only.codec_config.is_some());
        assert!(headers_only.access_units.is_empty());
    }

    #[test]
    fn bundled_test_pattern_parses_into_300_aus_with_10_idrs_and_codec_config() {
        let parsed = parse_stream(BUNDLED_TEST_PATTERN);
        let cc = parsed
            .codec_config
            .as_ref()
            .expect("bundled clip must have SPS+PPS codec config");
        let cc_nals = split_nal_units(cc);
        assert_eq!(cc_nals.len(), 2);
        assert_eq!(cc_nals.first().and_then(NalUnit::nal_type), Some(NAL_SPS));
        assert_eq!(cc_nals.get(1).and_then(NalUnit::nal_type), Some(NAL_PPS));

        // 10 s at 30 fps = 300 frames; IDR every 30 frames (indices 0, 30, ..., 270).
        assert_eq!(parsed.access_units.len(), 300);
        let idr_indices: Vec<usize> = parsed
            .access_units
            .iter()
            .enumerate()
            .filter_map(|(idx, au)| au.is_idr.then_some(idx))
            .collect();
        assert_eq!(
            idr_indices,
            vec![0, 30, 60, 90, 120, 150, 180, 210, 240, 270]
        );
        for au in &parsed.access_units {
            assert!(!au.data.is_empty());
        }
    }
}
