//! Unit and integration tests for `aap_core::writer` (the single writer and
//! per-priority bounded plaintext queues).

mod common;

use std::io::{self, Write};
use std::sync::{Arc, Condvar, Mutex, mpsc};
use std::thread;
use std::time::Duration;

use bytes::Bytes;

use aap_core::error::{Error, TlsError, TransportError};
use aap_core::framing::{
    DEFAULT_MAX_FRAGMENT_SIZE, Frame, FrameDecoder, FrameKind, MessageFlags, Reassembler,
};
use aap_core::tls::TlsBackend;
use aap_core::tls::rustls_backend::{PhoneIdentity, RustlsBackend};
use aap_core::transport::new_shared_tls;
use aap_core::writer::{OutgoingMessage, Priority, QueueLimits, WriterHandle, WriterQueue};

use common::{
    RSA_V1_CERT, RSA_V1_KEY, TestV1CertVerifier, client_decrypt, complete_handshake,
    make_tls12_client, parse_first_cert_der,
};

const TEST_TIMEOUT: Duration = Duration::from_secs(5);

/// Recording `Write` mock that stores each `write()` call separately so tests
/// can assert exact per-frame write boundaries (one encoded frame per write).
#[derive(Debug, Clone)]
struct RecordingWriter {
    writes: Arc<Mutex<Vec<Vec<u8>>>>,
    notify: Arc<Condvar>,
}

impl RecordingWriter {
    fn new() -> Self {
        Self {
            writes: Arc::new(Mutex::new(Vec::new())),
            notify: Arc::new(Condvar::new()),
        }
    }

    fn wait_for_writes(&self, expected: usize) -> Vec<Vec<u8>> {
        let mut guard = self.writes.lock().expect("recording lock");
        let deadline = std::time::Instant::now() + TEST_TIMEOUT;
        while guard.len() < expected {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            assert!(
                !remaining.is_zero(),
                "timed out waiting for {expected} writes (got {})",
                guard.len()
            );
            let (next_guard, wait_res) = self
                .notify
                .wait_timeout(guard, remaining)
                .expect("recording condvar wait");
            guard = next_guard;
            if wait_res.timed_out() && guard.len() < expected {
                panic!(
                    "timed out waiting for {expected} writes (got {})",
                    guard.len()
                );
            }
        }
        guard.clone()
    }

    fn snapshot(&self) -> Vec<Vec<u8>> {
        self.writes.lock().expect("recording lock").clone()
    }
}

impl Write for RecordingWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let mut guard = self.writes.lock().expect("recording lock");
        guard.push(buf.to_vec());
        self.notify.notify_all();
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

/// Decodes a single recorded `write()` buffer and asserts it holds **exactly**
/// one encoded AAP frame with zero trailing bytes.
fn decode_single_write_frame(write_buf: &[u8]) -> Frame {
    let mut decoder = FrameDecoder::new();
    decoder.push(write_buf);
    let frame = decoder
        .next_frame()
        .expect("recorded write is a valid frame")
        .expect("recorded write contains a complete frame");
    assert_eq!(
        decoder.buffered_len(),
        0,
        "each write() call must hold exactly one encoded frame with no trailing bytes"
    );
    assert_eq!(
        decoder.next_frame().expect("no second frame"),
        None,
        "each write() call must not coalesce multiple frames"
    );
    frame
}

fn plain_msg(channel: u8, priority: Priority, payload: impl Into<Bytes>) -> OutgoingMessage {
    OutgoingMessage {
        channel,
        flags: MessageFlags::new(false, false),
        priority,
        payload: payload.into(),
    }
}

#[test]
fn writer_handle_is_clone_send_sync() {
    fn assert_traits<T: Clone + Send + Sync>() {}
    assert_traits::<WriterHandle>();
}

