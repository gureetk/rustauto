//! Session state machine. Pure code: it takes decoded messages and events in
//! and returns messages to send and notifications for the app. No threads,
//! no fd, no clock reads (pass time in), so it can be tested on a desk.
//!
//! States: Idle → VersionExchange → TlsHandshake → ServiceDiscovery →
//! Streaming → TearingDown → Idle.
//!
//! Requirements:
//! - Video pacing uses the `max_unacked` value the head unit sends in the
//!   video channel setup response, not a hard-coded window. Pacing must
//!   happen *before* the encoder (the app draws only when the window has
//!   room); never drop already-encoded frames.
//! - Request a keyframe from the app whenever the head unit grants video focus.
//! - Report the head unit's video configs (resolution, fps, dpi, margins) to
//!   the app so it can configure the encoder and compositor.
