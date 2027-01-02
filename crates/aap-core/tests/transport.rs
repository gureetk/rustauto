//! Integration tests for `aap_core::transport` (blocking reader/writer threads,
//! TLS integration over `UnixStream` pairs, stream boundary handling, error
//! propagation, and USB accessory fd ownership).

mod common;

use std::io::{self, Read, Write};
#[cfg(unix)]
use std::net::Shutdown;
#[cfg(unix)]
use std::os::fd::OwnedFd;
#[cfg(unix)]
use std::os::unix::net::{UnixDatagram, UnixStream};
use std::sync::mpsc::RecvTimeoutError;
use std::sync::{Arc, Mutex, mpsc};
use std::thread;
use std::time::Duration;
#[cfg(unix)]
use std::time::Instant;

use bytes::Bytes;

use aap_core::error::{FramingError, TlsError, TransportError};
use aap_core::events::{Event, EventReceiver, event_channel};
use aap_core::framing::{self, Frame, FrameDecoder, Message, MessageFlags, Reassembler};
use aap_core::tls::TlsBackend;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_core::transport::{
    CloseReason, Transport, TransportConfig, TransportEvent, new_shared_tls,
};
#[cfg(unix)]
use aap_core::transport::{TransportHandle, UsbLink};
use aap_core::writer::{OutgoingMessage, Priority, QueueLimits};

use common::{
    ECDSA_V1_CERT, ECDSA_V1_KEY, RSA_V1_CERT, RSA_V1_KEY, TestV1CertVerifier, client_decrypt,
    client_encrypt, client_feed, client_take_outgoing, complete_handshake, make_tls12_client,
    parse_first_cert_der, spawn_transport,
};

const TEST_TIMEOUT: Duration = Duration::from_secs(5);

#[cfg(unix)]
struct PeerEndpoint {
    stream: UnixStream,
    decoder: FrameDecoder,
    reassembler: Reassembler,
    tls: rustls::ClientConnection,
}

#[cfg(unix)]
impl PeerEndpoint {
    fn new(stream: UnixStream, tls: rustls::ClientConnection) -> Self {
        stream
            .set_read_timeout(Some(TEST_TIMEOUT))
            .expect("set peer read timeout");
        stream
            .set_write_timeout(Some(TEST_TIMEOUT))
            .expect("set peer write timeout");
        Self {
            stream,
            decoder: FrameDecoder::new(),
            reassembler: Reassembler::default(),
            tls,
        }
    }

    fn send_message(&mut self, channel: u8, flags: MessageFlags, payload: Bytes) {
        let frames = framing::split_message(channel, flags, payload).expect("split peer message");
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
            let encoded = wire_frame.encode().expect("encode peer frame");
            self.stream.write_all(&encoded).expect("peer write_all");
        }
    }

    fn recv_message(&mut self) -> Message {
        let mut buf = [0u8; 16_384];
        loop {
            while let Some(frame) = self.decoder.next_frame().expect("peer decode frame") {
                let frame = if frame.encrypted {
                    let pt =
                        client_decrypt(&mut self.tls, &frame.payload).expect("peer client_decrypt");
                    Frame {
                        payload: Bytes::from(pt),
                        ..frame
                    }
                } else {
                    frame
                };
                if let Some(msg) = self.reassembler.push(frame).expect("peer reassemble") {
                    return msg;
                }
            }

            let n = match self.stream.read(&mut buf) {
                Ok(0) => panic!("peer hit unexpected EOF while waiting for message"),
                Ok(n) => n,
                Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
                Err(err) => panic!("peer read failed: {err}"),
            };
            self.decoder.push(buf.get(..n).expect("valid read length"));
        }
    }
}

fn recv_event(rx: &EventReceiver) -> TransportEvent {
    match rx
        .recv_timeout(TEST_TIMEOUT)
        .expect("timed out waiting for TransportEvent")
    {
        Event::Transport(event) => event,
        Event::Command(input) => panic!("nobody sent the command {input:?}"),
    }
}

fn expect_message(rx: &EventReceiver) -> Message {
    match recv_event(rx) {
        TransportEvent::Message(msg) => msg,
        TransportEvent::Closed(reason) => {
            panic!("expected TransportEvent::Message, got Closed({reason})")
        }
    }
}

fn expect_single_closed(rx: &EventReceiver) -> CloseReason {
    let reason = match recv_event(rx) {
        TransportEvent::Closed(reason) => reason,
        TransportEvent::Message(msg) => {
            panic!("expected TransportEvent::Closed, got Message({msg:?})")
        }
    };
    assert!(
        matches!(
            rx.recv_timeout(TEST_TIMEOUT),
            Err(RecvTimeoutError::Disconnected)
        ),
        "expected exactly one Closed event followed by channel disconnect"
    );
    reason
}

