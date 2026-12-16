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

use aap_core::av::AvMessage;
use aap_core::control::{CONTROL_CHANNEL_ID, ControlMessage};
use aap_core::session::CloseCause;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_desk::annexb::{NAL_PPS, NAL_SPS, split_nal_units};
use aap_desk::{
    DeskConfig, DeskVideoConfig, load_bundled_video, log_loaded_identity, run_desk_listener,
};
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
        video_config_index: 0,
        video: None,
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

    let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
    assert!(matches!(
        setup_req,
        AvMessage::SetupRequest(wifi::AvChannelSetupRequest {
            config_index: aap_core::av::media_codec::VIDEO_H264_BP,
        })
    ));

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
        let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
        assert!(matches!(setup_req, AvMessage::SetupRequest(_)));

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
        let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
        assert!(matches!(setup_req, AvMessage::SetupRequest(_)));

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
    let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
    assert!(matches!(setup_req, AvMessage::SetupRequest(_)));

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
fn desk_streams_bundled_video_respects_max_unacked_and_reports_summary() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind localhost port 0");
    let addr = listener.local_addr().expect("listener addr");

    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned())
        .expect("import RSA fixture");
    let backend = Arc::new(RustlsBackend::new(vec![rsa]).expect("backend"));

    let bundled = Arc::new(load_bundled_video().expect("load bundled clip"));
    let mut cfg = base_desk_config();
    cfg.once = true;
    cfg.verbose = false;
    cfg.video = Some(DeskVideoConfig {
        stream: Arc::clone(&bundled),
        fps_override: Some(120),
    });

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
        "dhu-video.local.test",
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

    let max_unacked = 3u32;
    hu.perform_video_setup(CH_VIDEO, max_unacked);

    // Start with ACKs withheld to verify the desk video producer respects max_unacked.
    hu.withhold_video_acks = true;
    let session1 = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);

    // First media message is codec config (SPS+PPS) via AV_MEDIA_INDICATION.
    let (cc_msg, _) = hu.recv_video_media(CH_VIDEO, session1);
    let AvMessage::MediaIndication { data: cc_data } = cc_msg else {
        panic!("expected AV_MEDIA_INDICATION codec config first, got {cc_msg:?}");
    };
    let cc_nals = split_nal_units(&cc_data);
    assert_eq!(cc_nals.len(), 2);
    assert_eq!(cc_nals.first().and_then(|n| n.nal_type()), Some(NAL_SPS));
    assert_eq!(cc_nals.get(1).and_then(|n| n.nal_type()), Some(NAL_PPS));

    // Codec config used one credit, so exactly max_unacked - 1 frames (AU 0
    // and AU 1) fit in the window, with monotonic timestamps.
    let mut prev_ts = 0u64;
    for expected_idx in 0usize..usize::try_from(max_unacked - 1).expect("usize") {
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session1);
        let AvMessage::MediaWithTimestamp { timestamp_us, data } = msg else {
            panic!("expected MediaWithTimestamp for AU {expected_idx}, got {msg:?}");
        };
        assert!(timestamp_us >= prev_ts);
        prev_ts = timestamp_us;
        assert_eq!(
            data,
            bundled.access_units.get(expected_idx).expect("au").data
        );
    }

    // With ACKs withheld, no 3rd frame may arrive while the window is 0.
    let stalled = hu.try_recv_message(Duration::from_millis(120));
    assert!(
        stalled.is_none(),
        "desk producer exceeded max_unacked while ACKs withheld: {stalled:?}"
    );

    // Now ACK the codec config and both frames and enable auto-ACK: AU 2 (NOT skipped!) and AU 3 must arrive.
    hu.withhold_video_acks = false;
    hu.send_video_ack(CH_VIDEO, session1, max_unacked);
    for expected_idx in 2usize..5 {
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session1);
        let AvMessage::MediaWithTimestamp { timestamp_us, data } = msg else {
            panic!("expected MediaWithTimestamp for AU {expected_idx}, got {msg:?}");
        };
        assert!(timestamp_us >= prev_ts);
        prev_ts = timestamp_us;
        assert_eq!(
            data,
            bundled.access_units.get(expected_idx).expect("au").data
        );
    }

    // Lose focus -> STOP_INDICATION; regain focus -> new START, codec config, and next IDR (AU 30)!
    hu.send_video_focus(CH_VIDEO, false, true);
    loop {
        let (_, av_msg, _) = hu.recv_av(CH_VIDEO);
        match av_msg {
            AvMessage::StopIndication(_) => break,
            AvMessage::MediaWithTimestamp { .. } => {}
            other => panic!("unexpected AV message while pausing: {other:?}"),
        }
    }

    let session2 = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, true);
    assert_ne!(session2, session1);

    // Expect codec config then the next IDR access unit (index 30 in the bundled clip).
    let (cc2, _) = hu.recv_video_media(CH_VIDEO, session2);
    assert!(matches!(cc2, AvMessage::MediaIndication { .. }));
    let (idr_msg, _) = hu.recv_video_media(CH_VIDEO, session2);
    let AvMessage::MediaWithTimestamp { data: idr_data, .. } = idr_msg else {
        panic!("expected IDR MediaWithTimestamp after focus regain, got {idr_msg:?}");
    };
    assert_eq!(idr_data, bundled.access_units.get(30).expect("au 30").data);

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
        let msg = hu.recv_message();
        if msg.channel == CONTROL_CHANNEL_ID {
            if let Ok(ControlMessage::ShutdownResponse(_)) = aap_core::control::decode(&msg.payload)
            {
                break;
            }
        }
    }
    drop(hu);

    let summaries = done_rx
        .recv_timeout(TEST_TIMEOUT)
        .expect("desk server timed out")
        .expect("desk server returned error");
    server_thread.join().expect("server thread joined");

    assert_eq!(summaries.len(), 1);
    let summary = summaries.first().expect("summary");
    assert_eq!(summary.video.channel, Some(CH_VIDEO));
    assert_eq!(summary.video.setup_status, Some(2));
    assert_eq!(summary.video.max_unacked, Some(max_unacked));
    assert_eq!(summary.video.chosen_config_index, Some(0));
    assert!(summary.video.frames_sent >= 6);
    assert_eq!(summary.video.codec_configs_sent, 2);
    assert!(summary.video.acks_received >= 5);
    assert!(summary.video.in_flight_max <= max_unacked);
    assert!(summary.video.start_to_first_ack.is_some());
    assert_eq!(summary.video.focus_changes.len(), 3);

    let rendered = summary.render();
    assert!(rendered.contains("Video:"), "{rendered}");
    assert!(
        rendered.contains("setup status:       OK (status 2)"),
        "{rendered}"
    );
    assert!(rendered.contains("max_unacked:        3"), "{rendered}");
    assert!(rendered.contains("codec configs sent: 2"), "{rendered}");
    assert!(rendered.contains("START -> first ACK:"), "{rendered}");
    assert!(rendered.contains("FOCUSED"), "{rendered}");
    assert!(rendered.contains("UNFOCUSED"), "{rendered}");
}

