//! Integration tests for `aap_core::tls` using X.509 v1 test fixtures and an
//! in-memory `rustls::ClientConnection` simulating a head unit.

use std::io::{self, Read, Write};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use proptest::prelude::*;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::ring;
use rustls::pki_types::pem::PemObject;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime};
use rustls::{
    CertificateError, ClientConfig, ClientConnection, DigitallySignedStruct, Error as RustlsError,
    ServerConfig, SignatureScheme,
};
use x509_parser::x509::X509Version;

use aap_core::error::{Error, TlsError};
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_core::tls::{TlsBackend, TlsSession};

const RSA_V1_CERT: &[u8] = include_bytes!("fixtures/rsa_v1_cert.pem");
const RSA_V1_KEY: &[u8] = include_bytes!("fixtures/rsa_v1_key.pem");
const ECDSA_V1_CERT: &[u8] = include_bytes!("fixtures/ecdsa_v1_cert.pem");
const ECDSA_V1_KEY: &[u8] = include_bytes!("fixtures/ecdsa_v1_key.pem");
const MISMATCHED_CERT: &[u8] = include_bytes!("fixtures/mismatched_cert.pem");
const MISMATCHED_KEY: &[u8] = include_bytes!("fixtures/mismatched_key.pem");
const EXPIRED_V1_CERT: &[u8] = include_bytes!("fixtures/expired_v1_cert.pem");
const EXPIRED_V1_KEY: &[u8] = include_bytes!("fixtures/expired_v1_key.pem");

#[allow(deprecated)] // Match library's TLS 1.2 ring provider.
fn test_ring_provider() -> rustls::crypto::CryptoProvider {
    ring::default_provider()
}

fn parse_first_cert_der(pem: &[u8]) -> CertificateDer<'static> {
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
struct TestV1CertVerifier {
    expected_cert: Option<CertificateDer<'static>>,
    reject_with: Option<CertificateError>,
}

impl TestV1CertVerifier {
    fn accepting(expected_cert: CertificateDer<'static>) -> Self {
        Self {
            expected_cert: Some(expected_cert),
            reject_with: None,
        }
    }

