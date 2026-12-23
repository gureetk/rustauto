//! rustls implementation of the TLS backend trait in [`super`].
//!
//! Uses `rustls::ServerConnection` with the `ring` provider, a TLS 1.2-only
//! config, and the custom certificate resolver described in [`super`].

use std::fmt;
use std::io::{self, BufRead, Write};
use std::sync::{Arc, Mutex, PoisonError};

use bytes::{Bytes, BytesMut};
use rustls::crypto::ring;
use rustls::pki_types::pem::{self, PemObject};
use rustls::pki_types::{CertificateDer, PrivateKeyDer};
use rustls::server::{ClientHello, NoServerSessionStorage, ResolvesServerCert};
use rustls::sign::CertifiedKey;
use rustls::{ServerConfig, ServerConnection};
use x509_parser::time::ASN1Time;

use crate::error::TlsError;
use crate::tls::{CertificateInfo, CertificateValidity, ClientHelloInfo, TlsBackend, TlsSession};

/// One imported phone certificate chain and its matching private key.
///
/// Android Auto phone certificates are X.509 v1, which `rustls`'s
/// `with_single_cert` rejects via `webpki`. Instead, [`PhoneIdentity::from_pem`]
/// loads the key with the `ring` key provider, builds a [`CertifiedKey`]
/// directly, and verifies the certificate/key SPKI match at import time using
/// `x509-parser`.
#[derive(Clone)]
pub struct PhoneIdentity {
    label: String,
    certified_key: Arc<CertifiedKey>,
    cert_info: CertificateInfo,
}

impl fmt::Debug for PhoneIdentity {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PhoneIdentity")
            .field("label", &self.label)
            .field("cert_info", &self.cert_info)
            .field("chain_len", &self.certified_key.cert.len())
            .finish()
    }
}

impl PhoneIdentity {
    /// Imports a phone certificate chain and private key from PEM-encoded bytes.
    ///
    /// - Parses the certificate chain via `CertificateDer::pem_slice_iter` and
    ///   the private key via `PrivateKeyDer::from_pem_slice`.
    /// - Parses the leaf certificate with `x509-parser` (which supports X.509
    ///   v1) and compares its SubjectPublicKeyInfo DER with the loaded signing
    ///   key's public key. Returns [`TlsError::KeyMismatch`] on mismatch and
    ///   [`TlsError::PublicKeyUnavailable`] if the signing key does not expose
    ///   a public key.
    /// - Expired or not-yet-valid certificates are accepted with a warning log
    ///   rather than rejected.
    pub fn from_pem(cert_pem: &[u8], key_pem: &[u8], label: String) -> Result<Self, TlsError> {
        let mut cert_chain = Vec::new();
        for item in CertificateDer::pem_slice_iter(cert_pem) {
            match item {
                Ok(cert) => cert_chain.push(cert),
                Err(pem::Error::NoItemsFound) => break,
                Err(err) => return Err(TlsError::CertParse(err.to_string())),
            }
        }
        let Some(leaf_der) = cert_chain.first() else {
            return Err(TlsError::NoCertificate);
        };

        let private_key_der = match PrivateKeyDer::from_pem_slice(key_pem) {
            Ok(key) => key,
            Err(pem::Error::NoItemsFound) => return Err(TlsError::NoPrivateKey),
            Err(err) => return Err(TlsError::PrivateKeyParse(err.to_string())),
        };

        let provider = ring_provider();
        let signing_key = provider.key_provider.load_private_key(private_key_der)?;

        let (rem, leaf_cert) = x509_parser::parse_x509_certificate(leaf_der.as_ref())
            .map_err(|err| TlsError::CertParse(err.to_string()))?;
        if !rem.is_empty() {
            return Err(TlsError::CertParse(format!(
                "trailing {} bytes after leaf X.509 certificate",
                rem.len()
            )));
        }

        verify_key_matches_leaf(
            signing_key.as_ref(),
            leaf_cert.tbs_certificate.subject_pki.raw,
        )?;

        // ASN.1 X.509 versions are zero-based (v1 = 0, v2 = 1, v3 = 2).
        let version = leaf_cert.version().0.saturating_add(1);
        let subject = leaf_cert.subject().to_string();
        let validity = leaf_cert.validity();
        let now = ASN1Time::now();
        if now > validity.not_after {
            tracing::warn!(
                label = %label,
                subject = %subject,
                not_after = %validity.not_after,
                "imported phone certificate is expired"
            );
        } else if now < validity.not_before {
            tracing::warn!(
                label = %label,
                subject = %subject,
                not_before = %validity.not_before,
                "imported phone certificate is not yet valid"
            );
        }

        let cert_info = CertificateInfo {
            version,
            subject,
            validity: CertificateValidity {
                not_before: validity.not_before.timestamp(),
                not_after: validity.not_after.timestamp(),
                not_before_display: validity.not_before.to_string(),
                not_after_display: validity.not_after.to_string(),
            },
        };

        // Build CertifiedKey directly so X.509 v1 certificates are not rejected
        // by webpki inside `with_single_cert`.
        let certified_key = Arc::new(CertifiedKey::new(cert_chain, signing_key));

        Ok(Self {
            label,
            certified_key,
            cert_info,
        })
    }

