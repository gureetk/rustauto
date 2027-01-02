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

use aap_core::error::{TlsError, TransportError};
use aap_core::events::{EventReceiver, event_channel};
use aap_core::tls::TlsSession;
use aap_core::transport::{SharedTls, Transport, TransportConfig, TransportHandle};

pub const RSA_V1_CERT: &[u8] = include_bytes!("../fixtures/rsa_v1_cert.pem");
pub const RSA_V1_KEY: &[u8] = include_bytes!("../fixtures/rsa_v1_key.pem");
pub const ECDSA_V1_CERT: &[u8] = include_bytes!("../fixtures/ecdsa_v1_cert.pem");
pub const ECDSA_V1_KEY: &[u8] = include_bytes!("../fixtures/ecdsa_v1_key.pem");
pub const MISMATCHED_CERT: &[u8] = include_bytes!("../fixtures/mismatched_cert.pem");
pub const MISMATCHED_KEY: &[u8] = include_bytes!("../fixtures/mismatched_key.pem");
pub const EXPIRED_V1_CERT: &[u8] = include_bytes!("../fixtures/expired_v1_cert.pem");
pub const EXPIRED_V1_KEY: &[u8] = include_bytes!("../fixtures/expired_v1_key.pem");

/// A transport over any `reader` and `writer`. Its shutdown can't interrupt a
/// blocked `read()`: that takes the peer to close.
pub fn spawn_transport<R, W>(
    reader: R,
    writer: W,
    tls: SharedTls,
    config: TransportConfig,
) -> Result<(TransportHandle, EventReceiver), TransportError>
where
    R: Read + Send + 'static,
    W: Write + Send + 'static,
{
    let (events, event_rx) = event_channel();
    let no_closer = Box::new(|| {});
    let handle = Transport::spawn_with_closer(reader, writer, tls, config, no_closer, events)?;
    Ok((handle, event_rx))
}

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

// ---------------------------------------------------------------------------
// Scripted FakeHeadUnit working over both TCP and UnixStream
// ---------------------------------------------------------------------------

use std::net::TcpStream;
#[cfg(unix)]
use std::os::unix::net::UnixStream;
use std::time::Duration;

use aap_proto::wifi;
use bytes::Bytes;

use aap_core::av::{self, AvMessage};
use aap_core::control::{self, CONTROL_CHANNEL_ID, ControlMessage, VersionStatus};
use aap_core::framing::{self, Frame, FrameDecoder, Message, MessageFlags, Reassembler};

pub const TEST_TIMEOUT: Duration = Duration::from_secs(5);

pub const CH_SENSOR: u8 = 1;
pub const CH_AUDIO: u8 = 2;
pub const CH_VIDEO: u8 = 3;
pub const CH_INPUT: u8 = 4;
pub const CH_VENDOR: u8 = 5;