#[cfg(unix)]
#[test]
fn end_to_end_unix_stream_tls_handshake_and_bidirectional_messages() {
    for (label, cert_pem, key_pem) in [
        ("rsa-v1", RSA_V1_CERT, RSA_V1_KEY),
        ("ecdsa-v1", ECDSA_V1_CERT, ECDSA_V1_KEY),
    ] {
        let identity = PhoneIdentity::from_pem(cert_pem, key_pem, label.to_owned())
            .expect("import fixture identity");
        let backend = RustlsBackend::new(vec![identity]).expect("backend");
        let server_session = backend.new_session(0).expect("new_session");

        let tls = new_shared_tls();
        // Install the server TLS session when the handshake starts, mirroring
        // how the session layer drives SharedTls.
        *tls.lock().expect("tls lock") = Some(server_session);

        let (transport_stream, peer_stream) = UnixStream::pair().expect("UnixStream::pair");
        let transport_reader = transport_stream.try_clone().expect("clone stream");
        let (handle, rx) = spawn_transport(
            transport_reader,
            transport_stream,
            Arc::clone(&tls),
            TransportConfig::default(),
        )
        .expect("spawn transport");
        let writer = handle.writer();

        let client = make_tls12_client(
            TestV1CertVerifier::accepting(parse_first_cert_der(cert_pem)),
            "headunit.e2e.test",
        );
        let mut peer = PeerEndpoint::new(peer_stream, client);

        // Perform the TLS 1.2 handshake over plaintext channel-0 frames on the
        // live transport.
        let mut rounds = 0usize;
        loop {
            let server_handshaking = tls
                .lock()
                .expect("tls lock")
                .as_ref()
                .expect("tls installed")
                .is_handshaking();
            if !server_handshaking && !peer.tls.is_handshaking() {
                break;
            }
            rounds += 1;
            assert!(rounds <= 10, "TLS handshake did not converge");

            let c2s = client_take_outgoing(&mut peer.tls);
            if !c2s.is_empty() {
                peer.send_message(0, MessageFlags::new(false, false), Bytes::from(c2s));
                let hs_msg = expect_message(&rx);
                assert_eq!(hs_msg.channel, 0);
                assert!(!hs_msg.flags.encrypted);

                let s2c = {
                    let mut guard = tls.lock().expect("tls lock");
                    let session = guard.as_mut().expect("tls installed");
                    session
                        .feed_handshake(&hs_msg.payload)
                        .expect("server feed_handshake");
                    session.take_outgoing().expect("server take_outgoing")
                };
                if !s2c.is_empty() {
                    writer
                        .send(OutgoingMessage {
                            channel: 0,
                            flags: MessageFlags::new(false, false),
                            priority: Priority::Control,
                            payload: s2c,
                        })
                        .expect("send server handshake flight");
                    let reply = peer.recv_message();
                    assert_eq!(reply.channel, 0);
                    assert!(!reply.flags.encrypted);
                    client_feed(&mut peer.tls, &reply.payload).expect("client_feed");
                }
            }
        }

        // Bidirectional plaintext and encrypted messages (small + 40 KB multi-fragment).
        let big_s2c = Bytes::from(
            (0..40 * 1024)
                .map(|i| u8::try_from((i * 13 + 5) % 256).expect("byte"))
                .collect::<Vec<u8>>(),
        );
        let big_c2s = Bytes::from(
            (0..42 * 1024)
                .map(|i| u8::try_from((i * 17 + 11) % 256).expect("byte"))
                .collect::<Vec<u8>>(),
        );

        let s2c_cases = vec![
            (
                0u8,
                MessageFlags::new(false, false),
                Priority::Control,
                Bytes::from_static(b"\x00\x01plain-s2c"),
            ),
            (
                0u8,
                MessageFlags::new(false, true),
                Priority::Control,
                Bytes::from_static(b"\x00\x05enc-s2c"),
            ),
            (
                3u8,
                MessageFlags::new(true, true),
                Priority::Input,
                Bytes::from_static(b"\x80\x01ctrl-on-data"),
            ),
            (
                3u8,
                MessageFlags::new(false, true),
                Priority::Video,
                big_s2c.clone(),
            ),
            (
                2u8,
                MessageFlags::new(false, false),
                Priority::Audio,
                Bytes::from(vec![0x33u8; 20_000]),
            ),
        ];

        for (channel, flags, priority, payload) in &s2c_cases {
            writer
                .send(OutgoingMessage {
                    channel: *channel,
                    flags: *flags,
                    priority: *priority,
                    payload: payload.clone(),
                })
                .expect("send s2c");
            let got = peer.recv_message();
            assert_eq!(got.channel, *channel);
            assert_eq!(got.flags, *flags);
            assert_eq!(got.payload, *payload);
        }

        let c2s_cases = vec![
            (
                0u8,
                MessageFlags::new(false, false),
                Bytes::from_static(b"\x00\x02plain-c2s"),
            ),
            (
                0u8,
                MessageFlags::new(false, true),
                Bytes::from_static(b"\x00\x06enc-c2s"),
            ),
            (
                4u8,
                MessageFlags::new(true, true),
                Bytes::from_static(b"\x80\x02peer-ctrl"),
            ),
            (3u8, MessageFlags::new(false, true), big_c2s.clone()),
            (
                1u8,
                MessageFlags::new(false, false),
                Bytes::from(vec![0x77u8; 19_000]),
            ),
        ];

        for (channel, flags, payload) in &c2s_cases {
            peer.send_message(*channel, *flags, payload.clone());
            let got = expect_message(&rx);
            assert_eq!(got.channel, *channel);
            assert_eq!(got.flags, *flags);
            assert_eq!(got.payload, *payload);
        }

        // Concurrent producers cloning `WriterHandle` must never break TLS
        // record ordering. Keep the Video burst within DEFAULT_VIDEO_QUEUE_LEN
        // (16) so a fast producer cannot hit QueueFull before the writer drains.
        let per_producer = 16u8;
        let total_concurrent = usize::from(per_producer) * 2;
        let w1 = handle.writer();
        let w2 = handle.writer();
        let p1 = thread::spawn(move || {
            for i in 0u8..per_producer {
                w1.send(OutgoingMessage {
                    channel: 0,
                    flags: MessageFlags::new(false, true),
                    priority: Priority::Control,
                    payload: Bytes::from([0x01, i].repeat(64)),
                })
                .expect("p1 send");
            }
        });
        let p2 = thread::spawn(move || {
            for i in 0u8..per_producer {
                w2.send(OutgoingMessage {
                    channel: 3,
                    flags: MessageFlags::new(false, true),
                    priority: Priority::Video,
                    payload: Bytes::from([0x02, i].repeat(64)),
                })
                .expect("p2 send");
            }
        });

        let mut received_concurrent = 0usize;
        while received_concurrent < total_concurrent {
            let msg = peer.recv_message();
            assert!(msg.flags.encrypted);
            assert_eq!(msg.payload.len(), 128);
            received_concurrent += 1;
        }
        p1.join().expect("p1 joined");
        p2.join().expect("p2 joined");

        // Peer closes connection -> exactly one Closed(Eof) and clean join().
        drop(peer);
        let closed = expect_single_closed(&rx);
        assert!(matches!(closed, CloseReason::Eof));
        assert!(matches!(
            writer.send(OutgoingMessage {
                channel: 0,
                flags: MessageFlags::default(),
                priority: Priority::Control,
                payload: Bytes::from_static(b"after-eof"),
            }),
            Err(TransportError::Closed)
        ));

        let joined = handle.join().expect("join returns Ok");
        assert!(matches!(joined, CloseReason::Eof));
    }
}

