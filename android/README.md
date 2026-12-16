# Android shell (not started)

A thin Kotlin app. Planned pieces:

- `UsbAttachActivity`: receives `USB_ACCESSORY_ATTACHED`, opens the accessory,
  calls `detachFd()` on the original `ParcelFileDescriptor`, and passes the int
  to Rust. Rust owns and closes it.
- `UsbAoaService`: foreground service, type `connectedDevice`. On Android 14+
  declare `CHANGE_NETWORK_STATE` to meet that type's prerequisites.
- Video: `MediaCodec` H.264 encoder (Baseline, no B-frames, `KEY_LATENCY` 1,
  `KEY_REPEAT_PREVIOUS_FRAME_AFTER`) fed by an OpenGL compositor that draws
  only when Rust says the video window has room.

Loads `librustauto.so` built from `crates/aap-jni` with `cargo ndk`.
