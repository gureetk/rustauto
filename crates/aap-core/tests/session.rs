//! Unit and integration tests for `aap_core::session` and `aap_core::runner`.
//!
//! - Sans-I/O unit tests drive [`Session`] directly with hand-built messages
//!   and a fake clock (`Instant` plus offsets) across every state transition
//!   and failure path.
//! - End-to-end integration tests drive a scripted fake head unit over a real
//!   `UnixStream` pair using [`Transport`] and [`run_session`].

mod common;

use std::collections::BTreeSet;
use std::io::{self, Read, Write};
#[cfg(unix)]
use std::os::unix::net::UnixStream;
use std::sync::{Arc, mpsc};
use std::thread;
use std::time::{Duration, Instant};

use aap_proto::wifi;
use bytes::Bytes;
use rustls::CertificateError;

use aap_core::control::{self, CONTROL_CHANNEL_ID, ControlMessage, VersionStatus, msg_id};
use aap_core::error::{Error, SessionError, TlsError};
use aap_core::framing::{self, Frame, FrameDecoder, Message, MessageFlags, Reassembler};
use aap_core::runner::run_session;
use aap_core::session::{
    AudioStreamType, ChannelState, ChannelType, CloseCause, HeadUnitInfo, Session, SessionConfig,
    SessionEvent, SessionInput, SessionOutput, SessionState, VideoFps, VideoResolution,
};
use aap_core::tls::TlsBackend;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_core::transport::{Transport, TransportConfig, new_shared_tls};
use aap_core::writer::{OutgoingMessage, Priority};

use common::{
    ECDSA_V1_CERT, ECDSA_V1_KEY, RSA_V1_CERT, RSA_V1_KEY, TestV1CertVerifier, client_decrypt,
    client_encrypt, client_feed, client_take_outgoing, make_tls12_client, parse_first_cert_der,
};

const TEST_TIMEOUT: Duration = Duration::from_secs(5);

const CH_SENSOR: u8 = 1;
const CH_AUDIO: u8 = 2;
const CH_VIDEO: u8 = 3;
const CH_INPUT: u8 = 4;
const CH_VENDOR: u8 = 5;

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
        ping_interval: Duration::from_secs(5),
        ping_timeout: Duration::from_secs(2),
        shutdown_timeout: Duration::from_secs(3),
    }
}

