# Music apps full screen (Milestone 7)

Android Auto doesn't run a music app's own screens on the car. A media app
publishes its library through a `MediaBrowserService` (Media3 apps through a
`MediaLibraryService`, which answers the same intent), and Android Auto
draws Now Playing, the library, search and the queue itself. rustauto does
the same. Code: `android/app/src/main/java/ca/gureet/rustauto/media/`
(apps, connection, art) and `mediascreen/` (layout, painting, touch).

## Which apps show up

`MediaApps.find()` lists apps the way Android Auto does:

1. a service for `android.media.browse.MediaBrowserService` (needs the
   `<queries>` entry in the manifest on Android 11+), and
2. `com.google.android.gms.car.application` metadata on the
   `<application>`, pointing at an `automotive_app_desc` with
   `<uses name="media"/>`.

## How rustauto connects

`MediaBrowserHost` connects with `MediaBrowserCompat`, because the
platform's `MediaBrowser` has no search; the compat browser talks to compat
and Media3 services over their extra binder. It sends Android Auto's root
hints (`androidx.media.utils.MediaConstants`):

| Hint | Value |
| --- | --- |
| `android.media.browse.CONTENT_STYLE_SUPPORTED` | `true` |
| `androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT` | 4 |
| `androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS` | `FLAG_BROWSABLE` |
| `android.media.extras.MEDIA_ART_SIZE_HINT_PIXELS` | 512 |

and reads back:

- Root extras: `android.media.browse.SEARCH_SUPPORTED` and the default
  `CONTENT_STYLE_BROWSABLE_HINT` / `CONTENT_STYLE_PLAYABLE_HINT` (1 list,
  2 grid, 3 category list, 4 category grid).
- Item extras: the same two hints for the item's children,
  `CONTENT_STYLE_SINGLE_ITEM_HINT` for the item itself,
  `CONTENT_STYLE_GROUP_TITLE_HINT` (consecutive items with the same title go
  under one heading), `android.media.IS_EXPLICIT`,
  `android.media.extra.DOWNLOAD_STATUS`, `android.media.extra.PLAYBACK_STATUS`
  and `androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE`.
- Tabs: when the root has two to four children and all are folders, they
  are tabs, as on Android Auto. A root with one folder opens it; anything
  else is shown as a list.
- Session: the browser's session token gives a `MediaController` for Now
  Playing (metadata, position, actions, custom actions with their icons
  from the app's resources, the queue), the Previous/Next slot reservation
  extras, and playback errors with `android.media.extras.ERROR_RESOLUTION_ACTION_LABEL`
  and its `PendingIntent`.
- Playing: a tap on a playable item calls `playFromMediaId`; a folder opens.
  Search calls `MediaBrowserCompat.search()` when the driver presses the
  keyboard's search key.
- Art: `content://`, `android.resource://` and `https://` URIs, or bitmaps in
  the item, loaded off the main thread into a 40 MB cache at 192 px
  (thumbnails) or 512 px (Now Playing).

## Apps that check who's browsing

Each app decides in `onGetRoot` (Media3: `onConnect` and
`onGetLibraryRoot`) who may browse it, by package name and signing
certificate. rustauto can't pretend to be Android Auto: Android tells the app
the caller's real package and uid.

- **Google's sample validator** (`PackageValidator` in the Universal Android
  Music Player, copied into many apps) allows the app itself, an allow-list
  of signatures (Android Auto, Assistant, Wear OS, Android Automotive),
  system and platform-signed apps, apps holding `MEDIA_CONTENT_CONTROL`, and
  **any app with an enabled notification listener**. rustauto has one for
  its player, so these apps let it in once notification access is allowed in the
  car screen settings. Unknown callers get an empty root, which rustauto
  reports as "shows rustauto nothing to browse".
- **Media3** accepts every controller by default and marks notification
  listeners as trusted (`ControllerInfo.isTrusted()`); an app can still
  refuse in its own callback.
