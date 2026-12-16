//! Shared TLS 1.2 / X.509 v1 test fixtures and `rustls` client helpers for
//! `aap-core` integration tests.

#![allow(dead_code)]

use std::io::{self, Read, Write};
use std::sync::Arc;

use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::ring;
use rustls::pki_types::pem::PemObject;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{
    CertificateError, ClientConfig, ClientConnection, DigitallySignedStruct, Error as RustlsError,
    SignatureScheme,
};

use aap_core::error::TlsError;
use aap_core::tls::TlsSession;

pub const RSA_V1_CERT: &[u8] = include_bytes!("../fixtures/rsa_v1_cert.pem");
pub const RSA_V1_KEY: &[u8] = include_bytes!("../fixtures/rsa_v1_key.pem");
pub const ECDSA_V1_CERT: &[u8] = include_bytes!("../fixtures/ecdsa_v1_cert.pem");
pub const ECDSA_V1_KEY: &[u8] = include_bytes!("../fixtures/ecdsa_v1_key.pem");
pub const MISMATCHED_CERT: &[u8] = include_bytes!("../fixtures/mismatched_cert.pem");
pub const MISMATCHED_KEY: &[u8] = include_bytes!("../fixtures/mismatched_key.pem");
pub const EXPIRED_V1_CERT: &[u8] = include_bytes!("../fixtures/expired_v1_cert.pem");
pub const EXPIRED_V1_KEY: &[u8] = include_bytes!("../fixtures/expired_v1_key.pem");

#[allow(deprecated)] // Match library's TLS 1.2 ring provider.
pub fn test_ring_provider() -> rustls::crypto::CryptoProvider {
    ring::default_provider()
}

pub fn parse_first_cert_der(pem: &[u8]) -> CertificateDer<'static> {
    CertificateDer::from_pem_slice(pem).expect("fixture PEM contains a certificate")
}

/// Test-only client `ServerCertVerifier` that accepts X.509 v1 certificates.
///
/// `rustls`'s default `webpki` verifier rejects X.509 v1 certificates with
/// `UnsupportedCertVersion`, and `rustls::crypto::verify_tls12_signature`
/// delegates to `webpki` as well. Because Android Auto phone certificates are
/// X.509 v1 (and library code only implements the server side, never a
/// `ServerCertVerifier`), tests need this verifier to simulate a head unit
/// accepting (or selectively rejecting) a v1 server certificate.
#[derive(Debug)]
pub struct TestV1CertVerifier {
    expected_cert: Option<CertificateDer<'static>>,
    reject_with: Option<CertificateError>,
}

impl TestV1CertVerifier {
    pub fn accepting(expected_cert: CertificateDer<'static>) -> Self {
        Self {
            expected_cert: Some(expected_cert),
            reject_with: None,
        }
    }

    pub fn rejecting(err: CertificateError) -> Self {
        Self {
            expected_cert: None,
            reject_with: Some(err),
        }
    }
}

impl ServerCertVerifier for TestV1CertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, RustlsError> {
        if let Some(ref err) = self.reject_with {
            return Err(RustlsError::InvalidCertificate(err.clone()));
        }
        if let Some(ref expected) = self.expected_cert {
            if end_entity.as_ref() != expected.as_ref() {
                return Err(RustlsError::InvalidCertificate(
                    CertificateError::UnknownIssuer,
                ));
            }
        }
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        if let Some(ref expected) = self.expected_cert {
            if cert.as_ref() != expected.as_ref() {
                return Err(RustlsError::InvalidCertificate(
                    CertificateError::UnknownIssuer,
                ));
            }
        }
        if dss.signature().is_empty() {
            return Err(RustlsError::InvalidCertificate(
                CertificateError::BadSignature,
            ));
        }
        Ok(HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        Err(RustlsError::General(
            "TLS 1.3 should never be negotiated by AAP server".into(),
        ))
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![
            SignatureScheme::RSA_PKCS1_SHA256,
            SignatureScheme::RSA_PKCS1_SHA384,
            SignatureScheme::RSA_PKCS1_SHA512,
            SignatureScheme::RSA_PSS_SHA256,
            SignatureScheme::RSA_PSS_SHA384,
            SignatureScheme::RSA_PSS_SHA512,
            SignatureScheme::ECDSA_NISTP256_SHA256,
            SignatureScheme::ECDSA_NISTP384_SHA384,
        ]
    }
}

