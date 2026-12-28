Camera View
====================

CameraView provides a simple wrapper around the Android camera APIs, with backwards compatibility
to API 21, or to API 14 with the core build described below. Rather than directly manipulating the
camera, here you have an Android View that can be placed within your app. This View displays a
preview and has the methods takePicture(), startRecording() and stopRecording(). For simple use
cases, CameraFragment exists as well. If you inflate a CameraFragment with Views that have the
correct ids (eg. @id/capture), CameraFragment will bind to them to control the CameraView. If your
app is written in Compose, Camera is the same thing as a Composable.

Beyond the camera itself, the library can show, edit, tag, stream and caption what the camera
takes. Each section below says what a feature is for, then shows how to use it.

Version 3.0 adds Compose camera controls, frame analysis and effects, and picture and video
editing. The picture editor can convert formats and adjust quality. The video editor supports
trimming, scaling, rotation and audio edits. See the
[3.0.0 release notes](https://github.com/Xlythe/CameraView/releases/tag/3.0.0).

Version 3.1 adds AR, manual controls, pro audio, suggestions for what's in frame, and CameraX's
device workarounds in the Camera2 backend. Nothing from 3.0 is removed. See the
[3.1.0 release notes](https://github.com/Xlythe/CameraView/releases/tag/3.1.0), and the
[3.1.1](https://github.com/Xlythe/CameraView/releases/tag/3.1.1) and
[3.1.2](https://github.com/Xlythe/CameraView/releases/tag/3.1.2) release notes for its fixes.

Version 3.2 lets an app hear when media starts and stops playing, from `MediaListener` or
Compose's `Media`. See the
[3.2.0 release notes](https://github.com/Xlythe/CameraView/releases/tag/3.2.0).

Version 3.3 adds [Compose Multiplatform](docs/compose-multiplatform.md) across Android, iOS,
desktop and the browser. See the
[3.3.0 release notes](https://github.com/Xlythe/CameraView/releases/tag/3.3.0).

Version 3.4 adds shared AR sessions (`runAr` with anchors, hit tests and depth on Android ARCore
and iOS ARKit), full browser capture, video export and detectors (barcodes, text, faces, hands
and person segmentation), and recording/export fixes across platforms. Use
`implementation("com.xlythe:camera-compose:3.4.1")` in `commonMain` to share a camera screen;
Android apps can keep using `camera-view`. See the
[3.4.0](https://github.com/Xlythe/CameraView/releases/tag/3.4.0) and
[3.4.1](https://github.com/Xlythe/CameraView/releases/tag/3.4.1) release notes and
[platform requirements](docs/releasing.md#optional-dependencies).

- [Getting started](#getting-started)
- [Compose](#compose)
- [Taking pictures](#taking-pictures)
- [Recording video](#recording-video)
- [Controlling the camera](#controlling-the-camera)
- [The preview and overlays](#the-preview-and-overlays)
- [Detection](#detection)
- [Viewing pictures and videos](#viewing-pictures-and-videos)
- [Editing and export](#editing-and-export)
- [Captions](#captions)
- [Metadata](#metadata)
- [Streaming](#streaming)


Getting started
-----------------
Add the dependency, declare the permissions, and put a CameraView, or a CameraFragment, in your
layout. That's all it takes to show a preview and take a picture.

### Where to Download
```groovy
dependencies {
  implementation 'com.xlythe:camera-view:3.4.1'
}
```

A few features use a library only if you add it, and report that they're unsupported without it:
- **Object selection beyond people, and the palm timer:** `com.google.mediapipe:tasks-vision`, with
  Google's `interactive_segmentation.task` or `gesture_recognizer.task` model in your assets. The
  interactive segmentation model is the bundle with an encoder and a decoder inside; a single
  `.tflite` such as `magic_touch.tflite` doesn't work, renamed or not.
- **Every subject in a picture, not only people:**
  `com.google.android.gms:play-services-mlkit-subject-segmentation`, with this in your manifest's
  `<application>` so Google Play services downloads its model as the app installs:
  `<meta-data android:name="com.google.mlkit.vision.DEPENDENCIES" android:value="subject_segment"/>`.
- **The smile shutter:** `com.google.mlkit:face-detection`.
- **JPEG XL:** the `com.xlythe:camera-view-jxl` add-on, described under [JPEG XL](#jpeg-xl).
- **HLS and DASH feeds through media3:** `androidx.media3:media3-exoplayer-hls` and
  `androidx.media3:media3-exoplayer-dash`. Without them, feeds play on the platform's player,
  which plays HLS but not DASH.

If your minSdk is below 24, build the library from source with `-Pcameraview.core=true`. That build
runs from API 14, without a few parts: barcode scanning needs API 21 and
`com.google.mlkit:barcode-scanning` in your own dependencies, background replacement API 21 and
`com.google.mlkit:segmentation-selfie`, frame analysis and frame renderers API 21, streaming API 18
and recording API 16. Without them, `enterBarcodeScanner`, `enterBackgroundReplacement`,
`startFrameAnalysis` and `isFrameEffectSupported` return false and `startRecording` reports
`UnsupportedFeature`. Background blur, as a photo mode, needs API 21 and
`com.google.mlkit:segmentation-selfie` too.

### Permissions
The following permissions are required in your AndroidManfiest.xml
```xml
<uses-permission android:name="android.permission.CAMERA" />
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<!-- Below API 29, takePicture(), startBurst(), startRecording() and startPanorama() need this to file captures in the gallery -->
<uses-permission android:name="android.permission.WRITE_EXTERNAL_STORAGE" android:maxSdkVersion="28" />

<!-- Optional camera permissions -->
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.VIBRATE" />
<uses-permission android:name="android.permission.HIGH_SAMPLING_RATE_SENSORS" />
<uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
<uses-permission android:name="android.permission.READ_MEDIA_VIDEO"/>
```

While the app holds a location permission, every picture and video is tagged with where it was
taken. An app that holds one for something else turns that off with
`setLocationTaggingEnabled(false)` or `camera:locationTaggingEnabled="false"`, and CameraFragment
then leaves location out of its prompt.

### CameraView
CameraView is a View that simplifies the Android Camera APIs. Like any other Android View, it can
be inflated within an xml layout resource and obtained in an Activity/Fragment via
findViewById(int). Because the Camera is a limited resource, and consumes a high amount of power,
CameraView must be opened/closed. Typically, it's recommended to call CameraView.open() in your
application's onStart() lifecycle, and CameraView.close() in it's onStop() event. If you're using
CameraFragment, then this will happen for free.

CameraView includes the optional attributes quality [max, high, medium, low],
flash [auto, on, off], lensFacing [back, front, external], maxVideoDuration [milliseconds],
maxVideoSize [bytes], confirmImages [boolean], confirmVideos [boolean],
pinchToZoomEnabled [boolean], matchPreviewAspectRatio [boolean], shutterSoundEnabled [boolean],
shutterSound [raw resource], dynamicRange [sdr, hdr, log], photoMode [none, backgroundBlur, hdr, night, faceRetouch, auto],
stabilizationEnabled [boolean], exposureCompensation [integer], torchEnabled [boolean],
lowLightBoostEnabled [boolean] and motionPhotoEnabled [boolean].
```xml
<com.xlythe.view.camera.CameraView
    xmlns:camera="http://schemas.android.com/apk/res-auto"
    android:id="@id/camera"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    camera:quality="high"
    camera:lensFacing="back"
    camera:maxVideoDuration="10000"
    camera:maxVideoSize="10000000" />
```

Each attribute has a matching setter. The last eight describe things not every camera can do, so
each also has a companion that reports whether the camera now open supports it, for example
isDynamicRangeSupported(DynamicRange) or isLowLightBoostSupported(). Ask before relying on one; an
unsupported request is logged and dropped rather than applied.

CameraView's methods are rather straight forward, and the sections below go through them. Again,
if you're using CameraFragment, it will handle binding the Views to the appropriate methods on
CameraView. Call them from the main thread, as you would any View's.

### CameraFragment
CameraFragment allows for simple use cases of CameraView without requiring much more logic than a
layout xml file. Extend CameraFragment and override the required methods. Every picture and video
it takes is filed in the gallery, and you'll be notified where via onImageSaved(Uri) and
onVideoSaved(Uri). Its prompt asks for the camera and the microphone together, and the camera
shows with the camera permission alone. Without the microphone, a hold on the capture button asks
for it again, and the hold after it's allowed records. Once Android stops showing that dialog
(after the second refusal), a hold takes a picture instead, as holding a shutter key does without
the microphone.

To keep captures in your app's own files instead, put a CameraView subclass in the layout whose
takePicture() and startRecording() pass a file of yours. The tap, the hold and a held shutter key
all go through them, and you're told at onImageCaptured(File) and onVideoCaptured(File).
```java
public class MainFragment extends CameraFragment {

    @Override
    public View onCreateView(LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        return View.inflate(getContext(), ..., container);
    }

    @Override
    public void onImageSaved(Uri uri) {
        ...
    }

    @Override
    public void onVideoSaved(Uri uri) {
        ...
    }
}
```

Your layout MUST contain @id/layout_camera [Any], @id/layout_permissions [Any],
@id/camera [CameraView], and @id/request_permissions [Any].
```xml
<FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:camera="http://schemas.android.com/apk/res-auto"
    android:orientation="vertical"
    android:layout_width="match_parent"
    android:layout_height="match_parent">

    <FrameLayout
        android:id="@id/layout_permissions"
        android:layout_width="match_parent"
        android:layout_height="match_parent">

        <Button
            android:id="@id/request_permissions"
            android:text="Request Permissions"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:layout_gravity="center" />

    </FrameLayout>

    <LinearLayout
        android:id="@id/layout_camera"
        android:layout_width="match_parent"
        android:layout_height="match_parent"
        android:orientation="vertical">

        <com.xlythe.view.camera.CameraView
            android:id="@id/camera"
            android:layout_width="match_parent"
            android:layout_height="0dp"
            android:layout_weight="1" />

        <Button
            android:id="@id/capture"
            android:text="Capture"
            android:layout_width="match_parent"
            android:layout_height="58dp" />

        <Button
            android:id="@id/confirm"
            android:text="Confirm"
            android:layout_width="match_parent"
            android:layout_height="58dp" />

    </LinearLayout>

</FrameLayout>
```
Optionally, you may also include @id/capture [Any] inside @id/layout_camera, @id/duration
[TextView], @id/progress [ProgressBar], @id/toggle [CompoundButton], id/confirm [Any], and
@id/cancel [Any]


Compose
-----------------
Camera is a Composable that simplifies the Android Camera APIs. It does everything CameraView
does, and the sections after this one show the Compose way beside the View way wherever the two
differ.

### Camera
Camera takes its settings and its controller hoisted. The settings are state you read and change,
and they are saved, so they survive a rotation and process death. The controller takes pictures and
recordings, and says what the camera can do.
```kotlin
val settings = rememberCameraSettings {
    quality = Quality.HIGH
    lensFacing = LensFacing.BACK
    maxVideoDuration = 10000
    maxVideoSize = 10000000
}
val cameraController = rememberCameraController()
Camera(settings = settings, controller = cameraController, modifier = Modifier)
```

CameraSettings holds quality [max, high, medium, low], flash [auto, on, off], lensFacing
[back, front, external], maxVideoDuration [milliseconds], maxVideoSize [bytes], pinchToZoom [boolean],
gestures [swipeVertical, doubleTap, see Gestures below], imageConfirmationEnabled [boolean],
videoConfirmationEnabled [boolean], matchPreviewAspectRatioEnabled [boolean], aspectRatio [auto,
view, ratio4_3, ratio16_9], zoomRatio
[minZoomRatio to maxZoomRatio, or null to leave the zoom to pinchToZoom], animateZoom [boolean],
shutterSoundEnabled [boolean], shutterSound [raw resource], pictureQuality [1 to 100], colorSpace
[srgb, displayP3], pictureFormat [jpeg, ultraHdr, raw, rawJpeg, heif], exposureCompensation
[minExposureCompensation to maxExposureCompensation, in steps of exposureCompensationStep EV],
torchEnabled [boolean], dynamicRange [sdr, hdr, log], photoMode [none, backgroundBlur, hdr, night,
faceRetouch, auto, see Photo modes below], stabilizationEnabled [boolean], stabilizationMode [off, standard, preview, optical, or null
for the best available], noiseReduction and sharpening [auto, off, fast, highQuality],
lowLightBoostEnabled [boolean], motionPhotoEnabled [boolean], timeLapseSpeed [1 or more],
slowMotionFrameRate [0, or one of supportedSlowMotionFrameRates],
captureDelayMillis [milliseconds, counted down on screen before each picture and recording;
cancelCapture() or a tap cancels it], gridEnabled [boolean], levelEnabled [boolean], whiteBalance
[auto, daylight, cloudy, shade, twilight, tungsten, fluorescent, warmFluorescent], colorTemperature
[kelvin from minColorTemperature to maxColorTemperature, or null for the preset], colorTint [-50 to
50], iso [0 for auto, or minIso to maxIso], exposureTime [a Duration from minExposureTime to
maxExposureTime, or null for auto], focusDistance [diopters from 0 to minimumFocusDistance, or null
for autofocus], focusPeakingEnabled [boolean], focusPeakingColor [a colour, or Color.Unspecified for
the theme's accent], exposureLocked [boolean], whiteBalanceLocked [boolean], focusLocked [boolean], metering [matrix, centerWeighted, spot], audioInput [one of audioInputs, or
null for the camera's microphone], audioGain [-60 to 30 dB], audioMuted [boolean],
windNoiseReductionEnabled [boolean], microphoneDirection [one of CameraView's MICROPHONE_DIRECTION_
constants], zebraEnabled [boolean], zebraThreshold [0 to 1, 0.95 by default], zebraColor [Color, or
Unspecified for the theme's], falseColorEnabled [boolean], videoFrameRate [0, or one of
supportedVideoFrameRates], videoCodec [auto, h264, hevc, av1], videoBitRate [bits a second, or 0 for
the camera's own], timecodeEnabled [boolean] and lens [one of lenses, or null to switch lenses with
the zoom]. Camera also takes onReadings [CameraReadings: ISO, exposure time, focus distance and
colour temperature, for a pro readout], frameRenderer [FrameRenderer, see Filters and masks below],
cameraTextureProvider [CameraTextureProvider], audioProcessor [AudioProcessor, see Sound below],
onAudioLevel [see Sound below], and onHistogram and onWaveform [see Exposure tools below]. Not every
camera can do all of these, so CameraState below says which this one supports.

### CameraState
The controller's state says what the camera can do and what it is doing. It is null until a camera
opens, and changes when the camera reconfigures, so ask it before offering a control: a request the
active camera cannot honour is dropped rather than applied.
```kotlin
val camera = cameraController.state
if (camera != null && camera.hasFlash) {
    Button(onClick = { settings.torchEnabled = !settings.torchEnabled }) { Text("Torch") }
}
```

CameraState reports hasFlash, hasFrontFacingCamera, isUsingFrontFacingCamera, isZoomSupported,
minZoomRatio, maxZoomRatio, zoomPresets, isExposureCompensationSupported,
minExposureCompensation, maxExposureCompensation, exposureCompensationStep, supportedColorSpaces,
supportedPictureFormats, supportedDynamicRanges, supportedPhotoModes, isStabilizationSupported,
isLowLightBoostSupported, isMotionPhotoSupported, isSnapshotWhileRecordingSupported, isFaceDetectionSupported,
horizontalFieldOfView, verticalFieldOfView, isRecording, isRecordingPaused, isRecordingPauseSupported,
isAnalyzingFrames, isFrameEffectSupported, isReplacingBackground, isCapturingPanorama,
supportedSlowMotionFrameRates, supportedWhiteBalances, isColorTemperatureSupported,
minColorTemperature, maxColorTemperature, isManualExposureSupported, minIso, maxIso,
minExposureTime, maxExposureTime, isManualFocusSupported, minimumFocusDistance,
isFocusDistanceCalibrated, audioInputs, isWindNoiseReductionSupported,
supportedStabilizationModes, supportedNoiseReductions, supportedSharpenings, supportedVideoFrameRates,
supportedVideoCodecs and lenses. While AR runs (see AR below), it also reports isArSupported, isInAr,
arTracking and isArDepthSupported.

### The controller
Camera's methods are rather straight forward, and they're named as CameraView's are. The sections
below explain what each one does.
```kotlin
cameraController.takePicture()
cameraController.startRecording()
cameraController.stopRecording()
if (cameraController.state?.isRecordingPauseSupported == true) {
    cameraController.pauseRecording()
}
cameraController.resumeRecording()
cameraController.startBurst(50, onImageSaved = { uri -> ... }, onFinished = { count -> ... })
cameraController.stopBurst()
cameraController.stream()
cameraController.toggleCamera()
cameraController.focus(focusArea, meteringArea)
cameraController.startFrameAnalysis { frame -> ... }
cameraController.stopFrameAnalysis()
cameraController.startMotionStream { sample -> ... }
cameraController.stopMotionStream()
cameraController.enterAr { tracking -> ... }
val anchor = cameraController.addArAnchor(offset.x, offset.y)
cameraController.exitAr()
cameraController.setFaceDetectionListener { faces, faceToView -> ... }
cameraController.setSubjectTrackingListener(onTracked = { bounds -> ... }, onLost = { ... })
cameraController.startPanorama(PanoramaMode.PHOTOSPHERE, onSaved = { uri -> ... })
cameraController.stopPanorama()   // or cancelPanorama()
cameraController.enterBackgroundReplacement(BackgroundReplacer().apply { setBackgroundImage(bitmap) })
cameraController.exitBackgroundReplacement()
```
Given a directory or a file first, startBurst and startPanorama write there and report each file
to onImageCaptured or onCaptured instead of filing it in the gallery. Given null,
setFaceDetectionListener stops reporting faces, and setSubjectTrackingListener goes back to
focusing once on a tap.

To hear what a picture or a recording came to, suspend on it. capturePicture() returns once the
picture is filed, and recordVideo() once the recording has ended and is filed. Each returns a
Success with where it went and its metadata, or a Failure saying why: UnsupportedFeature,
StorageFull, CameraDisconnected, PermissionDenied (with the permission), CameraBusy (another app
has the camera), Cancelled, or Unknown. Given a file, capturePicture(file) and recordVideo(file)
write there instead of the gallery, and the Success has the file.
```kotlin
scope.launch {
    when (val result = cameraController.capturePicture()) {
        is CaptureResult.Success -> show(result.uri, result.metadata)
        is CaptureResult.Failure -> when (val error = result.error) {
            is CameraError.PermissionDenied -> ask(error.permission)
            is CameraError.StorageFull -> askToFreeSpace()
            is CameraError.Cancelled -> {}
            else -> showError()
        }
    }
}
```
A pinch writes the zoom it reaches into settings.zoomRatio, so buttons for zoomPresets follow it,
and animateZoom eases over to each new ratio rather than jumping to it. toggleCamera() switches
settings.lensFacing the same way.
```kotlin
settings.animateZoom = true
cameraController.state?.zoomPresets?.forEach { preset ->
    Button(onClick = { settings.zoomRatio = preset.ratio }) { Text("${preset.label}x") }
}
```


Taking pictures
-----------------
Taking a picture is one call. By default the picture is filed in the gallery for you, and you can
hear where it went, or why it failed, if you want to.

Takes a picture and files it in the gallery, under Pictures
```java
mCameraView.takePicture();
```
Hand it a listener to hear what it came to, once: a CaptureResult.Success with where it went and
its metadata, or a CaptureResult.Failure with the CameraError that says why. From Kotlin,
capturePicture() suspends for the same result.
```java
mCameraView.takePicture(result -> {
  if (result instanceof CaptureResult.Success) {
    show(((CaptureResult.Success) result).getUri());
  } else if (((CaptureResult.Failure) result).getError() instanceof CameraError.StorageFull) {
    askToFreeSpace();
  }
});
```
Only the overloads without a file put anything in the gallery. Given a file,
takePicture(file, listener) writes there instead, and the Success has the file.

The picture format decides what's written. A RAW picture is filed as a DNG. A RAW_JPEG picture
files both, under the same name, and the Success lists both uris: the JPEG, then the DNG. A HEIF
picture is filed as a .heic, about half a JPEG's size at the same quality, in sRGB: the camera's
own HEIC from Android 10 where the camera writes one, and otherwise the camera's JPEG taken at the
highest quality and encoded at the picture quality, from Android 9 on a device with an HEVC
encoder, with the same pixels, Exif and XMP. A picture that can't be encoded, such as one too
large for memory, stays the JPEG and is filed as one.

### Photo modes
Takes pictures in a photo mode: background blur, HDR, night, face retouch, or an automatic choice
among them. A mode runs through the phone maker's own processing where the camera has it, and
through CameraView's where it does not, so every camera has every mode. Night takes a short burst,
lines its frames up, averages away the noise and brightens the result. HDR does the same with fewer
frames and brings the shadows up towards the highlights; where Ultra HDR is chosen and the camera
writes it, the pictures are Ultra HDR instead. Auto takes the burst and picks night or HDR by the
scene. Face retouch smooths the skin of the faces it finds. Background blur keeps the subject sharp
and blurs what is behind them, in the preview too where frames can be drawn, and needs
`com.google.mlkit:segmentation-selfie`. getSupportedPhotoModes lists the modes the camera can take
once it opens, and again after a lens switch.
```java
for (int photoMode : mCameraView.getSupportedPhotoModes()) {
    // Offer a button for each, PhotoMode.NONE among them.
}
mCameraView.setPhotoMode(CameraView.PhotoMode.NIGHT);
mCameraView.setPhotoMode(CameraView.PhotoMode.NONE); // back to ordinary pictures
```
While a mode is on, the camera shows a preview and takes pictures, and nothing else: startRecording
fails, startFrameAnalysis, enterBarcodeScanner, enterBackgroundReplacement, applyFaceMask and
startPanorama return false, a tap focuses rather than following a subject, a burst finishes with no
pictures, and stream throws. The flash never fires, the torch, low-light boost and stabilization
stay off until the mode is, a frame renderer is kept but not called, and pictures are JPEGs, but
for the phone maker's own HDR, which writes Ultra HDR where it is chosen and the camera can. A mode
set while any of those is running is refused. A night mode can take a second or more to capture, so
keep the phone still until the picture is reported; the shutter is heard once.

The mode is kept across a lens switch and the camera closing and opening again. CameraFragment sets
a photo mode aside while a hold records, and puts it back once the recording has ended. In Compose,
set photoMode in CameraSettings and read supportedPhotoModes from CameraState.

### Shutter sounds
The platform's shutter click plays as the picture is exposed, and a tone as a recording starts and
stops. Turn them off with setShutterSoundEnabled(false); where the law requires them they play
anyway. setShutterSound(R.raw.click) plays a sound of your own in place of the click.
OnImageCapturedListener.onShutter() fires at the same moment, for a shutter animation or a sound of
your own, and the listener also hears when a picture is waiting for confirmation.
```java
mCameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
  @Override public void onShutter() { ... }
  @Override public void onImageConfirmation() { ... }
});
```

### Confirmation
With confirmation enabled, a capture is shown in CameraView's own preview and onImageConfirmation()
or onVideoConfirmation() fires before it is reported. It opens cropped to the view just as the
preview was. A picture can be pinched to zoom, and pinched out to all of it; a motion photo plays
its clip while held, and a recording plays on a loop. Accept or discard it to continue; rejecting
also deletes every file it wrote, and files nothing in the gallery. Enable matchPreviewAspectRatio
alongside this so the capture and the preview are framed the same.
```java
mCameraView.setImageConfirmationEnabled(true);
mCameraView.confirmPicture(); // or rejectPicture()
mCameraView.confirmVideo();   // or rejectVideo()
```

### Hardware keys
The camera key, Space, Enter and a headset's button take a picture while the view has focus, and so
does the stylus's button. Held, they record until let go, or burst with
setKeyHoldAction(KeyHoldAction.BURST). The volume keys do the same once turned on. A camera screen
with no text fields can let the camera keep the focus; elsewhere, pass keys on from the activity's
onKeyDown and onKeyUp.
```java
mCameraView.setVolumeKeysEnabled(true);
mCameraView.setFocusableInTouchMode(true);
mCameraView.requestFocus();
```
In Compose, hand the controller the keys the camera's container hears.
```kotlin
Box(Modifier.focusRequester(focus).onKeyEvent {
    cameraController.dispatchKeyEvent(it.nativeKeyEvent)
}.focusable()) {
    Camera(controller = cameraController)
}
```

### Motion photos
Makes each picture a motion photo: the JPEG carries a short silent clip from about a second and a
half before the shutter to a second and a half after, which galleries and MediaView play
```java
if (mCameraView.isMotionPhotoSupported()) {
  mCameraView.setMotionPhotoEnabled(true);
}
```
The picture itself is unchanged, and the clip is turned and mirrored as the picture is. A picture
is reported about a second and a half after its shutter, once its clip is in, and the camera
keeps a few seconds of video while motion photos are on. Pictures carry no clip while recording
or streaming, in a picture format other than JPEG, while frames are drawn, or in a photo mode.

### Burst
Takes pictures in quick succession, as fast as the camera allows, until the count is reached or
stopBurst is called. Like takePicture, it files each picture in the gallery, or writes it into a
directory you pass first. The listener hears each one as it lands, then how many there were.
```java
mCameraView.startBurst(50, new CameraView.OnBurstListener() {
  @Override public void onBurstImageSaved(Uri uri) { ... }
  @Override public void onBurstFinished(int count) { ... }
});
mCameraView.stopBurst();
```
Each picture is the one takePicture would take, except that the flash stays off and no picture
clicks: where the shutter sound is on or required, the burst plays a click looped at its rate
while it runs, and a tone when it ends. Confirmation does not apply, and a burst does not start
while the picture format is RAW or RAW_JPEG. In HEIF, where each picture is encoded from the
camera's JPEG, they're reported as they're encoded, so more slowly than they're taken.

### Brackets
Takes one picture per step of a Bracket: an exposure bracket, a number of stops from what the
camera meters, for an HDR merge, or a focus bracket, in diopters, for a focus stack. Each step is
set and settles before its picture, and each picture is reported with what it was taken at, which
can differ from the step where the camera's range runs out. The exposure is stepped through the ISO
and exposure time where the camera exposes by hand, and otherwise through exposure compensation. A
focus bracket needs isManualFocusSupported(). The settings the bracket stepped are put back once it
ends. Like startBurst, takeBracket files into the gallery, or into a directory given as the first
argument.
```java
mCameraView.takeBracket(Bracket.exposure(-2, 0, 2), new Bracket.Callback() {
  @Override public void onBracketImageSaved(Uri uri, float ev) { merge.add(uri, ev); }
  @Override public void onBracketFinished(int count) { merge.run(); }
});
```

### Pictures while recording
takePicture works during a recording on a camera that can hold a preview, a recording and a still
at once, which most can. Ask before showing the button; where it is false the picture is refused
and the recording carries on.
```java
if (mCameraView.isSnapshotWhileRecordingSupported()) {
  mCameraView.takePicture(file);
}
```

### Panoramas
Sweeps a panorama or a photosphere, with the guide drawn over CameraView's own preview: for a
panorama, a strip of what is taken so far, a line to keep level on and arrows the way to turn; for
a photosphere, dots on everything still to take, each taken by holding the circle on it until it
fills.
```java
mCameraView.startPanorama(CameraView.PanoramaMode.PHOTOSPHERE,
    new CameraView.PanoramaListener() {
      @Override public void onPanoramaProgress(float progress) {}
      @Override public void onPanoramaSaved(Uri uri) {}
      @Override public void onPanoramaFailed() {}
    });
mCameraView.stopPanorama();
```
A panorama finishes once it has gone all the way round, and a photosphere once every dot is taken,
straight up and down included. stopPanorama saves what was covered so far, and cancelPanorama saves
nothing. Once a sweep ends, its frames are aligned by what they show and blended into one picture,
which takes several seconds before the listener hears of it.

The picture is a JPEG with photo sphere metadata, so galleries and panorama viewers show it as a
panorama. Without a file it is filed in the gallery, under Pictures, and reported to
onPanoramaSaved(Uri); given a file it is written there and reported to onPanoramaCaptured(File).
startPanorama returns false on a device that cannot report which way it is pointing. While a sweep
runs, lock the screen's orientation, or turning the phone will rotate it, and keep the screen on,
or aiming straight up will lay the phone face down and turn the screen off.


Recording video
-----------------
Recording works the same way as taking a picture: the video is filed in the gallery, or written to
a file you hand it, and you can hear where it went.

Starts recording until stopRecording is called, the max duration is reached, or the max file size
is reached, then files the video in the gallery, under Movies
```java
mCameraView.startRecording();
```
Stops recording
```java
mCameraView.stopRecording();
```
As with a picture, startRecording takes a listener, which hears the result once the recording has
ended, and startRecording(file, listener) writes to a file instead of the gallery. From Kotlin,
recordVideo() suspends for the same result.

Pauses a recording and carries it on into the same file, which plays straight through the pause.
stopRecording() finishes a paused recording as it does any other. A time-lapse pauses too, and
plays straight through. On some cameras, a recording whose sound takes a gain, a mute, wind
reduction, a level listener, a voice, a pitch, an audio processor or a microphone direction doesn't
pause.
```java
if (mCameraView.isRecordingPauseSupported()) {
  mCameraView.pauseRecording();
}
mCameraView.resumeRecording();
```

### Time-lapse
The time-lapse speed is a multiplier: how many times faster than real time a recording plays
back. 1, the default, records normally. Above 1, a recording becomes a time-lapse: it keeps one
frame in every that many and plays them back at the normal frame rate, without sound. At 30, a
minute of recording plays for two seconds. The speed is read when a recording starts.
```java
mCameraView.setTimeLapseSpeed(30);
mCameraView.startRecording();
```
```kotlin
settings.timeLapseSpeed = 30
cameraController.startRecording()
```

### Slow motion
Set a frame rate the camera offers and recordings are taken that fast and play back at 30 frames a
second, without sound: 120 plays four times slower, 240 eight times. Offer the rates the camera
reports, which are none on many cameras and on front cameras. The rate is read when a recording
starts, and pictures are refused while a slow-motion recording runs. A recording cannot be both
slow motion and a time-lapse: one asked to be both fails.
```java
List<Integer> rates = mCameraView.getSupportedSlowMotionFrameRates();
if (!rates.isEmpty()) {
  mCameraView.setSlowMotionFrameRate(rates.get(rates.size() - 1));
  mCameraView.startRecording();
}
```
```kotlin
Camera(controller = cameraController, state = cameraState,
    slowMotionFrameRate = cameraState.value?.supportedSlowMotionFrameRates?.lastOrNull() ?: 0)
```

### Video format
Recordings can be held to a steady frame rate the camera lists, encoded with a codec the device
has, at a bit rate of your choosing, and stamped with a timecode, the time of day of their first
frame, which editors show as the clip's start. Each is read when a recording starts. A frame rate
or codec the camera can't do is recorded at its own, and a bit rate is held to the encoder's
range. A time-lapse keeps its own frame rate; codec and bit rate apply.
```java
if (mCameraView.getSupportedVideoFrameRates().contains(24)) {
  mCameraView.setVideoFrameRate(24);
}
if (mCameraView.getSupportedVideoCodecs().contains(CameraView.VideoCodec.HEVC)) {
  mCameraView.setVideoCodec(CameraView.VideoCodec.HEVC);
}
mCameraView.setVideoBitRate(20_000_000);
mCameraView.setTimecodeEnabled(true);
```
```kotlin
val settings = rememberCameraSettings {
    videoFrameRate = 24
    videoCodec = VideoCodec.HEVC
    videoBitRate = 20_000_000
    timecodeEnabled = true
}
```
`CameraState.supportedVideoFrameRates` and `supportedVideoCodecs` say what the camera offers.

getVideoSize says what each quality records at on the open camera, so a quality picker can name
it (4K, 1080p) and show one chip for qualities that give the same size. Its width is the longer
side; ask again after a lens switch or a new aspect ratio.
```java
Size high = mCameraView.getVideoSize(CameraView.Quality.HIGH); // 1920x1080, or null if closed
```
In Compose, `controller.getVideoSize(Quality.HIGH)`.

### Sound
Recordings take their sound from the microphone facing the camera unless you pick another input:
getAudioInputs lists the built-in microphones and whatever is plugged in or paired, such as a USB
microphone or a Bluetooth headset. setAudioGain raises or lowers the level from -60 to 30 dB,
setAudioMuted silences a recording but keeps its sound track, and setWindNoiseReductionEnabled cuts
the rumble wind makes, below about 100 Hz. setOnAudioLevelListener reports the peak and RMS level in
dBFS twenty times a second while a recording runs, for a meter you draw.
```java
mCameraView.setAudioInput(mCameraView.getAudioInputs().get(1));
mCameraView.setAudioGain(-6f);
mCameraView.setOnAudioLevelListener((peakDbfs, rmsDbfs) -> meter.show(peakDbfs, rmsDbfs));
mCameraView.startRecording();
mCameraView.setAudioMuted(true);
```
Set the gain, mute, wind reduction or the listener before a recording starts. While one of them is
in use, changes to the others reach the recording at once. Streams take the same input, gain, mute,
wind reduction and listener, and a running stream hears each change at once, so a call mutes
without starting over.

setMicrophoneDirection points the microphone towards the user or away from them, whichever lens
records: a vlogger filming with the back camera keeps the microphone on their own voice. By default
it listens the way the camera faces. isMicrophoneDirectionSupported says whether the device can.
```java
mCameraView.setMicrophoneDirection(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER);
```

setVoice changes the voice as it is spoken, into a robot, an echo or a phone call, and setPitch
raises or lowers it up to an octave, keeping its pace. They're set once, for the camera's one
microphone, and apply to everything that starts afterwards: recordings and streams. A pitch puts
the sound a few tens of milliseconds behind the picture.
```java
mCameraView.setVoice(CameraView.VOICE_ROBOT);
mCameraView.setPitch(1.5f);
```
For a sound of your own, such as a reverb, a noise gate or a voice changer, set an AudioProcessor.
It changes the microphone's 16-bit samples in place, a buffer at a time on a background thread,
after the voice and pitch and before the gain and mute, for recordings and streams that start
afterwards. onAudioStarted gives each one's rate and channel count, so an effect starts afresh, and
onAudioStopped follows its last buffer.
```java
mCameraView.setAudioProcessor(new AudioProcessor() {
  @Override public void onProcessAudio(short[] samples, int offset, int count) {
    for (int i = offset; i < offset + count; i++) {
      if (Math.abs(samples[i]) < 300) samples[i] = 0; // a simple noise gate
    }
  }
});
```


Controlling the camera
-----------------
The camera picks sensible settings on its own, so everything here is optional. Not every camera can
do every one of these, so ask before you offer a control.

### Switching cameras
Toggles between the various cameras on the device (typically the front and back cameras)
```java
mCameraView.toggleCamera();
```
During a recording, a switch carries the recording on into the same file where
isLensSwitchWhileRecordingSupported says so; elsewhere it waits for the recording to end, and the
recording is never cut for it.
```java
mFlipButton.setEnabled(!mCameraView.isRecording()
        || mCameraView.isLensSwitchWhileRecordingSupported());
```
Picks a camera plugged into the device, such as a USB webcam, where the device offers one to
apps. hasCamera says whether one is plugged in now. One unplugged while in use gives way to the
back camera, and the camera goes back to it when it is plugged in again.
```java
if (mCameraView.hasCamera(CameraView.LensFacing.EXTERNAL)) {
  mCameraView.setLensFacing(CameraView.LensFacing.EXTERNAL);
}
```
Says whether a second CameraView on the other lens can open beside this one, with both previewing
and each able to record or stream at the same time. Ask before showing the second view, and open
it before the first starts recording.
```java
frontCameraView.setVisibility(
        mCameraView.canStreamWith(CameraView.LensFacing.FRONT) ? View.VISIBLE : View.GONE);
```
Draws the other view's camera into a corner of this one's frames, so a recording holds both
cameras picture in picture. Bounds are fractions of the upright frame from its top left. Set it
while both are open and before recording; null for both takes it off.
```java
if (mCameraView.isRecordingInsetSupported(frontCameraView)) {
  mCameraView.setRecordingInset(frontCameraView, new RectF(0.65f, 0.05f, 0.95f, 0.35f));
}
```
Reports when the camera opens and closes, and when a camera is plugged in or out. CameraFragment
already implements this.
```java
mCameraView.setOnCameraStateChangedListener(listener);
```
onPreviewStarted says the preview's first frame is on screen, after each open and lens switch.
onCameraError says the camera failed and the library stopped trying, with the CameraError a
capture would get, such as CameraBusy while another app holds the camera.
```java
@Override public void onPreviewStarted() { mSpinner.setVisibility(View.GONE); }
@Override public void onCameraError(CameraError error) { showRetry(error); }
```
In Compose, pass onPreviewStarted and onCameraError to Camera.

### Aspect ratio
setAspectRatio(AspectRatio) sets the shape of pictures and recordings, apart from the preview,
which keeps filling the view. AUTO, the default, leaves it to matchPreviewAspectRatio as before;
VIEW takes the view's shape; RATIO_4_3 and RATIO_16_9 take the largest size of that shape the
quality allows. RATIO_1_1 takes a picture at 4:3 and crops it to its centre square; a recording
stays 4:3, and so does an Ultra HDR picture or a motion photo, whose gain map or clip a crop would
lose.

### Zoom
Zoom is a ratio in the camera's own terms, where 1 is the main lens. getMinZoomRatio is below 1 on
a phone with an ultra-wide lens, and setZoomRatio switches between the lenses by itself where the
phone allows it. getZoomPresets returns the stops worth a button each - one per lens, plus 2x where
the main sensor can crop to it without upscaling - and setOnZoomChangedListener keeps those buttons
in step with a pinch. Each preset has the exact ratio to zoom to and a rounded label to show, so a
2.74x lens is labelled 3.
```java
for (ZoomPreset preset : mCameraView.getZoomPresets()) {
  Button button = new Button(context);
  button.setText(preset.getLabel() + "x");
  button.setOnClickListener(v -> mCameraView.setZoomRatio(preset.getRatio(), true));
  zoomBar.addView(button);
}
mCameraView.setOnZoomChangedListener(ratio -> highlightNearest(ratio));
```
setZoomRatio(ratio, true) eases over to the ratio rather than jumping, passing through the lenses
on the way as a phone's camera app does, and the listener hears each step. A pinch takes over from
wherever it has got to.

setZoomLevel and getZoomLevel cover the same range as a position from 0 to getMaxZoomLevel, on a
log scale, for a slider.

### Lenses
getLenses lists the physical lenses behind the camera in use, widest first, from Android 9: its
ultra-wide, main lens and telephoto, each with its zoom ratio, its focal length and its 35
mm-equivalent focal length. It is empty where there is no choice. setLens draws the preview,
pictures and recordings from that lens alone, and the zoom stays at the lens's own ratio until
setLens(null) lets the camera switch lenses as it zooms again.
```java
for (CameraLens lens : mCameraView.getLenses()) {
  Button button = new Button(context);
  button.setText(lens.getEquivalentFocalLength() + " mm");
  button.setOnClickListener(v -> mCameraView.setLens(lens));
  lensBar.addView(button);
}
```

### Focus
Tapping the preview focuses the camera there. CameraView draws nothing for it, because an app with
a camera UI of its own wants its own reticle; setFocusListener is what one is driven by. It reports
when the camera took a request, where it was aimed in the view's coordinates, and - exactly once
per request - whether the camera said it converged, so a reticle can confirm a lock rather than
assume one. A camera that cannot be told where to look says so through isFocusSupported.
```java
mCameraView.setFocusListener(new CameraView.FocusListener() {
  @Override public void onFocusRequested(RectF area) {
    reticle.showAt(area);
  }

  @Override public void onFocusCompleted(RectF area, boolean locked) {
    reticle.settle(locked);
  }
});
```
See FocusReticleView in the sample app for one of these drawn. focus(Rect, Rect) focuses and
exposes for an area of the preview, in coordinates from -1000 to 1000, and is reported the same
way.

Focuses by hand at a distance in diopters (one over the distance in metres), from 0, infinity, to
getMinimumFocusDistance(), the closest the lens focuses, as a pro camera's focus ring does. Focus
peaking marks the edges in focus over the preview, in the theme's colorAccent or the
focusPeakingColor attribute, on every camera and with autofocus too. In Compose,
CameraSettings.focusPeakingColor names the colour.
```java
if (mCameraView.isManualFocusSupported()) {
  mCameraView.setFocusDistance(mCameraView.getMinimumFocusDistance() / 2);
}
mCameraView.setFocusPeakingEnabled(true);
// Back to autofocus
mCameraView.setFocusDistance(CameraView.FOCUS_DISTANCE_AUTO);
```

### Exposure and white balance
exposureCompensation is an index rather than a number of stops, from
getMinExposureCompensation() to getMaxExposureCompensation(). Each step is worth
getExposureCompensationStep() EV, so with a step of 1/6, index 6 brightens by 1 EV.

Holds exposure, white balance or focus where they have settled, as a camera app's AE/AF lock
does, and chooses how the scene is metered: the whole frame (the default), the middle, or a spot
where the preview was last tapped.
```java
if (mCameraView.isExposureLockSupported()) {
  mCameraView.setExposureLocked(true);
}
mCameraView.setWhiteBalanceLocked(true);
mCameraView.setFocusLocked(true);
if (mCameraView.getSupportedMetering().contains(CameraView.Metering.SPOT)) {
  mCameraView.setMetering(CameraView.Metering.SPOT);
}
```
Balances white for a kind of light, or for a colour temperature in kelvin with an optional
green-magenta tint, as a pro camera does. A temperature takes the place of the preset while it is
set.
```java
if (mCameraView.getSupportedWhiteBalances().contains(CameraView.WhiteBalance.TUNGSTEN)) {
  mCameraView.setWhiteBalance(CameraView.WhiteBalance.TUNGSTEN);
}
if (mCameraView.isColorTemperatureSupported()) {
  mCameraView.setColorTemperature(5600);
  mCameraView.setColorTint(10);
}
```
Exposes at an ISO and for a time of your own, as a camera app's pro mode does. Set both for a
manual exposure, or one, and the other keeps the exposure the camera last metered. A time longer
than a preview frame is the picture's: the preview makes up the light with ISO.
```java
if (mCameraView.isManualExposureSupported()) {
  mCameraView.setIso(400);
  mCameraView.setExposureTime(1, TimeUnit.SECONDS);
}
mCameraView.setIso(CameraView.ISO_AUTO);
```
Reports what the camera exposes at as it frames, at most four times a second, for a readout.
```java
mCameraView.setOnCameraReadingsListener(readings ->
    show(readings.getIso(), readings.getExposureTime(TimeUnit.MICROSECONDS)));
```

### Stabilization and processing
Stabilization turned on picks the best the camera has. setStabilizationMode(StabilizationMode)
picks one instead: STANDARD steadies recordings, PREVIEW steadies the preview and every output
with it, OPTICAL moves the lens rather than cropping, and OFF turns every kind off, the lens's
too. setNoiseReduction(ProcessingLevel) and setSharpening(ProcessingLevel) take AUTO, the camera's
own choice, or OFF, FAST or HIGH_QUALITY, for the preview, pictures and recordings alike. Turning
both off keeps detail for editing later. getSupportedStabilizationModes(),
getSupportedNoiseReductions() and getSupportedSharpenings() say what the camera now open has.
Picked while the camera is closed, a mode or level is kept, and a lens without it uses its own.
```java
if (cameraView.getSupportedStabilizationModes().contains(CameraView.StabilizationMode.OPTICAL)) {
    cameraView.setStabilizationMode(CameraView.StabilizationMode.OPTICAL);
}
if (cameraView.getSupportedNoiseReductions().contains(CameraView.ProcessingLevel.OFF)) {
    cameraView.setNoiseReduction(CameraView.ProcessingLevel.OFF);
}
```

### HDR and log
While the camera frames HDR, with dynamicRange set to HDR or the picture format set to
ULTRA_HDR, the preview shows in HDR too, from Android 14, where the camera and the display can.
The window is put into HDR colour mode meanwhile, and the mode it had before comes back when the
HDR preview ends, the camera closes or the view leaves the window (or the Camera leaves the
composition). The preview is drawn as an SDR one is, so the view and its parents clip, turn and
mirror it as before, and every modifier applies to it in Compose. While the view or a parent is
faded, or the window is translucent, the window keeps its own mode and the preview shows
tone-mapped, exactly as before; in Compose, a fade over a saturated colour blends a little
differently while the window is in HDR colour mode.

dynamicRange set to LOG records a flat log recording for grading, in 10 bits: the camera's HLG
encoded with Apple Log's published curve, in BT.2020's primaries, which grading tools read as
Apple Log. The preview shows it through the LUT ColorLut.logLut(context) hands out, a 33-point
.cube from the curve to sRGB, copied into the app's cache, so it looks as the graded recording
will. Hand the LUT to an editor with the recording, or read it with ColorLut.fromCube. Pictures
are taken as they would be in SDR.
```java
if (mCameraView.isDynamicRangeSupported(CameraView.DynamicRange.LOG)) {
  mCameraView.setDynamicRange(CameraView.DynamicRange.LOG);
}
Uri lut = ColorLut.logLut(context); // off the main thread
```
In Compose, set settings.dynamicRange to DynamicRange.LOG, and ask the controller for the LUT with
the suspending getLogLut().


The preview and overlays
-----------------
CameraView draws very little over its own preview, because an app with a camera UI of its own
wants to draw it itself. What it gives you instead is what you need to draw it: the gestures,
the exposure as numbers, the angle the camera sees, and a GL hook for every frame.

### Gestures
CameraView reports the gestures people know from other camera apps once you turn them on: a swipe
up or down across the preview (Samsung's camera switches lenses on it) and a double tap (Instagram
and Snapchat do). Each is off by default, and one left off leaves tap-to-focus, clicks and
pinch-to-zoom exactly as they were. The view does nothing with these two itself.
```java
mCameraView.setGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL, true);
mCameraView.setGestureEnabled(CameraView.Gesture.DOUBLE_TAP, true);
mCameraView.setOnGestureListener(gesture -> mCameraView.toggleCamera());
```
A long press, once turned on, locks exposure and focus where the finger is, with the focus reticle
kept up until the next tap lets go, as Samsung's and Pixel's cameras do. The listener hears it
once both are held.
```java
mCameraView.setGestureEnabled(CameraView.Gesture.LONG_PRESS_LOCK, true);
```
In Compose, put the gestures in the settings and pass onGesture to Camera.
```kotlin
settings.gestures = setOf(Gesture.SWIPE_VERTICAL, Gesture.DOUBLE_TAP)
Camera(
    settings = settings,
    controller = cameraController,
    onGesture = { cameraController.toggleCamera() },
)
```

### Exposure tools
setOnHistogramListener and setOnWaveformListener hand you the preview's histogram and waveform as
numbers, at most ten times a second, so you draw them as you like. A Histogram counts the pixels at
each of 256 levels of luma, red, green and blue. A Waveform counts, for each column of the preview
left to right, the pixels at each level of luma. Both count what the preview shows, sampled at a
reduced size so the preview keeps its frame rate, and only while a listener is set.
```java
mCameraView.setOnHistogramListener(histogram -> {
  for (int level = 0; level < Histogram.LEVELS; level++) {
    float height = (float) histogram.getLuma(level) / histogram.getPixelCount();
  }
});
mCameraView.setOnWaveformListener(waveform -> scope.show(waveform));
```
setZebraEnabled draws stripes over everything at or above 95% of white, in the theme's
colorAccent; the zebraThreshold and zebraColor attributes change them. setFalseColorEnabled shows
the preview in grey with the usual false-colour scale over it: purple for crushed black, blue just
above it, green for 18% grey, pink a stop over grey, yellow just below white and red for clipped.
Neither reaches a picture or a recording.
```xml
<com.xlythe.view.camera.CameraView
    camera:zebraThreshold="70%"
    camera:zebraColor="#FFFFFF" />
```
```kotlin
settings.zebraEnabled = true
Camera(settings = settings, onHistogram = { histogram -> meter = histogram })
```

### Field of view
getHorizontalFieldOfView and getVerticalFieldOfView report the angle, in degrees, that the camera
can currently see. That is what turns a direction in the world into a position on the preview, so
anything drawn over the camera to point at something needs it: a bearing half the angle of view
away from where the camera points sits at the edge of the preview, a quarter sits halfway out.

Both narrow as the camera zooms in, so read them again after changing the zoom, and both return 0
when the camera is closed or does not publish its optics. Pair them with
getRelativeCameraOrientation to know which way round the frame is.
```java
float fov = mCameraView.getHorizontalFieldOfView();
// bearing is degrees clockwise from where the camera points, negative to the left
float x = getWidth() * (0.5f + (float) Math.tan(Math.toRadians(bearing))
        / (2f * (float) Math.tan(Math.toRadians(fov / 2))));
```

### Filters and masks
setFrameRenderer draws every camera frame through your renderer on its way to the preview, the
recording and the pictures. isFrameEffectSupported says whether this camera can; where it cannot,
the renderer is kept but never called. The renderer is called on a GL thread of its own with the
frame already on a texture, so a filter is a shader.
```java
if (mCameraView.isFrameEffectSupported()) {
    mCameraView.setFrameRenderer(new ColorFilter(ColorMatrix.sepia()));
}
mCameraView.setFrameRenderer(null); // back to the camera's own frames
```
ColorMatrix has the usual ones (grayscale, sepia, invert, saturation, contrast, brightness and
tint), concat combines them, and ColorFilter takes any 4x4 matrix of your own. A renderer that
returns false from onDrawFrame passes the frame through, so one renderer can filter some frames
and leave others alone.

A renderer draws the picture the right way up as it is shown. Whatever it draws at the top is at
the top of the preview, the recording and the picture, and left stays left, from either camera
and however the phone is held; only the camera's own frame turns and mirrors to match the preview.
frame.getWidth and frame.getHeight are the size of that upright picture.

A Look is a finished filter: halation, the warm glow film shows around bright lights, then a
colour grade from a matrix, tone curves and a .cube lookup table, then a vignette and film grain.
LookFilter draws one live, and the grain moves as film's does. setIntensity takes it from none to
full.
```java
ColorLut lut = ColorLut.fromCube(getAssets().open("film.cube"));
Look look = new Look.Builder()
    .setHalation(0.6f, 0.02f)
    .setToneCurve(ToneCurve.fade(0.3f))
    .setLut(lut)
    .setVignette(0.4f, 0.5f)
    .setGrain(0.5f, 0.002f)
    .build();
mCameraView.setFrameRenderer(new LookFilter(look));
```
For a mask rather than a filter, enterBackgroundReplacement segments the subject out of each frame
and draws it over a colour or an image, in place of any frame renderer. It returns false on a
camera that can't. It takes the frames an analyzer would, so it also returns false while
startFrameAnalysis or the barcode scanner is running, and they return false while it is.
```java
BackgroundReplacer replacer = new BackgroundReplacer();
replacer.setBackgroundImage(bitmap); // or setBackgroundColor(Color.BLUE)
mCameraView.enterBackgroundReplacement(replacer);
mCameraView.exitBackgroundReplacement();
```
To use a segmentation model of your own, set a BackgroundReplacer with setFrameRenderer and hand
it each SegmentationMask with setMask. setBackgroundLook keeps the camera's own background and
draws it through a Look instead: grey behind a subject in colour, or darkened behind a clean one.
```java
replacer.setBackgroundLook(new Look.Builder().setColorMatrix(ColorMatrix.grayscale()).build());
```
applyFaceMask paints a texture onto every face the camera sees, wrapped over a 3D mesh of the face
so it follows the face as it turns, in place of any frame renderer, and null takes it off again.
Paint the texture over MediaPipe's canonical face mesh layout
(`canonical_face_model_uv_visualization.png`); transparent parts leave the face as it is. Faces are
found by MediaPipe's face landmarker: add `com.google.mediapipe:tasks-vision` to your dependencies
and Google's `face_landmarker.task` model to your assets. The model loads off the main thread, so
faces are masked a moment after the call. It needs API 24, and like background replacement it takes
the frames an analyzer would.
```java
FaceMask mask = new FaceMask(texture);
mask.setBlendMode(FaceMask.BLEND_MULTIPLY); // face paint; BLEND_NORMAL covers, BLEND_SCREEN glows
mask.setModel("models/face_landmarker.task"); // if not at assets/face_landmarker.task
mCameraView.applyFaceMask(mask);
mCameraView.applyFaceMask(null);
```
A mask can change with each face's expression. Give a blink, a smile, an open mouth or raised brows
a texture of its own, in the same layout, and it fades in over the mask's texture as far as that
face makes the expression, live and in pictures alike.
```java
mask.setExpressionTexture(FaceMask.EXPRESSION_SMILE, smilingTexture);
mask.setExpressionTexture(FaceMask.EXPRESSION_SMILE, null); // off again
```
A mask can also put a 3D prop on each head, glasses or a hat, which turns and tilts with the head;
the face hides the parts of it behind the face, live and in pictures alike. Place the model in the
space of MediaPipe's canonical face: centimetres, y up, z out of the face, the origin inside the head
(the nose tip is at about (0, -0.5, 7.6)). A transparent mask texture shows the prop alone.
```java
mask.setProp(new FaceProp(positions, textureCoordinates, triangles, propTexture));
mask.setProp(null); // off again
```
setCameraTextureProvider has the camera write its frames into a texture you create, for a library
whose API takes the name of a texture it made. Changing it briefly restarts the camera.

While the camera frames HDR, the preview through ColorFilter or a background replacement shows in
HDR as the camera's own preview does, from Android 14, where the camera, the display and the GPU
can, and a recording through them is HDR as the camera's own is. Pictures drawn beside them stay
SDR. A renderer of your own is always handed SDR frames, so what is drawn through it stays SDR.

A picture taken while something is drawing is drawn as the preview shows it and written as a
JPEG, or as a HEIF encoded from it. isPictureFormatSupported reports every other format
unsupported until nothing is drawing: Ultra HDR chosen beforehand falls back to JPEG, and a
picture taken in RAW or RAW_JPEG chosen beforehand fails.

Every frame a renderer draws also says how to draw something where the camera sees it. Outside
AR, getProjectionMatrix comes from the lens's own calibration and getViewMatrix brings the phone's
sensor coordinates into the camera's space, so a direction from SensorManager lands where the
camera sees it. Combine them with a model matrix as projection * view * model.


AR
-----------------
enterAr runs the camera with AR following the phone through the room, until exitAr. Add ARCore to
your app, and declare it in your manifest:
```groovy
implementation 'com.google.ar:core:1.57.0'
```
```xml
<meta-data android:name="com.google.ar.core" android:value="optional" />
```
isArSupported says whether AR can run here. While it runs, the view matrix of every frame brings
the room into the camera's space, in metres with y up, and addArAnchor finds a place in the room
under a point of the view: a floor, a wall or a table AR has seen.
```java
mCameraView.setFrameRenderer(renderer);
if (mCameraView.isArSupported()) {
    mCameraView.enterAr(tracking -> {
        // INITIALIZING, INSUFFICIENT_LIGHT and the rest are worth telling someone about
    });
}
ArAnchor anchor = mCameraView.addArAnchor(event.getX(), event.getY()); // null if nothing is there
mCameraView.exitAr();
```
The renderer draws at an anchor with the frame's matrices and the anchor's own, read again every
frame:
```java
public boolean onDrawFrame(GlFrame frame) {
    frame.drawCameraFrame();
    if (frame.getProjectionMatrix(projection, 0.05f, 100f) && frame.getViewMatrix(view)
            && anchor.getModelMatrix(model)) {
        // draw with projection * view * model
    }
    return true;
}
```
Where isArDepthSupported, getDepthTextureName is how far away the scene is across the frame, so a
real object can hide what is drawn behind it. Sample it where the camera frame is sampled, the
texture matrix applied to the frame's coordinates, and compare it with how far away what you draw
is. Each texel is millimetres split over two bytes, and 0 where the distance is unknown:
```glsl
float meters = dot(texture2D(depth, uv).ra, vec2(255.0, 65280.0)) / 1000.0;
```
The phone has to move a little before the first measurement.


Detection
-----------------
CameraView can watch what the camera sees for you: codes, text, faces, a smile, a raised palm, or a
subject to follow. For anything else, hand the frames to your own analyzer. Pages and cards are
squared up when you edit the picture; see [Editing pictures](#editing-pictures).

### Barcodes
Scans the preview for barcodes while the camera is open, reporting each batch of results to the
listener. Formats come from Barcode.Format, and the camera must already be open.
```java
mCameraView.enterBarcodeScanner(listener, Barcode.Format.QR_CODE);
mCameraView.exitBarcodeScanner();
```
With the barcode highlight on, found codes get brackets of light that follow them. The only code in
view is chosen once it holds still, or the one tapped is, and it lifts above the dimmed preview
until dismissBarcode or a tap beside it. The listener hears of both, and can offer actions for the
chosen code: they grow out of it as round buttons drawn with their icons, beside it where there is
room. Their titles are read out by accessibility services; an item's intent opens when the press
isn't handled.
```java
mCameraView.setBarcodeHighlightEnabled(true); // or app:barcodeHighlightEnabled="true"
mCameraView.enterBarcodeScanner(new CameraView.BarcodeDetectorListener() {
  @Override public void onBarcodeFound(List<Barcode> barcodes) { ... }
  @Override public void onBarcodeChosen(Barcode barcode) { ... }
  @Override public void onCreateBarcodeActions(Barcode barcode, Menu menu) {
    menu.add(Menu.NONE, R.id.copy, 0, R.string.copy).setIcon(R.drawable.ic_copy);
  }
  @Override public boolean onBarcodeActionClicked(Barcode barcode, MenuItem item) { ... }
  @Override public void onBarcodeDismissed(Barcode barcode) { ... }
}, Barcode.Format.QR_CODE);
```
In Compose, the controller's barcodes are a flow that scans while it is collected, starting again
each time the camera opens.
```kotlin
val barcodes by controller.barcodes(Barcode.Format.QR_CODE)
    .collectAsStateWithLifecycle(initialValue = emptyList())
```

### Text
Recognises the text the camera can see, on the device, and lets the user select and copy it.
Add the model for each script you read to your own dependencies:
`com.google.mlkit:text-recognition` for Latin script, or `text-recognition-chinese`,
`-devanagari`, `-japanese` or `-korean`, each of which reads Latin script too.
TextRecognizer.isAvailable says which are there. The text comes in blocks, lines and words, each
with its four corners in the camera view's coordinates. A TextSelectionView laid over the camera
view at the same size lets the user long-press a word, drag the handles and copy from the
platform's own toolbar. Stop recognising once the text is in, so the words hold still while the
user selects.
```java
mCameraView.enterTextRecognizer(text -> mSelectionView.setText(text),
        TextRecognizer.SCRIPT_LATIN);
mCameraView.exitTextRecognizer();
```
For a picture, TextRecognizer.recognize reads a bitmap, the right way up, and gives its corners
in the bitmap's pixels. Map them to where the picture is shown with RecognizedText.transform.
```java
TextRecognizer.recognize(bitmap, TextRecognizer.SCRIPT_LATIN, callback);
```
TextEntities finds the phone numbers, email and postal addresses, web addresses, and dates and
times in the text, and TextIntents turns them into intents for your app to offer: a business card
as a new contact, filled in, with the card as its photo; a number as a call; a date as an event.
It needs `com.google.mlkit:entity-extraction` in your own dependencies, and the first extraction
in a language downloads that language's model.
```java
TextEntities.extract(text.getText(), new TextEntities.Callback() {
  @Override public void onEntitiesFound(List<TextEntity> entities) {
    Intent contact = TextIntents.newContact(text, entities, bitmap);
    // Or TextIntents.forEntity(entity) for each, or TextIntents.share(text.getText())
  }

  @Override public void onFailure() {}
});
```
Without entity-extraction, `TextEntities.extract(context, text, callback)` asks the system's own
text classifier instead, from API 28, which downloads nothing.

In a TextSelectionView, a tap on a phone number, address, email address, link or date the system
finds selects all of it, and the system's actions on it, such as calling the number, grow out beside
it as round buttons with the system's icons. Add your own, or take any away:
```java
textSelectionView.setEntityActionCallback((entity, menu) -> {
  if (menu.size() == 0) {
    menu.add(Menu.NONE, R.id.open, 0, R.string.open).setIcon(R.drawable.ic_open)
        .setIntent(TextIntents.forEntity(entity));
  }
});
```
To show a picture's text in another language, Google Lens style, translate each block yourself,
with ML Kit's on-device translator or any service, and build a TranslatedText from the picture the
text was read from. Each block is filled with the colour around it, and your text is drawn in the
colour of its ink, sized to the block and turned with it. A TranslatedTextView draws it over the
camera view; for the camera, the builder reads the preview as the view shows it.
```java
TranslatedText.Builder builder = new TranslatedText.Builder(text, mCameraView.asTextureView());
for (RecognizedText.Block block : text.getBlocks()) {
  builder.setText(block, translations.get(block));
}
mTranslationView.setText(builder.build());
```
MediaView takes text in a picture's own pixels, upright and at its full size, and keeps it on the
picture as it is zoomed: the user selects and copies with a long press, and a translation is drawn
in place of what the picture says.
```java
mMediaView.setRecognizedText(text);
mMediaView.setTranslatedText(translated);
```
To burn a translation into an edited picture, draw it into a bitmap the size of the upright
picture and give that to the edit as its overlay.
```java
Bitmap overlay = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
translated.draw(new Canvas(overlay));
PictureEdits edits = new PictureEdits.Builder().setOverlay(overlay).build();
```

### Suggestions
setDetections notices codes and documents while a shot is framed, and the listener hears what's in
view, each thing once, with its corners on the view. Give it actions and the camera draws them
beside the thing, as the barcode highlight does: brackets of light on its corners and round buttons
with your icons. One thing's actions are out at a time, with those of anything it lies on; they
follow it, subtle, while the camera moves, settle once it holds still, and go back into it when it
leaves view. Titles are read out by accessibility services; an item's intent opens when the press
isn't handled.
```java
mCameraView.setDetections(Suggestion.BARCODE | Suggestion.DOCUMENT);
mCameraView.addSuggestionListener(suggestions -> { ... });
mCameraView.setSuggestionActionCallback(new CameraView.SuggestionActionCallback() {
  @Override public void onCreateSuggestionActions(Suggestion suggestion, Menu menu) {
    if (suggestion.getKind() == Suggestion.DOCUMENT) {
      menu.add(Menu.NONE, R.id.scan, 0, R.string.scan).setIcon(R.drawable.ic_scan);
    }
  }
  @Override public boolean onSuggestionActionClicked(Suggestion suggestion, MenuItem item) { ... }
});
```
In Compose, set CameraSettings.detections and pass onSuggestions, onCreateSuggestionActions and
onSuggestionActionClicked to Camera.

Add Suggestion.TEXT, with an ML Kit text model in your dependencies, and the text on a page, card or
sticker is a suggestion too: getText() is what it reads, getWifiNetwork() the network a sticker
names. Its menu already holds the system's own actions on the phone numbers, addresses and links in
it, such as Call and Map, after yours.
```java
if (suggestion.getKind() == Suggestion.TEXT && suggestion.getWifiNetwork() != null) {
  menu.add(Menu.NONE, R.id.join, 0, R.string.join).setIcon(R.drawable.ic_wifi)
      .setIntent(suggestion.getWifiNetwork().createJoinIntent());
}
```

### Highlighting what you found
To make something your app found glow, as a selected object does, lay a HighlightView over the
camera view at the same size and give it the subject's outline: a Path in the camera view's
coordinates, or a segmenter's mask with the matrix that maps it onto the view (such as the frame's
getFrameToViewTransform). A seed of light grows onto the outline, the rest of the preview dims, and
the phone ticks as it lands; a new outline moves the glow onto it, and null lets it go. To show a
match first, give setMatch the picture it was read from and its four corners: they lift out of the
preview, squared up and enlarged, and an outline set while the match is up grows out of it once it
has been seen. Its colour is the theme's colorControlActivated.
```java
mHighlightView.setMatch(frame, plateCorners, frameToView);
mHighlightView.setOutline(carMask, frameToView);
mHighlightView.setOutline(null);
mHighlightView.clearMatch();
```
```kotlin
Highlight(mask = carMask, maskToView = frameToView, match = plateMatch,
    modifier = Modifier.fillMaxSize())
```

### Faces
The camera finds faces on its own, to decide what to focus and expose for. setFaceDetectionListener
reports them, with a matrix that maps a face's bounds onto the view so you can draw over the
preview. It returns false on a camera that cannot report faces, and the listener is never called.
```java
mCameraView.setFaceDetectionListener((faces, faceToView) -> {
  for (Face face : faces) {
    RectF onScreen = new RectF(face.getBounds());
    faceToView.mapRect(onScreen);
  }
});
mCameraView.setFaceDetectionListener(null);
```

### Following a subject
With setSubjectTrackingListener set, a tap follows what it lands on instead of focusing once: the
camera keeps its focus and exposure on the subject as it or the camera moves, and the listener
hears where it is in the view's coordinates on each frame, until it leaves the frame or another tap
picks a new one. A tap on something with nothing to follow, such as a blank wall, focuses there
once. CameraView draws no box; see SubjectBox in the sample app for one. It reads the camera's
frames, so it gives way to frame analysis, the barcode scanner, a panorama, a replaced background
and a photo mode, and a recording, a lens switch or closing the camera ends it. Once the camera is open,
isSubjectTrackingSupported says whether a tap can follow anything; where it cannot, a tap focuses
once and the listener is not called.
```java
mCameraView.setSubjectTrackingListener(new CameraView.SubjectTrackingListener() {
  @Override public void onSubjectTracked(RectF bounds) {
    box.show(bounds);
  }

  @Override public void onSubjectLost() {
    box.hide();
  }
});
```

### Smiles and palms
SmileDetector reports when everyone in frame has smiled for a moment, for a smile shutter. It is a
frame analyzer, and it needs ML Kit's face detection in your own dependencies:
`com.google.mlkit:face-detection`, or `com.google.android.gms:play-services-mlkit-face-detection`.
```java
if (SmileDetector.isAvailable()) {
  mSmiles = new SmileDetector(() -> mCameraView.takePicture());
  mCameraView.startFrameAnalysis(mSmiles, new FrameStream.Params().setMaxSize(new Size(640, 480)));
}
// Later
mCameraView.stopFrameAnalysis();
mSmiles.close();
```
PalmDetector reports an open palm held up for a moment, for a palm timer: start your countdown in
onPalm. It is a frame analyzer too, and reports once per raised hand. It needs MediaPipe's gesture
recognizer in your own dependencies, `com.google.mediapipe:tasks-vision`, and Google's
`gesture_recognizer.task` model, in your assets or a file you downloaded.
```java
if (PalmDetector.isAvailable()) {
  mPalms = new PalmDetector(context, () -> startCountdown());
  mCameraView.startFrameAnalysis(mPalms, new FrameStream.Params().setMaxSize(new Size(640, 480)));
}
// Later
mCameraView.stopFrameAnalysis();
mPalms.close();
```

### Voice commands
VoiceCommands listens for phrases you choose, in your user's language, and reports each one it
hears. It needs RECORD_AUDIO, and a manifest that can see the speech recognizer. A recording needs
the microphone too, so stop listening before one starts.
```xml
<queries>
  <intent>
    <action android:name="android.speech.RecognitionService" />
  </intent>
</queries>
```
```java
mVoice = new VoiceCommands(context, List.of("cheese", "record video"), phrase -> {
  if (phrase.equals("cheese")) {
    mCameraView.takePicture();
  } else {
    mVoice.stop();
    mCameraView.startRecording();
  }
});
mVoice.start();
```

### Your own analyzer
startFrameAnalysis hands every frame to your own analyzer, on a background thread, for detection
CameraView does not do itself. Only the newest frame is kept, so a slow analyzer drops frames
rather than falling behind, and the image is recycled when onFrame returns. Params.setMaxSize asks
for smaller frames than the preview, which most detectors are no worse at.
```java
mCameraView.startFrameAnalysis(frame -> {
  InputImage image = InputImage.fromMediaImage(frame.getImage(), frame.getRotationDegrees());
  // ... and frame.getFrameToViewTransform() maps a result onto the view
}, new FrameStream.Params().setMaxSize(new Size(640, 480)));
mCameraView.stopFrameAnalysis();
```
For visual-inertial odometry, scanning or steadying of your own, startMotionStream hands out the
gyroscope and accelerometer as they read, on a thread of their own. Each sample's timestamp is on
the clock the frames' images are stamped with, and its values are in the frames' axes as
delivered: x to the right, y down and z out of the lens. Each frame's lens calibration has its
intrinsics, distortion and pose in its own pixels, crop and zoom included, and how long its rows
were exposed and read out.
```java
mCameraView.startMotionStream(sample -> {
  long timestampNs = sample.getTimestamp(TimeUnit.NANOSECONDS);   // as frame.getImage()'s
  float[] values = sample.getValues();
});
mCameraView.startFrameAnalysis(frame -> {
  LensCalibration lens = frame.getLensCalibration();   // null where the camera says nothing
  float[] k = lens == null ? null : lens.getIntrinsics();   // fx, fy, cx, cy, skew
});
mCameraView.stopMotionStream();
```


Viewing pictures and videos
-----------------
These Views show what the camera takes, from a file or from a uri such as the one onImageSaved(Uri)
or onVideoSaved(Uri) reports. MediaView is the one to reach for if you don't know ahead of time
what a file is.

### VideoView
VideoView is another simplified Android View. In this case, as the name implies, it plays Videos.
```java
mVideoView.setFile(file); // or setUri(uri)
mVideoView.play();
mVideoView.pause();
mVideoView.seekTo(2500, TimeUnit.MILLISECONDS); // held until the file is ready, if asked sooner
```
A uri can also be a feed over the network: an IP camera's rtsp:// stream, or a file or HLS
playlist over http(s)://, which needs the INTERNET permission. Plain http:// also needs cleartext
traffic allowed, with android:usesCleartextTraffic or a network security config, as it does for
anything else an app fetches. A live feed plays from now once it plays. With media3's
`media3-exoplayer-hls` or `media3-exoplayer-dash` in your dependencies, an HLS playlist (.m3u8) or
a DASH manifest (.mpd) plays through media3; otherwise the platform's player plays HLS, and DASH
doesn't play. MediaView plays the same feeds.
```java
mVideoView.setUri(Uri.parse("rtsp://192.168.1.20:554/stream1"));
mVideoView.play();
```
It also plays a stream, such as one from another device's CameraView (see
[Streaming](#streaming)).
```java
mVideoView.setStream(new VideoStream.Builder().withAudioStream(...).withVideoStream(...).build());
mVideoView.play();
mVideoView.pause();
```
An HDR video, one whose frames are HLG or PQ, plays in HDR from Android 14 on a display that can
show it, and the window is in HDR colour mode while it does. It is drawn as an SDR video is, so
the view and its parents clip, turn and mirror it as before. While the view or a parent is faded,
or the window is translucent, it plays tone-mapped, exactly as before, and so it does before
Android 14.

VideoView and MediaView answer Space or K (play and pause), J and L (ten seconds back and forward),
the arrows (five seconds), M (mute) and the media keys while they have focus, and a headset's or
remote's media keys while they play.

### Pictures
Three views show pictures. None of them ever decodes a picture whole: each holds a bounded amount
of memory however large the picture is. In Compose they are LargeImage, Panorama and Photosphere.

LargeImageView shows any picture, a DNG included, and zooms in until its own pixels show: pinch or
double-tap to zoom, drag or fling to pan. PanoramaView shows a panorama as a strip filling the
view's height, and one that goes all the way round has no ends. PhotosphereView shows a photo
sphere from the inside, to drag, fling and pinch around; a partial sphere is shown where it was
taken and the rest left black.
```java
mLargeImageView.setUri(uri);     // or setFile(file)
mPanoramaView.setUri(uri);
mPhotosphereView.setUri(uri);
mPhotosphereView.setGyroscopeEnabled(true); // where isGyroscopeAvailable()
mPhotosphereView.setImageLoadListener(new ImageLoadListener() {
  @Override public void onImageLoaded() { ... }
  @Override public void onImageFailed() { ... }
});
```
```kotlin
LargeImage(uri = uri, onFailed = { ... })
Panorama(uri = uri)
Photosphere(uri = uri, gyroscope = true)
```

### Any media
MediaView shows whatever a file turns out to be, worked out from its contents: a picture to zoom
into, a panorama to pan along, a photo sphere to look around, a video, a motion photo whose clip
plays while it is held, a 360° video, a recording, or an animated picture. A tap plays and pauses;
a thin line along the bottom shows how far it has played. HDR pictures and videos, 360° videos
included, show in HDR where the screen can.
```java
mMediaView.setUri(uri);                  // or setFile(file)
mMediaView.setMediaListener(new MediaListener() {
  @Override public void onMediaLoaded(int type) { ... }  // MediaView.PHOTOSPHERE, VIDEO, ...
  @Override public void onMediaFailed() { ... }
});
mMediaView.setMediaType(MediaView.PANORAMA);  // to show it as something else
mMediaView.setScaleType(ImageView.ScaleType.CENTER_CROP);  // fill the view, as a thumbnail does
mMediaView.setLooping(true);
mMediaView.setVolume(0.5f);
```
```kotlin
Media(uri = uri, onLoaded = { type -> ... })
```
It places what it shows as an ImageView places a picture, by `android:scaleType` or
`setScaleType`: `fitCenter`, the default, shows all of it, and `centerCrop` fills the view. A
picture can still be pinched out to all of it. `mediaLooping` and `mediaVolume` set looping and
volume from a layout. The line and the tap and hold can each be turned off, and the line
restyled, with the MediaView attributes or setters; it draws no text. A file it can't show calls
`onMediaFailed` and shows a small struck-out picture in its place: `errorPlaceholder` or
`setErrorPlaceholder` swaps it for a drawable of your own, `@null` removes it, and in Compose
`Media` takes `showError = false`.

What shows depends on what the device decodes:

| | Shows on |
|---|---|
| JPEG, PNG, WebP, GIF, BMP | every version |
| Animated GIF and PNG | every version |
| Animated WebP, HEIF and HEIC | Android 9 and newer |
| AVIF, and animated AVIF | Android 12 and newer |
| DNG | Android 7.0 and newer; before that, the preview it carries, if any |
| DNG 1.7 whose raw image is JPEG XL, as ProRAW and Expert RAW can write | with the [JPEG XL add-on](#jpeg-xl), developed from the raw where it is larger than the previews the file carries, and otherwise as the largest preview, a JPEG XL one included; without it, as the largest JPEG preview; not shown if it has neither |
| Other camera raws (CR2, CR3, NEF, ARW, RAF, ORF, RW2) | every version, as the largest JPEG the camera embedded, which for some cameras is smaller than the photo |
| Ultra HDR and other gain maps, in HDR | Android 14 and newer; before that, as an ordinary picture |
| HDR pictures without a gain map (10-bit HEIF and AVIF in HLG or PQ, PNG with cICP), in HDR | Android 14 and newer; before that, tone-mapped |
| HLG and PQ videos, in HDR | Android 14 and newer, on a screen that shows HDR; 360° videos on a GPU that samples 10-bit frames |
| Videos and sound | the codecs the device has; 10-bit, Dolby Vision and AV1 vary the most. A video none of them decodes fails rather than playing its sound over nothing |
| H.264 video, as most phones record it | Baseline on every version; High where the device has a decoder for it, which the decoders Android 5.1 and older come with are not |
| JPEG XL | with the [JPEG XL add-on](#jpeg-xl), Android 5.0 and newer, in HDR on Android 14 and newer; without it, not shown |
| TIFF, AVI | not shown |

### JPEG XL
MediaView shows JPEG XL, and PictureEditor edits it, with an add-on. It is a separate artifact
because it carries a native decoder, which an app that never shows JPEG XL shouldn't have to ship.
Add it beside camera-view, at the same version:
```groovy
dependencies {
  implementation 'com.xlythe:camera-view:3.4.1'
  implementation 'com.xlythe:camera-view-jxl:3.4.1'
}
```
There is nothing to call. The picture shows upright, in HDR where the device can, and its
metadata reads and writes through MediaTags as any other format's. The add-on needs minSdk 21.

It also develops a DNG whose raw image is JPEG XL, as Apple ProRAW and Samsung Expert RAW can
write, where the raw is larger than the previews the file carries. The lens shading, distortion,
vignetting and hot pixels the file describes are corrected, the colours come out with the camera
profile's look, and LargeImageView pans and zooms it at full resolution, a piece at a time.

It adds one native library for each ABI the app ships. An app bundle delivers each device only
its own:

| ABI | Adds |
|---|---|
| arm64-v8a | 2.0 MB |
| armeabi-v7a | 0.8 MB |
| x86_64 | 1.6 MB |
| x86 | 1.4 MB |

Without the add-on, a JPEG XL fails cleanly: MediaView calls `onMediaFailed` and shows its error
placeholder, and PictureEditor calls `onFailure`. MediaTags still reads and writes its metadata.

The decoder is built from libjxl, Highway, Brotli and skcms, under BSD-3-Clause, MIT and Apache-2.0
licences. Their notices are in the add-on's classes under `META-INF/camera-view-jxl/`, for your
app's open source licences screen.


Editing and export
-----------------
The editors write an edited copy of a picture or a video, leaving the original alone and keeping
its metadata. The editing Views are separate pieces you lay out as you like, so your editing screen
looks like the rest of your app.

### Editing pictures
PictureEditor writes an edited copy of a picture. Describe the changes with PictureEdits: a
perspective, a quarter turn, flips, a straightening, a crop, a colour matrix, a Look, and a drawing
or stickers to lay over it. A Look comes out as LookFilter showed it live. It can write JPEG, PNG,
WebP, and HEIF or AVIF where the device has an encoder for them.
```java
PictureEditor editor = new PictureEditor(context, uri, output, new PictureEdits.Builder()
    .setRotationDegrees(90)
    .setCrop(new RectF(0.1f, 0.1f, 0.9f, 0.9f))
    .setColorMatrix(ColorMatrix.sepia())
    .build());
editor.setOutputFormat(PictureEditor.FORMAT_JPEG);
editor.setOnPictureEditedListener(listener);
editor.start();
```
A page or a card photographed at an angle is squared up by its four corners, and comes out in
the proportions it really has. setDocumentCleanup whitens its paper and darkens its text, as a
scanner would.
```java
new PictureEdits.Builder().setPerspective(corners).setDocumentCleanup(true).build();
```
setFaceMask paints a face mask onto the faces in a picture already taken, as applyFaceMask does
live. It needs MediaPipe and the model too, and the editor reports onFailure without them.
```java
new PictureEdits.Builder().setFaceMask(mask).build();
```
A still from a video is the frame on screen at a moment, at full resolution, with the video's
metadata, edited as a picture.
```java
new PictureEditor(context, videoUri, positionMillis, output, new PictureEdits.Builder().build())
    .start();
```

### Editing views
Views edit a picture on screen, each a piece to lay out as you like. CropView crops, turns, flips,
straightens and squares up. Its frame snaps to the edges of a page or card, a screenshot's bars, and
common proportions. It draws the filter and overlay of the edits it is given over the picture, so
the frame crops what will be saved. FilterStripView offers filters as thumbnails of the picture.
DrawingView is drawn on with a pen, a finger or a mouse, and BrushPanelView picks its brush.
OverlayView places stickers, animated ones included, and text. EditHistory gives them one undo.
None of the views draws text; each takes its colours from the theme.
```java
EditHistory history = new EditHistory();
history.attach(mCropView);
history.attach(mFilterStrip);
history.attach(mDrawingView);
history.attach(mOverlayView);

mCropView.setPicture(preview);           // the picture, upright, at about the screen's size
mCropView.fitDocument();                 // square up a page it found, if it found one
mOverlayView.addImage(stickerUri, "image/gif", null);

PictureEdits edits = new PictureEdits.Builder(mCropView.getEdits())
    .setColorMatrix(mFilterStrip.getColorMatrix())
    .setOverlay(mOverlayView.toBitmap(width, height, 0, mDrawingView.getDrawing()))
    .build();
```
```kotlin
Crop(picture = preview, onEditsChanged = { edits = it })
FilterStrip(picture = preview, onFilterSelected = { _, _, matrix -> colors = matrix })
DrawingSurface(onDrawingChanged = { drawing = it })
Overlays(canvasWidth = width, canvasHeight = height)
val file = editPicture(context, uri, output, edits)
```

### Selecting objects
SelectionView lets the user tap an object in a picture or draw a loop around it, and ObjectSelector
picks it out: a mask the size of the picture, and a cutout at its bounds with everything around it
transparent. The objects are the people the background segmenter finds, each separately. A loop
around anything else cuts out what it encloses. What happens next, such as filling the hole or
lifting the cutout into OverlayView, is up to your app. ObjectSelector blocks, so call it off the
main thread. On the core build it needs `com.google.mlkit:segmentation-selfie` in your own
dependencies.
```java
ObjectSelector selector = new ObjectSelector(picture);
mSelectionView.setCanvasSize(picture.getWidth(), picture.getHeight());
mSelectionView.setOnSelectListener(new SelectionView.OnSelectListener() {
  @Override public void onTap(float x, float y) {
    executor.execute(() -> show(selector.selectAt(x, y)));
  }

  @Override public void onLoop(float[] loop) {
    executor.execute(() -> show(selector.selectWithin(loop)));
  }
});
// show() posts to the main thread: mSelectionView.setSelection(selection), null included, then use
// selection.getMask(), selection.getCutout() and selection.getBounds().
```
```kotlin
ObjectSelection(canvasWidth = width, canvasHeight = height, selection = selection,
    onTap = { x, y -> scope.launch(Dispatchers.Default) { selection = selector.selectAt(x, y) } })
```
To select any object rather than people, add MediaPipe and its interactive segmentation model, as
listed under [Where to Download](#where-to-download), or pass the model's file. Then build the
selector with a Context. It needs API 24, and without MediaPipe or the model it selects people as
above.
```java
ObjectSelector selector = new ObjectSelector(context, picture);
```
To find every subject rather than people (pets, things and people, each apart even where they
touch), add ML Kit's subject segmentation, as listed under Where to Download. `selectSubjects()`
takes them all with no tap or loop, so the app can show them and let the user tap the one they
want, which `selectAt` then picks out. Until Google Play services has its model, the subjects are
the people the background segmenter finds.
```java
executor.execute(() -> show(selector.selectSubjects()));
```

### Editing videos
VideoEditor changes a video that has already been recorded - trimming it, cropping, scaling and
rotating the frames, and removing or replacing the audio - and writes the result to a second file,
leaving the recording alone. Describe the changes with VideoEdits, in which a crop is a fraction of
the recorded frame and a rotation is clockwise, as the camera reports it.
```java
VideoEditor editor = new VideoEditor(context, recording, clip, new VideoEdits.Builder()
    .setTimeRangeMs(1000, 4000)
    .setCrop(new RectF(0.1f, 0.1f, 0.9f, 0.9f))
    .setOutputHeight(720)
    .setRotationDegrees(90)
    .setAudioSource(music)
    .build());
editor.setOnVideoEditedListener(listener);
editor.start();
```
The listener is called on the main thread, with onVideoEdited(File) or onFailure(). An export can be
abandoned while it runs, and reports nothing when it is.
```java
editor.cancel();
```
It also joins recordings, fading each into the next or cutting, plays them faster or slower with
voices kept at their pitch, and mixes music under the recorded sound. Stickers and text from an
OverlayView are drawn over the video, each for its own time, and move by keyframes: where an item
is, how large, how turned and how opaque at a moment, eased between.
```java
Overlay caption = new Overlay.Builder(mOverlayView.getOverlays().get(0))
    .setTimeRangeMillis(1000, 4000)
    .setKeyframes(Arrays.asList(
        new Keyframe.Builder(0).setCenter(100, 900).setOpacity(0).build(),
        new Keyframe.Builder(500).setCenter(540, 900).setOpacity(1)
            .setEasing(Keyframe.EASING_OUT).build()))
    .build();

new VideoEdits.Builder()
    .addClip(secondRecording, 0, VideoEdits.UNSET_TIME_MS)
    .setCrossfadeMs(500)
    .setSpeed(1.5f)
    .setBackgroundMusic(music, 0.3f)
    .setOverlays(Collections.singletonList(caption), width, height)
    .build();
```
Over a playing or scrubbed video, tell the OverlayView the moment the player is at. It shows each
item where it stands then, and lets the user set keyframes: the chosen item's diamond keys it
where it is, and once it has a keyframe, moving it keys it at that moment. Easings are linear,
cubic in, out or in-out, or a spring.
```java
mOverlayView.setTime(player.getCurrentPosition(), TimeUnit.MILLISECONDS);
```
A video can be steadied: the shake is taken out and the intended movement kept, with each frame
cropped by 5% on every side.
```java
new VideoEdits.Builder().setStabilized(true).build();
```
A recording from CameraView is steadied from the camera's motion recorded with it. A video
without that motion, such as one from another camera app, is steadied from its own frames
instead. The motion between frames is measured in the picture, which is less exact: a subject
moving across most of the frame is taken for the camera. The clip is read through once before
the export starts, so the export takes a few times as long.

The edited video keeps the recording's codec where it can. Ask for another, one of
getSupportedVideoCodecs, or a bit rate, and it is re-encoded: into HEVC, say, or smaller to share.
Where this device has no encoder for the codec asked, it writes one it has, and the listener's
onVideoEdited(File, VideoCodec) says which.
```java
new VideoEdits.Builder()
    .setVideoCodec(CameraView.VideoCodec.HEVC)
    .setVideoBitRate(4_000_000)
    .build();
```
The recorded voice can be pitched up or down, and turned into a robot, an echo or a phone call,
keeping its pace.
```java
new VideoEdits.Builder()
    .setPitch(1.5f)
    .setVoice(CameraView.VOICE_ROBOT)
    .build();
```
The same AudioProcessor changes an export's sound, once the clips are joined and any music is
mixed in.
```java
new VideoEdits.Builder().setAudioProcessor(noiseGate).build();
```


Captions
-----------------
Captions come two ways: written beside a recording as a subtitle file, from cues you give or from
what was said, or live, as a conversation happens.

### Captioning a recording
Captions writes subtitles for a recording as a SubRip (`.srt`) or WebVTT (`.vtt`) file beside it,
with the recording's name, which is where players look for them. The recording itself isn't
changed, and a viewer can turn the captions off. Cues can be added in any order, and may overlap.
```java
Captions captions = new Captions.Builder()
    .addCue(0, 2400, "Happy birthday!")
    .addCue(2400, 5100, "Make a wish.")
    .build();
// On a worker thread. holiday.mp4 gets holiday.srt.
captions.write(Captions.sidecarFor(recording, CaptionFormat.SUB_RIP), CaptionFormat.SUB_RIP);
```
SpeechTranscriber writes the cues from what was said in a recording, with the device's own speech
recognizer; isSupported says whether there is one. From Android 14 each caption starts as its first
word is said; before that, within a few seconds of it. The on-device recognizer is used, or the
default one when the on-device one lacks the language.
```java
SpeechTranscriber transcriber = new SpeechTranscriber(context, recording);
transcriber.setLanguage(Locale.US);
transcriber.setOnTranscribedListener(new SpeechTranscriber.OnTranscribedListener() {
    @Override
    public void onTranscribed(Captions captions) {
        // Write them on a worker thread.
    }

    @Override
    public void onFailed(int error) {
        // ERROR_NO_SPEECH, ERROR_LANGUAGE_UNAVAILABLE, ...
    }
});
transcriber.start();
```
A recording filed in the gallery is transcribed from its Uri instead. The listener is called on the
main thread, and onProgress says how far through the recording it has got. A transcription can be
abandoned while it runs, and reports nothing when it is.
```java
transcriber.cancel();
```

### Live captions
LiveCaptions captions a conversation as it happens, and can translate each line, for two people who
don't share a language. Words arrive while the sentence is still being spoken, so the same line is
reported again as more of it is heard, as it settles (isFinal), and when its translation arrives.
Show each line by its index, replacing what was shown for that index.
```java
LiveCaptions captions = new LiveCaptions(context);
captions.setTranslationLanguage(Locale.JAPANESE);
captions.setOnLiveCaptionListener(new LiveCaptions.OnLiveCaptionListener() {
    @Override
    public void onLiveCaption(LiveCaption caption) {
        show(caption.getIndex(), caption.getText(), caption.getTranslation());
    }

    @Override
    public void onFailed(int error) {}
});
captions.start();
```
start() listens to the microphone, and captioning carries on through silences until stop(). To
caption audio the app has instead, such as the far side of a call, write it into the stream that
start(AudioFormat) returns, and close the stream when the audio ends.
```java
OutputStream farSide = captions.start(new AudioFormat.Builder()
    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    .setSampleRate(48000)
    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
    .build());
```
Translation runs on the device, with the languages its translation service has.
isTranslationSupported says whether it has a pair, and blocks, so ask on a worker thread.
getTranslationSettingsIntent opens the screen where the user downloads one. Without a pair, lines
arrive untranslated, and onTranslationAvailable(false) says so.


Metadata
-----------------
CameraView writes the usual metadata into every picture and video it saves, so there is nothing
more to do. That includes the light, the air's pressure, temperature and humidity, from whichever
of those sensors the phone has, how far above the horizon the lens pointed, and which way the lens
faced: from true north where the app holds a location permission, and otherwise from magnetic
north, which MediaTags.isHeadingMagnetic() says.

MediaTags reads and writes it afterwards, the same way for pictures, videos and sound: JPEG, PNG,
WebP, HEIF, AVIF, JPEG XL, GIF, DNG and TIFF, MP4, QuickTime, Matroska and WebM, MP3, AAC, FLAC,
Ogg and WAV. It works out the format from the file's own bytes. A camera's own raw format and AMR
are never written into: opened from a file, their changes go in an XMP sidecar beside it, as
Lightroom keeps them.
```java
MediaTags tags = MediaTags.open(file);    // or MediaTags.open(context, uri)
tags.setTitle("Harbour at dawn");
tags.setAuthor("A. Photographer");
tags.setLocation(null);                   // removes it
tags.setAmbientConditions(new AmbientConditions.Builder().setTemperature(21.5).setIlluminance(320).build());
tags.save();
```
Each setter returns false when the file cannot keep that field. A field the format has no place
of its own for is kept in the file's XMP. A Uri can be written where the app may write it: a
document it was granted write access to, or, from Android 10, a gallery item it saved itself.

It also says what the file is: a photo sphere or panorama, a motion photo and where its clip is,
an HDR picture's gain map or an HDR video's transfer, a 360° video, an animation, and the cover of
a recording. copyTo() carries what one file says onto another, whatever their formats.
```java
MediaTags.Panorama sphere = tags.getPanorama();
MediaTags.MotionPhoto motion = tags.getMotionPhoto();
boolean hdr = tags.getGainMap() != MediaTags.GAIN_MAP_NONE;
original.copyTo(MediaTags.open(edited));
```
Every video also records how the camera moved: its gyroscope and accelerometer readings, as the
Camera Motion Metadata track Street View reads, each on the video's own clock. An app that declares
`HIGH_SAMPLING_RATE_SENSORS` has them read as fast as the sensors go, rather than 200 times a
second.
```java
for (MediaTags.MotionSample sample : tags.getMotionSamples()) {
    if (sample.getType() == MediaTags.MotionSample.TYPE_GYROSCOPE) {
        double[] radiansPerSecond = sample.getValues();   // around the camera's x, y and z
    }
}
String camera = tags.getVideoTag(VideoMetadata.Tag.CAMERA_IDENTIFIER);   // "Back" or "Front"
String focalLength = tags.getVideoTag(VideoMetadata.Tag.CAMERA_FOCAL_LENGTH_35MM);
```
Each picture of a burst keeps the motion over its own exposure the same way: first a
`TYPE_EXPOSURE` sample with how long each row was exposed and how long the rolling shutter took,
then the readings from just before its first row to just after its last, timed from the first
row's exposure. The sharpest of a burst are those that turned least.
```java
for (MediaTags.MotionSample sample : MediaTags.open(burstPicture).getMotionSamples()) {
    long sinceExposureUs = sample.getTime(TimeUnit.MICROSECONDS);
}
```
Where the camera reports how far optical stabilisation moved its lens, every video records that
too, on the same clock, in pixels of the picture the video stores.
```java
for (MediaTags.LensShiftSample shift : tags.getLensShiftSamples()) {
    long timeUs = shift.getTime(TimeUnit.MICROSECONDS);
    float x = shift.getX();   // to the right; getY() is down
}
```
Any other Exif tag, MP4 tag or XMP property is there by name or number.
```java
tags.setExifTag(0xA4F0, Exif.TYPE_ASCII, "A tag from a later standard");
tags.setXmp("http://purl.org/dc/elements/1.1/", "source", "Scanned print");
```


Streaming
-----------------
A stream is the camera's audio and video as bytes, for you to send to another device however your
app talks to it. VideoView plays them on the other end, and so does Video in Compose.

Returns a stream of bytes for both audio and video channels. These bytes can then be played with VideoView.
```java
mCameraView.stream();
```
stream() takes parameters when the defaults do not suit the link you are sending over. A stream
can only be joined at a key frame, so a short interval is what makes one playable soon after it
is opened.
```java
mCameraView.stream(new VideoStream.Params.Builder()
    .setAudioEnabled(false)
    .setMaxSize(new Size(640, 480))
    .setBitRate(1_000_000)
    .setIFrameInterval(1)
    .setIsLossy(true)
    .build());
```
A stream runs until you close it, and closing the camera does not close it. When the app goes to
the background the video stops, since another app may want the camera, but the audio keeps
running, so a call carries on.

When the stream goes to another device, ask that device what it can play and pass the answer
along, and the audio is compressed into the best format the two share. Without it the audio is
sent uncompressed, which every version of the library plays, so two devices on different versions
still understand each other.
```java
// On the device that will play the stream. Send these bytes however your app asks the other
// device to start streaming.
byte[] capabilities = VideoStream.getPlaybackCapabilities();

// On the device with the camera.
VideoStream stream = mCameraView.stream(new VideoStream.Params.Builder()
    .setPlaybackCapabilities(capabilities)
    .setEchoCancellationEnabled(true)
    .setNoiseSuppressionEnabled(true)
    .setAutomaticGainControlEnabled(true)
    .build());
```
A lossy stream lowers its bit rate when whoever reads it falls behind and raises it again,
gradually, once they catch up. Below about 150kbps it sends fewer frames, and then smaller ones,
rather than blurrier ones. If your link confirms what arrived, report it and the stream notices a
slowdown sooner.
```java
stream.reportVideoReceived(totalBytesReceived);
```
A stream carries on through a lens switch: the new lens's picture follows in the same stream, at
the stream's size and the right way up, from a key frame, so whoever plays it goes on playing.
A stream sends the voice, pitch and audio processor the camera is set to as it starts, from the
input and in the direction it is set to, and takes its gain, mute, wind reduction and level listener
as they change (see [Sound](#sound)), as a recording does. It keeps its timing, so it stays in
step with the picture.

In Compose, pass the same parameters to `cameraController.stream(params)`.


License
-------

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

       http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.
