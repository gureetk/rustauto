//! Blocking transport and USB accessory file descriptor ownership.
//!
//! Kernel facts this design depends on (`drivers/usb/gadget/function/f_accessory.c`):
//! - The accessory device has no `poll` handler, so epoll/tokio `AsyncFd`
//!   can't drive it. We use two blocking OS threads: one reader and one writer.
//! - One `read()` returns at most 16,384 bytes (the driver's request buffer
//!   size). The reader reads 16 KB chunks into a [`FrameDecoder`] because
//!   frames can span reads and a single read can contain multiple frames.
//! - A second `open()` fails with `EBUSY` until the last copy of the fd is
//!   closed and `release()` runs. Kotlin must hand over the fd via
//!   `ParcelFileDescriptor.detachFd()` on the original (never
//!   `dup().detachFd()`), making Rust the sole owner.
//! - A blocked `read()` cannot be interrupted portably. On USB accessory fds,
//!   unplugging the cable causes `read()` to fail with `ENODEV`. Socket callers
//!   (such as tests or Wi-Fi/TCP transports) can shut down the socket to
//!   unblock the reader thread.

use std::fmt;
#[cfg(unix)]
use std::fs::File;
use std::io::{self, Read, Write};
use std::net::{Shutdown, TcpStream};
#[cfg(unix)]
use std::os::fd::OwnedFd;
use std::sync::{Arc, Mutex, PoisonError, mpsc};
use std::thread::{self, JoinHandle};

use bytes::Bytes;

use crate::error::{FramingError, TlsError, TransportError};
use crate::framing::{self, Frame, FrameDecoder, Message, Reassembler};
use crate::tls::TlsSession;
use crate::writer::{QueueLimits, WriterHandle, WriterQueue};

/// Read buffer size in bytes (16 KB), matching the kernel USB accessory
/// request buffer (`f_accessory.c`).
pub const READ_BUF_SIZE: usize = framing::DEFAULT_MAX_FRAGMENT_SIZE;

/// Linux/Android `ENODEV` ("No such device") errno.
///
/// The USB accessory kernel driver fails blocked reads with `ENODEV` after
/// cable unplug. Defined directly here to avoid adding a `libc` dependency.
#[cfg(any(target_os = "linux", target_os = "android"))]
const ENODEV: i32 = 19;

/// Shared TLS session slot installed by the session layer when the handshake
/// starts and accessed by both the reader and writer threads.
///
/// Both threads lock this slot only around `encrypt()` / `decrypt()` calls
/// (never across blocking I/O) and treat a poisoned lock as an error rather
/// than panicking.
pub type SharedTls = Arc<Mutex<Option<Box<dyn TlsSession>>>>;

/// Creates an empty [`SharedTls`] slot (no TLS session installed yet).
#[must_use]
pub fn new_shared_tls() -> SharedTls {
    Arc::new(Mutex::new(None))
}

/// Configuration for a [`Transport`] instance.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TransportConfig {
    /// Per-priority capacity limits for the outgoing writer queue.
    pub queue_limits: QueueLimits,
    /// Maximum incoming reassembled message size in bytes.
    pub max_message_size: usize,
}

impl Default for TransportConfig {
    fn default() -> Self {
        Self {
            queue_limits: QueueLimits::default(),
            max_message_size: framing::DEFAULT_MAX_MESSAGE_SIZE,
        }
    }
}

/// Reason a [`Transport`] stopped.
#[derive(Debug)]
pub enum CloseReason {
    /// The peer cleanly closed the stream (EOF on read).
    Eof,
    /// The USB accessory was disconnected (`ENODEV`).
    Disconnected,
    /// An underlying reader I/O error occurred (including `EIO`).
    Io {
        /// OS I/O error kind.
        kind: io::ErrorKind,
        /// Human-readable OS error message.
        message: String,
    },
    /// The peer sent malformed, oversized, or out-of-order AAP frames.
    Framing(FramingError),
    /// TLS decryption failed on an incoming encrypted frame.
    Tls(TlsError),
    /// An incoming encrypted frame arrived before a TLS session was installed.
    NoTlsSession,
    /// A shared transport mutex (such as [`SharedTls`]) was poisoned.
    LockPoisoned,
    /// The writer thread failed with an error.
    WriterFailed(Arc<TransportError>),
    /// The consumer dropped the [`TransportEvent`] receiver.
    ReceiverDropped,
}

