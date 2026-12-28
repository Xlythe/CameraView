Releasing CameraView
====================

How CameraView's artifacts are versioned, checked, published and kept compatible, and what an app
needs beside them on each platform. The README covers using the library.

- [What a release publishes](#what-a-release-publishes)
- [Versioning](#versioning)
- [API stability](#api-stability)
- [Checking a release](#checking-a-release)
- [Publishing](#publishing)
- [After a release](#after-a-release)
- [Migration](#migration)
- [Optional dependencies](#optional-dependencies)
- [Per-platform limits](#per-platform-limits)


What a release publishes
------------------------
Every artifact, in group `com.xlythe`, at one version:

| Artifact | What it is | Built on |
|---|---|---|
| `camera-view` | The Android library: views, Compose for Android, every backend (AAR) | Any host |
| `camera-view-jxl` | The JPEG XL add-on, with libjxl built by the NDK (AAR) | Any host with the NDK, with `-Pcameraview.jxl=true` |
| `camera-compose` | The Compose Multiplatform API: Gradle module metadata that sends each platform to the artifact below, and the common sources | macOS |
| `camera-compose-android` | Its Android target (AAR), on the `camera-view` of the same version | macOS |
| `camera-compose-desktop` | Its desktop JVM target, for macOS, Windows and Linux (jar) | macOS |
| `camera-compose-iosarm64`, `camera-compose-iossimulatorarm64` | Its iOS device and Apple-silicon simulator targets (klibs) | macOS |
| `camera-compose-wasm-js` | Its Kotlin/Wasm browser target | macOS |

Each comes with its POM, a sources jar, a javadoc jar, the MD5, SHA-1, SHA-256 and SHA-512 of each
file, and a signature of each. The POMs carry the name, description, URL, licence, developer, source
control and issue tracker Maven Central asks for.

**Licence notices.** `camera-view-jxl` carries libjxl's and its submodules' licences under
`META-INF/camera-view-jxl`, beside a NOTICE that says what each covers. `camera-compose` bundles no
third-party code or natives; its [NOTICE](../camera-compose/NOTICE), under
`META-INF/camera-compose` in the desktop jar and the Android AAR, names the libraries each artifact
brings, their licences, and the runtimes an app provides itself, such as GStreamer. The iOS klibs
have no place for one and link only Apple's frameworks and the Kotlin/Native builds of the shared
libraries. An app shows these in its open source licences screen.


Versioning
----------
Semantic versioning, from the public API:

- **Major:** a public declaration removed or changed in a way an app built against the last release
  would see. CameraView deprecates instead, so this is rare.
- **Minor:** new public API on any artifact or platform.
- **Patch:** fixes alone, with every API dump unchanged.

To choose, diff the dumps against the last release's tag:
`git diff <last tag> -- camera-view/api camera-compose/api`. A new line in any of them is new API.
`camera-compose` is versioned with `camera-view`, whatever changed in which, since its Android
target depends on that exact `camera-view`. The first shared release is 3.3.0.


API stability
-------------
Public API is released API. A declaration is never removed or changed: it is deprecated, beside
its replacement, and Compose gets a deprecated overload. Three checks hold this, in CI's verify
and multiplatform jobs:

| Check | Holds | To |
|---|---|---|
| `:camera-view:apiCheck` | `camera-view`'s binary API | The dump committed in `camera-view/api`, which a change to the API rewrites with `apiDump`, so review sees it |
| `:camera-view:releasedApiCheck` | The same API | The classes of the release on Maven Central that `bintray.releasedVersion` names: every public class and member must still be there, no more final or abstract, with its supertypes. Additions pass |
| `:compat-fixture:compileReleaseKotlin` | What a Kotlin caller of the Android Compose API sees but the binary API doesn't: parameter names, defaults, lambda and generic types, overloads | Calls of each declaration as an app writes them |
| `:camera-compose:apiCheck` | `camera-compose`'s API on each target | `camera-compose/api`: the Android and desktop classes and the iOS klib ABI |

From `camera-compose`'s first release, `bintray.composeReleasedVersion` names it, and
`:camera-compose:releasedApiCheck` holds its Android target to that release as `camera-view`'s is
held. The shared API names only Kotlin, Compose, kotlinx.coroutines and the library's own types, so
its desktop and iOS targets change only with its common API, which the dumps show.


Checking a release
------------------
Before publishing, stage the release in a folder and build an app against it on each platform, from
a copy of `consumer-fixture` outside the checkout. Nothing here is signed or uploaded, and nothing
reads `local.properties`. On a Mac, at the commit to release:

```sh
# 1. Publish every artifact, unsigned, into a repository folder, with checksums and metadata.
gradle --init-script consumer-fixture/publish-locally.gradle -Pcameraview.localVersion=$VERSION \
    -Pcameraview.localRepo=$STAGING :camera-view:publishAllPublicationsToLocalRepository \
    :camera-compose:publishAllPublicationsToLocalRepository :camera-view:releasedApiCheck

# 2. In a copy of consumer-fixture somewhere else: the checksums, POMs, platforms and notices,
#    then an Android app, a desktop app (whose test opens a session and saves the screen) and the
#    iOS framework, each resolving the release from that folder alone.
cp -R consumer-fixture $CONSUMER && cd $CONSUMER
gradle -Pcameraview.version=$VERSION -Pcameraview.repo=$STAGING checkRepository \
    :android:assembleDebug :desktop:test :ios:linkDebugFrameworkIosArm64

# 3. The iOS app, through the build phase an app's Xcode project uses. ARCHS=arm64, since a
#    generic simulator build also asks for x86_64, which the library doesn't build.
xcodebuild -project ios/xcode/ConsumerApp.xcodeproj -scheme ConsumerApp \
    -destination 'generic/platform=iOS Simulator' ARCHS=arm64 CAMERAVIEW_VERSION=$VERSION \
    CAMERAVIEW_REPO=$STAGING GRADLE=$(command -v gradle) build
```

`checkRepository` fails on a file whose checksums are missing or don't match, a POM without what
Maven Central asks for, a platform the module metadata names whose artifact or files are missing,
an artifact without a sources jar, a desktop jar or AAR without the NOTICE, or a dependency the
NOTICE doesn't name. CI's multiplatform job runs the
same steps on Linux for Android and the desktop on each change, with the iOS klibs cross-compiled.

The release is ready when CI is green on the commit and these three pass on a Mac.


Publishing
----------
The upload to Maven Central is the owner's step. It needs the owner's `local.properties`, with the
signing keys and the Central Portal token, which no build copies anywhere.

Only macOS builds the iOS artifacts, while every host writes the module metadata that names them,
so `camera-compose` is released only from a Mac. A release takes two runs, through the
[nmcp](https://github.com/GradleUp/nmcp) plugin, which signs, checksums, uploads and publishes:

```sh
# On any host: camera-view, and camera-view-jxl where it builds. Off macOS, camera-compose is
# skipped with a warning that says so.
gradle publish
# On a Mac, at the same commit: camera-compose for every target.
gradle :camera-compose:publish
```

Then tag the commit and make the GitHub release.


After a release
---------------
- Once Maven Central serves the release, set both `bintray.releasedVersion` and
  `bintray.composeReleasedVersion` in `gradle.properties` to that version. Run both
  `:camera-view:releasedApiCheck` and `:camera-compose:releasedApiCheck` against it.
- Raise `bintray.libraryVersion` and the README's version when the next release's scope is known.
- Downstream apps move to the release in one change each, naming the version.


Migration
---------
**Apps on `camera-view`:** nothing changes. `camera-compose` is a separate artifact and nothing in
`camera-view` depends on it, so an app that doesn't add it resolves what it did before. Deprecated
declarations keep working; the deprecation says what replaces each.

**From Android Compose to the shared API:** `com.xlythe.compose.camera` in `camera-view` stays
Android's. To share a camera screen, add `com.xlythe:camera-compose` to `commonMain` and call
`com.xlythe.camera.compose` from it: a `CameraSession`, its `Viewfinder`, and the shared types for
files, pictures and recordings in place of `File`, `Uri`, `Bitmap` and the library's views. The
[multiplatform guide](compose-multiplatform.md) lists what each Android declaration maps to and
which stay Android-only.

**Toolchain:** an app's Kotlin must be at least 2.2.10, the version the library compiles with. Its
Compose Multiplatform must be 1.10.x on iOS, whose klibs are tied to a Compose release; on Android
and the desktop, a newer Compose resolves over it.


Optional dependencies
---------------------
What an app adds for a feature; without it, that feature reports itself unavailable and nothing
else changes. The [multiplatform guide](compose-multiplatform.md) and the README give the details.

| Platform | Dependency | For |
|---|---|---|
| Android | `com.google.mlkit:face-detection` | Faces |
| Android | `com.google.mediapipe:tasks-vision` and the app's `gesture_recognizer.task` | Hands |
| Android | `com.google.mlkit:text-recognition` and its other scripts | Text |
| Android | ML Kit subject segmentation and entity extraction, ARCore | The `camera-view` features that name them |
| Desktop | A GStreamer 1.24 or newer runtime, which the app bundles or the OS provides | Every camera, recording and playback |
| Desktop | `com.microsoft.onnxruntime:onnxruntime:1.32.0` and the portrait models | Faces, hands and people |
| Desktop | `org.bytedeco:tesseract:5.5.3-1.5.14` with its natives for each OS, and language data | Text |
| iOS | None: AVFoundation, Vision, Core Image, ARKit and Photos are the system's | |
| Browser | `barcode-detector` polyfill (where the browser has no `BarcodeDetector`) | Barcodes |
| Browser | `onnxruntime-web` (`globalThis.ort`) and OpenCV zoo models (`globalThis['com.xlythe.camera.models']`) | Faces, hands, people, background replacement, face retouch and background blur |
| Browser | `tesseract.js` (`globalThis.Tesseract`) and `tessdata_fast` language data | Text |


Per-platform limits
-------------------
| Platform | Supported | Not supported |
|---|---|---|
| Android | API 24 and up in an app (CameraX's floor; `camera-compose`'s own code runs from 21) | |
| iOS | Devices on arm64; the simulator on Apple silicon | The x86_64 simulator, which Compose Multiplatform 1.10 doesn't build |
| Desktop | macOS, Windows and Linux on a JDK 17 or newer, through GStreamer | Text on Windows on Arm, which Tesseract isn't built for |
| Browser | Kotlin/Wasm in a secure context with camera permission | |

What each capability does on each platform is in the multiplatform guide's
[capability matrix](compose-multiplatform.md#capability-matrix). Where a platform or device can't
do something, the API says so at run time (`Unsupported`, `NotImplemented` or `Unavailable`)
rather than failing to compile.
