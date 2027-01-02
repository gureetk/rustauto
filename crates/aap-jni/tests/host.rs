//! Host-only integration tests for `aap-jni`'s [`SessionHost`] against the
//! shared scripted `FakeHeadUnit` (no JVM required).

#[path = "../../aap-core/tests/common/mod.rs"]
mod common;

use std::collections::BTreeSet;
#[cfg(unix)]
use std::fs::File;
#[cfg(any(target_os = "linux", target_os = "android"))]
use std::io::Read;
#[cfg(target_os = "android")]
use std::os::android::net::SocketAddrExt;
#[cfg(unix)]
use std::os::fd::OwnedFd;
#[cfg(target_os = "linux")]
use std::os::linux::net::SocketAddrExt;
#[cfg(unix)]
use std::os::unix::net::{UnixDatagram, UnixStream};
#[cfg(any(target_os = "linux", target_os = "android"))]
use std::os::unix::{fs::MetadataExt, net::SocketAddr};
use std::sync::mpsc;
use std::time::{Duration, Instant};

use aap_core::av::AvMessage;
use aap_core::control::{CONTROL_CHANNEL_ID, ControlMessage};
use aap_core::framing::MessageFlags;
use aap_core::session::{SessionConfig, SessionEnd};
use aap_core::video::VideoRejectReason;
use aap_proto::wifi;
use bytes::Bytes;
use prost::Message as _;
#[cfg(any(target_os = "linux", target_os = "android"))]
use rustauto::desk::DeskListener;
#[cfg(unix)]
use rustauto::host::UsbLink;
use rustauto::host::{
    HostError, HostEvents, SessionHost, TouchAction, TouchInput, TouchPointer, VideoStart,
    import_identity_pem,
};

use common::{
    CH_AUDIO, CH_INPUT, CH_SENSOR, CH_VIDEO, FakeHeadUnit, RSA_V1_CERT, RSA_V1_KEY, TEST_TIMEOUT,
    TestV1CertVerifier, make_tls12_client, parse_first_cert_der,
    realistic_service_discovery_response,
};

#[derive(Debug, Clone, PartialEq, Eq)]
enum RecordedEvent {
    StateChanged(String),
    HeadUnitInfo {
        name: String,
        model: String,
        touch: (u32, u32),
    },
    Touch(TouchInput),
    NightMode(bool),
    VideoStarted(VideoStart),
    KeyframeNeeded,
    VideoPaused,
    NativeScreen {
        transient: bool,
    },
    VideoWindow(u32),
    FrameRejected(String),
    Closed(SessionEnd, String),
}

struct ChannelEvents {
    tx: mpsc::Sender<RecordedEvent>,
}

impl HostEvents for ChannelEvents {
    fn on_state_changed(&mut self, state: &str) {
        let _ = self.tx.send(RecordedEvent::StateChanged(state.to_owned()));
    }

    fn on_head_unit_info(
        &mut self,
        name: &str,
        model: &str,
        _identity: &str,
        touch_width: u32,
        touch_height: u32,
    ) {
        let _ = self.tx.send(RecordedEvent::HeadUnitInfo {
            name: name.to_owned(),
            model: model.to_owned(),
            touch: (touch_width, touch_height),
        });
    }

    fn on_touch(&mut self, touch: &TouchInput) {
        let _ = self.tx.send(RecordedEvent::Touch(touch.clone()));
    }

    fn on_night_mode(&mut self, night: bool) {
        let _ = self.tx.send(RecordedEvent::NightMode(night));
    }

    fn on_video_started(&mut self, video: &VideoStart) {
        let _ = self.tx.send(RecordedEvent::VideoStarted(*video));
    }

    fn on_keyframe_needed(&mut self) {
        let _ = self.tx.send(RecordedEvent::KeyframeNeeded);
    }

    fn on_video_paused(&mut self) {
        let _ = self.tx.send(RecordedEvent::VideoPaused);
    }

