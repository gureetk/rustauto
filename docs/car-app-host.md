# Hosting car apps: feasibility notes

Milestone 2 needs rustauto to act as the Car App Library host that a
navigation app's `CarAppService` talks to, in place of Android Auto
(`com.google.android.projection.gearhead`). These notes record what was
checked before building it, and how Milestone 2 does it. Code:
`android/app/src/main/java/ca/gureet/rustauto/carhost/CarAppBridge.kt`.

## Will Vela Maps accept a host that isn't Google's?

Yes, by its source code. `VelaCarAppService.createHostValidator()` returns
`HostValidator.ALLOW_ALL_HOSTS_VALIDATOR` (added 2026-07-07, so Vela works
with any head unit or the DHU). Vela uses `androidx.car.app` 1.8.0-rc01.

How the check works (`CarAppBinder` in androidx):

1. The host calls `ICarApp.onHandshakeCompleted(HandshakeInfo(hostPackage, apiLevel))`.
2. The app checks that `hostPackage` belongs to the calling UID, then asks its
   `HostValidator`. The default validator only allows hosts that hold
   `TEMPLATE_RENDERER` or are on an allow-list of package names and signing
   digests (Google's hosts). `ALLOW_ALL_HOSTS_VALIDATOR` skips that.
3. The API level must be within the app's min and latest level.
4. Since the August 2026 security fix (1.8.0-rc01), every later call must come
   from the UID that completed the handshake. A host must wait for the
   handshake reply before `onAppCreate`.

Apps that keep the default validator will reject rustauto. For them the
options are a PR adding rustauto's signing digest to their allow-list, or a
user-built copy with the validator relaxed. The `TEMPLATE_RENDERER` permission
trick no longer helps: the permission is defined by Google's host and only
old library versions trusted it from any app.

Note: on a real car, Google's Android Auto refuses sideloaded navigation apps
(it asks Play who installed the app; Vela's own source notes this). rustauto
replaces Android Auto entirely, so that check does not exist on our path.

Confirmed on a phone on 2026-12-16 with the debug Car app probe: Vela
(library 1.8.0-rc01, API levels 1..8) accepted the handshake at level 8 from
`dev.rustauto.app` (rustauto's id before it became `ca.gureet.rustauto`), ran `onAppCreate`/`onAppStart`/`onAppResume`, registered a
surface callback, drew its first frame about 120 ms after the surface was
sent, and returned a `PlaceListNavigationTemplate`. The map showed in the
probe's preview.

## Host protocol, in the order the spike drives it

| Step | Call | Notes |
| --- | --- | --- |
| 1 | `bindService(Intent("androidx.car.app.CarAppService").setComponent(...))` | Needs a `<queries>` entry for the action on Android 11+. |
| 2 | `ICarApp.getAppInfo` | Returns `AppInfo`: library version, min and latest API level. |
| 3 | `ICarApp.onHandshakeCompleted` | The `HostValidator` runs here. |
| 4 | `ICarApp.onAppCreate(ICarHost, intent, configuration)` | The configuration carries the car screen's dpi and size. |
| 5 | `onAppStart`, `onAppResume` | |
| 6 | `ICarApp.getManager("app")` → `IAppManager.getTemplate` | Template comes back as a `TemplateWrapper`. Fetch again on `IAppHost.invalidate()`. |
| 7 | App calls `ICarHost.getHost("app")`, then `IAppHost.setSurfaceCallback` | |
| 8 | Host calls `ISurfaceCallback.onSurfaceAvailable(SurfaceContainer)`, `onVisibleAreaChanged`, `onStableAreaChanged` | The app then draws into the surface. |
| 9 | App calls `getHost("navigation")` → `INavigationHost.updateTrip` | Trip data for turn cards (Milestone 3). |

All payloads are `Bundleable`s made by the library's `Bundler`, so the host
depends on `androidx.car.app:app` for the AIDL stubs and model classes.

## How Milestone 2 does it

Vela draws its car map with OpenGL: a live MapLibre `MapView` in a
`Presentation` on a `VirtualDisplay` that targets the host's surface (its
`carLiveMap` setting, on by default). It falls back to software snapshots
(`Surface.lockCanvas()`) for the rest of a session only if the live map
fails: an exception, no frame within 6 s, a GL error, or the presentation
dismissed four times. Either way the app's surface is a `SurfaceTexture`, and
a GL compositor draws it into the encoder's input surface each frame, so
rustauto doesn't care which one Vela uses. Under rustauto Vela uses the live
GL map (confirmed on the DHU, 2026-12-16; `adb logcat -s VelaCar` shows
`live car map on a 800x480 display …`).

- When the head unit starts video, `CarAppScene` creates the app's layer at
  the size of the visible area (the stream minus the head unit's margins) and
  starts `CarAppBridge`. `onAppCreate` gets a configuration with the head
  unit's dpi and the visible area in dp; the surface goes out with the same
  size and dpi, and the visible and stable areas are the whole surface.
- The `SurfaceTexture` is created detached from GL, so the surface can be
  handed to the app before the encoder's GL thread exists, and it survives
  encoder restarts on focus changes.
- A status card layer sits on top until the app's first frame, and comes
  back with the reason if the app refuses rustauto, stops or crashes, or if
  it hasn't sent its first template 20 seconds after binding (it may hang
  without crashing). An app that answers later than that carries on.
- With no navigation app installed, the card stays and says to install one;
  the rail, music, messages, phone and launcher work as usual, and an app
  installed since can be opened from the launcher. The colour-bar test
  pattern only shows in a debug build with it picked in the settings.
- If the app's process dies, Android restarts it (the binding uses
  `BIND_AUTO_CREATE`) and the bridge runs the handshake again with the same
  surface.
- At teardown the app gets `onSurfaceDestroyed` first; the surface is freed
  once it acknowledges, or after 500 ms.

Confirmed on the DHU on 2026-12-16 (800x480, 160 dpi, no margins): Vela
was bound about 0.6 s after video started, accepted the handshake, got its
surface and showed its map on the DHU. Seen in that run:

- Vela registers a new surface callback whenever it switches screens (for
  example on `navigationStarted` and `navigationEnded`). The bridge sends the
  surface to each new callback, as other hosts do; the old one gets nothing.
- It moves between `NavigationTemplate` and `PlaceListNavigationTemplate`.
  rustauto doesn't draw templates, so search lists and the routing card
  aren't shown on the car screen yet.
- It asks for the `navigation` host once navigation starts. Trip data
  (`updateTrip`) goes there; it isn't logged or used until Milestone 3.

## How Milestone 3 draws turn cards

Android Auto draws a navigation app's turn card from its template, not from
the trip data: `NavigationTemplate.navigationInfo` (a `RoutingInfo` with the
current and next `Step`, or a `MessageInfo`) and
`destinationTravelEstimate`. `updateTrip()` is meant for instrument
clusters. rustauto does the same, and uses the trip only for what the
template leaves out. Code: `carhost/NavigationReader.kt` and `overlay/`.

- Each `IAppHost.invalidate()` makes the bridge fetch the template. A
  `NavigationTemplate` becomes a `NavDisplay`: formatted distances, times
  and arrival, the step's cue (or road name) with its shorter variants, and
  the app's icons loaded from its package (`IconCompat.loadDrawable`, cached
  by resource id). Distance and duration spans in the text are written out.
  Any other template hides the cards.