/// Mock `Read` that yields bytes according to a scripted schedule of chunk
/// lengths and injected `io::Error`s (e.g. `EINTR`, `ENODEV`, `EIO`).
struct ScriptedReader {
    data: Vec<u8>,
    offset: usize,
    steps: Vec<ReadStep>,
    step_idx: usize,
}

enum ReadStep {
    Bytes(usize),
    Error(io::Error),
}

impl Read for ScriptedReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if let Some(step) = self.steps.get(self.step_idx) {
            self.step_idx += 1;
            match step {
                ReadStep::Bytes(requested) => {
                    if self.offset >= self.data.len() {
                        return Ok(0);
                    }
                    let remaining = self.data.len() - self.offset;
                    let n = (*requested).min(remaining).min(buf.len());
                    let src = self
                        .data
                        .get(self.offset..self.offset + n)
                        .expect("valid src slice");
                    let dst = buf.get_mut(..n).expect("valid dst slice");
                    dst.copy_from_slice(src);
                    self.offset += n;
                    return Ok(n);
                }
                ReadStep::Error(err) => {
                    let cloned = if let Some(code) = err.raw_os_error() {
                        io::Error::from_raw_os_error(code)
                    } else {
                        io::Error::new(err.kind(), err.to_string())
                    };
                    return Err(cloned);
                }
            }
        }

        if self.offset >= self.data.len() {
            return Ok(0);
        }
        let remaining = self.data.len() - self.offset;
        let n = remaining.min(buf.len());
        let src = self
            .data
            .get(self.offset..self.offset + n)
            .expect("valid src slice");
        let dst = buf.get_mut(..n).expect("valid dst slice");
        dst.copy_from_slice(src);
        self.offset += n;
        Ok(n)
    }
}

struct SinkWriter;
impl Write for SinkWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[test]
fn reader_handles_odd_byte_splits_coalesced_frames_and_eintr_retries() {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa".into()).expect("rsa");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend");
    let mut server = backend.new_session(0).expect("session");
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "split.test",
    );
    complete_handshake(server.as_mut(), &mut client);

    let tls = new_shared_tls();
    *tls.lock().expect("tls lock") = Some(server);

    // Build a wire stream containing:
    // 1. Plaintext single frame
    // 2. Encrypted single frame
    // 3. Plaintext 3-fragment (40 KB) message
    // 4. Encrypted 3-fragment (35 KB) message
    // 5. Three small plaintext frames that will arrive coalesced in one read
    let mut wire = Vec::new();
    let msg1 = Bytes::from_static(b"odd-split-plain");
    let msg2 = Bytes::from_static(b"odd-split-encrypted");
    let msg3 = Bytes::from(vec![0x11u8; 40_000]);
    let msg4 = Bytes::from(
        (0..35_000)
            .map(|i| u8::try_from((i * 29) % 256).expect("byte"))
            .collect::<Vec<u8>>(),
    );
    let coalesced = [
        Bytes::from_static(b"coal-1"),
        Bytes::from_static(b"coal-2"),
        Bytes::from_static(b"coal-3"),
    ];

    let push_msg = |wire: &mut Vec<u8>,
                    client: &mut rustls::ClientConnection,
                    channel: u8,
                    flags: MessageFlags,
                    payload: Bytes| {
        let frames = framing::split_message(channel, flags, payload).expect("split");
        for frame in frames {
            let f = if frame.encrypted {
                Frame {
                    payload: Bytes::from(client_encrypt(client, &frame.payload)),
                    ..frame
                }
            } else {
                frame
            };
            wire.extend_from_slice(&f.encode().expect("encode"));
        }
    };

    push_msg(
        &mut wire,
        &mut client,
        0,
        MessageFlags::new(false, false),
        msg1.clone(),
    );
    push_msg(
        &mut wire,
        &mut client,
        0,
        MessageFlags::new(false, true),
        msg2.clone(),
    );
    let after_first_two = wire.len();

    push_msg(
        &mut wire,
        &mut client,
        2,
        MessageFlags::new(false, false),
        msg3.clone(),
    );
    push_msg(
        &mut wire,
        &mut client,
        3,
        MessageFlags::new(false, true),
        msg4.clone(),
    );
    let before_coalesced = wire.len();

    for c in &coalesced {
        push_msg(
            &mut wire,
            &mut client,
            5,
            MessageFlags::new(false, false),
            c.clone(),
        );
    }

    // Script: EINTR, then odd 1/2/3/5/7 byte chunks across the first two
    // frames (splitting headers and payloads), EINTR, odd 1337-byte chunks
    // across the fragmented messages, EINTR, then a single read holding all
    // three coalesced frames at once!
    let mut steps = vec![ReadStep::Error(io::Error::new(
        io::ErrorKind::Interrupted,
        "EINTR before start",
    ))];
    let mut planned = 0usize;
    let odd_sizes = [1usize, 2, 3, 5, 7, 1, 3];
    let mut idx = 0usize;
    while planned < after_first_two {
        let step_size = (*odd_sizes.get(idx % odd_sizes.len()).expect("odd size"))
            .min(after_first_two - planned);
        steps.push(ReadStep::Bytes(step_size));
        planned += step_size;
        idx += 1;
    }
    steps.push(ReadStep::Error(io::Error::new(
        io::ErrorKind::Interrupted,
        "EINTR mid-stream",
    )));
    while planned < before_coalesced {
        let step_size = 1337usize.min(before_coalesced - planned);
        steps.push(ReadStep::Bytes(step_size));
        planned += step_size;
    }
    steps.push(ReadStep::Error(io::Error::new(
        io::ErrorKind::Interrupted,
        "EINTR before coalesced",
    )));
    // One single read delivering all three coalesced frames together.
    steps.push(ReadStep::Bytes(wire.len() - before_coalesced));

    let reader = ScriptedReader {
        data: wire,
        offset: 0,
        steps,
        step_idx: 0,
    };

    let (handle, rx) = spawn_transport(reader, SinkWriter, tls, TransportConfig::default())
        .expect("spawn transport");

    let got1 = expect_message(&rx);
    assert_eq!(got1.channel, 0);
    assert!(!got1.flags.encrypted);
    assert_eq!(got1.payload, msg1);

    let got2 = expect_message(&rx);
    assert_eq!(got2.channel, 0);
    assert!(got2.flags.encrypted);
    assert_eq!(got2.payload, msg2);

    let got3 = expect_message(&rx);
    assert_eq!(got3.channel, 2);
    assert!(!got3.flags.encrypted);
    assert_eq!(got3.payload, msg3);

    let got4 = expect_message(&rx);
    assert_eq!(got4.channel, 3);
    assert!(got4.flags.encrypted);
    assert_eq!(got4.payload, msg4);

    for expected in &coalesced {
        let got = expect_message(&rx);
        assert_eq!(got.channel, 5);
        assert!(!got.flags.encrypted);
        assert_eq!(&got.payload, expected);
    }

    assert!(matches!(expect_single_closed(&rx), CloseReason::Eof));
    assert!(matches!(handle.join().expect("join"), CloseReason::Eof));
}

