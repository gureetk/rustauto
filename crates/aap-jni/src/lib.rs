//! JNI surface for the Kotlin shell. Builds `librustauto.so`.
//!
//! Planned entry points (none implemented yet):
//! - attach an accessory fd (from `detachFd()`; Rust takes ownership),
//! - import certificate/key PEM files (validated in Rust),
//! - submit an encoded H.264 access unit (copied once, then queued),
//! - stop the session,
//! - callbacks to Kotlin: session state, video config, keyframe request,
//!   "window has room" for paced rendering.
//!
//! Keep this crate thin: argument conversion and thread attachment only.
//! No `panic` may cross the FFI boundary; catch it and report an error.