impl Clone for CloseReason {
    fn clone(&self) -> Self {
        match self {
            Self::Eof => Self::Eof,
            Self::Disconnected => Self::Disconnected,
            Self::Io { kind, message } => Self::Io {
                kind: *kind,
                message: message.clone(),
            },
            Self::Framing(err) => Self::Framing(err.clone()),
            Self::Tls(err) => Self::Tls(clone_tls_error(err)),
            Self::NoTlsSession => Self::NoTlsSession,
            Self::LockPoisoned => Self::LockPoisoned,
            Self::WriterFailed(err) => Self::WriterFailed(Arc::clone(err)),
            Self::ReceiverDropped => Self::ReceiverDropped,
        }
    }
}

impl fmt::Display for CloseReason {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Eof => f.write_str("peer closed connection (EOF)"),
            Self::Disconnected => f.write_str("USB accessory disconnected (ENODEV)"),
            Self::Io { kind, message } => write!(f, "reader I/O error ({kind:?}): {message}"),
            Self::Framing(err) => write!(f, "framing error: {err}"),
            Self::Tls(err) => write!(f, "TLS error: {err}"),
            Self::NoTlsSession => {
                f.write_str("received encrypted frame with no TLS session installed")
            }
            Self::LockPoisoned => f.write_str("shared transport lock was poisoned"),
            Self::WriterFailed(err) => write!(f, "writer failed: {err}"),
            Self::ReceiverDropped => f.write_str("transport event receiver was dropped"),
        }
    }
}

/// Event emitted by [`Transport`] to the session layer.
#[derive(Debug)]
pub enum TransportEvent {
    /// A complete incoming AAP message (decrypted if `flags.encrypted` is set).
    Message(Message),
    /// The transport stopped. Emitted **exactly once** per transport.
    Closed(CloseReason),
}

/// Sole owner of a USB accessory file descriptor (shared via `Arc<File>`,
/// never `dup()`'d).
///
/// # Why `ParcelFileDescriptor.detachFd()` and never `dup().detachFd()`
///
/// Linux's USB accessory driver (`f_accessory.c`) rejects any subsequent
/// `open()` with `EBUSY` until the **last** file descriptor referencing the
/// open file description is closed and the driver's `release()` runs. If
/// Kotlin calls `dup().detachFd()`, Kotlin's original `ParcelFileDescriptor`
/// keeps a copy open (often until garbage collection), blocking the next
/// replug with `EBUSY`.
///
/// Kotlin must instead call `ParcelFileDescriptor.detachFd()` directly on the
/// original descriptor and pass the resulting fd to [`Self::from_owned_fd`]
/// (or [`Transport::spawn_usb`]). Rust wraps that single fd in one `Arc<File>`
/// shared by [`UsbAccessoryReader`] and [`UsbAccessoryWriter`] using
/// `(&*file).read()` and `(&*file).write()`, so no `dup()` occurs and the fd
/// closes **exactly once** when the last `Arc` drops after both threads exit.
#[cfg(unix)]
#[derive(Debug)]
pub struct UsbAccessory {
    file: Arc<File>,
}

#[cfg(unix)]
impl UsbAccessory {
    /// Takes sole ownership of a detached USB accessory [`OwnedFd`].
    ///
    /// The descriptor must come from `ParcelFileDescriptor.detachFd()` on the
    /// original `ParcelFileDescriptor`, never from `dup().detachFd()`.
    #[must_use]
    pub fn from_owned_fd(fd: OwnedFd) -> Self {
        Self {
            file: Arc::new(File::from(fd)),
        }
    }

    /// Splits this [`UsbAccessory`] into blocking reader and writer adapters
    /// sharing the same `Arc<File>` with no `dup()`.
    ///
    /// Consuming `self` ensures no extra `Arc<File>` lingers outside the
    /// transport threads, so the fd closes immediately once both threads exit.
    #[must_use]
    pub fn into_split(self) -> (UsbAccessoryReader, UsbAccessoryWriter) {
        let writer_file = Arc::clone(&self.file);
        (
            UsbAccessoryReader { file: self.file },
            UsbAccessoryWriter { file: writer_file },
        )
    }
}

/// Blocking reader adapter over a shared `Arc<File>` (no `dup()`).
#[cfg(unix)]
#[derive(Debug)]
pub struct UsbAccessoryReader {
    file: Arc<File>,
}

#[cfg(unix)]
impl Read for UsbAccessoryReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        (&*self.file).read(buf)
    }
}

