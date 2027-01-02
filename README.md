# rustauto

An open-source, rootless Android Auto phone-side client for Android, with the
protocol core written in Rust.

Status: early, and tested by hand. Over USB, or against Google's Desktop Head
Unit, it shows a navigation app, music, messages and calls on the car screen.
In-car testing has begun and still turns up problems, so don't count on it for
a drive. There are no releases; CI builds an APK for each pull request. The
[roadmap](docs/roadmap.md) says what has been confirmed where.

## Layout

| Path | What it is |
| --- | --- |
| `crates/aap-proto` | AAP protobuf messages (`prost`). |
| `crates/aap-core` | Protocol engine: framing, TLS, session state machine, writer, USB accessory transport. |
| `crates/aap-jni` | JNI bindings; builds `librustauto.so` for the Android app. |
| `crates/aap-desk` | `rustauto-desk`, a desktop tool that plays the phone for the Desktop Head Unit. |
| `android/` | The Android app, in Kotlin: USB, the video encoder, and everything drawn on the car screen. See its [README](android/README.md). |
| `fuzz/` | `cargo-fuzz` targets for the parsers and a whole session. CI runs each for a minute. |
| `docs/` | [Architecture](docs/architecture.md), [roadmap](docs/roadmap.md), [design review](docs/design-review.md), [desk testing](docs/desk-testing.md), hosting [car apps](docs/car-app-host.md) and [music apps](docs/media-host.md). |

Contributors, human or AI: read [`AGENTS.md`](AGENTS.md) before writing code.

## Build

```sh
cargo build
cargo test
cargo clippy --all-targets -- -D warnings

# Android (arm64), needs the NDK and cargo-ndk
cargo ndk -t arm64-v8a build --release -p aap-jni
```

To build and install the app, see [`android/README.md`](android/README.md).

## Licence

GPL-3.0-or-later. See [`LICENSE`](LICENSE).

The driver display's trip pill is set in
[Google Sans Flex](https://github.com/googlefonts/googlesans-flex), under the
[SIL Open Font License 1.1](android/app/src/main/assets/licenses/GoogleSansFlex-OFL.txt).
Google Sans is a trademark of Google LLC. The bundled file is one weight of the
variable font:

```sh
fonttools varLib.instancer --static -o google_sans_flex_medium.ttf \
  google_sans_flex.ttf wght=500 wdth=100 GRAD=0 ROND=0 slnt=0 opsz=18
```
