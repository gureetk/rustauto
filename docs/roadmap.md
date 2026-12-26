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
- [x] Vela's surface goes through a GL passthrough into the encoder
      (layered compositor, first slice). Vela draws its car map with OpenGL
      (a live MapLibre map on a virtual display), with software snapshots as
      its fallback; the live map runs under rustauto.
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

## Milestone 4: split-screen dashboard with media

Works on the DHU (2026-12-16); in-car test pending. See
[`car-app-host.md`](car-app-host.md#how-milestone-4-lays-out-the-car-screen).

- [x] Driver-side rail (clock, navigation app, music, split/full toggle,
      exit to the car's screen): down the left of a landscape screen, along
      the bottom of a portrait or near-square one.
- [x] Split screen: map about 65%, Now Playing panel about 35% on the right.
      Full screen: the map with a floating mini player. Portrait split: the
      map over a music strip (Large, Standard or Compact).
- [x] The player and navigation card grow with the screen (up to 1.4x on
      screens bigger than 800x480 dp); the rail stays the same size.
- [x] Now Playing from the phone's active media session
      (`MediaSessionManager`, with notification access granted in the app's
      settings): app, art, title, artist, progress, Previous, Play/Pause and
      Next.
- [x] Setting for the full-screen mini player: Right, Left or Hidden (for
      cars with their own media screen).
- [x] Input channel: head unit touches reach the app; rustauto handles taps
      on its own buttons only.
- [x] Steering wheel buttons: the media and call keys the car has are bound
      and drive the music app and the phone's call (a setting turns this off,
      leaving them to the car over Bluetooth). The voice key stays with the
      car's own assistant. The rotary knob is still to do.
- [x] Sensor channel: the car's day and night signal reaches the app
      (`NIGHT_DATA`), for the car screen's day and night themes.
- [x] The map area nothing covers is reported to the car app, so the vehicle
      stays in view when the layout changes.
- [x] Confirmed on the DHU (2026-12-16).
- [ ] Confirmed in the car.

## Milestone 5: Vela's own screens and touch on the map

Works on the DHU (2026-12-16); in-car test pending. Android Auto draws a car app's screens from its templates: with
no destination set, Vela shows a search button, a list button, saved places
and settings over the map, plus recentre and zoom buttons, and the list
button opens nearby places (gas, EV charging, food, parking). rustauto draws
the same templates in its own style and sends taps back to the app, so Vela
can be used from the car screen without touching the phone. See
[`car-app-host.md`](car-app-host.md#how-milestone-5-draws-the-apps-screens).

- [x] Read every template a navigation app can send: `NavigationTemplate`
      (action strip and map action strip), `PlaceListNavigationTemplate`,
      `RoutePreviewNavigationTemplate`, `MapWithContentTemplate`,
      `ListTemplate` (with sections and toggles), `SearchTemplate`,
      `MessageTemplate`, `LongMessageTemplate`, `PaneTemplate` and
      `GridTemplate`. Others show a "can't show this screen yet" message with
      a back button.
- [x] Draw them as a layer between the map and the dashboard: buttons over
      the map, a list card beside the map for place lists and route previews,
      and full-screen lists, search and messages inside the map area. The map
      keeps centring beside the list card. The card is only as tall as its
      rows and shrinks on small maps (split screen).
- [x] Route previews drawn like Google Maps: each route's time large, its
      distance and road under it, the chosen one outlined, Go with an arrow.
- [x] Send taps to the app through the template's own callbacks (`onClick`,
      checked change, selection, search text, visible rows) and the back
      button through `onBackPressed()`; show the app's toasts.
- [x] An on-screen keyboard for search.
- [x] Map touch: drag, fling, pinch zoom, double tap and tap on the map,
      sent to the app through `ISurfaceCallback` (`onScroll`, `onFling`,
      `onScale`, `onClick`).
- [x] Confirmed on the DHU with Vela (2026-12-16).
- [ ] Confirmed in the car.

Not in this milestone: alerts (`showAlert`), pan mode's arrow buttons,
voice search, and locking the keyboard and long lists while driving (rustauto
has no driving signal from the car yet).

Needs Vela: a voice button (On, Alerts only, Mute) outside navigation, a route
options button on the route preview, and toll prices on route rows. Vela's
car screens don't send these yet, so no host can show them.

## Milestone 6: messages on the car screen

Done on the DHU; not yet tried in the car. Android Auto doesn't run messaging apps on
the car screen. Apps post `MessagingStyle` notifications with a reply action
(a `RemoteInput`) and a mark-as-read action, and the host shows them and
reads them out. rustauto does the same with the notification access the
music player already has, so Signal, Google Messages and similar apps work
with no changes on their side. Background in
[`car-app-host.md`](car-app-host.md#how-milestone-6-shows-messages).

- [x] Read `MessagingStyle` notifications, through the notification
      listener the music player already uses (without a reply action they
      show without Reply):
      conversation, sender, latest messages, app name and icon, the
      conversation's picture, the phone's suggested replies and the
      mark-as-read action when there is one. Other notifications, group
      summaries and apps turned off in the settings are left out.
- [x] A banner for each new message in the music player's place, sharing it
      side by side (the design's option B): on top of the split-screen
      panel, beside a smaller player in the portrait strip and in full
      screen, or alone in the mini player's corner. It never covers the map
      in split screen, the navigation card or the rail, and goes after 8
      seconds. A messages button on the rail, with an unread count, lists
      the unread conversations.
- [x] Read aloud with Android's text-to-speech on the phone ("Maya says:
      …", "In Climbing crew, Jordan says: …"). Audio goes over the car's
      Bluetooth link like navigation voice, so this needs no audio channel
      to the head unit. Music pauses while it reads. A conversation read to
      the end is marked read, as on Android Auto.
- [x] Quick replies: the phone's suggestions and up to six of the driver's
      own (editable in the phone settings), sent through the app's reply
      action after three seconds to undo, then marked read; and Mark read
      through the app's mark-as-read action.
- [x] Keep on-screen text short, as Android Auto does: three lines a
      message, the newest messages that fit; the whole conversation is read
      aloud.
- [x] Phone settings: show new messages, show the message text, read new
      messages aloud as they come, which apps, and the quick replies.
- [x] Confirmed on the DHU with Molly (2026-12-16).
- [ ] Confirmed in the car.

Not in this milestone:

- Voice replies. They need the head unit's microphone (an audio input
  channel) and speech-to-text on the phone, which is a bigger step.
- Notifications from apps that aren't messaging apps.
- Calls. Calling apps, including SIP clients such as baresip, reach the car
  through Android's Telecom framework (`ConnectionService`) and the car's
  Bluetooth hands-free link, not through anything Android Auto specific. An
  app's calls show up in the car if it registers them with Telecom.

## Milestone 7: music apps full screen

In progress. Android Auto runs a phone's music apps full screen on the car:
Now Playing with big art and controls, the app's library as tabs, lists and
grids, search, and the queue, all drawn by the host from what the app's
`MediaBrowserService` (or Media3 `MediaLibraryService`) sends. rustauto does
the same, so any app that supports Android Auto can be browsed and played
from the car screen. See [`media-host.md`](media-host.md).

- [x] Find the media apps the way Android Auto does: a
      `MediaBrowserService` plus the `com.google.android.gms.car.application`
      metadata with `<uses name="media"/>`.
- [x] Connect with `MediaBrowserCompat` and Android Auto's root hints
      (content styles supported, at most four browsable root children, art
      size), and use the session the browser hands back for Now Playing and
      the controls.
- [x] Draw the media screen over everything but the rail: header with the
      app (tap to switch apps), tabs from the root's folders, lists and grids
      per the content style hints, group headings, explicit, downloaded and
      progress marks, and what's playing highlighted.
- [x] Now Playing: art, title, artist, album, progress (tap to seek when
      the app allows), Previous, Play/Pause, Next and the app's custom
      actions, its playback errors and their fix.
- [x] Search with rustauto's keyboard, and the play queue.
- [x] Touch: tap to open folders and play, drag to scroll.
- [x] The rail's music button opens the playing app (else the last one,
      else the app switcher) and closes it again; tapping the music panel,
      the portrait strip or the mini player opens it too. The split/full
      toggle shows split screen while it's open and goes back to it.
- [x] Apps that turn rustauto down: say so on the car screen, keep Now
      Playing and the controls through notification access, and offer to
      start the app with a Play media button.
- [x] A check in the car screen settings that shows which installed media
      apps let rustauto browse them.
- [x] Confirmed on the DHU (2026-12-16).
- [ ] Confirmed in the car.

Not in this milestone: voice search (no microphone channel yet), custom
browse actions on items, the app's settings screen (`Car App Library`
`MEDIA_SETTINGS` intents), and limiting long lists while driving.