    /// Returns the human-readable label assigned to this identity.
    #[must_use]
    pub fn label(&self) -> &str {
        &self.label
    }

    /// Returns metadata extracted from the leaf certificate (version, subject,
    /// and validity period).
    #[must_use]
    pub fn cert_info(&self) -> &CertificateInfo {
        &self.cert_info
    }

    /// Returns the number of certificates in the imported chain.
    #[must_use]
    pub fn chain_len(&self) -> usize {
        self.certified_key.cert.len()
    }
}

/// Custom `rustls` server certificate resolver that serves an imported
/// [`CertifiedKey`] (including X.509 v1 certificates) and records the peer's
/// `ClientHello` metadata for diagnostics.
struct PhoneCertResolver {
    label: String,
    certified_key: Arc<CertifiedKey>,
    client_hello: Arc<Mutex<Option<ClientHelloInfo>>>,
}

impl fmt::Debug for PhoneCertResolver {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("PhoneCertResolver")
            .field("label", &self.label)
            .finish()
    }
}

impl ResolvesServerCert for PhoneCertResolver {
    fn resolve(&self, client_hello: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        let cipher_suites: Vec<(u16, String)> = client_hello
            .cipher_suites()
            .iter()
            .map(|suite| {
                let id = u16::from(*suite);
                let name = suite
                    .as_str()
                    .map_or_else(|| format!("UNKNOWN(0x{id:04x})"), str::to_owned);
                (id, name)
            })
            .collect();

        let signature_schemes: Vec<(u16, String)> = client_hello
            .signature_schemes()
            .iter()
            .map(|scheme| {
                let id = u16::from(*scheme);
                let name = scheme
                    .as_str()
                    .map_or_else(|| format!("UNKNOWN(0x{id:04x})"), str::to_owned);
                (id, name)
            })
            .collect();

        let server_name = client_hello.server_name().map(str::to_owned);

        tracing::info!(
            identity = %self.label,
            server_name = ?server_name,
            cipher_suites = ?cipher_suites,
            signature_schemes = ?signature_schemes,
            "TLS ClientHello received"
        );

        let info = ClientHelloInfo {
            cipher_suites,
            signature_schemes,
            server_name,
        };
        let mut slot = self
            .client_hello
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        *slot = Some(info);

        Some(Arc::clone(&self.certified_key))
    }
}

/// `rustls`-backed TLS 1.2 server backend holding one or more imported
/// [`PhoneIdentity`] entries.
#[derive(Debug, Clone)]
pub struct RustlsBackend {
    identities: Vec<PhoneIdentity>,
}

impl RustlsBackend {
    /// Creates a new [`RustlsBackend`] with the provided phone identities.
    ///
    /// Returns [`TlsError::NoIdentities`] if `identities` is empty.
    pub fn new(identities: Vec<PhoneIdentity>) -> Result<Self, TlsError> {
        if identities.is_empty() {
            return Err(TlsError::NoIdentities);
        }
        Ok(Self { identities })
    }

    /// Returns the configured phone identities in order.
    #[must_use]
    pub fn identities(&self) -> &[PhoneIdentity] {
        &self.identities
    }
}

/// Returns the index of the identity to offer after a head unit rejected
/// `failed_index`: the next one, starting over after the last.
#[must_use]
pub fn next_identity(identities: &[PhoneIdentity], failed_index: usize) -> usize {
    let next = failed_index
        .saturating_add(1)
        .checked_rem(identities.len())
        .unwrap_or(0);
    if next != failed_index {
        let next_label = identities
            .get(next)
            .map_or("<unknown>", PhoneIdentity::label);
        tracing::warn!(
            previous_identity = failed_index,
            next_identity = next,
            next_label = %next_label,
            "certificate rejected by head unit; next session will try identity #{next} ('{next_label}')"
        );
    }
    next
}