fn realistic_service_discovery_response() -> wifi::ServiceDiscoveryResponse {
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
                        },
                        wifi::VideoConfig {
                            video_resolution: wifi::video_resolution::Enum::_1080p as i32,
                            video_fps: wifi::video_fps::Enum::_60 as i32,
                            margin_width: 0,
                            margin_height: 0,
                            dpi: 240,
                            additional_depth: None,
                        },
                    ],
                    available_while_in_call: Some(true),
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
                    supported_keycodes: vec![1, 3, 4],
                    touch_screen_config: Some(wifi::TouchConfig {
                        width: 1280,
                        height: 720,
                    }),
                    touch_pad_config: None,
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
    assert_eq!(session.state(), SessionState::AwaitingVersion);

    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::VersionRequest { major: 1, minor: 7 },
            )),
            now,
        )
        .expect("version request");
    assert_eq!(session.state(), SessionState::TlsHandshake);
    assert_eq!(session.negotiated_version(), Some((1, 7)));

    let sends = sent_messages(&out);
    assert_eq!(sends.len(), 1);
    let ver_resp = sends.first().expect("version response");
    assert_eq!(ver_resp.channel, CONTROL_CHANNEL_ID);
    assert_eq!(ver_resp.priority, Priority::Control);
    assert!(!ver_resp.flags.encrypted);
    assert_eq!(
        control::decode(&ver_resp.payload).expect("decode version response"),
        ControlMessage::VersionResponse {
            major: 1,
            minor: 7,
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
fn unit_negative_version_mismatch() {
    let t0 = Instant::now();
    let mut session = Session::new(test_config(), test_backend(), new_shared_tls());

    let out = session
        .handle(
            SessionInput::Message(incoming_msg(
                CONTROL_CHANNEL_ID,
                false,
                false,
                &ControlMessage::VersionRequest { major: 2, minor: 1 },
            )),
            t0,
        )
        .expect("version mismatch produces reply + close");

    assert_eq!(session.state(), SessionState::Closed);
    let sends = sent_messages(&out);
    assert_eq!(sends.len(), 1);
    assert_eq!(
        control::decode(&sends.first().expect("ver resp").payload).expect("decode"),
        ControlMessage::VersionResponse {
            major: 1,
            minor: 0,
            status: VersionStatus::Mismatch,
        }
    );
    assert!(matches!(
        close_causes(&out).as_slice(),
        [CloseCause::VersionMismatch { major: 2, minor: 1 }]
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
struct FakeHeadUnit {
    stream: UnixStream,
    decoder: FrameDecoder,
    reassembler: Reassembler,
    tls: rustls::ClientConnection,
}

#[cfg(unix)]
impl FakeHeadUnit {
    fn new(stream: UnixStream, tls: rustls::ClientConnection) -> Self {
        stream
            .set_read_timeout(Some(TEST_TIMEOUT))
            .expect("set HU read timeout");
        stream
            .set_write_timeout(Some(TEST_TIMEOUT))
            .expect("set HU write timeout");
        Self {
            stream,
            decoder: FrameDecoder::new(),
            reassembler: Reassembler::default(),
            tls,
        }
    }

    fn send_raw(&mut self, channel: u8, flags: MessageFlags, payload: Bytes) {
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

    fn send_control(&mut self, channel: u8, control: bool, encrypted: bool, msg: &ControlMessage) {
        self.send_raw(
            channel,
            MessageFlags::new(control, encrypted),
            control::encode(msg),
        );
    }

    fn recv_message(&mut self) -> Message {
        let mut buf = [0u8; 16_384];
        loop {
            while let Some(frame) = self.decoder.next_frame().expect("HU decode frame") {
                let frame = if frame.encrypted {
                    let pt =
                        client_decrypt(&mut self.tls, &frame.payload).expect("HU client_decrypt");
                    Frame {
                        payload: Bytes::from(pt),
                        ..frame
                    }
                } else {
                    frame
                };
                if let Some(msg) = self.reassembler.push(frame).expect("HU reassemble") {
                    return msg;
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

    fn recv_control(&mut self) -> (Message, ControlMessage) {
        let msg = self.recv_message();
        let decoded = control::decode(&msg.payload).expect("HU decode control message");
        (msg, decoded)
    }

    fn perform_version_and_tls(&mut self, major: u16, minor: u16) {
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
                major: 1,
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

    fn perform_auth_and_discovery(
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

#[cfg(unix)]
fn spawn_runner_pair(
    cfg: SessionConfig,
    verifier: TestV1CertVerifier,
    sni: &str,
) -> (
    FakeHeadUnit,
    mpsc::Receiver<SessionEvent>,
    thread::JoinHandle<CloseCause>,
) {
    let (transport_stream, peer_stream) = UnixStream::pair().expect("UnixStream::pair");
    let transport_reader = transport_stream
        .try_clone()
        .expect("clone transport stream");
    let tls = new_shared_tls();
    let (handle, transport_rx) = Transport::spawn(
        transport_reader,
        transport_stream,
        Arc::clone(&tls),
        TransportConfig::default(),
    )
    .expect("spawn transport");

    let session = Session::new(cfg, test_backend(), tls);
    let (app_tx, app_rx) = mpsc::channel();
    let runner_thread = thread::spawn(move || run_session(handle, transport_rx, session, app_tx));

    let client = make_tls12_client(verifier, sni);
    let hu = FakeHeadUnit::new(peer_stream, client);
    (hu, app_rx, runner_thread)
}

#[cfg(unix)]
fn recv_app_event(rx: &mpsc::Receiver<SessionEvent>) -> SessionEvent {
    rx.recv_timeout(TEST_TIMEOUT)
        .expect("timed out waiting for SessionEvent")
}

#[cfg(unix)]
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
    let mut cfg = test_config();
    cfg.ping_interval = Duration::from_millis(120);
    cfg.ping_timeout = Duration::from_secs(2);

    let (mut hu, app_rx, runner) = spawn_runner_pair(
        cfg.clone(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "headunit.e2e.test",
    );

    hu.perform_version_and_tls(1, 7);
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
fn integration_negative_version_mismatch() {
    let (mut hu, app_rx, runner) = spawn_runner_pair(
        test_config(),
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "version-mismatch.test",
    );

    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::VersionRequest { major: 2, minor: 0 },
    );
    let (msg, decoded) = hu.recv_control();
    assert_eq!(msg.channel, CONTROL_CHANNEL_ID);
    assert!(!msg.flags.encrypted);
    assert_eq!(
        decoded,
        ControlMessage::VersionResponse {
            major: 1,
            minor: 0,
            status: VersionStatus::Mismatch,
        }
    );

    drop(hu);

    let (_, cause) = wait_for_closed_event(&app_rx);
    assert!(matches!(
        cause,
        CloseCause::VersionMismatch { major: 2, minor: 0 }
    ));

    let returned = runner.join().expect("runner joined");
    assert!(matches!(
        returned,
        CloseCause::VersionMismatch { major: 2, minor: 0 }
    ));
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

    // Unopened channel (vendor channel 5) -> UnexpectedMessage.
    let err = session2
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
        .expect_err("unrequested channel must error");
    assert!(matches!(
        err,
        SessionError::UnexpectedMessage {
            state: SessionState::OpeningChannels,
            id: msg_id::CHANNEL_OPEN_RESPONSE,
        }
    ));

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
        .expect_err("duplicate channel open response must error");
    assert!(matches!(
        dup,
        SessionError::UnexpectedMessage {
            state: SessionState::OpeningChannels,
            id: msg_id::CHANNEL_OPEN_RESPONSE,
        }
    ));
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
