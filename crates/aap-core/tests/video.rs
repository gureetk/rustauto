//! End-to-end integration tests for the video channel over real blocking
//! `Transport` (`UnixStream` + TLS 1.2 + `run_session`) against
//! the scripted `FakeHeadUnit`.

mod common;

use std::collections::BTreeSet;
#[cfg(unix)]
use std::os::unix::net::UnixStream;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, mpsc};
use std::thread;
use std::time::{Duration, Instant};

use aap_proto::wifi;
use bytes::Bytes;

use aap_core::av::AvMessage;
use aap_core::control::{CONTROL_CHANNEL_ID, ControlMessage};
use aap_core::events::{EventSender, event_channel};
use aap_core::framing::{DEFAULT_MAX_FRAGMENT_SIZE, FrameKind};
use aap_core::runner::run_session;
use aap_core::session::{
    CloseCause, Session, SessionConfig, SessionEvent, SessionInput, VideoFps, VideoResolution,
};
use aap_core::tls::TlsBackend;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_core::transport::{Transport, TransportConfig, new_shared_tls};
use aap_core::video::VideoRejectReason;
use aap_core::writer::QueueLimits;

use common::{
    CH_AUDIO, CH_INPUT, CH_SENSOR, CH_VIDEO, FakeHeadUnit, RSA_V1_CERT, RSA_V1_KEY, TEST_TIMEOUT,
    TestV1CertVerifier, make_tls12_client, parse_first_cert_der,
    realistic_service_discovery_response,
};

fn test_backend() -> Arc<dyn TlsBackend> {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned())
        .expect("import RSA fixture");
    Arc::new(RustlsBackend::new(vec![rsa]).expect("create RustlsBackend"))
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

#[cfg(unix)]
fn spawn_video_runner(
    cfg: SessionConfig,
    transport_cfg: TransportConfig,
) -> (
    FakeHeadUnit<UnixStream>,
    EventSender,
    mpsc::Receiver<SessionEvent>,
    mpsc::Receiver<CloseCause>,
    thread::JoinHandle<()>,
) {
    let (transport_stream, peer_stream) = UnixStream::pair().expect("UnixStream::pair");
    let transport_reader = transport_stream
        .try_clone()
        .expect("clone transport stream");
    let tls = new_shared_tls();
    let (cmd_tx, event_rx) = event_channel();
    let handle = Transport::spawn_with_closer(
        transport_reader,
        transport_stream,
        Arc::clone(&tls),
        transport_cfg,
        Box::new(|| {}),
        cmd_tx.clone(),
    )
    .expect("spawn transport");

    let session = Session::new(cfg, test_backend(), tls);
    let (app_tx, app_rx) = mpsc::channel();
    let (done_tx, done_rx) = mpsc::channel();
    let runner = thread::spawn(move || {
        let cause = run_session(
            handle,
            event_rx,
            session,
            app_tx,
            &AtomicBool::new(false),
            &mut (),
        );
        let _ = done_tx.send(cause);
    });

    let client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "video.e2e.test",
    );
    let hu = FakeHeadUnit::from_unix(peer_stream, client);
    (hu, cmd_tx, app_rx, done_rx, runner)
}

fn recv_event(rx: &mpsc::Receiver<SessionEvent>) -> SessionEvent {
    rx.recv_timeout(TEST_TIMEOUT)
        .expect("timed out waiting for SessionEvent")
}

fn wait_for_event<F>(rx: &mpsc::Receiver<SessionEvent>, mut pred: F) -> SessionEvent
where
    F: FnMut(&SessionEvent) -> bool,
{
    let deadline = Instant::now() + TEST_TIMEOUT;
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(
            !remaining.is_zero(),
            "timed out waiting for matching SessionEvent"
        );
        let ev = rx
            .recv_timeout(remaining)
            .expect("timed out waiting for SessionEvent");
        if pred(&ev) {
            return ev;
        }
    }
}

