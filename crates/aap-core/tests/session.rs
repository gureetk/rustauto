//! Unit and integration tests for `aap_core::session` and `aap_core::runner`.
//!
//! - Sans-I/O unit tests drive [`Session`] directly with hand-built messages
//!   and a fake clock (`Instant` plus offsets) across every state transition
//!   and failure path.
//! - End-to-end integration tests drive a scripted fake head unit over a real
//!   `UnixStream` pair using [`Transport`] and [`run_session`].

mod common;

use std::collections::BTreeSet;
use std::net::{TcpListener, TcpStream};
#[cfg(unix)]
use std::os::unix::net::UnixStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::thread;
use std::time::{Duration, Instant};

use aap_proto::wifi;
use bytes::Bytes;
use rustls::CertificateError;

use aap_core::av::{self, AvMessage};
use aap_core::control::{self, CONTROL_CHANNEL_ID, ControlMessage, VersionStatus, msg_id};
use aap_core::driver_display::DriverDisplayEvent;
use aap_core::error::{Error, SessionError, TlsError};
use aap_core::events::event_channel;
use aap_core::framing::{FrameDecoder, Message, MessageFlags, Reassembler};
use aap_core::navigation::{self, Arrival, Distance, NavigationClaim, Turn, TurnDistance};
use aap_core::runner::run_session;
use aap_core::sensor::SensorKind;
use aap_core::session::{
    AudioStreamType, CarOptions, ChannelState, ChannelType, CloseCause, HeadUnitInfo, Session,
    SessionConfig, SessionEvent, SessionInput, SessionOutput, SessionState, VideoFps,
    VideoResolution,
};
use aap_core::tls::TlsBackend;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_core::transport::{Transport, TransportConfig, new_shared_tls};
use aap_core::writer::{OutgoingMessage, Priority, QueueLimits, WriterQueue};

use common::{
    CH_AUDIO, CH_INPUT, CH_SENSOR, CH_VENDOR, CH_VIDEO, ECDSA_V1_CERT, ECDSA_V1_KEY, FakeHeadUnit,
    RSA_V1_CERT, RSA_V1_KEY, TEST_TIMEOUT, TestV1CertVerifier, client_feed, client_take_outgoing,
    make_tls12_client, parse_first_cert_der, realistic_service_discovery_response, spawn_transport,
};

fn test_backend() -> Arc<dyn TlsBackend> {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned())
        .expect("import RSA fixture");
    let ecdsa = PhoneIdentity::from_pem(ECDSA_V1_CERT, ECDSA_V1_KEY, "ecdsa-v1".to_owned())
        .expect("import ECDSA fixture");
    Arc::new(RustlsBackend::new(vec![rsa, ecdsa]).expect("create RustlsBackend"))
}

fn test_config() -> SessionConfig {
    SessionConfig {
        device_name: "Pixel 8".to_owned(),
        device_brand: "Google".to_owned(),
        identity_index: 0,
        video_config_index: 0,
        ping_interval: Duration::from_secs(5),
        ping_timeout: Duration::from_secs(2),
        shutdown_timeout: Duration::from_secs(3),
        keycodes: Vec::new(),
        h265: true,
        driver_display: false,
        car_options: Vec::new(),
    }
}

fn assert_head_unit_info(info: &HeadUnitInfo) {
    assert_eq!(info.name, "Desk Head Unit");
    assert_eq!(info.car_model, "Golf");
    assert_eq!(info.car_year, "2024");
    assert_eq!(info.car_serial, "VW-12345");
    assert!(info.left_hand_drive);
    assert_eq!(info.manufacturer, "ExampleAuto");
    assert_eq!(info.model, "DHU-2");
    assert_eq!(info.sw_build, "2024.12");
    assert_eq!(info.sw_version, "2.1");
    assert!(info.can_play_native_media_during_vr);
    assert_eq!(info.hide_clock, Some(false));
    assert_eq!(info.channels.len(), 5);

    assert_eq!(info.channels.first().map(|c| c.id), Some(CH_SENSOR));
    assert_eq!(
        info.channels.first().map(|c| &c.kind),
        Some(&ChannelType::Sensor)
    );
    assert_eq!(
        info.channels.get(1).map(|c| &c.kind),
        Some(&ChannelType::Audio {
            audio_type: Some(AudioStreamType::Media)
        })
    );
    assert_eq!(
        info.channels.get(2).map(|c| &c.kind),
        Some(&ChannelType::Video)
    );
    assert_eq!(
        info.channels.get(3).map(|c| &c.kind),
        Some(&ChannelType::Input)
    );
    assert_eq!(
        info.channels.get(4).map(|c| &c.kind),
        Some(&ChannelType::VendorExtension {
            name: "com.example.oem".to_owned()
        })
    );

    let video_configs = info.video_configs();
    assert_eq!(video_configs.len(), 2);
    let first = video_configs.first().expect("first video config");
    assert_eq!(first.resolution, VideoResolution::R720p);
    assert_eq!(first.resolution.dimensions(), Some((1280, 720)));
    assert_eq!(first.fps, VideoFps::Fps30);
    assert_eq!(first.fps.as_u32(), Some(30));
    assert_eq!(first.margin_width, 256);
    assert_eq!(first.margin_height, 120);
    assert_eq!(first.dpi, 160);
    assert_eq!(first.additional_depth, Some(0));

    let second = video_configs.get(1).expect("second video config");
    assert_eq!(second.resolution, VideoResolution::R1080p);
    assert_eq!(second.resolution.dimensions(), Some((1920, 1080)));
    assert_eq!(second.fps, VideoFps::Fps60);
    assert_eq!(second.fps.as_u32(), Some(60));
    assert_eq!(second.dpi, 240);
}

fn incoming_msg(channel: u8, control: bool, encrypted: bool, msg: &ControlMessage) -> Message {
    Message {
        channel,
        flags: MessageFlags::new(control, encrypted),
        payload: control::encode(msg),
    }
}

fn sent_messages(outputs: &[SessionOutput]) -> Vec<&OutgoingMessage> {
    outputs
        .iter()
        .filter_map(|o| match o {
            SessionOutput::Send(m) => Some(m),
            _ => None,
        })
        .collect()
}

fn events_only(outputs: &[SessionOutput]) -> Vec<&SessionEvent> {
    outputs
        .iter()
        .filter_map(|o| match o {
            SessionOutput::Event(e) => Some(e),
            _ => None,
        })
        .collect()
}

fn close_causes(outputs: &[SessionOutput]) -> Vec<&CloseCause> {
    outputs
        .iter()
        .filter_map(|o| match o {
            SessionOutput::Close(c) => Some(c),
            _ => None,
        })
        .collect()
}

/// Drives a sans-I/O [`Session`] from `AwaitingVersion` through TLS handshake
/// into `AwaitingAuthComplete` using a real `rustls::ClientConnection`.
fn drive_unit_to_auth_complete(
    session: &mut Session,
    cert_pem: &[u8],
    now: Instant,
) -> rustls::ClientConnection {
    drive_unit_to_auth_complete_at(session, cert_pem, now, (1, 7))
}

fn drive_unit_to_auth_complete_at(
    session: &mut Session,
    cert_pem: &[u8],
    now: Instant,
    (major, minor): (u16, u16),
) -> rustls::ClientConnection {
    assert_eq!(session.state(), SessionState::AwaitingVersion);

    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::VersionRequest { major, minor },
            )),
            now,
        )
        .expect("version request");
    assert_eq!(session.state(), SessionState::TlsHandshake);
    assert_eq!(session.negotiated_version(), Some((major, minor)));

    let sends = sent_messages(&out);
    assert_eq!(sends.len(), 1);
    let ver_resp = sends.first().expect("version response");
    assert_eq!(ver_resp.channel, CONTROL_CHANNEL_ID);
    assert_eq!(ver_resp.priority, Priority::Control);
    assert!(!ver_resp.flags.encrypted);
    assert_eq!(
        control::decode(&ver_resp.payload).expect("decode version response"),
        ControlMessage::VersionResponse {
            major,
            minor,
            status: VersionStatus::Match,
        }
    );

    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(cert_pem)),
        "headunit.unit.test",
    );

    let mut rounds = 0usize;
    while session.state() == SessionState::TlsHandshake || client.is_handshaking() {
        rounds += 1;
        assert!(rounds <= 10, "TLS handshake did not converge");

        let c2s = client_take_outgoing(&mut client);
        if !c2s.is_empty() {
            let out = session
                .handle(
                    SessionInput::Message(incoming_msg(
                        CONTROL_CHANNEL_ID,
                        false,
                        false,
                        &ControlMessage::SslHandshake(Bytes::from(c2s)),
                    )),
                    now,
                )
                .expect("server SSL_HANDSHAKE");

            for send in sent_messages(&out) {
                assert_eq!(send.channel, CONTROL_CHANNEL_ID);
                assert_eq!(send.priority, Priority::Control);
                assert!(!send.flags.encrypted);
                let ControlMessage::SslHandshake(s2c) =
                    control::decode(&send.payload).expect("decode server SSL_HANDSHAKE")
                else {
                    panic!("expected SSL_HANDSHAKE during TlsHandshake");
                };
                client_feed(&mut client, &s2c).expect("client feed");
            }
        }
    }

    assert_eq!(session.state(), SessionState::AwaitingAuthComplete);
    client
}

/// Drives a sans-I/O [`Session`] all the way to [`SessionState::Ready`].
fn drive_unit_to_ready(session: &mut Session, now: Instant) {
    let _client = drive_unit_to_auth_complete(session, RSA_V1_CERT, now);

    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            now,
        )
        .expect("auth complete");
    assert_eq!(session.state(), SessionState::ServiceDiscovery);
    assert!(
        events_only(&out)
            .iter()
            .any(|e| matches!(e, SessionEvent::ClientHello(_)))
    );

    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(
                    realistic_service_discovery_response(),
                )),
            )),
            now,
        )
        .expect("service discovery response");
    assert_eq!(session.state(), SessionState::OpeningChannels);
    assert_eq!(sent_messages(&out).len(), 4);

    for ch in [CH_SENSOR, CH_AUDIO, CH_VIDEO, CH_INPUT] {
        session
            .handle(
                SessionInput::Message(incoming_msg(
                    ch,
                    true,
                    true,
                    &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                        status: wifi::status::Enum::Ok as i32,
                    }),
                )),
                now,
            )
            .expect("channel open response");
    }
    assert_eq!(session.state(), SessionState::Ready);
}

// ---------------------------------------------------------------------------
// Sans-I/O unit tests (Session driven directly with fake clock)
// ---------------------------------------------------------------------------