/// Blocking writer adapter over a shared `Arc<File>` (no `dup()`).
#[cfg(unix)]
#[derive(Debug)]
pub struct UsbAccessoryWriter {
    file: Arc<File>,
}

#[cfg(unix)]
impl Write for UsbAccessoryWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        (&*self.file).write(buf)
    }

    fn flush(&mut self) -> io::Result<()> {
        (&*self.file).flush()
    }
}

/// Entry point for spawning the blocking reader and writer transport threads.
#[derive(Debug)]
pub struct Transport;

impl Transport {
    /// Spawns a blocking reader thread and single writer thread over `reader`
    /// and `writer` without a reader-unblocking closer.
    ///
    /// Returns a [`TransportHandle`] for sending messages and managing
    /// shutdown, plus an [`mpsc::Receiver`] delivering incoming
    /// [`TransportEvent::Message`] values followed by **exactly one**
    /// [`TransportEvent::Closed`] event.
    ///
    /// When either thread stops, the writer queue is closed so the writer
    /// thread stops cleanly. Without a closer, a blocked `read()` on the reader
    /// thread cannot be interrupted: for USB accessory fds, unplugging causes
    /// `read()` to fail with `ENODEV`. Socket callers that need
    /// [`TransportHandle::shutdown`] to unblock `read()` should use
    /// [`Self::spawn_with_closer`] or [`Self::spawn_tcp`].
    pub fn spawn<R, W>(
        reader: R,
        writer: W,
        tls: SharedTls,
        config: TransportConfig,
    ) -> Result<(TransportHandle, mpsc::Receiver<TransportEvent>), TransportError>
    where
        R: Read + Send + 'static,
        W: Write + Send + 'static,
    {
        Self::spawn_inner(reader, writer, tls, config, None)
    }

    /// Spawns a blocking reader thread and single writer thread over `reader`
    /// and `writer`, registering a `closer` that [`TransportHandle::shutdown`]
    /// invokes once after closing the writer queue.
    ///
    /// Use this for stream transports (such as TCP or Unix domain sockets)
    /// where a blocked `read()` can be unblocked by shutting down the socket,
    /// allowing [`TransportHandle::join`] to return promptly without waiting
    /// for the peer to close.
    pub fn spawn_with_closer<R, W>(
        reader: R,
        writer: W,
        tls: SharedTls,
        config: TransportConfig,
        closer: Box<dyn FnOnce() + Send>,
    ) -> Result<(TransportHandle, mpsc::Receiver<TransportEvent>), TransportError>
    where
        R: Read + Send + 'static,
        W: Write + Send + 'static,
    {
        Self::spawn_inner(reader, writer, tls, config, Some(closer))
    }

    /// Convenience wrapper around [`Self::spawn_with_closer`] for a blocking
    /// [`TcpStream`].
    ///
    /// Uses [`TcpStream::try_clone`] to provide separate handles for the reader
    /// thread, the writer thread, and a closer that calls
    /// [`TcpStream::shutdown`] with [`Shutdown::Both`] to unblock the reader
    /// thread during [`TransportHandle::shutdown`]. Duplicating the descriptor
    /// with `try_clone()` is safe for TCP sockets; the no-`dup()` rule applies
    /// only to the Linux USB accessory character device (`f_accessory.c`).
    pub fn spawn_tcp(
        stream: TcpStream,
        tls: SharedTls,
        config: TransportConfig,
    ) -> Result<(TransportHandle, mpsc::Receiver<TransportEvent>), TransportError> {
        let _ = stream.set_nodelay(true);
        let reader = stream.try_clone()?;
        let closer_stream = stream.try_clone()?;
        let closer: Box<dyn FnOnce() + Send> = Box::new(move || {
            if let Err(err) = closer_stream.shutdown(Shutdown::Both) {
                tracing::debug!(error = %err, "TCP transport closer shutdown(Both) returned error");
            }
        });
        Self::spawn_with_closer(reader, stream, tls, config, closer)
    }