- `TurnCardPainter` draws the cards over the map, only when the content
  changes. `OverlayLayout` places them in dp scaled by the head unit's dpi.
  Short screens drop the lane image, then the "Then" tab, then the trip card.
  (Milestone 4 moved the cards into the dashboard; see below.)
- Maneuver icons use the app's tint. An untinted icon that is dark and grey
  (a black arrow meant to be tinted) is drawn white so it shows on the dark
  card. If an icon can't be loaded, a built-in arrow for the maneuver type is
  drawn instead.
- The part of the surface the cards leave clear is sent to the app as both
  its visible and stable area (`onVisibleAreaChanged`,
  `onStableAreaChanged`), after every surface handoff and whenever it
  changes. On the DHU at 800x480 and 160 dpi that's `Rect(304, 0, 800, 480)`
  while the cards show. With no cards it's the whole surface.
- Logs (`rustauto-carhost`): `guidance: …` when a card appears or goes
  (not the turns, which would say where you went), and `visible area …, stable area …` when the areas change.

Not drawn yet: the app's action strip and map buttons (they need touch),
junction images, and other templates such as route previews and lists.
(Milestone 5 draws the app's other screens; see below.)

## How Milestone 4 lays out the car screen

The car screen becomes a dashboard: the map fills the screen, and widgets
float over it: a rail on the driver's side, the navigation card in the map's
corner, and a music player. The look is the "Native Material 3" design
(round 5): neutral near-black or off-white cards, the accent only on
Play/Pause and Reply, the turn card in Vela's green, and music on its
blurred album art. Code:
`dashboard/`, `theme/`, `media/`, `projection/Scene.kt`.

- `DashboardLayout` computes everything in dp scaled by the head unit's dpi,
  in pixels of the visible area. A screen narrower than 1.2 times its height
  counts as portrait, so a near-square area such as 800x760 does too.
  Widgets sit 12 dp from the screen's edges and from each other.
  - Landscape: a 72 dp rail down the left, its corners 20 dp. Split screen gives the
    player a card on the right a third of the screen wide, 240 to 300 dp.
    Full screen shows the map with a 400x72 dp mini player pill in a bottom
    corner. On the DHU's 800x480: rail (12, 12, 72x456), turn card
    (96, 12, 280x228), player (524, 12, 264x456).
  - Portrait: the same rail along the bottom and the map above it. Split
    screen puts a music strip 12 dp above the rail: 208, 112 or 80 dp tall
    (the Large, Standard and Compact setting; Standard by default), drawn at
    that size rather than the UI scale. Compact puts "Title · Artist" on one
    line; Large puts the buttons under the text. Full screen shows the mini
    player, as on landscape.
  - The rail: the clock at the top (left on portrait), then the navigation
    app, the music app and the messaging app as round icons (their real
    launcher icons from `PackageManager`, cut to circles by `AppDetails`), and
    Restart picture (a setting, see Video below), the split/full
    toggle and the apps button at the far end. Every button is 56 dp with
    8 dp between them, or down to 6 if that makes room for all of them; the
    lit one gets a round tonal highlight, and unread conversations a badge.
    On a rail still too short, the voice button goes first, then Restart
    picture, then the apps. Tapping the clock opens the phone screen; during
    a call with the phone screen closed, the clock becomes a green chip with
    the call's time.
  - The apps button opens the launcher (`launcher/`) where the media screen
    goes: the car apps (navigation first), Phone, the messaging apps, the
    media apps and Car screen (the car's own screen), as tiles of 88 to
    128 dp. A car app switches the session to it, a media app opens on the
    media screen, and Phone opens the phone screen (`phone/`). A messaging
    app opens its conversations still on the phone (unread first) in the
    message panel, and its tile carries a badge with its unread
    conversations. The messaging apps are the ones whose
    `automotive_app_desc` has `<uses name="notification"/>` (Signal, Molly,
    WhatsApp, Google Messages) plus any app rustauto has seen post a message
    (`MessagingApps`, read on a background thread), less the ones turned
    off in the settings. The car apps and media apps are read in the
    background when the session starts, and again when an app is installed,
    updated or removed (`InstalledApps`). More tiles than fit scroll and fling (`ListTouch`).
  - Motion (`theme/Motion.kt`, `theme/CardMotion.kt`): the launcher grows
    out of the apps button with its tiles coming in one after another, and a
    pressed tile dims and shrinks. A media app, the phone or a messaging
    app's conversations opened from a tile grow out of the tile's icon, as
    phones open apps; opened any other way they rise or slide into place.
    Card transitions move whole layers on the GPU, so only the tile
    cascade, presses, the phone's tab pill and its ringing pulse repaint,
    and only while they move. With the phone's animations off everything is
    a 100 ms fade.
  - The navigation cards go down the map's left side and follow Vela's
    phone screen (`NavOverlays.kt` there). The turn card, at the top, has a 72 dp arrow,
    the distance, and the road in bigger type, in Vela's green by day and
    teal at night, with the lanes on a darker strip along its foot. The
    "Then" tab hangs off its lower left, a shade darker and as wide as its
    text. The trip card is at the map's bottom left, with End, the time left
    in the traffic's colour, and the distance and arrival. Beside a mini
    player on the right it gets narrower, down to 220 dp; with less room
    than that, or a mini player on the left, it stands on top of the
    player. They're 280 dp wide
    (300 over a map 600 dp or wider) and shrink to 85% when the map is
    narrower than 400 dp. Every map app gets the same colours; the
    template's own background colour isn't used.
  - The road is the longest of the step's texts that fits on one line at
    28 dp ("J St" for "Turn right onto J St", as the arrow says the rest),
    except one that loses a number, such as an exit's (`StepText`). If none
    fits, the text wraps at 20 dp.
  - The player and the navigation card grow with the screen: the UI scale is
    the square root of the screen's area in dp over 800x480 dp, between 1 and
    1.4. A 1920x720 screen at 240 dpi (1280x480 dp) gets 1.26. The rail and
    margins stay in plain dp.
  - The mini player setting (Right, Left, Hidden) picks its corner. Hidden
    removes it from full screen, for cars with their own media screen; split
    screen still has the player.
- Day and night (`theme/CarTheme.kt`): the "Car screen theme" setting is
  Automatic (the car's night signal from its sensor channel, or the phone's
  dark theme if the car never sends one), Light or Dark. The same answer
  goes to the car app as the night bits of its configuration (`onAppCreate`,
  then `onConfigurationChanged`), so `CarContext.isDarkMode()` and the map
  match. Logs: `car reports night`, `car screen theme: night`.
- The music widgets are painted on the album art, shrunk to 40 px, blurred,
  made a little more colourful and dimmed by half (`ArtBackdrop`, once per
  track), with white text and the accent Play/Pause in both themes.
- The car app's surface always covers the whole visible area. The dashboard
  is one transparent `CanvasLayer` at `Z_DASHBOARD`, above the map and the
  status card, so the rail stays usable while the app starts or if it fails.
  Switching between split and full screen only repaints it; the app's surface
  never resizes.
- The biggest rectangle of map that nothing covers (`ClearArea`), short of
  the map buttons' pill, goes to the app as its visible and stable area,
  whenever it changes. The two are the same because Vela centres the
  vehicle in the visible area and the street name under it in the part of
  the stable area that's visible: with only the stable area cut short, the
  name sat to the vehicle's left. On the DHU at 800x480 in split screen,
  navigating, that's `Rect(84, 176, 444, 388)`; full screen with the player
  hidden, `Rect(408, 0, 720, 480)`.
- Media: `MediaWatcher` follows the phone's active media session through
  `MediaSessionManager.getActiveSessions()`, which needs notification access
  for rustauto's (empty) `MediaListenerService`. It prefers a playing session
  and sends Previous, Play/Pause and Next through its `TransportControls`. Art is
  scaled to at most 320 px once per track. Without access, the panel says
  where to allow it.
- Video: 24 times a second, the encoder's draw thread takes in every
  layer's newest picture and sends a frame if something changed
  (`FrameSchedule`, `Layer.update()`). A head unit can confirm frames as
  they arrive rather than as it shows them, so the credit window alone
  doesn't show that one is falling behind. Sending a little less than the
  30 fps it asked for, and little while the picture stands still, gives it
  time to catch up. Once nothing has changed for 100 ms the same picture goes
  out 6 more times, because an encoder or a decoder can hold frames back
  until more arrive, and after that once every half second. **Test
  drive settings** in the phone app has the limit (24, 30 or 60 fps,
  never more than the head unit asked for) and a switch for skipping
  unchanged frames. Both apply from the next frame, and the log has them when
  a stream starts, when they change, and in every `video out` line.
- Restart picture: a button on the rail (a setting, on by default), in the
  phone app and in its notification, for a car screen that's stuck. It
  restarts only the video: `nativeRestartVideo()` stops the head unit's video
  stream and starts it again half a second later with a new session id, a new
  encoder and a keyframe. It also asks for projected focus, in case the head
  unit is showing something else. The connection, the car app and the other
  channels carry on.
- Failed frames: a layer that can't be drawn is left out of the frame and tried
  again on the next one (`LayerGuard`). When a whole frame or the phone's
  encoder fails, on either screen, `nativeRecoverVideo()` restarts that stream
  the way Restart picture does: at once, then after 1, 2, 4 and 8 seconds
  (`PictureRecovery`). After that the phone app says that it gave up. Ten
  seconds without a failure, or a start for another reason, begin the count
  again. This restart never asks for the screen, so it can't interrupt a backup
  camera; while the car shows its own screen, the stream waits for the car to
  give the screen back.
- Driver display: newer head units offer the screen behind the steering wheel
  as a second video channel (`display_type` 1). The car's **Driver display** page can
  send a test picture or a map there (off by default, from the next
  connection; switching between them applies at once).
  `aap_core::driver_display` runs that channel beside the main one, and a
  refusal never ends the session. `DriverDisplay` has its own `VideoEncoder`
  and layers. The map's `SurfaceTexture` belongs to the main `Compositor`, so
  that one draws the copy (`mirrorMap()`) into a surface the driver display's
  compositor shows as a layer (`MapMirror`). It fills the
  driver display, with the main
  screen's zoom and panning. To keep it sharp, the app's surface grows to the
  driver display's size (`MapFrame`): the main screen shows the middle of it,
  and the visible and stable areas sent to the app stay inside that part, so
  the vehicle stays there. It keeps going while
  the car shows its own main screen, and goes blank when the app stops
  drawing. A failed copy is given up on without touching the main screen.
  The third choice is the map app's own map (`DriverAppMap`): a second
  `CarAppBridge` binds the same app with a `SessionInfo` for the instrument
  cluster (Car App API level 6), so the app gets a second session with a
  surface of its own at the driver display's size and its own camera. The
  main screen's map isn't touched. It runs only while the car shows the
  stream, follows the app on the main screen, and says so if the app has no
  map for that screen (Vela Maps needs a version that draws one). The car says
  which edges it draws its gauges over (`content_insets`, field 2 of the video
  config's `UiConfig`); the app is told to keep the vehicle inside them
  (`DriverMapLayout`). A setting that applies at once adds a pill with the next
  turn, the time and distance left and the arrival (`TripPillPainter`, off). Its
  turn is in the main screen's turn card colour.
  Some cars fade the edges under their gauges, or draw a turn strip of their
  own from turn data on the navigation channel. A further setting claims
  navigation: a navigation focus request, and while the map app has a route,
  `ACTIVE` on the navigation channel and the next turn from the app's
  `updateTrip` (`CarTurn`): its type, roundabout exit, road and instruction,
  with the destination (0x8006), then the distance and time to both and the
  current road (0x8007). Both are sent every second, or as seldom as the car
  asks, changed or not: Android Auto does the same, and a driver display that
  restarts on a parked car would otherwise hear nothing. What the car says on
  the channel is logged by its message id, and the elements its UI config says
  it draws itself by their numbers (5 is the next turn). A car with a protocol version before
  1.6 takes turns in other messages and gets none. The setting applies at once.
  No car has shown a strip from it yet.
- Touch: touch events go from Rust to `Scene.onTouch()`. `TouchMapping`
  scales them from the head unit's touch screen size (from service
  discovery) to the visible area, or, when the touch screen is exactly the
  video frame's size, shifts them by the margins. A head unit can list more
  than one touch screen; the first one not marked secondary is used, and
  each is logged. **Video and touch** in the phone app
  forces a reading (Shown area, Full video resolution, or Car's own pixels,
  which uses the car's coordinates unscaled for a car that reports a bigger
  touch screen than it sends) from the next touch, and can mark each touch on the car
  screen (`TouchMarker`, its own layer at `Z_DEBUG`) with the car's raw
  coordinates and where they landed; each press is logged as
  `touch: car x,y -> x,y (mode: reading)`. A tap is a press and a release on
  the same button, with 8 dp of slop. Everything else was ignored until
  Milestone 5 (below) sent touches on the app's screen to it.
- Steering wheel buttons: with the setting on (the default), the session
  binds the wheel keys the head unit lists in its input channel's
  `supported_keycodes` (`input::WHEEL_KEYCODES`: call, end call, headset
  hook and the media keys; never the voice key, the rotary knob or the
  D-pad). The head unit then sends their presses over USB instead of
  handling them itself: `SessionEvent::Keys`, `RustAutoCallback.onKey()`,
  `Scene.onKey()`. `WheelKeys` turns each press into one action, on the way
  down: the media keys drive the music app playing (`MediaWatcher`), Call
  answers a ringing call or opens the phone screen, and End call hangs up or
  declines. The voice key (Search or Voice assist) stays with the car,
  because Android blocks rustauto from opening the phone's assistant while
  the phone is locked or another app is in front. Log:
  `head unit keys: [...]` at discovery, `binding the car's keys`, then `key 87 down` and `wheel key KEYCODE_MEDIA_NEXT: next`.
  With the setting off, no keys are bound and they stay with the car (media
  keys over Bluetooth).
- Day and night: when the head unit's sensor channel advertises `NIGHT_DATA`,
  the phone sends a `SENSOR_START_REQUEST` for it as the channel opens. Night
  mode readings (`SensorEventIndication.night_mode`, from the car's light
  sensor or headlights) become `SessionEvent::NightMode` when the value
  changes, then `RustAutoCallback.onNightMode()` and `Scene.onCarNight()`.
  Log: `car night mode: night`. On the DHU, press N to toggle, Shift+N for day
  and Ctrl+N for night (or type `day`, `night` or `daynight` in its console).
- Exit sends a `VideoFocusRequest` with mode `NATIVE` and reason
  `LAUNCH_NATIVE` on the video channel; the head unit shows its own screen and
  the session stays connected.
- Coming back: a head unit can also switch to its own screen by itself
  (native focus nobody asked for), for a call for example, and leave it
  there. The phone hears of it (`SessionEvent::NativeScreen`,
  `RustAutoCallback.onCarScreen()`) and can ask for the screen with a
  `VideoFocusRequest` for mode `PROJECTED`, the request that starts video
  after setup. The head unit answers with projected focus, which starts a new
  stream, or keeps its screen. rustauto asks:
  - when the driver presses Restart picture in the phone app or its
    notification, which both say "Show rustauto on the car" while the car
    shows its own screen;
  - after a call (`phone/CallReturn.kt`, a setting, on by default), if the
    car's screen came up within 5 seconds of the phone ringing, answering or
    hanging up: 2 seconds after the call ends, then twice more. A screen the
    driver chose, or one the car says is only for a moment (mode 3), is left
    alone. This needs the phone permission, and `CallCenter` to see the call.

  Log: `video focus lost`, `The car is showing its own screen`, `asking the
  head unit to show rustauto again`, and every 30 seconds `the head unit has
  shown its own screen for 30 s; still connected`.
- Starting over without a replug: the USB connection outlives a session
  (`UsbConnection`, and `UsbLink` in the core). When one ends with the cable
  still in, because the head unit said goodbye, restarted Android Auto or
  sent something broken, the next one is there at once and waits for the head
  unit's `VERSION_REQUEST`. The notification then says to open Android Auto on
  the car's screen. A head unit that starts over in the middle of a session
  ends it, and the next one answers. After three sessions in a row that each
  lasted less than 10 seconds rustauto stops waiting (`WaitForCar`).

  A head unit that goes quiet while connecting, up to and including its
  answer to the video setup, ends the session 15 seconds after its
  `VERSION_REQUEST`, and rustauto waits for the next one. Waiting for that
  request has no limit. Neither has the request for the car's screen, because
  the driver may have chosen the car's own: that's only logged.

  Reconnect to the car, in the phone app and its notification, does the same
  by hand: it says goodbye if a session is running, then waits. Use it when
  the car's screen is stuck and asking for it back doesn't help. It also
  starts rustauto again after Stop.

  A head unit that resets the USB connection instead is a new connection, and
  Android starts rustauto as it does when the phone is plugged in.

  Unplugging, switching the car off and either side saying goodbye are normal
  endings (`SessionEnd`): they are logged, but don't become the **Last error**
  in the phone app.

  Log: `USB connection 1: opened`, `USB link: waiting for the head unit to
  start over`, `USB link: the head unit started over; ending its last
  session`, `USB link: skipped 480 bytes left over from the last session`,
  `head unit stopped answering while connecting (no service list within 15 s)`
  and `the head unit hasn't answered the request for its screen for 5 s; still
  waiting`.
- Drawing cost: the dashboard is painted on the phone (the head unit only
  decodes the video), with a software canvas on the compositor's thread, and
  only when what it shows changes: once a second at most while music plays
  (progress bar), once a minute for the clock, and on taps, track changes
  and navigation updates.
- Logs (`rustauto`): `dashboard: split, mini player right, ui scale 1.00`, `touch: head unit
  800x480 -> visible area 800x480`, `car screen tap: …`, `media session: …`.

## How Milestone 5 draws the app's screens

Android Auto draws a car app's screens from its templates, in the host's own
style. With no destination set, Vela sends a `NavigationTemplate` with an
action strip (Search, a list button, Saved, Settings) and a map action strip
(recentre, zoom in, zoom out) and nothing else; the list button opens a
`PlaceListNavigationTemplate` of destinations and nearby categories, and
picking one gives a `RoutePreviewNavigationTemplate` with a Go button. Search
is a `SearchTemplate`, Saved and Settings are `ListTemplate`s. rustauto draws
all of these. Code: `carhost/TemplateReader.kt`, `template/`.

- Reading: on every `invalidate()` the bridge fetches the template and
  `TemplateReader` turns it into a `CarScreen`, a plain model of what to
  draw: a header, the action strip, the map action strip, a list of rows
  (title, up to two lines of text, image, place marker, toggle, number,
  chevron), a message, a search box and bottom buttons. Each listener
  (`OnClickDelegate`, `OnCheckedChangeDelegate`, `OnSelectedDelegate`,
  `OnItemVisibilityChangedDelegate`, `SearchCallbackDelegate`) gets a handle,
  an index into the delegates kept with that template. The same template read
  twice gives an equal screen, so it isn't painted again. Distance and
  duration spans are written out, as for turn cards (`AppContent` is shared
  with `NavigationReader`).
- Three shapes, all inside the dashboard's map area (`TemplateLayout`), as
  floating widget cards 12 dp from the map's edges and rustauto's cards:
  - Map screens (`NavigationTemplate`): with no turn card, the action strip
    becomes the design's search card in the map's top-left corner (300 dp):
    the app's Search action drawn as a search box ("Search Vela Maps", a tap
    is the Search action), and its other actions as tonal chips under it,
    titled when they all fit. The card is left out of the app's visible area
    like a place list. While navigating, the strip's icon buttons (Vela's
    volume) join the top of the map buttons' pill, its End button (Vela's
    `ic_car_close`, or in versions before December 2026 a primary icon on a
    red background) is drawn as a ringed X at
    the start of the trip card and tapped there, and titled actions
    (Vela's faster-route offer, Done) stay as pills in the top-right corner.
    The map action strip is one vertical pill of 56 dp buttons in the
    bottom-right corner, above any of rustauto's cards there: the app's
    first button (re-centre) nearest the corner and the rest above it in
    order (zoom in, zoom out).
    The areas sent to the app stop short of that pill, so Vela's speed
    limit sign (drawn in the stable area's bottom right) sits beside it
    rather than under it.
  - rustauto's own map buttons, for car screens that can't pinch, in the
    same pill and only for an app with `ButtonRules`. Zoom in and out show
    where the app has no zoom buttons, as on Vela's drive (told by the
    icons' names, so not when one has none); they send `onScale` by 2
    or a half about the middle of the visible area. The button above
    re-centre brings out four arrows on a card beside the pill (`PanPad`).
    Holding one scrolls the map at 320 dp a second, a tap by about 110 dp
    (`MapMover`, `onScroll`). The arrows go away with a second tap on their
    button, on re-centre, or after 12 seconds without a touch. Vela turns
    the map north up while it's moved, and goes back to the vehicle and its
    own zoom 6 seconds after the last scroll or zoom.
  - When the pill's buttons don't all fit, they shrink to 48 dp, and then
    the arrows' button goes, then the app's from the top, then rustauto's
    zoom, then re-centre. End, when there's no trip card for it, goes last.
  - Map with a card (place lists, route previews, `MapWithContentTemplate`):
    a card in the top-left corner, 42% of the map's width (250 to 400 dp),
    only as tall as its header, rows and buttons, and at most down to the
    mini player if it's on that side. The rows scroll when they don't fit.
    The strips sit to its right. On a map smaller than 640x440 dp the card
    and everything in it are drawn at 85% (the strips stay full size).
  - Route previews: each route is drawn as Google Maps draws one, a bar in
    the route's map colour (blue when chosen), the time large, and the
    distance and the row's other words (the road) under it. The time and
    distance come from the row's `DurationSpan` and `DistanceSpan`. The chosen
    route is outlined, and Go has a direction arrow.
    The card is left out of the visible and stable areas sent to the app, so
    the map centres beside it; the strips stay in, as in Android Auto.
  - The app's home list (its icon in the header, Vela's place list) with
    a Search action: the search box ("Search Vela Maps") goes at the top
    of the card in place of the title, and the strip's other icons (Saved,
    Settings, map only) are one pill in the top-right corner. Vela drops
    Search's title on a small map, so an untitled button is also taken for
    Search when its icon resource's name says so (`AppImage.name`).
  - The Car App Library doesn't say which button is Search or End, so
    rustauto recognises them by how they look, with rules kept per app in
    `ButtonRules`. Only Vela has any; another app's Search and End are drawn
    as ordinary buttons with the rest.
  - Lists without a search box, message or keyboard (Vela's Saved and
    Settings) are drawn as that card beside the map rather than full screen.
  - Full screen (search, messages, panes, grids): a panel card over
    the whole map area (12 dp in from its edges) with a header, rows in a
    centred column up to 760 dp wide, and buttons along the bottom. The mini
    player hides while one shows. The app's surface stays where it is
    underneath.