#[test]
fn unit_full_state_transitions_and_fake_clock_pings() {
    let t0 = Instant::now();
    let cfg = test_config();
    let tls = new_shared_tls();
    let mut session = Session::new(cfg.clone(), test_backend(), Arc::clone(&tls));

    let _client = drive_unit_to_auth_complete(&mut session, RSA_V1_CERT, t0);

    // AUTH_COMPLETE accepted plaintext as well as encrypted.
    let auth_out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("plaintext AUTH_COMPLETE accepted");

    assert_eq!(session.state(), SessionState::ServiceDiscovery);
    let ch_event = events_only(&auth_out)
        .into_iter()
        .find_map(|e| match e {
            SessionEvent::ClientHello(info) => Some(info),
            _ => None,
        })
        .expect("ClientHello event emitted");
    assert_eq!(ch_event.server_name.as_deref(), Some("headunit.unit.test"));
    assert!(!ch_event.cipher_suites.is_empty());

    let sd_sends = sent_messages(&auth_out);
    assert_eq!(sd_sends.len(), 1);
    let sd_req = sd_sends.first().expect("SERVICE_DISCOVERY_REQUEST");
    assert_eq!(sd_req.channel, CONTROL_CHANNEL_ID);
    assert!(sd_req.flags.encrypted);
    assert_eq!(sd_req.priority, Priority::Control);
    assert_eq!(
        control::decode(&sd_req.payload).expect("decode SD request"),
        ControlMessage::ServiceDiscoveryRequest(wifi::ServiceDiscoveryRequest {
            device_name: cfg.device_name.clone(),
            device_brand: cfg.device_brand.clone(),
        })
    );

    // SERVICE_DISCOVERY_RESPONSE (include out-of-range and reserved channel 0 to verify safe skipping).
    let mut sd_resp = realistic_service_discovery_response();
    sd_resp.channels.push(wifi::ChannelDescriptor {
        channel_id: 0,
        sensor_channel: Some(wifi::SensorChannel {
            sensors: Vec::new(),
        }),
        av_channel: None,
        input_channel: None,
        av_input_channel: None,
        bluetooth_channel: None,
        navigation_channel: None,
        media_info_channel: None,
        vendor_extension_channel: None,
        wifi_channel: None,
    });
    sd_resp.channels.push(wifi::ChannelDescriptor {
        channel_id: 999,
        sensor_channel: Some(wifi::SensorChannel {
            sensors: Vec::new(),
        }),
        av_channel: None,
        input_channel: None,
        av_input_channel: None,
        bluetooth_channel: None,
        navigation_channel: None,
        media_info_channel: None,
        vendor_extension_channel: None,
        wifi_channel: None,
    });

    let sd_out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(sd_resp)),
            )),
            t0,
        )
        .expect("SD response");

    assert_eq!(session.state(), SessionState::OpeningChannels);
    let hu_info = events_only(&sd_out)
        .into_iter()
        .find_map(|e| match e {
            SessionEvent::HeadUnit(info) => Some(info),
            _ => None,
        })
        .expect("HeadUnit event emitted");
    assert_head_unit_info(hu_info);
    assert_eq!(session.head_unit(), Some(hu_info));

    // Must request open for sensor, audio, video, input, but NOT vendor-extension.
    let open_reqs = sent_messages(&sd_out);
    assert_eq!(open_reqs.len(), 4);
    let mut requested = BTreeSet::new();
    for msg in open_reqs {
        assert!(msg.flags.control, "CHANNEL_OPEN_REQUEST must set control");
        assert!(
            msg.flags.encrypted,
            "CHANNEL_OPEN_REQUEST must set encrypted"
        );
        assert_eq!(msg.priority, Priority::Control);
        let ControlMessage::ChannelOpenRequest(req) =
            control::decode(&msg.payload).expect("decode CHANNEL_OPEN_REQUEST")
        else {
            panic!("expected ChannelOpenRequest");
        };
        assert_eq!(req.channel_id, i32::from(msg.channel));
        requested.insert(msg.channel);
        assert_eq!(
            session.channel_state(msg.channel),
            Some(ChannelState::Opening)
        );
    }
    assert_eq!(
        requested,
        BTreeSet::from([CH_SENSOR, CH_AUDIO, CH_VIDEO, CH_INPUT])
    );
    assert_eq!(session.channel_state(CH_VENDOR), None);

    // Answer channels out of order; Ready is entered only on the final response.
    for (idx, ch) in [CH_INPUT, CH_VIDEO, CH_AUDIO, CH_SENSOR]
        .into_iter()
        .enumerate()
    {
        let t = t0 + Duration::from_millis(10);
        let out = session
            .handle(
                SessionInput::Message(incoming_msg(
                    ch,
                    true,
                    true,
                    &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                        status: wifi::status::Enum::Ok as i32,
                    }),
                )),
                t,
            )
            .expect("channel open response");
        assert_eq!(session.channel_state(ch), Some(ChannelState::Open));
        assert!(
            events_only(&out)
                .iter()
                .any(|e| matches!(e, SessionEvent::ChannelOpened { channel } if *channel == ch))
        );
        if idx < 3 {
            assert_eq!(session.state(), SessionState::OpeningChannels);
        } else {
            assert_eq!(session.state(), SessionState::Ready);
            assert!(
                events_only(&out)
                    .iter()
                    .any(|e| matches!(e, SessionEvent::StateChanged(SessionState::Ready)))
            );
        }
    }

    let t_ready = t0 + Duration::from_millis(10);

    // Unknown control message id is logged and ignored.
    let unk_out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::Unknown {
                    id: 0x00AA,
                    payload: Bytes::from_static(b"ignored"),
                },
            )),
            t_ready,
        )
        .expect("unknown message ignored");
    assert!(unk_out.is_empty());

    // HU-initiated ping echoed back encrypted.
    let ping_reply = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 987_654 }),
            )),
            t_ready + Duration::from_secs(1),
        )
        .expect("HU ping");
    let sends = sent_messages(&ping_reply);
    assert_eq!(sends.len(), 1);
    let pong = sends.first().expect("PING_RESPONSE");
    assert!(pong.flags.encrypted);
    assert_eq!(pong.priority, Priority::Control);
    assert_eq!(
        control::decode(&pong.payload).expect("decode pong"),
        ControlMessage::PingResponse(wifi::PingResponse { timestamp: 987_654 })
    );

    // Fake clock tick before ping_interval does not send a ping.
    let early = session
        .handle(
            SessionInput::Tick,
            t_ready + cfg.ping_interval - Duration::from_millis(1),
        )
        .expect("early tick");
    assert!(early.is_empty());

    // Tick at ping_interval sends phone PING_REQUEST.
    let t_ping1 = t_ready + cfg.ping_interval;
    let tick_out = session
        .handle(SessionInput::Tick, t_ping1)
        .expect("ping tick");
    let sends = sent_messages(&tick_out);
    assert_eq!(sends.len(), 1);
    let ControlMessage::PingRequest(phone_ping) =
        control::decode(&sends.first().expect("ping").payload).expect("decode ping")
    else {
        panic!("expected PingRequest");
    };

    // Tick just before ping_timeout does not time out.
    let before_timeout = session
        .handle(
            SessionInput::Tick,
            t_ping1 + cfg.ping_timeout - Duration::from_millis(1),
        )
        .expect("before timeout tick");
    assert!(before_timeout.is_empty());
    assert_eq!(session.state(), SessionState::Ready);

    // HU replies with matching PING_RESPONSE.
    let t_pong1 = t_ping1 + Duration::from_millis(50);
    let pong_out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::PingResponse(wifi::PingResponse {
                    timestamp: phone_ping.timestamp,
                }),
            )),
            t_pong1,
        )
        .expect("pong accepted");
    assert!(pong_out.is_empty());

    // After another ping_interval, phone sends a second PING_REQUEST.
    let tick2 = session
        .handle(SessionInput::Tick, t_pong1 + cfg.ping_interval)
        .expect("second ping tick");
    assert_eq!(sent_messages(&tick2).len(), 1);

    // HU sends SHUTDOWN_REQUEST -> phone replies SHUTDOWN_RESPONSE and closes.
    let bye_out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
                    reason: wifi::shutdown_reason::Enum::Quit as i32,
                }),
            )),
            t_pong1 + cfg.ping_interval + Duration::from_millis(10),
        )
        .expect("HU shutdown");
    assert_eq!(session.state(), SessionState::Closed);
    let sends = sent_messages(&bye_out);
    assert_eq!(sends.len(), 1);
    assert_eq!(
        control::decode(&sends.first().expect("shutdown resp").payload).expect("decode"),
        ControlMessage::ShutdownResponse(wifi::ShutdownResponse {})
    );
    assert!(matches!(
        close_causes(&bye_out).as_slice(),
        [CloseCause::PeerShutdown { reason: 1 }]
    ));
}

#[test]
fn unit_auth_complete_requires_finished_tls_and_handles_fail() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());

    // Complete version exchange only (TLS handshake not done).
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::VersionRequest { major: 1, minor: 6 },
            )),
            t0,
        )
        .expect("version request");
    assert_eq!(session.state(), SessionState::TlsHandshake);

    // AUTH_COMPLETE before TLS finishes must error.
    let err = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0,
        )
        .expect_err("AUTH_COMPLETE during TlsHandshake must fail");
    assert!(matches!(
        err,
        SessionError::UnexpectedMessage {
            state: SessionState::TlsHandshake,
            id: msg_id::AUTH_COMPLETE
        }
    ));

    // Now finish TLS and send AUTH_COMPLETE(FAIL) -> closes with AuthFailed.
    let mut session2 = Session::new(test_config(), test_backend(), new_shared_tls());
    let _client = drive_unit_to_auth_complete(&mut session2, RSA_V1_CERT, t0);
    let out = session2
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Fail as i32,
                }),
            )),
            t0,
        )
        .expect("AUTH_COMPLETE fail handled");
    assert_eq!(session2.state(), SessionState::Closed);
    assert!(
        events_only(&out)
            .iter()
            .any(|e| matches!(e, SessionEvent::ClientHello(_)))
    );
    assert!(matches!(
        close_causes(&out).as_slice(),
        [CloseCause::AuthFailed { status: 1 }]
    ));
}

#[test]
fn unit_local_shutdown_response_timeout_and_pre_tls() {
    let t0 = Instant::now();
    let cfg = test_config();

    // 1. Phone-initiated shutdown answered by HU SHUTDOWN_RESPONSE.
    let mut session = Session::new(cfg.clone(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, t0);

    let out = session
        .handle(SessionInput::Shutdown, t0)
        .expect("local shutdown");
    assert_eq!(session.state(), SessionState::ShuttingDown);
    let sends = sent_messages(&out);
    assert_eq!(sends.len(), 1);
    assert!(sends.first().expect("req").flags.encrypted);
    assert_eq!(
        control::decode(&sends.first().expect("req").payload).expect("decode"),
        ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
            reason: wifi::shutdown_reason::Enum::Quit as i32,
        })
    );

    let resp_out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ShutdownResponse(wifi::ShutdownResponse {}),
            )),
            t0 + Duration::from_millis(50),
        )
        .expect("shutdown response");
    assert_eq!(session.state(), SessionState::Closed);
    assert!(matches!(
        close_causes(&resp_out).as_slice(),
        [CloseCause::LocalShutdown]
    ));

    // 2. Phone-initiated shutdown times out when no response arrives.
    let mut session2 = Session::new(cfg.clone(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session2, t0);
    session2
        .handle(SessionInput::Shutdown, t0)
        .expect("local shutdown");
    assert_eq!(session2.state(), SessionState::ShuttingDown);

    assert!(
        session2
            .handle(
                SessionInput::Tick,
                t0 + cfg.shutdown_timeout - Duration::from_millis(1)
            )
            .expect("before deadline")
            .is_empty()
    );
    let timeout_out = session2
        .handle(SessionInput::Tick, t0 + cfg.shutdown_timeout)
        .expect("at deadline");
    assert_eq!(session2.state(), SessionState::Closed);
    assert!(matches!(
        close_causes(&timeout_out).as_slice(),
        [CloseCause::ShutdownTimeout]
    ));

    // 3. Phone-initiated shutdown before TLS closes immediately without sending encrypted frames.
    let mut session3 = Session::new(cfg, test_backend(), new_shared_tls());
    let early_out = session3
        .handle(SessionInput::Shutdown, t0)
        .expect("pre-TLS shutdown");
    assert!(sent_messages(&early_out).is_empty());
    assert_eq!(session3.state(), SessionState::Closed);
    assert!(matches!(
        close_causes(&early_out).as_slice(),
        [CloseCause::LocalShutdown]
    ));
}

#[test]
fn unit_no_version_is_refused() {
    for (major, minor, expected) in [
        (0, 0, (1, 7)),
        (0, 9, (1, 7)),
        (1, 3, (1, 3)),
        (1, 8, (1, 8)),
        (2, 0, (6, 1)),
        (6, 0, (6, 1)),
        (6, 1, (6, 1)),
        (6, 2, (6, 1)),
        (7, 0, (6, 1)),
        (u16::MAX, u16::MAX, (6, 1)),
    ] {
        let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
        let out = session
            .handle(
                SessionInput::Message(incoming_msg(
                    CONTROL_CHANNEL_ID,
                    false,
                    false,
                    &ControlMessage::VersionRequest { major, minor },
                )),
                Instant::now(),
            )
            .expect("version request");

        assert_eq!(session.state(), SessionState::TlsHandshake);
        assert_eq!(session.negotiated_version(), Some(expected));
        let sends = sent_messages(&out);
        assert_eq!(sends.len(), 1);
        assert_eq!(
            control::decode(&sends.first().expect("ver resp").payload).expect("decode"),
            ControlMessage::VersionResponse {
                major: expected.0,
                minor: expected.1,
                status: VersionStatus::Match,
            }
        );
    }
}

/// A head unit that missed the answer, or stopped waiting for it, asks again.
#[test]
fn unit_version_request_is_answered_again_until_tls_starts() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let ask = |minor| {
        SessionInput::Message(incoming_msg(
            CONTROL_CHANNEL_ID,
            false,
            false,
            &ControlMessage::VersionRequest { major: 1, minor },
        ))
    };
    let answer = |minor| ControlMessage::VersionResponse {
        major: 1,
        minor,
        status: VersionStatus::Match,
    };

    let first = session.handle(ask(6), t0).expect("first request");
    let second = session.handle(ask(7), t0).expect("second request");
    for (out, minor) in [(&first, 6), (&second, 7)] {
        let sends = sent_messages(out);
        assert_eq!(sends.len(), 1);
        let sent = sends.first().expect("version response");
        assert_eq!(
            control::decode(&sent.payload).expect("decode"),
            answer(minor)
        );
    }
    assert_eq!(session.state(), SessionState::TlsHandshake);
    assert_eq!(second.len(), 1, "the state didn't change: {second:?}");

    // Once TLS has started, it's out of place.
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "again.unit.test",
    );
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::SslHandshake(Bytes::from(client_take_outgoing(&mut client))),
            )),
            t0,
        )
        .expect("ClientHello");
    let err = session.handle(ask(7), t0).expect_err("mid-handshake");
    assert!(matches!(
        err,
        SessionError::UnexpectedMessage {
            state: SessionState::TlsHandshake,
            id: msg_id::VERSION_REQUEST
        }
    ));
}

#[test]
fn unit_negative_tls_alert_reports_identity_index() {
    let t0 = Instant::now();
    let mut cfg = test_config();
    cfg.identity_index = 1; // ECDSA identity at index 1.
    let mut session = Session::new(cfg, test_backend(), new_shared_tls());

    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::VersionRequest { major: 1, minor: 7 },
            )),
            t0,
        )
        .expect("version");

    let mut client = make_tls12_client(
        TestV1CertVerifier::rejecting(CertificateError::UnknownIssuer),
        "reject.unit.test",
    );

    let ch = client_take_outgoing(&mut client);
    let out1 = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::SslHandshake(Bytes::from(ch)),
            )),
            t0,
        )
        .expect("server flight");
    let ControlMessage::SslHandshake(server_flight) =
        control::decode(&sent_messages(&out1).first().expect("flight").payload).expect("decode")
    else {
        panic!("expected SSL_HANDSHAKE");
    };

    assert!(client_feed(&mut client, &server_flight).is_err());
    let alert_bytes = client_take_outgoing(&mut client);
    assert!(!alert_bytes.is_empty());

    let out2 = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::SslHandshake(Bytes::from(alert_bytes)),
            )),
            t0,
        )
        .expect("TLS alert closes cleanly with identity_index");

    assert_eq!(session.state(), SessionState::Closed);
    assert!(matches!(
        close_causes(&out2).as_slice(),
        [CloseCause::TlsAlert {
            identity_index: 1,
            description,
        }] if description == "UnknownCA"
    ));
}

