# rustauto

An open-source, rootless Android Auto phone-side client for Android, with the
protocol core written in Rust.

Status: workspace skeleton only. Nothing connects to a head unit yet.

## Layout

| Path | What it is |
| --- | --- |
| `crates/aap-proto` | AAP protobuf messages (`prost`). |
| `crates/aap-core` | Protocol engine: framing, TLS, session state machine, writer, USB accessory transport. |
| `crates/aap-jni` | JNI bindings; builds `librustauto.so` for the Android app. |
| `android/` | Thin Kotlin shell (not started). |
| `fuzz/` | `cargo-fuzz` targets for the parsers and a whole session. CI runs each for a minute. |
| `docs/` | [Architecture](docs/architecture.md), [roadmap](docs/roadmap.md), [design review](docs/design-review.md), [desk testing](docs/desk-testing.md). |

Contributors, human or AI: read [`AGENTS.md`](AGENTS.md) before writing code.

## Build

```sh
cargo build
cargo test
cargo clippy --all-targets -- -D warnings

# Android (arm64), needs the NDK and cargo-ndk
cargo ndk -t arm64-v8a build --release -p aap-jni
```

## Licence

GPL-3.0-or-later. See [`LICENSE`](LICENSE).
