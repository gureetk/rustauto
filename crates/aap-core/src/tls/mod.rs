//! TLS for the AAP link. The phone is the TLS **server**; the head unit is the
//! client. TLS 1.2 only.
//!
//! During the handshake, TLS records travel inside control channel messages
//! (unencrypted frames). Afterwards, each encrypted frame's payload is TLS
//! record data. So the backend is sans-I/O: bytes in, bytes out.
//!
//! Requirements:
//! - Define one trait for a TLS session (feed handshake bytes, take handshake
//!   bytes to send, `is_handshaking`, encrypt a plaintext chunk, decrypt a
//!   frame payload). The rest of the crate only sees this trait, so an
//!   OpenSSL backend can be added later for head units that only offer RSA
//!   key exchange or CBC suites, which rustls does not support.
//! - Android Auto phone certificates are X.509 **v1**. rustls's
//!   `with_single_cert` rejects them (`UnsupportedCertVersion`). Build a
//!   `CertifiedKey` directly and serve it from a custom `ResolvesServerCert`.
//!   Because that skips rustls's key/cert match check, check the key matches
//!   the certificate yourself at import time (`x509-parser` reads v1).
//! - The resolver's `resolve()` sees the ClientHello: log the offered cipher
//!   suites and signature schemes. That's how we learn what a car supports.
//! - Support several imported certificates; if the head unit rejects one,
//!   the session layer can retry with the next.
//! - No client-certificate verifier. Use `with_no_client_auth()`; there is no
//!   `trust.rs` and no `ServerCertVerifier` in this design.
//! - Use `ServerConfig::builder_with_provider(..).with_protocol_versions(..)`,
//!   not the deprecated `builder_with_protocol_versions`.

use std::fmt;

use bytes::Bytes;

use crate::error::TlsError;

pub mod rustls_backend;

/// Metadata captured from the peer's TLS `ClientHello` message.
///
/// Cipher suites and signature schemes are stored as backend-agnostic
/// `(wire_id, name)` pairs so callers and diagnostics never depend on a
/// particular TLS library's types.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClientHelloInfo {
    /// Cipher suites offered by the client as `(iana_id, name)` pairs.
    pub cipher_suites: Vec<(u16, String)>,
    /// Signature schemes offered by the client as `(iana_id, name)` pairs.
    pub signature_schemes: Vec<(u16, String)>,
    /// Optional SNI hostname sent by the client.
    pub server_name: Option<String>,
}

/// Validity window extracted from an X.509 certificate.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CertificateValidity {
    /// Validity start as a Unix timestamp (seconds since 1970-01-01T00:00:00Z).
    pub not_before: i64,
    /// Validity end as a Unix timestamp (seconds since 1970-01-01T00:00:00Z).
    pub not_after: i64,
    /// Human-readable `notBefore` timestamp for UI display.
    pub not_before_display: String,
    /// Human-readable `notAfter` timestamp for UI display.
    pub not_after_display: String,
}

/// Summary metadata extracted from an imported leaf X.509 certificate for UI
/// display and diagnostics.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CertificateInfo {
    /// Human-facing X.509 version number (`1` for v1, `2` for v2, `3` for v3).
    pub version: u32,
    /// Formatted X.509 subject distinguished name.
    pub subject: String,
    /// Certificate validity period.
    pub validity: CertificateValidity,
}

/// Sans-I/O TLS 1.2 server session.
///
/// The rest of `aap-core` interacts with TLS solely through this trait,
/// allowing alternative backends (such as OpenSSL for head units that only
/// offer RSA key exchange or CBC suites) to plug in behind the same interface.
pub trait TlsSession: Send + fmt::Debug {
    /// Feeds incoming TLS handshake bytes received from the head unit.
    ///
    /// Partial records are buffered internally. Malformed input, protocol
    /// errors, or peer alerts return an error and never panic.
    fn feed_handshake(&mut self, bytes: &[u8]) -> Result<(), TlsError>;

    /// Drains any outgoing TLS handshake (or alert) bytes currently queued to
    /// send to the head unit.
    ///
    /// Returns an empty [`Bytes`] if nothing is queued.
    fn take_outgoing(&mut self) -> Result<Bytes, TlsError>;

    /// Returns `true` while the handshake is still in progress, including while
    /// the server's final handshake flight has not yet been drained via
    /// [`Self::take_outgoing`].
    fn is_handshaking(&self) -> bool;

    /// Encrypts `plaintext` into one or more TLS application-data records and
    /// returns all resulting ciphertext bytes.
    ///
    /// Fails with [`TlsError::HandshakeNotComplete`] if called before the
    /// handshake finishes.
    fn encrypt(&mut self, plaintext: &[u8]) -> Result<Bytes, TlsError>;

    /// Feeds incoming TLS ciphertext bytes and returns all decrypted plaintext
    /// currently available.
    ///
    /// Handles a single TLS record split across multiple calls (returning an
    /// empty [`Bytes`] until a record completes) as well as multiple records
    /// coalesced into one call. A received alert or `close_notify` is returned
    /// as an error.
    fn decrypt(&mut self, ciphertext: &[u8]) -> Result<Bytes, TlsError>;

    /// Returns the `ClientHello` metadata observed during the handshake, if
    /// received so far.
    fn client_hello(&self) -> Option<ClientHelloInfo>;
}

/// Factory for creating [`TlsSession`] instances backed by one or more
/// imported phone identities.
pub trait TlsBackend: Send + Sync + fmt::Debug {
    /// Creates a new TLS 1.2 server session presenting the identity at
    /// `identity_index`.
    ///
    /// Returns [`TlsError::InvalidIdentityIndex`] if `identity_index` is out of
    /// range.
    fn new_session(&self, identity_index: usize) -> Result<Box<dyn TlsSession>, TlsError>;

    /// Returns the number of configured phone identities.
    fn identity_count(&self) -> usize;
}