fn wait_for_runner(
    done_rx: mpsc::Receiver<CloseCause>,
    runner: thread::JoinHandle<()>,
) -> CloseCause {
    let cause = done_rx
        .recv_timeout(TEST_TIMEOUT)
        .expect("timed out waiting for session runner to exit");
    runner.join().expect("runner thread joined cleanly");
    cause
}

#[cfg(unix)]
fn drive_to_channels_open(hu: &mut FakeHeadUnit<UnixStream>, cfg: &SessionConfig) {
    drive_to_channels_open_at((1, 7), hu, cfg);
}

#[cfg(unix)]
fn drive_to_channels_open_at(
    (major, minor): (u16, u16),
    hu: &mut FakeHeadUnit<UnixStream>,
    cfg: &SessionConfig,
) {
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
}

#[cfg(unix)]
fn finish_with_hu_shutdown(
    mut hu: FakeHeadUnit<UnixStream>,
    done_rx: mpsc::Receiver<CloseCause>,
    runner: thread::JoinHandle<()>,
) {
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
    let cause = wait_for_runner(done_rx, runner);
    assert!(
        matches!(cause, CloseCause::PeerShutdown { reason: 1 }),
        "expected PeerShutdown(1), got {cause:?}"
    );
}

#[cfg(unix)]
#[test]
fn integration_video_frames_flow_end_to_end_and_commands_wake_promptly() {
    let cfg = test_config();
    let (mut hu, cmd_tx, app_rx, done_rx, runner) =
        spawn_video_runner(cfg.clone(), TransportConfig::default());

    drive_to_channels_open(&mut hu, &cfg);
    hu.perform_video_setup(CH_VIDEO, 3);
    let session_id = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);

    // Confirm VideoStarted, KeyframeNeeded, and initial VideoWindow events arrive.
    let started = wait_for_event(&app_rx, |e| matches!(e, SessionEvent::VideoStarted { .. }));
    assert!(matches!(
        started,
        SessionEvent::VideoStarted {
            ref config,
            max_unacked: 3,
        } if config.resolution == VideoResolution::R720p && config.fps == VideoFps::Fps30
    ));
    assert!(matches!(recv_event(&app_rx), SessionEvent::KeyframeNeeded));
    assert!(matches!(
        recv_event(&app_rx),
        SessionEvent::VideoWindow { available: 3 }
    ));

    // Send codec config (SPS+PPS) first; goes out as AV_MEDIA_INDICATION and uses a credit until ACKed.
    let sps_pps = Bytes::from_static(&[0, 0, 0, 1, 0x67, 0x42, 0xC0, 0, 0, 0, 1, 0x68, 0xCE]);
    let send_start = Instant::now();
    cmd_tx
        .command(SessionInput::VideoFrame {
            data: sps_pps.clone(),
            timestamp_us: 0,
            codec_config: true,
        })
        .expect("send codec config");

    let (cc_msg, _) = hu.recv_video_media(CH_VIDEO, session_id);
    // Must arrive promptly without waiting for the 100 ms runner tick.
    assert!(
        send_start.elapsed() < Duration::from_millis(80),
        "command took too long (expected well under 100 ms tick): {:?}",
        send_start.elapsed()
    );
    assert_eq!(cc_msg, AvMessage::MediaIndication { data: sps_pps });
    wait_for_event(&app_rx, |e| {
        matches!(e, SessionEvent::VideoWindow { available: 3 })
    });

    // Stream 10 frames end to end with automatic per-frame ACKs.
    for i in 0u64..10 {
        let ts = 10_000 + i * 33_333;
        let payload = Bytes::from(vec![
            0x00,
            0x00,
            0x00,
            0x01,
            0x65,
            u8::try_from(i).expect("u8"),
        ]);
        cmd_tx
            .command(SessionInput::VideoFrame {
                data: payload.clone(),
                timestamp_us: ts,
                codec_config: false,
            })
            .expect("send frame");

        let (msg, _) = hu.recv_video_media(CH_VIDEO, session_id);
        assert_eq!(
            msg,
            AvMessage::MediaWithTimestamp {
                timestamp_us: ts,
                data: payload,
            }
        );

        // Wait until the ACK frees the credit back to 3.
        wait_for_event(&app_rx, |e| {
            matches!(e, SessionEvent::VideoWindow { available: 3 })
        });
    }

    finish_with_hu_shutdown(hu, done_rx, runner);
}

