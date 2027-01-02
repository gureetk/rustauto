#![no_main]

use std::sync::Arc;
use std::time::{Duration, Instant};

use aap_core::av::{self, AvMessage};
use aap_core::control::{self, ControlMessage};
use aap_core::error::TlsError;
use aap_core::framing::{Message, MessageFlags};
use aap_core::navigation::NavigationClaim;
use aap_core::session::{Session, SessionConfig, SessionInput, SessionOutput, SessionState};
use aap_core::tls::{ClientHelloInfo, TlsBackend, TlsSession};
use aap_core::transport::new_shared_tls;
use aap_proto::wifi;
use bytes::Bytes;
use libfuzzer_sys::fuzz_target;

const SENSOR: u8 = 1;
const VIDEO: u8 = 3;
const INPUT: u8 = 4;
const DRIVER_DISPLAY: u8 = 5;
const NAVIGATION: u8 = 6;

// Run with: cargo +nightly fuzz run session
//
// Drives a whole `Session` with arbitrary messages, clock jumps and app
// commands, and verifies that nothing panics and that a session that says it
// closed is closed. The first byte picks how far the setup has come before the
// arbitrary part begins, since random bytes rarely get through it.
fuzz_target!(|data: &[u8]| {
    let Some((&progress, mut rest)) = data.split_first() else {
        return;
    };
    let config = SessionConfig {
        keycodes: aap_core::input::WHEEL_KEYCODES.to_vec(),
        driver_display: progress & 0x40 != 0,
        ..SessionConfig::default()
    };
    let mut session = Session::new(config, Arc::new(StubBackend), new_shared_tls());
    let mut now = Instant::now();

    // Newer head units don't acknowledge video, which changes the pacing.
    let (major, minor) = if progress & 0x80 == 0 { (1, 7) } else { (6, 1) };
    let setup = setup_messages(major, minor);
    let steps = usize::from(progress) % (setup.len() + 1);
    for input in setup.into_iter().take(steps) {
        session
            .handle(input, now)
            .expect("a valid setup is accepted");
    }

    while let Some((&op, after_op)) = rest.split_first() {
        rest = after_op;
        let input = match op % 8 {
            0 => {
                now += Duration::from_millis(u64::from(op) * 40);
                SessionInput::Tick
            }
            1 if op & 0x80 != 0 => SessionInput::VideoWritten {
                channel: video_channel(op),
            },
            1 if op & 0x40 != 0 => SessionInput::RecoverDriverDisplay,
            1 if op & 0x20 != 0 => SessionInput::RecoverVideo,
            1 => SessionInput::RestartVideo,
            2 => SessionInput::ExitToNative,
            3 if op & 0x80 != 0 => SessionInput::Navigation(match op >> 5 & 0x3 {
                0 => NavigationClaim::None,
                1 => NavigationClaim::Focus,
                _ => NavigationClaim::Route,
            }),
            3 => SessionInput::ReturnFromNative,
            4 if op & 0x40 != 0 => SessionInput::DriverDisplayFrame {
                data: Bytes::from_static(b"\0\0\0\x01\x65\x88"),
                timestamp_us: u64::from(op),
                codec_config: op & 0x80 != 0,
            },
            4 => SessionInput::VideoFrame {
                data: Bytes::from_static(b"\0\0\0\x01\x65\x88"),
                timestamp_us: u64::from(op),
                codec_config: op & 0x80 != 0,
            },
            // Ends the session, so not for every such byte.
            5 if op == 5 => SessionInput::Shutdown,
            5 => video_message(op),
            _ => {
                let [header, len, after_header @ ..] = rest else {
                    break;
                };
                let len = usize::from(*len).min(after_header.len());
                let (payload, after_payload) = after_header.split_at(len);
                rest = after_payload;
                SessionInput::Message(Message {
                    channel: header & 0x07,
                    flags: MessageFlags::new(header & 0x40 != 0, header & 0x80 == 0),
                    payload: Bytes::copy_from_slice(payload),
                })
            }
        };
        let Ok(outputs) = session.handle(input, now) else {
            // The runner ends the session on an error.
            break;
        };
        if outputs
            .iter()
            .any(|output| matches!(output, SessionOutput::Close(_)))
        {
            assert_eq!(session.state(), SessionState::Closed);
            break;
        }
    }
});

/// What a head unit sends from the start until its screen shows the phone.
fn setup_messages(major: u16, minor: u16) -> Vec<SessionInput> {
    let mut messages = vec![
        control_message(0, false, &ControlMessage::VersionRequest { major, minor }),
        control_message(
            0,
            false,
            &ControlMessage::SslHandshake(Bytes::from_static(b"x")),
        ),
        control_message(
            0,
            false,
            &ControlMessage::AuthComplete(wifi::AuthCompleteIndication { status: 0 }),
        ),
        control_message(
            0,
            true,
            &ControlMessage::ServiceDiscoveryResponse(Box::new(service_discovery())),
        ),
    ];
    for channel in [SENSOR, VIDEO, INPUT, NAVIGATION, DRIVER_DISPLAY] {
        messages.push(control_message(
            channel,
            true,
            &ControlMessage::ChannelOpenResponse(wifi::ChannelOpenResponse { status: 0 }),
        ));
    }
    for channel in [VIDEO, DRIVER_DISPLAY] {
        messages.push(av_message(
            channel,
            &AvMessage::SetupResponse(wifi::AvChannelSetupResponse {
                media_status: wifi::av_channel_setup_status::Enum::Ok as i32,
                max_unacked: 4,
                configs: vec![0],
            }),
        ));
        messages.push(video_focus(channel, 1));
    }
    messages
}

