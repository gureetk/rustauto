#![no_main]

use aap_core::control;
use libfuzzer_sys::fuzz_target;

// Run with: cargo +nightly fuzz run control_decode
//
// Feeds arbitrary bytes to `control::decode` and verifies that decoding never
// panics and that every decoded message round-trips cleanly through
// `control::encode` and `control::decode`.
fuzz_target!(|data: &[u8]| {
    if let Ok(decoded) = control::decode(data) {
        let id = decoded.id();
        let reencoded = control::encode(&decoded);
        let roundtripped =
            control::decode(&reencoded).expect("re-encoded ControlMessage must decode cleanly");
        assert_eq!(roundtripped.id(), id);
        assert_eq!(roundtripped, decoded);
    }
});