#[cfg(unix)]
#[test]
fn integration_withheld_acks_cap_in_flight_at_max_unacked_and_rejection_is_non_fatal() {
    let cfg = test_config();
    let (mut hu, cmd_tx, app_rx, done_rx, runner) =
        spawn_video_runner(cfg.clone(), TransportConfig::default());
    hu.withhold_video_acks = true;

    drive_to_channels_open(&mut hu, &cfg);
    let max_unacked = 3u32;
    hu.perform_video_setup(CH_VIDEO, max_unacked);
    let chosen_cfg = 0;
    let session_id = hu.grant_video_focus_and_expect_start(CH_VIDEO, chosen_cfg, false);

    wait_for_event(
        &app_rx,
        |e| matches!(e, SessionEvent::VideoWindow { available } if *available == max_unacked),
    );

    // Submit max_unacked frames with ACKs withheld.
    for i in 0..max_unacked {
        let payload = Bytes::from(vec![0, 0, 1, 0x65, u8::try_from(i).expect("u8")]);
        cmd_tx
            .command(SessionInput::VideoFrame {
                data: payload.clone(),
                timestamp_us: u64::from(i) * 33_333,
                codec_config: false,
            })
            .expect("send frame within window");
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session_id);
        assert_eq!(
            msg,
            AvMessage::MediaWithTimestamp {
                timestamp_us: u64::from(i) * 33_333,
                data: payload,
            }
        );
    }

    wait_for_event(&app_rx, |e| {
        matches!(e, SessionEvent::VideoWindow { available: 0 })
    });

    // Submitting a 4th frame must be rejected with WindowFull without closing the session.
    cmd_tx
        .command(SessionInput::VideoFrame {
            data: Bytes::from_static(&[0, 0, 1, 0x41, 0x99]),
            timestamp_us: 99_999,
            codec_config: false,
        })
        .expect("send over-window frame");

    let rejected = wait_for_event(&app_rx, |e| {
        matches!(e, SessionEvent::VideoFrameRejected { .. })
    });
    assert!(matches!(
        rejected,
        SessionEvent::VideoFrameRejected {
            reason: VideoRejectReason::WindowFull {
                in_flight: 3,
                max_unacked: 3,
            }
        }
    ));

    // Confirm on the wire that NO 4th video frame arrived at the head unit.
    let extra = hu.try_recv_message(Duration::from_millis(120));
    assert!(
        extra.is_none(),
        "phone must never have more than max_unacked frames unacknowledged, got {extra:?}"
    );

    // Send a batch ACK for 2 frames -> window re-opens to 2 and 2 more frames flow.
    hu.send_video_ack(CH_VIDEO, session_id, 2);
    wait_for_event(&app_rx, |e| {
        matches!(e, SessionEvent::VideoWindow { available: 2 })
    });

    for i in 0u64..2 {
        let payload = Bytes::from(vec![0, 0, 1, 0x41, u8::try_from(10 + i).expect("u8")]);
        cmd_tx
            .command(SessionInput::VideoFrame {
                data: payload.clone(),
                timestamp_us: 200_000 + i * 33_333,
                codec_config: false,
            })
            .expect("send resumed frame");
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session_id);
        assert_eq!(
            msg,
            AvMessage::MediaWithTimestamp {
                timestamp_us: 200_000 + i * 33_333,
                data: payload,
            }
        );
    }

    finish_with_hu_shutdown(hu, done_rx, runner);
}

