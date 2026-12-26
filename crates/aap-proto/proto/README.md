# AAP `.proto` files

`Navigation.proto` is rustauto's own. Its message ids and field numbers follow
the navigation channel documentation of
[`mrmees/open-android-auto`](https://github.com/mrmees/open-android-auto)
(GPL-3.0-or-later) and were checked against its capture of Android Auto.

`Wifi.proto` is copied unmodified from the [`android-auto`](https://crates.io/crates/android-auto)
crate, version 0.3.8, directory `protobuf/`. Its `Bluetooth.proto` is only
needed for wireless setup, so it isn't here:

- `Wifi.proto`: the main AAP protocol (package `androidauto.wifi`, despite
  the name). Derived from aasdk's protocol definitions.

Licence: LGPL-3.0-or-later (the `android-auto` crate's licence). LGPL-3.0
material may be distributed under GPL-3.0, so it is compatible with
rustauto's GPL-3.0-or-later.

The files are proto2 and compiled at build time by `build.rs` using protox, a
pure-Rust protobuf compiler, so no `protoc` install is needed.

When updating, copy the files again from a newer `android-auto` release (or
another source with a GPL-compatible licence), record the version here, and
keep local edits in separate commits so they are easy to re-apply.
`mrmees/open-android-auto` has more complete, extended definitions if these
turn out to be missing fields; check its licence first.