#[test]
fn unit_negative_wrong_state_unencrypted_and_garbage_protobuf() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());

    // Message before version exchange -> UnexpectedMessage.
    let err = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 1 }),
            )),
            t0,
        )
        .expect_err("ping before version must error");
    assert!(matches!(
        err,
        SessionError::UnexpectedMessage {
            state: SessionState::AwaitingVersion,
            id: msg_id::PING_REQUEST
        }
    ));
    let top: Error = err.into();
    assert!(matches!(top, Error::Session(_)));

    // Advance to ServiceDiscovery and test unencrypted + garbage protobuf.
    let _client = drive_unit_to_auth_complete(&mut session, RSA_V1_CERT, t0);
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("auth complete");
    assert_eq!(session.state(), SessionState::ServiceDiscovery);

    // Unencrypted message after auth -> UnencryptedMessage.
    let err = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(
                    realistic_service_discovery_response(),
                )),
            )),
            t0,
        )
        .expect_err("plaintext SD response must fail");
    assert!(matches!(
        err,
        SessionError::UnencryptedMessage {
            state: SessionState::ServiceDiscovery,
            channel: CONTROL_CHANNEL_ID,
            id: msg_id::SERVICE_DISCOVERY_RESPONSE
        }
    ));

    // Garbage protobuf payload -> Decode error.
    let garbage = Message {
        channel: CONTROL_CHANNEL_ID,
        flags: MessageFlags::new(false, true),
        payload: Bytes::from_static(&[0x00, 0x06, 0xFF, 0xFF, 0xFF, 0xFF]),
    };
    let err = session
        .handle(SessionInput::Message(garbage), t0)
        .expect_err("garbage protobuf must fail");
    assert!(matches!(
        err,
        SessionError::Decode {
            id: Some(msg_id::SERVICE_DISCOVERY_RESPONSE),
            ..
        }
    ));
}

#[test]
fn unit_negative_ping_timeout_and_mismatched_pong_ignored() {
    let t0 = Instant::now();
    let cfg = test_config();
    let mut session = Session::new(cfg.clone(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, t0);

    let t_ping = t0 + cfg.ping_interval;
    let out = session
        .handle(SessionInput::Tick, t_ping)
        .expect("send ping");
    let ControlMessage::PingRequest(req) =
        control::decode(&sent_messages(&out).first().expect("ping").payload).expect("decode")
    else {
        panic!("expected PingRequest");
    };

    // Wrong timestamp pong is ignored and does not reset the timeout.
    let wrong = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::PingResponse(wifi::PingResponse {
                    timestamp: req.timestamp.wrapping_add(1),
                }),
            )),
            t_ping + Duration::from_millis(100),
        )
        .expect("wrong pong ignored");
    assert!(wrong.is_empty());

    let timeout_out = session
        .handle(SessionInput::Tick, t_ping + cfg.ping_timeout)
        .expect("ping timeout");
    assert_eq!(session.state(), SessionState::Closed);
    assert!(matches!(
        close_causes(&timeout_out).as_slice(),
        [CloseCause::PingTimeout]
    ));
}

#[test]
fn unit_ready_ignores_unexpected_and_malformed_head_unit_messages() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, t0);

    // A known control message that makes no sense once Ready.
    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("unexpected message is ignored while Ready");
    assert!(out.is_empty());

    // A ping request whose protobuf body is garbage.
    let out = session
        .handle(
            SessionInput::Message(Message {
                channel: CONTROL_CHANNEL_ID,
                flags: MessageFlags::new(false, true),
                payload: Bytes::from_static(&[0x00, 0x0b, 0xFF, 0xFF, 0xFF, 0xFF]),
            }),
            t0,
        )
        .expect("malformed message is ignored while Ready");
    assert!(out.is_empty());
    assert_eq!(session.state(), SessionState::Ready);

    // The session still answers pings afterwards.
    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 42 }),
            )),
            t0,
        )
        .expect("ping");
    assert!(matches!(
        control::decode(&sent_messages(&out).first().expect("pong").payload),
        Ok(ControlMessage::PingResponse(wifi::PingResponse {
            timestamp: 42
        }))
    ));
}

#[test]
fn unit_unanswered_ping_does_not_close_while_head_unit_keeps_sending() {
    let t0 = Instant::now();
    let cfg = test_config();
    let mut session = Session::new(cfg.clone(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, t0);

    let t_ping = t0 + cfg.ping_interval;
    let out = session
        .handle(SessionInput::Tick, t_ping)
        .expect("send ping");
    assert_eq!(sent_messages(&out).len(), 1);

    // The head unit never answers our ping but keeps pinging us.
    let t_heard = t_ping + cfg.ping_timeout - Duration::from_millis(500);
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 9 }),
            )),
            t_heard,
        )
        .expect("head unit ping");

    let t_deadline = t_ping + cfg.ping_timeout;
    let out = session
        .handle(SessionInput::Tick, t_deadline)
        .expect("deadline tick");
    assert!(close_causes(&out).is_empty());
    assert_eq!(session.state(), SessionState::Ready);

    // The next tick pings again.
    let out = session
        .handle(SessionInput::Tick, t_deadline + Duration::from_millis(10))
        .expect("re-ping");
    assert!(matches!(
        control::decode(&sent_messages(&out).first().expect("ping").payload),
        Ok(ControlMessage::PingRequest(_))
    ));

    // Silence for a whole timeout still closes the session.
    let out = session
        .handle(
            SessionInput::Tick,
            t_deadline + Duration::from_millis(10) + cfg.ping_timeout,
        )
        .expect("timeout tick");
    assert!(matches!(
        close_causes(&out).as_slice(),
        [CloseCause::PingTimeout]
    ));
}

#[test]
fn unit_negative_channel_open_fail_non_video_vs_video() {
    let t0 = Instant::now();

    // 1. Non-video channel FAIL still reaches Ready.
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let _client = drive_unit_to_auth_complete(&mut session, RSA_V1_CERT, t0);
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("auth");
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(
                    realistic_service_discovery_response(),
                )),
            )),
            t0,
        )
        .expect("sd");

    for (ch, status) in [
        (CH_SENSOR, wifi::status::Enum::Fail),
        (CH_AUDIO, wifi::status::Enum::Fail),
        (CH_VIDEO, wifi::status::Enum::Ok),
        (CH_INPUT, wifi::status::Enum::Ok),
    ] {
        let out = session
            .handle(
                SessionInput::Message(incoming_msg(
                    ch,
                    true,
                    true,
                    &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                        status: status as i32,
                    }),
                )),
                t0,
            )
            .expect("channel open response");
        if status == wifi::status::Enum::Fail {
            assert!(
                events_only(&out).iter().any(
                    |e| matches!(e, SessionEvent::ChannelFailed { channel } if *channel == ch)
                )
            );
        }
    }
    assert_eq!(session.state(), SessionState::Ready);
    assert_eq!(session.channel_state(CH_SENSOR), Some(ChannelState::Failed));
    assert_eq!(session.channel_state(CH_AUDIO), Some(ChannelState::Failed));
    assert_eq!(session.channel_state(CH_VIDEO), Some(ChannelState::Open));
    assert_eq!(session.channel_state(CH_INPUT), Some(ChannelState::Open));

    // 2. Video channel FAIL is fatal and closes immediately.
    let mut session2 = Session::new(test_config(), test_backend(), new_shared_tls());
    let _client2 = drive_unit_to_auth_complete(&mut session2, RSA_V1_CERT, t0);
    session2
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("auth");
    session2
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(
                    realistic_service_discovery_response(),
                )),
            )),
            t0,
        )
        .expect("sd");

    let fail_out = session2
        .handle(
            SessionInput::Message(incoming_msg(
                CH_VIDEO,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Fail as i32,
                }),
            )),
            t0,
        )
        .expect("video fail closes session");
    assert_eq!(session2.state(), SessionState::Closed);
    assert!(matches!(
        close_causes(&fail_out).as_slice(),
        [CloseCause::VideoChannelFailed { channel }] if *channel == CH_VIDEO
    ));
}

#[test]
fn unit_invalid_identity_index_surfaces_tls_error() {
    let t0 = Instant::now();
    let mut cfg = test_config();
    cfg.identity_index = 99;
    let mut session = Session::new(cfg, test_backend(), new_shared_tls());

    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::VersionRequest { major: 1, minor: 7 },
            )),
            t0,
        )
        .expect("version");

    let err = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::SslHandshake(Bytes::from_static(b"client-hello")),
            )),
            t0,
        )
        .expect_err("out-of-range identity must error");
    assert!(matches!(
        err,
        SessionError::Tls(TlsError::InvalidIdentityIndex {
            index: 99,
            count: 2
        })
    ));
}

// ---------------------------------------------------------------------------
// End-to-end integration tests over UnixStream + Transport + run_session
// ---------------------------------------------------------------------------

#[cfg(unix)]
fn spawn_runner_pair(
    cfg: SessionConfig,
    verifier: TestV1CertVerifier,
    sni: &str,
) -> (
    FakeHeadUnit<UnixStream>,
    mpsc::Receiver<SessionEvent>,
    thread::JoinHandle<CloseCause>,
) {
    let (transport_stream, peer_stream) = UnixStream::pair().expect("UnixStream::pair");
    let transport_reader = transport_stream
        .try_clone()
        .expect("clone transport stream");
    let tls = new_shared_tls();
    let (handle, transport_rx) = spawn_transport(
        transport_reader,
        transport_stream,
        Arc::clone(&tls),
        TransportConfig::default(),
    )
    .expect("spawn transport");

    let session = Session::new(cfg, test_backend(), tls);
    let (app_tx, app_rx) = mpsc::channel();
    let runner_thread = thread::spawn(move || {
        run_session(
            handle,
            transport_rx,
            session,
            app_tx,
            &AtomicBool::new(false),
            &mut (),
        )
    });

    let client = make_tls12_client(verifier, sni);
    let hu = FakeHeadUnit::from_unix(peer_stream, client);
    (hu, app_rx, runner_thread)
}

fn recv_app_event(rx: &mpsc::Receiver<SessionEvent>) -> SessionEvent {
    rx.recv_timeout(TEST_TIMEOUT)
        .expect("timed out waiting for SessionEvent")
}

fn wait_for_closed_event(rx: &mpsc::Receiver<SessionEvent>) -> (Vec<SessionEvent>, CloseCause) {
    let mut seen = Vec::new();
    loop {
        let ev = recv_app_event(rx);
        if let SessionEvent::Closed(cause) = ev {
            return (seen, cause);
        }
        seen.push(ev);
    }
}

#[cfg(unix)]
#[test]
fn integration_full_flow_ready_bidirectional_ping_and_hu_shutdown() {
    run_integration_full_flow_ready_bidirectional_ping_and_hu_shutdown(1, 7);
}

#[cfg(unix)]
#[test]
fn integration_full_flow_ready_bidirectional_ping_and_hu_shutdown_at_6_1() {
    run_integration_full_flow_ready_bidirectional_ping_and_hu_shutdown(6, 1);
}

#[cfg(unix)]
fn run_integration_full_flow_ready_bidirectional_ping_and_hu_shutdown(major: u16, minor: u16) {
    let mut cfg = test_config();
    cfg.ping_interval = Duration::from_millis(120);
    cfg.ping_timeout = Duration::from_secs(2);

    let (mut hu, app_rx, runner) = spawn_runner_pair(
        cfg.clone(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "headunit.e2e.test",
    );

    hu.perform_version_and_tls(major, minor);
    let opened = hu.perform_auth_and_discovery(
        &cfg.device_name,
        &cfg.device_brand,
        realistic_service_discovery_response(),
    );
    assert_eq!(
        opened.iter().copied().collect::<BTreeSet<_>>(),
        BTreeSet::from([CH_SENSOR, CH_AUDIO, CH_VIDEO, CH_INPUT])
    );

    for ch in &opened {
        hu.send_control(
            *ch,
            true,
            true,
            &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                status: wifi::status::Enum::Ok as i32,
            }),
        );
    }

    // Opening CH_VIDEO triggers SETUP_REQUEST on the video channel.
    let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
    assert!(matches!(
        setup_req,
        aap_core::av::AvMessage::SetupRequest(wifi::AvChannelSetupRequest {
            config_index: aap_core::av::media_codec::VIDEO_H264_BP,
        })
    ));

    // Drain app events until Ready and verify every milestone event arrived.
    let mut states = Vec::new();
    let mut saw_client_hello = false;
    let mut saw_head_unit = None;
    let mut opened_events = BTreeSet::new();

    loop {
        match recv_app_event(&app_rx) {
            SessionEvent::StateChanged(s) => {
                states.push(s);
                if s == SessionState::Ready {
                    break;
                }
            }
            SessionEvent::ClientHello(ch) => {
                assert_eq!(ch.server_name.as_deref(), Some("headunit.e2e.test"));
                assert!(!ch.cipher_suites.is_empty());
                saw_client_hello = true;
            }
            SessionEvent::HeadUnit(info) => {
                saw_head_unit = Some(info);
            }
            SessionEvent::ChannelOpened { channel } => {
                opened_events.insert(channel);
            }
            other => panic!("unexpected event before Ready: {other:?}"),
        }
    }

    assert_eq!(
        states,
        vec![
            SessionState::TlsHandshake,
            SessionState::AwaitingAuthComplete,
            SessionState::ServiceDiscovery,
            SessionState::OpeningChannels,
            SessionState::Ready,
        ]
    );
    assert!(saw_client_hello);
    assert_head_unit_info(saw_head_unit.as_ref().expect("HeadUnit event"));
    assert_eq!(
        opened_events,
        BTreeSet::from([CH_SENSOR, CH_AUDIO, CH_VIDEO, CH_INPUT])
    );

    // Bidirectional ping: HU -> phone AND phone -> HU (order-independent).
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 777_777 }),
    );
    // Also send an unknown control message id; phone must ignore it.
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::Unknown {
            id: 0x0077,
            payload: Bytes::from_static(b"noop"),
        },
    );

    let mut got_hu_pong = false;
    let mut answered_phone_ping = false;
    while !got_hu_pong || !answered_phone_ping {
        let (msg, decoded) = hu.recv_control();
        assert_eq!(msg.channel, CONTROL_CHANNEL_ID);
        assert!(msg.flags.encrypted);
        match decoded {
            ControlMessage::PingResponse(resp) => {
                assert_eq!(resp.timestamp, 777_777);
                got_hu_pong = true;
            }
            ControlMessage::PingRequest(req) => {
                hu.send_control(
                    CONTROL_CHANNEL_ID,
                    false,
                    true,
                    &ControlMessage::PingResponse(wifi::PingResponse {
                        timestamp: req.timestamp,
                    }),
                );
                answered_phone_ping = true;
            }
            other => panic!("unexpected control message while Ready: {other:?}"),
        }
    }

    // HU initiates graceful shutdown.
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
            reason: wifi::shutdown_reason::Enum::Quit as i32,
        }),
    );

    loop {
        let (msg, decoded) = hu.recv_control();
        assert_eq!(msg.channel, CONTROL_CHANNEL_ID);
        assert!(msg.flags.encrypted);
        match decoded {
            ControlMessage::ShutdownResponse(_) => break,
            ControlMessage::PingRequest(_) => {
                // Tolerate an in-flight keepalive ping queued just before shutdown.
            }
            other => panic!("expected SHUTDOWN_RESPONSE, got {other:?}"),
        }
    }

    drop(hu);

    let (trailing, closed_cause) = wait_for_closed_event(&app_rx);
    assert!(
        trailing
            .iter()
            .any(|e| matches!(e, SessionEvent::StateChanged(SessionState::Closed)))
    );
    assert!(matches!(
        closed_cause,
        CloseCause::PeerShutdown { reason: 1 }
    ));

    let returned = runner.join().expect("runner thread joined cleanly");
    assert!(matches!(returned, CloseCause::PeerShutdown { reason: 1 }));
}

