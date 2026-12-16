#![no_main]

use aap_desk::annexb::{NAL_PPS, NAL_SPS, parse_stream, split_nal_units};
use libfuzzer_sys::fuzz_target;

// Run with: cargo +nightly fuzz run annexb_parse -- -max_total_time=60
//
// Feeds arbitrary byte streams to the H.264 Annex B NAL splitter and access-unit
// grouper and checks that parsing never panics and upholds basic invariants.
fuzz_target!(|data: &[u8]| {
    let nals = split_nal_units(data);
    for nal in &nals {
        assert!(matches!(nal.start_code_len, 3 | 4));
        assert!(!nal.payload.is_empty());
        assert_eq!(
            nal.with_start_code.len(),
            nal.start_code_len + nal.payload.len()
        );
        let _ = nal.nal_type();
        let _ = nal.first_mb_in_slice();
    }

    let parsed = parse_stream(data);
    let mut total_au_bytes = 0usize;
    for au in &parsed.access_units {
        assert!(!au.data.is_empty());
        total_au_bytes = total_au_bytes.saturating_add(au.data.len());
    }
    assert!(total_au_bytes <= data.len());

    if let Some(ref cc) = parsed.codec_config {
        let cc_nals = split_nal_units(cc);
        assert_eq!(cc_nals.len(), 2);
        assert_eq!(cc_nals.first().and_then(|n| n.nal_type()), Some(NAL_SPS));
        assert_eq!(cc_nals.get(1).and_then(|n| n.nal_type()), Some(NAL_PPS));
    }

    let _ = parsed.next_idr_index(0);
});