#[test]
fn one_frame_per_write_and_40kb_message_splits_into_first_middle_last() {
    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    let recorder = RecordingWriter::new();
    let tls = new_shared_tls();

    // Small single-frame message followed by a 40 KB (40,960 bytes) message.
    let small_payload = Bytes::from_static(b"\x00\x01hello");
    let big_len = 40 * 1024;
    let big_payload = Bytes::from(
        (0..big_len)
            .map(|i| u8::try_from(i % 251).expect("modulo fits in u8"))
            .collect::<Vec<u8>>(),
    );

    handle
        .send(plain_msg(0, Priority::Control, small_payload.clone()))
        .expect("enqueue small");
    handle
        .send(plain_msg(3, Priority::Video, big_payload.clone()))
        .expect("enqueue 40KB");

    let writer_mock = recorder.clone();
    let thread = thread::spawn(move || queue.run(writer_mock, tls));

    // 1 Single frame + 3 fragments (16384 + 16384 + 8192 = 40960).
    let writes = recorder.wait_for_writes(4);
    handle.close();
    thread
        .join()
        .expect("writer thread joined")
        .expect("writer exited cleanly");

    assert_eq!(writes.len(), 4);

    let f0 = decode_single_write_frame(writes.first().expect("write 0"));
    assert_eq!(f0.channel, 0);
    assert_eq!(f0.kind, FrameKind::Single);
    assert!(!f0.encrypted);
    assert_eq!(f0.payload, small_payload);

    let f1 = decode_single_write_frame(writes.get(1).expect("write 1"));
    let f2 = decode_single_write_frame(writes.get(2).expect("write 2"));
    let f3 = decode_single_write_frame(writes.get(3).expect("write 3"));

    assert_eq!(f1.channel, 3);
    assert_eq!(
        f1.kind,
        FrameKind::First {
            total_len: u32::try_from(big_len).expect("40KB fits in u32"),
        }
    );
    assert_eq!(f1.payload.len(), DEFAULT_MAX_FRAGMENT_SIZE);

    assert_eq!(f2.channel, 3);
    assert_eq!(f2.kind, FrameKind::Middle);
    assert_eq!(f2.payload.len(), DEFAULT_MAX_FRAGMENT_SIZE);

    assert_eq!(f3.channel, 3);
    assert_eq!(f3.kind, FrameKind::Last);
    assert_eq!(f3.payload.len(), big_len - 2 * DEFAULT_MAX_FRAGMENT_SIZE);

    // Reassembling the three recorded frames must recover the exact 40 KB message.
    let mut reassembler = Reassembler::default();
    assert_eq!(reassembler.push(f1).expect("push first"), None);
    assert_eq!(reassembler.push(f2).expect("push middle"), None);
    let reassembled = reassembler
        .push(f3)
        .expect("push last")
        .expect("complete message");
    assert_eq!(reassembled.channel, 3);
    assert_eq!(reassembled.payload, big_payload);
}

#[test]
fn strict_priority_order_and_fifo_within_each_priority() {
    let queue = WriterQueue::new(QueueLimits::uniform(16));
    let handle = queue.handle();
    let recorder = RecordingWriter::new();
    let tls = new_shared_tls();

    // Enqueue all priorities in interleaved/reverse order BEFORE starting the
    // writer thread so scheduling order is 100% deterministic.
    let inputs = [
        (Priority::Video, b"video-1".as_slice()),
        (Priority::Audio, b"audio-1".as_slice()),
        (Priority::Video, b"video-2".as_slice()),
        (Priority::Input, b"input-1".as_slice()),
        (Priority::Control, b"ctrl-1".as_slice()),
        (Priority::Audio, b"audio-2".as_slice()),
        (Priority::Input, b"input-2".as_slice()),
        (Priority::Control, b"ctrl-2".as_slice()),
        (Priority::Video, b"video-3".as_slice()),
        (Priority::Control, b"ctrl-3".as_slice()),
    ];
    for (priority, body) in inputs {
        handle
            .send(plain_msg(1, priority, Bytes::copy_from_slice(body)))
            .expect("enqueue");
    }

    let writer_mock = recorder.clone();
    let thread = thread::spawn(move || queue.run(writer_mock, tls));

    let writes = recorder.wait_for_writes(inputs.len());
    handle.close();
    thread
        .join()
        .expect("writer thread joined")
        .expect("writer exited cleanly");

    let actual: Vec<Bytes> = writes
        .iter()
        .map(|w| decode_single_write_frame(w).payload)
        .collect();
    let expected: Vec<Bytes> = [
        b"ctrl-1".as_slice(),
        b"ctrl-2",
        b"ctrl-3",
        b"input-1",
        b"input-2",
        b"audio-1",
        b"audio-2",
        b"video-1",
        b"video-2",
        b"video-3",
    ]
    .into_iter()
    .map(Bytes::from_static)
    .collect();

    assert_eq!(actual, expected);
}

