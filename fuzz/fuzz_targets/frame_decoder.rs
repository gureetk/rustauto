#![no_main]

use libfuzzer_sys::fuzz_target;

// Run with: cargo +nightly fuzz run frame_decoder
//
// TODO: once `aap_core::framing` has a decoder, feed `data` to it in
// arbitrary chunk sizes, pass every decoded frame to the reassembler, and
// require that nothing panics.
fuzz_target!(|data: &[u8]| {
    let _ = data;
});
