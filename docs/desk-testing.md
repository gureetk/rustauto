# Desk testing

No car needed. Two head units to test against:

## Google's Desktop Head Unit (DHU)

Ships with the Android SDK (SDK Manager, "Android Auto Desktop Head Unit
Emulator"). It talks to the phone over TCP via adb:

```sh
adb forward tcp:5277 tcp:5277
./desktop-head-unit
```

For rustauto this means the transport must also accept a TCP stream, not only
a USB accessory fd. The reader/writer threads are generic over `Read`/`Write`
for this reason.

## The `android-auto` crate

A head-unit implementation in Rust (LGPL-3.0, compatible with our GPL-3.0).
Useful for scripted integration tests on Linux: run its head unit against our
core over a socket pair or TCP.

## Later: in-car probe (deferred)

Real cars can be stricter than the DHU (certificate checks, cipher suites).
When there is time, a probe build should log the ClientHello, video configs,
margins and `max_unacked` from each car.
