//! Control channel (channel 0) messages.
//!
//! Every AAP message payload starts with a big-endian u16 message id. The
//! version request/response are raw integers, the TLS handshake message
//! carries raw TLS bytes, and most others are protobufs from `aap-proto`.
//!
//! Milestone 1 scope: version exchange, TLS handshake, auth complete,
//! service discovery, ping/pong, audio/video focus, bye. Encode/decode only;
//! the decisions live in [`crate::session`].