/// Head units on protocol 6 and newer never acknowledge a frame, which must
/// not stop the picture once the window has been sent.
#[cfg(unix)]
#[test]
fn integration_video_keeps_going_without_acks_from_protocol_6() {
    let cfg = test_config();
    let (mut hu, cmd_tx, app_rx, done_rx, runner) =
        spawn_video_runner(cfg.clone(), TransportConfig::default());
    hu.withhold_video_acks = true;

    drive_to_channels_open_at((6, 1), &mut hu, &cfg);
    let max_unacked = 3u32;
    hu.perform_video_setup(CH_VIDEO, max_unacked);
    let session_id = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);
    wait_for_event(
        &app_rx,
        |e| matches!(e, SessionEvent::VideoWindow { available } if *available == max_unacked),
    );

    for timestamp_us in 0..20 {
        let data = Bytes::from_static(&[0, 0, 1, 0x41, 0x9a]);
        cmd_tx
            .command(SessionInput::VideoFrame {
                data: data.clone(),
                timestamp_us,
                codec_config: false,
            })
            .expect("session runs");
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session_id);
        assert_eq!(msg, AvMessage::MediaWithTimestamp { timestamp_us, data });
        // The credit comes back by itself.
        wait_for_event(
            &app_rx,
            |e| matches!(e, SessionEvent::VideoWindow { available } if *available == max_unacked),
        );
    }

    finish_with_hu_shutdown(hu, done_rx, runner);
}

#[cfg(unix)]
#[test]
fn integration_large_video_frame_splits_into_encrypted_first_middle_last_and_arrives_intact() {
    let cfg = test_config();
    let (mut hu, cmd_tx, app_rx, done_rx, runner) =
        spawn_video_runner(cfg.clone(), TransportConfig::default());

    drive_to_channels_open(&mut hu, &cfg);
    hu.perform_video_setup(CH_VIDEO, 2);
    let chosen_cfg = 0;
    let session_id = hu.grant_video_focus_and_expect_start(CH_VIDEO, chosen_cfg, false);

    wait_for_event(&app_rx, |e| {
        matches!(e, SessionEvent::VideoWindow { available: 2 })
    });

    // Build a 42 KB Annex B IDR access unit (> 2 * 16,384 bytes -> First + Middle + Last).
    let frame_size = 42_000usize;
    let mut big_au = Vec::with_capacity(frame_size);
    big_au.extend_from_slice(&[0x00, 0x00, 0x00, 0x01, 0x65, 0x88]);
    for i in big_au.len()..frame_size {
        big_au.push(u8::try_from((i * 31 + 17) % 251).expect("fits in u8"));
    }
    let big_au = Bytes::from(big_au);
    let ts = 987_654_321u64;

    cmd_tx
        .command(SessionInput::VideoFrame {
            data: big_au.clone(),
            timestamp_us: ts,
            codec_config: false,
        })
        .expect("send 42KB video frame");

    let (decoded, wire_frames) = hu.recv_video_media(CH_VIDEO, session_id);
    assert_eq!(
        decoded,
        AvMessage::MediaWithTimestamp {
            timestamp_us: ts,
            data: big_au,
        }
    );

    // Plaintext message length = 2 (msg id) + 8 (timestamp) + 42,000 = 42,010 bytes ->
    // 3 fragments (16,384 + 16,384 + 9,242): First, Middle, Last, all encrypted.
    let expected_plaintext_len = 2 + 8 + frame_size;
    assert_eq!(
        wire_frames.len(),
        expected_plaintext_len.div_ceil(DEFAULT_MAX_FRAGMENT_SIZE),
        "expected First/Middle/Last fragmentation"
    );
    assert!(wire_frames.len() >= 3);
    for (idx, frame) in wire_frames.iter().enumerate() {
        assert_eq!(frame.channel, CH_VIDEO);
        assert!(!frame.control);
        assert!(frame.encrypted);
        if idx == 0 {
            assert_eq!(
                frame.kind,
                FrameKind::First {
                    total_len: u32::try_from(expected_plaintext_len).expect("fits in u32"),
                }
            );
        } else if idx + 1 == wire_frames.len() {
            assert_eq!(frame.kind, FrameKind::Last);
        } else {
            assert_eq!(frame.kind, FrameKind::Middle);
        }
    }

    finish_with_hu_shutdown(hu, done_rx, runner);
}

