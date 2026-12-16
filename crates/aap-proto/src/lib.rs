//! Android Auto Protocol (AAP) protobuf messages.
//!
//! Not generated yet. Plan:
//! - Put the `.proto` files in `proto/` (see `proto/README.md` for the source
//!   and its licence).
//! - Generate them with `prost-build` from a `build.rs`, or check in the
//!   generated code so builds don't need `protoc`. Prefer checked-in code so
//!   `cargo-ndk` builds stay simple; add a script that regenerates it.
//! - This crate holds message types only. No I/O and no protocol logic.