#[test]
fn fragments_of_in_flight_message_never_interleave_and_finish_on_close() {
    /// Mock writer that pauses right after writing the first fragment so the
    /// test can enqueue a higher-priority message and call `close()` while the
    /// multi-fragment message is mid-flight.
    struct PauseAfterFirstWrite {
        writes: Arc<Mutex<Vec<Vec<u8>>>>,
        first_written_tx: Option<mpsc::Sender<()>>,
        resume_rx: Option<mpsc::Receiver<()>>,
    }

    impl Write for PauseAfterFirstWrite {
        fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
            self.writes.lock().expect("writes lock").push(buf.to_vec());
            if let Some(tx) = self.first_written_tx.take() {
                let _ = tx.send(());
                if let Some(rx) = self.resume_rx.take() {
                    let _ = rx.recv_timeout(TEST_TIMEOUT);
                }
            }
            Ok(buf.len())
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    // Part A: higher-priority Control arriving mid-message must wait until all
    // fragments of the in-flight 40 KB Video message finish.
    {
        let queue = WriterQueue::new(QueueLimits::default());
        let handle = queue.handle();
        let writes = Arc::new(Mutex::new(Vec::new()));
        let (first_tx, first_rx) = mpsc::channel();
        let (resume_tx, resume_rx) = mpsc::channel();
        let mock = PauseAfterFirstWrite {
            writes: Arc::clone(&writes),
            first_written_tx: Some(first_tx),
            resume_rx: Some(resume_rx),
        };

        let big_video = Bytes::from(vec![0xABu8; 40 * 1024]);
        handle
            .send(plain_msg(3, Priority::Video, big_video))
            .expect("enqueue 40KB video");

        let tls = new_shared_tls();
        let thread = thread::spawn(move || queue.run(mock, tls));

        first_rx
            .recv_timeout(TEST_TIMEOUT)
            .expect("first fragment written");

        // Enqueue high-priority Control while Video is between fragment 0 and 1.
        handle
            .send(plain_msg(0, Priority::Control, Bytes::from_static(b"ctrl")))
            .expect("enqueue control");
        resume_tx.send(()).expect("resume writer");

        // Wait until all 4 frames (First, Middle, Last, Single) are written.
        let deadline = std::time::Instant::now() + TEST_TIMEOUT;
        while writes.lock().expect("writes lock").len() < 4 {
            assert!(
                std::time::Instant::now() < deadline,
                "timed out waiting for 4 writes"
            );
            thread::sleep(Duration::from_millis(5));
        }

        handle.close();
        thread
            .join()
            .expect("writer thread joined")
            .expect("writer exited cleanly");

        let recorded = writes.lock().expect("writes lock").clone();
        assert_eq!(recorded.len(), 4);
        assert!(matches!(
            decode_single_write_frame(recorded.first().expect("0")).kind,
            FrameKind::First { .. }
        ));
        assert_eq!(
            decode_single_write_frame(recorded.get(1).expect("1")).kind,
            FrameKind::Middle
        );
        assert_eq!(
            decode_single_write_frame(recorded.get(2).expect("2")).kind,
            FrameKind::Last
        );
        let ctrl = decode_single_write_frame(recorded.get(3).expect("3"));
        assert_eq!(ctrl.kind, FrameKind::Single);
        assert_eq!(ctrl.payload, Bytes::from_static(b"ctrl"));
    }

    // Part B: calling `close()` mid-message lets all fragments of the in-flight
    // message finish, then drops remaining queued messages and exits cleanly.
    {
        let queue = WriterQueue::new(QueueLimits::default());
        let handle = queue.handle();
        let writes = Arc::new(Mutex::new(Vec::new()));
        let (first_tx, first_rx) = mpsc::channel();
        let (resume_tx, resume_rx) = mpsc::channel();
        let mock = PauseAfterFirstWrite {
            writes: Arc::clone(&writes),
            first_written_tx: Some(first_tx),
            resume_rx: Some(resume_rx),
        };

        handle
            .send(plain_msg(
                3,
                Priority::Video,
                Bytes::from(vec![0xCDu8; 40 * 1024]),
            ))
            .expect("enqueue in-flight 40KB");

        let tls = new_shared_tls();
        let thread = thread::spawn(move || queue.run(mock, tls));

        first_rx
            .recv_timeout(TEST_TIMEOUT)
            .expect("first fragment written");

        // Queue two more messages, then close while Video is still mid-flight.
        handle
            .send(plain_msg(
                0,
                Priority::Control,
                Bytes::from_static(b"drop-1"),
            ))
            .expect("enqueue queued 1");
        handle
            .send(plain_msg(2, Priority::Audio, Bytes::from_static(b"drop-2")))
            .expect("enqueue queued 2");
        handle.close();
        resume_tx.send(()).expect("resume writer");

        thread
            .join()
            .expect("writer thread joined")
            .expect("writer exited cleanly");

        let recorded = writes.lock().expect("writes lock").clone();
        // Exactly the 3 fragments of the in-flight Video message; the 2 queued
        // messages after close were dropped.
        assert_eq!(recorded.len(), 3);
        assert!(matches!(
            decode_single_write_frame(recorded.first().expect("0")).kind,
            FrameKind::First { .. }
        ));
        assert_eq!(
            decode_single_write_frame(recorded.get(1).expect("1")).kind,
            FrameKind::Middle
        );
        assert_eq!(
            decode_single_write_frame(recorded.get(2).expect("2")).kind,
            FrameKind::Last
        );
    }
}

#[test]
fn queue_full_at_cap_and_closed_after_close() {
    let limits = QueueLimits {
        control: 2,
        input: 1,
        audio: 1,
        video: 2,
    };
    let queue = WriterQueue::new(limits);
    let handle = queue.handle();

    // Fill Control to cap (2).
    handle
        .send(plain_msg(0, Priority::Control, b"c1".as_slice()))
        .expect("c1");
    handle
        .send(plain_msg(0, Priority::Control, b"c2".as_slice()))
        .expect("c2");
    let err = handle
        .send(plain_msg(0, Priority::Control, b"c3".as_slice()))
        .expect_err("control queue full");
    assert!(matches!(
        err,
        TransportError::QueueFull {
            priority: Priority::Control
        }
    ));

    // Other priorities are unaffected by Control being full.
    handle
        .send(plain_msg(1, Priority::Input, b"i1".as_slice()))
        .expect("i1");
    assert!(matches!(
        handle.send(plain_msg(1, Priority::Input, b"i2".as_slice())),
        Err(TransportError::QueueFull {
            priority: Priority::Input
        })
    ));

    handle
        .send(plain_msg(2, Priority::Audio, b"a1".as_slice()))
        .expect("a1");
    assert!(matches!(
        handle.send(plain_msg(2, Priority::Audio, b"a2".as_slice())),
        Err(TransportError::QueueFull {
            priority: Priority::Audio
        })
    ));

    handle
        .send(plain_msg(3, Priority::Video, b"v1".as_slice()))
        .expect("v1");
    handle
        .send(plain_msg(3, Priority::Video, b"v2".as_slice()))
        .expect("v2");
    assert!(matches!(
        handle.send(plain_msg(3, Priority::Video, b"v3".as_slice())),
        Err(TransportError::QueueFull {
            priority: Priority::Video
        })
    ));

    // Close queue: subsequent sends return Closed, even on previously full lanes.
    assert!(!handle.is_closed());
    handle.close();
    assert!(handle.is_closed());

    for priority in Priority::ALL {
        assert!(matches!(
            handle.send(plain_msg(0, priority, b"after-close".as_slice())),
            Err(TransportError::Closed)
        ));
    }

    // Running an already-closed queue exits cleanly without writing anything.
    let recorder = RecordingWriter::new();
    queue
        .run(recorder.clone(), new_shared_tls())
        .expect("closed queue exits Ok");
    assert!(recorder.snapshot().is_empty());

    // Top-level Error wraps TransportError via #[from].
    let top: Error = TransportError::Closed.into();
    assert!(matches!(top, Error::Transport(TransportError::Closed)));
}

#[test]
fn encrypted_message_without_tls_session_or_during_handshake_returns_error() {
    // Case 1: no TLS session installed (`None`).
    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    let recorder = RecordingWriter::new();
    let tls = new_shared_tls();

    handle
        .send(OutgoingMessage {
            channel: 0,
            flags: MessageFlags::new(false, true),
            priority: Priority::Control,
            payload: Bytes::from_static(b"secret"),
        })
        .expect("enqueue encrypted");

    let err = queue
        .run(recorder.clone(), tls)
        .expect_err("encrypted message without TLS must error");
    assert!(matches!(err, TransportError::NoTlsSession));
    assert!(recorder.snapshot().is_empty());
    assert!(handle.is_closed());
    assert!(matches!(
        handle.send(plain_msg(0, Priority::Control, b"later".as_slice())),
        Err(TransportError::Closed)
    ));

    // Case 2: TLS session installed, but handshake still in progress.
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa".into()).expect("rsa");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend");
    let handshaking_session = backend.new_session(0).expect("session");
    let tls = new_shared_tls();
    *tls.lock().expect("tls lock") = Some(handshaking_session);

    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    let recorder = RecordingWriter::new();

    handle
        .send(OutgoingMessage {
            channel: 0,
            flags: MessageFlags::new(false, true),
            priority: Priority::Control,
            payload: Bytes::from_static(b"too-early"),
        })
        .expect("enqueue encrypted");

    let err = queue
        .run(recorder.clone(), tls)
        .expect_err("encrypted message before handshake finishes must error");
    assert!(matches!(
        err,
        TransportError::Tls(TlsError::HandshakeNotComplete)
    ));
    assert!(recorder.snapshot().is_empty());
    assert!(handle.is_closed());
}

