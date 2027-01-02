//! Reads just enough of raw protobuf to describe in the log what a head unit
//! sent that our `.proto` files don't know: `prost` drops such fields.

/// The raw bytes of each channel descriptor in a `SERVICE_DISCOVERY_RESPONSE`,
/// in order.
pub(crate) fn channel_descriptor_bytes(raw: &[u8]) -> Vec<&[u8]> {
    let mut out = Vec::new();
    let mut rest = raw;
    while let Some((field, wire_type, value, next)) = next_wire_field(rest) {
        rest = next;
        if field == 1 && wire_type == 2 {
            out.push(value);
        }
    }
    out
}

/// Lower-case hex, two digits a byte.
pub(crate) fn hex(bytes: &[u8]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        let _ = write!(out, "{byte:02x}");
    }
    out
}

/// Returns, for each `channels` entry (field 1) of a raw
/// `ServiceDiscoveryResponse`, the top-level field numbers present in that
/// `ChannelDescriptor`, in order. Malformed input yields what was parsed so far.
pub(crate) fn channel_descriptor_field_numbers(raw: &[u8]) -> Vec<Vec<u32>> {
    let mut out = Vec::new();
    let mut rest = raw;
    while let Some((field, wire_type, value, next)) = next_wire_field(rest) {
        rest = next;
        if field == 1 && wire_type == 2 {
            let mut fields = Vec::new();
            let mut inner = value;
            while let Some((f, _, _, n)) = next_wire_field(inner) {
                fields.push(f);
                inner = n;
            }
            out.push(fields);
        }
    }
    out
}

/// Reads one protobuf field: returns (field number, wire type, length-delimited
/// value or empty, remaining input). `None` at end of input or on bad data.
fn next_wire_field(buf: &[u8]) -> Option<(u32, u8, &[u8], &[u8])> {
    let (key, rest) = read_varint(buf)?;
    let field = u32::try_from(key >> 3).ok()?;
    let wire_type = u8::try_from(key & 0x7).ok()?;
    match wire_type {
        0 => {
            let (_, rest) = read_varint(rest)?;
            Some((field, wire_type, &[], rest))
        }
        1 => Some((field, wire_type, &[], rest.get(8..)?)),
        2 => {
            let (len, rest) = read_varint(rest)?;
            let len = usize::try_from(len).ok()?;
            let value = rest.get(..len)?;
            Some((field, wire_type, value, rest.get(len..)?))
        }
        5 => Some((field, wire_type, &[], rest.get(4..)?)),
        _ => None,
    }
}

fn read_varint(buf: &[u8]) -> Option<(u64, &[u8])> {
    let mut value = 0u64;
    for (i, byte) in buf.iter().enumerate().take(10) {
        value |= u64::from(byte & 0x7f) << (7 * i);
        if byte & 0x80 == 0 {
            return Some((value, buf.get(i + 1..)?));
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn varint(mut v: u64, out: &mut Vec<u8>) {
        loop {
            let byte = (v & 0x7f) as u8;
            v >>= 7;
            if v == 0 {
                out.push(byte);
                return;
            }
            out.push(byte | 0x80);
        }
    }

    fn len_field(field: u64, value: &[u8], out: &mut Vec<u8>) {
        varint(field << 3 | 2, out);
        varint(value.len() as u64, out);
        out.extend_from_slice(value);
    }

    #[test]
    fn field_scanner_lists_descriptor_fields_including_unknown_ones() {
        // Descriptor: channel_id=2 (field 1, varint), field 3 (av_channel),
        // and an unknown field 21.
        let mut desc = Vec::new();
        varint(1 << 3, &mut desc);
        varint(2, &mut desc);
        len_field(3, &[0x08, 0x07], &mut desc);
        len_field(21, &[0x01], &mut desc);

        let mut resp = Vec::new();
        len_field(1, &desc, &mut resp);
        len_field(2, b"Google", &mut resp);

        assert_eq!(
            channel_descriptor_field_numbers(&resp),
            vec![vec![1, 3, 21]]
        );
    }

    #[test]
    fn field_scanner_survives_garbage() {
        assert!(channel_descriptor_field_numbers(&[0xff; 12]).is_empty());
        assert!(channel_descriptor_field_numbers(&[0x0a, 0x50, 0x01]).is_empty());
    }
}