    fn rejecting(err: CertificateError) -> Self {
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

fn make_tls12_client(verifier: TestV1CertVerifier, sni: &str) -> ClientConnection {
    let config = ClientConfig::builder_with_provider(Arc::new(test_ring_provider()))
        .with_protocol_versions(&[&rustls::version::TLS12])
        .expect("TLS 1.2 supported")
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(verifier))
        .with_no_client_auth();
    let server_name = ServerName::try_from(sni.to_owned()).expect("valid test SNI");
    ClientConnection::new(Arc::new(config), server_name).expect("client connection created")
}

fn client_take_outgoing(client: &mut ClientConnection) -> Vec<u8> {
    let mut out = Vec::new();
    while client.wants_write() {
        let n = client.write_tls(&mut out).expect("write_tls into Vec");
        if n == 0 {
            break;
        }
    }
    out
}

fn client_feed(client: &mut ClientConnection, mut data: &[u8]) -> Result<(), RustlsError> {
    while !data.is_empty() {
        let n = client.read_tls(&mut data).expect("read_tls from slice");
        client.process_new_packets()?;
        if n == 0 {
            break;
        }
    }
    Ok(())
}

fn client_decrypt(client: &mut ClientConnection, mut data: &[u8]) -> Result<Vec<u8>, RustlsError> {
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

fn client_encrypt(client: &mut ClientConnection, mut plaintext: &[u8]) -> Vec<u8> {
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

fn complete_handshake(server: &mut dyn TlsSession, client: &mut ClientConnection) {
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

#[test]
fn fixtures_are_x509_v1_and_import_succeeds() {
    for (label, cert_pem, key_pem, expected_cn) in [
        ("rsa-v1", RSA_V1_CERT, RSA_V1_KEY, "CN=rustauto-test-rsa"),
        (
            "ecdsa-v1",
            ECDSA_V1_CERT,
            ECDSA_V1_KEY,
            "CN=rustauto-test-ecdsa",
        ),
    ] {
        // Independently verify with x509-parser that the fixture is truly X.509 v1.
        let cert_der = parse_first_cert_der(cert_pem);
        let (rem, parsed) =
            x509_parser::parse_x509_certificate(cert_der.as_ref()).expect("parse fixture cert");
        assert!(rem.is_empty());
        assert_eq!(
            parsed.version(),
            X509Version::V1,
            "fixture {label} must be X.509 v1"
        );

        // Confirm rustls::ServerConfig::with_single_cert would reject this v1 cert
        // (proving our fixture genuinely exercises the v1 workaround).
        let key_der = PrivateKeyDer::from_pem_slice(key_pem).expect("fixture key PEM");
        let single_cert_err = ServerConfig::builder_with_provider(Arc::new(test_ring_provider()))
            .with_protocol_versions(&[&rustls::version::TLS12])
            .expect("TLS 1.2")
            .with_no_client_auth()
            .with_single_cert(vec![cert_der], key_der)
            .expect_err("with_single_cert must reject v1 cert");
        assert!(
            matches!(
                single_cert_err,
                RustlsError::InvalidCertificate(CertificateError::Other(_))
            ) && format!("{single_cert_err:?}").contains("UnsupportedCertVersion"),
            "expected UnsupportedCertVersion for v1 cert {label}, got {single_cert_err:?}"
        );

        let identity =
            PhoneIdentity::from_pem(cert_pem, key_pem, label.to_owned()).expect("import v1 cert");
        assert_eq!(identity.label(), label);
        assert_eq!(identity.chain_len(), 1);
        assert_eq!(identity.cert_info().version, 1);
        assert!(
            identity.cert_info().subject.contains(expected_cn),
            "unexpected subject: {}",
            identity.cert_info().subject
        );
        assert!(identity.cert_info().validity.not_before < identity.cert_info().validity.not_after);
        assert!(!identity.cert_info().validity.not_before_display.is_empty());
        assert!(!identity.cert_info().validity.not_after_display.is_empty());
    }
}

#[test]
fn mismatched_key_fails_with_key_mismatch() {
    // Dedicated mismatched RSA-2048 cert + different RSA-2048 key.
    let err = PhoneIdentity::from_pem(MISMATCHED_CERT, MISMATCHED_KEY, "mismatch".into())
        .expect_err("mismatched RSA pair must fail");
    assert!(
        matches!(err, TlsError::KeyMismatch),
        "expected KeyMismatch, got {err:?}"
    );

    // Cross-algorithm mismatches.
    let err = PhoneIdentity::from_pem(RSA_V1_CERT, ECDSA_V1_KEY, "rsa-cert-ecdsa-key".into())
        .expect_err("RSA cert with ECDSA key must fail");
    assert!(matches!(err, TlsError::KeyMismatch));

    let err = PhoneIdentity::from_pem(ECDSA_V1_CERT, RSA_V1_KEY, "ecdsa-cert-rsa-key".into())
        .expect_err("ECDSA cert with RSA key must fail");
    assert!(matches!(err, TlsError::KeyMismatch));
}

#[test]
fn expired_v1_certificate_is_accepted_not_rejected() {
    let identity = PhoneIdentity::from_pem(EXPIRED_V1_CERT, EXPIRED_V1_KEY, "expired".into())
        .expect("expired certificate must be imported with warning only");
    assert_eq!(identity.cert_info().version, 1);
    assert!(
        identity
            .cert_info()
            .subject
            .contains("CN=rustauto-test-expired")
    );

    let now_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("system clock after epoch")
        .as_secs();
    let now_i64 = i64::try_from(now_secs).expect("unix timestamp fits in i64");
    assert!(
        identity.cert_info().validity.not_after < now_i64,
        "fixture must actually be expired"
    );

    // An expired v1 identity still completes a TLS 1.2 handshake.
    let backend = RustlsBackend::new(vec![identity]).expect("backend created");
    let mut server = backend.new_session(0).expect("session created");
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(EXPIRED_V1_CERT)),
        "headunit.test",
    );
    complete_handshake(server.as_mut(), &mut client);
}

#[test]
fn import_and_backend_validation_errors() {
    assert!(matches!(
        PhoneIdentity::from_pem(b"", RSA_V1_KEY, "empty-cert".into()),
        Err(TlsError::NoCertificate)
    ));
    assert!(matches!(
        PhoneIdentity::from_pem(RSA_V1_KEY, RSA_V1_KEY, "wrong-pem-type".into()),
        Err(TlsError::NoCertificate)
    ));
    assert!(matches!(
        PhoneIdentity::from_pem(RSA_V1_CERT, b"", "empty-key".into()),
        Err(TlsError::NoPrivateKey)
    ));
    assert!(matches!(
        PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_CERT, "cert-as-key".into()),
        Err(TlsError::NoPrivateKey)
    ));

    let bad_cert_pem = b"-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";
    assert!(matches!(
        PhoneIdentity::from_pem(bad_cert_pem, RSA_V1_KEY, "corrupt-der".into()),
        Err(TlsError::CertParse(_))
    ));

    assert!(matches!(
        RustlsBackend::new(Vec::new()),
        Err(TlsError::NoIdentities)
    ));

    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa".into()).expect("rsa import");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend created");
    assert_eq!(backend.identity_count(), 1);
    assert!(matches!(
        backend.new_session(1),
        Err(TlsError::InvalidIdentityIndex { index: 1, count: 1 })
    ));