#[cfg(unix)]
#[test]
fn integration_negative_tls_alert_reports_identity_index() {
    let mut cfg = test_config();
    cfg.identity_index = 1; // Present ECDSA identity at index 1.

    let (mut hu, app_rx, runner) = spawn_runner_pair(
        cfg,
        TestV1CertVerifier::rejecting(CertificateError::UnknownIssuer),
        "tls-alert.test",
    );

    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::VersionRequest { major: 1, minor: 7 },
    );
    let (_, ver_resp) = hu.recv_control();
    assert!(matches!(
        ver_resp,
        ControlMessage::VersionResponse {
            status: VersionStatus::Match,
            ..
        }
    ));

    // Send ClientHello, receive ServerHello+Cert, reject it, send TLS alert.
    let ch = client_take_outgoing(&mut hu.tls);
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::SslHandshake(Bytes::from(ch)),
    );
    let (_, server_msg) = hu.recv_control();
    let ControlMessage::SslHandshake(server_flight) = server_msg else {
        panic!("expected SSL_HANDSHAKE from phone");
    };
    assert!(client_feed(&mut hu.tls, &server_flight).is_err());

    let alert = client_take_outgoing(&mut hu.tls);
    assert!(!alert.is_empty());
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::SslHandshake(Bytes::from(alert)),
    );

    let (_, cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(
        cause,
        CloseCause::TlsAlert {
            identity_index: 1,
            ref description,
        } if description == "UnknownCA"
    ));

    drop(hu);
    let returned = runner.join().expect("runner joined");
    assert!(matches!(
        returned,
        CloseCause::TlsAlert {
            identity_index: 1,
            ref description,
        } if description == "UnknownCA"
    ));
}

#[cfg(unix)]
#[test]
fn integration_negative_message_before_version_exchange() {
    let (mut hu, app_rx, runner) = spawn_runner_pair(
        test_config(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "before-version.test",
    );

    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 123 }),
    );

    let (_, cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(
        cause,
        CloseCause::ProtocolError(ref err)
            if matches!(
                err.as_ref(),
                SessionError::UnexpectedMessage {
                    state: SessionState::AwaitingVersion,
                    id: msg_id::PING_REQUEST,
                }
            )
    ));

    drop(hu);
    let returned = runner.join().expect("runner joined");
    assert!(matches!(
        returned,
        CloseCause::ProtocolError(ref err)
            if matches!(
                err.as_ref(),
                SessionError::UnexpectedMessage {
                    state: SessionState::AwaitingVersion,
                    id: msg_id::PING_REQUEST,
                }
            )
    ));
}

#[cfg(unix)]
#[test]
fn integration_negative_garbage_protobuf() {
    let cfg = test_config();
    let (mut hu, app_rx, runner) = spawn_runner_pair(
        cfg.clone(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "garbage-proto.test",
    );

    hu.perform_version_and_tls(1, 7);
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
            status: wifi::AuthCompleteIndicationStatus::Ok as i32,
        }),
    );
    let (_, req) = hu.recv_control();
    assert!(matches!(req, ControlMessage::ServiceDiscoveryRequest(_)));

    // Send malformed protobuf bytes for SERVICE_DISCOVERY_RESPONSE (0x0006).
    hu.send_raw(
        CONTROL_CHANNEL_ID,
        MessageFlags::new(false, true),
        Bytes::from_static(&[0x00, 0x06, 0xFF, 0xFF, 0xFF, 0xFF]),
    );

    let (_, cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(
        cause,
        CloseCause::ProtocolError(ref err)
            if matches!(
                err.as_ref(),
                SessionError::Decode {
                    id: Some(msg_id::SERVICE_DISCOVERY_RESPONSE),
                    ..
                }
            )
    ));

    drop(hu);
    let returned = runner.join().expect("runner joined");
    assert!(matches!(
        returned,
        CloseCause::ProtocolError(ref err)
            if matches!(
                err.as_ref(),
                SessionError::Decode {
                    id: Some(msg_id::SERVICE_DISCOVERY_RESPONSE),
                    ..
                }
            )
    ));
}

#[cfg(unix)]
#[test]
fn integration_negative_ping_timeout() {
    let mut cfg = test_config();
    cfg.ping_interval = Duration::from_millis(50);
    cfg.ping_timeout = Duration::from_millis(80);

    let (mut hu, app_rx, runner) = spawn_runner_pair(
        cfg.clone(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "ping-timeout.test",
    );

    hu.perform_version_and_tls(1, 7);
    let opened = hu.perform_auth_and_discovery(
        &cfg.device_name,
        &cfg.device_brand,
        realistic_service_discovery_response(),
    );
    for ch in opened {
        hu.send_control(
            ch,
            true,
            true,
            &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                status: wifi::status::Enum::Ok as i32,
            }),
        );
    }

    let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
    assert!(matches!(
        setup_req,
        aap_core::av::AvMessage::SetupRequest(_)
    ));

    // Receive phone's PING_REQUEST and intentionally ignore it.
    let (msg, decoded) = hu.recv_control();
    assert_eq!(msg.channel, CONTROL_CHANNEL_ID);
    assert!(msg.flags.encrypted);
    assert!(matches!(decoded, ControlMessage::PingRequest(_)));

    let (_, cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(cause, CloseCause::PingTimeout));

    drop(hu);
    let returned = runner.join().expect("runner joined");
    assert!(matches!(returned, CloseCause::PingTimeout));
}

#[cfg(unix)]
#[test]
fn integration_negative_non_video_channel_open_fail_still_reaches_ready() {
    let cfg = test_config();
    let (mut hu, app_rx, runner) = spawn_runner_pair(
        cfg.clone(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "non-video-fail.test",
    );

    hu.perform_version_and_tls(1, 7);
    let opened = hu.perform_auth_and_discovery(
        &cfg.device_name,
        &cfg.device_brand,
        realistic_service_discovery_response(),
    );

    for ch in opened {
        let status = if ch == CH_AUDIO || ch == CH_SENSOR {
            wifi::status::Enum::Fail
        } else {
            wifi::status::Enum::Ok
        };
        hu.send_control(
            ch,
            true,
            true,
            &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                status: status as i32,
            }),
        );
    }

    let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
    assert!(matches!(
        setup_req,
        aap_core::av::AvMessage::SetupRequest(_)
    ));

    let mut failed = BTreeSet::new();
    let mut succeeded = BTreeSet::new();
    loop {
        match recv_app_event(&app_rx) {
            SessionEvent::ChannelFailed { channel } => {
                failed.insert(channel);
            }
            SessionEvent::ChannelOpened { channel } => {
                succeeded.insert(channel);
            }
            SessionEvent::StateChanged(SessionState::Ready) => break,
            SessionEvent::Closed(cause) => {
                panic!("session should reach Ready despite non-video failure, got {cause:?}");
            }
            _ => {}
        }
    }
    assert_eq!(failed, BTreeSet::from([CH_SENSOR, CH_AUDIO]));
    assert_eq!(succeeded, BTreeSet::from([CH_VIDEO, CH_INPUT]));

    // Clean shutdown afterwards.
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
            reason: wifi::shutdown_reason::Enum::Quit as i32,
        }),
    );
    let (_, resp) = hu.recv_control();
    assert!(matches!(resp, ControlMessage::ShutdownResponse(_)));

    drop(hu);
    let returned = runner.join().expect("runner joined");
    assert!(matches!(returned, CloseCause::PeerShutdown { reason: 1 }));
}

#[cfg(unix)]
#[test]
fn integration_negative_video_channel_open_fail_closes_session() {
    let cfg = test_config();
    let (mut hu, app_rx, runner) = spawn_runner_pair(
        cfg.clone(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "video-fail.test",
    );

    hu.perform_version_and_tls(1, 7);
    let _opened = hu.perform_auth_and_discovery(
        &cfg.device_name,
        &cfg.device_brand,
        realistic_service_discovery_response(),
    );

    hu.send_control(
        CH_VIDEO,
        true,
        true,
        &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
            status: wifi::status::Enum::Fail as i32,
        }),
    );

    let (_, cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(
        cause,
        CloseCause::VideoChannelFailed { channel } if channel == CH_VIDEO
    ));

    drop(hu);
    let returned = runner.join().expect("runner joined");
    assert!(matches!(
        returned,
        CloseCause::VideoChannelFailed { channel } if channel == CH_VIDEO
    ));
}

#[test]
fn unit_vendor_only_discovery_reaches_ready_and_duplicate_open_response_errors() {
    let t0 = Instant::now();

    // 1. Only a vendor-extension channel -> zero channels opened, straight to Ready.
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let _client = drive_unit_to_auth_complete(&mut session, RSA_V1_CERT, t0);
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("auth");
    let mut vendor_only = realistic_service_discovery_response();
    vendor_only
        .channels
        .retain(|c| c.vendor_extension_channel.is_some());
    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(vendor_only)),
            )),
            t0,
        )
        .expect("vendor-only SD response");
    assert!(sent_messages(&out).is_empty());
    assert_eq!(session.state(), SessionState::Ready);

    // 2. Duplicate or unknown channel id in CHANNEL_OPEN_RESPONSE errors cleanly.
    let mut session2 = Session::new(test_config(), test_backend(), new_shared_tls());
    let _client2 = drive_unit_to_auth_complete(&mut session2, RSA_V1_CERT, t0);
    session2
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("auth");
    session2
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(
                    realistic_service_discovery_response(),
                )),
            )),
            t0,
        )
        .expect("sd");

    // Unopened channel (vendor channel 5): logged and ignored, since the car
    // may already be projecting by now.
    let out = session2
        .handle(
            SessionInput::Message(incoming_msg(
                CH_VENDOR,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("unrequested channel is ignored");
    assert!(out.is_empty());

    // Open CH_SENSOR once, then send a duplicate response -> UnexpectedMessage.
    session2
        .handle(
            SessionInput::Message(incoming_msg(
                CH_SENSOR,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("first open response");
    let dup = session2
        .handle(
            SessionInput::Message(incoming_msg(
                CH_SENSOR,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("duplicate channel open response is ignored");
    assert!(dup.is_empty());
    assert_eq!(session2.state(), SessionState::OpeningChannels);
}

/// Drives a fresh session to `OpeningChannels` and answers only `answered`.
fn drive_unit_to_opening_channels(session: &mut Session, now: Instant, answered: &[u8]) {
    drive_unit_through_discovery(session, now, realistic_service_discovery_response());
    for &channel in answered {
        open_channel(session, now, channel);
    }
    assert_eq!(session.state(), SessionState::OpeningChannels);
}

/// Returns what the session answers to `discovery`.
fn drive_unit_through_discovery(
    session: &mut Session,
    now: Instant,
    discovery: wifi::ServiceDiscoveryResponse,
) -> Vec<SessionOutput> {
    drive_unit_through_discovery_at(session, now, discovery, (1, 7))
}

fn drive_unit_through_discovery_at(
    session: &mut Session,
    now: Instant,
    discovery: wifi::ServiceDiscoveryResponse,
    version: (u16, u16),
) -> Vec<SessionOutput> {
    let mut last = Vec::new();
    let _client = drive_unit_to_auth_complete_at(session, RSA_V1_CERT, now, version);
    for msg in [
        ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
            status: wifi::AuthCompleteIndicationStatus::Ok as i32,
        }),
        ControlMessage::ServiceDiscoveryResponse(Box::new(discovery)),
    ] {
        last = session
            .handle(
                SessionInput::Message(incoming_msg(CONTROL_CHANNEL_ID, false, true, &msg)),
                now,
            )
            .expect("startup message");
    }
    last
}

fn open_channel(session: &mut Session, now: Instant, channel: u8) -> Vec<SessionOutput> {
    let response = ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
        status: wifi::status::Enum::Ok as i32,
    });
    session
        .handle(
            SessionInput::Message(incoming_msg(channel, true, true, &response)),
            now,
        )
        .expect("channel open response")
}

fn is_shutdown_request(msg: &OutgoingMessage) -> bool {
    matches!(
        control::decode(&msg.payload),
        Ok(ControlMessage::ShutdownRequest(_))
    )
}

#[test]
fn unit_silent_non_video_channel_is_written_off_and_session_becomes_ready() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    // The audio channel never answers its open request.
    drive_unit_to_opening_channels(&mut session, t0, &[CH_SENSOR, CH_VIDEO, CH_INPUT]);

    let out = session
        .handle(SessionInput::Tick, t0 + Duration::from_secs(1))
        .expect("tick");
    assert!(out.is_empty());
    assert_eq!(session.state(), SessionState::OpeningChannels);

    let out = session
        .handle(SessionInput::Tick, t0 + Duration::from_secs(4))
        .expect("tick");
    assert_eq!(session.state(), SessionState::Ready);
    assert_eq!(session.channel_state(CH_AUDIO), Some(ChannelState::Failed));
    assert!(
        events_only(&out)
            .iter()
            .any(|e| matches!(e, SessionEvent::ChannelFailed { channel } if *channel == CH_AUDIO))
    );

    // A late answer for the written-off channel is ignored, not fatal.
    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CH_AUDIO,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            t0 + Duration::from_secs(5),
        )
        .expect("late open response");
    assert!(out.is_empty());
    assert_eq!(session.state(), SessionState::Ready);
}

#[test]
fn unit_silent_video_channel_ends_the_session_with_a_goodbye() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_opening_channels(&mut session, t0, &[CH_SENSOR, CH_AUDIO, CH_INPUT]);

    let out = session
        .handle(SessionInput::Tick, t0 + Duration::from_secs(4))
        .expect("tick");
    assert_eq!(session.state(), SessionState::Closed);
    assert!(sent_messages(&out).iter().any(|m| is_shutdown_request(m)));
    assert!(matches!(
        close_causes(&out).first(),
        Some(CloseCause::VideoChannelFailed { channel }) if *channel == CH_VIDEO
    ));
}

#[test]
fn unit_opening_channels_ignores_malformed_and_unencrypted_messages() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_opening_channels(&mut session, t0, &[CH_SENSOR]);

    for flags in [
        MessageFlags::new(false, true),
        MessageFlags::new(false, false),
    ] {
        let out = session
            .handle(
                SessionInput::Message(Message {
                    channel: CONTROL_CHANNEL_ID,
                    flags,
                    payload: Bytes::from_static(&[0x00, 0x0b, 0xFF, 0xFF, 0xFF, 0xFF]),
                }),
                t0,
            )
            .expect("odd message is ignored while opening channels");
        assert!(out.is_empty());
    }
    assert_eq!(session.state(), SessionState::OpeningChannels);
}