pub fn realistic_service_discovery_response() -> wifi::ServiceDiscoveryResponse {
    wifi::ServiceDiscoveryResponse {
        channels: vec![
            wifi::ChannelDescriptor {
                channel_id: u32::from(CH_SENSOR),
                sensor_channel: Some(wifi::SensorChannel {
                    sensors: vec![
                        wifi::Sensor {
                            r#type: wifi::sensor_type::Enum::DrivingStatus as i32,
                        },
                        wifi::Sensor {
                            r#type: wifi::sensor_type::Enum::NightData as i32,
                        },
                    ],
                }),
                av_channel: None,
                input_channel: None,
                av_input_channel: None,
                bluetooth_channel: None,
                navigation_channel: None,
                media_info_channel: None,
                vendor_extension_channel: None,
                wifi_channel: None,
            },
            wifi::ChannelDescriptor {
                channel_id: u32::from(CH_AUDIO),
                sensor_channel: None,
                av_channel: Some(wifi::AvChannel {
                    stream_type: wifi::av_stream_type::Enum::Audio as i32,
                    audio_type: Some(wifi::audio_type::Enum::Media as i32),
                    audio_configs: vec![wifi::AudioConfig {
                        sample_rate: 48_000,
                        bit_depth: 16,
                        channel_count: 2,
                    }],
                    video_configs: Vec::new(),
                    available_while_in_call: Some(false),
                    display_type: None,
                }),
                input_channel: None,
                av_input_channel: None,
                bluetooth_channel: None,
                navigation_channel: None,
                media_info_channel: None,
                vendor_extension_channel: None,
                wifi_channel: None,
            },
            wifi::ChannelDescriptor {
                channel_id: u32::from(CH_VIDEO),
                sensor_channel: None,
                av_channel: Some(wifi::AvChannel {
                    stream_type: wifi::av_stream_type::Enum::Video as i32,
                    audio_type: None,
                    audio_configs: Vec::new(),
                    video_configs: vec![
                        wifi::VideoConfig {
                            video_resolution: wifi::video_resolution::Enum::_720p as i32,
                            video_fps: wifi::video_fps::Enum::_30 as i32,
                            margin_width: 256,
                            margin_height: 120,
                            dpi: 160,
                            additional_depth: Some(0),
                            video_codec_type: None,
                            ui_config: None,
                        },
                        wifi::VideoConfig {
                            video_resolution: wifi::video_resolution::Enum::_1080p as i32,
                            video_fps: wifi::video_fps::Enum::_60 as i32,
                            margin_width: 0,
                            margin_height: 0,
                            dpi: 240,
                            additional_depth: None,
                            video_codec_type: None,
                            ui_config: None,
                        },
                    ],
                    available_while_in_call: Some(true),
                    display_type: None,
                }),
                input_channel: None,
                av_input_channel: None,
                bluetooth_channel: None,
                navigation_channel: None,
                media_info_channel: None,
                vendor_extension_channel: None,
                wifi_channel: None,
            },
            wifi::ChannelDescriptor {
                channel_id: u32::from(CH_INPUT),
                sensor_channel: None,
                av_channel: None,
                input_channel: Some(wifi::InputChannel {
                    supported_keycodes: vec![1, 3, 4, 5, 6, 85, 87, 88],
                    touch_screen_config: vec![wifi::TouchScreenConfig {
                        width: 1280,
                        height: 720,
                        r#type: None,
                        is_secondary: None,
                    }],
                    touch_pad_config: Vec::new(),
                }),
                av_input_channel: None,
                bluetooth_channel: None,
                navigation_channel: None,
                media_info_channel: None,
                vendor_extension_channel: None,
                wifi_channel: None,
            },
            wifi::ChannelDescriptor {
                channel_id: u32::from(CH_VENDOR),
                sensor_channel: None,
                av_channel: None,
                input_channel: None,
                av_input_channel: None,
                bluetooth_channel: None,
                navigation_channel: None,
                media_info_channel: None,
                vendor_extension_channel: Some(wifi::VendorExtensionChannel {
                    name: "com.example.oem".to_owned(),
                    package_white_list: vec!["com.example.app".to_owned()],
                    data: None,
                }),
                wifi_channel: None,
            },
        ],
        head_unit_name: "Desk Head Unit".to_owned(),
        car_model: "Golf".to_owned(),
        car_year: "2024".to_owned(),
        car_serial: "VW-12345".to_owned(),
        left_hand_drive_vehicle: true,
        headunit_manufacturer: "ExampleAuto".to_owned(),
        headunit_model: "DHU-2".to_owned(),
        sw_build: "2024.12".to_owned(),
        sw_version: "2.1".to_owned(),
        can_play_native_media_during_vr: true,
        hide_clock: Some(false),
    }
}

/// Stream read-timeout setter implemented for `TcpStream` and `UnixStream`.
pub trait TimeoutStream: Read + Write {
    fn set_stream_read_timeout(&self, timeout: Option<Duration>) -> io::Result<()>;
}

impl TimeoutStream for TcpStream {
    fn set_stream_read_timeout(&self, timeout: Option<Duration>) -> io::Result<()> {
        self.set_read_timeout(timeout)
    }
}

#[cfg(unix)]
impl TimeoutStream for UnixStream {
    fn set_stream_read_timeout(&self, timeout: Option<Duration>) -> io::Result<()> {
        self.set_read_timeout(timeout)
    }
}

/// Scripted fake head unit for integration tests over any blocking stream
/// (`TcpStream` or `UnixStream`).
pub struct FakeHeadUnit<S> {
    pub stream: S,
    decoder: FrameDecoder,
    reassembler: Reassembler,
    pub tls: ClientConnection,
    pub withhold_video_acks: bool,
}

#[cfg(unix)]
impl FakeHeadUnit<UnixStream> {
    pub fn from_unix(stream: UnixStream, tls: ClientConnection) -> Self {
        stream
            .set_read_timeout(Some(TEST_TIMEOUT))
            .expect("set HU Unix read timeout");
        stream
            .set_write_timeout(Some(TEST_TIMEOUT))
            .expect("set HU Unix write timeout");
        Self::new(stream, tls)
    }
}