    fn spawn_inner<R, W>(
        mut reader: R,
        writer: W,
        tls: SharedTls,
        config: TransportConfig,
        closer: Option<Box<dyn FnOnce() + Send>>,
    ) -> Result<(TransportHandle, mpsc::Receiver<TransportEvent>), TransportError>
    where
        R: Read + Send + 'static,
        W: Write + Send + 'static,
    {
        let writer_queue = WriterQueue::new(config.queue_limits);
        let writer_handle = writer_queue.handle();

        let (event_tx, event_rx) = mpsc::channel();
        let hub = Arc::new(Mutex::new(EventHub::new(event_tx)));

        // Spawn the writer thread first: if spawning the reader thread fails,
        // closing the writer queue cleanly stops and joins the writer thread.
        let writer_tls = Arc::clone(&tls);
        let writer_hub = Arc::clone(&hub);
        let writer_close = writer_handle.clone();
        let writer_thread =
            thread::Builder::new()
                .name("aap-writer".to_owned())
                .spawn(move || {
                    let _close_guard = CloseOnDrop {
                        writer: writer_close,
                    };
                    if let Err(err) = writer_queue.run(writer, writer_tls) {
                        finish_hub(&writer_hub, writer_close_reason(err));
                    }
                })?;

        let reader_tls = tls;
        let reader_hub = Arc::clone(&hub);
        let reader_writer_handle = writer_handle.clone();
        let max_message_size = config.max_message_size;
        let reader_thread =
            match thread::Builder::new()
                .name("aap-reader".to_owned())
                .spawn(move || {
                    let _close_guard = CloseOnDrop {
                        writer: reader_writer_handle.clone(),
                    };
                    let reason =
                        reader_loop(&mut reader, &reader_tls, &reader_hub, max_message_size);
                    // Close the writer queue before emitting `Closed` so any caller
                    // observing `TransportEvent::Closed` immediately sees the queue
                    // as closed.
                    reader_writer_handle.close();
                    finish_hub(&reader_hub, reason);
                }) {
                Ok(handle) => handle,
                Err(err) => {
                    writer_handle.close();
                    let _ = writer_thread.join();
                    return Err(TransportError::Io(err));
                }
            };

        let handle = TransportHandle {
            writer: writer_handle,
            hub,
            closer: Mutex::new(closer),
            reader_thread,
            writer_thread,
        };

        Ok((handle, event_rx))
    }

    /// Convenience wrapper around [`Self::spawn`] taking sole ownership of a
    /// detached USB accessory [`OwnedFd`].
    ///
    /// `fd` **must** come from `ParcelFileDescriptor.detachFd()` on the
    /// original `ParcelFileDescriptor`, never from `dup().detachFd()`. See
    /// [`UsbAccessory`] for the kernel `EBUSY` rationale.
    ///
    /// Intentionally installs no closer: the USB accessory character device
    /// has no `shutdown()` operation, cannot be `dup()`'d without risking
    /// `EBUSY` on replug, and unblocks a pending `read()` with `ENODEV` when
    /// the cable is unplugged.
    #[cfg(unix)]
    pub fn spawn_usb(
        fd: OwnedFd,
        tls: SharedTls,
        config: TransportConfig,
    ) -> Result<(TransportHandle, mpsc::Receiver<TransportEvent>), TransportError> {
        let (reader, writer) = UsbAccessory::from_owned_fd(fd).into_split();
        Self::spawn(reader, writer, tls, config)
    }
}

/// Handle to a running [`Transport`] owning the reader and writer thread joins.
///
/// Calling [`Self::shutdown`] closes the writer queue so the writer thread
/// finishes its current message and exits, and runs the optional closer once
/// (for example, `TcpStream::shutdown(Shutdown::Both)` via
/// [`Transport::spawn_tcp`]) to unblock the reader thread. Transports without
/// a closer (such as [`Transport::spawn_usb`]) cannot interrupt a blocked
/// `read()`; on USB accessory fds, unplugging causes `read()` to fail with
/// `ENODEV`.
pub struct TransportHandle {
    writer: WriterHandle,
    hub: Arc<Mutex<EventHub>>,
    closer: Mutex<Option<Box<dyn FnOnce() + Send>>>,
    reader_thread: JoinHandle<()>,
    writer_thread: JoinHandle<()>,
}

impl fmt::Debug for TransportHandle {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let has_closer = self
            .closer
            .lock()
            .map(|guard| guard.is_some())
            .unwrap_or(false);
        f.debug_struct("TransportHandle")
            .field("writer", &self.writer)
            .field("has_closer", &has_closer)
            .field("reader_thread", &self.reader_thread)
            .field("writer_thread", &self.writer_thread)
            .finish()
    }
}

impl TransportHandle {
    /// Returns a cloneable [`WriterHandle`] for enqueuing outgoing messages.
    #[must_use]
    pub fn writer(&self) -> WriterHandle {
        self.writer.clone()
    }