#[test]
fn unit_audio_channel_open_is_followed_by_a_setup_request() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_opening_channels(&mut session, t0, &[]);

    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CH_AUDIO,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            t0,
        )
        .expect("audio open response");
    let sent = sent_messages(&out);
    let setup = sent.first().expect("audio setup request");
    assert_eq!(setup.channel, CH_AUDIO);
    assert!(!setup.flags.control && setup.flags.encrypted);
    assert!(matches!(
        aap_core::av::decode(&setup.payload),
        Ok(aap_core::av::AvMessage::SetupRequest(req))
            if req.config_index == aap_core::av::media_codec::AUDIO_PCM
    ));

    // The head unit's answer is ignored without ending the session.
    let response = aap_core::av::encode(&aap_core::av::AvMessage::SetupResponse(
        wifi::AvChannelSetupResponse {
            media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
            max_unacked: 1,
            configs: vec![0],
        },
    ));
    let out = session
        .handle(
            SessionInput::Message(Message {
                channel: CH_AUDIO,
                flags: MessageFlags::new(false, true),
                payload: response,
            }),
            t0,
        )
        .expect("audio setup response");
    assert!(out.is_empty());
}

/// Ticks just before and at the end of the 15 s setup limit that started at
/// `t0`, and returns what the session was waiting for when it closed, and
/// whether it said goodbye.
fn expect_setup_timeout(session: &mut Session, t0: Instant) -> (&'static str, bool) {
    let state = session.state();
    session
        .handle(SessionInput::Tick, t0 + Duration::from_millis(14_900))
        .expect("tick before the limit");
    assert_ne!(session.state(), SessionState::Closed, "too early: {state}");
    let out = session
        .handle(SessionInput::Tick, t0 + Duration::from_secs(15))
        .expect("tick at the limit");
    assert_eq!(session.state(), SessionState::Closed);
    let said_goodbye = sent_messages(&out).iter().any(|m| is_shutdown_request(m));
    match close_causes(&out).as_slice() {
        [CloseCause::SetupTimeout { waiting_for }] => (waiting_for, said_goodbye),
        other => panic!("expected a setup timeout in {state}, got {other:?}"),
    }
}

fn version_request() -> SessionInput {
    SessionInput::Message(incoming_msg(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::VersionRequest { major: 1, minor: 7 },
    ))
}

#[test]
fn unit_a_head_unit_that_goes_quiet_during_setup_ends_the_session() {
    let t0 = Instant::now();
    let new_session = || Session::new(test_config(), test_backend(), new_shared_tls());

    let mut session = new_session();
    session.handle(version_request(), t0).expect("version");
    assert_eq!(
        expect_setup_timeout(&mut session, t0),
        ("secure handshake", false)
    );

    let mut session = new_session();
    let _client = drive_unit_to_auth_complete(&mut session, RSA_V1_CERT, t0);
    assert_eq!(
        expect_setup_timeout(&mut session, t0),
        ("sign-in result", false)
    );

    // From here on the head unit can read a goodbye. The limit covers the
    // whole setup, so a step that finished late doesn't extend it.
    let mut session = new_session();
    let _client = drive_unit_to_auth_complete(&mut session, RSA_V1_CERT, t0);
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            t0 + Duration::from_secs(12),
        )
        .expect("auth complete");
    assert_eq!(
        expect_setup_timeout(&mut session, t0),
        ("service list", true)
    );

    // Every channel is open, but the video setup is never answered.
    let mut session = new_session();
    drive_unit_to_ready(&mut session, t0);
    assert_eq!(
        expect_setup_timeout(&mut session, t0),
        ("answer to the video setup", true)
    );
}

#[test]
fn unit_waiting_for_the_head_unit_to_start_has_no_time_limit() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let day = Duration::from_secs(86_400);
    let out = session.handle(SessionInput::Tick, t0 + day).expect("tick");
    assert!(out.is_empty());

    // The limit starts with the version request, and again if it's repeated.
    let first = t0 + day;
    session.handle(version_request(), first).expect("version");
    let again = first + Duration::from_secs(10);
    session.handle(version_request(), again).expect("version");
    assert_eq!(
        expect_setup_timeout(&mut session, again),
        ("secure handshake", false)
    );
}

#[test]
fn unit_setup_limit_ends_with_the_video_setup_even_if_the_screen_is_never_given() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, t0);
    session
        .handle(
            video_msg(&AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
                media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
                max_unacked: 1,
                configs: vec![0],
            })),
            t0 + Duration::from_secs(14),
        )
        .expect("video setup");

    // The head unit answers pings but never the request for its screen.
    for sec in 14..120 {
        let now = t0 + Duration::from_secs(sec);
        let out = session.handle(SessionInput::Tick, now).expect("tick");
        for msg in sent_messages(&out) {
            if let Ok(ControlMessage::PingRequest(req)) = control::decode(&msg.payload) {
                let pong = ControlMessage::PingResponse(wifi::PingResponse {
                    timestamp: req.timestamp,
                });
                session
                    .handle(
                        SessionInput::Message(incoming_msg(CONTROL_CHANNEL_ID, false, true, &pong)),
                        now,
                    )
                    .expect("pong");
            }
        }
    }
    assert_eq!(session.state(), SessionState::Ready);

    // The car hands over its screen after all.
    let out = session
        .handle(video_focus(1, false), t0 + Duration::from_secs(120))
        .expect("focus");
    assert!(
        events_only(&out)
            .iter()
            .any(|e| matches!(e, SessionEvent::VideoStarted { .. }))
    );
}

#[test]
fn unit_goodbye_is_only_offered_once_the_head_unit_can_read_it() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    assert!(session.goodbye().is_none());
    drive_unit_to_ready(&mut session, t0);
    assert!(session.goodbye().is_some_and(|m| is_shutdown_request(&m)));
    session
        .handle(SessionInput::Shutdown, t0)
        .expect("local shutdown");
    assert!(session.goodbye().is_none());
}

#[cfg(unix)]
#[test]
fn integration_peer_eof_closes_runner_with_transport_eof() {
    let (hu, app_rx, runner) = spawn_runner_pair(
        test_config(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "eof.test",
    );

    // Peer disconnects immediately without sending anything.
    drop(hu);

    let (_, cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(
        cause,
        CloseCause::Transport(aap_core::transport::CloseReason::Eof)
    ));

    let returned = runner.join().expect("runner joined");
    assert!(matches!(
        returned,
        CloseCause::Transport(aap_core::transport::CloseReason::Eof)
    ));
}

// ---------------------------------------------------------------------------
// Cross-platform TCP Transport::spawn_tcp + run_session no-hang tests
// ---------------------------------------------------------------------------

struct TcpRunnerPair {
    hu: FakeHeadUnit<TcpStream>,
    app_rx: mpsc::Receiver<SessionEvent>,
    shutdown: Arc<AtomicBool>,
    done_rx: mpsc::Receiver<CloseCause>,
    runner: thread::JoinHandle<()>,
}

fn spawn_tcp_runner_pair(
    cfg: SessionConfig,
    verifier: TestV1CertVerifier,
    sni: &str,
) -> TcpRunnerPair {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind localhost port 0");
    let addr = listener.local_addr().expect("listener local_addr");
    let client_stream = TcpStream::connect(addr).expect("connect fake HU over TCP");
    let (server_stream, _) = listener.accept().expect("accept TCP connection");

    let tls = new_shared_tls();
    let (event_tx, transport_rx) = event_channel();
    let handle = Transport::spawn_tcp(
        server_stream,
        Arc::clone(&tls),
        TransportConfig::default(),
        event_tx,
    )
    .expect("spawn_tcp");

    let session = Session::new(cfg, test_backend(), tls);
    let (app_tx, app_rx) = mpsc::channel();
    let shutdown = Arc::new(AtomicBool::new(false));
    let shutdown_for_runner = Arc::clone(&shutdown);
    let (done_tx, done_rx) = mpsc::channel();

    let runner = thread::spawn(move || {
        let cause = run_session(
            handle,
            transport_rx,
            session,
            app_tx,
            &shutdown_for_runner,
            &mut (),
        );
        let _ = done_tx.send(cause);
    });

    let client = make_tls12_client(verifier, sni);
    let hu = FakeHeadUnit::from_tcp(client_stream, client);
    TcpRunnerPair {
        hu,
        app_rx,
        shutdown,
        done_rx,
        runner,
    }
}

#[test]
fn integration_tcp_local_shutdown_does_not_hang_when_peer_keeps_socket_open() {
    let mut cfg = test_config();
    cfg.shutdown_timeout = Duration::from_millis(250);

    let TcpRunnerPair {
        mut hu,
        app_rx,
        shutdown,
        done_rx,
        runner,
    } = spawn_tcp_runner_pair(
        cfg.clone(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "tcp-shutdown-nohang.test",
    );

    hu.perform_version_and_tls(1, 7);
    let opened = hu.perform_auth_and_discovery(
        &cfg.device_name,
        &cfg.device_brand,
        realistic_service_discovery_response(),
    );
    for ch in opened {
        hu.send_control(
            ch,
            true,
            true,
            &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                status: wifi::status::Enum::Ok as i32,
            }),
        );
    }

    loop {
        if matches!(
            recv_app_event(&app_rx),
            SessionEvent::StateChanged(SessionState::Ready)
        ) {
            break;
        }
    }

    // Trigger local shutdown while the fake peer deliberately keeps its TCP
    // socket open and never responds to SHUTDOWN_REQUEST or closes.
    let start = Instant::now();
    shutdown.store(true, Ordering::Release);

    let cause = done_rx
        .recv_timeout(Duration::from_secs(2))
        .expect("run_session must return within 2 seconds even when peer keeps socket open");
    assert!(
        start.elapsed() < Duration::from_secs(2),
        "run_session took too long: {:?}",
        start.elapsed()
    );
    assert!(matches!(cause, CloseCause::ShutdownTimeout));

    // Only drop the peer socket after run_session has already finished and joined.
    runner.join().expect("runner thread joined cleanly");
    drop(hu);
}

#[test]
fn integration_tcp_protocol_error_does_not_hang_when_peer_keeps_socket_open() {
    let TcpRunnerPair {
        mut hu,
        app_rx,
        shutdown: _shutdown,
        done_rx,
        runner,
    } = spawn_tcp_runner_pair(
        test_config(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "tcp-proto-err-nohang.test",
    );

    let start = Instant::now();
    // Send an out-of-state message (PING before VERSION_REQUEST) and keep the
    // socket open forever without closing.
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 42 }),
    );

    let (_, event_cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(event_cause, CloseCause::ProtocolError(_)));

    let cause = done_rx
        .recv_timeout(Duration::from_secs(2))
        .expect("run_session must return within 2 seconds on protocol error with open peer socket");
    assert!(
        start.elapsed() < Duration::from_secs(2),
        "run_session took too long: {:?}",
        start.elapsed()
    );
    assert!(matches!(cause, CloseCause::ProtocolError(_)));

    // Only drop the peer socket after run_session has already finished and joined.
    runner.join().expect("runner thread joined cleanly");
    drop(hu);
}

/// A head unit that hangs up right after its version request must be reported
/// as the peer closing (EOF), not as "writer queue is closed": the reader
/// closes the writer queue before the runner tries to send the response.
#[cfg(unix)]
#[test]
fn integration_peer_hangup_after_version_reports_eof_not_writer_closed() {
    use std::io::Write as _;

    for _ in 0..20 {
        let (transport_stream, mut peer_stream) = UnixStream::pair().expect("UnixStream::pair");
        let transport_reader = transport_stream
            .try_clone()
            .expect("clone transport stream");
        let tls = new_shared_tls();
        let (handle, transport_rx) = spawn_transport(
            transport_reader,
            transport_stream,
            Arc::clone(&tls),
            TransportConfig::default(),
        )
        .expect("spawn transport");
        let session = Session::new(test_config(), test_backend(), tls);
        let (app_tx, _app_rx) = mpsc::channel();
        let runner = thread::spawn(move || {
            run_session(
                handle,
                transport_rx,
                session,
                app_tx,
                &AtomicBool::new(false),
                &mut (),
            )
        });

        // Single plaintext frame on channel 0: VERSION_REQUEST 1.7, then hang up.
        peer_stream
            .write_all(&[0x00, 0x03, 0x00, 0x06, 0x00, 0x01, 0x00, 0x01, 0x00, 0x07])
            .expect("write version request");
        drop(peer_stream);

        let cause = runner.join().expect("runner thread panicked");
        assert!(
            matches!(
                cause,
                CloseCause::Transport(aap_core::transport::CloseReason::Eof)
            ),
            "expected Transport(Eof), got {cause:?}"
        );
    }
}

// ---------------------------------------------------------------------------
// Input channel (touch) and exit to the car's screen
// ---------------------------------------------------------------------------

