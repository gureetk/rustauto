# Android app (`ca.gureet.rustauto`)

The Android app, in Kotlin, over `crates/aap-jni` (`librustauto.so`). It draws
the car screen (a navigation app's map and screens, music, messages, calls and
an app launcher), encodes it with `MediaCodec` as H.264 Baseline video, and
streams it to a car over USB or to Google's Desktop Head Unit (DHU) over `adb
forward`. Rust speaks the protocol. Without a navigation app it shows a test
pattern.

## Prerequisites

- [rustup](https://rustup.rs). It installs the Rust version and Android target
  named in [`rust-toolchain.toml`](../rust-toolchain.toml) by itself. For x86_64
  Android emulators, also run this inside the repository:
  ```sh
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
- Run the unit tests, which need neither a phone nor the NDK:
  ```sh
  ./gradlew testDebugUnitTest -PskipRustBuild=true
  ```
- Run Android's own checker, as CI does (no NDK required):
  ```sh
  ./gradlew lintDebug -PskipRustBuild=true
  ```
  Any new finding fails it. Older ones are listed in `app/lint-baseline.xml`.
  Fix a new finding, or suppress it in the code with a reason. Only regenerate
  the list, with `./gradlew updateLintBaselineDebug`, when neither fits.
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

The application id is `ca.gureet.rustauto`. Earlier builds used
`dev.rustauto.app`, which Android treats as a different app: uninstall it
(this also deletes its imported certificate and key), then import the
certificate and key again in the new app.

```sh
adb uninstall dev.rustauto.app
```

Other handy commands:

```sh
# Remove rustauto and everything it stored.
adb uninstall ca.gureet.rustauto
# Check that a certificate and key are saved (debug builds only).
adb shell run-as ca.gureet.rustauto ls -l files/identities
# Clear rustauto's data without uninstalling.
adb shell pm clear ca.gureet.rustauto
```

## The key that signs test builds

Android installs an update only if it is signed with the same key as the app
already on the phone. Otherwise you have to uninstall first, which deletes the
imported certificate, the settings and the saved logs. CI signs its APKs with
one fixed key, kept in the repository secret `TEST_BUILD_KEY`.

CI names the download `rustauto-debug-apk` when it used that key, and
`rustauto-debug-apk-throwaway-key` when the secret wasn't available, as on
Dependabot's pull requests. Don't install that second kind on a phone you use.

To make the key, run this on macOS or Linux:

```sh
cd ~
openssl req -x509 -newkey rsa:2048 -nodes -days 10000 \
  -subj "/CN=rustauto test builds" -keyout rustauto-tmp.pem -out rustauto-tmp.crt
openssl pkcs12 -export -name androiddebugkey -passout pass:android \
  -inkey rustauto-tmp.pem -in rustauto-tmp.crt -out rustauto-test-key.p12
rm rustauto-tmp.pem rustauto-tmp.crt
base64 < rustauto-test-key.p12 | tr -d '\n' > rustauto-test-key.txt
```

