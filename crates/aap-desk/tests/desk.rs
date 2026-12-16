//! Integration tests for `aap-desk` (`rustauto-desk`) against the shared
//! scripted `FakeHeadUnit` over localhost TCP port 0.

#[path = "../../aap-core/tests/common/mod.rs"]
mod common;

use std::collections::BTreeSet;
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, mpsc};
use std::thread;
use std::time::{Duration, Instant};

use aap_core::control::{CONTROL_CHANNEL_ID, ControlMessage};
use aap_core::session::CloseCause;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_desk::{DeskConfig, log_loaded_identity, run_desk_listener};
use aap_proto::wifi;
use bytes::Bytes;
use rustls::CertificateError;

use common::{
    CH_AUDIO, CH_INPUT, CH_SENSOR, CH_VIDEO, ECDSA_V1_CERT, ECDSA_V1_KEY, EXPIRED_V1_CERT,
    EXPIRED_V1_KEY, FakeHeadUnit, RSA_V1_CERT, RSA_V1_KEY, TEST_TIMEOUT, TestV1CertVerifier,
    client_feed, client_take_outgoing, make_tls12_client, parse_first_cert_der,
    realistic_service_discovery_response,
};

fn base_desk_config() -> DeskConfig {
    DeskConfig {
        device_name: "rustauto-desk-test".to_owned(),
        device_brand: "rustauto".to_owned(),
        verbose: true,
        once: false,
        max_sessions: None,
        ping_interval: Duration::from_secs(5),
        ping_timeout: Duration::from_secs(2),
        shutdown_timeout: Duration::from_millis(300),
    }
}

fn two_identity_backend() -> Arc<RustlsBackend> {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned())
        .expect("import RSA fixture");
    let ecdsa = PhoneIdentity::from_pem(ECDSA_V1_CERT, ECDSA_V1_KEY, "ecdsa-v1".to_owned())
        .expect("import ECDSA fixture");
    Arc::new(RustlsBackend::new(vec![rsa, ecdsa]).expect("build RustlsBackend"))
}

#[test]
fn desk_session_reaches_ready_and_summary_contains_head_unit_and_channels() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind localhost port 0");
    let addr = listener.local_addr().expect("listener addr");

    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned())
        .expect("import RSA fixture");
    let backend = Arc::new(RustlsBackend::new(vec![rsa]).expect("backend"));

    let mut cfg = base_desk_config();
    cfg.once = true;
    cfg.ping_interval = Duration::from_millis(120);

    let stop = Arc::new(AtomicBool::new(false));
    let stop_for_server = Arc::clone(&stop);
    let (done_tx, done_rx) = mpsc::channel();

    let server_cfg = cfg.clone();
    let server_thread = thread::spawn(move || {
        let res = run_desk_listener(listener, backend, server_cfg, &stop_for_server);
        let _ = done_tx.send(res);
    });

    let stream = TcpStream::connect(addr).expect("connect to desk listener");
    let client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "dhu.local.test",
    );
    let mut hu = FakeHeadUnit::from_tcp(stream, client);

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

    // Exchange bidirectional pings so both HU ping timestamps and our RTT are recorded.
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 777_777 }),
    );
    let mut got_hu_pong = false;
    let mut answered_phone_ping = false;
    while !got_hu_pong || !answered_phone_ping {
        let (_, decoded) = hu.recv_control();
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
            other => panic!("unexpected message while Ready: {other:?}"),
        }
    }

    // Clean HU-initiated shutdown.
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
            reason: wifi::shutdown_reason::Enum::Quit as i32,
        }),
    );
    loop {
        let (_, decoded) = hu.recv_control();
        match decoded {
            ControlMessage::ShutdownResponse(_) => break,
            ControlMessage::PingRequest(_) => {}
            other => panic!("expected SHUTDOWN_RESPONSE, got {other:?}"),
        }
    }
    drop(hu);

    let summaries = done_rx
        .recv_timeout(TEST_TIMEOUT)
        .expect("desk server timed out")
        .expect("desk server returned error");
    server_thread.join().expect("server thread joined");

    assert_eq!(summaries.len(), 1);
    let summary = summaries.first().expect("one summary");
    assert!(summary.reached_ready);
    assert_eq!(summary.identity_index, 0);
    assert_eq!(summary.version_request, Some((1, 7)));
    assert_eq!(summary.auth_complete_status, Some(0));
    assert!(summary.hu_ping_timestamps.contains(&777_777));
    assert!(!summary.our_ping_rtts.is_empty());
    assert!(matches!(
        summary.close_cause,
        CloseCause::PeerShutdown { reason: 1 }
    ));

    let rendered = summary.render();
    assert!(rendered.contains("SESSION SUMMARY"), "{rendered}");
    assert!(rendered.contains("Desk Head Unit"), "{rendered}");
    assert!(rendered.contains("ch 1: Sensor"), "{rendered}");
    assert!(rendered.contains("ch 2: Audio(Media)"), "{rendered}");
    assert!(rendered.contains("ch 3: Video"), "{rendered}");
    assert!(rendered.contains("ch 4: Input"), "{rendered}");
    assert!(
        rendered.contains("ch 5: VendorExtension(\"com.example.oem\")"),
        "{rendered}"
    );
    assert!(rendered.contains("raw=2"), "{rendered}");
    assert!(rendered.contains("raw=3"), "{rendered}");
    assert!(rendered.contains("margins=256x120"), "{rendered}");
    assert!(rendered.contains("dpi=160"), "{rendered}");
    assert!(rendered.contains("dhu.local.test"), "{rendered}");
    assert!(rendered.contains("777777"), "{rendered}");
}