impl FakeHeadUnit<TcpStream> {
    pub fn from_tcp(stream: TcpStream, tls: ClientConnection) -> Self {
        let _ = stream.set_nodelay(true);
        stream
            .set_read_timeout(Some(TEST_TIMEOUT))
            .expect("set HU TCP read timeout");
        stream
            .set_write_timeout(Some(TEST_TIMEOUT))
            .expect("set HU TCP write timeout");
        Self::new(stream, tls)
    }
}

impl<S: Read + Write> FakeHeadUnit<S> {
    pub fn new(stream: S, tls: ClientConnection) -> Self {
        Self {
            stream,
            decoder: FrameDecoder::new(),
            reassembler: Reassembler::default(),
            tls,
            withhold_video_acks: false,
        }
    }

    pub fn send_raw(&mut self, channel: u8, flags: MessageFlags, payload: Bytes) {
        let frames = framing::split_message(channel, flags, payload).expect("split HU message");
        for frame in frames {
            let wire_frame = if frame.encrypted {
                let ct = client_encrypt(&mut self.tls, &frame.payload);
                Frame {
                    payload: Bytes::from(ct),
                    ..frame
                }
            } else {
                frame
            };
            let encoded = wire_frame.encode().expect("encode HU frame");
            self.stream.write_all(&encoded).expect("HU write_all");
        }
    }

    pub fn send_control(
        &mut self,
        channel: u8,
        control: bool,
        encrypted: bool,
        msg: &ControlMessage,
    ) {
        self.send_raw(
            channel,
            MessageFlags::new(control, encrypted),
            control::encode(msg),
        );
    }

    pub fn send_av(&mut self, channel: u8, msg: &AvMessage) {
        self.send_raw(channel, MessageFlags::new(false, true), av::encode(msg));
    }

    pub fn recv_message(&mut self) -> Message {
        let (msg, _) = self.recv_message_with_wire_frames();
        msg
    }

    /// Receives one complete AAP message along with the list of raw decoded wire
    /// [`Frame`]s (before decryption) that carried it.
    pub fn recv_message_with_wire_frames(&mut self) -> (Message, Vec<Frame>) {
        let mut buf = [0u8; 16_384];
        let mut wire_frames = Vec::new();
        loop {
            while let Some(raw_frame) = self.decoder.next_frame().expect("HU decode frame") {
                wire_frames.push(raw_frame.clone());
                let frame = if raw_frame.encrypted {
                    let pt = client_decrypt(&mut self.tls, &raw_frame.payload)
                        .expect("HU client_decrypt");
                    Frame {
                        payload: Bytes::from(pt),
                        ..raw_frame
                    }
                } else {
                    raw_frame
                };
                if let Some(msg) = self.reassembler.push(frame).expect("HU reassemble") {
                    return (msg, wire_frames);
                }
            }

            let n = match self.stream.read(&mut buf) {
                Ok(0) => panic!("HU hit unexpected EOF while waiting for message"),
                Ok(n) => n,
                Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
                Err(err) => panic!("HU read failed: {err}"),
            };
            self.decoder.push(buf.get(..n).expect("valid read len"));
        }
    }

    /// Receives the next control message, skipping the phone's key
    /// `BINDING_REQUEST` on the input channel, its night mode
    /// `SENSOR_START_REQUEST` on the sensor channel and its `SETUP_REQUEST`
    /// on the audio channel.
    pub fn recv_control(&mut self) -> (Message, ControlMessage) {
        loop {
            let msg = self.recv_message();
            if (msg.channel == CH_INPUT || msg.channel == CH_SENSOR || msg.channel == CH_AUDIO)
                && !msg.flags.control
            {
                continue;
            }
            let decoded = control::decode(&msg.payload).expect("HU decode control message");
            return (msg, decoded);
        }
    }

    /// Receives the next AV message on `expected_channel`, answering any
    /// interleaved keepalive `PING_REQUEST`s on channel 0.
    pub fn recv_av(&mut self, expected_channel: u8) -> (Message, AvMessage, Vec<Frame>) {
        loop {
            let (msg, frames) = self.recv_message_with_wire_frames();
            // The phone sends its key BINDING_REQUEST once the input channel
            // opens, and a night mode SENSOR_START_REQUEST once the sensor
            // channel opens, and an audio SETUP_REQUEST once an audio channel
            // opens; video tests don't care about them.
            if (msg.channel == CH_INPUT || msg.channel == CH_SENSOR || msg.channel == CH_AUDIO)
                && expected_channel != msg.channel
            {
                continue;
            }
            if msg.channel == CONTROL_CHANNEL_ID {
                if let Ok(ControlMessage::PingRequest(req)) = control::decode(&msg.payload) {
                    self.send_control(
                        CONTROL_CHANNEL_ID,
                        false,
                        true,
                        &ControlMessage::PingResponse(wifi::PingResponse {
                            timestamp: req.timestamp,
                        }),
                    );
                    continue;
                }
            }
            assert_eq!(
                msg.channel, expected_channel,
                "expected AV message on channel {expected_channel}, got ch {} flags={:?}",
                msg.channel, msg.flags
            );
            assert!(!msg.flags.control, "AV messages must have control=false");
            assert!(msg.flags.encrypted, "AV messages must have encrypted=true");
            let decoded = av::decode(&msg.payload).expect("HU decode AV message");
            return (msg, decoded, frames);
        }
    }