    fn on_native_screen(&mut self, transient: bool) {
        let _ = self.tx.send(RecordedEvent::NativeScreen { transient });
    }

    fn on_video_window(&mut self, available: u32) {
        let _ = self.tx.send(RecordedEvent::VideoWindow(available));
    }

    fn on_frame_rejected(&mut self, reason: &VideoRejectReason) {
        let _ = self
            .tx
            .send(RecordedEvent::FrameRejected(reason.to_string()));
    }

    fn on_closed(&mut self, end: SessionEnd, cause: &str) {
        let _ = self.tx.send(RecordedEvent::Closed(end, cause.to_owned()));
    }
}

fn wait_for_event(
    rx: &mpsc::Receiver<RecordedEvent>,
    seen: &mut Vec<RecordedEvent>,
    predicate: impl Fn(&RecordedEvent) -> bool,
) -> RecordedEvent {
    let deadline = Instant::now() + TEST_TIMEOUT;
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(
            !remaining.is_zero(),
            "timed out waiting for expected HostEvents callback; seen so far: {seen:?}"
        );
        let ev = rx
            .recv_timeout(remaining)
            .unwrap_or_else(|err| panic!("event channel failed ({err}); seen so far: {seen:?}"));
        let matched = predicate(&ev);
        seen.push(ev.clone());
        if matched {
            return ev;
        }
    }
}

fn drain_remaining_events(rx: &mpsc::Receiver<RecordedEvent>, seen: &mut Vec<RecordedEvent>) {
    while let Ok(ev) = rx.try_recv() {
        seen.push(ev);
    }
}

/// Listens under a name no other test uses, and returns that too.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn desk_listener(test: &str, allowed_uids: &[u32]) -> (DeskListener, String) {
    let name = format!("rustauto-test-{}-{test}", std::process::id());
    let listener = DeskListener::bind(&name, allowed_uids).expect("bind the desk socket");
    (listener, name)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn connect(name: &str) -> UnixStream {
    let addr = SocketAddr::from_abstract_name(name).expect("abstract name");
    UnixStream::connect_addr(&addr).expect("connect to the desk socket")
}

/// The user these tests run as.
#[cfg(any(target_os = "linux", target_os = "android"))]
fn own_uid() -> u32 {
    std::fs::metadata("/proc/self").expect("/proc/self").uid()
}

