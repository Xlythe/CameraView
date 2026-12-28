Qualifying a platform
=====================

The qualification suite runs the multiplatform session on a real machine and writes one JSON
report: what each check measured, against which budget, what it skipped and why, and what only a
real camera can still show. Its checks are in `camera-compose/src/qualification/kotlin`, shared by
every platform; each platform has a thin runner. This file lists the checks, how to run them, the
machines they have run on and the budgets those runs set.

- [The checks](#the-checks)
- [Running it](#running-it)
- [AR hardware checks](#ar-hardware-checks)
- [The matrix](#the-matrix)
- [Budgets](#budgets)
- [Findings](#findings)


The checks
----------
| Check | What it does | Budget (worst case) |
|---|---|---|
| discovery | Waits for cameras; each has a lens and its own ID, and a frame rate on every format it lists | |
| absent-camera | Opens an ID no platform names: NotFound with the permission, PermissionDenied without, never a hang | 1000 ms |
| open-close | 20 opens and closes (`cycles=N` for more): open, first-frame and close latency, which together are startup | open 1000, first frame 1500, close 250 ms |
| switching | Moves to the next camera 6 times | 1000 ms; first frame 1500 ms |
| interruption | Interrupts the camera as the platform does, 3 times, and waits for it to come back | resume 1000 ms; first frame 1500 ms |
| frame-rate | Counts preview frames for 5 s after 2 s of warm-up: frame loss | 80% of the frames the camera made, where its timestamps show them; else 80% of the format's rate, up to 30 |
| resources | CPU and memory while previewing, and memory growth per open and close | 1 core, 192 MB, 2 MB a cycle |
| recording-analysis | Records while a slow analyzer reads the frames and is cancelled, 3 times | 80% of the preview's frames shown; 2 MB a round |
| capture | 5 pictures, flash off, each timed from the call until its file is written | 2000 ms |
| sustained-recording | One 60 s recording (`sustained=S` for longer), with sound where the microphone is allowed. Checks the file's length against the time it ran, its frame rate over the whole length, and the process's memory before and after | drift 350 ms; 80% of the format's rate, up to 30; 48 MB |
| av-sync | Where the sustained recording's sound and video tracks start and end on the file's timeline, after their edit lists | start 100 ms, end 130 ms apart |
| thermals | The device's thermal state before and after the sustained recording, where the platform reports one | Reported, not budgeted |

**What av-sync shows.** It compares the tracks as the file presents them, and says which one starts
first. Sound that starts late is missing from the recording's first moments; video that starts late
opens the recording on sound alone. Sound offset within the tracks needs a clap and a flash
recorded together, which this suite doesn't stage.

**The report.** A check that passes on a test pattern still names what a real camera must show
(`needsRealCamera`). A check a platform can't run is skipped with the reason.


Running it
----------
| Platform | Runner | Command |
|---|---|---|
| Android | `QualificationDeviceTest` | `adb shell am instrument -w -e qualify true -e backend CAMERA2\|CAMERA_X\|LEGACY [-e cycles N] [-e sustained S] -e class com.xlythe.camera.compose.QualificationDeviceTest com.xlythe.camera.compose.test/androidx.test.runner.AndroidJUnitRunner`, with the test APK from `:camera-compose:assembleAndroidDeviceTest` installed and the camera and microphone granted. The report is the test package's `files/qualification/report.json` |
| iOS | `QualificationIosTest` | `:camera-compose:iosSimulatorArm64Test --tests '*QualificationIosTest*'`; it always runs, and prints the report in the test output |
| Desktop | `QualificationDesktopTest` | `:camera-compose:desktopTest --tests '*QualificationDesktopTest*' -Pcameraview.desktop.qualify=camera\|test-pattern [-Pcameraview.desktop.qualify.cycles=N] [-Pcameraview.desktop.qualify.sustained=S]`, with `-Pcameraview.gstreamer.root` where GStreamer isn't where apps look. The report goes to `camera-compose/build/reports/qualification` |

The reports hold numbers only: no picture or sound of what the camera saw leaves the device.


AR hardware checks
------------------
Use a lit, textured scene that has a tabletop or a floor in view. A device lying on its
back may receive frames throughout a run without ever tracking. Record the device, OS,
backend, tracking states and whether normal capture becomes available again.

**iOS.** Launch the multiplatform sample from Xcode on a real phone with the Run argument
`-verifyAR`. Leave `-testCameras` off. Grant camera access and pan slowly to initialize
ARKit. The check tries to place one anchor at the center of the image. Once the yellow
ring appears, move at least 5 cm sideways, keeping the surface in view. Confirm the ring
stays on the same feature, including across a slow turn. The check runs for 45 seconds.
Copy the final counts from the screen or the `CameraView AR` console lines. It saves no
images. Run again with a normal launch to check capture.

* Travel measures the greatest displacement from the camera pose when the anchor first
  appeared. Drift measures the greatest change in the anchor's world position from its
  first observation. Both are in millimeters. Inspect the ring as well, since a platform
  can keep an anchor pose fixed even when tracking the camera incorrectly.
* A run needs movement and at least 30 observations of the projected anchor. On a device
  advertising depth, check both frame counts and valid depth samples at the anchor.
  On other devices record depth as unsupported. An interruption, a dark scene or a
  stationary device leaves the motion check incomplete.

**Android.** Install the APK from `:camera-compose:assembleAndroidDeviceTest` on an
ARCore-capable device with Google Play Services for AR installed. Grant the test package
camera access. For the stationary drift check, run the following with the camera facing
the scene. Repeat with `CAMERA_X` and `LEGACY`.

```sh
adb shell am instrument -w -e backend CAMERA2 \
  -e class com.xlythe.camera.compose.ArDeviceTest \
  com.xlythe.camera.compose.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s ArDeviceTest:I
```

The test checks camera handover and restoration, hit testing and anchor stability.
For the stationary check, pan gently to initialize tracking, then hold still for five
seconds when the yellow ring appears. For the moving check, repeat the same command with
`-e moving true` before the runner name. When the ring appears, move 5–10 cm sideways,
keeping the feature in view for 20 seconds. Check visually that the ring stays on it
through a slight turn. The log records camera travel, anchor drift and in-frame
projections. Both runs require 30 projected observations and a valid sample at the
projected anchor when depth is advertised. Only the stationary run expects the anchor
to stay near its initial screen coordinates. Capture the numbers and the visual result
separately. A skipped test or a missing ring is not a pass.

The matrix
----------
Runs of 2026-12-16, 2026-12-17 and 2026-12-28 (3.4.0 pre-release check at `ed34e2ac0`). Each holds
the suite's default configuration: 20 open and close cycles, 6 switches, 3 interruptions, 5 pictures
and a 60 s recording.

| Platform | Machine | OS | Driver, backend, source | Result | Skips, and why |
|---|---|---|---|---|---|
| Android | Galaxy S25 Ultra (SM-S938U1) | Android 17, API 37 | camera-view CAMERA2 (448 lux, 2026-12-28) | Passed, 12 of 12 (30.19 fps preview, 30.01 fps recording, 2.5 ms A/V start skew) | None |
| Android | Galaxy S25 Ultra (SM-S938U1) | Android 17, API 37 | camera-view CAMERA_X | Passed, 12 of 12 on 2026-12-17 ([#822](https://github.com/Xlythe/CameraView/issues/822) fixed); on 2026-12-28 (433–440 lux) 11 of 12 passed, `recording-analysis` PSS delta 7.0–11.4 MB/round over 3 rounds | None |
| Android | Galaxy Tab (SM-X930) | Android 17, API 37 | camera-view CAMERA_X (745 lux, 2026-12-28) | Passed, 12 of 12 (-19.2 MB/round analysis PSS, 29.86 fps recording, 23.1 ms A/V start skew) | None |
| Android | Galaxy S25 Ultra (SM-S938U1) | Android 17, API 37 | camera-view LEGACY (362 lux, 2026-12-28) | Passed, 12 of 12 (30.19 fps preview, 30.00 fps recording, 8.1 ms A/V start skew) | None |
| Android | Galaxy S25 Ultra (SM-S938U1) | Android 17, API 37 | ARCore (`ArDeviceTest -e moving true`, CAMERA2, 2026-12-28) | Passed: tracked in 4.3 s, 601 frames (30 fps), 495 in-frame anchor projections over 100 mm travel (43 mm point-hit drift, visually locked), 601 depth frames (160x90, 495/495 valid samples, 1.24 m depth vs 1.05 m hit), camera restored; `ON_STOP -> ON_START` AR recovery passed on CAMERA2, CAMERA_X and LEGACY (and Galaxy Tab SM-X930 CAMERA2) | None |
| Android | Emulator, `sdk_gphone64_arm64` on an Apple-silicon Mac | API 37, emulated cameras, headless | CAMERA2, CAMERA_X, LEGACY | Functional only (see below) | None |
| iOS | iPhone 14 Pro (iPhone15,2) | iOS 27.0.1 | ARKit + LiDAR (`-verifyAR`, 2026-12-28) | Passed: 2,639 frames (~60 fps), 2,566 anchored projections over 347 mm travel (0 mm drift, visually locked to wall), 2,629 LiDAR depth frames (2,244 valid samples at anchor), camera restored | None |
| iOS | Simulator (iPhone, iOS 27.1) on an Apple-silicon Mac | iOS 27.1 | AVFoundation, no camera (2026-12-28) | Passed: discovery, absent-camera; full simulator unit/AR suite passed (`ArSessionTest` 11/11, `IosArTest` 13/13) | Every camera check: the simulator lists no camera |
| macOS | Mac mini, Apple silicon, 18 cores | macOS 27.0, JDK 21, GStreamer 1.28.9 | GStreamer test pattern, 1280x720 at 30 fps (2026-12-28) | Passed, 9 of 9 runnable (29.94 fps preview, 30.00 fps 60 s recording, 23.25 ms drift) | interruption: a test pattern can't be taken by another app. av-sync: the test pattern records no sound. thermals: the desktop reports no thermal state |
| Linux | VM, x86_64, 20 cores | Ubuntu, kernel 7.0, JDK 21, GStreamer 1.24.2 | GStreamer test pattern, 1280x720 at 30 fps | Passed except recording-analysis and sustained-recording: `Unsupported`, the host's GStreamer has no H.264 encoder (neither `x264enc` nor `openh264enc`) | interruption, av-sync, thermals as macOS. V4L2: in the nested VM below |
| Linux | Nested VM (QEMU with KVM), x86_64, 8 cores | Ubuntu 24.04, kernel 6.8, JDK 21, GStreamer 1.24.2, v4l2loopback 0.12.7 | Two v4l2loopback devices fed by GStreamer, 640x480 at 30 fps | `V4l2LoopbackCamerasTest` passed 17 of 17: both listed with their format, 30 frames in 768–830 ms, and a device with every opener taken refused with `InUse` (the kernel's EBUSY) | A USB camera and V4L2 controls: with two openers allowed, the controls' own open has none left |
| Windows | | | | Not run | The Windows build host has no GStreamer runtime, and installing one is a system change |

**Needs real hardware, still to run:**
- An iPhone, for full non-AR qualification suite checks on iOS (physical ARKit + LiDAR passed on iPhone 14 Pro above). The simulator lists no camera, and the runner can't
  open one from the test's main thread on a device: it has to run in an app.
- A webcam on macOS, Windows and Linux, for interruption, sound and a sensor's frame rate.

**The emulator.** It completes every flow on every backend: opens, switches, interruptions,
pictures, a 60 s recording with sound, and thermals. It isn't held to the budgets. Its rendering
and software encoder on this host show 37–49% of the preview's frames and record 7–9 fps, at more
than a core. Its microphone writes far more sound than the time recorded, 10–19 s past the video's
end. Those are the emulator's, not the library's.


Budgets
-------
Each budget for the new checks is about twice the worst of the passing runs above, so a slower
device has room and a regression doesn't. The earlier checks' budgets are unchanged, and every run
here kept to them except the emulator.

| Budget | Worst measured | Where | Set to |
|---|---|---|---|
| Picture | 1039 ms | S25, LEGACY | 2000 ms |
| Recording length drift | 164 ms | S25, CAMERA2 | 350 ms |
| Recorded frame rate | 29.66 fps of 30 | S25, CAMERA_X | 80% of 30 |
| Memory over the recording | 21 MB | S25, LEGACY | 48 MB |
| Sound and video start apart | 10.4 ms where passing | S25, LEGACY | 100 ms: kept under the lead a viewer notices, not doubled |
| Sound and video end apart | 64 ms | S25, CAMERA2 | 130 ms |

Measured on the S25:

| Backend | Open, worst | First frame, worst | Picture, median / worst | Drift | Recorded fps | Memory | Thermal headroom before / after |
|---|---|---|---|---|---|---|---|
| CAMERA2 | 421 ms | 693 ms | 541 / 599 ms | 164 ms | 29.91 | 4.7 MB | 0.46 / 0.49 |
| CAMERA_X | 105 ms | 468 ms | 536 / 982 ms | 94 ms | 29.66 | 10.1 MB | 0.52 / 0.53 |
| LEGACY | 414 ms | 561 ms | 604 / 1039 ms | 86 ms | 29.88 | 21.1 MB | 0.55 / 0.56 |

The thermal status stayed `none` on every S25 run.


Findings
--------
- [#822](https://github.com/Xlythe/CameraView/issues/822), fixed: through CameraX, a recording drawn
  into the library's own recorder opened on about half a second of sound alone. The recorder
  started with the bind that brings the camera's frames to it; it now starts when the first frame
  arrives. On the S25 the video now starts within 1 ms of the sound (CAMERA2 5.2 ms, LEGACY
  13.7 ms), and a recording through CameraX's Recorder starts within 10.1 ms.
- The Linux test host can't record: its GStreamer has no H.264 encoder. That is the host's
  configuration; CI's runners install one.
- Physical AR hardware verification ([#744](https://github.com/Xlythe/CameraView/issues/744)), fixed:
  on Android, `FrameRenderThread.releaseGl()` now makes EGL current and `ArCoreSession.onReleaseCameraTexture()`
  detaches ARCore's shared `SurfaceTexture` from the outgoing EGL context so `ON_STOP -> ON_START`
  recovers cleanly without `invalid current EGLContext`; on iOS, `ArKitWorld` polls `ARSession.currentFrame`
  on a 60 Hz GCD timer inside `autoreleasepool` with periodic async `GC.schedule()` instead of a weak
  `ARSession.delegate` (eliminating a Kotlin/Native GC + ObjC SideTable + Metal shader deadlock and
  ARKit buffer pool starvation), `IosAr.depthOf()` avoids per-pixel `Float` boxing, `EffectsPreview`
  adds single-frame backpressure on `main.async`, and `AvfCaptureControl` pre-attaches
  `AVCaptureVideoPreviewLayer` during `configure()` to eliminate a 9 s lock stall when entering AR
  before `UIKitView` composes.
