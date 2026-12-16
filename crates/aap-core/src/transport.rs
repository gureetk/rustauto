//! USB accessory transport. Owns the accessory file descriptor.
//!
//! Kernel facts this design depends on (`f_accessory.c`):
//! - The accessory device has no `poll` handler, so epoll/tokio `AsyncFd`
//!   can't drive it. Use two blocking OS threads: one reader, one writer.
//! - One `read()` returns at most 16384 bytes. Read 16 KB at a time and feed
//!   the stream decoder; frames can span reads.
//! - A second open fails with EBUSY until the last copy of the fd is closed.
//!   Kotlin must hand over the fd with `ParcelFileDescriptor.detachFd()` on
//!   the original (not `dup().detachFd()`), making Rust the only owner.
//! - Nothing can cancel a blocked `read()`. Unplugging does: reads then fail
//!   with ENODEV. Treat EOF, ENODEV and EIO as "session over".
//!
//! Requirements:
//! - Take ownership as `OwnedFd`. Share it between the two threads (e.g. an
//!   `Arc<File>`, since `&File` implements `Read` and `Write`) so it is
//!   closed exactly once, after both threads have stopped.
//! - Make the reader and writer generic over `Read`/`Write` so tests can use
//!   a `UnixStream` pair instead of a real accessory.