- Drawing: `TemplatePainter` is a `CanvasLayer` painter at `Z_TEMPLATE`,
  between the map (`Z_BASE`) and the status card and dashboard, so the rail
  and turn card stay on top. It paints only when the screen, scroll, pressed
  row, toast or day/night theme changes, in the Milestone 8 style: widget
  cards in the theme's surface with 28 dp corners, a soft shadow and a
  hairline edge; tonal search boxes, chips, chosen rows and buttons; the
  accent only for the app's primary button (Go), the chosen route's time,
  switches that are on and the keyboard's search key; place markers in the
  accent chip colours; toasts in the inverse colours. App icons are rendered
  once per size and cached. Icon images the app marks as icons (and dark,
  colourless ones) are drawn in the theme's text colour, and an app's own
  tint that would vanish on the card is swapped for it.
- Touch: `CarAppScene` gives each finger to what it lands on first:
  rustauto's rail, player and cards, then the app's screen
  (`TemplateController`), then the map. On the app's screen a press
  highlights a button or row, a drag beyond 8 dp scrolls the list instead
  (and a flick leaves it gliding until it slows or a finger stops it),
  and a release on the same target is a tap:
  - a button or row: `OnClickDelegate.sendClick()`;
  - a toggle row: `OnCheckedChangeDelegate.sendCheckedChange(!checked)`;
  - a row in a selectable list (route options): `OnSelectedDelegate`;
  - a back button: `IAppManager.onBackPressed()` (or closes the keyboard);
  - after scrolling: `OnItemVisibilityChangedDelegate` with the rows now in
    view.
  Every call gets an `OnDoneCallback`; failures are logged.