/// A valid video message, so that focus changes and ACKs come up often.
fn video_message(op: u8) -> SessionInput {
    let channel = video_channel(op);
    if op & 0x80 == 0 {
        video_focus(channel, i32::from(op >> 4 & 0x3))
    } else {
        av_message(
            channel,
            &AvMessage::MediaAck(wifi::AvMediaAckIndication {
                session: i32::from(op >> 5 & 0x3),
                value: u32::from(op >> 4 & 0x1) + 1,
            }),
        )
    }
}

/// Which of the two screens a byte is about.
const fn video_channel(op: u8) -> u8 {
    if op & 0x40 == 0 {
        VIDEO
    } else {
        DRIVER_DISPLAY
    }
}

fn video_focus(channel: u8, focus_mode: i32) -> SessionInput {
    av_message(
        channel,
        &AvMessage::VideoFocusIndication(wifi::VideoFocusIndication {
            focus_mode,
            unrequested: true,
        }),
    )
}

fn control_message(channel: u8, encrypted: bool, message: &ControlMessage) -> SessionInput {
    SessionInput::Message(Message {
        channel,
        flags: MessageFlags::new(channel != 0, encrypted),
        payload: control::encode(message),
    })
}

fn av_message(channel: u8, message: &AvMessage) -> SessionInput {
    SessionInput::Message(Message {
        channel,
        flags: MessageFlags::new(false, true),
        payload: av::encode(message),
    })
}

fn service_discovery() -> wifi::ServiceDiscoveryResponse {
    let sensor = wifi::ChannelDescriptor {
        channel_id: u32::from(SENSOR),
        sensor_channel: Some(wifi::SensorChannel {
            sensors: vec![wifi::Sensor {
                r#type: wifi::sensor_type::Enum::NightData as i32,
            }],
        }),
        ..Default::default()
    };
    let video = wifi::ChannelDescriptor {
        channel_id: u32::from(VIDEO),
        av_channel: Some(wifi::AvChannel {
            stream_type: wifi::av_stream_type::Enum::Video as i32,
            video_configs: vec![wifi::VideoConfig {
                video_resolution: 1,
                video_fps: 2,
                margin_width: 0,
                margin_height: 0,
                dpi: 160,
                additional_depth: None,
                video_codec_type: None,
                ui_config: None,
            }],
            ..Default::default()
        }),
        ..Default::default()
    };
    let input = wifi::ChannelDescriptor {
        channel_id: u32::from(INPUT),
        input_channel: Some(wifi::InputChannel {
            supported_keycodes: aap_core::input::WHEEL_KEYCODES.to_vec(),
            touch_screen_config: vec![wifi::TouchScreenConfig {
                width: 800,
                height: 480,
                r#type: None,
                is_secondary: None,
            }],
            touch_pad_config: Vec::new(),
        }),
        ..Default::default()
    };
    let mut driver_display = video.clone();
    driver_display.channel_id = u32::from(DRIVER_DISPLAY);
    if let Some(av) = driver_display.av_channel.as_mut() {
        av.display_type = Some(1);
    }
    let navigation = wifi::ChannelDescriptor {
        channel_id: u32::from(NAVIGATION),
        navigation_channel: Some(wifi::NavigationChannel::default()),
        ..Default::default()
    };
    wifi::ServiceDiscoveryResponse {
        channels: vec![sensor, video, input, navigation, driver_display],
        ..Default::default()
    }
}

/// TLS that finishes on the first message and encrypts nothing. The real one
/// has its own tests, and random bytes would never get past it.
#[derive(Debug, Default)]
struct StubTls {
    finished: bool,
}

impl TlsSession for StubTls {
    fn feed_handshake(&mut self, _bytes: &[u8]) -> Result<(), TlsError> {
        self.finished = true;
        Ok(())
    }

    fn take_outgoing(&mut self) -> Result<Bytes, TlsError> {
        Ok(Bytes::new())
    }

    fn is_handshaking(&self) -> bool {
        !self.finished
    }

    fn encrypt(&mut self, plaintext: &[u8]) -> Result<Bytes, TlsError> {
        Ok(Bytes::copy_from_slice(plaintext))
    }

    fn decrypt(&mut self, ciphertext: &[u8]) -> Result<Bytes, TlsError> {
        Ok(Bytes::copy_from_slice(ciphertext))
    }

    fn client_hello(&self) -> Option<ClientHelloInfo> {
        None
    }
}

#[derive(Debug)]
struct StubBackend;

impl TlsBackend for StubBackend {
    fn new_session(&self, _identity_index: usize) -> Result<Box<dyn TlsSession>, TlsError> {
        Ok(Box::<StubTls>::default())
    }

    fn identity_count(&self) -> usize {
        1
    }
}