    /// Receives `SETUP_REQUEST` on `video_channel`, answers with
    /// `SETUP_RESPONSE(OK, max_unacked)`, and receives `VIDEO_FOCUS_REQUEST`.
    /// Returns the requested `config_index`.
    pub fn perform_video_setup(&mut self, video_channel: u8, max_unacked: u32) {
        let (_, setup_msg, _) = self.recv_av(video_channel);
        let AvMessage::SetupRequest(req) = setup_msg else {
            panic!("expected SETUP_REQUEST on ch {video_channel}, got {setup_msg:?}");
        };
        // Field 1 of SETUP is the media codec type; the config index is only
        // sent in START_INDICATION.
        assert_eq!(req.config_index, aap_core::av::media_codec::VIDEO_H264_BP);

        self.send_av(
            video_channel,
            &AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
                media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
                max_unacked,
                configs: vec![0, 1],
            }),
        );

        let (_, focus_req_msg, _) = self.recv_av(video_channel);
        let AvMessage::VideoFocusRequest(focus_req) = focus_req_msg else {
            panic!("expected VIDEO_FOCUS_REQUEST on ch {video_channel}, got {focus_req_msg:?}");
        };
        assert_eq!(
            focus_req.focus_mode,
            wifi::video_focus_mode::Enum::Focused as i32
        );
        assert_eq!(
            focus_req.focus_reason,
            wifi::video_focus_reason::Enum::None as i32
        );
    }

    /// Sends `VIDEO_FOCUS_INDICATION` (`FOCUSED` or `UNFOCUSED`) on `video_channel`.
    pub fn send_video_focus(&mut self, video_channel: u8, focused: bool, unrequested: bool) {
        let focus_mode = if focused {
            wifi::video_focus_mode::Enum::Focused as i32
        } else {
            wifi::video_focus_mode::Enum::Unfocused as i32
        };
        self.send_av(
            video_channel,
            &AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
                focus_mode,
                unrequested,
            }),
        );
    }

    /// Grants video focus and reads the phone's `START_INDICATION`, returning
    /// the negotiated video `session` id.
    pub fn grant_video_focus_and_expect_start(
        &mut self,
        video_channel: u8,
        expected_config: u32,
        unrequested: bool,
    ) -> i32 {
        self.send_video_focus(video_channel, true, unrequested);
        let (_, start_msg, _) = self.recv_av(video_channel);
        let AvMessage::StartIndication(start) = start_msg else {
            panic!("expected START_INDICATION on ch {video_channel}, got {start_msg:?}");
        };
        assert_eq!(start.config, expected_config);
        start.session
    }

    /// Sends `AV_MEDIA_ACK_INDICATION` on `video_channel`.
    pub fn send_video_ack(&mut self, video_channel: u8, session: i32, value: u32) {
        self.send_av(
            video_channel,
            &AvMessage::MediaAck(wifi::AvMediaAckIndication { session, value }),
        );
    }

    /// Receives one video media message (`MediaIndication` or
    /// `MediaWithTimestamp`) on `video_channel` and, unless
    /// `self.withhold_video_acks` is `true`, automatically sends an ACK with
    /// `value = 1` for `MediaWithTimestamp` frames.
    pub fn recv_video_media(&mut self, video_channel: u8, session: i32) -> (AvMessage, Vec<Frame>) {
        let (_, decoded, frames) = self.recv_av(video_channel);
        // Real head units ACK codec config (AV_MEDIA_INDICATION) as well as
        // timestamped frames.
        if matches!(
            decoded,
            AvMessage::MediaWithTimestamp { .. } | AvMessage::MediaIndication { .. }
        ) && !self.withhold_video_acks
        {
            self.send_video_ack(video_channel, session, 1);
        }
        (decoded, frames)
    }

    pub fn perform_version_and_tls(&mut self, major: u16, minor: u16) {
        self.send_control(
            CONTROL_CHANNEL_ID,
            false,
            false,
            &ControlMessage::VersionRequest { major, minor },
        );
        let (msg, decoded) = self.recv_control();
        assert_eq!(msg.channel, CONTROL_CHANNEL_ID);
        assert!(!msg.flags.encrypted);
        assert_eq!(
            decoded,
            ControlMessage::VersionResponse {
                major,
                minor,
                status: VersionStatus::Match,
            }
        );

        let mut rounds = 0usize;
        while self.tls.is_handshaking() {
            rounds += 1;
            assert!(rounds <= 10, "HU TLS handshake did not converge");
            let c2s = client_take_outgoing(&mut self.tls);
            if !c2s.is_empty() {
                self.send_control(
                    CONTROL_CHANNEL_ID,
                    false,
                    false,
                    &ControlMessage::SslHandshake(Bytes::from(c2s)),
                );
            }
            if self.tls.is_handshaking() {
                let (reply, decoded) = self.recv_control();
                assert_eq!(reply.channel, CONTROL_CHANNEL_ID);
                assert!(!reply.flags.encrypted);
                let ControlMessage::SslHandshake(s2c) = decoded else {
                    panic!("expected SSL_HANDSHAKE from phone, got {decoded:?}");
                };
                client_feed(&mut self.tls, &s2c).expect("HU client_feed");
            }
        }
    }

    pub fn perform_auth_and_discovery(
        &mut self,
        expected_device_name: &str,
        expected_device_brand: &str,
        sd_resp: wifi::ServiceDiscoveryResponse,
    ) -> Vec<u8> {
        self.send_control(
            CONTROL_CHANNEL_ID,
            false,
            true,
            &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                status: wifi::AuthCompleteIndicationStatus::Ok as i32,
            }),
        );

        let (req_msg, req_decoded) = self.recv_control();
        assert_eq!(req_msg.channel, CONTROL_CHANNEL_ID);
        assert!(req_msg.flags.encrypted);
        assert_eq!(
            req_decoded,
            ControlMessage::ServiceDiscoveryRequest(wifi::ServiceDiscoveryRequest {
                device_name: expected_device_name.to_owned(),
                device_brand: expected_device_brand.to_owned(),
            })
        );

        let expected_open_count = sd_resp
            .channels
            .iter()
            .filter(|c| c.vendor_extension_channel.is_none())
            .count();

        self.send_control(
            CONTROL_CHANNEL_ID,
            false,
            true,
            &ControlMessage::ServiceDiscoveryResponse(Box::new(sd_resp)),
        );

        let mut opened_channels = Vec::with_capacity(expected_open_count);
        for _ in 0..expected_open_count {
            let (open_msg, open_decoded) = self.recv_control();
            assert!(open_msg.flags.control);
            assert!(open_msg.flags.encrypted);
            let ControlMessage::ChannelOpenRequest(req) = open_decoded else {
                panic!("expected CHANNEL_OPEN_REQUEST, got {open_decoded:?}");
            };
            assert_eq!(req.channel_id, i32::from(open_msg.channel));
            opened_channels.push(open_msg.channel);
        }
        opened_channels
    }
}