- Search: tapping the search box opens rustauto's keyboard at the bottom of
  the screen (letters, a numbers page, space, backspace, search). Each key
  sends `sendSearchTextChanged()`, and the search key sends
  `sendSearchSubmitted()`. The text itself isn't logged.
- Toasts (`IAppHost.showToast()`) show as a pill near the bottom for 2 or
  3.5 seconds.
- Logs: `screen: NavigationTemplate, 4 actions, 3 map buttons` when the
  screen changes (`rustauto-carhost`), and `car screen tap: "Search"`,
  `car screen tap: row 2 "Gas stations"` and so on (`rustauto`).

- Map touch: a finger that lands on the map, not on rustauto's cards or the
  app's buttons and list, is turned into the gestures Android Auto sends a
  navigation app on a touch screen (`MapGestures`), with Android's own
  thresholds (`GestureDetector`, `ScaleGestureDetector`):
  - a drag past 8 dp: `onScroll(distanceX, distanceY)`, previous minus
    current position, the first one including the slop so the map stays
    under the finger;
  - lifting a finger that's still moving: `onFling(velocityX, velocityY)` in
    pixels per second, over the last 100 ms, at least 50 dp/s and at most
    8000 dp/s;
  - two fingers: `onScroll` as their midpoint moves, and `onScale(focusX,
    focusY, factor)` about it once their spread has changed by 16 dp;
  - a double tap within 300 ms: `onScale` by 2 at the first tap;
  - a single tap: `onClick(x, y)`, sent 300 ms later once no second tap
    came.
  Coordinates are surface pixels, which are the visible area's. Touches are
  timed when they arrive from the head unit, before the hop to the main
  thread. A finger doesn't need a pan button for this: Vela pans and zooms on
  `onScroll` and `onScale` directly, as on Android Auto's touch screens.
  Logs (`rustauto`): `map: drag (14 moves), fling -1200,0 px/s`,
  `map: zoom x1.62`, `map: double tap`, `map: tap at 412,230`.