    /// Closes the writer queue, wakes the writer thread, and runs the optional
    /// closer once (if one was registered via [`Transport::spawn_with_closer`]
    /// or [`Transport::spawn_tcp`]).
    ///
    /// Subsequent calls are idempotent: the closer runs at most once. For
    /// transports without a closer (such as USB accessory fds), a blocked
    /// `read()` on the reader thread is not interrupted until the peer closes
    /// or the cable is unplugged (`ENODEV`).
    pub fn shutdown(&self) {
        self.writer.close();
        let closer = self
            .closer
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .take();
        if let Some(close) = closer {
            close();
        }
    }

    /// Waits for both the reader and writer threads to exit and returns the
    /// [`CloseReason`] that ended the transport.
    ///
    /// Always joins both threads so no thread or file descriptor leaks. If
    /// either thread panicked, returns [`TransportError::ThreadPanicked`]
    /// instead of panicking.
    pub fn join(self) -> Result<CloseReason, TransportError> {
        let reader_res = self.reader_thread.join();
        // Ensure the writer queue is closed even if the reader panicked before
        // running its normal shutdown path.
        self.writer.close();
        let writer_res = self.writer_thread.join();

        if reader_res.is_err() {
            return Err(TransportError::ThreadPanicked { thread: "reader" });
        }
        if writer_res.is_err() {
            return Err(TransportError::ThreadPanicked { thread: "writer" });
        }

        let hub = self.hub.lock().map_err(|_| TransportError::LockPoisoned)?;
        Ok(hub
            .close_reason
            .as_ref()
            .cloned()
            .unwrap_or(CloseReason::Eof))
    }
}

#[derive(Debug)]
struct EventHub {
    tx: Option<mpsc::Sender<TransportEvent>>,
    close_reason: Option<CloseReason>,
}

impl EventHub {
    fn new(tx: mpsc::Sender<TransportEvent>) -> Self {
        Self {
            tx: Some(tx),
            close_reason: None,
        }
    }

    fn send_message(&mut self, msg: Message) -> bool {
        if self.close_reason.is_some() {
            return false;
        }
        let Some(ref tx) = self.tx else {
            return false;
        };
        tx.send(TransportEvent::Message(msg)).is_ok()
    }

    fn finish(&mut self, reason: CloseReason) {
        if self.close_reason.is_some() {
            return;
        }
        self.close_reason = Some(reason.clone());
        // Drop the sender immediately after delivering the single `Closed`
        // event so no second `Closed` (or trailing `Message`) can ever follow.
        if let Some(tx) = self.tx.take() {
            let _ = tx.send(TransportEvent::Closed(reason));
        }
    }
}

struct CloseOnDrop {
    writer: WriterHandle,
}

impl Drop for CloseOnDrop {
    fn drop(&mut self) {
        self.writer.close();
    }
}

fn reader_loop<R: Read>(
    reader: &mut R,
    tls: &SharedTls,
    hub: &Arc<Mutex<EventHub>>,
    max_message_size: usize,
) -> CloseReason {
    let mut buf = vec![0u8; READ_BUF_SIZE];
    let mut decoder = FrameDecoder::new();
    let mut reassembler = Reassembler::new(max_message_size);

    loop {
        let n = match reader.read(&mut buf) {
            Ok(0) => {
                if decoder.buffered_len() > 0 {
                    tracing::debug!(
                        trailing_bytes = decoder.buffered_len(),
                        "reader reached EOF with trailing incomplete frame bytes"
                    );
                }
                return CloseReason::Eof;
            }
            Ok(n) => n,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) if is_peer_hangup(&err) => {
                tracing::info!(kind = ?err.kind(), "peer closed the connection");
                return CloseReason::Eof;
            }
            Err(err) if is_enodev(&err) => {
                tracing::info!("USB accessory disconnected (ENODEV)");
                return CloseReason::Disconnected;
            }
            Err(err) => {
                tracing::warn!(kind = ?err.kind(), error = %err, "reader I/O error");
                return CloseReason::Io {
                    kind: err.kind(),
                    message: err.to_string(),
                };
            }
        };

        let Some(chunk) = buf.get(..n) else {
            return CloseReason::Io {
                kind: io::ErrorKind::InvalidData,
                message: format!("reader returned {n} bytes for {}-byte buffer", buf.len()),
            };
        };

        decoder.push(chunk);

        loop {
            let frame = match decoder.next_frame() {
                Ok(Some(frame)) => frame,
                Ok(None) => break,
                Err(err) => return CloseReason::Framing(err),
            };

            let frame = if frame.encrypted {
                let plaintext = match decrypt_payload(tls, &frame.payload) {
                    Ok(pt) => pt,
                    Err(reason) => return reason,
                };
                // Keep `encrypted = true` on the frame so the reassembler
                // checks flag consistency and preserves it on `Message`.
                Frame {
                    payload: plaintext,
                    ..frame
                }
            } else {
                frame
            };

            match reassembler.push(frame) {
                Ok(Some(msg)) => match send_message_to_hub(hub, msg) {
                    Ok(true) => {}
                    Ok(false) => return CloseReason::ReceiverDropped,
                    Err(reason) => return reason,
                },
                Ok(None) => {}
                Err(err) => return CloseReason::Framing(err),
            }
        }
    }
}