- **Allow-lists**: some apps only answer Android Auto and their partners.
  The open-source BMW bridge AAIdrive, which browses apps through the same
  API, lists Amazon Music, Audible, Bandcamp, Deezer, Pandora, TuneIn,
  iHeart, Scribd, Smart Audiobook Player and YouTube Music as refusing it,
  and many podcast, audiobook, radio and local-library apps (AntennaPod,
  Pocket Casts, Podcast Addict, VLC, Poweramp, Musicolet, Symfonium, Retro
  Music, Jellyfin, Plex) as working. A Plex forum thread from February 2026
  reports Plexamp now refuses, and that Spotify and Pocket Casts allow
  browsing. These reports are for AAIdrive, not rustauto; the settings check
  below shows what each app does for rustauto.

What rustauto does when an app turns it down:

- The car screen says so, with a button to pick another app (or to start
  the app with a Play media button when it's the only one).
- If rustauto has notification access and the app has an active session,
  Now Playing and its controls still work, because those come from the
  session, not the browser. A refused app that isn't playing yet can be
  started with the Play button, which sends `KEYCODE_MEDIA_PLAY` to its
  media button receiver; once its session appears, rustauto follows it.

### Checking your apps

Car screen settings → **Music apps on the car screen** → **Check media
apps** connects to each app as the car screen would and shows one of:
works (with its tabs or item count, and search), shows nothing (empty
root), doesn't let rustauto browse it, or didn't answer. The same results go
to logcat as `media app check: …`.

## On the car screen

- The rail's music button opens the media screen: the app that's playing if
  it's a media app, else the one shown last, else the only one, else the
  app switcher. It stays connected while closed and reopens where the driver
  left it. The music button again or the navigation button closes it. The
  screen counts as full screen, so the split/full toggle shows the split-screen
  icon and goes back to split screen. Tapping the split-screen music panel,
  the portrait strip or the mini player (not its buttons) opens it too.
- Header: the app's icon and name (a tap opens the app switcher when there
  are several), or back and the folder's title; search and Now Playing in
  the browse view, browse and the queue in Now Playing.
- Layout (`MediaLayout`) in dp scaled by the head unit's dpi and the
  dashboard's UI scale. The media screen is one widget card 12 dp from the
  rail and the screen's edges (692x456 at (96, 12) on the DHU, 800x480 at
  160 dpi), with a 64 px header and 72 px rows with 56 px art.
  Lists stop at 960 dp wide on very wide screens; grids use the whole width.
- Touch (`ListTouch`, shared with the other screens): tap on release, drag
  past 8 dp to scroll, flick to leave the list gliding, a finger on a gliding
  list stops it. The progress bar seeks when the app supports it.
- Painting (`MediaPainter`) is a software canvas on the compositor's
  thread, only when something changes: once a second while music plays,
  and on taps, scrolling, new items and loaded art. Browsing is drawn in the
  day or night theme (the card's surface, tonal tabs, rows and tiles); Now
  Playing sits on the track's blurred, dimmed art like the dashboard's
  music widgets, with white words and the accent Play/Pause. The blurred art
  is made once per track.
- Pictures (`MediaArt`) come as bitmaps or as addresses the app gives, which
  rustauto opens with its own permissions. So it refuses `file:` addresses
  and anything of its own (`ArtSource`), and loads a web address only if the
  media app has network access itself: on GrapheneOS, an app with Network
  switched off gets its placeholder instead. A picture that fails to load is
  tried again while it's on screen, after 5 seconds and then less and less
  often, at most 2 minutes apart (`ArtRetry`).

## Logs

```sh
adb logcat -s rustauto
```

Look for `media apps: …` (how many were found), `media screen: open, …`,
`media app 3: connected` (or `refused rustauto`, `connected
but its tree is empty`, `no answer`), `… items`, `media screen tap: …`,
`… search results`, and `media app check: …` from the settings check.

The logs never name the phone's apps, since they get shared. Each app has a
number that stays the same until rustauto restarts (`LogNames`); to tell which
is which, open the app and look for its `media screen: open, … showing app 3`.
