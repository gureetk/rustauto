# Desk testing

No car needed. Two head units to test against:

## Google's Desktop Head Unit (DHU)

`rustauto-desk` (in `crates/aap-desk`) plays the phone side directly over
localhost TCP on port `5277`, so the DHU can talk to `aap-core` without an
Android phone or `adb`.

### 1. Install the DHU

In Android Studio's **SDK Manager** → **SDK Tools**, install **Android Auto
Desktop Head Unit Emulator**. The binary is placed at:

```sh
$ANDROID_HOME/extras/google/auto/desktop-head-unit
```

(On macOS, `~/Library/Android/sdk/extras/google/auto/desktop-head-unit`; on
Windows, `%LOCALAPPDATA%\Android\Sdk\extras\google\auto\desktop-head-unit.exe`.)

### 2. Remove any existing `adb forward` on port 5277

`adb forward` is **not** needed when running `rustauto-desk` directly on the
same machine as the DHU. If you previously forwarded port `5277` to a phone
over `adb`, remove it first—otherwise `adb` and `rustauto-desk` compete for
the same port and `rustauto-desk` will fail to bind:

```sh
adb forward --remove tcp:5277
```

### 3. Run `rustauto-desk` with your certificate files

Keep your own Android Auto phone certificate and private key PEM files
**outside the repository** (never commit certificate or key files other than
the existing test fixtures). Pass one or more `--cert` / `--key` pairs in the
order you want them tried:

```sh
cargo run --release -p aap-desk -- \
  --cert ~/certs/phone.pem \
  --key ~/certs/phone.key
```

Useful options:

- Repeat `--cert PATH --key PATH` to supply multiple identities; if the DHU
  rejects one with a TLS alert or `AUTH_COMPLETE` failure, the next connection
  automatically rotates to the next identity.
- `--listen ADDR` overrides the default `127.0.0.1:5277`.
- `--device-name NAME` (default `"rustauto-desk"`) and `--device-brand NAME`
  (default `"rustauto"`) set the fields in `SERVICE_DISCOVERY_REQUEST`.
- `--verbose` logs a header line (`channel`, `control`/`encrypted` flags,
  message id in hex, and payload length) for every received message.
- `--once` exits after the first session ends instead of waiting for another
  connection.
- `RUST_LOG` overrides the default log level (`info`), e.g. `RUST_LOG=debug`.
- Press `Ctrl+C` to stop accepting connections, send a graceful local shutdown
  to any active session, and exit within 3 seconds.

At startup, `rustauto-desk` prints each loaded identity's label, X.509
version, subject, and validity window (warning and continuing if expired).

### 4. Start the DHU

In a second terminal, start the DHU against the default localhost port:

```sh
$ANDROID_HOME/extras/google/auto/desktop-head-unit
```

### 5. Reading the log and `SESSION SUMMARY`

A successful handshake through `Ready` logs each phase in order:

1. `head unit VERSION_REQUEST: 1.<minor>` and `phone VERSION_RESPONSE: 1.<minor> (Match, 0x0000)`.
   No version is refused: anything newer than 1.x gets 6.1 back
2. `ClientHello:` with `server_name`, offered `cipher_suites`, and `signature_schemes`
3. `AUTH_COMPLETE: OK (status 0)`
4. `HeadUnitInfo:` with head unit name/manufacturer/model/car details, every
   advertised channel (`id` and type), and every video config (including its
   raw resolution enum value, fps, margins, and dpi)
5. `CHANNEL_OPEN_RESPONSE ch <id>: OK (status 0)` for each opened channel
6. `session state -> Ready`
7. Keepalive pings: `head unit PING_REQUEST: timestamp=...` and
   `our PING_RESPONSE: timestamp=... rtt=...ms`

When the session ends, `rustauto-desk` prints a single `SESSION SUMMARY` block
containing all of the above plus the close cause so you can copy-paste one
block for review.

### What `"status -3"` means

If the log shows:

```text
AUTH_COMPLETE: head unit rejected this certificate (status -3)
```

the TLS 1.2 handshake itself succeeded, but the DHU's application-layer
certificate check rejected the phone certificate you supplied (for example,
wrong issuer/chain or a self-signed certificate not trusted by the DHU). Try a
different `--cert` / `--key` pair; if you supplied multiple pairs on the
command line, simply reconnect the DHU and `rustauto-desk` will present the
next identity automatically.

## Testing the Android app against the DHU (`adb forward`)

Once `rustauto-desk` works, you can test the full phone-side stack (`MediaCodec`
H.264 encoder + `aap-jni` + `aap-core`) against the same DHU on your PC:

1. Build and install the Android app (see [`android/README.md`](../android/README.md))
   and import your certificate and key PEM files in the app.
2. Make sure `rustauto-desk` is not running on port `5277`, then forward that
   port to rustauto's socket on the phone over `adb`:
   ```sh
   adb forward tcp:5277 localabstract:rustauto
   ```
3. In the **rustauto** app on the phone, tap **Start desk mode**. The socket
   only accepts `adb`, so no other app on the phone can pose as a car. Before
   December 2026 it was a TCP port: if the DHU doesn't connect, check that
   `adb forward --list` says `localabstract:rustauto`.
4. Start the DHU on your PC:
   ```sh
   $ANDROID_HOME/extras/google/auto/desktop-head-unit
   ```
5. Check live Rust and Kotlin logs with `adb logcat -s rustauto`. When done,
   run `adb forward --remove tcp:5277` before running `rustauto-desk` again.

### Over USB, as in a car

DHU 2.x can also connect as a USB accessory, which takes the same path through
the app as a car: Android starts rustauto by itself, and there's no port to
forward. On Windows this may need the WinUSB driver for the phone and can get
in the way of `adb` (`adb kill-server` first helps).

1. Plug the phone into the PC and start the DHU:
   ```sh
   $ANDROID_HOME/extras/google/auto/desktop-head-unit --usb
   ```
   Pick rustauto if Android asks which app to open.
2. To check that no replug is needed, leave the cable in and try each of
   these. Start the DHU again after each one; rustauto should come back.
   - Type `quit` in the DHU's console. The phone's notification should say to
     open Android Auto on the car's screen.
   - Tap **Reconnect to the car** in the app while the DHU shows rustauto.
   - Tap **Stop**, then **Reconnect to the car**.

## The `android-auto` crate

A head-unit implementation in Rust (LGPL-3.0, compatible with our GPL-3.0).
Useful for scripted integration tests on Linux: run its head unit against our
core over a socket pair or TCP.

## Later: in-car probe (deferred)

Real cars can be stricter than the DHU (certificate checks, cipher suites).
When there is time, a probe build should log the ClientHello, video configs,
margins and `max_unacked` from each car.