#[test]
fn poisoned_tls_lock_returns_error_not_panic() {
    let tls = new_shared_tls();
    let tls_for_panic = Arc::clone(&tls);
    let _ = thread::spawn(move || {
        let _guard = tls_for_panic.lock().expect("lock before panic");
        panic!("intentional poison");
    })
    .join();

    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    let recorder = RecordingWriter::new();

    handle
        .send(OutgoingMessage {
            channel: 0,
            flags: MessageFlags::new(false, true),
            priority: Priority::Control,
            payload: Bytes::from_static(b"secret"),
        })
        .expect("enqueue");

    let err = queue
        .run(recorder.clone(), tls)
        .expect_err("poisoned TLS lock must error");
    assert!(matches!(err, TransportError::LockPoisoned));
    assert!(handle.is_closed());
    assert!(recorder.snapshot().is_empty());
}

#[test]
fn write_error_closes_queue_and_stops_writer() {
    struct FailingWriter;
    impl Write for FailingWriter {
        fn write(&mut self, _buf: &[u8]) -> io::Result<usize> {
            Err(io::Error::new(io::ErrorKind::BrokenPipe, "broken pipe"))
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    handle
        .send(plain_msg(0, Priority::Control, b"one".as_slice()))
        .expect("enqueue 1");
    handle
        .send(plain_msg(0, Priority::Control, b"two".as_slice()))
        .expect("enqueue 2");

    let err = queue
        .run(FailingWriter, new_shared_tls())
        .expect_err("write error must fail writer");
    assert!(matches!(
        err,
        TransportError::Io(ref io_err) if io_err.kind() == io::ErrorKind::BrokenPipe
    ));
    assert!(handle.is_closed());
    assert!(matches!(
        handle.send(plain_msg(0, Priority::Control, b"three".as_slice())),
        Err(TransportError::Closed)
    ));
}

#[test]
fn encrypted_40kb_message_encrypts_per_fragment_and_keeps_plaintext_total_len() {
    let rsa = PhoneIdentity::from_pem(RSA_V1_CERT, RSA_V1_KEY, "rsa".into()).expect("rsa");
    let backend = RustlsBackend::new(vec![rsa]).expect("backend");
    let mut server = backend.new_session(0).expect("session");
    let mut client = make_tls12_client(
        TestV1CertVerifier::accepting(parse_first_cert_der(RSA_V1_CERT)),
        "writer-enc.test",
    );
    complete_handshake(server.as_mut(), &mut client);

    let tls = new_shared_tls();
    *tls.lock().expect("tls lock") = Some(server);

    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    let recorder = RecordingWriter::new();

    let plaintext_len = 40 * 1024;
    let plaintext = Bytes::from(
        (0..plaintext_len)
            .map(|i| u8::try_from((i * 7 + 3) % 256).expect("byte"))
            .collect::<Vec<u8>>(),
    );

    handle
        .send(OutgoingMessage {
            channel: 3,
            flags: MessageFlags::new(false, true),
            priority: Priority::Video,
            payload: plaintext.clone(),
        })
        .expect("enqueue encrypted 40KB");

    let writer_mock = recorder.clone();
    let thread = thread::spawn(move || queue.run(writer_mock, tls));

    let writes = recorder.wait_for_writes(3);
    handle.close();
    thread
        .join()
        .expect("writer joined")
        .expect("writer exited cleanly");

    assert_eq!(writes.len(), 3);

    let mut reassembler = Reassembler::default();
    let mut completed = None;
    for (idx, wire) in writes.iter().enumerate() {
        let frame = decode_single_write_frame(wire);
        assert!(frame.encrypted);
        assert_eq!(frame.channel, 3);
        match idx {
            0 => assert_eq!(
                frame.kind,
                FrameKind::First {
                    total_len: u32::try_from(plaintext_len).expect("fits in u32"),
                }
            ),
            1 => assert_eq!(frame.kind, FrameKind::Middle),
            2 => assert_eq!(frame.kind, FrameKind::Last),
            _ => unreachable!(),
        }

        // Ciphertext must differ from plaintext and decrypt cleanly in order.
        let decrypted = client_decrypt(&mut client, &frame.payload).expect("client decrypt");
        assert_ne!(frame.payload.as_ref(), decrypted.as_slice());

        let decrypted_frame = Frame {
            payload: Bytes::from(decrypted),
            ..frame
        };
        if let Some(msg) = reassembler.push(decrypted_frame).expect("reassemble") {
            completed = Some(msg);
        }
    }

    let msg = completed.expect("reassembled encrypted 40KB message");
    assert_eq!(msg.channel, 3);
    assert!(msg.flags.encrypted);
    assert_eq!(msg.payload, plaintext);
}

#[test]
fn writer_flush_waits_for_completion_and_times_out_when_stalled() {
    // 1. Flush waits until queued messages have actually been written before close().
    let queue = WriterQueue::new(QueueLimits::default());
    let handle = queue.handle();
    let recorder = RecordingWriter::new();
    let tls = new_shared_tls();

    let writer_mock = recorder.clone();
    let thread = thread::spawn(move || queue.run(writer_mock, tls));

    handle
        .send(plain_msg(0, Priority::Control, b"final-reply".as_slice()))
        .expect("enqueue");
    assert!(
        handle.flush(TEST_TIMEOUT),
        "flush must succeed once writer finishes message"
    );
    handle.close();
    thread
        .join()
        .expect("writer joined")
        .expect("writer exited cleanly");

    let writes = recorder.snapshot();
    assert_eq!(writes.len(), 1);
    assert_eq!(
        decode_single_write_frame(writes.first().expect("write 0")).payload,
        Bytes::from_static(b"final-reply")
    );

    // 2. Flush returns false on timeout when no consumer drains the queue.
    let stalled_queue = WriterQueue::new(QueueLimits::default());
    let stalled_handle = stalled_queue.handle();
    stalled_handle
        .send(plain_msg(0, Priority::Control, b"stuck".as_slice()))
        .expect("enqueue");
    assert!(!stalled_handle.flush(Duration::from_millis(20)));
    stalled_handle.close();
    assert!(stalled_handle.flush(Duration::from_millis(20)));
}

#[test]
fn ensure_video_limit_raises_cap_and_never_lowers_it() {
    let queue = WriterQueue::new(QueueLimits {
        control: 2,
        input: 2,
        audio: 2,
        video: 2,
    });
    let handle = queue.handle();

    handle
        .send(plain_msg(3, Priority::Video, b"v1".as_slice()))
        .expect("v1");
    handle
        .send(plain_msg(3, Priority::Video, b"v2".as_slice()))
        .expect("v2");
    assert!(matches!(
        handle.send(plain_msg(3, Priority::Video, b"v3".as_slice())),
        Err(TransportError::QueueFull {
            priority: Priority::Video
        })
    ));

    // Raise limit to 4 -> two more frames fit; asking for a smaller cap (1) is a no-op.
    handle.ensure_video_limit(4);
    handle.ensure_video_limit(1);
    handle
        .send(plain_msg(3, Priority::Video, b"v3".as_slice()))
        .expect("v3");
    handle
        .send(plain_msg(3, Priority::Video, b"v4".as_slice()))
        .expect("v4");
    assert!(matches!(
        handle.send(plain_msg(3, Priority::Video, b"v5".as_slice())),
        Err(TransportError::QueueFull {
            priority: Priority::Video
        })
    ));
}