fn test_host_config() -> SessionConfig {
    SessionConfig {
        device_name: "rustauto-jni-test".to_owned(),
        device_brand: "rustauto".to_owned(),
        identity_index: 0,
        video_config_index: 0,
        ping_interval: Duration::from_secs(5),
        ping_timeout: Duration::from_secs(2),
        shutdown_timeout: Duration::from_millis(300),
        keycodes: Vec::new(),
        h265: true,
        driver_display: false,
        car_options: Vec::new(),
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
#[test]
fn desk_session_reaches_ready_streams_codec_config_and_frames_in_order_and_fires_events() {
    let identity =
        import_identity_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned()).expect("import RSA cert");
    let cfg = test_host_config();

    let (ev_tx, ev_rx) = mpsc::channel();
    let (listener, name) = desk_listener("ready", &[own_uid()]);
    let host = SessionHost::start_desk(
        listener,
        vec![identity],
        cfg.clone(),
        ChannelEvents { tx: ev_tx },
        None,
    )
    .expect("start_desk");

    let stream = connect(&name);
    let client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "dhu.android-shell.test",
    );
    let mut hu = FakeHeadUnit::from_unix(stream, client);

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

    let mut seen = Vec::new();
    wait_for_event(
        &ev_rx,
        &mut seen,
        |ev| matches!(ev, RecordedEvent::StateChanged(s) if s == "Ready"),
    );
    assert!(
        seen.contains(&RecordedEvent::HeadUnitInfo {
            name: "Desk Head Unit".to_owned(),
            model: "DHU-2".to_owned(),
            touch: (1280, 720),
        }),
        "expected HeadUnitInfo callback; seen={seen:?}"
    );

    let max_unacked = 3u32;
    hu.perform_video_setup(CH_VIDEO, max_unacked);
    let video_session = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);

    // Wait for VideoStarted + KeyframeNeeded + initial VideoWindow(3).
    wait_for_event(
        &ev_rx,
        &mut seen,
        |ev| matches!(ev, RecordedEvent::VideoWindow(w) if *w == max_unacked),
    );
    assert!(
        seen.contains(&RecordedEvent::VideoStarted(VideoStart {
            width: 1280,
            height: 720,
            fps: 30,
            max_unacked,
            margin_width: 256,
            margin_height: 120,
            margin_left: 128,
            margin_top: 60,
            dpi: 160,
            h265: false,
        })),
        "expected VideoStarted(1280x720@30, max_unacked=3, margins 256x120, 160 dpi); seen={seen:?}"
    );
    assert!(
        seen.contains(&RecordedEvent::KeyframeNeeded),
        "expected KeyframeNeeded; seen={seen:?}"
    );

    // A tap on the head unit's screen reaches on_touch with its pointers.
    let mut touch_payload = vec![0x80, 0x01];
    wifi::InputEventIndication {
        timestamp: 42,
        disp_channel: None,
        touch_event: Some(wifi::TouchEvent {
            touch_location: vec![wifi::TouchLocation {
                x: 640,
                y: 360,
                pointer_id: 0,
            }],
            action_index: Some(0),
            touch_action: 0,
        }),
        button_event: None,
        absolute_input_event: None,
        relative_input_event: None,
    }
    .encode(&mut touch_payload)
    .expect("encode touch");
    hu.send_raw(
        CH_INPUT,
        MessageFlags::new(false, true),
        Bytes::from(touch_payload),
    );
    wait_for_event(&ev_rx, &mut seen, |ev| {
        *ev == RecordedEvent::Touch(TouchInput {
            timestamp: 42,
            action: TouchAction::Press,
            action_index: 0,
            pointers: vec![TouchPointer {
                id: 0,
                x: 640,
                y: 360,
            }],
        })
    });

    // The car's night mode reaches on_night_mode.
    let mut night_payload = vec![0x80, 0x03];
    wifi::SensorEventIndication {
        night_mode: vec![wifi::NightMode { is_night: true }],
        ..Default::default()
    }
    .encode(&mut night_payload)
    .expect("encode night mode");
    hu.send_raw(
        CH_SENSOR,
        MessageFlags::new(false, true),
        Bytes::from(night_payload),
    );
    wait_for_event(&ev_rx, &mut seen, |ev| {
        *ev == RecordedEvent::NightMode(true)
    });

    // The rail's exit button asks the head unit for native focus.
    host.exit_to_native().expect("exit to car");
    let (_, exit_msg, _) = hu.recv_av(CH_VIDEO);
    assert_eq!(
        exit_msg,
        AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
            disp_index: None,
            focus_mode: wifi::video_focus_mode::Enum::Unfocused as i32,
            focus_reason: wifi::video_focus_reason::Enum::Unk2 as i32,
        })
    );

    // Submit codec config (SPS+PPS) first; FakeHeadUnit ACKs codec config as well as frames.
    let codec_config: &[u8] = &[
        0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0, 0x1F, // SPS
        0x00, 0x00, 0x00, 0x01, 0x68, 0xCE, 0x3C, 0x80, // PPS
    ];
    host.submit_video(Bytes::copy_from_slice(codec_config), 0, true)
        .expect("submit codec config");

    let (cc_msg, _) = hu.recv_video_media(CH_VIDEO, video_session);
    assert_eq!(
        cc_msg,
        AvMessage::MediaIndication {
            data: Bytes::from_static(codec_config),
        }
    );
    // Window drops to 2 on send and returns to 3 once the HU's ACK is processed.
    wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::VideoWindow(2))
    });
    wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::VideoWindow(3))
    });

    // Submit three frames to fill the max_unacked = 3 window, then verify an
    // extra frame triggers on_frame_rejected without closing the session.
    let frames: &[(&[u8], u64)] = &[
        (&[0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x01], 1_000),
        (&[0x00, 0x00, 0x00, 0x01, 0x41, 0x9A, 0x38, 0x02], 34_333),
        (&[0x00, 0x00, 0x00, 0x01, 0x41, 0x9A, 0x38, 0x03], 67_666),
        (&[0x00, 0x00, 0x00, 0x01, 0x41, 0x9A, 0x38, 0x04], 101_000),
    ];
    for &(payload, ts) in frames.get(..3).expect("first 3 frames") {
        host.submit_video(Bytes::copy_from_slice(payload), ts, false)
            .expect("submit video frame");
    }
    wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::VideoWindow(0))
    });

    // Window is 0: submitting while unacked fires FrameRejected without closing.
    host.submit_video(
        Bytes::from_static(b"\x00\x00\x00\x01\x41\xff"),
        99_999,
        false,
    )
    .expect("submit over-window frame");
    wait_for_event(
        &ev_rx,
        &mut seen,
        |ev| matches!(ev, RecordedEvent::FrameRejected(r) if r.contains("window full")),
    );

    // Receive and ACK the first frame; window opens to 1 so the 4th frame succeeds.
    let (msg0, _) = hu.recv_video_media(CH_VIDEO, video_session);
    assert_eq!(
        msg0,
        AvMessage::MediaWithTimestamp {
            timestamp_us: frames[0].1,
            data: Bytes::copy_from_slice(frames[0].0),
        }
    );
    wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::VideoWindow(1))
    });

    host.submit_video(Bytes::copy_from_slice(frames[3].0), frames[3].1, false)
        .expect("submit 4th video frame");

    for &(expected_payload, expected_ts) in frames.get(1..).expect("remaining 3 frames") {
        let (msg, _) = hu.recv_video_media(CH_VIDEO, video_session);
        assert_eq!(
            msg,
            AvMessage::MediaWithTimestamp {
                timestamp_us: expected_ts,
                data: Bytes::copy_from_slice(expected_payload),
            }
        );
    }

    // All four frames are confirmed before the restart, so that the full window
    // it waits for below is the restart's own.
    wait_for_event(
        &ev_rx,
        &mut seen,
        |ev| matches!(ev, RecordedEvent::VideoWindow(w) if *w == max_unacked),
    );

    // Restart picture: STOP and a request for the screen, then START with a
    // new session id, and the callbacks that make the app build a new
    // encoder. The session stays up.
    let screen_request = AvMessage::VideoFocusRequest(wifi::VideoFocusRequest {
        disp_index: None,
        focus_mode: wifi::video_focus_mode::Enum::Focused as i32,
        focus_reason: wifi::video_focus_reason::Enum::None as i32,
    });
    seen.clear();
    host.restart_video().expect("restart the picture");
    let (_, stop_msg, _) = hu.recv_av(CH_VIDEO);
    assert!(matches!(stop_msg, AvMessage::StopIndication(_)));
    let (_, request, _) = hu.recv_av(CH_VIDEO);
    assert_eq!(request, screen_request);
    let (_, start_msg, _) = hu.recv_av(CH_VIDEO);
    let AvMessage::StartIndication(restarted) = start_msg else {
        panic!("expected START_INDICATION after the restart, got {start_msg:?}");
    };
    assert_ne!(restarted.session, video_session);
    wait_for_event(
        &ev_rx,
        &mut seen,
        |ev| matches!(ev, RecordedEvent::VideoWindow(w) if *w == max_unacked),
    );
    let order: Vec<&RecordedEvent> = seen
        .iter()
        .filter(|ev| {
            matches!(
                ev,
                RecordedEvent::VideoPaused
                    | RecordedEvent::NativeScreen { .. }
                    | RecordedEvent::VideoStarted(_)
                    | RecordedEvent::KeyframeNeeded
                    | RecordedEvent::FrameRejected(_)
                    | RecordedEvent::Closed(..)
            )
        })
        .collect();
    assert!(
        matches!(
            order.as_slice(),
            [
                RecordedEvent::VideoPaused,
                RecordedEvent::VideoStarted(_),
                RecordedEvent::KeyframeNeeded
            ]
        ),
        "seen={seen:?}"
    );
    host.submit_video(Bytes::copy_from_slice(codec_config), 0, true)
        .expect("codec config of the new stream");
    let (msg, _) = hu.recv_video_media(CH_VIDEO, restarted.session);
    assert!(matches!(msg, AvMessage::MediaIndication { .. }));

    // The head unit switches to its own screen -> STOP_INDICATION, then the
    // VideoPaused and NativeScreen callbacks. Restart picture and
    // return_from_native ask for the screen back, and the head unit agrees.
    seen.clear();
    for ask in [SessionHost::restart_video, SessionHost::return_from_native] {
        hu.send_video_focus(CH_VIDEO, false, true);
        let (_, stop_msg, _) = hu.recv_av(CH_VIDEO);
        assert!(matches!(stop_msg, AvMessage::StopIndication(_)));
        wait_for_event(&ev_rx, &mut seen, |ev| {
            *ev == RecordedEvent::NativeScreen { transient: false }
        });
        assert!(seen.contains(&RecordedEvent::VideoPaused));

        ask(&host).expect("ask for the screen");
        let (_, request, _) = hu.recv_av(CH_VIDEO);
        assert_eq!(request, screen_request);
        seen.clear();
        hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);
        wait_for_event(&ev_rx, &mut seen, |ev| {
            matches!(ev, RecordedEvent::KeyframeNeeded)
        });
    }

    // Clean HU-initiated shutdown -> ShutdownResponse + Closed callback.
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

    // Wait for Closed event before joining.
    let closed_ev = wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::Closed(..))
    });
    let RecordedEvent::Closed(end, cause_text) = closed_ev else {
        unreachable!();
    };
    assert_eq!(end, SessionEnd::CarStopped);
    assert!(
        cause_text.contains("shutdown"),
        "expected peer shutdown cause, got: {cause_text}"
    );

    // Submitting after close must report SessionClosed without panicking.
    assert!(matches!(
        host.submit_video(Bytes::from_static(b"late"), 200_000, false),
        Err(HostError::SessionClosed)
    ));

    host.join();
    drain_remaining_events(&ev_rx, &mut seen);
    let closed_count = seen
        .iter()
        .filter(|ev| matches!(ev, RecordedEvent::Closed(..)))
        .count();
    assert_eq!(closed_count, 1, "on_closed must fire exactly once");
}

