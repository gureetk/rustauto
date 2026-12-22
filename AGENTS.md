# Rules for contributors and coding agents

These come from a review of the original plan ([`docs/design-review.md`](docs/design-review.md); overview in [`docs/architecture.md`](docs/architecture.md), plan in [`docs/roadmap.md`](docs/roadmap.md)). Several were confirmed by
building and testing against an OpenSSL client. Follow them unless a PR
explains, with evidence, why one is wrong.

## Scope right now

Milestone 1: the Rust core talks to a head unit over a desk setup (Google's
Desktop Head Unit, or the `android-auto` crate's head unit). No in-car testing
yet. See [`docs/desk-testing.md`](docs/desk-testing.md).

## Architecture rules

1. **Sans-I/O core.** `framing`, `tls`, `control` and `session` take bytes and
   events in and return bytes and events out. Only `transport` and `writer`
   touch threads or file descriptors.
2. **No tokio for USB.** The accessory fd has no `poll` handler. Use blocking
   threads: one reads the accessory for as long as it's plugged in
   (`UsbLink`), and each session has its own reader and writer. Read 16 KB at
   a time; frames can span reads.
3. **Rust is the only owner of the fd.** Kotlin calls `detachFd()` on the
   original `ParcelFileDescriptor` (never `dup().detachFd()`). Rust closes it
   once, when the accessory is unplugged, not when a session ends: a blocked
   `read()` can't be interrupted, and a leftover copy blocks the next open
   with EBUSY. The next session runs on the same fd.
4. **One writer, encrypt at write time.** Producers enqueue plaintext into
   per-priority queues (control first, video last). The writer thread
   encrypts and writes each frame in its own `write()` call, and never
   interleaves fragments of different messages.
5. **TLS is behind a trait.** rustls first; an OpenSSL backend may be needed
   later for head units that only offer RSA key exchange or CBC suites.
6. **X.509 v1 certificates.** Don't use `with_single_cert` (it rejects v1).
   Build a `CertifiedKey`, serve it from a custom `ResolvesServerCert`, log the
   ClientHello's cipher suites there, and check the key matches the cert at
   import time with `x509-parser`. Allow several certificates.
7. **The phone is the TLS server.** No `ServerCertVerifier`, no `trust.rs`, no
   "auto-trust" policy. `with_no_client_auth()`.
8. **Video pacing comes from the head unit.** Use `max_unacked` from the video
   setup response. Pace before the encoder; never drop encoded frames. Force a
   keyframe on video focus.
9. **No zero-copy into MediaCodec buffers.** Copy the access unit once inside
   the JNI call.

## Code rules

- Errors are `thiserror` enums. No `Box<dyn Error>` in library APIs.
- Nothing from the head unit may cause a panic: no `unwrap`, no unchecked
  indexing, no `as` casts that truncate. Clippy warns on the last two.
- Model frame kinds as an enum; flags are derived from it.
- Every parser gets unit tests, and the frame decoder must survive
  `cargo +nightly fuzz run frame_decoder`.
- Keep `cargo fmt`, `cargo clippy --all-targets -- -D warnings` and
  `cargo test` clean; CI runs all three plus an Android arm64 build.
- Dependencies go in the root `Cargo.toml` under `[workspace.dependencies]`.
  Ask before adding tokio, async runtimes or large frameworks.
- Small PRs, one module or feature each, with tests.