#[cfg(any(target_os = "linux", target_os = "android"))]
#[test]
fn reader_maps_enodev_to_disconnected_and_eio_to_io() {
    // ENODEV (errno 19 on Linux/Android) -> CloseReason::Disconnected.
    let enodev_reader = ScriptedReader {
        data: Vec::new(),
        offset: 0,
        steps: vec![ReadStep::Error(io::Error::from_raw_os_error(19))],
        step_idx: 0,
    };
    let (handle, rx) = spawn_transport(
        enodev_reader,
        SinkWriter,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");
    assert!(matches!(
        expect_single_closed(&rx),
        CloseReason::Disconnected
    ));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::Disconnected
    ));

    // EIO (errno 5 on Linux/Android) -> CloseReason::Io.
    let eio_reader = ScriptedReader {
        data: Vec::new(),
        offset: 0,
        steps: vec![ReadStep::Error(io::Error::from_raw_os_error(5))],
        step_idx: 0,
    };
    let (handle, rx) = spawn_transport(
        eio_reader,
        SinkWriter,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");
    assert!(matches!(expect_single_closed(&rx), CloseReason::Io { .. }));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::Io { .. }
    ));
}

#[test]
fn reader_stops_cleanly_on_framing_and_tls_errors_without_panicking() {
    // 1. Unknown frame flag bits (0xF0) -> CloseReason::Framing(UnknownFlags).
    let bad_flags_reader = ScriptedReader {
        data: vec![0x00, 0xF0, 0x00, 0x00],
        offset: 0,
        steps: Vec::new(),
        step_idx: 0,
    };
    let (handle, rx) = spawn_transport(
        bad_flags_reader,
        SinkWriter,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");
    assert!(matches!(
        expect_single_closed(&rx),
        CloseReason::Framing(FramingError::UnknownFlags { flags: 0xF0 })
    ));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::Framing(FramingError::UnknownFlags { flags: 0xF0 })
    ));

    // 2. Hostile oversized First.total_len exceeding config.max_message_size.
    let oversized_frame = Frame {
        channel: 1,
        kind: aap_core::framing::FrameKind::First { total_len: 10_000 },
        control: false,
        encrypted: false,
        payload: Bytes::from_static(b"hi"),
    };
    let oversized_reader = ScriptedReader {
        data: oversized_frame.encode().expect("encode").to_vec(),
        offset: 0,
        steps: Vec::new(),
        step_idx: 0,
    };
    let cfg = TransportConfig {
        queue_limits: QueueLimits::default(),
        max_message_size: 1024,
    };
    let (handle, rx) =
        spawn_transport(oversized_reader, SinkWriter, new_shared_tls(), cfg).expect("spawn");
    assert!(matches!(
        expect_single_closed(&rx),
        CloseReason::Framing(FramingError::MessageTooLarge {
            len: 10_000,
            max: 1024,
        })
    ));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::Framing(FramingError::MessageTooLarge {
            len: 10_000,
            max: 1024,
        })
    ));

    // 3. Encrypted frame received when no TLS session is installed.
    let enc_frame = Frame {
        channel: 0,
        kind: aap_core::framing::FrameKind::Single,
        control: false,
        encrypted: true,
        payload: Bytes::from_static(b"not-actually-tls"),
    };
    let no_tls_reader = ScriptedReader {
        data: enc_frame.encode().expect("encode").to_vec(),
        offset: 0,
        steps: Vec::new(),
        step_idx: 0,
    };
    let (handle, rx) = spawn_transport(
        no_tls_reader,
        SinkWriter,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");
    assert!(matches!(
        expect_single_closed(&rx),
        CloseReason::NoTlsSession
    ));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::NoTlsSession
    ));

    // 4. Encrypted frame received with tampered/garbage TLS record after handshake.
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa".into()).expect("rsa");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend");
    let mut server = backend.new_session(0).expect("session");
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "tamper-transport.test",
    );
    complete_handshake(server.as_mut(), &mut client);

    let mut ct = client_encrypt(&mut client, b"authenticated");
    *ct.last_mut().expect("non-empty ct") ^= 0xFF;
    let tampered_frame = Frame {
        channel: 0,
        kind: aap_core::framing::FrameKind::Single,
        control: false,
        encrypted: true,
        payload: Bytes::from(ct),
    };
    let tls = new_shared_tls();
    *tls.lock().expect("tls lock") = Some(server);

    let tampered_reader = ScriptedReader {
        data: tampered_frame.encode().expect("encode").to_vec(),
        offset: 0,
        steps: Vec::new(),
        step_idx: 0,
    };
    let (handle, rx) =
        spawn_transport(tampered_reader, SinkWriter, tls, TransportConfig::default())
            .expect("spawn");
    assert!(matches!(
        expect_single_closed(&rx),
        CloseReason::Tls(err) if matches!(*err, TlsError::Rustls(_))
    ));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::Tls(err) if matches!(*err, TlsError::Rustls(_))
    ));

    // 5. Encrypted frame received while TLS handshake is still in progress.
    let handshaking_tls = new_shared_tls();
    *handshaking_tls.lock().expect("tls lock") = Some(backend.new_session(0).expect("session"));
    let handshaking_reader = ScriptedReader {
        data: enc_frame.encode().expect("encode").to_vec(),
        offset: 0,
        steps: Vec::new(),
        step_idx: 0,
    };
    let (handle, rx) = spawn_transport(
        handshaking_reader,
        SinkWriter,
        handshaking_tls,
        TransportConfig::default(),
    )
    .expect("spawn");
    assert!(matches!(
        expect_single_closed(&rx),
        CloseReason::Tls(err) if matches!(*err, TlsError::HandshakeNotComplete)
    ));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::Tls(err) if matches!(*err, TlsError::HandshakeNotComplete)
    ));

    // 6. Poisoned SharedTls lock on reader returns CloseReason::LockPoisoned.
    let poisoned_tls = new_shared_tls();
    let tls_for_panic = Arc::clone(&poisoned_tls);
    let _ = thread::spawn(move || {
        let _guard = tls_for_panic.lock().expect("lock before panic");
        panic!("intentional poison");
    })
    .join();
    let poisoned_reader = ScriptedReader {
        data: enc_frame.encode().expect("encode").to_vec(),
        offset: 0,
        steps: Vec::new(),
        step_idx: 0,
    };
    let (handle, rx) = spawn_transport(
        poisoned_reader,
        SinkWriter,
        poisoned_tls,
        TransportConfig::default(),
    )
    .expect("spawn");
    assert!(matches!(
        expect_single_closed(&rx),
        CloseReason::LockPoisoned
    ));
    assert!(matches!(
        handle.join().expect("join"),
        CloseReason::LockPoisoned
    ));

    // 7. Dropping the TransportEvent receiver stops reader and closes writer queue.
    let plain_frame = Frame {
        channel: 0,
        kind: aap_core::framing::FrameKind::Single,
        control: false,
        encrypted: false,
        payload: Bytes::from_static(b"unobserved"),
    };
    let dropped_rx_reader = ScriptedReader {
        data: plain_frame.encode().expect("encode").to_vec(),
        offset: 0,
        steps: Vec::new(),
        step_idx: 0,
    };
    let (handle, rx) = spawn_transport(
        dropped_rx_reader,
        SinkWriter,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");
    let writer = handle.writer();
    drop(rx);
    let reason = handle.join().expect("join");
    assert!(
        matches!(reason, CloseReason::ReceiverDropped | CloseReason::Eof),
        "expected ReceiverDropped or Eof, got {reason:?}"
    );
    assert!(writer.is_closed());
}