fn input_msg(channel: u8, id: u16, body: &[u8]) -> Message {
    let mut payload = id.to_be_bytes().to_vec();
    payload.extend_from_slice(body);
    Message {
        channel,
        flags: MessageFlags::new(false, true),
        payload: Bytes::from(payload),
    }
}

fn touch_body(action: i32, x: u32, y: u32) -> Vec<u8> {
    use prost::Message as _;
    wifi::InputEventIndication {
        timestamp: 7,
        disp_channel: None,
        touch_event: Some(wifi::TouchEvent {
            touch_location: vec![wifi::TouchLocation {
                x,
                y,
                pointer_id: 0,
            }],
            action_index: None,
            touch_action: action,
        }),
        button_event: None,
        absolute_input_event: None,
        relative_input_event: None,
    }
    .encode_to_vec()
}

/// Drives a session with [`SessionConfig`] `config` to service discovery,
/// opens its input channel, and returns the `BINDING_REQUEST` it sends.
fn input_channel_binding(config: SessionConfig) -> Vec<u8> {
    let now = Instant::now();
    let mut session = Session::new(config, test_backend(), new_shared_tls());
    let _client = drive_unit_to_auth_complete(&mut session, RSA_V1_CERT, now);
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
                    status: wifi::AuthCompleteIndicationStatus::Ok as i32,
                }),
            )),
            now,
        )
        .expect("auth complete");
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                true,
                &ControlMessage::ServiceDiscoveryResponse(Box::new(
                    realistic_service_discovery_response(),
                )),
            )),
            now,
        )
        .expect("service discovery response");
    let touch = session.head_unit().and_then(HeadUnitInfo::touch_screen);
    assert_eq!(
        touch.map(|t| (t.width, t.height)),
        Some((1280, 720)),
        "touch screen size from the input channel descriptor"
    );

    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CH_INPUT,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            now,
        )
        .expect("input channel open");
    let sent = sent_messages(&out);
    assert_eq!(sent.len(), 1, "one BINDING_REQUEST: {sent:?}");
    let binding = sent.first().expect("binding request");
    assert_eq!(binding.channel, CH_INPUT);
    assert_eq!(binding.priority, Priority::Input);
    assert!(binding.flags.encrypted && !binding.flags.control);
    binding.payload.to_vec()
}

#[test]
fn unit_input_channel_open_sends_key_binding_and_records_touch_screen() {
    // No keys configured: touches only, every key stays with the car.
    assert_eq!(
        input_channel_binding(test_config()),
        aap_core::input::binding_request(&[]).as_ref()
    );
}

#[test]
fn unit_wheel_keys_are_bound_where_the_head_unit_has_them() {
    let config = SessionConfig {
        keycodes: aap_core::input::WHEEL_KEYCODES.to_vec(),
        ..test_config()
    };
    // The head unit lists 1, 3, 4, 5, 6, 85, 87 and 88: only the call and
    // media keys are wheel keys.
    assert_eq!(
        input_channel_binding(config),
        aap_core::input::binding_request(&[5, 6, 85, 87, 88]).as_ref()
    );
}

#[test]
fn unit_a_car_with_its_own_options_gets_them() {
    let identity = parse_identity(&realistic_service_discovery_response());
    let car = |identity: &str| CarOptions {
        identity: identity.to_owned(),
        keycodes: aap_core::input::WHEEL_KEYCODES.to_vec(),
        driver_display: false,
    };
    let own = SessionConfig {
        car_options: vec![car("another car"), car(&identity)],
        ..test_config()
    };
    assert_eq!(
        input_channel_binding(own),
        aap_core::input::binding_request(&[5, 6, 85, 87, 88]).as_ref()
    );
    let other = SessionConfig {
        car_options: vec![car("another car")],
        ..test_config()
    };
    assert_eq!(
        input_channel_binding(other),
        aap_core::input::binding_request(&[]).as_ref()
    );
}

/// [`HeadUnitInfo::identity`] of a head unit that answers with `response`.
fn parse_identity(response: &wifi::ServiceDiscoveryResponse) -> String {
    [
        &response.headunit_manufacturer,
        &response.headunit_model,
        &response.car_model,
        &response.car_year,
        &response.car_serial,
    ]
    .map(String::as_str)
    .join("|")
}

#[test]
fn unit_touches_become_events_and_bad_input_never_closes_the_session() {
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, now);

    let out = session
        .handle(
            SessionInput::Message(input_msg(CH_INPUT, 0x8001, &touch_body(0, 100, 200))),
            now,
        )
        .expect("touch");
    let events = events_only(&out);
    let [SessionEvent::Touch(touch)] = events.as_slice() else {
        panic!("expected one touch event, got {events:?}");
    };
    assert_eq!(touch.action, aap_core::input::TouchAction::Press);
    assert_eq!(touch.pointers.len(), 1);
    assert_eq!(touch.pointers.first().map(|p| (p.x, p.y)), Some((100, 200)));

    // Binding answers, unknown ids and garbage are logged and dropped.
    for (id, body) in [
        (0x8003u16, vec![0x08, 0x00]),
        (0x8003, vec![0x08, 0x01]),
        (0x8009, vec![0x01]),
        (0x8001, vec![0xff, 0xff, 0xff]),
        (0x8001, Vec::new()),
    ] {
        let out = session
            .handle(SessionInput::Message(input_msg(CH_INPUT, id, &body)), now)
            .expect("input never errors");
        assert!(out.is_empty(), "0x{id:04x} should be dropped: {out:?}");
    }
    assert_eq!(session.state(), SessionState::Ready);
}

#[test]
fn unit_wheel_key_presses_become_events() {
    use prost::Message as _;
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, now);

    let body = wifi::InputEventIndication {
        timestamp: 7,
        disp_channel: None,
        touch_event: None,
        button_event: Some(wifi::ButtonEvents {
            button_events: vec![wifi::ButtonEvent {
                scan_code: aap_core::input::keycode::MEDIA_NEXT,
                is_pressed: true,
                meta: None,
                long_press: Some(false),
            }],
        }),
        absolute_input_event: None,
        relative_input_event: None,
    }
    .encode_to_vec();
    let out = session
        .handle(
            SessionInput::Message(input_msg(CH_INPUT, 0x8001, &body)),
            now,
        )
        .expect("key");
    let events = events_only(&out);
    let [SessionEvent::Keys(keys)] = events.as_slice() else {
        panic!("expected one key event, got {events:?}");
    };
    assert_eq!(keys.keys.len(), 1);
    assert_eq!(
        keys.keys.first().map(|k| (k.code, k.down)),
        Some((87, true))
    );
    assert_eq!(session.state(), SessionState::Ready);
}

/// Drives a session to `OpeningChannels` with `discovery` and answers OK for
/// the sensor channel, returning what the session sent in reply.
fn open_sensor_channel(
    session: &mut Session,
    discovery: wifi::ServiceDiscoveryResponse,
    now: Instant,
) -> Vec<SessionOutput> {
    let _client = drive_unit_to_auth_complete(session, RSA_V1_CERT, now);
    for msg in [
        ControlMessage::AuthComplete(wifi::AuthCompleteIndication {
            status: wifi::AuthCompleteIndicationStatus::Ok as i32,
        }),
        ControlMessage::ServiceDiscoveryResponse(Box::new(discovery)),
    ] {
        session
            .handle(
                SessionInput::Message(incoming_msg(CONTROL_CHANNEL_ID, false, true, &msg)),
                now,
            )
            .expect("auth and discovery");
    }
    session
        .handle(
            SessionInput::Message(incoming_msg(
                CH_SENSOR,
                true,
                true,
                &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
                    status: wifi::status::Enum::Ok as i32,
                }),
            )),
            now,
        )
        .expect("sensor channel open")
}

#[test]
fn unit_sensor_channel_open_asks_for_night_mode_when_advertised() {
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let out = open_sensor_channel(&mut session, realistic_service_discovery_response(), now);
    let sensors = session
        .head_unit()
        .and_then(|hu| hu.channels.iter().find(|ch| ch.id == CH_SENSOR))
        .map(|ch| ch.sensors.clone());
    assert_eq!(
        sensors,
        Some(vec![SensorKind::DrivingStatus, SensorKind::Night])
    );
    let sent = sent_messages(&out);
    let [request] = sent.as_slice() else {
        panic!("expected one SENSOR_START_REQUEST, got {sent:?}");
    };
    assert_eq!(request.channel, CH_SENSOR);
    assert_eq!(request.priority, Priority::Input);
    assert!(request.flags.encrypted && !request.flags.control);
    assert_eq!(
        request.payload.as_ref(),
        aap_core::sensor::start_request(SensorKind::Night).as_ref()
    );
}

#[test]
fn unit_sensor_channel_without_night_mode_gets_no_request() {
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let mut discovery = realistic_service_discovery_response();
    for ch in &mut discovery.channels {
        if let Some(sensor) = ch.sensor_channel.as_mut() {
            sensor
                .sensors
                .retain(|s| s.r#type != wifi::sensor_type::Enum::NightData as i32);
        }
    }
    let out = open_sensor_channel(&mut session, discovery, now);
    assert!(sent_messages(&out).is_empty(), "no request: {out:?}");
}

#[test]
fn unit_night_mode_changes_become_events_and_bad_sensor_data_never_closes_the_session() {
    use prost::Message as _;
    let night = |readings: &[bool]| {
        wifi::SensorEventIndication {
            night_mode: readings
                .iter()
                .map(|&is_night| wifi::NightMode { is_night })
                .collect(),
            ..Default::default()
        }
        .encode_to_vec()
    };
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_ready(&mut session, now);

    let mut send = |body: &[u8], id: u16| {
        let out = session
            .handle(SessionInput::Message(input_msg(CH_SENSOR, id, body)), now)
            .expect("sensor messages never error");
        events_only(&out)
            .into_iter()
            .filter_map(|e| match e {
                SessionEvent::NightMode { night } => Some(*night),
                _ => None,
            })
            .collect::<Vec<_>>()
    };
    assert_eq!(send(&night(&[true]), 0x8003), vec![true]);
    assert_eq!(
        send(&night(&[true]), 0x8003),
        Vec::<bool>::new(),
        "unchanged"
    );
    assert_eq!(send(&night(&[true, false]), 0x8003), vec![false]);
    assert_eq!(send(&night(&[]), 0x8003), Vec::<bool>::new(), "no reading");
    for (id, body) in [
        (0x8002u16, vec![0x08, 0x00]),
        (0x8002, vec![0x08, 0x01]),
        (0x8009, vec![0x01]),
        (0x8003, vec![0xff, 0xff, 0xff]),
    ] {
        assert!(send(&body, id).is_empty(), "0x{id:04x} should be dropped");
    }
    assert_eq!(session.state(), SessionState::Ready);
}

#[test]
fn unit_exit_to_native_needs_focused_video() {
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    // Before Ready: ignored.
    let out = session
        .handle(SessionInput::ExitToNative, now)
        .expect("exit before ready");
    assert!(out.is_empty());

    drive_unit_to_ready(&mut session, now);
    // Ready but video not focused yet: ignored.
    let out = session
        .handle(SessionInput::ExitToNative, now)
        .expect("exit before focus");
    assert!(
        out.is_empty(),
        "no focus request before video focus: {out:?}"
    );
}

/// An AV message from the head unit on the video channel.
fn video_msg(msg: &AvMessage) -> SessionInput {
    SessionInput::Message(Message {
        channel: CH_VIDEO,
        flags: MessageFlags::new(false, true),
        payload: av::encode(msg),
    })
}

/// The head unit gives video focus (mode 1) or shows its own screen (2, or 3
/// for a moment).
fn video_focus(focus_mode: i32, unrequested: bool) -> SessionInput {
    video_msg(&AvMessage::VideoFocusIndication(
        wifi::VideoFocusIndication {
            focus_mode,
            unrequested,
        },
    ))
}

/// Drives a session to `Ready` with video focused and a window of one frame.
fn drive_unit_to_streaming(session: &mut Session, now: Instant) {
    drive_unit_to_streaming_with_window(session, now, 1);
}

/// Like [`drive_unit_to_streaming`], with a window of `max_unacked` frames.
fn drive_unit_to_streaming_with_window(session: &mut Session, now: Instant, max_unacked: u32) {
    drive_unit_to_ready(session, now);
    let setup = video_msg(&AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
        media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
        max_unacked,
        configs: vec![0],
    }));
    for input in [setup, video_focus(1, false)] {
        session.handle(input, now).expect("video setup");
    }
}

/// The video messages in `outputs`, decoded.
fn sent_video(outputs: &[SessionOutput]) -> Vec<AvMessage> {
    sent_messages(outputs)
        .iter()
        .filter(|msg| msg.channel == CH_VIDEO)
        .map(|msg| av::decode(&msg.payload).expect("AV message"))
        .collect()
}

#[test]
fn unit_a_head_unit_showing_its_own_screen_is_asked_for_it_back() {
    // Both the explicit request and the Restart picture button ask.
    for input in [SessionInput::ReturnFromNative, SessionInput::RestartVideo] {
        let t0 = Instant::now();
        let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
        // Before the video channel is open there's nothing to ask for.
        assert!(
            session
                .handle(input.clone(), t0)
                .expect("too early")
                .is_empty()
        );
        drive_unit_to_streaming(&mut session, t0);

        let out = session.handle(video_focus(2, true), t0).expect("native");
        assert!(
            events_only(&out)
                .iter()
                .any(|e| matches!(e, SessionEvent::NativeScreen { transient: false }))
        );

        // The head unit keeps its screen at first: each request goes out, and
        // none of them ends the session or starts video by itself.
        for _ in 0..2 {
            let out = session.handle(input.clone(), t0).expect("ask");
            assert!(matches!(
                sent_video(&out).as_slice(),
                [AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
                    focus_mode: 1,
                    ..
                })]
            ));
            assert!(events_only(&out).is_empty());
            let out = session.handle(video_focus(2, false), t0).expect("refused");
            assert!(out.is_empty(), "still its own screen: {out:?}");
        }

        // Then it agrees.
        let out = session.handle(video_focus(1, false), t0).expect("granted");
        assert!(matches!(
            sent_video(&out).as_slice(),
            [AvMessage::StartIndication(_)]
        ));
        assert!(
            events_only(&out)
                .iter()
                .any(|e| matches!(e, SessionEvent::VideoStarted { .. }))
        );
        assert_eq!(session.state(), SessionState::Ready);
    }
}

