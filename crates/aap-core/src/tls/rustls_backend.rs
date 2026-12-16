//! rustls implementation of the TLS backend trait in [`super`].
//!
//! Uses `rustls::ServerConnection` with the `ring` provider, a TLS 1.2-only
//! config, and the custom certificate resolver described in [`super`].