#[test]
fn desk_video_loops_short_clip_continuously() {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind localhost port 0");
    let addr = listener.local_addr().expect("listener addr");

    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned())
        .expect("import RSA fixture");
    let backend = Arc::new(RustlsBackend::new(vec![rsa]).expect("backend"));

    // Synthetic 2-frame Annex B clip: SPS + PPS + IDR (AU 0), then P-slice (AU 1).
    let raw_clip: &[u8] = &[
        0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0, 0x1F, // SPS
        0x00, 0x00, 0x00, 0x01, 0x68, 0xCE, 0x3C, 0x80, // PPS
        0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, // IDR (first_mb_in_slice = 0)
        0x00, 0x00, 0x00, 0x01, 0x41, 0x9A, 0x38, // P-slice (first_mb_in_slice = 0)
    ];
    let parsed = Arc::new(aap_desk::annexb::parse_stream(raw_clip));
    assert_eq!(parsed.access_units.len(), 2);

    let mut cfg = base_desk_config();
    cfg.once = true;
    cfg.verbose = false;
    cfg.video = Some(DeskVideoConfig {
        stream: Arc::clone(&parsed),
        fps_override: Some(200),
    });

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
        "dhu-loop.local.test",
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

    hu.perform_video_setup(CH_VIDEO, 2);
    let session = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);

    let (cc, _) = hu.recv_video_media(CH_VIDEO, session);
    assert!(matches!(cc, AvMessage::MediaIndication { .. }));

    // 5 frames from a 2-AU clip verifies looping: 0, 1, 0, 1, 0.
    for i in 0usize..5 {
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session);
        let AvMessage::MediaWithTimestamp { data, .. } = msg else {
            panic!("expected MediaWithTimestamp for frame {i}, got {msg:?}");
        };
        assert_eq!(data, parsed.access_units.get(i % 2).expect("au").data);
    }

    hu.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
            reason: wifi::shutdown_reason::Enum::Quit as i32,
        }),
    );
    loop {
        let msg = hu.recv_message();
        if msg.channel == CONTROL_CHANNEL_ID {
            if let Ok(ControlMessage::ShutdownResponse(_)) = aap_core::control::decode(&msg.payload)
            {
                break;
            }
        }
    }
    drop(hu);

    let summaries = done_rx
        .recv_timeout(TEST_TIMEOUT)
        .expect("desk server timed out")
        .expect("desk server error");
    server_thread.join().expect("server thread joined");
    assert_eq!(summaries.len(), 1);
}

#[test]
fn desk_warns_and_continues_for_expired_identity() {
    let expired = PhoneIdentity::from_pem(EXPIRED_V1_CERT, EXPIRED_V1_KEY, "expired-v1".to_owned())
        .expect("expired cert fixture must still load");
    log_loaded_identity(0, &expired, Some(i64::MAX));
    assert_eq!(expired.cert_info().version, 1);
}