#[cfg(any(target_os = "linux", target_os = "android"))]
#[test]
fn desk_session_stop_while_ready_closes_promptly_when_peer_stays_silent() {
    let identity =
        import_identity_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned()).expect("import RSA cert");
    let cfg = test_host_config();

    let (ev_tx, ev_rx) = mpsc::channel();
    let (listener, name) = desk_listener("silent-peer", &[own_uid()]);
    let host = SessionHost::start_desk(
        listener,
        vec![identity],
        cfg.clone(),
        ChannelEvents { tx: ev_tx },
        None,
    )
    .expect("start_desk");

    let stream = connect(&name);
    let client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "stop-silent-peer.test",
    );
    let mut hu = FakeHeadUnit::from_unix(stream, client);

    hu.perform_version_and_tls(1, 7);
    let opened = hu.perform_auth_and_discovery(
        &cfg.device_name,
        &cfg.device_brand,
        realistic_service_discovery_response(),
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

    let mut seen = Vec::new();
    wait_for_event(
        &ev_rx,
        &mut seen,
        |ev| matches!(ev, RecordedEvent::StateChanged(s) if s == "Ready"),
    );

    // Trigger local stop while peer keeps socket open and never replies.
    let started_stop = Instant::now();
    host.stop();
    let closed = wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::Closed(..))
    });
    assert!(
        started_stop.elapsed() < Duration::from_secs(3),
        "local stop took too long: {:?}",
        started_stop.elapsed()
    );
    assert!(matches!(
        closed,
        RecordedEvent::Closed(SessionEnd::PhoneStopped, _)
    ));

    host.join();
    drop(hu);
}