impl<S: TimeoutStream> FakeHeadUnit<S> {
    /// Attempts to receive a message within `timeout`, returning `None` if no
    /// complete message arrives before the deadline.
    pub fn try_recv_message(&mut self, timeout: Duration) -> Option<Message> {
        self.stream
            .set_stream_read_timeout(Some(timeout))
            .expect("set short read timeout");
        let mut buf = [0u8; 16_384];
        let deadline = std::time::Instant::now() + timeout;
        let result = 'outer: loop {
            while let Some(raw_frame) = self.decoder.next_frame().expect("HU decode frame") {
                let frame = if raw_frame.encrypted {
                    let pt = client_decrypt(&mut self.tls, &raw_frame.payload)
                        .expect("HU client_decrypt");
                    Frame {
                        payload: Bytes::from(pt),
                        ..raw_frame
                    }
                } else {
                    raw_frame
                };
                if let Some(msg) = self.reassembler.push(frame).expect("HU reassemble") {
                    break 'outer Some(msg);
                }
            }

            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                break None;
            }
            let _ = self.stream.set_stream_read_timeout(Some(remaining));
            match self.stream.read(&mut buf) {
                Ok(0) => break None,
                Ok(n) => self.decoder.push(buf.get(..n).expect("valid read len")),
                Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
                Err(err)
                    if matches!(
                        err.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ) =>
                {
                    break None;
                }
                Err(err) => panic!("HU timed read failed: {err}"),
            }
        };
        self.stream
            .set_stream_read_timeout(Some(TEST_TIMEOUT))
            .expect("restore HU read timeout");
        result
    }
}
