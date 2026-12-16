#![no_main]

use aap_core::framing::{FrameDecoder, Reassembler};
use libfuzzer_sys::fuzz_target;

// Run with: cargo +nightly fuzz run frame_decoder
//
// Feeds arbitrary bytes into `FrameDecoder` in arbitrary chunk sizes, passes
// every decoded frame to `Reassembler`, and verifies that nothing panics and
// streaming vs coalesced decoding agree.
fuzz_target!(|data: &[u8]| {
    let Some((&first, rest)) = data.split_first() else {
        return;
    };

    // Derive a bounded maximum message size from the input (0..=65,280 bytes)
    // so both small caps and multi-frame reassembly are exercised without
    // letting hostile `total_len` values exhaust fuzzer memory.
    let max_message_size = usize::from(first).saturating_mul(256);

    // Pass 1: arbitrary chunk sizes driven by the input bytes themselves.
    {
        let mut decoder = FrameDecoder::new();
        let mut reassembler = Reassembler::new(max_message_size);
        let mut cursor = rest;

        while let Some((&chunk_hint, after_hint)) = cursor.split_first() {
            let chunk_len = usize::from(chunk_hint).min(after_hint.len());
            let (chunk, next) = after_hint.split_at(chunk_len);
            cursor = next;

            decoder.push(chunk);
            let mut stream_err = false;
            loop {
                match decoder.next_frame() {
                    Ok(Some(frame)) => {
                        let reencoded = frame.encode();
                        assert!(reencoded.is_ok());
                        let _ = reassembler.push(frame);
                    }
                    Ok(None) => break,
                    Err(_) => {
                        stream_err = true;
                        break;
                    }
                }
            }
            if stream_err {
                break;
            }
        }
    }

    // Pass 2: feed raw `data` directly in 1-byte chunks (worst-case mid-header
    // splits) and as a single coalesced push, verifying both paths stay
    // panic-free and agree on decoded frames.
    {
        let mut byte_decoder = FrameDecoder::new();
        let mut byte_reassembler = Reassembler::new(max_message_size);
        let mut byte_frames = Vec::new();
        let mut byte_err = false;

        for byte in data {
            byte_decoder.push(&[*byte]);
            loop {
                match byte_decoder.next_frame() {
                    Ok(Some(frame)) => {
                        let _ = byte_reassembler.push(frame.clone());
                        byte_frames.push(frame);
                    }
                    Ok(None) => break,
                    Err(_) => {
                        byte_err = true;
                        break;
                    }
                }
            }
            if byte_err {
                break;
            }
        }

        let mut bulk_decoder = FrameDecoder::new();
        let mut bulk_reassembler = Reassembler::new(max_message_size);
        let mut bulk_frames = Vec::new();
        let mut bulk_err = false;

        bulk_decoder.push(data);
        loop {
            match bulk_decoder.next_frame() {
                Ok(Some(frame)) => {
                    let _ = bulk_reassembler.push(frame.clone());
                    bulk_frames.push(frame);
                }
                Ok(None) => break,
                Err(_) => {
                    bulk_err = true;
                    break;
                }
            }
        }

        assert_eq!(byte_err, bulk_err);
        assert_eq!(byte_frames, bulk_frames);
    }
});
