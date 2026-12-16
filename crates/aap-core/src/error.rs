//! Error types for `aap-core`.
//!
//! Use `thiserror` enums, one per layer where it helps (framing, TLS,
//! transport), plus a top-level `Error` that wraps them with `#[from]`.
//! No `Box<dyn Error>`, no `unwrap()` on data that came from the head unit:
//! malformed input must become an error, never a panic.
