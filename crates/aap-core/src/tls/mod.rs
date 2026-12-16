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

pub mod rustls_backend;