#[cfg(unix)]
#[test]
fn integration_writer_video_queue_limit_follows_large_max_unacked() {
    let cfg = test_config();
    // Start with an artificially tiny video queue cap (2), while HU advertises max_unacked = 12.
    let transport_cfg = TransportConfig {
        queue_limits: QueueLimits {
            control: 64,
            input: 64,
            audio: 64,
            video: 2,
        },
        ..TransportConfig::default()
    };

    let (mut hu, cmd_tx, app_rx, done_rx, runner) = spawn_video_runner(cfg.clone(), transport_cfg);
    hu.withhold_video_acks = true;

    drive_to_channels_open(&mut hu, &cfg);
    let max_unacked = 12u32;
    hu.perform_video_setup(CH_VIDEO, max_unacked);
    let chosen_cfg = 0;
    let session_id = hu.grant_video_focus_and_expect_start(CH_VIDEO, chosen_cfg, false);

    wait_for_event(
        &app_rx,
        |e| matches!(e, SessionEvent::VideoWindow { available } if *available == max_unacked),
    );

    // Burst all 12 frames back-to-back before the fake HU reads any of them.
    // Must not fail with TransportError::QueueFull!
    for i in 0..max_unacked {
        cmd_tx
            .command(SessionInput::VideoFrame {
                data: Bytes::from(vec![0, 0, 1, 0x65, u8::try_from(i).expect("u8")]),
                timestamp_us: u64::from(i) * 16_666,
                codec_config: false,
            })
            .expect("send frame");
    }

    for i in 0..max_unacked {
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session_id);
        assert!(matches!(
            msg,
            AvMessage::MediaWithTimestamp { timestamp_us, .. } if timestamp_us == u64::from(i) * 16_666
        ));
    }

    finish_with_hu_shutdown(hu, done_rx, runner);
}

#[cfg(unix)]
#[test]
fn integration_focus_lost_and_regained_and_setup_failure() {
    // Part 1: Focus lost -> VideoNotReady rejection doesn't close -> focus regained -> new session.
    {
        let cfg = test_config();
        let (mut hu, cmd_tx, app_rx, done_rx, runner) =
            spawn_video_runner(cfg.clone(), TransportConfig::default());

        drive_to_channels_open(&mut hu, &cfg);
        hu.perform_video_setup(CH_VIDEO, 2);
        let chosen_cfg = 0;
        let session1 = hu.grant_video_focus_and_expect_start(CH_VIDEO, chosen_cfg, false);

        wait_for_event(&app_rx, |e| {
            matches!(e, SessionEvent::VideoWindow { available: 2 })
        });

        // Lose focus.
        hu.send_video_focus(CH_VIDEO, false, true);
        let (_, stop_msg, _) = hu.recv_av(CH_VIDEO);
        assert!(matches!(stop_msg, AvMessage::StopIndication(_)));
        wait_for_event(&app_rx, |e| matches!(e, SessionEvent::VideoPaused));

        // Frame while unfocused -> rejected with NotReady, session stays alive.
        cmd_tx
            .command(SessionInput::VideoFrame {
                data: Bytes::from_static(&[0, 0, 1, 0x65, 0x88]),
                timestamp_us: 100,
                codec_config: false,
            })
            .expect("send while unfocused");
        let rejected = wait_for_event(&app_rx, |e| {
            matches!(e, SessionEvent::VideoFrameRejected { .. })
        });
        assert!(matches!(
            rejected,
            SessionEvent::VideoFrameRejected {
                reason: VideoRejectReason::NotReady,
            }
        ));

        // Regain focus -> new session id, KeyframeNeeded, frames flow again.
        let session2 = hu.grant_video_focus_and_expect_start(CH_VIDEO, chosen_cfg, true);
        assert_ne!(session2, session1);
        wait_for_event(&app_rx, |e| matches!(e, SessionEvent::KeyframeNeeded));

        let payload = Bytes::from_static(&[0, 0, 0, 1, 0x65, 0x88]);
        cmd_tx
            .command(SessionInput::VideoFrame {
                data: payload.clone(),
                timestamp_us: 555_555,
                codec_config: false,
            })
            .expect("send after focus regain");
        let (msg, _) = hu.recv_video_media(CH_VIDEO, session2);
        assert_eq!(
            msg,
            AvMessage::MediaWithTimestamp {
                timestamp_us: 555_555,
                data: payload,
            }
        );

        finish_with_hu_shutdown(hu, done_rx, runner);
    }

    // Part 2: SETUP_RESPONSE(FAIL) closes session with CloseCause::VideoSetupFailed.
    {
        let cfg = test_config();
        let (mut hu, _cmd_tx, app_rx, done_rx, runner) =
            spawn_video_runner(cfg.clone(), TransportConfig::default());

        drive_to_channels_open(&mut hu, &cfg);
        let (_, setup_req, _) = hu.recv_av(CH_VIDEO);
        assert!(matches!(setup_req, AvMessage::SetupRequest(_)));

        hu.send_av(
            CH_VIDEO,
            &AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
                media_status: wifi::av_channel_setup_status::Enum::Fail as i32,
                max_unacked: 0,
                configs: Vec::new(),
            }),
        );

        let closed = wait_for_event(&app_rx, |e| matches!(e, SessionEvent::Closed(_)));
        assert!(matches!(
            closed,
            SessionEvent::Closed(CloseCause::VideoSetupFailed {
                channel: CH_VIDEO,
                status: 1,
            })
        ));
        drop(hu);
        let cause = wait_for_runner(done_rx, runner);
        assert!(matches!(
            cause,
            CloseCause::VideoSetupFailed {
                channel: CH_VIDEO,
                status: 1,
            }
        ));
    }
}