impl TlsBackend for RustlsBackend {
    fn new_session(&self, identity_index: usize) -> Result<Box<dyn TlsSession>, TlsError> {
        let Some(identity) = self.identities.get(identity_index) else {
            return Err(TlsError::InvalidIdentityIndex {
                index: identity_index,
                count: self.identities.len(),
            });
        };

        let captured_client_hello = Arc::new(Mutex::new(None));
        let resolver = Arc::new(PhoneCertResolver {
            label: identity.label.clone(),
            certified_key: Arc::clone(&identity.certified_key),
            client_hello: Arc::clone(&captured_client_hello),
        });

        let mut config = ServerConfig::builder_with_provider(Arc::new(ring_provider()))
            .with_protocol_versions(&[&rustls::version::TLS12])?
            .with_no_client_auth()
            .with_cert_resolver(resolver);

        // Disable session resumption (rustls enables an in-memory session cache
        // by default under `std`; ticketer already defaults to NeverProducesTickets)
        // and leave ALPN empty.
        config.session_storage = Arc::new(NoServerSessionStorage {});
        config.alpn_protocols.clear();

        let conn = ServerConnection::new(Arc::new(config))?;

        Ok(Box::new(RustlsSession {
            conn,
            client_hello: captured_client_hello,
            handshake_complete: false,
            peer_closed: false,
        }))
    }

    fn identity_count(&self) -> usize {
        self.identities.len()
    }
}

/// Sans-I/O `rustls` TLS 1.2 server session.
pub struct RustlsSession {
    conn: ServerConnection,
    client_hello: Arc<Mutex<Option<ClientHelloInfo>>>,
    handshake_complete: bool,
    peer_closed: bool,
}

impl fmt::Debug for RustlsSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("RustlsSession")
            .field("handshake_complete", &self.handshake_complete)
            .field("peer_closed", &self.peer_closed)
            .field("wants_write", &self.conn.wants_write())
            .finish()
    }
}

impl RustlsSession {
    fn feed_bytes(
        &mut self,
        mut input: &[u8],
        mut plaintext_out: Option<&mut BytesMut>,
    ) -> Result<(), TlsError> {
        if self.peer_closed {
            return Err(TlsError::CloseNotify);
        }

        if input.is_empty() {
            let io_state = self.conn.process_new_packets().map_err(map_rustls_error)?;
            if let Some(out) = plaintext_out.as_deref_mut() {
                self.drain_plaintext(out)?;
            }
            if io_state.peer_has_closed() {
                self.peer_closed = true;
                return Err(TlsError::CloseNotify);
            }
            return Ok(());
        }

        // Loop until the entire slice is fed: rustls reads at most 4 KB per
        // `read_tls` call and caps buffered plaintext, so we process packets
        // and drain plaintext after every chunk.
        while !input.is_empty() {
            let read = self
                .conn
                .read_tls(&mut input)
                .map_err(|err| TlsError::Io(err.to_string()))?;

            let io_state = self.conn.process_new_packets().map_err(map_rustls_error)?;

            if let Some(out) = plaintext_out.as_deref_mut() {
                self.drain_plaintext(out)?;
            }

            if io_state.peer_has_closed() {
                self.peer_closed = true;
                return Err(TlsError::CloseNotify);
            }

            if read == 0 {
                self.peer_closed = true;
                return Err(TlsError::CloseNotify);
            }
        }

        Ok(())
    }

    fn drain_plaintext(&mut self, out: &mut BytesMut) -> Result<(), TlsError> {
        let mut reader = self.conn.reader();
        loop {
            match reader.fill_buf() {
                Ok([]) => {
                    // rustls returns an empty slice only after receiving
                    // close_notify and exhausting all buffered plaintext.
                    self.peer_closed = true;
                    return Err(TlsError::CloseNotify);
                }
                Ok(chunk) => {
                    let len = chunk.len();
                    out.extend_from_slice(chunk);
                    reader.consume(len);
                }
                Err(err) if err.kind() == io::ErrorKind::WouldBlock => break,
                Err(err) => return Err(TlsError::Io(err.to_string())),
            }
        }
        Ok(())
    }

    fn drain_outgoing_into(&mut self, out: &mut Vec<u8>) -> Result<(), TlsError> {
        while self.conn.wants_write() {
            let written = self
                .conn
                .write_tls(out)
                .map_err(|err| TlsError::Io(err.to_string()))?;
            if written == 0 {
                break;
            }
        }
        Ok(())
    }
}

impl TlsSession for RustlsSession {
    fn feed_handshake(&mut self, bytes: &[u8]) -> Result<(), TlsError> {
        if self.handshake_complete {
            return Err(TlsError::HandshakeAlreadyComplete);
        }

        self.feed_bytes(bytes, None)?;

        if !self.conn.is_handshaking() && !self.conn.wants_write() {
            self.handshake_complete = true;
        }
        Ok(())
    }

