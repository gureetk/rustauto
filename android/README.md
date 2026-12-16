# Android app (`dev.rustauto.app`)

Thin Kotlin shell over `crates/aap-jni` (`librustauto.so`). Streams an
on-device `MediaCodec` H.264 Baseline test pattern (colour bars, elapsed
seconds counter, and frame number) to Google's Desktop Head Unit (DHU) over
`adb forward`, and uses the same session path for a USB accessory fd in a car.

## Prerequisites

- Rust stable toolchain with the Android target(s) installed:
  ```sh
  rustup target add aarch64-linux-android
  # Optional, for x86_64 Android emulators:
  rustup target add x86_64-linux-android
  ```
- [`cargo-ndk`](https://github.com/bbqsrc/cargo-ndk):
  ```sh
  cargo install cargo-ndk
  ```
- Android SDK (API 36), Android NDK (`ANDROID_NDK_HOME` or `ANDROID_NDK_ROOT`),
  and JDK 17+.

## Build

From `android/`:

```sh
./gradlew assembleDebug
```

`assembleDebug` runs the `buildRustJni` Gradle task automatically, which calls:

```sh
cargo ndk -t arm64-v8a -o app/src/main/jniLibs build --release -p aap-jni --manifest-path ../Cargo.toml
```

Useful Gradle flags:

- Build for both phones (`arm64-v8a`) and x86_64 emulators:
  ```sh
  ./gradlew assembleDebug -PrustTargets=arm64-v8a,x86_64
  ```
- Run the pure-Kotlin JVM unit tests (`VideoPacerTest`, no NDK required):
  ```sh
  ./gradlew testDebugUnitTest
  ```
- Skip the `cargo-ndk` invocation if you already built `app/src/main/jniLibs`:
  ```sh
  ./gradlew assembleDebug -PskipRustBuild=true
  ```

Generated `.so` files live under `android/app/src/main/jniLibs/` and are
git-ignored.

## Install on a phone

Enable USB debugging on the phone, connect it to your PC, and install the debug
APK:

```sh
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

## Import a phone certificate and private key

rustauto does not bundle or download any certificates or keys. Supply your own
Android Auto phone certificate PEM and matching private key PEM on the phone
(for example, copy them to the phone's `Downloads/` folder via `adb push` or
MTP, then delete the temporary copies after importing):

1. Open **rustauto** on the phone.
2. Tap **Import certificate**.
3. Pick the certificate PEM file first, then pick the matching private key PEM
   file in the system document picker (`ACTION_OPEN_DOCUMENT`).
4. Rust validates the PEM syntax and checks that the private key matches the
   leaf certificate's public key before copying both files into app-private
   storage (`filesDir/identities/`). If validation fails, the exact error is
   shown in **Last error** and nothing is saved.
5. On every app or service start, the saved files are reloaded into Rust via
   `nativeImportIdentity`. Private key contents are never logged.

## Desk testing with Google's DHU

See [`docs/desk-testing.md`](../docs/desk-testing.md) for DHU installation
details. To test the Android app against the DHU on your PC:

1. Forward TCP port `5277` from the PC to the phone over `adb`:
   ```sh
   adb forward tcp:5277 tcp:5277
   ```
   (If you previously ran `rustauto-desk` on the PC, stop it first so port
   `5277` is free.)
2. Open **rustauto** on the phone (after importing your certificate and key) and
   tap **Start desk mode**. The foreground service binds `127.0.0.1:5277` on
   the phone and shows `Listening on 127.0.0.1:5277`.
3. On the PC, start Google's Desktop Head Unit:
   ```sh
   $ANDROID_HOME/extras/google/auto/desktop-head-unit
   ```
4. Watch **Session state** progress to `Ready`, **Head unit** populate,
   **Video** show the negotiated resolution and frame rate, and **Frames sent**
   climb while the colour-bar test pattern with seconds counter and frame
   number plays in the DHU window.
5. To inspect Rust and Kotlin logs live:
   ```sh
   adb logcat -s rustauto
   ```
6. Tap **Stop** in the app (or in the foreground notification) to trigger a
   graceful shutdown. When finished with desk testing, remove the port forward
   if you want to run `rustauto-desk` directly on the PC again:
   ```sh
   adb forward --remove tcp:5277
   ```

## Car app probe (debug builds)

A feasibility spike for Milestone 2: rustauto binds to a car app's
`CarAppService` as its host, the way Android Auto would, and shows what the
app draws. No head unit or certificate is needed. Background in
[`docs/car-app-host.md`](../docs/car-app-host.md).

1. Install Vela Maps (`app.vela`) and open it once on the phone so it has its
   permissions and map data.
2. Install a debug build of rustauto, open it, and tap **Car app probe
   (debug)**. The button only appears in debuggable builds.
3. Pick the app (Vela Maps is listed first) and tap **Start probe**.
4. Read the log. `PASS: handshake accepted` means the app's `HostValidator`
   allows rustauto; `PASS: first frame drawn` and `Frames: N (has content)`
   mean the app is drawing into our surface. `FAIL:` lines show where and why
   it stopped.
5. To keep the log and a frame:
   ```sh
   adb logcat -d -s rustauto-carhost > carhost.log
   adb exec-out run-as dev.rustauto.app cat files/carhost/first.png > first.png
   ```

## Architecture notes

- `UsbAttachActivity`: handles `android.hardware.usb.action.USB_ACCESSORY_ATTACHED`
  (`res/xml/accessory_filter.xml` matching manufacturer `"Android"`, model
  `"Android Auto"`), calls `detachFd()` directly on the original
  `ParcelFileDescriptor` (never `dup().detachFd()`), and hands the raw fd to
  `RustAutoService` -> `nativeStartUsb`. Rust closes the fd exactly once.
- `RustAutoService`: `connectedDevice` foreground service enforcing one session
  at a time across both TCP desk mode and USB accessory mode.
- `TestPatternEncoder` + `VideoPacer`: `MediaCodec` H.264 Baseline encoder
  (no B-frames, ~4 Mbps, 1 s IDR interval, `KEY_LATENCY = 1` on API 30+,
  `KEY_PRIORITY = 0`) fed by `surface.lockHardwareCanvas()` and paced before
  the encoder using the head unit's `max_unacked` credit window.