#[cfg(any(target_os = "linux", target_os = "android"))]
#[test]
fn desk_session_stop_before_connect_exits_and_emits_closed() {
    let identity =
        import_identity_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned()).expect("import RSA cert");
    let (ev_tx, ev_rx) = mpsc::channel();
    let (listener, _) = desk_listener("stop-before-connect", &[own_uid()]);
    let host = SessionHost::start_desk(
        listener,
        vec![identity],
        test_host_config(),
        ChannelEvents { tx: ev_tx },
        None,
    )
    .expect("start_desk");

    let start = Instant::now();
    host.stop();
    host.join();
    assert!(
        start.elapsed() < Duration::from_secs(2),
        "stopping idle listener took too long: {:?}",
        start.elapsed()
    );

    let mut seen = Vec::new();
    drain_remaining_events(&ev_rx, &mut seen);
    assert!(
        seen.iter()
            .any(|ev| matches!(ev, RecordedEvent::Closed(..))),
        "expected Closed event when stopped before connect; seen={seen:?}"
    );
}

#[cfg(any(target_os = "linux", target_os = "android"))]
#[test]
fn desk_mode_only_accepts_the_users_it_is_told_to() {
    let identity =
        import_identity_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned()).expect("import RSA cert");
    let (ev_tx, ev_rx) = mpsc::channel();
    let (listener, name) = desk_listener("wrong-user", &[own_uid().wrapping_add(1)]);
    let host = SessionHost::start_desk(
        listener,
        vec![identity],
        test_host_config(),
        ChannelEvents { tx: ev_tx },
        None,
    )
    .expect("start_desk");

    // Turned away without a byte, and desk mode keeps waiting for the right one.
    for _ in 0..2 {
        let mut stream = connect(&name);
        stream
            .set_read_timeout(Some(TEST_TIMEOUT))
            .expect("set read timeout");
        let mut buf = [0u8; 1];
        assert_eq!(stream.read(&mut buf).expect("closed by the phone"), 0);
    }
    assert!(ev_rx.try_recv().is_err(), "no session may have started");

    host.stop();
    host.join();
}

