//! The single writer.
//!
//! TLS 1.2 records carry sequence numbers, so ciphertext must hit the wire in
//! the order it was encrypted. Therefore:
//! - Producers (session logic, the JNI video path) enqueue **plaintext**
//!   messages into per-priority queues: control ahead of input/audio ahead
//!   of video.
//! - One writer thread takes the highest-priority message, splits it into
//!   frames, encrypts each frame at write time, and writes each frame with
//!   its own `write()` call.
//! - All fragments of one message go out back to back; never interleave
//!   fragments of different messages.
//! - Video data is copied once into the queue inside the JNI call. Don't
//!   keep pointers into MediaCodec buffers after they are released.