#[test]
fn unit_asking_for_the_screen_while_streaming_does_nothing() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_streaming(&mut session, t0);
    let stream = session.video().and_then(|v| v.current_session_id());
    let out = session
        .handle(SessionInput::ReturnFromNative, t0)
        .expect("already showing");
    assert!(out.is_empty());
    assert_eq!(session.video().and_then(|v| v.current_session_id()), stream);
}

#[test]
fn unit_restart_video_restarts_the_stream_and_leaves_the_session_alone() {
    use aap_core::video::{RESTART_GAP, VideoState};

    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    // Nothing to restart before the video channel is open.
    let out = session
        .handle(SessionInput::RestartVideo, t0)
        .expect("restart before ready");
    assert!(out.is_empty());

    drive_unit_to_streaming(&mut session, t0);
    let frame = |timestamp_us| SessionInput::VideoFrame {
        data: Bytes::from_static(&[0, 0, 1, 0x65, 0x88]),
        timestamp_us,
        codec_config: false,
    };
    session.handle(frame(1), t0).expect("frame");
    let first = session.video().and_then(|v| v.current_session_id());

    let out = session
        .handle(SessionInput::RestartVideo, t0)
        .expect("restart");
    assert!(
        matches!(
            sent_video(&out).as_slice(),
            [
                AvMessage::StopIndication(_),
                AvMessage::VideoFocusRequest(_)
            ]
        ),
        "STOP and a request for the screen: {out:?}"
    );
    assert!(
        events_only(&out)
            .iter()
            .any(|e| matches!(e, SessionEvent::VideoPaused))
    );
    // A frame the old encoder was still handing over isn't sent, and isn't an error.
    let out = session.handle(frame(2), t0).expect("late frame");
    assert!(out.is_empty());

    let out = session
        .handle(SessionInput::Tick, t0 + RESTART_GAP / 2)
        .expect("tick in the gap");
    assert!(out.is_empty(), "too early: {out:?}");
    let out = session
        .handle(SessionInput::Tick, t0 + RESTART_GAP)
        .expect("tick after the gap");
    assert_eq!(sent_messages(&out).len(), 1, "START: {out:?}");
    assert!(
        events_only(&out)
            .iter()
            .any(|e| matches!(e, SessionEvent::VideoStarted { .. }))
    );
    let video = session.video().expect("video channel");
    assert_eq!(video.state(), VideoState::Focused);
    assert_eq!(video.in_flight(), 0);
    assert_ne!(video.current_session_id(), first);
    assert_eq!(session.state(), SessionState::Ready);

    let out = session
        .handle(frame(3), t0 + RESTART_GAP)
        .expect("first frame of the new stream");
    assert_eq!(sent_messages(&out).len(), 1);
}

fn video_frame(timestamp_us: u64, codec_config: bool) -> SessionInput {
    SessionInput::VideoFrame {
        data: Bytes::from_static(&[0, 0, 0, 1, 0x65]),
        timestamp_us,
        codec_config,
    }
}

/// What the head unit receives, in order, when all of `outputs` is queued
/// before the writer gets to any of it (a slow link).
fn wire_order(outputs: &[SessionOutput]) -> Vec<String> {
    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    for msg in sent_messages(outputs) {
        // Only the order matters here, so skip encryption.
        let mut msg = msg.clone();
        msg.flags = MessageFlags::new(msg.flags.control, false);
        handle.send(msg).expect("queue message");
    }
    let writer = thread::spawn(move || {
        let mut wire = Vec::new();
        queue.run(&mut wire, new_shared_tls()).expect("writer");
        wire
    });
    assert!(handle.flush(TEST_TIMEOUT));
    handle.close();
    let wire = writer.join().expect("writer thread");

    let mut frames = FrameDecoder::new();
    frames.push(&wire);
    let mut messages = Reassembler::new(1 << 20);
    let mut names = Vec::new();
    while let Some(frame) = frames.next_frame().expect("frame") {
        let Some(msg) = messages.push(frame).expect("message") else {
            continue;
        };
        names.push(if msg.channel == CH_VIDEO {
            match av::decode(&msg.payload).expect("AV message") {
                AvMessage::StartIndication(start) => format!("start {}", start.session),
                AvMessage::StopIndication(_) => "stop".to_owned(),
                AvMessage::MediaIndication { .. } => "headers".to_owned(),
                AvMessage::MediaWithTimestamp { timestamp_us, .. } => {
                    format!("frame {timestamp_us}")
                }
                other => format!("{other:?}"),
            }
        } else {
            match control::decode(&msg.payload).expect("control message") {
                ControlMessage::ShutdownRequest(_) => "goodbye".to_owned(),
                other => format!("{other:?}"),
            }
        });
    }
    names
}

#[test]
fn unit_old_frames_never_land_in_the_stream_after_a_focus_change() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    drive_unit_to_streaming_with_window(&mut session, t0, 4);

    let mut out = Vec::new();
    for input in [
        video_frame(1, false),
        video_frame(2, false),
        video_frame(3, false),
        // The car takes the screen (a call), then gives it back.
        video_focus(2, true),
        video_focus(1, true),
        video_frame(100, true),
        video_frame(101, false),
    ] {
        out.extend(session.handle(input, t0).expect("input"));
    }
    assert_eq!(
        wire_order(&out),
        [
            "frame 1",
            "frame 2",
            "frame 3",
            "stop",
            "start 2",
            "headers",
            "frame 101"
        ]
    );
}

#[test]
fn unit_no_frame_follows_the_goodbye() {
    let t0 = Instant::now();
    let streaming = || {
        let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
        drive_unit_to_streaming_with_window(&mut session, t0, 4);
        let mut out = Vec::new();
        for n in 1..=3 {
            out.extend(session.handle(video_frame(n, false), t0).expect("frame"));
        }
        (session, out)
    };

    // The phone ends the session.
    let (mut session, mut out) = streaming();
    out.extend(session.handle(SessionInput::Shutdown, t0).expect("quit"));
    assert_eq!(
        wire_order(&out),
        ["frame 1", "frame 2", "frame 3", "stop", "goodbye"]
    );

    // The session ends on an error, which sends only the goodbye.
    let (session, mut out) = streaming();
    out.push(SessionOutput::Send(session.goodbye().expect("goodbye")));
    assert_eq!(
        wire_order(&out),
        ["frame 1", "frame 2", "frame 3", "goodbye"]
    );
}

/// Opens the video channel of a head unit whose video configs have these
/// resolution numbers.
fn open_video_with_resolutions(resolutions: &[i32]) -> (Session, Vec<SessionOutput>) {
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let mut discovery = realistic_service_discovery_response();
    for av in discovery
        .channels
        .iter_mut()
        .filter_map(|channel| channel.av_channel.as_mut())
        .filter(|av| !av.video_configs.is_empty())
    {
        let template = av.video_configs.first().expect("a video config").clone();
        av.video_configs = resolutions
            .iter()
            .map(|&video_resolution| wifi::VideoConfig {
                video_resolution,
                ..template.clone()
            })
            .collect();
    }
    drive_unit_through_discovery(&mut session, now, discovery);
    let outputs = open_channel(&mut session, now, CH_VIDEO);
    (session, outputs)
}

/// The codecs named in the SETUP_REQUESTs among `outputs`.
fn setup_codecs(outputs: &[SessionOutput]) -> Vec<u32> {
    sent_messages(outputs)
        .iter()
        .filter(|msg| !msg.flags.control)
        .filter_map(|msg| match av::decode(&msg.payload) {
            Ok(AvMessage::SetupRequest(setup)) => Some(setup.config_index),
            _ => None,
        })
        .collect()
}

/// A newer head unit names the codecs it takes and may have a second screen,
/// for the instrument cluster.
#[test]
fn unit_channels_are_set_up_with_the_codecs_the_head_unit_names() {
    const CH_CLUSTER: u8 = 40;
    let now = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());
    let mut discovery = realistic_service_discovery_response();
    for channel in &mut discovery.channels {
        let Some(av) = channel.av_channel.as_mut() else {
            continue;
        };
        if av.video_configs.is_empty() {
            av.stream_type = 2; // AAC
        } else {
            av.display_type = Some(0);
            for config in &mut av.video_configs {
                config.video_codec_type = Some(7); // H.265
            }
        }
    }
    let mut cluster = discovery
        .channels
        .iter()
        .find(|channel| channel.channel_id == u32::from(CH_VIDEO))
        .expect("a video channel")
        .clone();
    cluster.channel_id = u32::from(CH_CLUSTER);
    cluster
        .av_channel
        .as_mut()
        .expect("av channel")
        .display_type = Some(1);
    // First in the list, so that taking the first screen would be wrong.
    discovery.channels.insert(0, cluster);

    let outputs = drive_unit_through_discovery(&mut session, now, discovery);
    assert!(
        sent_messages(&outputs)
            .iter()
            .all(|msg| msg.channel != CH_CLUSTER),
        "the cluster's screen stays with the car"
    );
    let audio = open_channel(&mut session, now, CH_AUDIO);
    assert_eq!(setup_codecs(&audio), [2]);
    let video = open_channel(&mut session, now, CH_VIDEO);
    assert_eq!(setup_codecs(&video), [7]);
}

#[test]
fn unit_a_video_size_rustauto_does_not_know_is_skipped() {
    let (mut session, outputs) = open_video_with_resolutions(&[77, 2]);
    assert!(close_causes(&outputs).is_empty());
    let setup = video_msg(&AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
        media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
        max_unacked: 1,
        configs: vec![1],
    }));
    let mut started = Vec::new();
    for input in [setup, video_focus(1, false)] {
        started.extend(session.handle(input, Instant::now()).expect("video setup"));
    }
    assert!(
        sent_video(&started)
            .iter()
            .any(|msg| matches!(msg, AvMessage::StartIndication(start) if start.config == 1)),
        "{started:?}"
    );
    assert!(
        events_only(&started).iter().any(|event| matches!(
            event,
            SessionEvent::VideoStarted { config, .. }
                if config.resolution.dimensions() == Some((1280, 720))
        )),
        "{started:?}"
    );

    // Streaming in a size of its own choosing would not be a picture the car
    // can show, so rustauto says why it stops and says goodbye.
    let (_, outputs) = open_video_with_resolutions(&[77, 0]);
    assert!(
        matches!(
            close_causes(&outputs).as_slice(),
            [CloseCause::VideoSizesUnknown { resolutions }] if *resolutions == [77, 0]
        ),
        "{outputs:?}"
    );
    assert!(sent_messages(&outputs).into_iter().any(is_shutdown_request));
}

const CH_DRIVER_DISPLAY: u8 = 40;
const CH_NAVIGATION: u8 = 41;

/// A head unit with a driver display and a navigation channel.
fn discovery_with_driver_display() -> wifi::ServiceDiscoveryResponse {
    let mut discovery = realistic_service_discovery_response();
    let mut display = discovery
        .channels
        .iter()
        .find(|channel| channel.channel_id == u32::from(CH_VIDEO))
        .expect("a video channel")
        .clone();
    display.channel_id = u32::from(CH_DRIVER_DISPLAY);
    display.av_channel.as_mut().expect("av").display_type = Some(1);
    discovery.channels.push(display);
    discovery.channels.push(wifi::ChannelDescriptor {
        channel_id: u32::from(CH_NAVIGATION),
        navigation_channel: Some(wifi::NavigationChannel {
            minimum_interval_ms: 1000,
            ..Default::default()
        }),
        ..Default::default()
    });
    discovery
}

fn driver_display_session() -> Session {
    let config = SessionConfig {
        driver_display: true,
        ..test_config()
    };
    Session::new(config, test_backend(), new_shared_tls())
}

/// Lets the head unit open every channel that was asked for in `outputs`,
/// except `except`.
fn open_requested(
    session: &mut Session,
    now: Instant,
    outputs: &[SessionOutput],
    except: Option<u8>,
) {
    let requested: BTreeSet<u8> = sent_messages(outputs)
        .iter()
        .map(|msg| msg.channel)
        .filter(|&channel| channel != CONTROL_CHANNEL_ID && Some(channel) != except)
        .collect();
    for channel in requested {
        open_channel(session, now, channel);
    }
}

fn av_msg(channel: u8, msg: &AvMessage) -> SessionInput {
    SessionInput::Message(Message {
        channel,
        flags: MessageFlags::new(false, true),
        payload: av::encode(msg),
    })
}

fn setup_response(status: wifi::av_channel_setup_status::Enum, max_unacked: u32) -> AvMessage {
    AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
        media_status: status as i32,
        max_unacked,
        configs: vec![0],
    })
}

fn driver_display_events(outputs: &[SessionOutput]) -> Vec<&DriverDisplayEvent> {
    events_only(outputs)
        .into_iter()
        .filter_map(|event| match event {
            SessionEvent::DriverDisplay(event) => Some(event),
            _ => None,
        })
        .collect()
}

fn driver_frame() -> SessionInput {
    SessionInput::DriverDisplayFrame {
        data: Bytes::from_static(&[0, 0, 0, 1, 0x65]),
        timestamp_us: 1,
        codec_config: false,
    }
}

/// `Ready`, with both screens showing rustauto. The head unit acknowledges
/// frames, and takes one at a time on the main screen and two on the other.
fn drive_unit_to_both_screens(session: &mut Session, now: Instant, version: (u16, u16)) {
    let discovery = discovery_with_driver_display();
    let outputs = drive_unit_through_discovery_at(session, now, discovery, version);
    open_requested(session, now, &outputs, None);
    assert_eq!(session.state(), SessionState::Ready);
    let ok = wifi::av_channel_setup_status::Enum::Ok;
    let focus = AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
        focus_mode: 1,
        unrequested: false,
    });
    for (channel, window) in [(CH_VIDEO, 1), (CH_DRIVER_DISPLAY, 2)] {
        session
            .handle(av_msg(channel, &setup_response(ok, window)), now)
            .expect("setup");
        session.handle(av_msg(channel, &focus), now).expect("focus");
    }
}

