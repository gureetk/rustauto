# Architecture

rustauto is an open-source, rootless Android Auto **phone-side** client: the
phone projects to the car's head unit over USB (later Wi-Fi). The protocol core
is Rust; Android-specific work stays in a thin Kotlin shell.

## Goals

1. Low-latency wired projection of FOSS navigation apps (first target: Vela
   Maps) through the `androidx.car.app` `CarAppService` API.
2. Destinations entered on the phone; car-screen touch is not needed for the MVP.
3. Reliability on strict head units: clean unplug/replug recovery, no frame
   queue lag.
4. No root, no Shizuku. Audio stays on the car's existing Bluetooth link.

## Layers

| Layer | Language | Responsibilities |
| --- | --- | --- |
| `aap-proto` | Rust (`prost`) | AAP protobuf messages. |
| `aap-core` | Rust | Framing, TLS 1.2 server, control messages, session state machine, single writer, USB accessory transport. Sans-I/O except `transport` and `writer`. |
| `aap-jni` | Rust (`jni`) | Thin JNI surface: attach fd, import certs, submit H.264 or H.265 access units, callbacks. |
| `android/` | Kotlin | USB accessory handoff, foreground service, OpenGL compositor, `MediaCodec` H.264 and H.265 encoder, `CarAppService` binding. |

## Data flow

```
head unit ⇄ USB accessory fd
              │ link thread, until it's unplugged: 16 KB reads → the running session
              ▼
           reader thread: frame decoder → decrypt → reassembler
              ▼
           session state machine (pure) ──► app callbacks via JNI
              │ plaintext messages
              ▼
           per-priority queues → writer thread: fragment → encrypt → one write() per frame
              ▲
   Kotlin: compositor draws only when the video window has room → MediaCodec →
           encoded access unit copied once into the video queue
```

## Known constraints

These are verified facts the design depends on. The rules derived from them
are in [`AGENTS.md`](../AGENTS.md); the evidence is in
[`design-review.md`](design-review.md).

- The phone is the TLS **server**; TLS 1.2; the phone certificate is X.509 v1.
- rustls supports only ECDHE + AES-GCM/ChaCha20 in TLS 1.2. Head units that
  offer only RSA key exchange or CBC suites will need an OpenSSL backend.
- The accessory fd has no `poll`, reads return at most 16384 bytes, and a
  leftover fd copy blocks the next open with EBUSY.
- A blocked read can't be interrupted, and Android announces an accessory only
  once per connection. So the fd stays open from one session to the next
  (`transport::UsbLink`), and each new session starts at the head unit's next
  `VERSION_REQUEST`.
- TLS record sequence numbers force encryption order to equal write order.
- The head unit sets the video ACK window (`max_unacked`), frame rates and
  margins.