#[test]
fn desk_rotates_to_identity_1_after_tls_alert_on_first_connection() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind localhost port 0");
    let addr = listener.local_addr().expect("listener addr");

    let backend = two_identity_backend();
    let mut cfg = base_desk_config();
    cfg.max_sessions = Some(2);

    let stop = Arc::new(AtomicBool::new(false));
    let stop_for_server = Arc::clone(&stop);
    let (done_tx, done_rx) = mpsc::channel();

    let server_cfg = cfg.clone();
    let server_thread = thread::spawn(move || {
        let res = run_desk_listener(listener, backend, server_cfg, &stop_for_server);
        let _ = done_tx.send(res);
    });

    // Connection 1: reject server certificate (identity 0) with TLS UnknownCA alert.
    {
        let stream = TcpStream::connect(addr).expect("connect attempt 1");
        let client = make_tls12_client(
            TestV1CertVerifier::rejecting(CertificateError::UnknownIssuer),
            "rotate-alert-1.test",
        );
        let mut hu = FakeHeadUnit::from_tcp(stream, client);

        hu.send_control(
            CONTROL_CHANNEL_ID,
            false,
            false,
            &ControlMessage::VersionRequest { major: 1, minor: 7 },
        );
        let (_, ver_resp) = hu.recv_control();
        assert!(matches!(ver_resp, ControlMessage::VersionResponse { .. }));

        let ch = client_take_outgoing(&mut hu.tls);
        hu.send_control(
            CONTROL_CHANNEL_ID,
            false,
            false,
            &ControlMessage::SslHandshake(Bytes::from(ch)),
        );
        let (_, server_flight_msg) = hu.recv_control();
        let ControlMessage::SslHandshake(server_flight) = server_flight_msg else {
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
        drop(hu);
    }

    // Connection 2: ONLY accepts identity 1 (ECDSA_V1_CERT); rejects RSA if rotation failed.
    {
        let stream = TcpStream::connect(addr).expect("connect attempt 2");
        let client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(ECDSA_V1_CERT)),
            "rotate-alert-2.test",
        );
        let mut hu = FakeHeadUnit::from_tcp(stream, client);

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
    }

    let summaries = done_rx
        .recv_timeout(TEST_TIMEOUT)
        .expect("desk server timed out")
        .expect("desk server returned error");
    server_thread.join().expect("server thread joined");

    assert_eq!(summaries.len(), 2);

    let first = summaries.first().expect("first session");
    assert_eq!(first.identity_index, 0);
    assert!(!first.reached_ready);
    assert!(matches!(
        first.close_cause,
        CloseCause::TlsAlert {
            identity_index: 0,
            ref description,
        } if description == "UnknownCA"
    ));
    assert_eq!(
        first
            .client_hello
            .as_ref()
            .and_then(|c| c.server_name.as_deref()),
        Some("rotate-alert-1.test")
    );

    let second = summaries.get(1).expect("second session");
    assert_eq!(second.identity_index, 1);
    assert!(second.reached_ready);
    let rendered = second.render();
    assert!(rendered.contains("Desk Head Unit"), "{rendered}");
    assert!(rendered.contains("ch 3: Video"), "{rendered}");
}