#[cfg(unix)]
#[test]
fn writer_failure_emits_exactly_one_closed_event_even_when_reader_later_sees_eof() {
    let (transport_stream, peer_stream) = UnixStream::pair().expect("pair");
    let transport_reader = transport_stream.try_clone().expect("clone");

    let (handle, rx) = spawn_transport(
        transport_reader,
        transport_stream,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");

    // Sending an encrypted message with no TLS session fails the writer thread
    // immediately while the reader thread is still blocked on read().
    handle
        .writer()
        .send(OutgoingMessage {
            channel: 0,
            flags: MessageFlags::new(false, true),
            priority: Priority::Control,
            payload: Bytes::from_static(b"needs-tls"),
        })
        .expect("enqueue");

    let closed = expect_single_closed(&rx);
    assert!(matches!(
        closed,
        CloseReason::WriterFailed(ref err) if matches!(err.as_ref(), TransportError::NoTlsSession)
    ));
    assert!(handle.writer().is_closed());

    // Now unblock the reader by closing the peer side; join() must return the
    // original WriterFailed reason and no second Closed event can occur.
    drop(peer_stream);
    let joined = handle.join().expect("join");
    assert!(matches!(
        joined,
        CloseReason::WriterFailed(ref err) if matches!(err.as_ref(), TransportError::NoTlsSession)
    ));
}

#[test]
fn panicked_worker_thread_maps_to_error_on_join() {
    // Reader panics.
    struct PanickingReader;
    impl Read for PanickingReader {
        fn read(&mut self, _buf: &mut [u8]) -> io::Result<usize> {
            panic!("simulated reader panic");
        }
    }

    let (handle, _rx) = spawn_transport(
        PanickingReader,
        SinkWriter,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");
    let err = handle.join().expect_err("panicked reader must error");
    assert!(matches!(
        err,
        TransportError::ThreadPanicked { thread: "reader" }
    ));

    // Writer panics; reader unblocks once the writer has panicked.
    let (panicked_tx, panicked_rx) = mpsc::channel();
    struct WaitThenEofReader {
        rx: mpsc::Receiver<()>,
    }
    impl Read for WaitThenEofReader {
        fn read(&mut self, _buf: &mut [u8]) -> io::Result<usize> {
            let _ = self.rx.recv_timeout(TEST_TIMEOUT);
            Ok(0)
        }
    }
    struct PanickingWriter {
        tx: Mutex<Option<mpsc::Sender<()>>>,
    }
    impl Write for PanickingWriter {
        fn write(&mut self, _buf: &[u8]) -> io::Result<usize> {
            if let Some(tx) = self.tx.lock().expect("tx lock").take() {
                let _ = tx.send(());
            }
            panic!("simulated writer panic");
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    let (handle, _rx) = spawn_transport(
        WaitThenEofReader { rx: panicked_rx },
        PanickingWriter {
            tx: Mutex::new(Some(panicked_tx)),
        },
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn");
    handle
        .writer()
        .send(OutgoingMessage {
            channel: 0,
            flags: MessageFlags::default(),
            priority: Priority::Control,
            payload: Bytes::from_static(b"trigger-panic"),
        })
        .expect("enqueue");

    let err = handle.join().expect_err("panicked writer must error");
    assert!(matches!(
        err,
        TransportError::ThreadPanicked { thread: "writer" }
    ));
}

#[cfg(unix)]
#[test]
fn usb_accessory_fd_closes_once_after_join_and_peer_sees_eof() {
    // On a link that's dropped once the transport runs.
    let (link, mut peer_stream) = usb_stream_pair();
    let (handle, rx) = spawn_on(&link);
    drop(link);

    // Exchange one message in each direction across the single shared fd.
    handle
        .writer()
        .send(OutgoingMessage {
            channel: 0,
            flags: MessageFlags::default(),
            priority: Priority::Control,
            payload: Bytes::from_static(b"hello-from-usb-fd"),
        })
        .expect("send over usb fd");

    let mut peer_decoder = FrameDecoder::new();
    let mut peer_buf = [0u8; 256];
    let peer_frame = loop {
        if let Some(frame) = peer_decoder.next_frame().expect("decode") {
            break frame;
        }
        let n = peer_stream.read(&mut peer_buf).expect("peer read");
        assert!(n > 0, "unexpected EOF before message");
        peer_decoder.push(peer_buf.get(..n).expect("valid read slice"));
    };
    assert_eq!(peer_frame.payload, Bytes::from_static(b"hello-from-usb-fd"));

    let reply_wire = Frame {
        channel: 0,
        kind: aap_core::framing::FrameKind::Single,
        control: false,
        encrypted: false,
        payload: Bytes::from_static(b"hello-to-usb-fd"),
    }
    .encode()
    .expect("encode reply");
    peer_stream
        .write_all(&reply_wire)
        .expect("peer write reply");

    let got = expect_message(&rx);
    assert_eq!(got.payload, Bytes::from_static(b"hello-to-usb-fd"));

    // Shut down only the peer's write half so the transport reader sees EOF
    // while the peer's read half remains open to detect fd closure.
    peer_stream
        .shutdown(Shutdown::Write)
        .expect("peer shutdown write");

    assert!(matches!(expect_single_closed(&rx), CloseReason::Eof));
    handle.shutdown();

    let close_reason = handle.join().expect("join returns Ok");
    assert!(matches!(close_reason, CloseReason::Eof));
    // The link closes the fd before it tells anyone of the end.

    // Because no extra copy of the fd exists, the peer's still-open read
    // half must immediately observe EOF (0 bytes), not time out.
    let mut eof_buf = [0u8; 16];
    let n = peer_stream
        .read(&mut eof_buf)
        .expect("peer read after join must see EOF, not timeout");
    assert_eq!(
        n, 0,
        "peer socket must see EOF once transport fd closes after join()"
    );
}

/// The two ends of a pretend USB connection: a link on the phone's side, and
/// the head unit's. Datagrams, so that one write is one read, like a USB
/// transfer.
#[cfg(unix)]
fn usb_pair() -> (UsbLink, UnixDatagram) {
    let (phone, head_unit) = UnixDatagram::pair().expect("UnixDatagram::pair");
    head_unit
        .set_read_timeout(Some(TEST_TIMEOUT))
        .expect("head unit read timeout");
    (usb_link(phone), head_unit)
}

/// [`usb_pair`] for tests that look at when the phone's end closes, or write
/// more than a datagram holds.
#[cfg(unix)]
fn usb_stream_pair() -> (UsbLink, UnixStream) {
    let (phone, head_unit) = UnixStream::pair().expect("UnixStream::pair");
    head_unit
        .set_read_timeout(Some(TEST_TIMEOUT))
        .expect("head unit read timeout");
    (usb_link(phone), head_unit)
}

#[cfg(unix)]
fn usb_link(phone: impl Into<OwnedFd>) -> UsbLink {
    UsbLink::new(phone.into()).expect("UsbLink::new")
}

#[cfg(unix)]
fn spawn_on(link: &UsbLink) -> (TransportHandle, EventReceiver) {
    let (events, event_rx) = event_channel();
    let handle =
        Transport::spawn_on_link(link, new_shared_tls(), TransportConfig::default(), events)
            .expect("spawn_on_link");
    (handle, event_rx)
}

/// A plaintext message on the control channel in one frame.
#[cfg(unix)]
fn control_frame(payload: &'static [u8]) -> Bytes {
    Frame {
        channel: 0,
        kind: aap_core::framing::FrameKind::Single,
        control: false,
        encrypted: false,
        payload: Bytes::from_static(payload),
    }
    .encode()
    .expect("encode")
}

#[cfg(unix)]
fn control_message(payload: &'static [u8]) -> OutgoingMessage {
    OutgoingMessage {
        channel: 0,
        flags: MessageFlags::default(),
        priority: Priority::Control,
        payload: Bytes::from_static(payload),
    }
}

#[cfg(unix)]
const VERSION_REQUEST: &[u8] = &[0x00, 0x01, 0x00, 0x01, 0x00, 0x06];
#[cfg(unix)]
const SOMETHING_ELSE: &[u8] = &[0x00, 0x0b, 0x08, 0x2a];

#[cfg(unix)]
fn send(head_unit: &UnixDatagram, payload: &'static [u8]) {
    head_unit
        .send(&control_frame(payload))
        .expect("head unit send");
}

#[cfg(unix)]
fn expect_from_phone(head_unit: &UnixDatagram, payload: &'static [u8]) {
    let mut buf = [0u8; 256];
    let n = head_unit.recv(&mut buf).expect("head unit recv");
    assert_eq!(buf.get(..n), Some(control_frame(payload).as_ref()));
}

#[cfg(unix)]
#[test]
fn usb_link_carries_one_session_after_another_without_a_replug() {
    let (link, head_unit) = usb_pair();
    let (first, first_rx) = spawn_on(&link);
    send(&head_unit, VERSION_REQUEST);
    assert_eq!(expect_message(&first_rx).payload, VERSION_REQUEST);
    first
        .writer()
        .send(control_message(b"\x00\x02from the first"))
        .expect("send");
    expect_from_phone(&head_unit, b"\x00\x02from the first");

    // The head unit sends nothing and stays connected; join must not wait.
    let started = Instant::now();
    first.shutdown();
    assert!(matches!(first.join().expect("join"), CloseReason::Eof));
    assert!(started.elapsed() < TEST_TIMEOUT, "join waited for the peer");
    assert!(link.is_alive());

    // What was still on its way for the first session isn't for the second.
    send(&head_unit, SOMETHING_ELSE);
    let (second, second_rx) = spawn_on(&link);
    send(&head_unit, SOMETHING_ELSE);
    send(&head_unit, VERSION_REQUEST);
    assert_eq!(expect_message(&second_rx).payload, VERSION_REQUEST);
    send(&head_unit, SOMETHING_ELSE);
    assert_eq!(expect_message(&second_rx).payload, SOMETHING_ELSE);
    second
        .writer()
        .send(control_message(b"\x00\x02from the second"))
        .expect("send");
    expect_from_phone(&head_unit, b"\x00\x02from the second");
    second.shutdown();
    second.join().expect("join");
}

#[cfg(unix)]
#[test]
fn usb_link_ends_a_session_the_head_unit_gave_up_on() {
    let (link, head_unit) = usb_pair();
    let (first, first_rx) = spawn_on(&link);
    send(&head_unit, VERSION_REQUEST);
    send(&head_unit, SOMETHING_ELSE);
    assert_eq!(expect_message(&first_rx).payload, VERSION_REQUEST);
    assert_eq!(expect_message(&first_rx).payload, SOMETHING_ELSE);

    send(&head_unit, VERSION_REQUEST);
    assert!(matches!(
        expect_single_closed(&first_rx),
        CloseReason::StartedOver
    ));
    assert!(first.writer().is_closed());

    let (second, second_rx) = spawn_on(&link);
    assert_eq!(expect_message(&second_rx).payload, VERSION_REQUEST);
    second
        .writer()
        .send(control_message(b"\x00\x02answer"))
        .expect("send");
    expect_from_phone(&head_unit, b"\x00\x02answer");

    assert!(matches!(
        first.join().expect("join"),
        CloseReason::StartedOver
    ));
    second.shutdown();
    second.join().expect("join");
}

#[cfg(unix)]
#[test]
fn usb_link_lets_an_ended_session_say_goodbye_while_the_next_one_waits() {
    let (link, head_unit) = usb_pair();
    let (first, first_rx) = spawn_on(&link);
    send(&head_unit, VERSION_REQUEST);
    assert_eq!(expect_message(&first_rx).payload, VERSION_REQUEST);

    let (second, second_rx) = spawn_on(&link);
    first
        .writer()
        .send(control_message(b"\x00\x10goodbye"))
        .expect("send");
    expect_from_phone(&head_unit, b"\x00\x10goodbye");
    first.shutdown();
    first.join().expect("join");

    send(&head_unit, VERSION_REQUEST);
    assert_eq!(expect_message(&second_rx).payload, VERSION_REQUEST);
    second
        .writer()
        .send(control_message(b"\x00\x02hello again"))
        .expect("send");
    expect_from_phone(&head_unit, b"\x00\x02hello again");
    second.shutdown();
    second.join().expect("join");
}

/// A head unit that froze stops reading, so a write blocks. When it starts
/// over, it gets that frame whole, nothing more of the old session, and then
/// the new one's answer.
#[cfg(unix)]
#[test]
fn usb_link_never_mixes_frames_of_two_sessions() {
    const OLD_FRAMES: usize = 60;
    let (link, mut head_unit) = usb_stream_pair();
    let (old, old_rx) = spawn_on(&link);
    head_unit
        .write_all(&control_frame(VERSION_REQUEST))
        .expect("head unit write");
    assert_eq!(expect_message(&old_rx).payload, VERSION_REQUEST);
    for _ in 0..OLD_FRAMES {
        old.writer()
            .send(control_message(&[0xaa; 16_000]))
            .expect("queue");
    }

    let (new, new_rx) = spawn_on(&link);
    head_unit
        .write_all(&control_frame(VERSION_REQUEST))
        .expect("head unit write");
    assert_eq!(expect_message(&new_rx).payload, VERSION_REQUEST);
    new.writer()
        .send(control_message(b"\x00\x02answer"))
        .expect("send");

    let mut decoder = FrameDecoder::new();
    let mut buf = vec![0u8; 65_536];
    let mut old_frames = 0;
    loop {
        while let Some(frame) = decoder.next_frame().expect("only whole frames") {
            if frame.payload.as_ref() == b"\x00\x02answer" {
                assert!(old_frames < OLD_FRAMES, "the old session wasn't cut off");
                old.shutdown();
                old.join().expect("join");
                new.shutdown();
                new.join().expect("join");
                return;
            }
            assert_eq!(frame.payload.len(), 16_000);
            old_frames += 1;
        }
        let n = head_unit.read(&mut buf).expect("head unit read");
        assert!(n > 0, "unexpected EOF");
        decoder.push(buf.get(..n).expect("read length"));
    }
}

#[cfg(unix)]
#[test]
fn usb_link_ends_with_the_connection_and_a_waiting_session_hears_of_it() {
    let (link, mut head_unit) = usb_stream_pair();
    let (first, first_rx) = spawn_on(&link);
    head_unit
        .write_all(&control_frame(VERSION_REQUEST))
        .expect("head unit write");
    assert_eq!(expect_message(&first_rx).payload, VERSION_REQUEST);
    first.shutdown();
    first.join().expect("join");

    let (waiting, waiting_rx) = spawn_on(&link);
    head_unit.shutdown(Shutdown::Write).expect("unplug");
    assert!(matches!(
        expect_single_closed(&waiting_rx),
        CloseReason::Eof
    ));
    assert!(!link.is_alive());
    // The fd is closed as well, so the accessory could be opened again.
    assert_eq!(head_unit.read(&mut [0u8; 16]).expect("read"), 0);
    waiting.join().expect("join");

    let err = Transport::spawn_on_link(
        &link,
        new_shared_tls(),
        TransportConfig::default(),
        event_channel().0,
    )
    .expect_err("no session on a dead link");
    assert!(matches!(err, TransportError::Io(_)), "{err:?}");
}

#[cfg(unix)]
#[test]
fn usb_link_closes_the_fd_once_nobody_needs_it() {
    // Closed as soon as read() returns: when the head unit sends something ...
    let (link, mut head_unit) = usb_stream_pair();
    let (only, _rx) = spawn_on(&link);
    drop(link);
    only.shutdown();
    only.join().expect("join");
    head_unit
        .write_all(&control_frame(VERSION_REQUEST))
        .expect("head unit write");
    assert_eq!(head_unit.read(&mut [0u8; 16]).expect("read"), 0);

    // ... or is unplugged, even if no session ever ran.
    let (link, mut head_unit) = usb_stream_pair();
    assert!(link.is_alive());
    head_unit.shutdown(Shutdown::Write).expect("unplug");
    assert_eq!(head_unit.read(&mut [0u8; 16]).expect("read"), 0);
    let started = Instant::now();
    while link.is_alive() {
        assert!(
            started.elapsed() < TEST_TIMEOUT,
            "the link never heard of it"
        );
        thread::yield_now();
    }
}

#[test]
fn spawn_with_closer_runs_closer_once_and_unblocks_reader() {
    use std::net::{Shutdown as TcpShutdown, TcpListener, TcpStream};
    use std::sync::atomic::{AtomicUsize, Ordering};

    let listener = TcpListener::bind("127.0.0.1:0").expect("bind port 0");
    let addr = listener.local_addr().expect("local_addr");
    let peer = TcpStream::connect(addr).expect("connect peer");
    let (server, _) = listener.accept().expect("accept");

    let reader = server.try_clone().expect("clone reader");
    let closer_stream = server.try_clone().expect("clone closer");
    let closer_calls = Arc::new(AtomicUsize::new(0));
    let closer_calls_ref = Arc::clone(&closer_calls);

    let (events, rx) = event_channel();
    let handle = Transport::spawn_with_closer(
        reader,
        server,
        new_shared_tls(),
        TransportConfig::default(),
        Box::new(move || {
            closer_calls_ref.fetch_add(1, Ordering::SeqCst);
            let _ = closer_stream.shutdown(TcpShutdown::Both);
        }),
        events,
    )
    .expect("spawn_with_closer");

    // Calling shutdown() twice must invoke the closer exactly once.
    handle.shutdown();
    handle.shutdown();
    assert_eq!(closer_calls.load(Ordering::SeqCst), 1);

    let (done_tx, done_rx) = mpsc::channel();
    let joiner = thread::spawn(move || {
        let res = handle.join();
        let _ = done_tx.send(res);
    });

    let join_res = done_rx
        .recv_timeout(Duration::from_secs(2))
        .expect("join must complete promptly after shutdown runs closer");
    assert!(join_res.is_ok(), "expected clean join, got {join_res:?}");
    joiner.join().expect("joiner thread finished");
    let _ = expect_single_closed(&rx);
    drop(peer);
}

#[test]
fn spawn_tcp_shutdown_unblocks_reader_while_peer_stays_open() {
    use std::net::{TcpListener, TcpStream};

    let listener = TcpListener::bind("127.0.0.1:0").expect("bind port 0");
    let addr = listener.local_addr().expect("local_addr");
    let peer = TcpStream::connect(addr).expect("connect peer");
    let (server, _) = listener.accept().expect("accept");

    let (events, rx) = event_channel();
    let handle = Transport::spawn_tcp(server, new_shared_tls(), TransportConfig::default(), events)
        .expect("spawn_tcp");

    handle.shutdown();

    let (done_tx, done_rx) = mpsc::channel();
    let joiner = thread::spawn(move || {
        let res = handle.join();
        let _ = done_tx.send(res);
    });

    let join_res = done_rx
        .recv_timeout(Duration::from_secs(2))
        .expect("spawn_tcp join must complete promptly while peer keeps socket open");
    assert!(join_res.is_ok(), "expected clean join, got {join_res:?}");
    joiner.join().expect("joiner thread finished");
    let _ = expect_single_closed(&rx);

    // Peer stays open until after join() completes.
    drop(peer);
}

/// A head unit that never stops sending.
struct FloodReader {
    frame: Bytes,
}

impl Read for FloodReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.frame.len().min(buf.len());
        buf[..n].copy_from_slice(&self.frame[..n]);
        Ok(n)
    }
}

#[test]
fn a_flood_nobody_reads_does_not_fill_memory_or_block_shutdown() {
    const PAYLOAD: usize = 8 * 1024;
    let frame = Frame {
        channel: 0,
        kind: aap_core::framing::FrameKind::Single,
        control: false,
        encrypted: false,
        payload: Bytes::from(vec![0; PAYLOAD]),
    };
    let reader = FloodReader {
        frame: frame.encode().expect("encode"),
    };
    let (handle, rx) = spawn_transport(
        reader,
        SinkWriter,
        new_shared_tls(),
        TransportConfig::default(),
    )
    .expect("spawn transport");

    // Without a limit this would be gigabytes by now.
    thread::sleep(Duration::from_millis(300));
    handle.shutdown();
    let reason = handle.join().expect("join while messages are waiting");
    assert!(matches!(reason, CloseReason::ReceiverDropped), "{reason}");

    let mut waiting = 0;
    while let TransportEvent::Message(msg) = recv_event(&rx) {
        waiting += msg.payload.len();
    }
    assert!(waiting <= 2 * 1024 * 1024, "{waiting} bytes were waiting");
    assert!(waiting >= PAYLOAD);
}