#[cfg(unix)]
#[test]
fn integration_configurable_video_config_index_and_out_of_range_close() {
    // 1. Choosing video_config_index = 1 selects the second advertised config (1080p @ 60fps).
    {
        let mut cfg = test_config();
        cfg.video_config_index = 1;
        let (mut hu, _cmd_tx, app_rx, done_rx, runner) =
            spawn_video_runner(cfg.clone(), TransportConfig::default());

        drive_to_channels_open(&mut hu, &cfg);
        hu.perform_video_setup(CH_VIDEO, 2);
        let _session_id = hu.grant_video_focus_and_expect_start(CH_VIDEO, 1, false);

        let started = wait_for_event(&app_rx, |e| matches!(e, SessionEvent::VideoStarted { .. }));
        assert!(matches!(
            started,
            SessionEvent::VideoStarted {
                ref config,
                max_unacked: 2,
            } if config.resolution == VideoResolution::R1080p && config.fps == VideoFps::Fps60
        ));

        finish_with_hu_shutdown(hu, done_rx, runner);
    }

    // 2. Out-of-range video_config_index closes cleanly with VideoConfigUnavailable.
    {
        let mut cfg = test_config();
        cfg.video_config_index = 9;
        let (mut hu, _cmd_tx, app_rx, done_rx, runner) =
            spawn_video_runner(cfg.clone(), TransportConfig::default());

        drive_to_channels_open(&mut hu, &cfg);

        let closed = wait_for_event(&app_rx, |e| matches!(e, SessionEvent::Closed(_)));
        assert!(matches!(
            closed,
            SessionEvent::Closed(CloseCause::VideoConfigUnavailable {
                channel: CH_VIDEO,
                requested_index: 9,
                available: 2,
            })
        ));
        drop(hu);
        let cause = wait_for_runner(done_rx, runner);
        assert!(matches!(
            cause,
            CloseCause::VideoConfigUnavailable {
                channel: CH_VIDEO,
                requested_index: 9,
                available: 2,
            }
        ));
    }
}