#[test]
fn desk_auth_complete_minus_three_prints_cert_rejected_and_rotates_identity() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind localhost port 0");
    let addr = listener.local_addr().expect("listener addr");

    let backend = two_identity_backend();
    let mut cfg = base_desk_config();
    cfg.max_sessions = Some(2);

    let stop = Arc::new(AtomicBool::new(false));
    let stop_for_server = Arc::clone(&stop);
    let (done_tx, done_rx) = mpsc::channel();

    let server_cfg = cfg.clone();
    let server_thread = thread::spawn(move || {
        let res = run_desk_listener(listener, backend, server_cfg, &stop_for_server);
        let _ = done_tx.send(res);
    });

    // Connection 1: completes TLS with identity 0, then sends AUTH_COMPLETE(status = -3).
    {
        let stream = TcpStream::connect(addr).expect("connect attempt 1");
        let client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
            "auth-minus-3.test",
        );
        let mut hu = FakeHeadUnit::from_tcp(stream, client);
        hu.perform_version_and_tls(1, 7);
        hu.send_control(
            CONTROL_CHANNEL_ID,
            false,
            true,
            &ControlMessage::AuthComplete(wifi::AuthCompleteIndication { status: -3 }),
        );
        drop(hu);
    }

    // Connection 2: expects identity 1 (ECDSA) and completes to Ready.
    {
        let stream = TcpStream::connect(addr).expect("connect attempt 2");
        let client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(ECDSA_V1_CERT)),
            "auth-retry-ok.test",
        );
        let mut hu = FakeHeadUnit::from_tcp(stream, client);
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
    }

    let summaries = done_rx
        .recv_timeout(TEST_TIMEOUT)
        .expect("desk server timed out")
        .expect("desk server returned error");
    server_thread.join().expect("server thread joined");

    assert_eq!(summaries.len(), 2);
    let first = summaries.first().expect("first session");
    assert_eq!(first.identity_index, 0);
    assert_eq!(first.auth_complete_status, Some(-3));
    assert!(matches!(
        first.close_cause,
        CloseCause::AuthFailed { status: -3 }
    ));
    let first_rendered = first.render();
    assert!(
        first_rendered.contains("head unit rejected this certificate (status -3)"),
        "{first_rendered}"
    );

    let second = summaries.get(1).expect("second session");
    assert_eq!(second.identity_index, 1);
    assert!(second.reached_ready);
}

#[test]
fn desk_stop_flag_triggers_local_shutdown_within_3s_when_peer_stays_open() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind localhost port 0");
    let addr = listener.local_addr().expect("listener addr");

    let backend = two_identity_backend();
    let cfg = base_desk_config();

    let stop = Arc::new(AtomicBool::new(false));
    let stop_for_server = Arc::clone(&stop);
    let (done_tx, done_rx) = mpsc::channel();

    let server_cfg = cfg.clone();
    let server_thread = thread::spawn(move || {
        let res = run_desk_listener(listener, backend, server_cfg, &stop_for_server);
        let _ = done_tx.send(res);
    });

    let stream = TcpStream::connect(addr).expect("connect to desk listener");
    let client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "ctrl-c-test.local",
    );
    let mut hu = FakeHeadUnit::from_tcp(stream, client);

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

    // Confirm the session has reached Ready via one ping round-trip.
    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::PingRequest(wifi::PingRequest { timestamp: 12_345 }),
    );
    let (_, pong) = hu.recv_control();
    assert!(matches!(
        pong,
        ControlMessage::PingResponse(wifi::PingResponse { timestamp: 12_345 })
    ));

    // Simulate Ctrl+C while the fake peer keeps its TCP socket open and never replies.
    let start = Instant::now();
    stop.store(true, Ordering::Release);

    let summaries = done_rx
        .recv_timeout(Duration::from_secs(3))
        .expect("desk server must exit within 3 seconds after stop signal")
        .expect("desk server returned error");
    assert!(
        start.elapsed() < Duration::from_secs(3),
        "desk shutdown took too long: {:?}",
        start.elapsed()
    );

    server_thread.join().expect("server thread joined");
    assert_eq!(summaries.len(), 1);
    let summary = summaries.first().expect("one summary");
    assert!(summary.reached_ready);
    assert!(matches!(summary.close_cause, CloseCause::ShutdownTimeout));

    // Only drop peer after desk server has already exited.
    drop(hu);
}

#[test]
fn desk_warns_and_continues_for_expired_identity() {
    let expired = PhoneIdentity::from_pem(EXPIRED_V1_CERT, EXPIRED_V1_KEY, "expired-v1".to_owned())
        .expect("expired cert fixture must still load");
    log_loaded_identity(0, &expired, Some(i64::MAX));
    assert_eq!(expired.cert_info().version, 1);
}
