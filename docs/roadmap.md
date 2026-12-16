# Roadmap

Updated after the design review. The original plan's `trust.rs`, tokio-based
USB I/O, `dup().detachFd()` handoff, zero-copy MediaCodec path and fixed 2–3
frame video window were dropped; see [`design-review.md`](design-review.md).

## Phase 0: desk test harness

- [x] Source AAP `.proto` files (`mrmees/open-android-auto` or the
      `android-auto` crate) into `crates/aap-proto`, with licence checked.
- [x] Set up Google's Desktop Head Unit and the `android-auto` crate as test
      head units. See [`desk-testing.md`](desk-testing.md).
- [ ] Have a phone certificate and key (PEM) to import.
- [x] Check which `androidx.car.app` version Vela Maps uses and whether its
      `HostValidator` would accept rustauto: 1.8.0-rc01 with
      `ALLOW_ALL_HOSTS_VALIDATOR`. Confirmed on a phone with the debug Car app
      probe (2026-12-16). See [`car-app-host.md`](car-app-host.md).
- Deferred: in-car probe that logs each car's ClientHello, video configs,
  margins and `max_unacked`, and checks Bluetooth audio during projection.

## Milestone 1: protocol core and a test pattern on the DHU

Rust, roughly in PR order:

- [x] 1. `framing` + `error`: frame encode/decode, stream decoder, reassembler,
      unit tests, fuzz target.
- [x] 2. `tls`: backend trait, rustls backend with v1 cert support via
      `CertifiedKey` + resolver, ClientHello logging, import-time key check.
- [x] 3. `transport` + `writer`: two blocking threads, single writer with
      priority queues, tests over a `UnixStream` pair. Also accept a TCP stream
      for the DHU.
- [x] 4. `aap-proto` generation, `control` messages, `session` state machine
      through service discovery, ping and bye.
- [x] 5. Video channel: setup, focus, `max_unacked` window, keyframe requests.
- [x] 6. `aap-jni` entry points.

Android:

- [x] `UsbAttachActivity` + foreground service (`RustAutoService`);
      `detachFd()` on the original `ParcelFileDescriptor`, plus TCP desk mode
      and SAF certificate/key import in `MainActivity`.
- [x] OpenGL compositor into the encoder's input surface, paced by Rust;
      honours head-unit resolution, dpi and margins. Passthrough with layers
      since Milestone 2; the test pattern is one of them.
- [x] `MediaCodec` H.264 test-pattern encoder: Baseline, no B-frames,
      `KEY_LATENCY` 1 (API 30+), `KEY_PRIORITY` 0, pre-encoder credit pacing,
      keyframe on video focus.

Exit criteria: animated test pattern with a millisecond timer on the DHU at the
head unit's advertised frame rate; measured latency; clean recovery over
repeated disconnects; fuzzer runs clean.

## Milestone 2: Vela Maps on the car screen (MVP)

Works on the DHU (2026-12-16); in-car USB test pending. See
[`car-app-host.md`](car-app-host.md).

- [x] Phone UI to import cert/key files and pick the navigation app.
- [x] Bind to the app's `CarAppService`, drive its lifecycle, pass the
      compositor's map surface through `ISurfaceCallback.onSurfaceAvailable()`.
- [x] `HostValidator` access: Vela allows all hosts, so nothing is needed for
      Vela. Other apps on the default validator need rustauto's signing
      digest in their allow-list.
- [x] Vela draws with `lockCanvas()`, so its surface goes through a GL
      passthrough into the encoder (layered compositor, first slice).
- [x] Confirmed on the DHU: Vela's map on the head unit at 800x480, 160 dpi.
- [ ] Confirmed in the car over USB.

## Milestone 3: turn-by-turn overlay

Works on the DHU (2026-12-16); in-car test pending. See
[`car-app-host.md`](car-app-host.md).

- [x] Turn cards and ETA from the app's `NavigationTemplate` (`RoutingInfo`,
      `Step`, `Maneuver`, `TravelEstimate`, `MessageInfo`), with its
      `updateTrip()` data filling gaps, drawn by the compositor as an overlay
      layer sized in dp for the head unit's dpi.
- [x] Report stable and visible areas so the map centres beside the cards.
- [x] Confirmed on the DHU with Vela navigating (2026-12-16).
- [ ] Confirmed in the car.

## Later

- Split-screen with a media card; host-owned touch for its buttons.
- Forwarding car touch to the app (`onClick`, `onScroll`, `onScale`).
- Wireless projection.
