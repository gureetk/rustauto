# Hosting car apps: feasibility notes

Milestone 2 needs rustauto to act as the Car App Library host that a
navigation app's `CarAppService` talks to, in place of Android Auto
(`com.google.android.projection.gearhead`). These notes record what was
checked before building it. Spike code: `android/app/src/main/java/dev/rustauto/app/carhost/`.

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
`dev.rustauto.app`, ran `onAppCreate`/`onAppStart`/`onAppResume`, registered a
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

## What it means for Milestone 2

Vela draws its map with `Surface.lockCanvas()`, which is software rendering.
MediaCodec's input surface is meant for OpenGL and may not accept
`lockCanvas`. So Vela should get a `SurfaceTexture` (or `ImageReader`)
surface, and a GL pass copies it into the encoder. That passthrough is the
first slice of the compositor; Milestone 3 adds turn cards on top.