#[test]
fn unit_the_driver_display_streams_beside_the_main_screen() {
    let now = Instant::now();
    let mut session = driver_display_session();
    drive_unit_to_both_screens(&mut session, now, (1, 7));
    assert_eq!(session.max_video_in_flight(), 3);

    // Its frames go to its own channel and use up its own window.
    for _ in 0..2 {
        let outputs = session.handle(driver_frame(), now).expect("frame");
        let sent = sent_messages(&outputs);
        assert_eq!(sent.len(), 1);
        assert_eq!(sent[0].channel, CH_DRIVER_DISPLAY);
    }
    let outputs = session.handle(driver_frame(), now).expect("not an error");
    assert!(sent_messages(&outputs).is_empty());
    assert!(matches!(
        driver_display_events(&outputs)[..],
        [DriverDisplayEvent::FrameRejected { .. }]
    ));
    let outputs = session.handle(video_frame(1, false), now).expect("frame");
    assert_eq!(sent_video(&outputs).len(), 1, "the main screen has room");

    // The car taking it back stops only that one.
    let native = AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
        focus_mode: 2,
        unrequested: true,
    });
    let outputs = session
        .handle(av_msg(CH_DRIVER_DISPLAY, &native), now)
        .expect("focus lost");
    let events = events_only(&outputs);
    assert!(!events.is_empty());
    assert!(
        events
            .iter()
            .all(|event| matches!(event, SessionEvent::DriverDisplay(_)))
    );
    assert_eq!(
        session.video().map(|video| video.state()),
        Some(aap_core::video::VideoState::Focused)
    );

    // Both streams stop before the goodbye.
    let mut session = driver_display_session();
    drive_unit_to_both_screens(&mut session, now, (1, 7));
    let outputs = session.handle(SessionInput::Shutdown, now).expect("quit");
    let sent = sent_messages(&outputs);
    let channels: Vec<u8> = sent.iter().map(|msg| msg.channel).collect();
    assert_eq!(channels, [CH_VIDEO, CH_DRIVER_DISPLAY, CONTROL_CHANNEL_ID]);
}

#[test]
fn unit_each_screen_recovers_without_the_other() {
    use aap_core::video::{RESTART_GAP, VideoState};

    let now = Instant::now();
    let mut session = driver_display_session();
    drive_unit_to_both_screens(&mut session, now, (1, 7));
    let main_state = |session: &Session| session.video().map(|video| video.state());

    // The driver display: STOP, then START after the gap. It isn't reported
    // as paused, which would mean that the car shows something else there.
    let outputs = session
        .handle(SessionInput::RecoverDriverDisplay, now)
        .expect("recover");
    let sent = sent_messages(&outputs);
    assert_eq!(sent.len(), 1, "{outputs:?}");
    assert_eq!(sent[0].channel, CH_DRIVER_DISPLAY);
    assert!(matches!(
        driver_display_events(&outputs)[..],
        [DriverDisplayEvent::Window { available: 0 }]
    ));
    assert_eq!(main_state(&session), Some(VideoState::Focused));
    let now = now + RESTART_GAP;
    let outputs = session.handle(SessionInput::Tick, now).expect("tick");
    assert!(matches!(
        driver_display_events(&outputs)[..],
        [
            DriverDisplayEvent::Started { .. },
            DriverDisplayEvent::KeyframeNeeded,
            DriverDisplayEvent::Window { available: 2 }
        ]
    ));

    // The main screen: the same, without a request for the screen.
    let outputs = session
        .handle(SessionInput::RecoverVideo, now)
        .expect("recover");
    assert!(matches!(
        sent_video(&outputs)[..],
        [AvMessage::StopIndication(_)]
    ));
    assert!(driver_display_events(&outputs).is_empty());
    let now = now + RESTART_GAP;
    let outputs = session.handle(SessionInput::Tick, now).expect("tick");
    assert!(matches!(
        sent_video(&outputs)[..],
        [AvMessage::StartIndication(_)]
    ));

    // While the car shows its own screens, it does nothing.
    let native = AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
        focus_mode: 2,
        unrequested: true,
    });
    for (channel, recover) in [
        (CH_VIDEO, SessionInput::RecoverVideo),
        (CH_DRIVER_DISPLAY, SessionInput::RecoverDriverDisplay),
    ] {
        session
            .handle(av_msg(channel, &native), now)
            .expect("focus lost");
        let outputs = session.handle(recover, now).expect("ignored");
        assert!(outputs.is_empty(), "{outputs:?}");
    }
}

#[test]
fn unit_a_refused_driver_display_never_ends_the_session() {
    let now = Instant::now();
    let unavailable = |outputs: &[SessionOutput]| {
        assert!(close_causes(outputs).is_empty());
        assert!(sent_messages(outputs).is_empty());
        matches!(
            driver_display_events(outputs)[..],
            [DriverDisplayEvent::Unavailable { .. }]
        )
    };

    // The head unit refuses to open the channel.
    let mut session = driver_display_session();
    let outputs = drive_unit_through_discovery(&mut session, now, discovery_with_driver_display());
    open_requested(&mut session, now, &outputs, Some(CH_DRIVER_DISPLAY));
    let refusal = ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse {
        status: wifi::status::Enum::Fail as i32,
    });
    let outputs = session
        .handle(
            SessionInput::Message(incoming_msg(CH_DRIVER_DISPLAY, true, true, &refusal)),
            now,
        )
        .expect("refusal");
    assert!(unavailable(&outputs));
    assert_eq!(session.state(), SessionState::Ready);

    // It never answers.
    let mut session = driver_display_session();
    let outputs = drive_unit_through_discovery(&mut session, now, discovery_with_driver_display());
    open_requested(&mut session, now, &outputs, Some(CH_DRIVER_DISPLAY));
    let outputs = session
        .handle(SessionInput::Tick, now + Duration::from_secs(4))
        .expect("tick");
    assert!(unavailable(&outputs));
    assert_eq!(session.state(), SessionState::Ready);

    // It refuses the setup.
    let mut session = driver_display_session();
    let outputs = drive_unit_through_discovery(&mut session, now, discovery_with_driver_display());
    open_requested(&mut session, now, &outputs, None);
    let fail = setup_response(wifi::av_channel_setup_status::Enum::Fail, 1);
    let outputs = session
        .handle(av_msg(CH_DRIVER_DISPLAY, &fail), now)
        .expect("setup refused");
    assert!(unavailable(&outputs));
    assert_eq!(session.state(), SessionState::Ready);
    let outputs = session.handle(driver_frame(), now).expect("late frame");
    assert!(sent_messages(&outputs).is_empty());

    // It has none.
    let mut session = driver_display_session();
    let outputs =
        drive_unit_through_discovery(&mut session, now, realistic_service_discovery_response());
    assert!(matches!(
        driver_display_events(&outputs)[..],
        [DriverDisplayEvent::Unavailable { .. }]
    ));
    open_requested(&mut session, now, &outputs, None);
    assert_eq!(session.state(), SessionState::Ready);
}

#[test]
fn unit_written_frames_free_the_window_of_the_screen_they_went_to() {
    let now = Instant::now();
    let mut session = driver_display_session();
    // From this version on, head units don't acknowledge frames.
    drive_unit_to_both_screens(&mut session, now, (6, 1));

    session.handle(driver_frame(), now).expect("frame");
    let window = |outputs: &[SessionOutput]| match driver_display_events(outputs)[..] {
        [DriverDisplayEvent::Window { available }] => Some(*available),
        _ => None,
    };
    let main = SessionInput::VideoWritten { channel: CH_VIDEO };
    assert_eq!(window(&session.handle(main, now).expect("written")), None);
    let driver = SessionInput::VideoWritten {
        channel: CH_DRIVER_DISPLAY,
    };
    assert_eq!(
        window(&session.handle(driver, now).expect("written")),
        Some(2)
    );
}

/// A ready session with a driver display and an open navigation channel.
fn session_with_navigation(now: Instant, version: (u16, u16)) -> Session {
    let mut session = driver_display_session();
    let discovery = discovery_with_driver_display();
    let outputs = drive_unit_through_discovery_at(&mut session, now, discovery, version);
    open_requested(&mut session, now, &outputs, Some(CH_NAVIGATION));
    open_channel(&mut session, now, CH_NAVIGATION);
    session
}

fn turn_in(meters: u32, maneuver: u32) -> (Turn, TurnDistance) {
    let turn = Turn {
        maneuver,
        ..Turn::default()
    };
    let distance = TurnDistance {
        distance: Distance {
            meters,
            display_value: meters.to_string(),
            display_unit: 1,
        },
        seconds: None,
    };
    (turn, distance)
}

/// What `input` has the session send on the navigation channel.
fn navigation_sent(session: &mut Session, input: SessionInput, now: Instant) -> Vec<Bytes> {
    let outputs = session.handle(input, now).expect("navigation");
    sent_messages(&outputs)
        .iter()
        .filter(|msg| msg.channel == CH_NAVIGATION)
        .map(|msg| msg.payload.clone())
        .collect()
}

#[test]
fn unit_turns_are_repeated_with_a_route_and_no_faster_than_asked() {
    let now = Instant::now();
    let mut session = session_with_navigation(now, (1, 7));
    let mut send =
        |input, ms| navigation_sent(&mut session, input, now + Duration::from_millis(ms));
    let far = turn_in(300, 7);
    let near = turn_in(200, 7);
    let next = turn_in(900, 8);
    let park = Arrival {
        place: "Park".to_owned(),
        ..Arrival::default()
    };
    let both = |(turn, distance): &(Turn, TurnDistance), arrival| {
        [
            navigation::turn(Some(turn), arrival),
            navigation::turn_distance(turn, distance, arrival),
        ]
    };

    // Without a route it's kept.
    assert!(send(SessionInput::Turn(Some(Box::new(far.clone()))), 0).is_empty());
    send(SessionInput::Navigation(NavigationClaim::Route), 0);
    assert_eq!(send(SessionInput::Tick, 0), both(&far, None));
    // Too soon, then on the first tick after the car's interval.
    assert!(send(SessionInput::Turn(Some(Box::new(near.clone()))), 400).is_empty());
    assert!(send(SessionInput::Tick, 999).is_empty());
    assert_eq!(send(SessionInput::Tick, 1000), both(&near, None));
    // Unchanged data is sent again, now with the route's end.
    assert!(send(SessionInput::Arrival(Some(park.clone())), 1500).is_empty());
    assert_eq!(send(SessionInput::Tick, 2000), both(&near, Some(&park)));
    assert_eq!(
        send(SessionInput::Turn(Some(Box::new(next.clone()))), 3000),
        both(&next, Some(&park))
    );
    // That there's no turn is said once.
    send(SessionInput::Arrival(None), 3500);
    assert_eq!(
        send(SessionInput::Turn(None), 4000),
        [navigation::turn(None, None)]
    );
    assert!(send(SessionInput::Tick, 5000).is_empty());
}

#[test]
fn unit_a_turn_ends_with_its_route() {
    let now = Instant::now();
    let mut session = session_with_navigation(now, (1, 7));
    let mut send = |input| navigation_sent(&mut session, input, now);
    let turn = turn_in(300, 7);

    send(SessionInput::Navigation(NavigationClaim::Route));
    assert_eq!(
        send(SessionInput::Turn(Some(Box::new(turn.clone())))).len(),
        2
    );
    assert_eq!(
        send(SessionInput::Navigation(NavigationClaim::Focus)),
        [navigation::status(false)]
    );
    // A new route doesn't bring the old turn back, and its own goes at once.
    assert_eq!(
        send(SessionInput::Navigation(NavigationClaim::Route)),
        [navigation::status(true)]
    );
    assert!(send(SessionInput::Tick).is_empty());
    assert_eq!(send(SessionInput::Turn(Some(Box::new(turn)))).len(), 2);
}

#[test]
fn unit_an_older_head_unit_gets_no_turns() {
    let now = Instant::now();
    let mut session = session_with_navigation(now, (1, 5));
    let route = SessionInput::Navigation(NavigationClaim::Route);
    assert_eq!(
        navigation_sent(&mut session, route, now),
        [navigation::status(true)]
    );
    let turn = SessionInput::Turn(Some(Box::new(turn_in(300, 7))));
    assert!(navigation_sent(&mut session, turn, now).is_empty());
}

#[test]
fn unit_navigation_is_claimed_once_ready_and_given_back() {
    let now = Instant::now();
    let mut session = driver_display_session();
    let claim = |session: &mut Session, claim| {
        let outputs = session
            .handle(SessionInput::Navigation(claim), now)
            .expect("claim");
        sent_messages(&outputs)
            .iter()
            .map(|msg| (msg.channel, msg.payload.clone()))
            .collect::<Vec<_>>()
    };
    let phone = navigation::focus_request(navigation::NavigationFocus::Phone);
    let car = navigation::focus_request(navigation::NavigationFocus::Car);

    // Kept until the head unit can take it.
    assert_eq!(claim(&mut session, NavigationClaim::Focus), []);
    let outputs = drive_unit_through_discovery(&mut session, now, discovery_with_driver_display());
    open_requested(&mut session, now, &outputs, Some(CH_NAVIGATION));
    let outputs = open_channel(&mut session, now, CH_NAVIGATION);
    let sent = sent_messages(&outputs);
    assert_eq!(sent.len(), 1);
    assert_eq!(sent[0].payload, phone);

    assert_eq!(claim(&mut session, NavigationClaim::Focus), []);
    assert_eq!(
        claim(&mut session, NavigationClaim::Route),
        [(CH_NAVIGATION, navigation::status(true))]
    );
    // The car's answer is only logged.
    let answer = Message {
        channel: CONTROL_CHANNEL_ID,
        flags: MessageFlags::new(false, true),
        payload: Bytes::from_static(&[0x00, 0x0e, 0x08, 0x02]),
    };
    let outputs = session
        .handle(SessionInput::Message(answer), now)
        .expect("answer");
    assert!(outputs.is_empty());
    assert_eq!(
        claim(&mut session, NavigationClaim::None),
        [
            (CH_NAVIGATION, navigation::status(false)),
            (CONTROL_CHANNEL_ID, car)
        ]
    );
}