## Milestone 8: the Material 3 car screen

The approved "Native Material 3" design (round 5) across the whole car
screen: the map full bleed with rustauto's widgets floating over it, day and
night themes that follow the car, and motion that's cheap to draw. See
[`car-app-host.md`](car-app-host.md#how-milestone-4-lays-out-the-car-screen).

- [x] The car's night signal from its sensor channel (`NIGHT_DATA`).
- [x] Day and night themes: neutral off-white and near-black widgets, the
      accent only on the turn card, Play/Pause and Reply. A "Car screen
      theme" setting (Automatic, Light, Dark), and the car app told the same
      through its configuration so its map matches.
- [x] Floating widgets 12 dp apart: a pill rail with the real apps' icons as
      circles, evenly spaced, and a round highlight; the navigation card as
      one widget with the turn block, "Then" row and ETA block.
- [x] Music on its blurred, dimmed album art: the split-screen card, the
      portrait strips (80, 112 and 208 dp) and the mini player pill.
- [x] The message banner as its own card above a smaller music card, and
      the message panel as a widget card in the theme's colours.
- [x] The app's own cards and map buttons in the same style: the search
      card with the app's Search action and chips, the map buttons in one
      pill, and lists, search and the keyboard in theme colours.
- [x] The media screen in the same style: one widget card, browsing in
      the theme's colours, Now Playing on the blurred album art.
- [x] Motion: Material easing, transform and fade only, redrawn per frame
      only while something moves, and a plain fade with reduced motion: the
      banner, message panel and media screen in and out, the dashboard
      fading in at start, pressed buttons shrinking, and a countdown that
      repaints only its own line.
- [ ] Motion still to do: the split/full switch, the turn card changing,
      and a stagger as the widgets appear.
- [x] An app launcher behind the rail's apps button (car apps, Phone,
      messaging apps with unread badges, media apps, the car's own screen)
      that grows out of the button with its tiles coming in one after
      another, scrolls and flings, and opens a media app, the phone or a
      messaging app's conversations out of the tile.
- [x] A phone screen: the call (answer, decline, mute, keypad, end), recents,
      contacts and a keypad, opening by itself for calls, with a call chip
      on the rail's clock while it's closed.
- [x] Full screen apps, an opt-in setting: music, messages, the phone and
      the launcher fill the screen, growing out of their button while the
      rail docks to the screen's edge, and go back the same way. The map
      underneath, and its copy on the driver display, don't change.
- [ ] Confirmed on the DHU (landscape, portrait and wide).
- [ ] Confirmed in the car.

## Later

- Wireless projection.