#[cfg(unix)]
#[test]
fn usb_fd_session_streams_frames_over_owned_fd() {
    let identity =
        import_identity_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned()).expect("import RSA cert");
    let cfg = test_host_config();

    let (phone_stream, hu_stream) = UnixStream::pair().expect("UnixStream::pair");
    let owned_fd = OwnedFd::from(phone_stream);

    let (ev_tx, ev_rx) = mpsc::channel();
    let link = UsbLink::new(owned_fd).expect("UsbLink::new");
    let host = SessionHost::start_usb(
        &link,
        vec![identity],
        cfg.clone(),
        ChannelEvents { tx: ev_tx },
        None,
    )
    .expect("start_usb");

    let client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "usb-fd.test",
    );
    let mut hu = FakeHeadUnit::from_unix(hu_stream, client);

    hu.perform_version_and_tls(1, 7);
    let opened = hu.perform_auth_and_discovery(
        &cfg.device_name,
        &cfg.device_brand,
        realistic_service_discovery_response(),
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

    hu.perform_video_setup(CH_VIDEO, 2);
    let video_session = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);

    let mut seen = Vec::new();
    wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::VideoWindow(2))
    });

    let cc = b"\x00\x00\x00\x01\x67\x42\x00\x1f";
    let frame = b"\x00\x00\x00\x01\x65\x88\x84";
    host.submit_video(Bytes::copy_from_slice(cc), 0, true)
        .expect("submit cc");
    host.submit_video(Bytes::copy_from_slice(frame), 42_000, false)
        .expect("submit frame");

    let (cc_msg, _) = hu.recv_video_media(CH_VIDEO, video_session);
    assert_eq!(
        cc_msg,
        AvMessage::MediaIndication {
            data: Bytes::from_static(cc),
        }
    );
    let (frame_msg, _) = hu.recv_video_media(CH_VIDEO, video_session);
    assert_eq!(
        frame_msg,
        AvMessage::MediaWithTimestamp {
            timestamp_us: 42_000,
            data: Bytes::from_static(frame),
        }
    );

    // Peer closes stream (simulating cable unplug / EOF).
    drop(hu);
    wait_for_event(&ev_rx, &mut seen, |ev| {
        matches!(ev, RecordedEvent::Closed(..))
    });
    host.join();
}