    fn take_outgoing(&mut self) -> Result<Bytes, TlsError> {
        let mut out = Vec::new();
        self.drain_outgoing_into(&mut out)?;

        if !self.conn.is_handshaking() && !self.conn.wants_write() {
            self.handshake_complete = true;
        }
        Ok(Bytes::from(out))
    }

    fn is_handshaking(&self) -> bool {
        !self.handshake_complete
    }

    fn encrypt(&mut self, plaintext: &[u8]) -> Result<Bytes, TlsError> {
        if self.is_handshaking() {
            return Err(TlsError::HandshakeNotComplete);
        }
        if self.peer_closed {
            return Err(TlsError::CloseNotify);
        }

        // Surface any fatal error stored on the connection even for empty input.
        self.conn.writer().flush().map_err(map_writer_io_error)?;

        if plaintext.is_empty() {
            return Ok(Bytes::new());
        }

        let mut out = Vec::with_capacity(plaintext.len().saturating_add(64));
        let mut remaining = plaintext;

        while !remaining.is_empty() {
            let written = self
                .conn
                .writer()
                .write(remaining)
                .map_err(map_writer_io_error)?;

            // Drain encrypted records on each iteration so rustls's internal
            // 64 KB outgoing buffer cap never blocks large plaintexts.
            self.drain_outgoing_into(&mut out)?;

            if written == 0 {
                return Err(TlsError::Io("TLS writer accepted 0 bytes".into()));
            }
            let Some(rest) = remaining.get(written..) else {
                return Err(TlsError::Io("TLS writer returned invalid length".into()));
            };
            remaining = rest;
        }

        self.drain_outgoing_into(&mut out)?;
        Ok(Bytes::from(out))
    }

    fn decrypt(&mut self, ciphertext: &[u8]) -> Result<Bytes, TlsError> {
        if self.is_handshaking() {
            return Err(TlsError::HandshakeNotComplete);
        }

        let mut out = BytesMut::new();
        self.feed_bytes(ciphertext, Some(&mut out))?;
        Ok(out.freeze())
    }

    fn client_hello(&self) -> Option<ClientHelloInfo> {
        self.client_hello
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }
}

#[allow(deprecated)] // rustls 0.23.48+ deprecated ring for lacking TLS 1.3 PQ KX; AAP is TLS 1.2 only and ring avoids CMake for Android NDK builds.
fn ring_provider() -> rustls::crypto::CryptoProvider {
    ring::default_provider()
}

fn verify_key_matches_leaf(
    signing_key: &dyn rustls::sign::SigningKey,
    leaf_spki_der: &[u8],
) -> Result<(), TlsError> {
    let Some(key_spki) = signing_key.public_key() else {
        return Err(TlsError::PublicKeyUnavailable);
    };
    if key_spki.as_ref() != leaf_spki_der {
        return Err(TlsError::KeyMismatch);
    }
    Ok(())
}

fn map_rustls_error(err: rustls::Error) -> TlsError {
    match err {
        rustls::Error::AlertReceived(alert) => TlsError::Alert {
            description: alert.as_str().map_or_else(
                || format!("Unknown(0x{:02x})", u8::from(alert)),
                str::to_owned,
            ),
        },
        other => TlsError::Rustls(other),
    }
}

fn map_writer_io_error(err: io::Error) -> TlsError {
    let msg = err.to_string();
    if let Some(inner) = err.into_inner() {
        if let Ok(rustls_err) = inner.downcast::<rustls::Error>() {
            return map_rustls_error(*rustls_err);
        }
    }
    TlsError::Io(msg)
}

#[cfg(test)]
mod tests {
    use rustls::sign::{Signer, SigningKey};
    use rustls::{SignatureAlgorithm, SignatureScheme};

    use super::*;

    #[derive(Debug)]
    struct NoPublicKeySigningKey;

    impl SigningKey for NoPublicKeySigningKey {
        fn choose_scheme(&self, _offered: &[SignatureScheme]) -> Option<Box<dyn Signer>> {
            None
        }

        fn algorithm(&self) -> SignatureAlgorithm {
            SignatureAlgorithm::RSA
        }
    }

    #[test]
    fn key_match_errors_when_signing_key_has_no_public_key() {
        let err = verify_key_matches_leaf(&NoPublicKeySigningKey, b"dummy-spki")
            .expect_err("missing public key must not skip verification");
        assert!(
            matches!(err, TlsError::PublicKeyUnavailable),
            "expected PublicKeyUnavailable, got {err:?}"
        );
    }
}