    // Top-level Error wraps TlsError via #[from].
    let top_level: Error = TlsError::NoIdentities.into();
    assert!(matches!(top_level, Error::Tls(TlsError::NoIdentities)));
}

#[test]
fn full_handshake_and_bidirectional_crypto_rsa_and_ecdsa() {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".into()).expect("rsa");
    let ecdsa =
        PhoneIdentity::from_pem(ECDSA_V1_CERT, ECDSA_V1_KEY, "ecdsa-v1".into()).expect("ecdsa");
    let backend = RustlsBackend::new(vec![rsa, ecdsa]).expect("backend");
    assert_eq!(backend.identity_count(), 2);

    for (idx, cert_pem, sni) in [
        (0usize, RSA_V1_CERT, "rsa.headunit.test"),
        (1usize, ECDSA_V1_CERT, "ecdsa.headunit.test"),
    ] {
        let mut server = backend.new_session(idx).expect("new_session");
        assert!(server.client_hello().is_none());

        let mut client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(cert_pem)),
            sni,
        );
        complete_handshake(server.as_mut(), &mut client);

        // Feeding handshake bytes after completion must error cleanly.
        assert!(matches!(
            server.feed_handshake(b"extra"),
            Err(TlsError::HandshakeAlreadyComplete)
        ));

        // ClientHelloInfo must have been recorded with the client's offered suites.
        let ch = server.client_hello().expect("ClientHelloInfo captured");
        assert_eq!(ch.server_name.as_deref(), Some(sni));
        assert!(
            !ch.cipher_suites.is_empty(),
            "cipher_suites should be populated"
        );
        assert!(
            !ch.signature_schemes.is_empty(),
            "signature_schemes should be populated"
        );
        assert!(
            ch.cipher_suites
                .iter()
                .any(|(_, name)| name.starts_with("TLS_ECDHE_")),
            "expected TLS 1.2 ECDHE suites in {:?}",
            ch.cipher_suites
        );

        // Server -> Client: empty, small, and multi-record (>64 KB) plaintexts.
        let empty_ct = server.encrypt(b"").expect("encrypt empty");
        assert!(empty_ct.is_empty());

        for msg in [
            b"hello head unit".as_slice(),
            &vec![0xA5u8; 16_384],
            &vec![0x5Au8; 75_000],
        ] {
            let ct = server.encrypt(msg).expect("server encrypt");
            assert!(!ct.is_empty());
            let pt = client_decrypt(&mut client, &ct).expect("client decrypt appdata");
            assert_eq!(pt.as_slice(), msg);
        }

        // Client -> Server: small and multi-record (>64 KB) plaintexts.
        for msg in [
            b"hello phone".as_slice(),
            &vec![0x3Cu8; 16_385],
            &vec![0xC3u8; 80_000],
        ] {
            let ct = client_encrypt(&mut client, msg);
            let pt = server.decrypt(&ct).expect("server decrypt");
            assert_eq!(pt.as_ref(), msg);
        }
    }
}

