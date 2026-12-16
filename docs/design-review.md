# Design review of the original plan

Summary of a review done before any code was written. Items marked
**tested** were reproduced by building the original skeleton (rustls 0.23.49)
and connecting an OpenSSL client to it.

## TLS

- **tested** `ServerConfig::with_single_cert` rejects X.509 v1 certificates
  with `UnsupportedCertVersion`, because rustls validates the key/cert pair
  with webpki, which only parses v3. Working approach: load the key with the
  provider's `key_provider.load_private_key`, build a `CertifiedKey`, and serve
  it from a custom `ResolvesServerCert`. That skips the key/cert match check, so
  do it at import time with `x509-parser`.
- **tested** rustls's TLS 1.2 support is ECDHE with AES-GCM or ChaCha20 only.
  An OpenSSL client offering only RSA key exchange, or only CBC suites, fails
  the handshake. Some head units may be like that, so TLS sits behind a trait
  and an OpenSSL backend can be added. (aa-proxy-rs uses rustls with an OpenSSL
  fallback.) Log the ClientHello in the resolver to find out per car.
- The phone is the TLS server and the head unit the client (the `android-auto`
  crate documents the same roles). The original `ServerCertVerifier` is a
  client-side API, was never called under `with_no_client_auth()`, and accepted
  every certificate and signature. It and `trust.rs` were removed. The "trust
  this car" loop is Google's app's behaviour, not a protocol requirement.
- Real head units do check the phone certificate (AARE reports a Skoda where
  everything else worked). AARE tries the next certificate after a rejection;
  rustauto should support several.
- `builder_with_protocol_versions` is deprecated; use
  `builder_with_provider(..).with_protocol_versions(..)`.

## USB accessory I/O (from the kernel's `f_accessory.c`)

- No `poll` handler, so tokio/epoll can't drive the fd. Use blocking threads.
- Reads are capped at the 16384-byte request buffer; treat input as a stream.
- Opening while held open fails with EBUSY; the lock clears only in `release`,
  after the last fd copy closes. `dup().detachFd()` leaves Kotlin's copy open,
  so call `detachFd()` on the original and let Rust close it once.
- A cancellation token can't interrupt a blocked `read()`. After unplug the
  driver marks the device disconnected and reads fail with ENODEV.

## Writing and encryption

- TLS 1.2 records are numbered, so the wire order must equal the encryption
  order. Encrypting video on the JNI thread and control messages elsewhere
  would eventually swap two records and kill the connection. One writer thread
  encrypts at write time from per-priority plaintext queues.
- The "zero-copy" MediaCodec path saves nothing (rustls copies and produces
  new ciphertext) and risks reading freed memory after
  `releaseOutputBuffer`. Copy once in the JNI call; ~1 MB/s is negligible.

## Video

- The head unit sends `max_unacked` in the video setup response; use it
  instead of a fixed 2–3 frames.
- Dropping encoded frames corrupts the picture until the next keyframe, so
  pace before the encoder: an OpenGL compositor draws into the encoder surface
  only when the window has room. This moves the compositor into Milestone 1.
  It also applies the head unit's margins and dpi (AARE notes a ZLink unit
  asking for 1280x720 at 160 dpi with 256x120 margins).
- Encoder: Baseline, no B-frames, `KEY_LATENCY` 1,
  `KEY_REPEAT_PREVIOUS_FRAME_AFTER`, forced keyframe on video focus.
- Match the head unit's advertised frame rate; many only offer 30 fps.

## Framing (original skeleton)

- Flags and header length could disagree; use an enum for the frame kind.
- `len as u16` silently truncated payloads over 65,535 bytes.
- No decoder existed. The parser must be fuzzed: a panic on head-unit input is
  a crash while driving.

## Android and car-app

- On Android 14+, the `connectedDevice` foreground service type has runtime
  prerequisites; `CHANGE_NETWORK_STATE` satisfies them.
- The `TEMPLATE_RENDERER` permission trick only works for apps on car-app
  library 1.8.0-beta01 or older. The lasting fix is getting rustauto's signing
  digest into the navigation app's `HostValidator` allow-list (Vela is GPLv3).
- `IAppHost.invalidate()` carries no template; for turn cards, use the trip
  data from `NavigationManager.updateTrip()`.
- Without root, normal apps can only capture media, game and unknown audio,
  so navigation voice stays on the phone/Bluetooth path.

## Useful references

- `android-auto` crate (LGPL-3.0): Rust head unit, good test peer.
- AARE's README: the best list of real-car failures.
- Linux `drivers/usb/gadget/function/f_accessory.c`.