/// A session on `link` that streams video, and the head unit it streams to.
#[cfg(unix)]
struct UsbSession {
    host: SessionHost,
    events: mpsc::Receiver<RecordedEvent>,
    seen: Vec<RecordedEvent>,
    head_unit: FakeHeadUnit<File>,
}

#[cfg(unix)]
impl UsbSession {
    /// Starts a session, and leaves the rest to [`Self::connect`].
    fn start(link: &UsbLink, plug: &UnixDatagram) -> Self {
        let identity = import_identity_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa-v1".to_owned())
            .expect("import RSA cert");
        let (tx, events) = mpsc::channel();
        let host = SessionHost::start_usb(
            link,
            vec![identity],
            test_host_config(),
            ChannelEvents { tx },
            None,
        )
        .expect("start_usb");
        let client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
            "usb-link.test",
        );
        let plug = plug.try_clone().expect("clone the head unit's end");
        Self {
            host,
            events,
            seen: Vec::new(),
            head_unit: FakeHeadUnit::new(File::from(OwnedFd::from(plug)), client),
        }
    }

    /// The head unit starts a session and shows a frame of video.
    fn connect(&mut self) {
        let cfg = test_host_config();
        let hu = &mut self.head_unit;
        hu.perform_version_and_tls(1, 7);
        let opened = hu.perform_auth_and_discovery(
            &cfg.device_name,
            &cfg.device_brand,
            realistic_service_discovery_response(),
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
        hu.perform_video_setup(CH_VIDEO, 2);
        let video = hu.grant_video_focus_and_expect_start(CH_VIDEO, 0, false);
        wait_for_event(&self.events, &mut self.seen, |ev| {
            matches!(ev, RecordedEvent::VideoWindow(2))
        });
        let frame = b"\x00\x00\x00\x01\x65\x88\x84";
        self.host
            .submit_video(Bytes::copy_from_slice(frame), 42, false)
            .expect("submit");
        let (msg, _) = self.head_unit.recv_video_media(CH_VIDEO, video);
        assert_eq!(
            msg,
            AvMessage::MediaWithTimestamp {
                timestamp_us: 42,
                data: Bytes::from_static(frame),
            }
        );
    }

    /// The next message on the control channel, past any about video.
    fn recv_on_control_channel(&mut self) -> ControlMessage {
        loop {
            let (msg, decoded) = self.head_unit.recv_control();
            if msg.channel == CONTROL_CHANNEL_ID {
                return decoded;
            }
        }
    }

    /// Waits for the session to end, and returns why it did. The head unit
    /// is still connected, so this must not wait for it to leave.
    fn join(mut self) -> String {
        let closed = wait_for_event(&self.events, &mut self.seen, |ev| {
            matches!(ev, RecordedEvent::Closed(..))
        });
        let started = Instant::now();
        self.host.join();
        assert!(
            started.elapsed() < TEST_TIMEOUT,
            "the session waited for the head unit to leave"
        );
        match closed {
            RecordedEvent::Closed(_, cause) => cause,
            other => panic!("expected Closed, got {other:?}"),
        }
    }
}