#[test]
fn decrypt_handles_split_and_coalesced_records() {
    let ecdsa =
        PhoneIdentity::from_pem(ECDSA_V1_CERT, ECDSA_V1_KEY, "ecdsa-v1".into()).expect("ecdsa");
    let backend = RustlsBackend::new(vec![ecdsa]).expect("backend");
    let mut server = backend.new_session(0).expect("session");
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(ECDSA_V1_CERT)),
        "coalesce.test",
    );
    complete_handshake(server.as_mut(), &mut client);

    // 1. Multiple TLS records coalesced into a single decrypt() call.
    let mut expected = Vec::new();
    let mut combined_ct = Vec::new();
    for msg in [
        b"first record".as_slice(),
        b"second record".as_slice(),
        &vec![0x42u8; 40_000], // spans multiple TLS records
        b"final record".as_slice(),
    ] {
        expected.extend_from_slice(msg);
        combined_ct.extend_from_slice(&client_encrypt(&mut client, msg));
    }

    let decrypted = server.decrypt(&combined_ct).expect("coalesced decrypt");
    assert_eq!(decrypted.as_ref(), expected.as_slice());

    // 2. Single + multi-record ciphertext split byte-by-byte across calls.
    let split_msg: Vec<u8> = (0u8..=255).cycle().take(20_000).collect();
    let split_ct = client_encrypt(&mut client, &split_msg);
    let mut recovered = Vec::new();
    let mut saw_empty_partial = false;
    for chunk in split_ct.chunks(1) {
        let piece = server.decrypt(chunk).expect("1-byte chunk decrypt");
        if piece.is_empty() {
            saw_empty_partial = true;
        }
        recovered.extend_from_slice(&piece);
    }
    assert!(saw_empty_partial, "partial TLS record should yield empty");
    assert_eq!(recovered, split_msg);
}

#[test]
fn tls13_only_client_fails_handshake() {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".into()).expect("rsa");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend");
    let mut server = backend.new_session(0).expect("session");

    let client_config = ClientConfig::builder_with_provider(Arc::new(test_ring_provider()))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .expect("TLS 1.3 supported on client")
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(TestV1CertVerifier::accepting(
            parse_first_cert_der(RSA_V1_CERT),
        )))
        .with_no_client_auth();
    let server_name = ServerName::try_from("tls13.test".to_owned()).expect("valid SNI");
    let mut client =
        ClientConnection::new(Arc::new(client_config), server_name).expect("tls13 client");

    let client_hello = client_take_outgoing(&mut client);
    assert!(!client_hello.is_empty());

    let err = server
        .feed_handshake(&client_hello)
        .expect_err("TLS 1.3-only ClientHello must fail");
    assert!(
        matches!(err, TlsError::Rustls(_)),
        "expected Rustls protocol error, got {err:?}"
    );
    assert!(server.is_handshaking());

    // Server should have queued a fatal alert that can still be drained safely.
    let alert_out = server.take_outgoing().expect("drain alert");
    assert!(!alert_out.is_empty());
}