pub fn make_tls12_client(verifier: TestV1CertVerifier, sni: &str) -> ClientConnection {
    let config = ClientConfig::builder_with_provider(Arc::new(test_ring_provider()))
        .with_protocol_versions(&[&rustls::version::TLS12])
        .expect("TLS 1.2 supported")
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(verifier))
        .with_no_client_auth();
    let server_name = ServerName::try_from(sni.to_owned()).expect("valid test SNI");
    ClientConnection::new(Arc::new(config), server_name).expect("client connection created")
}

pub fn client_take_outgoing(client: &mut ClientConnection) -> Vec<u8> {
    let mut out = Vec::new();
    while client.wants_write() {
        let n = client.write_tls(&mut out).expect("write_tls into Vec");
        if n == 0 {
            break;
        }
    }
    out
}

pub fn client_feed(client: &mut ClientConnection, mut data: &[u8]) -> Result<(), RustlsError> {
    while !data.is_empty() {
        let n = client.read_tls(&mut data).expect("read_tls from slice");
        client.process_new_packets()?;
        if n == 0 {
            break;
        }
    }
    Ok(())
}

pub fn client_decrypt(
    client: &mut ClientConnection,
    mut data: &[u8],
) -> Result<Vec<u8>, RustlsError> {
    let mut out = Vec::new();
    let mut buf = [0u8; 4096];
    while !data.is_empty() {
        let n = client.read_tls(&mut data).expect("read_tls from slice");
        client.process_new_packets()?;
        loop {
            match client.reader().read(&mut buf) {
                Ok(0) => break,
                Ok(m) => out.extend_from_slice(buf.get(..m).expect("valid slice length")),
                Err(err) if err.kind() == io::ErrorKind::WouldBlock => break,
                Err(err) => panic!("unexpected client read error: {err}"),
            }
        }
        if n == 0 {
            break;
        }
    }
    Ok(out)
}

pub fn client_encrypt(client: &mut ClientConnection, mut plaintext: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    while !plaintext.is_empty() {
        let n = client
            .writer()
            .write(plaintext)
            .expect("client writer write");
        assert!(n > 0);
        out.extend_from_slice(&client_take_outgoing(client));
        plaintext = plaintext.get(n..).expect("valid remaining slice");
    }
    out.extend_from_slice(&client_take_outgoing(client));
    out
}

pub fn complete_handshake(server: &mut dyn TlsSession, client: &mut ClientConnection) {
    assert!(server.is_handshaking());
    assert!(
        server.take_outgoing().expect("take_outgoing").is_empty(),
        "server should not speak before ClientHello"
    );

    // Before handshake completes, encrypt and decrypt must fail.
    assert!(matches!(
        server.encrypt(b"early"),
        Err(TlsError::HandshakeNotComplete)
    ));
    assert!(matches!(
        server.decrypt(b"early"),
        Err(TlsError::HandshakeNotComplete)
    ));

    let mut rounds = 0usize;
    while server.is_handshaking() || client.is_handshaking() {
        rounds += 1;
        assert!(rounds <= 10, "TLS handshake did not converge");

        let c2s = client_take_outgoing(client);
        if !c2s.is_empty() {
            server.feed_handshake(&c2s).expect("server feed_handshake");
        }

        let s2c = server.take_outgoing().expect("server take_outgoing");
        if !s2c.is_empty() {
            client_feed(client, &s2c).expect("client feed");
        }
    }

    assert!(!server.is_handshaking());
    assert!(!client.is_handshaking());
    assert_eq!(
        client.protocol_version(),
        Some(rustls::ProtocolVersion::TLSv1_2)
    );
}