/// A USB link and the head unit's end of it. Datagrams, so that one write is
/// one read, like a USB transfer.
#[cfg(unix)]
fn usb_plug() -> (UsbLink, UnixDatagram) {
    let (phone, head_unit) = UnixDatagram::pair().expect("UnixDatagram::pair");
    head_unit
        .set_read_timeout(Some(TEST_TIMEOUT))
        .expect("head unit read timeout");
    let link = UsbLink::new(OwnedFd::from(phone)).expect("UsbLink::new");
    (link, head_unit)
}

#[cfg(unix)]
#[test]
fn usb_sessions_follow_each_other_without_a_replug() {
    let (link, plug) = usb_plug();

    // The head unit says goodbye, and the next session is there before it
    // has its answer.
    let mut first = UsbSession::start(&link, &plug);
    first.connect();
    first.head_unit.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::ShutdownRequest(wifi::ShutdownRequest {
            reason: wifi::shutdown_reason::Enum::Quit as i32,
        }),
    );
    wait_for_event(
        &first.events,
        &mut first.seen,
        |ev| matches!(ev, RecordedEvent::StateChanged(state) if state == "Closed"),
    );
    let mut second = UsbSession::start(&link, &plug);
    let answer = first.recv_on_control_channel();
    assert!(
        matches!(answer, ControlMessage::ShutdownResponse(_)),
        "{answer:?}"
    );
    let cause = first.join();
    assert!(cause.contains("requested shutdown"), "{cause}");

    // The phone says goodbye.
    second.connect();
    second.host.stop();
    let goodbye = second.recv_on_control_channel();
    assert!(
        matches!(goodbye, ControlMessage::ShutdownRequest(_)),
        "{goodbye:?}"
    );
    second.head_unit.send_control(
        CONTROL_CHANNEL_ID,
        false,
        true,
        &ControlMessage::ShutdownResponse(wifi::ShutdownResponse {}),
    );
    let cause = second.join();
    assert!(cause.contains("local shutdown"), "{cause}");

    // The head unit sends something no session can make sense of, and starts
    // over once it has been told goodbye.
    let mut third = UsbSession::start(&link, &plug);
    third.connect();
    plug.send(&[0x00, 0xf0, 0x00, 0x00]).expect("garbage");
    let cause = third.join();
    assert!(cause.contains("framing error"), "{cause}");
    assert!(link.is_alive());

    let mut fourth = UsbSession::start(&link, &plug);
    fourth.connect();
    fourth.host.stop();
    fourth.join();
}

/// A head unit whose Android Auto restarted doesn't say goodbye first: it
/// just asks for the version again.
#[cfg(unix)]
#[test]
fn usb_session_gives_way_when_the_head_unit_starts_over() {
    let (link, plug) = usb_plug();
    let mut first = UsbSession::start(&link, &plug);
    first.connect();
    first.head_unit.send_control(
        CONTROL_CHANNEL_ID,
        false,
        false,
        &ControlMessage::VersionRequest { major: 1, minor: 7 },
    );
    let cause = first.join();
    assert!(cause.contains("started over"), "{cause}");

    // The next session answers the request that ended the first. This head
    // unit asks once more anyway, and gets another answer.
    let mut second = UsbSession::start(&link, &plug);
    let answer = second.recv_on_control_channel();
    assert!(
        matches!(answer, ControlMessage::VersionResponse { major: 1, .. }),
        "{answer:?}"
    );
    second.connect();
    second.host.stop();
    second.join();
}

#[cfg(unix)]
#[test]
fn stopping_a_usb_session_that_waits_for_the_head_unit_leaves_the_link_open() {
    let (link, plug) = usb_plug();
    let waiting = UsbSession::start(&link, &plug);
    waiting.host.stop();
    let cause = waiting.join();
    assert!(cause.contains("local shutdown"), "{cause}");

    let mut next = UsbSession::start(&link, &plug);
    next.connect();
    next.host.stop();
    next.join();
    assert!(link.is_alive());
}