Save the contents of `rustauto-test-key.txt` as a [new repository
secret](https://github.com/gureetk/rustauto/settings/secrets/actions/new) named
`TEST_BUILD_KEY`, then delete that file. Keep a private backup of
`rustauto-test-key.p12`: GitHub never shows a secret again, and a new key means
uninstalling once more. Never commit it. The name `androiddebugkey` and the
password `android` are what Gradle expects of a debug key, so the file itself is
what has to stay private.

To make builds from your own computer install over CI's, copy
`rustauto-test-key.p12` to `~/.android/debug.keystore`.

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
   leaf certificate's public key before saving both in one file in app-private
   storage (`filesDir/identities/`). If validation fails, the exact error is
   shown in **Last error** and nothing is saved.
5. On every app or service start, the saved pair is reloaded into Rust via
   `nativeImportIdentity`. Private key contents are never logged.

## Settings on the phone

The first screen shows the connection, with **Restart picture**, **Reconnect to
the car** and **Stop**, then anything still to set up. Under it:

- **Cars**: **Default settings**, which every car follows, and a page for each
  car that has connected. A change on a car's page is for that car only. Cars
  are told apart by what their head unit says (maker, model, year and serial
  number), which stays on the phone and out of the logs.
  - **Display**: map app; day, night and colors; layout; picture size and
    position (black edges on each side and the size of text and buttons, which
    apply at once).
  - **Buttons**: steering wheel and car screen buttons, and returning after a
    call.
  - **Advanced**: driver display (with its own black edges), video and touch.
- **Messages**, **Phone calls** and **Music apps**, the same for every car.
- **Certificate, logs and status**, which also starts desk mode.

## Desk testing with Google's DHU

See [`docs/desk-testing.md`](../docs/desk-testing.md) for DHU installation
details. To test the Android app against the DHU on your PC:

1. Forward TCP port `5277` on the PC to rustauto's socket on the phone over
   `adb`:
   ```sh
   adb forward tcp:5277 localabstract:rustauto
   ```
   (If you previously ran `rustauto-desk` on the PC, stop it first so port
   `5277` is free.)
2. Open **rustauto** on the phone (after importing your certificate and key) and
   tap **Start desk mode**. It shows that it's waiting for the Desktop
   Head Unit. The socket only accepts `adb`, so no other app on the phone can
   pose as a car.
3. On the PC, start Google's Desktop Head Unit:
   ```sh
   $ANDROID_HOME/extras/google/auto/desktop-head-unit
   ```
4. Watch **Session state** progress to `Ready`, **Head unit** populate,
   **Video** show the negotiated resolution and frame rate, and **Frames sent**
   climb while the DHU window shows the car screen, or the colour-bar test
   pattern if no navigation app is installed.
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

## Show a navigation app on the car screen (Milestone 2)

rustauto hosts a car app's `CarAppService` the way Android Auto would, and
streams the map it draws to the head unit. Background in
[`docs/car-app-host.md`](../docs/car-app-host.md).

1. Install Vela Maps (`app.vela`) and open it once on the phone so it has its
   permissions and map data.
2. In rustauto, open **Default settings** (or the car) and pick it under **Map
   app** (Vela Maps is the default when it's installed). **Test pattern** (debug builds only) brings back the colour bars.
   The choice applies from the next session.
3. Start desk mode and the DHU as above. **Car screen** shows the app's
   progress; the DHU shows a status card until the app's first frame, then
   the map.
4. Logs:
   ```sh
   adb logcat -s rustauto rustauto-carhost
   ```
   `rustauto-carhost` covers the handshake with the app and its surface;
   `rustauto` covers the session, compositor and encoder.

## Turn cards (Milestone 3)

While the app navigates, rustauto draws its turn card (maneuver arrow,
distance, street), the next step, lane guidance and an ETA card (time left,
distance, arrival) over the map, and tells the app which part of the map the
cards leave clear. Background in
[`docs/car-app-host.md`](../docs/car-app-host.md#how-milestone-3-draws-turn-cards).

1. Set up as in Milestone 2 above, with Vela Maps chosen, and start desk mode
   and the DHU.
2. On the phone, start navigating in Vela to somewhere a few streets away.
3. The DHU should show the cards in a column on the left, with Vela's map and
   vehicle marker in the clear area on the right. Turn cards hide again when
   navigation ends.
4. Logs:
   ```sh
   adb logcat -s rustauto rustauto-carhost
   ```
   Look for `app called navigationStarted`, `guidance: turn card, ETA card` and
   `visible area …, stable area …`.

## Split-screen dashboard (Milestone 4)

The car screen shows a rail on the driver's side (clock, navigation app,
music, split/full toggle, exit to the car's screen), the map with the turn
card in its corner, and a music player: in split screen a panel beside the
map, or a strip under it on portrait screens; in full screen a floating mini
player over the map. The player and turn card grow a little on wide or large
screens. Background in
[`docs/car-app-host.md`](../docs/car-app-host.md#how-milestone-4-lays-out-the-car-screen).

1. In rustauto, open **Default settings** (or the car), then **Layout**:
   - **Mini player in full screen**: Right (default), Left or Hidden. Hidden
     suits a car with its own media screen. Split screen always has the
     music player.
   - **Music player on tall screens**: Large, Standard (default) or
     Compact, for the strip under the map in split screen.
   - **Notification access**, under **Messages** on the first screen: tap **Allow notification access** and turn rustauto on. On
     Android 13 and later a sideloaded app may show "Restricted setting":
     open App info for rustauto, tap ⋮, choose **Allow restricted settings**,
     then try again.
2. Play something in a music app on the phone, then start desk mode and the
   DHU as above. To try a portrait screen, start the DHU with
   [`dhu/portrait.ini`](dhu/portrait.ini): `desktop-head-unit -c
   path/to/rustauto/android/dhu/portrait.ini`. For a long 1920x720 screen,
   use [`dhu/wide.ini`](dhu/wide.ini) the same way. Press N in the DHU
   window to switch between day and night (with the car screen theme on
   Automatic, the widgets and the map follow).
3. Tap the rail and the player's buttons in the DHU window: the toggle
   switches split and full screen (and is remembered), the arrow button
   goes full screen, Previous, Play/Pause and Next control the music app,
   and the exit button (**Car screen** behind the apps button since
   Milestone 7) shows the head unit's own screen. To come back from it, tap
   **Show rustauto on the car** in the phone app or its notification, where
   Restart picture was. Since Milestone 7 the note opens the music app full
   screen (below).
4. Logs:
   ```sh
   adb logcat -s rustauto rustauto-carhost
   ```
   Look for `dashboard: …`, `touch: head unit …`, `car screen tap: …`,
   `media session: …` and `visible area …, stable area …`.

## Vela's own screens (Milestone 5)

rustauto draws the app's own screens the way Android Auto does: with no
destination set, Vela's buttons over the map (search, nearby places, saved
places, settings, recentre, zoom), its list of nearby places, search with an
on-screen keyboard, route previews with Go, and its settings. Taps go back to
the app. Background in
[`docs/car-app-host.md`](../docs/car-app-host.md#how-milestone-5-draws-the-apps-screens).

1. Set up as in Milestone 2 above, with Vela Maps chosen, and start desk mode
   and the DHU. Don't start navigation on the phone.
2. Vela's buttons should show over the map: a row of pills in the top-right
   corner and round recentre and zoom buttons in the bottom-right corner,
   above the mini player.
3. Try, in the DHU window:
   - Zoom in and out, and recentre: the map should change.
   - The list button: a card of nearby places opens on the left and the map
     moves to its right. Scroll it with a drag. Tap a category (gas, coffee),
     then a place: a route preview with each route's time, distance and
     road (up to three, as Vela sends them). Tap a route to pick it; Go
     starts it. The back arrow goes back.
   - Switch to split screen with a list open: the card stays under half the
     map.
   - Search: a full-screen search opens. Tap the box for the keyboard, type
     a place and tap the search key, then tap a result.
   - Settings: the toggles switch, and the back arrow returns to the map.
   - Go on a route preview: navigation starts, with turn cards.
   - Drag the map: it pans. Double tap: it zooms in.
4. Logs:
   ```sh
   adb logcat -s rustauto rustauto-carhost
   ```
   Look for `screen: …` when a screen opens, `car screen tap: …` for each
   tap, and `FAIL: … was rejected by the app` if the app turned one down.

Touch on the map goes to the app too:

- Drag to pan, and let go while moving to fling.
- Pinch with two fingers to zoom (the DHU window takes one mouse pointer, so
  this needs a touch screen head unit or the car), or double tap to zoom in.
- Logs show `map: drag (… moves)`, `map: zoom x…`, `map: double tap` and
  `map: tap at …`.

## Messages on the car screen (Milestone 6)

New messages from Signal, Google Messages, WhatsApp and other apps that
support Android Auto show on the car screen: a banner in the music player's
place, the conversation beside the map, read aloud on the phone, and quick
replies. Background in
[`docs/car-app-host.md`](../docs/car-app-host.md#how-milestone-6-shows-messages).

1. Allow **Notification access** under **Messages** as for
   Milestone 4 (it was called Media access before). On the same page check the switches: show new messages, show the message
   text, read new messages aloud (off by default). Apps show in the list
   once each has had a message; quick replies can be edited and added (up
   to six).
2. Start desk mode and the DHU as above, with music playing so the player
   shows. Keep the phone's volume up: the voice comes from the phone (in the
   car it goes over Bluetooth, like Vela's voice).
3. Send the phone a message from another phone or computer (Signal
   Desktop, Messages for web), or ask someone to. Then, on the DHU:
   - split screen: a banner on top of the music panel with the sender, the
     message, Read and Reply, and a blue line counting down 8 seconds; the
     song and its buttons stay under it. Full screen: a row beside the mini
     player, which shrinks to art, Play/Pause and Next. Try the portrait
     screen too (`dhu/portrait.ini`): the strip splits;
   - tap the banner: the conversation opens beside the map and is read
     aloud (music pauses), the message outlined in blue while it reads. Stop
     stops it; read to the end, it's marked read in the app;
   - Reply: tap a suggestion or a quick reply. It shows as sent with Undo
     for 3 seconds, then goes, and the panel closes. Check the other phone
     got it. Try Undo once too;
   - Mark read: the app's notification on the phone should go;
   - the speech bubble on the rail shows how many conversations are unread
     and lists them; Mark all read clears them;
   - the map, music, and toggle buttons still work with the panel open, and
     the map stays centred beside it.
4. Logs:
   ```sh
   adb logcat -s rustauto
   ```
   Look for `messages: watching notifications, listener connected` when
   the car connects, then `messages: notification from app 3: template
   MessagingStyle, …, actions [...]` for each message that comes in
   (never its text), `messages: new message from …`, `messages: tap
   …`, `messages: reading aloud (… characters)` and `messages: reply sent to
   …`. `messages: skipped a notification from app 3: …` says why one didn't
   show, and `gave no reply action … so no Reply` why Reply is missing:
   Signal and Molly leave out Reply and Mark read while the app is locked,
   when **Notifications › Show** isn't "Name and message", and for message
   requests. If the listener says `not connected`, rustauto asks
   Android to reconnect it; if it stays that way (it can after `adb install
   -r`), turn rustauto's notification access off and on.

## Music apps full screen (Milestone 7)

The rail's music button opens a music app full screen, as Android Auto
does: Now Playing with big art and controls, the app's library as tabs,
lists and grids, search and the queue. Any app that supports Android Auto
can show up; each app decides whether it lets rustauto browse it. Background
in [`docs/media-host.md`](../docs/media-host.md).

1. Install your music apps and open each once on the phone (sign in, let
   them load). Allow **Notification access** under **Music apps** as for
   Milestone 4: some apps only let apps with it browse them, and it keeps
   Now Playing working for apps that refuse.
2. In **Music apps**, tap **Check media apps**. Each app shows **Works** (with its tabs or item
   count and whether it has search), **shows nothing**, **doesn't let
   rustauto browse it**, or **didn't answer**.
3. Start desk mode and the DHU as above, then tap the note on the rail. The
   app that's playing opens (else the one used last, else the list of media
   apps). On the DHU:
   - tap the app's name at the top left to switch apps;
   - tap tabs, folders and songs; drag to scroll; back is at the top left;
   - the search button opens rustauto's keyboard; the magnifier key searches;
   - the bars button (or playing something) opens Now Playing: Previous,
     Play/Pause, Next, the app's own buttons, and a tap on the progress bar
     seeks; the list button goes back to browsing and the queue button shows
     what's next;
   - the note again or the navigation button goes back to the map, and the
     toggle (it shows the split-screen icon while the music app is open) goes
     back to split screen. Tapping the music panel, the strip or the mini
     player (not its buttons) opens the music app too.
4. Logs:
   ```sh
   adb logcat -s rustauto
   ```
   Look for `media apps: …`, `media screen: open, …`, `media app 3:
   connected` (or `refused rustauto`, `connected but its tree is
   empty`, `no answer`), `… items`, `media screen tap: …`, and `media
   app check: …` from the settings check.

## The Material 3 car screen (Milestone 8)

The whole car screen in the "Native Material 3" design: the map full bleed
with rustauto's widgets floating over it, day and night themes, and motion.
Background in
[`docs/car-app-host.md`](../docs/car-app-host.md#how-milestone-8-moves-things).

1. In rustauto, open **Default settings**, then **Day, night and colors**, and set **Car screen theme** to
   Automatic (follows the car, then the phone's dark theme), Light or Dark.
   The sliders under it let the map show through the turn card and the
   split-screen music player (solid by default). The rail shows the phone's battery
   and Wi-Fi or mobile signal under the clock.
2. Play music on the phone, start desk mode and the DHU as above, once with
   no config (800x480), once with [`dhu/portrait.ini`](dhu/portrait.ini) and
   once with [`dhu/wide.ini`](dhu/wide.ini):
   ```sh
   desktop-head-unit -c path/to/rustauto/android/dhu/portrait.ini
   desktop-head-unit -c path/to/rustauto/android/dhu/wide.ini
   ```
3. Check, on each:
   - The rail is a pill with the clock and round app icons (Vela, the music
     app, Molly), evenly spaced, the selected one in a round highlight, and
     a red count on the messages icon.
   - Idle: the search card in the map's top-left corner ("Search Vela Maps",
     then round chips for Vela's other buttons); tapping the box opens
     Vela's search. The map buttons are one pill in the top right.
   - Navigating: the turn card (green by day, teal at night) with its "Then"
     tab, and the trip card with End under it; the
     map buttons stay top right.
   - Music: on its blurred album art, in the split-screen card, the portrait
     strip (try Large, Standard and Compact) and the full-screen mini player.
   - Press N in the DHU window (Automatic): the widgets and Vela's map switch
     between day and night together.
   - A message (from another phone): in split screen the banner is a card
     above a smaller music card; in portrait and full screen it sits beside
     the music. It slides in, its line along the top counts down smoothly,
     and it fades out. Read is grey, Reply is the accent colour.
   - Tap the note on the rail: the music app full screen fades and slides
     in; Now Playing is on the album art; closing fades it out.
   - Turn the phone's animations off (Developer options, Animator duration
     scale: off): every transition becomes a short fade.
4. Logs: `adb logcat -s rustauto rustauto-carhost`.

## Architecture notes

- `UsbAttachActivity`: handles `android.hardware.usb.action.USB_ACCESSORY_ATTACHED`
  (`res/xml/accessory_filter.xml` matching manufacturer `"Android"`, model
  `"Android Auto"`), opens the accessory through `UsbConnection` and starts
  `RustAutoService`.
- `UsbConnection`: the USB connection, which outlives the sessions on it. Calls
  `detachFd()` directly on the original `ParcelFileDescriptor` (never
  `dup().detachFd()`) and hands the raw fd to `nativeOpenUsb`. Rust closes it
  exactly once, when the accessory is unplugged, and it's never opened twice.
- `RustAutoService`: `connectedDevice` foreground service enforcing one session
  at a time across both desk mode and USB accessory mode
  (`nativeStartUsb`). After a USB session it waits for the car to start the
  next one, unless the user pressed Stop.
- `VideoEncoder` + `VideoPacer` + `FrameSchedule`: `MediaCodec` H.264
  Baseline encoder (no B-frames, ~4 Mbps, an IDR when the head unit needs one
  and otherwise every 60 s, `KEY_LATENCY = 1` on API 30+, `KEY_PRIORITY = 0`),
  paced before the encoder: by the head unit's `max_unacked` credit window
  (`VideoPacer`), and by the frame rate limit and the changes in the picture
  (`FrameSchedule`, set by `VideoTuning` in **Video and touch**).
  Each frame is composed by the GL compositor.
- `compositor/`: EGL + GLES2 compositor that draws a z-ordered `LayerStack`
  into the encoder's input surface, on the encoder's draw thread. Layers are
  `SurfaceTexture`s created detached from GL, so a car app's surface exists
  before the GL thread attaches it and stays valid until the app lets go.
  Z slots: base (the map), the app's screen, status, media, dashboard.
- `projection/`: one `Scene` per session decides the layers. `CarAppScene`
  hosts the chosen app with the dashboard (rail, player, turn card) above it
  and a status card over the map until its first frame, and handles taps on
  the dashboard; `TestPatternScene` draws the Milestone 1 pattern as a layer.
- `dashboard/`: layout, painting and tap handling for the car screen.
  `media/`: the phone's media session for the player, and for the media
  screen the media apps (`MediaApps`), the connection to one
  (`MediaBrowserHost`), art loading (`MediaArt`) and the settings check
  (`MediaAppCheck`).
- `mediascreen/`: the music app full screen. `MediaScreen` keeps the
  driver's place (view, tab, folders, search) and turns taps into calls to
  the app; `MediaLayout` places everything in dp; `MediaPainter` draws it.
- `theme/`: what the screens share: colours, motion, cards, icons and text
  (`Icons`, `Drawing`), other apps' names and icons (`AppDetails`), and one
  finger's taps, scrolling and flings on a list (`ListTouch`).
- `overlay/`: the turn cards. `OverlayLayout` places them in dp for the head
  unit's dpi and works out the clear area; `TurnCardPainter` draws them;
  `NavFormat` formats distances and times.
- `carhost/CarAppBridge`: host side of the Car App Library protocol for one
  app (bind, handshake, lifecycle, surface handoff sized to the head unit's
  visible area and dpi, visible and stable areas, reconnect if the app's
  process dies). `carhost/NavigationReader` turns its navigation template and
  trip into the turn cards; `carhost/TemplateReader` turns any template
  into the `CarScreen` that `template/` lays out, draws and takes taps for.