#[test]
fn peer_fatal_alert_and_identity_retry_work() {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".into()).expect("rsa");
    let ecdsa =
        PhoneIdentity::from_pem(ECDSA_V1_CERT, ECDSA_V1_KEY, "ecdsa-v1".into()).expect("ecdsa");
    let backend = RustlsBackend::new(vec![rsa, ecdsa]).expect("backend");

    // Attempt 0: head unit rejects RSA cert and sends fatal UnknownCA alert.
    let mut server0 = backend.new_session(0).expect("session 0");
    let mut rejecting_client = make_tls12_client(
        TestV1CertVerifier::rejecting(CertificateError::UnknownIssuer),
        "retry.test",
    );

    let ch = client_take_outgoing(&mut rejecting_client);
    server0.feed_handshake(&ch).expect("server processes CH");
    let server_flight = server0.take_outgoing().expect("server flight 1");
    let client_err =
        client_feed(&mut rejecting_client, &server_flight).expect_err("client rejects server cert");
    assert!(matches!(client_err, RustlsError::InvalidCertificate(_)));

    let alert_bytes = client_take_outgoing(&mut rejecting_client);
    assert!(!alert_bytes.is_empty());
    let server_err = server0
        .feed_handshake(&alert_bytes)
        .expect_err("server surfaces peer fatal alert");
    assert!(
        matches!(server_err, TlsError::Alert { ref description } if description == "UnknownCA"),
        "expected UnknownCA alert, got {server_err:?}"
    );

    // Attempt 1: caller retries with identity index 1 (ECDSA) and succeeds.
    let mut server1 = backend.new_session(1).expect("session 1");
    let mut accepting_client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(ECDSA_V1_CERT)),
        "retry.test",
    );
    complete_handshake(server1.as_mut(), &mut accepting_client);
}

#[test]
fn close_notify_returns_error() {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".into()).expect("rsa");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend");
    let mut server = backend.new_session(0).expect("session");
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "close.test",
    );
    complete_handshake(server.as_mut(), &mut client);

    // Exchange one message first.
    let ct = client_encrypt(&mut client, b"ping");
    assert_eq!(
        server.decrypt(&ct).expect("decrypt ping"),
        Bytes::from_static(b"ping")
    );

    // Peer sends close_notify.
    client.send_close_notify();
    let close_ct = client_take_outgoing(&mut client);
    assert!(!close_ct.is_empty());

    assert!(matches!(
        server.decrypt(&close_ct),
        Err(TlsError::CloseNotify)
    ));
    // Subsequent operations stay failed with CloseNotify.
    assert!(matches!(server.decrypt(b""), Err(TlsError::CloseNotify)));
    assert!(matches!(
        server.encrypt(b"after close"),
        Err(TlsError::CloseNotify)
    ));
}