Not drawn yet: alerts (`showAlert`), pan mode (`Action.PAN` and its arrow
buttons, for apps that ask for it), compose and media playback actions, and
a driving lock for the keyboard and long lists.

## How Milestone 6 shows messages

Android Auto doesn't run messaging apps in the car. It reads their
notifications: a `MessagingStyle` with the conversation's latest messages, a
reply action (`SEMANTIC_ACTION_REPLY`, with one free-form `RemoteInput`, not
showing a UI) and a mark-as-read action (`SEMANTIC_ACTION_MARK_AS_READ`,
usually invisible). Signal, Google Messages, WhatsApp and most other
messaging apps post these for Android Auto anyway, so rustauto reads the
same notifications through the notification listener it already has for the
music player, and needs nothing from the apps. Code: `messages/`, the
listener in `media/MediaWatcher.kt`.

- Reading (`MessagingReader`): the listener passes messaging notifications
  (by their template, not group summaries, not rustauto's own) to
  `NotificationFeed`, and the reader turns each into a `Conversation`: the
  app, the title (the group's name, or the other person's), the messages
  with their senders (the phone's owner is `null`), whether the app can be
  told it was read, and suggested replies (Android's smart replies from the
  notification's ranking, then the reply's own choices). Pictures are scaled
  to 160 px; app icons to 64 px. Android Auto leaves out conversations
  without a reply action that takes text; rustauto shows them without
  Reply, because Signal and Molly drop their reply and mark-as-read actions
  while the app is locked, when its notifications hide messages, and for
  message requests (seen with Molly on the DHU). Nothing is saved; the list
  is dropped when the car disconnects.
- Unread (`MessageInbox`): the messages after the owner's last one. Apps
  post the same notification again for each new message, and often after a
  reply, so a banner only comes for a message newer than the last one shown.
  Conversations already on the phone when the car connects are listed but
  don't pop up. Marking one read hides it until a newer message comes, even
  if the app keeps its notification up.
- The banner (`BannerPlacement`, the design's option B, side by side): in
  the music player's place, so the map stays clear.
  - Landscape split screen: two cards in the player's place, 12 dp apart.
    The banner on top (avatar with the app's badge, name and "Molly · now",
    two lines of the message, a tonal Read pill and the accent Reply button),
    and the music under it as a smaller card: 80 dp art beside the title,
    the progress bar without times, and Previous, Play/Pause and Next along
    its bottom. A place too short for both is covered whole by the banner.
  - Portrait split screen: the strip splits. The message on the left, the
    music on the right shrunk to its art, Play/Pause and Next.
  - Full screen: beside the mini player, which shrinks the same way, in its
    corner; with no mini player (nothing playing, or Hidden), alone in the
    corner the mini player setting names.
  - Over the full-screen music app: a row at the top right, over the app's
    header rather than the playback buttons.
  It lasts 8 seconds (a line along the card's top edge counts down, moved
  every video frame from the clock rather than in steps), not counting while it's touched or
  reading. A tap on it opens the conversation and reads it
  aloud; its buttons read it aloud without opening, and reply. The dashboard
  is laid out with the shrunken player while it shows, so its buttons take
  the right taps, but the app's visible area is worked out without the
  banner: the map doesn't shift for a few seconds' message.
- The panel (`MessageLayout`): a widget card (28 dp corners, the theme's
  surface) where the Now Playing panel goes, wider (52%
  of the space beside the rail, 340 to 520 dp) on a landscape screen, rising
  from the bottom over the strip (55%, 320 to 460 dp) on a portrait one, and
  floating over the map in full screen. It never covers the rail, and the
  part of the map it covers is left out of the app's visible area while it's
  open, so the map centres beside it.
  - A conversation: back, picture with the app's badge, title, and "Reading
    aloud · Signal" while it reads; the newest messages that fit, three lines
    each, the one being read outlined; Read aloud (Stop while reading),
    Reply in the accent, and Mark read when the app allows it.
  - Replies: the phone's suggestions as chips, then the driver's quick
    replies (two columns on a wide panel). A tap shows the reply as sent
    with a three-second Undo; then it goes through the app's reply action
    (the text as the `RemoteInput` result, marked as free-form input), the
    conversation is marked read, "Sent" shows, and the panel closes (back to
    the list when it was opened from there). Leaving the panel during the
    three seconds still sends it: only Undo stops it.
  - The list, from the rail's messages button (with the unread badge):
    each unread conversation with its picture, count, newest message and
    time, and Mark all read.
- Reading aloud (`MessageSpeaker`): the phone's text-to-speech with
  assistant audio attributes and transient audio focus, so music pauses and
  the voice goes wherever the phone's audio goes: the car's Bluetooth link,
  as for Vela's voice prompts. Android Auto's projection protocol has its
  own speech channel to the head unit, but rustauto doesn't open audio
  channels yet, and Bluetooth needs none. A conversation read to the end is
  marked read (as on Android Auto). A call or another voice taking audio
  focus stops it. Nothing is read during a call or when Android refuses the
  audio focus, and the conversation stays unread.
- Settings (phone, under **Messages on the car screen**): banners on or off,
  the message text in banners on or off, reading new messages aloud as they
  come (off by default), apps on or off (listed once each has posted a
  message), and up to six quick replies. They apply at once.
- Touch: the rail first, then the banner or panel, then the music app, the
  dashboard, the app's screen and the map.
- Logs (`rustauto`): `messages: 2 unread conversations on the phone`,
  `messages: new message from Signal, 1 unread`, `messages: tap banner
  open`, `messages: reading aloud (84 characters)`, `messages: reply sent to
  Signal`, `messages: Signal refused mark as read`.

Not done: voice replies (they need the head unit's microphone), messages
from apps without a reply action, and notifications that aren't messages.

## How Milestone 8 moves things

The design's motion: Material 3 easing, opacity and position only, drawn
per video frame and only while something moves (`theme/Motion.kt`).

- `Appearance` eases a value from 0 (gone) to 1 (in place): in over 300 ms
  with emphasized-decelerate, sliding 24 dp; out over 200 ms with
  emphasized-accelerate, sliding 16 dp back. Turning around midway starts
  from where it is. With the phone's animations off (developer options, or
  accessibility's Remove animations; `ValueAnimator.areAnimatorsEnabled()`)
  every transition is a 100 ms fade with no slide.
- Whole layers can fade and move on the GPU with no repainting
  (`CanvasLayer.Painter.motion`: an opacity uniform in the shader and an
  offset for the layer's quad). The media screen fades and slides up as it
  opens and fades out as it closes, keeping its last frame while it does;
  the dashboard fades in and rises 16 dp over 400 ms when the car screen
  starts.
- The message banner and the panel have a layer each and move the same
  way, with no repainting while they move (they often move at once: a tap
  on the banner opens the panel): the banner from the nearer edge, top or
  bottom, and the panel from its side. The music player grows and shrinks
  in step with the banner, with the banner's timing and curve, instead of
  snapping to its new size. The map is told about the panel once it has
  slid in, and once it has gone, so the map re-centres once and not under
  a moving card.
- While only the countdown moves, the banner's layer repaints just the 4 dp
  line along its top (`CanvasLayer.Painter.dirty`; Android keeps the rest
  of the buffer from the last frame), instead of the whole screen. A press
  or a new message that lands between choosing the line and painting it
  waits for the next frame, which is painted whole.
- Play/Pause and Previous/Next shrink to 94% under the finger, with the
  tone over them.
- Not animated yet: the split/full switch (the player and map snap to the
  new layout), the turn card changing, and a stagger between the widgets.