fn decrypt_payload(tls: &SharedTls, ciphertext: &[u8]) -> Result<Bytes, CloseReason> {
    let mut guard = tls.lock().map_err(|_| CloseReason::LockPoisoned)?;
    let Some(session) = guard.as_mut() else {
        return Err(CloseReason::NoTlsSession);
    };
    if session.is_handshaking() {
        return Err(CloseReason::Tls(TlsError::HandshakeNotComplete));
    }
    session.decrypt(ciphertext).map_err(CloseReason::Tls)
}

fn send_message_to_hub(hub: &Arc<Mutex<EventHub>>, msg: Message) -> Result<bool, CloseReason> {
    let mut guard = hub.lock().map_err(|_| CloseReason::LockPoisoned)?;
    Ok(guard.send_message(msg))
}

fn finish_hub(hub: &Arc<Mutex<EventHub>>, reason: CloseReason) {
    let mut guard = hub.lock().unwrap_or_else(PoisonError::into_inner);
    guard.finish(reason);
}

/// Maps a writer-thread error to a close reason. A write that fails because
/// the peer already hung up (or the accessory was unplugged) is reported the
/// same way the reader would report it, so the cause doesn't depend on which
/// thread noticed first.
fn writer_close_reason(err: TransportError) -> CloseReason {
    if let TransportError::Io(io_err) = &err {
        if is_enodev(io_err) {
            return CloseReason::Disconnected;
        }
        if is_peer_hangup(io_err) {
            return CloseReason::Eof;
        }
    }
    CloseReason::WriterFailed(Arc::new(err))
}

/// Errors that mean the peer closed or reset the connection. Reported as
/// [`CloseReason::Eof`] whichever thread sees them first.
fn is_peer_hangup(err: &io::Error) -> bool {
    matches!(
        err.kind(),
        io::ErrorKind::BrokenPipe
            | io::ErrorKind::ConnectionReset
            | io::ErrorKind::ConnectionAborted
            | io::ErrorKind::NotConnected
    )
}

fn is_enodev(err: &io::Error) -> bool {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        err.raw_os_error() == Some(ENODEV)
    }
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    {
        let _ = err;
        false
    }
}

fn clone_tls_error(err: &TlsError) -> TlsError {
    match err {
        TlsError::NoCertificate => TlsError::NoCertificate,
        TlsError::NoPrivateKey => TlsError::NoPrivateKey,
        TlsError::PrivateKeyParse(msg) => TlsError::PrivateKeyParse(msg.clone()),
        TlsError::PublicKeyUnavailable => TlsError::PublicKeyUnavailable,
        TlsError::KeyMismatch => TlsError::KeyMismatch,
        TlsError::CertParse(msg) => TlsError::CertParse(msg.clone()),
        TlsError::NoIdentities => TlsError::NoIdentities,
        TlsError::InvalidIdentityIndex { index, count } => TlsError::InvalidIdentityIndex {
            index: *index,
            count: *count,
        },
        TlsError::HandshakeNotComplete => TlsError::HandshakeNotComplete,
        TlsError::HandshakeAlreadyComplete => TlsError::HandshakeAlreadyComplete,
        TlsError::Alert { description } => TlsError::Alert {
            description: description.clone(),
        },
        TlsError::CloseNotify => TlsError::CloseNotify,
        TlsError::Rustls(inner) => TlsError::Rustls(inner.clone()),
        TlsError::Io(msg) => TlsError::Io(msg.clone()),
    }
}