#[test]
fn garbage_input_returns_error_and_never_panics() {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".into()).expect("rsa");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend");

    // Various malformed / garbage inputs during handshake.
    let garbage_cases: Vec<Vec<u8>> = vec![
        vec![0xFF; 16],
        vec![0x00; 32],
        b"GET / HTTP/1.1\r\n\r\n".to_vec(),
        // Invalid TLS content type (0x99).
        vec![0x99, 0x03, 0x03, 0x00, 0x05, 1, 2, 3, 4, 5],
        // Oversized TLS record length (0x7FFF > 18432).
        vec![0x16, 0x03, 0x03, 0x7F, 0xFF, 1, 2, 3, 4, 5],
        // Large 24 KB garbage buffer.
        (0u8..=255).cycle().take(24_000).collect(),
    ];

    for garbage in &garbage_cases {
        let mut session = backend.new_session(0).expect("session");
        let res = session.feed_handshake(garbage);
        assert!(
            res.is_err(),
            "garbage handshake input of len {} must fail",
            garbage.len()
        );
    }

    // Garbage and tampered ciphertext after handshake completes.
    for garbage in &garbage_cases {
        let mut server = backend.new_session(0).expect("session");
        let mut client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
            "garbage.test",
        );
        complete_handshake(server.as_mut(), &mut client);
        let res = server.decrypt(garbage);
        assert!(
            res.is_err(),
            "garbage decrypt input of len {} must fail",
            garbage.len()
        );
    }

    // Bit-flipped valid TLS record fails AEAD authentication.
    let mut server = backend.new_session(0).expect("session");
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "tamper.test",
    );
    complete_handshake(server.as_mut(), &mut client);
    let mut ct = client_encrypt(&mut client, b"authenticated payload");
    let last = ct.last_mut().expect("non-empty ciphertext");
    *last ^= 0x01;
    assert!(matches!(server.decrypt(&ct), Err(TlsError::Rustls(_))));
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(24))]

    #[test]
    fn proptest_random_chunk_sizes_and_coalesced_records(
        messages in prop::collection::vec(prop::collection::vec(any::<u8>(), 0..=8192), 1..=8),
        chunk_sizes in prop::collection::vec(0usize..=2048, 1..=32),
    ) {
        let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa".into()).expect("rsa");
        let backend = RustlsBackend::new(vec![rsa]).expect("backend");
        let mut server = backend.new_session(0).expect("session");
        let mut client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
            "prop.test",
        );
        complete_handshake(server.as_mut(), &mut client);

        // Client -> Server with random chunk sizes across coalesced records.
        let mut expected_c2s = Vec::new();
        let mut wire_c2s = Vec::new();
        for msg in &messages {
            expected_c2s.extend_from_slice(msg);
            if !msg.is_empty() {
                wire_c2s.extend_from_slice(&client_encrypt(&mut client, msg));
            }
        }

        let mut offset = 0usize;
        let mut chunk_idx = 0usize;
        let mut got_c2s = Vec::new();
        while offset < wire_c2s.len() {
            let requested = chunk_sizes
                .get(chunk_idx % chunk_sizes.len())
                .copied()
                .unwrap_or(1);
            chunk_idx = chunk_idx.saturating_add(1);
            if requested == 0 {
                let empty = server.decrypt(&[]).expect("empty decrypt");
                got_c2s.extend_from_slice(&empty);
                // Ensure progress if all chunk sizes happen to be 0.
                if chunk_sizes.iter().all(|&s| s == 0) {
                    let end = offset.saturating_add(1).min(wire_c2s.len());
                    let slice = wire_c2s.get(offset..end).expect("valid range");
                    got_c2s.extend_from_slice(&server.decrypt(slice).expect("decrypt"));
                    offset = end;
                }
                continue;
            }
            let end = offset.saturating_add(requested).min(wire_c2s.len());
            let slice = wire_c2s.get(offset..end).expect("valid range");
            got_c2s.extend_from_slice(&server.decrypt(slice).expect("decrypt chunk"));
            offset = end;
        }
        prop_assert_eq!(got_c2s, expected_c2s);

        // Server -> Client for every message.
        for msg in &messages {
            let ct = server.encrypt(msg).expect("server encrypt");
            if msg.is_empty() {
                prop_assert!(ct.is_empty());
            } else {
                let pt = client_decrypt(&mut client, &ct).expect("client decrypt");
                prop_assert_eq!(&pt, msg);
            }
        }
    }

    #[test]
    fn proptest_garbage_never_panics(
        bytes in prop::collection::vec(any::<u8>(), 0..=4096),
        split_at in 0usize..=4096,
    ) {
        let ecdsa = PhoneIdentity::from_pem(ECDSA_V1_CERT, ECDSA_V1_KEY, "ecdsa".into()).expect("ecdsa");
        let backend = RustlsBackend::new(vec![ecdsa]).expect("backend");
        let mut session = backend.new_session(0).expect("session");

        let cut = split_at.min(bytes.len());
        let first = bytes.get(..cut).expect("valid prefix");
        let second = bytes.get(cut..).expect("valid suffix");
        let _ = session.feed_handshake(first);
        let _ = session.feed_handshake(second);
        let _ = session.take_outgoing();
    }
}
