CameraView Compose on Kotlin Multiplatform
==========================================

Kotlin Multiplatform support for the Compose API is tracked in
[#632](https://github.com/Xlythe/CameraView/issues/632). This file holds what that work keeps fixed
on Android, where the shared code lives and what builds it, what the Compose API is built on today,
and what each platform is to support.

- [The Android baseline](#the-android-baseline)
- [The shared module](#the-shared-module)
- [Desktop runtime](#desktop-runtime)
- [Cameras and sessions](#cameras-and-sessions)
- [The viewfinder](#the-viewfinder)
- [Desktop cameras](#desktop-cameras)
- [Browser cameras](#browser-cameras)
- [The sample](#the-sample)
- [The Compose API today](#the-compose-api-today)
- [Media in and out](#media-in-and-out)
- [Editing pictures](#editing-pictures)
- [Frames for analysis](#frames-for-analysis)
- [Barcodes, text and documents](#barcodes-text-and-documents)
- [Faces, hands and people](#faces-hands-and-people)
- [AR](#ar)
- [Pictures and recordings](#pictures-and-recordings)
- [Showing what was captured](#showing-what-was-captured)
- [Looks](#looks)
- [Overlays](#overlays)
- [Backgrounds](#backgrounds)
- [Capability matrix](#capability-matrix)


The Android baseline
--------------------
The Kotlin Multiplatform work leaves `com.xlythe:camera-view` and the apps built on it working.
Two checks in CI's verify job hold the API those apps call.

**The binary API.** `camera-view/api/camera-view.api` lists each public and protected class and
member of the library's release build, Java and Kotlin alike, as Kotlin's
[binary-compatibility-validator](https://github.com/Kotlin/binary-compatibility-validator) reads
them. What `@RestrictTo` marks, the classes nested in it and what Kotlin marks `internal` are left
out. `:camera-view:apiCheck` fails when the build differs from the file. `:camera-view:apiDump`
rewrites the file; a change to the public API commits it, so the change shows in review. A line
that is removed or changed breaks apps built against it: deprecate it and add the replacement.

**The callers.** `compat-fixture` depends on the library by its published coordinates, resolved to
this checkout, and calls each public declaration of the Compose API as an app would:

- every composable and function with each argument named, and again with only the arguments that
  have no default;
- every member of `CameraController`, `VideoController` and `CameraSettings`, every property of
  `CameraState`, and every enum entry, each read as the type it is declared as;
- `CameraState` built and copied with each argument named;
- a fake of `CameraController` and of `VideoController`, overriding what they leave abstract.

`:compat-fixture:compileReleaseKotlin` fails on a change those callers would see but the binary API
does not show: a renamed parameter, a lost default, a lambda or generic type argument (the class
file keeps only `Function1` or `List`), an overload that makes a call ambiguous, or a new abstract
member. It is compiled and never run.

Neither covers the core build (`-Pcameraview.core=true`), which compiles a subset of the same
sources and isn't published, or `com.xlythe:camera-view-jxl`, which builds only with the NDK. The
View API's generic type arguments are held only as far as the samples in `app` use them.


The shared module
-----------------
The Compose API every platform shares is `camera-compose`: artifact `com.xlythe:camera-compose`,
package `com.xlythe.camera.compose`. The Android-only `com.xlythe.compose.camera` in camera-view
stays as it is. The module's Android target depends on camera-view and nothing depends on the
module, so an app that doesn't add it resolves exactly what it did before.

| Target | Source set | Built and tested |
|---|---|---|
| Common | `commonMain` | On CI |
| Android | `androidMain` | On CI, with the tests on Robolectric |
| Desktop JVM, for macOS, Windows and Linux | `desktopMain` | On CI on Linux, and on a Mac and a Windows machine for each change |
| iOS device and simulator, on Apple silicon | `iosMain` | On a Mac for each change, with the tests in the simulator |
| Browser, through Kotlin/Wasm | `wasmJsMain` | On CI, with the tests in headless Chrome and Firefox |

CI runs `:camera-compose:lint`, `:camera-compose:compileCommonMainKotlinMetadata`,
`:camera-compose:testAndroidHostTest`, `:camera-compose:desktopTest`,
`:camera-compose:wasmJsBrowserTest`, with the browser's own tests, and `:camera-compose:apiCheck`. A change also runs `:camera-compose:desktopTest`,
`:camera-compose:iosSimulatorArm64Test` and `:camera-compose:linkDebugTestIosArm64` on a Mac and
`:camera-compose:desktopTest` on Windows, and its PR gives the results.

**The published API.** `camera-compose/api` lists it per target, as Kotlin's
binary-compatibility-validator reads it: `android/camera-compose.api` and
`desktop/camera-compose.api` each JVM target's public classes and members, and
`camera-compose.klib.api` the iOS and browser targets' klib ABI. `:camera-compose:apiCheck` fails when the
build differs from them, and `:camera-compose:apiDump` rewrites them; a change to the public API
commits them, so the change shows in review on each platform it reaches. Off a Mac, Kotlin
compiles the iOS klibs only with `-Pkotlin.native.enableKlibsCrossCompilation=true`, which CI
passes: without it, apiCheck there leaves the iOS ABI out, so run apiDump on a Mac or with it.

Every module compiles with the Kotlin that AGP puts on the root classpath, 2.2.10, so this one does
too. Compose Multiplatform is pinned at 1.10.3, the newest whose iOS libraries that Kotlin can
read: 1.11 needs Kotlin 2.3 for iOS, and 1.13 needs 2.4. A newer Compose Multiplatform needs a
newer Kotlin on the root classpath, which recompiles camera-view and raises the Kotlin its users
need.

### Publishing
The module publishes as Kotlin Multiplatform libraries do. `com.xlythe:camera-compose` holds the
Gradle module metadata that sends each app to its platform's artifact: `camera-compose-android`
(an AAR), `camera-compose-desktop` (a jar), `camera-compose-iosarm64` and
`camera-compose-iossimulatorarm64` (klibs), and `camera-compose-wasm-js` (a klib). Each has a sources jar, an empty javadoc jar and the
library's POM. An app names `com.xlythe:camera-compose` alone, from a multiplatform source set or
a plain Android or JVM build, and Gradle picks the artifact. It is released with camera-view at the
same version, and its Android artifact depends on that camera-view, so an Android app's min SDK is
the one camera-view's dependencies set: 24, for CameraX. Compose's runtime and foundation and
kotlinx.coroutines are API dependencies, since the public signatures name their types.

[Releasing CameraView](releasing.md) covers the rest: versioning, the checks a release passes
before it is published (checksums, POMs, licence notices, binary compatibility, and an app built
against the staged release on each platform from `consumer-fixture`), publishing from a Mac,
migration, optional dependencies and per-platform limits.

### The desktop media runtime
On macOS, Windows and Linux, the camera captures, converts, encodes and muxes through
[GStreamer](https://gstreamer.freedesktop.org) 1.x, which the module calls through JNA. GStreamer
1.24 is the oldest it accepts; 1.28.9 is the release tested on macOS and Windows.
[Desktop runtime](#desktop-runtime) says who provides it.

It looks for the runtime in these places, in order:

| OS | Where |
|---|---|
| Windows | `gstreamer\` in the app's resources (Compose's `appResourcesRootDir`); the folder in `GSTREAMER_1_0_ROOT_MSVC_ARM64` or `GSTREAMER_1_0_ROOT_MSVC_X86_64`, which GStreamer's installer sets; its per-user and then its per-machine install folder |
| macOS | `GStreamer.framework` in the app's resources; `/Library/Frameworks/GStreamer.framework`, where GStreamer's package installs it |
| Linux | The system's libraries: the distribution's packages, or the Flatpak runtime's |

`-Dcom.xlythe.camera.gstreamer.root=<folder>` names a Windows or macOS runtime somewhere else, and
then only that folder is looked at. When nothing usable is found, the error lists every place
looked and what to install.

Recording uses the OS's own encoders where it has them: Media Foundation's H.264, HEVC and AAC on
Windows, and VideoToolbox and AudioToolbox on macOS. Linux has none, so it uses OpenH264 and
FFmpeg's AAC encoder from gst-plugins-bad and gst-libav, and VA-API's encoders where the GPU has
them, which HEVC on Linux needs. GPL plugins such as x264enc are never picked. A machine without
an encoder reports the format as unsupported, and names the plugin or package that provides it.
Pictures are JPEG and PNG, through GStreamer's libjpeg and libpng plugins.

An encoder that fails partway through a recording, as VideoToolbox's can on a single frame
(#725), is started again once, and the file goes on with a short gap. Before any video is in the
file, an encoder that fails twice gives way to the next one, in H.264 where the codec asked for
has none left. After that, only the encoder that started the file goes on: Apple's decoders stop
where a track switches to another encoder's stream. If it fails again, the recording stops and
keeps what it has.

What a bundled runtime needs, with sizes measured on GStreamer 1.28.9's own builds:

| OS and architecture | Files | Size |
|---|---|---|
| Windows arm64 | 34 | 16.5 MB |
| Windows x86_64 | 35 | 17.4 MB |
| macOS arm64, thinned to one architecture | 34 | 23.7 MB |
| macOS x86_64, thinned to one architecture | 34 | 23.3 MB |
| Linux arm64 and x86_64 | None: the distribution's `libgstreamer1.0-0`, `gstreamer1.0-plugins-base`, `-good`, `-bad` and `gstreamer1.0-libav`, or the Flatpak runtime | |

- **Libraries:** GStreamer's core, base, app, video, audio, tag, pbutils, riff, rtp and
  codecparsers libraries, with GLib, GObject, GModule, libffi, libintl, PCRE2, ORC and zlib. Windows
  adds GStreamer's d3d11, d3dshader and winrt libraries, and macOS its GL and Vulkan libraries and
  MoltenVK.
- **Plugins:** coreelements, app, videoconvertscale, audioconvert, audioresample, isomp4,
  audioparsers and videoparsersbad, plus each OS's capture and encoder plugins: mediafoundation and
  wasapi2 on Windows, applemedia and osxaudio on macOS.
- **For pictures, and to turn and crop:** the jpeg, png, videofilter and videocrop plugins, with
  libjpeg and libpng. They add 6 files: 1.3 MB on Windows arm64, 1.4 MB on macOS arm64 and 1.6 MB
  on macOS x86_64.
- **On Windows, to convert and turn frames on the GPU:** the d3d11 plugin, with GStreamer's dxva
  and codecs libraries: 3 files, 2.2 MB on arm64. Without them, frames are converted in software,
  which on an ARM64 machine takes longer than a 1080p frame lasts.
- **The plugin scanner:** `libexec/gstreamer-1.0/gst-plugin-scanner`.

GStreamer's Windows libraries also import the Visual C++ runtime: `vcruntime140.dll` and
`msvcp140.dll`, and `vcruntime140_1.dll` on x86_64. Temurin's JDK 21 carries these in its `bin`
folder, and Windows 10 and newer carry the universal C runtime they build on.

A macOS app's `Info.plist` needs `NSCameraUsageDescription` and `NSMicrophoneUsageDescription`.
macOS asks for access the first time GStreamer opens the camera or microphone, and it shows the
app's own description. On JDK 24 and newer, JNA's native calls print a warning, which a later JDK
turns into an error, unless the app's JVM arguments include `--enable-native-access=ALL-UNNAMED`.


Desktop runtime
---------------
The library ships no GStreamer binaries and publishes none to Maven. The app provides GStreamer:

- **Linux:** the distribution's GStreamer, or the Flatpak runtime's.
- **macOS and Windows:** the app bundles GStreamer's own LGPL build and signs what it bundles.
- **Encoders:** the app chooses the encoder plugins it ships or depends on, and is responsible
  for the codec patent licensing they need. For example, H.264 on Linux: distributions build
  OpenH264 themselves, and Cisco's H.264 patent licence covers only the binaries Cisco
  distributes.


Cameras and sessions
--------------------
What every platform reports about its cameras, in `commonMain` (#601):

- **Discovery.** `CameraInfo` lists a camera's `CameraId`, which stays the same across launches
  and reconnects, its facing, its lenses and its formats. A camera made of several lenses is one
  camera; its lenses' zoom ratios count from its main lens, at 1, as Android's do.
- **Capabilities.** `CameraCapabilities` belong to the open camera's combination: the camera, its
  format and what runs beside it. Each is a `Capability`: `Supported`, with its range where it has
  one; `Unsupported` where the device can't; `NotImplemented` where this library doesn't yet on
  that platform; or `Unavailable`, for a permission, an interruption or the combination.
- **Session state.** `CameraSessionState` is `Closed`, `Opening`, `Open`, `Interrupted` or
  `Failed`, with a typed `CameraFailure`.
- **Permissions.** The session never asks for a permission itself: an open without the camera
  permission fails as `PermissionDenied`, with the `PermissionStatus` that says whether asking can
  help. `CameraSession.requestPermission(permission)` shows the system's prompt while the status
  is `REQUESTABLE`, and returns the status once the user has answered; otherwise it returns the
  status at once, so a refusal isn't asked again. Requests for a permission whose prompt already
  shows wait for its answer.

  | Platform | The prompt |
  |---|---|
  | Android | The permission dialog, through an activity-result launcher registered with the composition's activity; none where the composition has no activity |
  | iOS | AVFoundation's `requestAccessForMediaType`, which needs `NSCameraUsageDescription` and `NSMicrophoneUsageDescription` |
  | macOS | AVFoundation's prompt, through the same call; an app bundle needs the same two keys, and isn't asked without them |
  | Windows | None: desktop apps follow the privacy settings, which only the user changes |
  | Linux | The camera portal's dialog in a Flatpak or Snap sandbox; none outside one, where access to the device node decides |
  | Browser | The browser's own, shown as the page asks for a stream; a page only gets one over `https://` or from `localhost` |

Each platform implements the internal `CameraProvider`, which only reports: it lists cameras and
permissions, and opens a camera with callbacks from any thread. The common `CameraSession` keeps
the state. It gives up an open whose caller is cancelled, closes a camera that opens after it was
given up, ignores callbacks for an open it has left, and releases each opened camera exactly once.
It also fails a camera that leaves the system's list or loses its permission, and marks sound
`Unavailable` without the microphone permission. A fake provider in `commonTest` holds every
platform to that.

### On iOS

The cameras are AVFoundation's (#607). A group of lenses that works as one camera, as an iPhone's
back lenses do, is one camera, with its lenses on the shared zoom scale, and none of its lenses is
listed again. A camera plugged into an iPad, or an iPhone used through Continuity Camera, is
`EXTERNAL`: it's listed as it arrives, and an open one fails as `Disconnected` as it goes. A
camera's formats are its frame sizes, each with every frame rate range AVFoundation lists at it.

Each open camera runs a capture session of its own, configured, started and stopped on one serial
queue. The system's interruptions pass through as `Interrupted`, for `BACKGROUND`,
`IN_USE_BY_ANOTHER_APP`, `MULTITASKING` or `SYSTEM_PRESSURE`, or `OTHER` for a reason this library
doesn't name, such as iOS 26's sensitive content mitigation. The camera streams again when the
system gives it back. After the media services reset, a session that ran starts again once;
any other runtime error fails it.

An app needs `NSCameraUsageDescription` in its `Info.plist`, and `NSMicrophoneUsageDescription`
once it records sound (#610): iOS stops an app that uses either without one. The app asks for
access with `AVCaptureDevice.requestAccess(for:)`; until the user answers, the camera permission
is `REQUESTABLE`. The system's prompt takes the app out of the active state and back, and the
session hears the answer then.

Manual controls (#618) are AVFoundation's own: ISO and exposure time as a custom exposure, the
one not set worked out once from the exposure the camera last metered; focus as a lens position,
uncalibrated, from 0 at the farthest to 1 at the closest; and white balance as the gains for a
temperature, from 3000 K to 8000 K, the range Apple's own manual camera sample offers. A camera
opens with all of them automatic.

AVFoundation's preview layer draws an open camera's frames (#608), hosted in the viewfinder
through Compose's UIKit interop, behind the overlay, and placed where the shared transform puts
the frames. AVFoundation turns them upright as the interface stands, and mirrors a front camera's
alone; a camera plugged in from outside doesn't turn with the device, so it stays as it comes.
How the frames lie is read back from where AVFoundation maps the frame's corners on the layer, so
a tap the overlay maps to the frame is the point AVFoundation's own mapping gives. The first
viewfinder showing a camera hosts its layer, and the next takes it over as the first leaves.


The viewfinder
--------------
What an app shows a camera with, in `commonMain` (#603):

- **Session.** `rememberCameraSession()` gives a `CameraSession` that lasts as long as the call
  stays in the composition: the same session through every recomposition, and its camera closed
  once as it leaves. `open` and `close` take and let go of a camera; `state` and `cameras` say
  where the session stands and what there is to open.
- **Viewfinder.** `Viewfinder(session)` shows the open camera's frames, scaled by a
  `ContentScale` and placed by an `Alignment`, as Compose's `Image` places a picture.
  `ContentScale.Crop` at `Alignment.Center`, the default, fills the viewfinder as camera-view's
  preview does; `ContentScale.Fit` shows the whole frame. It only shows the camera: taking it
  away leaves the camera open.
- **Overlay.** Its `overlay` slot is a `ViewfinderScope`, a `BoxScope` that maps between the
  viewfinder's pixels and frame coordinates, from (0, 0) at the top left of the frame as the
  sensor reads it to (1, 1) at its bottom right. A face or focus area the camera reports lands on
  the part of the scene it means. A tap the overlay handles itself, as a button does, never
  reaches the viewfinder.
- **Gestures (#629).** The viewfinder focuses where a tap or a click lands, through
  `CameraSession.focusAt`, and zooms by how far a pinch spreads, a notch of the wheel or the plus
  and minus keys, through `setZoomRatio`, each on every platform and only where the camera can.
  `tapToFocus = false` and `pinchToZoom = false` leave either to the app. While it has focus,
  Enter or space focuses the middle.
- **Accessibility.** For a screen reader the viewfinder is one node that adjusts the zoom
  (Compose's progress semantics, over the camera's zoom range) and whose activate focuses the
  middle. It says nothing itself: the app names it, with `Modifier.semantics` on the viewfinder,
  in its own words and language.

```kotlin
Viewfinder(session, Modifier.fillMaxSize().semantics { contentDescription = "Viewfinder" })
```

Each platform's opened camera hands the viewfinder an internal `CameraPreview`: how its frames
lie (their size, their turn to upright, whether they're mirrored, and the part of them to show)
and a composable that draws them through the transform the common code works out. The turn is
camera-view's `getRelativeImageOrientation`, and only a front camera's preview is mirrored, as in
camera-view; captures (#604) take the same rule, so they show what the preview did. The
transform is camera-view's `TransformMath`:
`CameraViewNumbers` in `commonTest` records what camera-view gives for 256 placements, 96 taps
and 48 turns, the Android host tests hold camera-view to those numbers, and every target holds
the shared math to them.

`rememberCameraSession()` opens the platform's own cameras: camera-view's on Android,
AVFoundation's on iOS, and on the desktop the ones GStreamer's device monitor lists. A desktop
without a camera, or without the [desktop runtime](#desktop-runtime), lists none, so opening one
fails with `NotFound`; nothing stands in for a camera unless the app asks for the
[test cameras](#test-cameras). Each session has a provider of its own, which follows the system's
cameras while the call stays in the composition.

### Test cameras

`TestCameras { ... }` opens test cameras in place of the platform's in every
`rememberCameraSession()` inside it (#629): a back camera filming colour bars that scroll left and
a front one filming dimmer bars that scroll right, live, with no permission to ask for. The
viewfinder moves, analysis gets every frame, and pictures and recordings are real files that play
back: on the desktop through the same GStreamer pipelines a webcam takes, on iOS through Skia's
encoders and AVFoundation's writer, and on Android through `Bitmap.compress`, `MediaCodec` and
`MediaMuxer`. They have no microphone and no lens controls such as zoom or focus. It's for an
app's own tests, and for running an app where there's no camera, as on the iOS simulator or a
build machine.

```kotlin
@Test
fun takesAPicture() = runComposeUiTest {
    setContent { TestCameras { MyCameraScreen() } }
    // Tap the shutter; the session writes a 640x480 picture of the bars.
}
```

### On Android

The cameras are camera-view's own (#605). One `CameraView`, with whichever backend the app chose
through `CameraView.setDefaultBackend`, lists a camera for each way a camera faces (`BACK`,
`FRONT`, `EXTERNAL`), opens it, and streams its frames through that backend's own surface and
matrix. The viewfinder moves them from camera-view's centre crop to its own placement, so the
default placement shows exactly what camera-view shows. The bridge sets camera-view's
`AspectRatio.VIEW` while the viewfinder crops, and `AUTO` while it shows whole frames, so captures
keep to what shows. Camera2 rebuilds its session when that changes, which briefly interrupts the
preview. On the emulator's back camera, which crops each size differently, camera-view also streams
at the recording's size while captures take the view's shape, so the preview's geometry changes
with the placement there. A camera lists its format and lenses once it has opened, since
camera-view picks its stream itself.

Android runs a camera only into a surface on screen, so an open waits for a `Viewfinder`, and a
session whose viewfinder leaves is `Interrupted(NOT_SHOWN)` until one shows it again. While the
app is stopped it's `Interrupted(BACKGROUND)`, with the camera free for other apps. The module's
manifest declares the camera permission. An app that records sound declares the microphone's
itself, and the app asks for both at run time.


Desktop cameras
---------------
The desktop's `CameraProvider`, in `desktopMain` (#612 to #615), runs on the
[desktop runtime](#desktop-runtime):

- **Discovery.** GStreamer's device monitor lists `Video/Source` devices and follows them as they
  come and go. Each OS opens cameras through its own source: `avfvideosrc` on macOS, whose
  provider only lists devices when asked, so it's asked every 2 seconds and before each open;
  `mfvideosrc` on Windows, then `ksvideosrc` and `dshowvideosrc` for a camera Media Foundation
  can't stream; and `v4l2src` on Linux, then `pipewiresrc` for a camera only PipeWire reaches. A
  camera listed by several APIs is one camera. Its `CameraId` is AVFoundation's unique ID, the
  Windows device instance, or the V4L2 serial or USB port, so it survives reconnects and
  reboots.
- **Formats.** Each size the device's caps list in raw frames or JPEG is a `CameraFormat`, with
  every frame rate it reaches. A camera that takes any size in a range lists the standard sizes
  within it. An open streams the format at its fastest rate, in raw frames where they reach it
  and JPEG otherwise; with no format, it picks the largest up to 1920x1080 that runs at 30.
- **Preview.** Frames are converted to BGRA in the pipeline (by Direct3D 11 on Windows, whose
  ARM build has no SIMD for the CPU's conversion) and copied once into a Skia image that
  Compose draws through the shared transform. A screen that falls behind drops frames rather than
  queueing them: one frame waits and one shows.
- **Permissions.** macOS reports AVFoundation's authorization for the app; Windows reports its
  privacy settings for desktop apps, with Group Policy's `RESTRICTED`; Linux grants a camera
  whose device node the user can open. In a Flatpak or Snap sandbox, the camera portal decides:
  the status is `REQUESTABLE` until the app asks, since the portal can't be read without asking,
  and `RESTRICTED` where there's no portal to ask. Any answer but yes, a dismissed dialog
  included, is `DENIED`: the portal keeps it, and asking again shows no dialog until the user
  changes it in their settings. Once the portal says yes, its PipeWire connection lists the
  cameras the user let the app use. A sandbox given the device nodes themselves needs no portal.
  A camera streaming when its permission stops being `GRANTED` stops, and its session fails with
  `PermissionDenied`. In a sandbox, the permission store says at once where the sandbox lets the
  app hear it. Flatpak's doesn't by default, so the portal is also asked every couple of seconds,
  without a dialog, whether it still says yes. Where it doesn't, the status is `REQUESTABLE`,
  since a refusal and a reset look alike from there, and asking again tells them apart.
- **Capabilities and failures.** Pictures and recordings are `Supported`, and sound where there's a
  microphone (#616, #617; see below). Controls (#618) are a V4L2 camera's own on Linux, through its
  device node beside the stream: zoom as UVC's ratio of focal lengths, exposure bias, focus and
  exposure holds, an LED torch, and an exposure time, focus position and white balance
  temperature set by hand, where the camera has them, reset to the defaults as it opens. A USB
  camera on macOS gives the same UVC controls through IOKit, and a camera on Windows its
  DirectShow camera and video properties through Media Foundation. A Mac's own camera, and an
  iPhone's as a Continuity Camera, take none of these, which macOS keeps to itself, so they're
  `Unsupported`. A webcam has no ISO, only a gain in units of its own, so ISO is `Unsupported`
  too; its focus positions aren't distances, so `focusDistance` is uncalibrated, from 0 at its
  farthest to 1 at its closest. V4L2 gives these cameras no point of interest, so tap to focus is
  unsupported. A camera another app holds is `InUse` as it opens and
  `Interrupted` while it streams, until it's free again; one that's unplugged is `Disconnected`; a
  refusal is `PermissionDenied`, as `RESTRICTED` where the settings read granted.


Browser cameras
---------------
The browser's `CameraProvider`, in `wasmJsMain` (#813), is the Media Capture API's. The browser
types stay in that source set; no public signature names one.

- **Listing.** `enumerateDevices()`'s cameras, listed again on `devicechange`. A browser names its
  cameras only once the page may use them, so until then each is listed by its place, and the list
  is read again once the camera is granted. Where the browser says which way a camera faces, through
  `facingMode`, that decides; otherwise its label does, as phones' browsers name theirs, and
  anything else is `EXTERNAL`. Formats are the common sizes up to the camera's largest, where the
  browser says what that is, as it crops and scales to any of them.
- **Permissions.** The Permissions API's `camera` and `microphone`, followed as they change; where
  it doesn't answer, as on browsers without it, a stream or the devices' labels show a grant.
- **Preview.** The stream plays in a `<video>` element that `WebElementView` puts in the
  viewfinder's place, placed by the viewfinder's transform as a CSS matrix, so it's cropped,
  aligned and mirrored as every platform's preview is, with no frame copied. An app shows it in a
  `ComposeViewport`, which is what places HTML elements in a Compose page.
- **Effects.** Looks, overlays, the background behind people and the recording inset are drawn
  through WebGL 2 on a canvas over the video, read from the shared models as every platform reads
  them: the look's table between its samples, the matte between its pixels, overlays where the
  viewfinder puts them. Pictures and recordings take the same canvas's frames, so they match the
  preview. A browser without WebGL 2 reports them `Unsupported`. The inset's second camera streams
  on its own, where the browser runs two cameras at once.
- **Pictures.** The part of the frame the viewfinder shows, mirrored as it shows it, drawn on a
  canvas at the quality's lines and encoded by it as JPEG or PNG. Night, HDR and auto merge a
  burst through the shared processing; panoramas are stitched from the stream's frames.
- **Recordings.** The same part of each frame, encoded by WebCodecs and written as an MP4 by the
  library's own muxer, with the place it was taken, wherever the browser encodes H.264 and sound.
  Each H.264 profile the browser names is tried on a run of frames once a page, as some builds name
  profiles they stall on. Sound is AAC where the browser encodes it and Opus elsewhere; AAC's
  encoder priming, which the browser doesn't report, is measured once a page and skipped through
  the edit list. A browser without those encoders records through `MediaRecorder` at the camera's
  rate, as MP4 or WebM, whichever it writes.
- **Video modes.** Steady rates stamp frames on the rate's ticks, up to the camera's own rate.
  Slow motion reads every frame of the camera's track, which only a browser with
  `MediaStreamTrackProcessor` lets a page do (Chrome); elsewhere it's `Unsupported`. Motion
  photos keep a ring of encoded frames and add a clip about each JPEG.
- **Video export.** `VideoExporter` decodes each recording with WebCodecs, turns, crops, sizes and
  retimes its frames on a canvas, cuts and stretches its sound at its own pitch, mixes in replaced
  sound and music, and encodes and muxes the result as the recordings are.
- **Files.** The browser gives a page no file system, so captures are written to files the page
  keeps in memory while it's open. `MediaDestination.Library` saves a copy as a download.
- **Where it can't.** HEIF, RAW and Ultra HDR pictures are `Unsupported`: a canvas encodes none of
  them, and the camera's own data never reaches the page. No browser lets a page steady a
  camera's frames, so stabilization is `Unsupported` too, as is AR (WebXR takes the whole screen
  and camera with no viewfinder or frame access). Barcodes, text, faces, hands and people use
  optional page-supplied detectors and models (below).
- **Tested in.** Karma runs the tests in headless Chrome and Firefox on CI, Firefox on an Xvfb
  display on Linux, where headless Firefox has no WebGL. They also pass in Playwright's WebKit,
  with its mock camera and microphone granted up front.

The sample
----------
`samples/multiplatform` is a camera app on the shared API alone (#629): `shared` holds its one
screen, which `androidApp`, `desktopApp`, `webApp` and the Xcode project in `iosApp` each run.

- **What it does.** It asks for the camera as it starts, as a camera app does, then opens the back
  camera, else the front one, else any. The camera fills the screen, with a grid of thirds over
  the frames to switch on, and a picker for the cameras the system lists, by which way each faces.
  The session's state shows as icons, with no text: a spinner while the camera opens, and for a
  camera that's paused, failed, refused or missing, an icon and what the user can do about it,
  such as asking again, opening the system's settings or trying again.
- **Gestures.** Tap the viewfinder to focus and pinch it to zoom, where the camera can; the app
  names the viewfinder for screen readers.
- **Test cameras.** Each launcher runs the app on the [test cameras](#test-cameras) when asked:
  the Android app with the intent extra `testCameras` set to true, the desktop app with
  `--test-cameras`, and the iOS app launched with `-testCameras`, as on the simulator.
  `gradle :samples:multiplatform:shared:desktopTest` and `:iosSimulatorArm64Test` run it on them,
  through a live viewfinder, a picture, a recording and, on the desktop, its playback;
  `-Psample.screenshots=<folder>` saves what they see.
- **Android.** `gradle :samples:multiplatform:androidApp:installDebug`.
- **Desktop.** `gradle :samples:multiplatform:desktopApp:run` (`--args=--test-cameras` for the
  test cameras), on a machine with the
  [desktop runtime](#desktop-runtime). `-Pcom.xlythe.camera.gstreamer.root=<folder>` names a
  GStreamer unpacked outside the places an app looks. `gradle :samples:multiplatform:desktopApp:test`
  runs it offscreen on the machine's own cameras, and with `-Psample.window=true` in a window too.
  On a machine with no camera it shows that there's none. On macOS, the app's first request
  shows the system's camera prompt on the terminal's behalf, which a test can't answer, so the
  tests run there only with `-Psample.macos=true`.
- **iOS.** Open `samples/multiplatform/iosApp/iosApp.xcodeproj` in Xcode and run it. Its build
  runs Gradle for the shared framework: the `GRADLE` environment variable, else a wrapper at the
  repository's root, else the `gradle` on the path.
- **Browser.** `gradle :samples:multiplatform:webApp:wasmJsBrowserDevelopmentRun` serves it on
  `localhost`; `gradle :samples:multiplatform:webApp:wasmJsBrowserDistribution` writes the page to
  `samples/multiplatform/webApp/build/dist/wasmJs/productionExecutable`, to serve from any
  `https://` address.


The Compose API today
---------------------
The Compose API is `com.xlythe.compose.camera` and `CameraView.suggestionFlow()`, all in
`com.xlythe:camera-view`. Each composable hosts one of the library's Android views in an
`AndroidView` and passes its arguments to it.

### Entry points

| Area | Declarations | Hosts |
|---|---|---|
| Capture and controls | `Camera` (one current overload, two deprecated, four hidden), `rememberCameraController`, `CameraController`, `CameraSettings`, `rememberCameraSettings`, `CameraState`, 17 enums from `Quality` to `Extension` | `CameraView` |
| Media I/O | `takePicture`, `capturePicture`, `startRecording`, `recordVideo`, `startBurst`, `takeBracket`, `startPanorama` on `CameraController`; `CameraView.capturePicture`, `CameraView.recordVideo` | `CameraView` |
| Analysis | `CameraController.barcodes`, `enterBarcodeScanner`, `enterTextRecognizer`, `startFrameAnalysis`, `startMotionStream`, `setFaceDetectionListener`, `setSubjectTrackingListener`; `Camera`'s `onSuggestions`, `onReadings`, `onHistogram`, `onWaveform`; `CameraView.suggestionFlow` | `CameraView` |
| Effects | `Camera`'s `frameRenderer`, `cameraTextureProvider`, `audioProcessor`; `enterBackgroundReplacement`, `applyFaceMask`, `getLogLut` | `CameraView` |
| AR | `enterAr`, `exitAr`, `addArAnchor`; `CameraState.isArSupported`, `arTracking` | `CameraView` |
| Streaming | `CameraController.stream`, `canStreamWith`; `Video(stream = ...)` | `CameraView`, `VideoView` |
| Playback and viewing | `Video` (one current, one deprecated), `rememberVideoController`, `VideoController`, `Media` (two current, one deprecated, two hidden), `LargeImage`, `Panorama`, `Photosphere` | `VideoView`, `MediaView`, `LargeImageView`, `PanoramaView`, `PhotosphereView` |
| Editing | `Crop`, `FilterStrip`, `DrawingSurface`, `BrushPanel`, `Overlays`, `ObjectSelection`, `TextSelection`, `Translation`, `Highlight` (two), `HighlightMatch`, `editPicture`, `editVideoFrame` | `CropView`, `FilterStripView`, `DrawingView`, `BrushPanelView`, `OverlayView`, `SelectionView`, `TextSelectionView`, `TranslatedTextView`, `HighlightView`, `PictureEditor` |
| Permissions | `Permissions.REQUIRED_PERMISSIONS`, `OPTIONAL_PERMISSIONS` | |

### Platform types in the Compose API

A shared API can name none of these. Each needs a common type of the library's own, or stays in an
Android-only overload beside the shared one.

| Type | Where the Compose API names it |
|---|---|
| `java.io.File` | Capture and recording destinations, `onImageCaptured`, `onVideoCaptured`, `editPicture`, `editVideoFrame`, every viewer's `file` |
| `android.net.Uri` | `onImageSaved`, `onVideoSaved`, burst and bracket callbacks, `getLogLut`, viewers' `uri`, `Video`, `editPicture`, `editVideoFrame` |
| `android.content.Context` | `editPicture`, `editVideoFrame` |
| `android.graphics.Bitmap`, `Matrix`, `Rect` | `Crop`, `FilterStrip`, `Highlight`, `HighlightMatch`, `CameraController.focus`, `setFaceDetectionListener` |
| `android.view.KeyEvent` | `CameraController.dispatchKeyEvent` |
| `android.view.Menu`, `MenuItem` | `Camera`'s `onCreateSuggestionActions` and `onSuggestionActionClicked`, barcode actions, `TextSelection` entity actions |
| `android.media.AudioDeviceInfo` | `CameraSettings.audioInput`, `CameraState.audioInputs` |
| `android.widget.ImageView.ScaleType` | `Media`'s `scaleType` |
| The library's views: `CameraView`, `CropView`, `FilterStripView`, `DrawingView`, `OverlayView`, `SelectionView`, `TextSelectionView` | `onView` callbacks, the `CameraView` extensions, `CameraState.arTracking` |
| The library's Java types that hold platform types | `Face` (`Point`, `Rect`), `FrameStream.Frame` (`Image`, `Matrix`, `Size`), `FrameStream.Params` and `VideoStream.Params` (`Size`), `Suggestion` (`PointF`), `RecognizedText` and `TranslatedText` (`Matrix`, `Canvas`), `PictureEdits`, `Selection` and `Drawing` (`Bitmap`), `Overlay` and `CameraLens` (`Parcelable`), `BackgroundReplacer` and `FaceMask` (`Bitmap`), `CameraTextureProvider` (`SurfaceTexture`), `VideoStream` (`InputStream`) |
| `@IntDef` ints | `Barcode.Format`, `TextRecognizer.Script`, `MediaView.MediaType`, `Suggestion.Kind`, and `CameraSettings`' `voice`, `microphoneDirection` and `detections` |

`androidx.compose` types (`Modifier`, `MutableState`, `Color`, `Path`, `Offset`, `Saver`),
`kotlinx.coroutines.flow.Flow` and `kotlin.time.Duration` are multiplatform already.

### What the API is built on

| Area | Android dependencies |
|---|---|
| Capture and controls | Camera2; CameraX (`androidx.camera` 1.7 or newer), whose device workarounds the Camera2 path shares; the legacy camera API below API 21; `androidx.lifecycle` |
| Media I/O | `MediaStore`; `MediaRecorder`, `MediaCodec` and `MediaMuxer`; `androidx.exifinterface`; the platform's HEIF and Ultra HDR encoding |
| Analysis | ML Kit barcode scanning (in the full build); ML Kit text recognition, face detection, selfie and subject segmentation, and entity extraction, each added by the app; MediaPipe tasks-vision, added by the app |
| Effects | OpenGL ES 2 and `SurfaceTexture`, through `FrameRenderer`, `BackgroundReplacer` and `FaceMask`; segmentation and face landmarks from the analysis dependencies |
| AR | ARCore, added by the app |
| Playback and viewing | `MediaPlayer`, `MediaMetadataRetriever`, `BitmapRegionDecoder`; media3 for streamed feeds; the rotation sensors for `Photosphere` |
| Editing | `Bitmap`, `Canvas` and `BitmapRegionDecoder`; `MediaMetadataRetriever` for a video's frames |
| Streaming | `MediaCodec` and `AudioRecord`, into `VideoStream`'s input streams |
| Permissions | Runtime permissions, per API level |


Media in and out
----------------
How pictures and videos are written and read, in `commonMain` (#602):

- **Destinations.** `MediaDestination` is `File(path)`, `Memory`, `Temporary`, `Stream(sink)` or
  `Library`. The app owns what's written, except a `Temporary` file, which the library deletes when
  the `Media` it returns is closed. A file is written beside its path and moved into place, so the
  path never holds a partial file.
- **Sources.** `MediaSource` is `File(path)`, `Memory(bytes)`, `Stream(chunks)` or
  `Library(reference)`. A `LibraryReference` is the platform's own name for an item: a content URI,
  a Photos local identifier, or a path.
- **What it is.** `Media` carries its `MimeType` and its `MediaOrientation`: EXIF's eight
  orientations, each a clockwise rotation and a mirror.
- **Seeking.** A stream can't be sought. A muxer, which seeks back through its file, writes a
  temporary file that's streamed afterwards; a reader that seeks gets a stream copied to a
  temporary file first.
- **Failures.** A failed or cancelled write deletes the files it made and adds nothing to the
  library. Errors come out as a `MediaException`, whose `MediaFailure` is `StorageFull`,
  `AccessDenied`, `NotFound`, `NotImplemented` or `IoError`. Progress is `MediaProgress`, in bytes.

The internal `MediaIo` does all of this the same way on every platform, with Okio for files. Each
platform adds its encoders and a `MediaLibrary`: MediaStore on Android (#606) and Photos on iOS
(#609). On macOS, Windows and Linux the library is the user's Pictures and Videos folders, through
the common `FolderLibrary`, given the folders and item names by the desktop target. Until a
platform has its library, a write to `Library` fails with `NotImplemented`.


Editing pictures
----------------
A picture a capture returned is edited and written again in `commonMain` (#625), with the edits
camera-view's `PictureEditor` makes on Android:

- **Edits.** `PictureEdits` holds a quarter turn, horizontal and vertical flips, straightening by
  up to 45 degrees, a crop, a perspective (`PerspectiveCorners`, four corners squared up into the
  picture), a 4x5 `ColorMatrix` and an overlay drawn over the picture before it's turned. They
  apply in that order to the upright picture; each is a fraction of the picture, so they mean the
  same at any resolution.
- **Preview.** `EditedPicture(media, edits)` shows the edit as it will be written, decoded at the
  detail its space needs and decoded again only when a crop or a larger space needs more. It's
  placed by `contentScale` and `alignment`, as `Image` places a picture, and draws nothing else.
- **Export.** `rememberPictureExporter().export(media, edits, destination)` writes the edit at the
  picture's full resolution to any `MediaDestination`, and returns the new `Media`. `formats()`
  says what it writes. A picture too large for the memory there is, or damaged, fails with
  `IoError`; a format the platform doesn't write or read fails with `NotImplemented`. Cancelling
  the call writes nothing.
- **Metadata.** Every EXIF field the original has comes through, its place included, with the
  picture marked upright and its new size; a thumbnail the original carries is made again from the
  edit. Turns and flips alone, written in the picture's own format, change only its orientation,
  so every pixel stays as it was.

Each platform draws the edit and writes it with what it has:

| | Android | iOS | Desktop |
|---|---|---|---|
| Draws the edit | camera-view's `PictureEditor` | Compose's canvas, as the preview draws it | Compose's canvas, as the preview draws it |
| Reads | The system's decoders | ImageIO | Skia: JPEG, PNG, WebP, GIF and BMP |
| Writes | JPEG, PNG, and HEIF where the device has an encoder | JPEG, PNG, and HEIF where ImageIO lists it | JPEG and PNG |
| Metadata | camera-view's EXIF code | ImageIO's properties | The original's EXIF block, rewritten |

A HEIF or RAW picture can't be edited on the desktop, which has no decoder for either that every
machine has; `export` fails with `NotImplemented` and `EditedPicture` shows nothing.


Frames for analysis
-------------------
`CameraSession.analyzeFrames(options) { frame -> ... }` hands an analyzer the open camera's frames,
in `commonMain` (#621):

- **Newest only.** The analyzer runs on the platform's own thread, one frame at a time. A frame
  that comes while it's busy is dropped, so a slow analyzer gets the newest frame and holds up
  neither the camera nor the viewfinder. A frame is valid only during the call: reading its planes
  after it returns throws.
- **Layouts.** `FrameFormat.YUV_420` is three planes, Y, U and V, whose U and V may be interleaved
  (a pixel stride of 2), as phones stream them; `BGRA_8888` is one. `FrameOptions.maxDimension`
  bounds the longer side. A frame that's already as asked comes as the camera gave it, row padding
  and all, without a copy. Any other is converted (full-range BT.601) or scaled (nearest neighbour)
  in common code, into planes without padding.
- **Placement.** `rotationDegrees` and `mirrored` are the viewfinder's: turned clockwise, then
  mirrored, the frame shows as the preview does. `timestampNanos` grows from frame to frame on the
  platform's clock below.
- **What it shows.** What the preview's frames show, so a point found in a frame is the same point
  of the preview's, as the viewfinder's overlay maps it. On Android, a backend may stream analysis
  in another shape than its preview, as Camera2 streams 4:3 frames under a phone's 20:9 preview;
  such a frame is cut to its middle in the preview's shape, which is the part the preview shows.
- **Lifetime.** It runs until it's cancelled, from camera to camera as the session opens them, one
  analysis to a session at a time. An analyzer that throws ends it with that exception.
- **Backpressure.** `droppedFrames` says how many frames the camera captured between the
  analyzer's last frame and this one that it never got, counted from each frame's place among all
  the camera captured: 0 while it keeps up. An analyzer can lower `maxDimension` or skip work when
  it climbs. Only one frame is ever held for the analyzer, so the count is the whole cost.
- **Motion.** With `FrameOptions(motion = true)`, `motion` holds the gyroscope's and
  accelerometer's readings up to the frame's timestamp, in the frame's own axes (x along its
  rows, y down its columns, z toward the scene), each handed over once. On a Galaxy S25 Ultra:
  about 190 gyroscope and 50 accelerometer readings a second on every backend, and a phone lying
  face up reads gravity as -9.71 along its back camera's z.
- **Capture.** `exposureTimeNanos`, `iso` and `focusDistanceDiopters` are the camera's own report
  for that frame, or null where the platform has none (table below). On a Galaxy S25 Ultra they
  match the Exif of a picture taken among the frames: 41.622 ms against 41.667 ms, ISO 6938 for
  both, on Camera2 and CameraX.

| | Android | iOS | Desktop |
|---|---|---|---|
| Frames from | camera-view's frame analysis: Camera2, CameraX and the old camera API, read through the frame's planes | An `AVCaptureVideoDataOutput` that discards late frames | The stream's appsink, beside the viewfinder's copy |
| As the camera gives them | YUV | YUV (`420f`) or BGRA, as asked | BGRA |
| Timestamp | camera-view's: the sensor's clock on Camera2 and CameraX, and when the frame arrived on the old camera API, on the boot clock | The presentation time, on the host clock | When the stream took the frame, on `System.nanoTime()` |
| Turn | The display's, as the preview's | The interface orientation's, as the preview's | None |
| Exposure time, ISO | Each frame's capture result, on Camera2 and CameraX (ISO with the sensitivity boost, as Exif has it); none on the old camera API, which reports none | The Exif AVFoundation attaches to each frame | None: GStreamer's camera sources carry none |
| Focus distance | Each frame's capture result, on Camera2 and CameraX, in diopters | None: AVFoundation's lens position has no unit | None |
| Motion | camera-view's motion stream, on every backend | Core Motion's device motion, 100 times a second | None: a desktop camera doesn't move with the computer |
| Dropped frames | Counted from every capture result, or every preview callback on the old camera API | Counted from every frame the output delivers or drops as late | Counted from the source's frame numbers where it numbers them (V4L2, the test source), else from the frames the stream took |

Streaming frames
----------------
`CameraSession.streamFrames(options, transport)` sends the open camera's frames to a peer, through
a `FrameTransport` the app supplies (#628): a socket, a WebRTC track, or `FrameLoopback` in the
same process. It runs on `analyzeFrames`, so it follows the session from camera to camera.
Analyzers and streams share one start of the camera's frames, each in its own options and at its
own pace: a slow one holds back none of the others.

- **Frames.** Each is a copy that stays valid after the call, in the format and size
  `FrameOptions` asks for, with the camera's `timestampNanos` and its turn and mirroring to show
  it upright. `CameraFrame.toImageBitmap()` draws one as it came from the camera.
- **Backpressure.** A slow peer builds no queue. While `send` runs, only the camera's newest
  frame waits, and the next frame sent counts in `droppedFrames` the ones the peer was too slow
  for. The preview and any recording run on at their own rate.
- **Lifecycle.** The stream ends when the caller is cancelled or `send` throws, as for a peer
  that's gone. The camera's frames stop with it, and a waiting frame is dropped, so a peer that
  reconnects on a new stream gets only frames from after it came back.
- **Permissions.** Streaming needs the camera, open, and nothing more: the library opens no
  connection, so the network, and what leaves the device, is the transport's.
- **Sound.** `CameraSession.streamAudio(transport)` sends the microphone's sound to an
  `AudioTransport` in `AudioChunk`s: 20 ms of 16-bit samples, channels interleaved, each stamped
  on the clock the camera's frames are, so a peer lines the two up. A slow peer gets up to half a
  second of sound waiting; past that the oldest is dropped, and the next chunk counts it in
  `droppedChunks`. It needs `Permission.MICROPHONE`, and throws `CaptureException` with
  `Unavailable` without it, or `Unsupported` where the device has no microphone. It runs with or
  without a camera open, and when it returns, the stream's microphone stops and waiting sound is
  dropped. `AudioLoopback` is its in-process peer.

The sample's settings turn on a remote preview: the frames sent through a `FrameLoopback` as slow
as a network's, drawn in a corner as a peer would see them, with the microphone's level, through an
`AudioLoopback`, along its bottom.

Barcodes, text and documents
----------------------------
Detectors an analyzer runs on the frames it's given, in `commonMain` (#622):

```kotlin
val scanner = remember { BarcodeScanner(setOf(BarcodeFormat.QR_CODE, BarcodeFormat.EAN_13)) }
DisposableEffect(scanner) { onDispose { scanner.close() } }
LaunchedEffect(session) {
    session.analyzeFrames(FrameOptions(maxDimension = 1280)) { frame ->
        codes = scanner.scan(frame)
    }
}
Viewfinder(session) {
    for (code in codes) {
        val corners = code.corners.mapNotNull { toView(it) }
        // Draw the outline through corners.
    }
}
```

- **What each gives.** `BarcodeScanner.scan` gives each `Barcode`'s format and raw value, and
  the `timestampNanos` of the frame it's found in.
  `TextRecognizer.recognize` gives `RecognizedText`: its lines, each with its words, text and
  confidence, and the `timestampNanos` of the frame it's read in. `DocumentFinder.find` gives the one `Document` in view, or null: its shape (`PAGE`,
  `RECEIPT` or `CARD`, by its sides' ratio, as camera-view tells them apart) and confidence. Each
  has four corners in frame coordinates, clockwise from the one nearest the top left of the upright
  scene, and their bounds; `toView` puts them on the viewfinder.
- **The same everywhere.** Every platform reads the frame's brightness turned upright, so each
  finds the same things however the device is held. A 1D code's corners are measured from its bars
  in common code, as platforms give anything from the line they read to a loose box. UPC-A is
  UPC-A's 12 digits where it's asked for, and EAN-13's 13 where only EAN-13 is.
- **One frame at a time.** Each call blocks the analyzer until it's done; the first also loads the
  model. A detector reads one frame at a time, and a second call while one runs throws. A
  browser's one thread can't block, so there the scanner and recognizer hand the frame over and
  return what they last found, which may be in an earlier frame: each `Barcode.timestampNanos`, and
  `RecognizedText.timestampNanos`, says which, and the corners are in that frame's coordinates.
  Before its first frame is read, each finds none, and `RecognizedText.timestampNanos` is
  `Long.MIN_VALUE`.
- **Closing.** `close()` from any thread lets the detector go: at once, or as a read under way
  ends, which is asked to end early where the platform can. Reads after it find nothing.
- **Whether each can run.** `BarcodeScanner.availability`, `DocumentFinder.availability` and
  `TextRecognizer.availability(script)` are each a `Capability<Unit>`: `Supported`; `Unsupported`
  where the device can't, as for a script iOS's Vision doesn't read; or
  `Unavailable(UnavailableReason.ModelMissing)` where the app hasn't added what the platform needs,
  as an Android app built without ML Kit's barcode scanning, or without a script's text model,
  hasn't, or a page in a browser without a `BarcodeDetector`, or without tesseract.js and a
  script's language data, hasn't. A read that can't run throws `IllegalStateException` saying
  why. camera-compose downloads nothing itself: each model is in the app or the OS, or, in a
  browser, wherever the page says.

| | Android | iOS | Desktop | Browser |
|---|---|---|---|---|
| Barcodes | ML Kit, as camera-view's scanner runs it (optional on the core build) | Vision | [ZXing](https://github.com/zxing/zxing) 3.5, in the library | The page's `BarcodeDetector`: the browser's own, or a polyfill the app adds |
| Text | ML Kit's models for the scripts the app adds | Vision, on the device | Tesseract 5 through bytedeco's JavaCPP, where the app adds it and a model (below) | Tesseract 5 through tesseract.js, where the page adds it and a model (below) |
| Documents | camera-view's document finder | Vision's rectangle detection | camera-view's document finder, in common code | camera-view's document finder, in common code |

In a browser, barcodes are read by the Shape Detection API's `BarcodeDetector`, which Chrome has
on macOS, Android and ChromeOS. Elsewhere the app adds one, as the
[barcode-detector](https://www.npmjs.com/package/barcode-detector) package's polyfill does,
ZXing-C++ in WebAssembly, by a script tag or its bundler: it puts a `BarcodeDetector` on the page
only where the browser has none. camera-compose names no npm package. The scanner reads the
formats asked for that the page's detector reads. The browser tests add the polyfill, which
Firefox, WebKit and Chrome on Linux use, while Chrome on macOS uses its own.

Text on the desktop needs `org.bytedeco:tesseract:5.5.3-1.5.14` with its natives for each OS
(`tesseract`, `leptonica` and `javacpp` with the `macosx-arm64`, `windows-x86_64` or
`linux-x86_64` classifier: 6 to 10 MB per OS; bytedeco builds none for Windows on Arm), and a
model from [tessdata_fast](https://github.com/tesseract-ocr/tessdata_fast), such as
`eng.traineddata` (4 MB) for Latin. The folder holding it is `-Dcom.xlythe.camera.tessdata=<folder>`,
`TESSDATA_PREFIX`, or the OS's usual one (`/opt/homebrew/share/tessdata`,
`/usr/share/tesseract-ocr/5/tessdata`, `C:\Program Files\Tesseract-OCR\tessdata`). The desktop
tests read text when Gradle is given `-Pcameraview.tessdata=<folder>`, and otherwise hold it to
failing as a missing model does.

Text in a browser needs [tesseract.js](https://www.npmjs.com/package/tesseract.js) on
`globalThis.Tesseract`, by a script tag or the app's bundler, and the same tessdata_fast models,
named as the portrait models are: in the folder `globalThis['com.xlythe.camera.models']` names,
or by each file's own URL there, which ends in its name, such as `eng.traineddata`. tesseract.js
fetches the model from there, and its worker and WebAssembly core from wherever the page's
`Tesseract.createWorker` says, which is jsDelivr unless the page wraps `createWorker` to add its
own `workerPath` and `corePath`, as the browser tests do. camera-compose names no npm package.
The browser tests read text when Gradle is given `-Pcameraview.tessdata=<folder>`.

Faces, hands and people
-----------------------
Three readers, in `commonMain` (#623), find people in the frames `analyzeFrames` hands an analyzer.
Each takes a frame inside the analyzer call, blocks until the platform's detector is done, and
returns what it found with the frame's `timestampNanos`, so an overlay can tell how old it is. A
browser's one thread can't block, so there a reader hands the frame to the detector and returns
what it last found, in an earlier frame, whose `timestampNanos` it gives; before the first frame is
read it finds nothing, at `Long.MIN_VALUE`:

- **`FaceDetector`.** `detect(frame)` gives `DetectedFaces`: each `Face` has its bounds and five
  `FaceLandmark`s, the eyes, the nose and the corners of the mouth. Left and right are the
  person's own.
- **`HandDetector(maxHands)`.** `detect(frame)` gives `DetectedHands`: each `Hand` has 21
  `HandJoint`s, the wrist and four along each finger, and its `HandSide` where the platform tells.
- **`PersonSegmenter`.** `segment(frame)` gives a `PersonMatte`, a grid over the frame of how sure
  it is of a person at each cell, from 0 to 1. `confidenceAt(framePoint)` reads the cell under a
  point.

Points, bounds and the matte are in frame coordinates, as the frame's buffer lies before it's
turned, so `ViewfinderScope.toView` puts them on the viewfinder and `toFrame` finds the matte's
cell under a point of it. A reader is `AutoCloseable`: it holds the platform's detector from its
first frame until it's closed, and closing it during a read ends that read; one that's closed finds
nothing. One reads one frame at a time.

Each has an `availability`: `Supported`, `Unsupported` where the device can't, or
`Unavailable(UnavailableReason.ModelMissing)` where the app hasn't added what the platform's
detector needs. A reader that can't run throws `IllegalStateException` on its first read, saying
why.

| | Android | iOS | Desktop | Browser |
|---|---|---|---|---|
| Faces | ML Kit's face detection, which the app adds (`com.google.mlkit:face-detection`) | Vision's face landmarks | YuNet | YuNet |
| Hands | MediaPipe's gesture recognizer, API 24 and up: camera-view's `tasks-vision` and the app's `gesture_recognizer.task` asset | Vision's hand pose | MediaPipe's palm detector and hand landmarks | MediaPipe's palm detector and hand landmarks |
| People | ML Kit's selfie segmenter, which camera-view brings | Vision's person segmentation, fast | PP-HumanSeg | PP-HumanSeg |
| Where it can't run | `Unavailable` without the dependency or asset; hands `Unsupported` before API 24 | `Unsupported` in the simulator, which runs Vision's portrait requests without their models' engine, and where the iOS lacks the request: hands before iOS 14, people before 15 | `Unavailable` without the runtime or the model | `Unavailable` without onnxruntime-web on the page or the models named |

On Android, the detectors are camera-view's own: `SmileDetector`'s ML Kit face detection,
`PalmDetector`'s gesture recognizer and `SegmentationAnalyzer`'s selfie segmenter, through a reader
camera-view keeps to its library group. camera-compose takes the app's `Context` from AndroidX
Startup to open the gesture recognizer's asset.

On iOS, the simulator is told apart when camera-compose is compiled: its iosSimulatorArm64 build
reports each detector `Unsupported`, and the iosArm64 build a device runs never does for that
reason.

On the desktop, the detectors are models from [OpenCV's model zoo](https://github.com/opencv/opencv_zoo),
run by [ONNX Runtime](https://onnxruntime.ai), which the app adds:
`com.microsoft.onnxruntime:onnxruntime:1.32.0`, one jar with the natives for macOS on Apple
silicon, Windows on x64 and Linux on x64 and arm64. Elsewhere, as on an Intel Mac or Windows on
Arm, the detectors are unavailable unless the app brings a runtime built for the machine. The
models aren't in the library. An app puts them, by their names in the zoo, on its
classpath under `com/xlythe/camera/compose/models/`, or in a folder the system property
`com.xlythe.camera.models` names:

| Model | Zoo folder | License |
|---|---|---|
| `face_detection_yunet_2023mar.onnx` | `models/face_detection_yunet` | MIT |
| `palm_detection_mediapipe_2023feb.onnx` | `models/palm_detection_mediapipe` | Apache 2.0 |
| `handpose_estimation_mediapipe_2023feb.onnx` | `models/handpose_estimation_mediapipe` | Apache 2.0 |
| `human_segmentation_pphumanseg_2023mar.onnx` | `models/human_segmentation_pphumanseg` | Apache 2.0 |

In a browser, the detectors are the desktop's models, run by
[onnxruntime-web](https://onnxruntime.ai/docs/tutorials/web/), which the page adds as it likes, by a
script tag or its bundler, so that it's on `globalThis.ort`; camera-compose names no npm package.
The page names the models with `globalThis['com.xlythe.camera.models']`, the browser's stand-in
for the desktop's system property: a folder's URL, which the models are fetched from by their
names, or an object that maps each name to its URL or its bytes. Each model is fetched once for the
page. The runtime runs a model on the GPU through WebGPU where the browser has an adapter, and
otherwise on the CPU through WebAssembly in the runtime's own worker, which camera-compose turns
on with `ort.env.wasm.proxy` where the page hasn't set it, so a frame's run never stalls the page.

The portrait contract in `src/portraitContract` holds every platform to the same pictures: three
faces in a crew, one behind glasses, a waving right hand and a person's outline, each as YUV and
BGRA frames turned 0, 90, 180 and 270 degrees. It runs in `desktopTest` with the models named by
`-Pcameraview.models=<folder>`, which CI downloads, and without them, where each detector reports
its model missing; in `wasmJsBrowserTest`, in headless Chrome and Firefox, with onnxruntime-web
and the same models on the test page; in the iOS simulator, where each reports `Unsupported`; and on Android devices
in `androidDeviceTest`. On iOS, `VisionReadingTest` reads what Vision on Apple silicon gave for the
same pictures.

Anchors, ARCore's and ARKit's, are a session of their own rather than a reader of frames, so they
come with the AR session below (#744).


AR
--
`CameraSession.runAr { ar -> ... }` hands the open back camera to the platform's AR runtime until
the block returns, in `commonMain` (#744), keeping ARCore's and ARKit's types out of the shared API:

- **World and frames.** The world is in metres with +y up against gravity and the origin where AR
  started; the camera looks down its own -z. `ar.frame` holds each `ArFrame`: `timestampNanos`,
  `tracking` (`ArTracking`: `TRACKING`, `INITIALIZING`, `INSUFFICIENT_LIGHT`, `EXCESSIVE_MOTION`,
  `INSUFFICIENT_FEATURES`, `STOPPED`), `camera` (`ArPose`), `anchors` (`List<TrackedAnchor>`), and
  `depth` (`ArDepth`).
- **Surfaces and anchors.** `ar.hitTest(framePoint)` finds the nearest `ArHit`
  (`HORIZONTAL_PLANE`, `VERTICAL_PLANE` or `POINT`) in frame coordinates. `ar.addAnchor(pose)`
  places an `ArAnchor` whose `TrackedAnchor.framePoint` projects into the frame coordinates
  `ViewfinderScope.toView` maps; `ar.removeAnchor(anchor)` lets it go.
- **Depth.** Where `CameraCapabilities.arDepth` is `Supported`, `ArFrame.depth` carries a grid of
  distances in metres along the camera's view direction, with `ArDepth.at(framePoint)` sampling in
  frame coordinates.
- **Capabilities and handover.** `CameraCapabilities.ar` and `arDepth` report `Supported`,
  `Unsupported` (front/external cameras, devices without AR support, desktop, browser, and the iOS
  simulator), or `Unavailable` (`RuntimeMissing` where Google Play Services for AR isn't installed,
  `Pending` while availability is checked, or `Combination` while a photo mode is on). While AR
  runs, other camera features are `Unavailable(Combination)` and return once `runAr` ends.

| | Android | iOS | Desktop | Browser |
|---|---|---|---|---|
| Runtime | ARCore through `camera-view` on Camera2, returning to the app's chosen backend afterwards | ARKit (`ARWorldTrackingConfiguration`) on a real back camera; `Unsupported` in the simulator | `Unsupported` | `Unsupported` |
| Depth | ARCore depth where the device supports it | ARKit LiDAR scene depth where the device has LiDAR | `Unsupported` | `Unsupported` |

Physical device motion and depth checks are described in [qualification](qualification.md#ar-hardware-checks).

Pictures and recordings
-----------------------
What an app captures with, on `CameraSession`, in `commonMain` (#604):

- **Pictures.** `takePicture(destination, options)` returns the `Media` once it's written.
  `PictureOptions` are camera-view's: a `FlashMode` (`OFF`, `ON`, `AUTO`) and a `CaptureQuality`
  (`LOW`, `MEDIUM`, `HIGH`, `MAX`: 480, 720 and 1080 lines, and the largest). Pictures are taken one
  at a time, in the order asked; a second waits for the first.
- **Picture formats.** `setPictureFormat` picks what pictures are written as: `JPEG`, `HEIF`,
  `PNG`, `RAW` (a DNG) or `ULTRA_HDR`, as `CameraCapabilities.pictureFormats` says the camera
  writes, and `CameraControls.pictureFormat` says which is set. Every camera opens in JPEG. In
  every format the EXIF orientation says how to turn the picture upright, and the EXIF says where
  it was taken. RAW and Ultra HDR are the camera's whole frame, so a look or overlays rule them out
  while they're set, and neither takes a burst or a picture beside a recording. A phone's PNG is
  its JPEG, taken at the highest quality and written again, turned upright since few decoders
  turn a PNG by its EXIF; the desktop writes the frame as a PNG directly.
- **Bursts.** `takeBurst(count, destination, options)` is a `Flow` of up to `count` pictures, each
  written where `destination(index)` says. Collecting it starts the burst, and cancelling the
  collector ends it early, keeping what it emitted.
- **Recordings.** `startRecording(destination, options)` returns a `Recording` once the camera
  records. `RecordingOptions` are sound on or off, a `CaptureQuality`, and camera-view's limits: a
  longest duration and a largest file. A `Recording` has `state` (`RECORDING`, `PAUSED`, `STOPPING`,
  `ENDED`), `progress` (the time recorded, not counting pauses, and the file's size), `pause`,
  `resume`, `stop`, `cancel` and `await`. `stop` and `await` return the same `Media` however often
  they're called, once `stop`, a limit, the camera closing or an interruption has ended it, all of
  which keep what was recorded. `cancel` keeps nothing.
- **What's captured.** What the viewfinder shows: a front camera's capture is mirrored as its
  preview is, and every capture keeps to the part of the frame the viewfinder shows. There are no
  options for either.
- **Where it was taken.** Both options take a `CaptureLocation`, camera-view's location tagging:
  `Device` by default, where the device is while the app holds a location permission (never asked
  for), as `setLocationTaggingEnabled(true)`; `None`, as `setLocationTaggingEnabled(false)`; or
  `Given(GeoLocation)`, a place the app gives, whatever permission it holds. `GeoLocation` holds
  what Android's `Location` gives a capture's tags: latitude and longitude in WGS 84, and altitude
  above sea level, accuracy, speed, bearing and the fix's time where they're known. A picture keeps
  it in its EXIF GPS tags and a video as its ISO 6709 location. A platform with no location service
  the library reads tags nothing for `Device`.
- **Capabilities.** `CameraCapabilities` gains `snapshot` (a picture while recording), `pause`,
  `burst` and `flash`, beside `photo`, `video` and `audio`. A capture checks what it needs first:
  sound needs `audio`, which is `Unavailable` without the microphone permission; a recording without
  sound doesn't, and doesn't use the microphone. Automatic flash on a camera without one takes the
  picture without it.
- **Failures.** A `CaptureException` carries a `CaptureFailure`: `Unsupported`, `NotImplemented`
  and `Unavailable(reason)`, as the capability says; `CameraClosed`; `Busy`, as one recording runs
  at a time and a burst has the camera to itself; `Cancelled`; `WriteFailed`, with the
  `MediaFailure`; or `SystemError`. A capture that fails or is cancelled leaves nothing at its
  destination.

Each platform's opened camera hands the session an internal `CameraCapture`, which takes a
picture or records into a file it's given. The session decides what may run when, checks
capabilities, writes each file to its destination through `MediaIo`, counts the time recorded on
its clock, and ends captures as the camera closes or is interrupted. A fake platform in
`commonTest` holds every platform to that, on the test's clock. The volume-key shutter and the
actions beside suggestions have no shared API: an app's own key handler or button calls these.

On Android (#606), camera-view's own capture takes them, on whichever backend the app chose:
`takePicture`, `startBurst` and `startRecording` into the file the session names, with the flash,
quality and limits set on the view first. The view takes the viewfinder's shape (camera-view's
`AspectRatio.VIEW`) while the viewfinder crops the frames, and the whole frame while it shows all
of it; an off-centre alignment still captures the centred part. A recording without sound has no
sound track and needs neither the microphone nor its permission, and a recording returns once its
recorder takes frames, through hooks camera-view keeps to its library group. The old camera API's
recorder takes the camera's whole frame, so its videos aren't cropped as its pictures are.
`Library` is MediaStore, under Pictures/CameraView and Movies/CameraView as camera-view's own
gallery captures are. A burst never fires the flash, so `FlashMode.ON` in a burst, or in a picture
during a recording, is `Unsupported`. A capture's `CaptureLocation` sets camera-view's location
tagging, and a given place reaches every backend's own writers through a hook camera-view keeps to
its library group, so it's written as a device fix is: EXIF GPS in pictures, and the recorder's
location and camera-view's ISO 6709 tag in videos. camera-view tags a recording again as it
finishes, so a picture taken during a recording is tagged as the recording is.

On iOS (#609, #610), pictures come from the session's `AVCapturePhotoOutput`, cut to what the
viewfinder shows and shrunk to the quality's lines with ImageIO, keeping their EXIF. Recordings come
from the session's video and audio data outputs, locked to the viewfinder's orientation, into
`AVAssetWriter`, which crops and scales them. They're QuickTime files, as AVFoundation keeps a
location only there. The video data output is the one frame analysis reads, as a session may take
only one, so a recording and analysis run at once, whichever starts first (#726): while a recording
has turned and mirrored the frames, each analyzed frame says only what's left to show it as the
preview does. A capture's location is EXIF GPS in a picture and ISO 6709 in a video, both
QuickTime's metadata and its user data. `CaptureLocation.Device` is Core Location's latest fix,
followed while the camera is open and only where the app is already allowed the location; iOS 13
says so only through a call iOS 14 deprecated, so there it tags nothing. `Library` is Photos, adding
only. Automatic flash on a camera without one takes the picture without it.

On the desktop (#616, #617), captures take the frames the preview's GStreamer stream already
decodes, so a camera is never opened twice. The camera's pipeline runs on the system clock, as the
microphone's does, so sound and frames share one time base. Pictures are JPEG with their pixels
turned and mirrored as the preview shows them; recordings are H.264 or HEVC from the OS encoder, and
AAC, in MP4. Both are cut to what the viewfinder shows and shrunk to the quality's lines before
they're turned. A given location is EXIF GPS in a picture and the movie's `©xyz` ISO 6709 user data,
as Android's recorder writes it, in a video; the desktop reads no location service, so
`CaptureLocation.Device` tags nothing. `Library` is the Pictures and Videos folders. No desktop
camera API drives a flash, so `flash` is `Unsupported`.

`CameraSession.setPhotoMode` takes pictures in a `PhotoMode`: night, HDR, auto, face retouch or
background blur, each listed in `CameraCapabilities.photoModes`. Android runs camera-view's modes,
the phone maker's processing where the camera has it and camera-view's own where it hasn't. Which
modes the maker's processing runs is asked of its extension service off the main thread, once per
camera, which some phones answer slowly or never, so the modes are `Unavailable` for
`UnavailableReason.Pending` until it answers. iOS
and the desktop run a port of camera-view's own processing in common code, so a mode's pictures
come out alike: night, HDR and auto take a short burst through the camera's own burst, line its
frames up, average them and tone-map the result, and the picture keeps the reference frame's
metadata with EXIF's custom rendered and scene capture type fields set. Face retouch and background
blur find faces and people with the same detectors as `FaceDetector` and `PersonSegmenter`, so
they're offered where those run: on the desktop where the app adds ONNX Runtime and the models,
`Unavailable` for `ModelMissing` otherwise, and on iOS everywhere but the simulator. Android's
background blur, where the camera doesn't blur itself, needs ML Kit's selfie segmenter in the app,
and is `Unavailable` for `ModelMissing` without it. While a mode is on the camera
takes pictures and nothing else, on every platform: recordings, bursts, the flash and the torch are
unavailable for the combination, and frame analysis is handed no frames until the mode is off.

`CaptureContract`, in `src/captureContract`, holds all three to the same checks through the real
session, a place read back from each picture and video among them: Android on a device's camera
through each of camera-view's three backends (`CaptureContractDeviceTest`, `-e backend`) and on
the old-API backend under Robolectric, as the reference; iOS on synthetic frames and sound through
AVAssetWriter; and the desktop on GStreamer's test patterns and a test tone. `commonTest` and
`androidDeviceTest` both compile it, as the device tests don't build `commonTest`.


Showing what was captured
-------------------------
How an app shows the `Media` a capture returns, in `commonMain` (#626):

- **`MediaViewer(media, modifier, state, contentScale, alignment)`** shows a picture upright, as its
  `MediaOrientation` says, or plays a video. It's placed as Compose's `Image` places a picture:
  `ContentScale.Fit` and centred by default, nothing drawn outside the viewer.
- **`PlaybackState`**, from `rememberPlaybackState(playing, looping, volume)`, plays the video and
  says where it is: `status` (`Loading`, `Ready`, `Ended`, `Failed(MediaFailure)`), `isPlaying`,
  `position`, `duration`, `looping` and `volume`, as Compose state; `play`, `pause` and
  `seekTo(position)`, which may come before the video is open. A video stops on its last frame at
  its end, and `play` starts it again from the beginning. A picture never plays.
- **`MediaThumbnail(media, modifier, position, contentScale, alignment)`** shows a picture, or a
  video's frame at `position`, decoded no larger than covers its space, so a grid of them stays
  light. `ContentScale.Crop` by default.
- **No UI of its own.** Neither has a background, controls or text. Taps reach the app, which draws
  its own controls from `PlaybackState`. A video that can't be read is `Failed(IoError)`; a file
  that isn't there, or `Media` with no source, `Failed(NotFound)`; a thumbnail that can't be decoded
  shows nothing. A picture the platform has no decoder for, such as DNG on Android and the desktop,
  is `Failed(NotImplemented)`.
- **Lifetime.** A video's player opens when the viewer enters the composition and closes when it
  leaves or `media` changes; resizing or seeking keeps it. `Media` that isn't a file (memory, a
  stream, a library item) is copied to a temporary file, deleted when the player closes. Closing
  `media` stays the app's.
- **Which frame.** Every platform shows the frame showing at a time: the latest that starts at or
  before it, by its presentation time, for variable frame rates too.

| | Android | iOS | Desktop |
|---|---|---|---|
| Video | camera-view's `VideoView` (`MediaPlayer`, on a `TextureView`) | `AVPlayer`, in an `AVPlayerLayer` | GStreamer's `playbin`, its frames drawn by Skia |
| Frames | `MediaMetadataRetriever`, at the sample time `MediaExtractor` gives | `AVAssetImageGenerator`, with no tolerance | GStreamer's decoders, prerolled after an accurate seek |
| Pictures | `BitmapFactory`, sampled down by powers of two; HEIF from API 28 | ImageIO's thumbnails, at the size needed, DNG included | GStreamer's decoders, scaled by Skia; JPEG and PNG, and HEIF where a plugin decodes it |
| A video's rotation | From its metadata | From its track's transform | `videoflip video-direction=auto` |

The shared corpus in `camera-compose/src/playbackContract` holds two-second clips whose frames
show their own numbers as a barcode, at 30 frames a second, at a variable rate, and stored
sideways, and a picture with an Exif orientation. `PlaybackContract` plays them the same way on
each platform: on the JVM through GStreamer, on the iOS simulator, and on Android devices.


Looks
-----
`CameraSession.setLook(look)` grades the camera's frames with a `Look`, in `commonMain` (#624):

- **What a look is.** A colour matrix (Compose's 4x5 `ColorMatrix`, offsets from 0 to 255, its
  alpha row and column ignored), then a `ColorLut`, each optional, mixed with the camera's own
  colours by an `intensity` from 0 to 1. `ColorLut.parseCube(text)` reads a `.cube` file: every
  keyword of the Adobe Cube LUT Specification 1.0 and Resolve's input ranges, 1D, 3D or both, as
  camera-view's `ColorLut.fromCube` does.
- **One meaning.** The grade is camera-view's: each colour through the matrix, held to 0 to 1, then
  through the table, held again, mixed by the intensity, and baked into one 33x33x33 table read
  trilinearly. Every platform draws that table, so a look is the same colour everywhere.
- **Where it shows.** The preview, every picture and every recording, from the next frame on, so a
  capture looks as the preview did. Analysis reads the camera's own frames.
- **How long it lasts.** It stays as the session opens other cameras; `CameraSession.look` says
  which it is, and null takes it off.
- **Capability.** `CameraCapabilities.look`. Where it isn't `Supported`, the camera's own colours
  show and are captured.

| | Android | iOS | Desktop |
|---|---|---|---|
| Drawn by | camera-view's `LookFilter`, through `setFrameRenderer`, on all three backends | Core Image's `CIColorCube`, on the GPU | The CPU, across every core, once a frame |
| Preview | The drawn frames | The graded frames, over AVFoundation's preview layer | The graded frames |
| Pictures | Drawn as the preview shows them, written as JPEG | The camera's picture graded, in its own format, with its metadata | From the graded frame |
| Recordings | From the drawn frames | Each frame graded before the writer takes it | From the graded frames |
| `Unsupported` | Where the device's GL won't start | Where Core Image has no GPU: never on an iPhone or iPad | Never |

On the desktop the stream grades each frame it pulls once, into a GStreamer buffer of its own,
which the preview copies and the captures take, so a capture is the preview's frame to the byte;
the camera's own frame goes to analysis. On iOS, Core Image grades the session's video frames on
the GPU, with its colour management off so it reads the colours as they're stored, as
camera-view's shader does. While a look is set the preview shows them through an
`AVSampleBufferDisplayLayer` laid over AVFoundation's preview layer, which still maps points; a
picture is graded once the camera has made it, and a recording's frames before its writer takes
them. A simulator run without the Simulator app has no GPU, so Core Image draws nothing there;
`-Pcameraview.ios.simulator=<udid>` runs the iOS tests in a booted simulator, which has one.
`LookContract`, in `src/captureContract`, holds each
platform to the same checks through the real session: a look that makes every colour one colour,
one that takes colour out, and one that swaps red and blue, each read back from the preview, a
picture and a recording.


Overlays
--------
`CameraSession.setOverlays(overlays)` draws pictures over the camera's frames, in `commonMain`
(#624), for a watermark, a frame or a sticker that every capture keeps:

- **What an overlay is.** A `CameraOverlay`: a Compose `ImageBitmap`, the `bounds` it fills in
  fractions of the picture the viewfinder shows, from (0, 0) at its top left to (1, 1) at its
  bottom right as it's seen (upright, and mirrored where the preview is), and an `alpha` from 0
  to 1. The list is drawn bottom first, over the look, the picture read between its pixels.
- **Where it shows.** The preview, every picture and every recording, from the next frame on, at
  the same place on each, since every capture is cut to what the viewfinder shows. Analysis reads
  the camera's own frames.
- **How long it lasts.** It stays as the session opens other cameras; `CameraSession.overlays`
  says which they are, and an empty list takes them off.
- **Capability.** `CameraCapabilities.overlays`. Where it isn't `Supported`, nothing is drawn.

| | Android | iOS | Desktop |
|---|---|---|---|
| Drawn by | GL quads after the look, in the one renderer camera-view takes | Core Image, source over, on the GPU | The CPU, across every core, into the graded frame |
| Placed on | Each output, which camera-view draws as the preview shows it | The preview's frame once turned and mirrored; a picture as its orientation shows it; a recording's upright frames, within the part it keeps | The frame, within the part the viewfinder shows, mirrored as the preview is |
| `Unsupported` | Where the device's GL won't start | Where Core Image has no GPU | Never |

On Android a look and overlays share one `FrameRenderer`, as camera-view takes one at a time: the
look draws the camera's frame and the overlays go over it. `LookContract` places a magenta and
yellow picture over a grey look and a white one at half strength, and finds each in the preview,
a picture and a recording, where it was set and the same way round.


Backgrounds
-----------
`CameraSession.setBackground(background)` draws something else behind the people in the camera's
frames, in `commonMain` (#624), for a video call's backdrop that every capture keeps:

- **What a background is.** A `CameraBackground`: `color(color)`, drawn opaque; `image(image)`, a
  Compose `ImageBitmap` that covers the picture the viewfinder shows, its middle in the middle,
  the right way round even where the preview is mirrored, drawn opaque over black; or
  `look(look)`, the camera's own frame through a `Look`, such as one that blurs or greys it.
- **One meaning.** Every platform draws the same three steps, the order `CameraProvider`
  documents: the background behind the person by the segmenter's matte, read between its cells as
  a texture is, then the session's look over the whole picture, then the overlays over that. A
  frame the segmenter hasn't seen past yet is drawn as the camera saw it, so a person is never
  lost behind the background.
- **Where it shows.** The preview, every picture and every recording, from the segmenter's next
  matte on, behind the same half on each; the matte trails a quick movement by a frame or two.
  A picture's people are found in the picture itself on iOS, and with the matte nearest it
  elsewhere. Analysis reads the camera's own frames.
- **How long it lasts.** It stays as the session opens other cameras; `CameraSession.background`
  says which it is, and null takes it off. A photo mode suppresses it as it does a look.
- **Capability.** `CameraCapabilities.background`: `Unavailable(ModelMissing)` where the
  segmenter's model isn't there, `Unavailable(Combination)` in a photo mode and, on Android,
  while frame analysis runs, since camera-view's segmenter reads the same frames.

| | Android | iOS | Desktop |
|---|---|---|---|
| Segmented by | camera-view's ML Kit selfie segmenter, from its analysis frames | Vision's person segmentation, on the preview's frames turned upright | PP-HumanSeg through ONNX Runtime, on the frames as they come |
| Drawn by | camera-view's `BackgroundReplacer` in the one renderer, graded through the look's table in an offscreen canvas | Core Image's `CIBlendWithMask`, before the look's `CIColorCube` | The CPU, across every core, before the look grades the frame |
| `Unsupported` | Where the device's GL won't start | Where Core Image has no GPU, or Vision can't segment, as in the simulator | Never |

On Android the canvases are kept by size, so a preview, a recording and a picture that take
turns each keep theirs, and let go of once a size stops being drawn; a new GL context forgets
them. `LookContract` stands in a segmenter that finds a person in the left half of every frame, and
holds each platform to filling the other half with a colour, a grey look's grey and a striped
picture's stripes, meeting where the shape shown puts them, at the same place in the preview, a
picture and a recording, and to drawing only the last of many changes made faster than the frames
come.


Capability matrix
-----------------
What each platform ships for each capability, and its explicit limits. See
[qualification](qualification.md) for the hardware and emulator runs behind each platform and what
still requires physical hardware checks.

Each capability is one of:

- **Required**: part of the shared API and implemented on every target.
- **Extension**: part of the shared API, active where the platform and device support it. Where
  they don't, `CameraCapabilities` or the detector's `availability` reports `Unsupported`,
  `NotImplemented` or `Unavailable(reason)`.
- **Android only**: stays in `com.xlythe:camera-view` in Android types; the shared API leaves it
  out or offers the replacement noted.

"No" marks a platform with nothing to build an extension on (reported as `Unsupported`), or
nothing to replace an Android-only capability with.

| Capability | Kind | Android | iOS | macOS | Windows | Linux | Browser |
|---|---|---|---|---|---|---|---|
| Preview and lifecycle | Required | `CameraView` (Camera2, CameraX, legacy) | AVFoundation preview layer | GStreamer (`avfvideosrc`) | GStreamer (`mfvideosrc`, `ksvideosrc`, `dshowvideosrc`) | GStreamer (`v4l2src`, `pipewiresrc`) | `<video>` via Media Capture |
| Discovering and switching cameras | Required | Back, front, external | AVFoundation (multi-lens grouped, external) | AVFoundation via GStreamer | Media Foundation / DirectShow | V4L2 and PipeWire portal | `enumerateDevices()` + `devicechange` |
| Camera and microphone permission | Required | Runtime permissions via activity launcher | AVFoundation prompt + usage descriptions | AVFoundation prompt + usage descriptions | OS privacy settings (no in-app prompt) | Device node access or xdg-desktop-portal | Browser prompt + Permissions API |
| Picture to a file the app names | Required | JPEG, PNG, HEIF, RAW, Ultra HDR | JPEG, PNG, HEIF, RAW | JPEG, PNG | JPEG, PNG | JPEG, PNG | In-memory `Media` (JPEG, PNG) |
| Picture to the shared library | Required | `MediaStore` | Photos | Pictures folder | Pictures folder | Pictures folder | Browser download |
| Video with audio to a file | Required | MP4 (`MediaRecorder` / `MediaCodec`) | QuickTime MOV (`AVAssetWriter`) | MP4 (VideoToolbox + AudioToolbox) | MP4 (Media Foundation) | MP4 (OpenH264 / VA-API + FFmpeg AAC) | MP4 (WebCodecs) or MP4/WebM (`MediaRecorder`) |
| Burst | Required | Yes | Yes | Yes | Yes | Yes | Yes |
| Snapshot during recording | Extension | Per backend | Yes | Yes | Yes | Yes | Yes |
| Pausing a recording | Extension | Per backend | Yes | Yes | Yes | Yes | Yes |
| Frame analysis (YUV/BGRA, bounded) | Required | `CameraView` frame analysis | `AVCaptureVideoDataOutput` | GStreamer appsink | GStreamer appsink | GStreamer appsink | Video frame readback |
| Motion sensor readings with frames | Extension | Gyroscope + accelerometer | Core Motion | No | No | No | No |
| Media viewer and thumbnails | Required | `VideoView`, `MediaMetadataRetriever`, `BitmapFactory` | `AVPlayer`, `AVAssetImageGenerator`, ImageIO | GStreamer `playbin` + Skia | GStreamer `playbin` + Skia | GStreamer `playbin` + Skia | `<video>` + canvas |
| Picture editing and EXIF-preserving export | Required | `PictureEditor` (JPEG, PNG, HEIF) | Compose canvas + ImageIO (JPEG, PNG, HEIF) | Compose canvas + Skia (JPEG, PNG) | Compose canvas + Skia (JPEG, PNG) | Compose canvas + Skia (JPEG, PNG) | Canvas (JPEG, PNG) |
| Video edits and export progress | Required | media3 (`VideoEditor`) | `AVMutableComposition` + `IosSoundStretch` | GStreamer (`VideoTranscoder`) | GStreamer (`VideoTranscoder`) | GStreamer (`VideoTranscoder`) | WebCodecs + `Mp4Writer` |
| Flash and torch | Extension | Per camera | Per camera | Torch on USB UVC only; no flash | Torch via Media Foundation; no flash | Torch via V4L2; no flash | Torch where track supports it; no flash |
| Zoom and zoom presets / lens selection | Extension | Per camera | Multi-lens zoom scale + lens selection | USB UVC zoom; no lens selection | Media Foundation zoom; no lens selection | V4L2 zoom; no lens selection | Track zoom where supported; no lens selection |
| Tap to focus, metering, exposure bias and locks | Extension | Per camera | Per camera | USB UVC bias and locks; no point focus | Media Foundation bias and locks; no point focus | V4L2 bias and locks; no point focus | Track constraints where supported |
| Manual ISO, shutter, white balance, focus distance | Extension | Per camera | ISO, shutter, temperature (3000–8000 K), uncalibrated focus | USB UVC shutter, temperature, uncalibrated focus; no ISO | Media Foundation shutter, temperature, uncalibrated focus; no ISO | V4L2 shutter, temperature, uncalibrated focus; no ISO | Track constraints where supported |
| HEIF pictures | Extension | Per device | Camera HEVC codec | No | No | No | No |
| PNG pictures | Extension | Re-encoded from JPEG | Re-encoded from JPEG | Direct via libpng | Direct via libpng | Direct via libpng | Canvas PNG |
| RAW pictures (DNG) | Extension | Per camera | Camera RAW format | No | No | No | No |
| Ultra HDR pictures | Extension | Android 14+ cameras with `JPEG_R` | Not implemented | No | No | No | No |
| Photo modes (night, HDR, auto, retouch, blur) | Extension | Vendor extensions or library processing (blur needs ML Kit segmenter) | Shared burst/portrait processing (retouch/blur `Unsupported` in simulator) | Shared burst/portrait processing (retouch/blur need ONNX + models) | Shared burst/portrait processing (retouch/blur need ONNX + models) | Shared burst/portrait processing (retouch/blur need ONNX + models) | Shared burst/portrait processing (retouch/blur need `onnxruntime-web` + models) |
| Exposure brackets | Extension | Per camera | Via exposure bias | Where exposure bias is supported | Where exposure bias is supported | Where exposure bias is supported | Where exposure bias is supported |
| Panorama capture | Extension | Stitched from analysis frames | Stitched from analysis frames | Stitched from stream frames | Stitched from stream frames | Stitched from stream frames | Stitched from stream frames |
| Motion photos | Extension | Per backend | Live Photos (when supported by format) | MP4 clip alongside JPEG | MP4 clip alongside JPEG | MP4 clip alongside JPEG | MP4 clip when WebCodecs encodes |
| Video frame rates & slow motion | Extension | Per camera (slow motion unavailable with GL effects) | Per camera format | Steady & slow motion up to stream rate | Steady & slow motion up to stream rate | Steady & slow motion up to stream rate | Steady via WebCodecs; slow motion needs `MediaStreamTrackProcessor` |
| Stabilization | Extension | Per camera | Per camera format | No | No | No | No |
| Dynamic range (SDR / HDR / HLG / Dolby Vision) | Extension | Per camera | Per camera format | SDR only | SDR only | SDR only | SDR only |
| Two cameras at once (`RecordingInset`) | Extension | Per device | Multi-cam devices | Any second camera | Any second camera | Any second camera | Any second camera where browser allows two streams |
| Location tags (EXIF GPS & ISO 6709) | Extension | Device fix (with permission) or `Given` | Core Location (iOS 14+, with permission) or `Given` | `Given` only | `Given` only | `Given` only | `Given` only |
| Barcodes | Extension | ML Kit (optional on core build) | Vision | ZXing 3.5 (bundled) | ZXing 3.5 (bundled) | ZXing 3.5 (bundled) | `BarcodeDetector` (native or polyfill) |
| Text recognition | Extension | ML Kit (app adds script dependency) | Vision (on-device) | Tesseract 5 (app adds JavaCPP + tessdata) | Tesseract 5 x64 (not Windows on Arm) | Tesseract 5 (app adds JavaCPP + tessdata) | `tesseract.js` + tessdata (page supplies) |
| Documents in view | Extension | Shared document finder | Vision rectangle detection | Shared document finder | Shared document finder | Shared document finder | Shared document finder |
| Faces and hands | Extension | ML Kit faces, MediaPipe hands (API 24+, app adds asset) | Vision (`Unsupported` in simulator; hands iOS 14+) | ONNX Runtime + OpenCV zoo models | ONNX Runtime x64 + OpenCV zoo models | ONNX Runtime + OpenCV zoo models | `onnxruntime-web` + OpenCV zoo models |
| People mattes & background replacement | Extension | ML Kit selfie segmenter + GL | Vision (iOS 15+, `Unsupported` in simulator) + Core Image | ONNX Runtime + PP-HumanSeg + CPU | ONNX Runtime + PP-HumanSeg + CPU | ONNX Runtime + PP-HumanSeg + CPU | `onnxruntime-web` + PP-HumanSeg + WebGL 2 |
| AR (`runAr`: anchors, hit tests, depth) | Extension | ARCore on Camera2 (app adds ARCore; physical motion/depth verification in #744) | ARKit on real back camera, LiDAR depth (`Unsupported` in simulator; physical check in #744) | No | No | No | No |
| Streaming (`streamFrames`, `streamAudio`) | Extension | `FrameTransport` / `AudioTransport` | `FrameTransport` / `AudioTransport` | `FrameTransport` / `AudioTransport` | `FrameTransport` / `AudioTransport` | `FrameTransport` / `AudioTransport` | `FrameTransport` / `AudioTransport` |
| Looks (4x5 color matrix & `.cube` LUT) | Extension | OpenGL ES (API 21+) | Core Image (GPU) | CPU | CPU | CPU | WebGL 2 |
| Overlays drawn into captures | Extension | OpenGL ES | Core Image (GPU) | CPU | CPU | CPU | WebGL 2 |
| `AudioProcessor`, mic routing, wind/voice modes | Android only | `camera-view` | Use `streamAudio` for custom audio processing | Use `streamAudio` | Use `streamAudio` | Use `streamAudio` | Use `streamAudio` |
| Photosphere, face masks, object selection, readings/histograms | Android only | `camera-view` | Build over `analyzeFrames` / `FaceDetector` / `PersonSegmenter` | Build over `analyzeFrames` | Build over `analyzeFrames` | Build over `analyzeFrames` | Build over `analyzeFrames` |
| `FrameRenderer` and `CameraTextureProvider` | Android only | OpenGL ES | Looks, overlays and backgrounds | Looks, overlays and backgrounds | Looks, overlays and backgrounds | Looks, overlays and backgrounds | Looks, overlays and backgrounds |
| Hardware keys and volume-key shutter (`KeyEvent`) | Android only | Yes | App's own key handler calls `takePicture` | App's own key handler | App's own key handler | App's own key handler | App's own key handler |
| Actions beside suggestions, barcodes and text (`Menu`) | Android only | Yes | App's own buttons | App's own buttons | App's own buttons | App's own buttons | App's own buttons |
| `onView` access to the hosted view | Android only | Yes | No | No | No | No | No |
