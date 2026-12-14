package com.xlythe.compose.camera

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.xlythe.view.camera.AudioProcessor
import com.xlythe.view.camera.Bracket
import com.xlythe.view.camera.CameraError
import com.xlythe.view.camera.CameraLens
import com.xlythe.view.camera.CameraReadings
import com.xlythe.view.camera.CameraView
import com.xlythe.view.camera.CaptureResultsAccess
import com.xlythe.view.camera.CaptureResult
import com.xlythe.view.camera.Histogram
import com.xlythe.view.camera.Waveform
import com.xlythe.view.camera.Suggestion
import com.xlythe.view.camera.gl.FaceMask
import com.xlythe.view.camera.gl.FrameRenderer
import com.xlythe.view.camera.shadow.ShadowAvailableTextureView
import com.xlythe.view.camera.shadow.ShadowConcurrentCameraManager
import com.xlythe.view.camera.shadow.ShadowInjectableImageReader
import com.xlythe.view.camera.v2.Camera2Module
import com.xlythe.view.camera.v2.FakeCamera2
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Modifier

/**
 * Hoisted camera settings: saved across a recreation, pushed to the camera when they change, and
 * written back when the camera changes them itself.
 */
@RunWith(RobolectricTestRunner::class)
// At API 34 for the reason CameraComposableTest gives: Compose's own view needs a call the
// platform removed afterwards.
@Config(sdk = [34],
        shadows = [ShadowAvailableTextureView::class, ShadowInjectableImageReader::class])
class CameraSettingsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun setUp() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        FakeCamera2.addBackAndFrontCameras(RuntimeEnvironment.getApplication())
    }

    /** Every setting survives the activity being recreated, and the first values are set once. */
    @Suppress("DEPRECATION")
    @Test
    fun theSettingsSurviveRecreation() {
        val restoration = StateRestorationTester(compose)
        val inits = mutableIntStateOf(0)
        var settings: CameraSettings? = null
        restoration.setContent {
            settings = rememberCameraSettings {
                inits.intValue++
                lensFacing = LensFacing.FRONT
            }
        }
        val before = requireNotNull(settings)
        before.apply {
            quality = Quality.MAX
            flash = Flash.ON
            pinchToZoom = false
            maxVideoDuration = 15_000L
            maxVideoSize = 1_000_000L
            imageConfirmationEnabled = true
            videoConfirmationEnabled = true
            matchPreviewAspectRatioEnabled = false
            zoomRatio = 2.5f
            animateZoom = true
            exposureCompensation = -3
            torchEnabled = true
            colorSpace = ColorSpace.DISPLAY_P3
            pictureFormat = PictureFormat.RAW_JPEG
            dynamicRange = DynamicRange.HDR
            extension = Extension.NIGHT
            photoMode = PhotoMode.HDR
            pictureQuality = 80
            stabilizationEnabled = true
            lowLightBoostEnabled = true
            motionPhotoEnabled = true
            shutterSoundEnabled = false
            shutterSound = 42
            slowMotionFrameRate = 120
            gridEnabled = true
            levelEnabled = true
            gestures = setOf(Gesture.SWIPE_VERTICAL, Gesture.DOUBLE_TAP)
            captureDelayMillis = 10_000L
            timeLapseSpeed = 30
            barcodeHighlightEnabled = true
            whiteBalance = WhiteBalance.TUNGSTEN
            colorTemperature = 5600
            colorTint = -12
            iso = 800
            exposureTime = 8.milliseconds
            audioGain = -6f
            audioMuted = true
            windNoiseReductionEnabled = true
            stabilizationMode = StabilizationMode.OPTICAL
            noiseReduction = ProcessingLevel.OFF
            sharpening = ProcessingLevel.FAST
            exposureLocked = true
            whiteBalanceLocked = true
            focusLocked = true
            metering = Metering.SPOT
            zebraEnabled = true
            zebraThreshold = 0.7f
            zebraColor = Color(0xFF00FF00)
            falseColorEnabled = true
            videoFrameRate = 24
            videoCodec = VideoCodec.HEVC
            videoBitRate = 20_000_000
            timecodeEnabled = true
            focusDistance = 2.5f
            focusPeakingEnabled = true
            focusPeakingColor = Color(0xFFFF00FF)
            voice = CameraView.VOICE_ECHO
            pitch = 0.75f
            lens = CameraLens.of("0", "6", 2.74f, 7.9f, 5.6f)
            detections = Suggestion.BARCODE or Suggestion.DOCUMENT
            microphoneDirection = CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER
            locationTaggingEnabled = false
        }

        restoration.emulateSavedInstanceStateRestore()

        val after = requireNotNull(settings)
        assertNotSame("a new holder, restored from what was saved", before, after)
        assertEquals("the first values are set once, not on a restore", 1, inits.intValue)
        assertEquals(LensFacing.FRONT, after.lensFacing)
        assertEquals(Quality.MAX, after.quality)
        assertEquals(Flash.ON, after.flash)
        assertEquals(false, after.pinchToZoom)
        assertEquals(15_000L, after.maxVideoDuration)
        assertEquals(1_000_000L, after.maxVideoSize)
        assertEquals(true, after.imageConfirmationEnabled)
        assertEquals(true, after.videoConfirmationEnabled)
        assertEquals(false, after.matchPreviewAspectRatioEnabled)
        assertEquals(2.5f, after.zoomRatio)
        assertEquals(true, after.animateZoom)
        assertEquals(-3, after.exposureCompensation)
        assertEquals(true, after.torchEnabled)
        assertEquals(ColorSpace.DISPLAY_P3, after.colorSpace)
        assertEquals(PictureFormat.RAW_JPEG, after.pictureFormat)
        assertEquals(DynamicRange.HDR, after.dynamicRange)
        assertEquals(Extension.NIGHT, after.extension)
        assertEquals(PhotoMode.HDR, after.photoMode)
        assertEquals(80, after.pictureQuality)
        assertEquals(true, after.stabilizationEnabled)
        assertEquals(true, after.lowLightBoostEnabled)
        assertEquals(true, after.motionPhotoEnabled)
        assertEquals(false, after.shutterSoundEnabled)
        assertEquals(42, after.shutterSound)
        assertEquals(120, after.slowMotionFrameRate)
        assertEquals(true, after.gridEnabled)
        assertEquals(true, after.levelEnabled)
        assertEquals(setOf(Gesture.SWIPE_VERTICAL, Gesture.DOUBLE_TAP), after.gestures)
        assertEquals(10_000L, after.captureDelayMillis)
        assertEquals(-6f, after.audioGain)
        assertEquals(true, after.audioMuted)
        assertEquals(true, after.windNoiseReductionEnabled)
        assertEquals(true, after.exposureLocked)
        assertEquals(true, after.whiteBalanceLocked)
        assertEquals(true, after.focusLocked)
        assertEquals(Metering.SPOT, after.metering)
        assertEquals(true, after.zebraEnabled)
        assertEquals(0.7f, after.zebraThreshold)
        assertEquals(Color(0xFF00FF00), after.zebraColor)
        assertEquals(true, after.falseColorEnabled)
        assertEquals(24, after.videoFrameRate)
        assertEquals(VideoCodec.HEVC, after.videoCodec)
        assertEquals(20_000_000, after.videoBitRate)
        assertEquals(true, after.timecodeEnabled)
        assertEquals(2.5f, after.focusDistance)
        assertEquals(true, after.focusPeakingEnabled)
        assertEquals(Color(0xFFFF00FF), after.focusPeakingColor)
        assertEquals(30, after.timeLapseSpeed)
        assertEquals(true, after.barcodeHighlightEnabled)
        assertEquals(Suggestion.BARCODE or Suggestion.DOCUMENT, after.detections)
        assertEquals(StabilizationMode.OPTICAL, after.stabilizationMode)
        assertEquals(ProcessingLevel.OFF, after.noiseReduction)
        assertEquals(ProcessingLevel.FAST, after.sharpening)
        assertEquals(CameraLens.of("0", "6", 2.74f, 7.9f, 5.6f), after.lens)
        assertEquals(WhiteBalance.TUNGSTEN, after.whiteBalance)
        assertEquals(5600, after.colorTemperature)
        assertEquals(-12, after.colorTint)
        assertEquals(800, after.iso)
        assertEquals(8.milliseconds, after.exposureTime)
        assertEquals(CameraView.VOICE_ECHO, after.voice)
        assertEquals(0.75f, after.pitch)
        assertEquals(CameraView.MICROPHONE_DIRECTION_AWAY_FROM_USER, after.microphoneDirection)
        assertEquals(false, after.locationTaggingEnabled)
    }

    /** Location tagging reaches the camera when it is turned off, and back on. */
    @Test
    fun locationTaggingReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertTrue("on by default", camera.isLocationTaggingEnabled)

        settings.locationTaggingEnabled = false
        compose.waitForIdle()
        assertFalse(camera.isLocationTaggingEnabled)

        settings.locationTaggingEnabled = true
        compose.waitForIdle()
        assertTrue(camera.isLocationTaggingEnabled)
    }

    /** The microphone direction reaches the camera when it changes, and back again. */
    @Test
    fun theMicrophoneDirectionReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertEquals(CameraView.MICROPHONE_DIRECTION_CAMERA, camera.microphoneDirection)

        settings.microphoneDirection = CameraView.MICROPHONE_DIRECTION_TOWARDS_USER
        compose.waitForIdle()
        assertEquals(CameraView.MICROPHONE_DIRECTION_TOWARDS_USER, camera.microphoneDirection)

        settings.microphoneDirection = CameraView.MICROPHONE_DIRECTION_CAMERA
        compose.waitForIdle()
        assertEquals(CameraView.MICROPHONE_DIRECTION_CAMERA, camera.microphoneDirection)
    }

    /** The voice and pitch reach the camera when they change. */
    @Test
    fun theVoiceReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertEquals(CameraView.VOICE_NONE, camera.voice)
        assertEquals(1f, camera.pitch)

        settings.voice = CameraView.VOICE_ROBOT
        settings.pitch = 1.5f
        compose.waitForIdle()

        assertEquals(CameraView.VOICE_ROBOT, camera.voice)
        assertEquals(1.5f, camera.pitch)
    }

    /** The audio processor reaches the camera when it changes, and goes again with null. */
    @Test
    fun theAudioProcessorReachesTheCamera() {
        val first = AudioProcessor { _, _, _ -> }
        val second = AudioProcessor { _, _, _ -> }
        val processor = mutableStateOf<AudioProcessor?>(first)
        compose.setContent {
            Camera(settings = rememberCameraSettings(), audioProcessor = processor.value)
        }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertSame(first, camera.audioProcessor)

        processor.value = second
        compose.waitForIdle()
        assertSame(second, camera.audioProcessor)

        processor.value = null
        compose.waitForIdle()
        assertNull(camera.audioProcessor)
    }

    /** The white balance reaches the camera, and a null temperature hands it back to the preset. */
    @Test
    fun theWhiteBalanceReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.WhiteBalance.AUTO, requireCameraView().whiteBalance)

        settings.whiteBalance = WhiteBalance.DAYLIGHT
        settings.colorTemperature = 3200
        settings.colorTint = 20
        compose.waitForIdle()

        assertEquals(CameraView.WhiteBalance.DAYLIGHT, requireCameraView().whiteBalance)
        assertEquals(3200, requireCameraView().colorTemperature)
        assertEquals(20, requireCameraView().colorTint)

        settings.colorTemperature = null
        compose.waitForIdle()

        assertEquals(CameraView.COLOR_TEMPERATURE_AUTO, requireCameraView().colorTemperature)
    }

    /** The state Camera publishes offers the camera's own white balance presets, as the view does. */
    @Test
    fun theStateOffersTheCamerasWhiteBalances() {
        FakeCamera2.setCharacteristic(RuntimeEnvironment.getApplication(), FakeCamera2.BACK_ID,
            CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, intArrayOf(
                CameraMetadata.CONTROL_AWB_MODE_AUTO,
                CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
                CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT))
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(settings = rememberCameraSettings(), controller = controller)
        }
        val offered = setOf(WhiteBalance.AUTO, WhiteBalance.DAYLIGHT, WhiteBalance.TUNGSTEN)

        awaitUntil { controller.state?.supportedWhiteBalances == offered }

        val camera = requireCameraView()
        val state = controller.state!!
        assertEquals(camera.isColorTemperatureSupported, state.isColorTemperatureSupported)
        assertEquals(camera.minColorTemperature, state.minColorTemperature)
        assertEquals(camera.maxColorTemperature, state.maxColorTemperature)
    }

    /** HEIF, added after the other formats, is saved by name and comes back as HEIF. */
    @Test
    fun aHeifPictureFormatSurvivesRestoration() {
        val restoration = StateRestorationTester(compose)
        var settings: CameraSettings? = null
        restoration.setContent { settings = rememberCameraSettings() }
        settings!!.pictureFormat = PictureFormat.HEIF

        restoration.emulateSavedInstanceStateRestore()

        assertEquals(PictureFormat.HEIF, settings!!.pictureFormat)
    }

    /**
     * The sound settings reach the camera when they change, and an onAudioLevel callback
     * installs the view's level listener, which a null one takes away again.
     */
    @Test
    fun theSoundSettingsReachTheCamera() {
        val settings = CameraSettings()
        val metering = mutableStateOf(false)
        compose.setContent {
            Camera(settings = settings,
                onAudioLevel = if (metering.value) ({ _: Float, _: Float -> }) else null)
        }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertEquals(0f, camera.audioGain)
        assertFalse(camera.isAudioMuted)
        assertFalse(camera.isWindNoiseReductionEnabled)

        settings.audioGain = 12f
        settings.audioMuted = true
        settings.windNoiseReductionEnabled = true
        metering.value = true
        compose.waitForIdle()

        assertEquals(12f, camera.audioGain)
        assertTrue(camera.isAudioMuted)
        assertTrue(camera.isWindNoiseReductionEnabled)
        assertNotNull(ReflectionHelpers.getField<Any?>(
            ReflectionHelpers.getField<Any>(camera, "mProAudio"), "mLevelListener"))

        metering.value = false
        compose.waitForIdle()
        assertNull(ReflectionHelpers.getField<Any?>(
            ReflectionHelpers.getField<Any>(camera, "mProAudio"), "mLevelListener"))
    }

    /** The locks and the metering reach the camera when they change, and let go again. */
    @Test
    fun theLocksAndMeteringReachTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertFalse(requireCameraView().isExposureLocked)
        assertEquals(CameraView.Metering.MATRIX, requireCameraView().metering)

        settings.exposureLocked = true
        settings.whiteBalanceLocked = true
        settings.focusLocked = true
        settings.metering = Metering.CENTER_WEIGHTED
        compose.waitForIdle()

        assertTrue(requireCameraView().isExposureLocked)
        assertTrue(requireCameraView().isWhiteBalanceLocked)
        assertTrue(requireCameraView().isFocusLocked)
        assertEquals(CameraView.Metering.CENTER_WEIGHTED, requireCameraView().metering)

        settings.exposureLocked = false
        settings.whiteBalanceLocked = false
        settings.focusLocked = false
        compose.waitForIdle()

        assertFalse(requireCameraView().isExposureLocked)
        assertFalse(requireCameraView().isWhiteBalanceLocked)
        assertFalse(requireCameraView().isFocusLocked)
    }

    /** The aspect ratio, added after the other settings, is saved by name and reaches the view. */
    @Test
    fun theAspectRatioSurvivesRestorationAndReachesTheCamera() {
        val restoration = StateRestorationTester(compose)
        var settings: CameraSettings? = null
        restoration.setContent {
            settings = rememberCameraSettings()
            Camera(settings = settings!!)
        }
        settings!!.aspectRatio = AspectRatio.RATIO_4_3
        compose.waitForIdle()
        assertEquals(CameraView.AspectRatio.RATIO_4_3, requireCameraView().aspectRatio)

        restoration.emulateSavedInstanceStateRestore()

        assertEquals(AspectRatio.RATIO_4_3, settings!!.aspectRatio)
    }

    /** Unset nullables are saved as unset, so a restored camera still leaves them to the camera. */
    @Test
    fun unsetSettingsStayUnset() {
        val restoration = StateRestorationTester(compose)
        var settings: CameraSettings? = null
        restoration.setContent { settings = rememberCameraSettings() }

        restoration.emulateSavedInstanceStateRestore()

        assertNull(settings!!.zoomRatio)
        assertNull(settings!!.maxVideoDuration)
        assertNull(settings!!.maxVideoSize)
        assertEquals("no gesture is on unless asked for", emptySet<Gesture>(), settings!!.gestures)
        assertEquals("captures are taken at once unless delayed", 0L, settings!!.captureDelayMillis)
        assertEquals("nothing is noticed unless asked for", 0, settings!!.detections)
        assertNull("stabilization follows its switch", settings!!.stabilizationMode)
        assertEquals(ProcessingLevel.AUTO, settings!!.noiseReduction)
        assertEquals(ProcessingLevel.AUTO, settings!!.sharpening)
        assertEquals("zebras use the theme's colour unless given one", Color.Unspecified,
            settings!!.zebraColor)
        assertEquals(CameraSettings.DEFAULT_ZEBRA_THRESHOLD, settings!!.zebraThreshold)
        assertEquals("the camera's own frame rate", 0, settings!!.videoFrameRate)
        assertEquals(VideoCodec.AUTO, settings!!.videoCodec)
        assertEquals("the camera's own bit rate", 0, settings!!.videoBitRate)
        assertFalse("no timecode unless asked for", settings!!.timecodeEnabled)
        assertNull(settings!!.focusDistance)
        assertEquals("the theme's colour unless asked for", Color.Unspecified,
            settings!!.focusPeakingColor)
        assertNull("the camera switches lenses unless one is picked", settings!!.lens)
        assertNull(settings!!.colorTemperature)
        assertEquals(CameraView.ISO_AUTO, settings!!.iso)
        assertNull(settings!!.exposureTime)
    }

    /**
     * The ISO and exposure time reach the camera when they change, and back to auto leaves
     * exposure to it again.
     */
    @Test
    fun theExposureReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.ISO_AUTO, requireCameraView().iso)

        settings.iso = 400
        settings.exposureTime = 10.milliseconds
        compose.waitForIdle()

        assertEquals(400, requireCameraView().iso)
        assertEquals(10_000_000L, requireCameraView().getExposureTime(TimeUnit.NANOSECONDS))

        settings.iso = CameraView.ISO_AUTO
        settings.exposureTime = null
        compose.waitForIdle()

        assertEquals(CameraView.ISO_AUTO, requireCameraView().iso)
        assertEquals(CameraView.EXPOSURE_TIME_AUTO,
                requireCameraView().getExposureTime(TimeUnit.NANOSECONDS))
    }

    /**
     * The camera's readings reach onReadings, from the one listener the view keeps while the
     * caller listens, and stop once it no longer does.
     */
    @Test
    fun theReadingsReachOnReadings() {
        val settings = CameraSettings()
        val listening = mutableStateOf(true)
        val heard = mutableListOf<Int>()
        compose.setContent {
            Camera(settings = settings,
                    onReadings = if (listening.value) { readings -> heard.add(readings.iso) }
                    else null)
        }
        awaitUntil { requireCameraView().isOpen }

        deliverReadings(requireCameraView())
        compose.waitForIdle()
        assertEquals(listOf(320), heard)

        listening.value = false
        compose.waitForIdle()
        heard.clear()
        deliverReadings(requireCameraView())
        compose.waitForIdle()
        assertTrue("no readings once the caller stops listening", heard.isEmpty())
    }

    /**
     * Zebras and false colour are off unless asked for and reach the camera when they change,
     * with the zebras' threshold and colour; an unspecified colour hands it back to the view.
     */
    @Test
    fun theExposureOverlaysReachTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertFalse(camera.isZebraEnabled)
        assertFalse(camera.isFalseColorEnabled)

        settings.zebraEnabled = true
        settings.falseColorEnabled = true
        settings.zebraThreshold = 0.7f
        settings.zebraColor = Color(0xFF00FF00)
        compose.waitForIdle()

        assertTrue(camera.isZebraEnabled)
        assertTrue(camera.isFalseColorEnabled)
        assertEquals(0.7f, ReflectionHelpers.getField<Float>(camera, "mZebraSettingsThreshold"))
        assertEquals(0xFF00FF00.toInt(),
            ReflectionHelpers.getField<Int>(camera, "mZebraSettingsColor"))

        settings.zebraColor = Color.Unspecified
        settings.falseColorEnabled = false
        compose.waitForIdle()

        assertTrue(camera.isZebraEnabled)
        assertFalse(camera.isFalseColorEnabled)
        assertEquals(ReflectionHelpers.getStaticField<Int>(CameraView::class.java, "UNSET_COLOR"),
            ReflectionHelpers.getField<Int>(camera, "mZebraSettingsColor"))
    }

    /**
     * A histogram or waveform callback installs the view's listener, which is what starts the
     * counting, and the view has none while the callback is null.
     */
    @Test
    fun theScopesListenOnlyWhileACallbackIsGiven() {
        val listening = mutableStateOf(false)
        compose.setContent {
            Camera(
                settings = rememberCameraSettings(),
                onHistogram = if (listening.value) ({ _: Histogram -> }) else null,
                onWaveform = if (listening.value) ({ _: Waveform -> }) else null,
            )
        }
        compose.waitForIdle()
        val camera = requireCameraView()
        assertNull(ReflectionHelpers.getField<Any?>(camera, "mOnHistogramListener"))
        assertNull(ReflectionHelpers.getField<Any?>(camera, "mOnWaveformListener"))

        listening.value = true
        compose.waitForIdle()

        assertNotNull(ReflectionHelpers.getField<Any?>(camera, "mOnHistogramListener"))
        assertNotNull(ReflectionHelpers.getField<Any?>(camera, "mOnWaveformListener"))

        listening.value = false
        compose.waitForIdle()

        assertNull(ReflectionHelpers.getField<Any?>(camera, "mOnHistogramListener"))
        assertNull(ReflectionHelpers.getField<Any?>(camera, "mOnWaveformListener"))
    }

    /** The video format reaches the camera when it changes, and back to its own again. */
    @Test
    fun theVideoFormatReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.VIDEO_FRAME_RATE_AUTO, requireCameraView().videoFrameRate)
        assertEquals(CameraView.VideoCodec.AUTO, requireCameraView().videoCodec)
        assertEquals(CameraView.VIDEO_BIT_RATE_AUTO, requireCameraView().videoBitRate)
        assertFalse(requireCameraView().isTimecodeEnabled)

        settings.videoFrameRate = 60
        settings.videoCodec = VideoCodec.AV1
        settings.videoBitRate = 40_000_000
        settings.timecodeEnabled = true
        compose.waitForIdle()

        assertEquals(60, requireCameraView().videoFrameRate)
        assertEquals(CameraView.VideoCodec.AV1, requireCameraView().videoCodec)
        assertEquals(40_000_000, requireCameraView().videoBitRate)
        assertTrue(requireCameraView().isTimecodeEnabled)

        settings.videoFrameRate = 0
        settings.videoCodec = VideoCodec.AUTO
        settings.videoBitRate = 0
        settings.timecodeEnabled = false
        compose.waitForIdle()

        assertEquals(CameraView.VIDEO_FRAME_RATE_AUTO, requireCameraView().videoFrameRate)
        assertEquals(CameraView.VideoCodec.AUTO, requireCameraView().videoCodec)
        assertEquals(CameraView.VIDEO_BIT_RATE_AUTO, requireCameraView().videoBitRate)
        assertFalse(requireCameraView().isTimecodeEnabled)
    }

    /**
     * The photo mode in the settings reaches the camera. The deprecated extension asks for its
     * mode through the camera's own processing, and a photo mode takes its place.
     */
    @Suppress("DEPRECATION")
    @Test
    fun thePhotoModeReachesTheCamera() {
        val settings = CameraSettings().apply { photoMode = PhotoMode.NIGHT }
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.PhotoMode.NIGHT, requireCameraView().photoMode)

        settings.photoMode = PhotoMode.NONE
        settings.extension = Extension.BOKEH
        compose.waitForIdle()
        assertEquals(CameraView.PhotoMode.BACKGROUND_BLUR, requireCameraView().photoMode)
        assertEquals(CameraView.Extension.BOKEH, requireCameraView().extension)

        settings.photoMode = PhotoMode.HDR
        compose.waitForIdle()
        assertEquals("a photo mode takes the extension's place",
                CameraView.PhotoMode.HDR, requireCameraView().photoMode)

        settings.photoMode = PhotoMode.NONE
        settings.extension = Extension.NONE
        compose.waitForIdle()
        assertEquals(CameraView.PhotoMode.NONE, requireCameraView().photoMode)
    }

    /**
     * The peaking colour in the settings reaches the overlay that marks the edges, and unset
     * gives it the theme's back. The view has no public colour setter: the settings reach it
     * through the library's own call.
     */
    @Test
    fun theFocusPeakingColorReachesTheOverlay() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        val themeColor = peakingColor()

        settings.focusPeakingColor = Color(0xFF00FF00)
        compose.waitForIdle()
        assertEquals(0xFF00FF00.toInt(), peakingColor())

        settings.focusPeakingColor = Color.Unspecified
        compose.waitForIdle()
        assertEquals(themeColor, peakingColor())
    }

    /** The colour the focus peaking overlay marks edges in, read from the overlay itself. */
    private fun peakingColor(): Int {
        val view = requireCameraView()
        val peaking = (0 until view.childCount).map { view.getChildAt(it) }
            .first { it.javaClass.simpleName == "FocusPeaking" }
        val getter = peaking.javaClass.getDeclaredMethod("getColor")
        getter.isAccessible = true
        return getter.invoke(peaking) as Int
    }

    /** The focus distance and peaking reach the camera, and null hands focus back to it. */
    @Test
    fun theFocusReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.FOCUS_DISTANCE_AUTO, requireCameraView().focusDistance)
        assertFalse(requireCameraView().isFocusPeakingEnabled)

        settings.focusDistance = 3f
        settings.focusPeakingEnabled = true
        compose.waitForIdle()

        assertEquals(3f, requireCameraView().focusDistance)
        assertTrue(requireCameraView().isFocusPeakingEnabled)

        settings.focusDistance = null
        compose.waitForIdle()

        assertEquals(CameraView.FOCUS_DISTANCE_AUTO, requireCameraView().focusDistance)
    }

    /**
     * Detections in the settings reach the camera, and what it notices comes back through
     * onSuggestions, starting with nothing in view.
     */
    @Test
    fun detectionsReachTheCameraAndSuggestionsComeBack() {
        val settings = CameraSettings()
        val heard = mutableListOf<List<Suggestion>>()
        compose.setContent { Camera(settings = settings, onSuggestions = { heard += it }) }
        awaitUntil { requireCameraView().isOpen }
        assertEquals(0, requireCameraView().detections)

        settings.detections = Suggestion.DOCUMENT
        compose.waitForIdle()

        assertEquals(Suggestion.DOCUMENT, requireCameraView().detections)
        awaitUntil { heard.isNotEmpty() }
        assertEquals("the list starts empty", emptyList<Suggestion>(), heard.first())

        settings.detections = 0
        compose.waitForIdle()
        assertEquals(0, requireCameraView().detections)
    }

    /** The grid and the level are off unless asked for, and reach the camera when they change. */
    @Test
    fun theGridAndLevelReachTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertFalse(requireCameraView().isGridEnabled)
        assertFalse(requireCameraView().isLevelEnabled)

        settings.gridEnabled = true
        settings.levelEnabled = true
        compose.waitForIdle()

        assertTrue(requireCameraView().isGridEnabled)
        assertTrue(requireCameraView().isLevelEnabled)

        settings.gridEnabled = false
        compose.waitForIdle()

        assertFalse(requireCameraView().isGridEnabled)
        assertTrue(requireCameraView().isLevelEnabled)
    }

    /**
     * The gestures in the settings reach the camera, and one finished on the preview comes back
     * through onGesture, where switching the lens is the controller's toggleCamera.
     */
    @Test
    fun aGestureInTheSettingsIsReported() {
        val settings = CameraSettings().apply { gestures = setOf(Gesture.SWIPE_VERTICAL) }
        val heard = mutableListOf<Gesture>()
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(settings = settings, controller = controller, onGesture = { gesture ->
                heard.add(gesture)
                controller.toggleCamera()
            })
        }
        awaitUntil { controller.state != null }
        val camera = requireCameraView()
        assertTrue(camera.isGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL))
        assertFalse(camera.isGestureEnabled(CameraView.Gesture.DOUBLE_TAP))

        swipeUp(camera)

        assertEquals(listOf(Gesture.SWIPE_VERTICAL), heard)
        assertEquals(LensFacing.FRONT, settings.lensFacing)
        assertEquals(CameraView.LensFacing.FRONT, camera.lensFacing)

        settings.gestures = emptySet()
        compose.waitForIdle()
        assertFalse("a gesture taken out of the settings is turned off",
                camera.isGestureEnabled(CameraView.Gesture.SWIPE_VERTICAL))
        swipeUp(camera)
        assertEquals(listOf(Gesture.SWIPE_VERTICAL), heard)
    }

    /**
     * The delay in the settings reaches the camera. A picture through the remembered controller
     * counts down, telling onCountdown, and the controller's cancelCapture stops it, telling
     * onCountdownCancelled.
     */
    @Test
    fun aDelayedPictureCountsDownAndTheControllerCancelsIt() {
        val settings = CameraSettings().apply { captureDelayMillis = 3_000L }
        val counted = mutableListOf<Long>()
        var cancelled = 0
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(
                settings = settings,
                controller = controller,
                onCountdown = { counted.add(it) },
                onCountdownCancelled = { cancelled++ },
            )
        }
        awaitUntil { controller.state != null }
        assertEquals(3_000L, requireCameraView().captureDelay)

        compose.runOnUiThread { controller.takePicture(File("delayed.jpg")) }
        compose.waitForIdle()
        assertEquals(3_000L, counted.first())

        compose.runOnUiThread { controller.cancelCapture() }
        compose.waitForIdle()
        assertEquals(1, cancelled)

        settings.captureDelayMillis = 0L
        compose.waitForIdle()
        assertEquals(0L, requireCameraView().captureDelay)
    }

    /**
     * The stabilization mode and the processing levels reach the camera, and a mode set back to
     * null hands stabilization back to its switch, even where the switch itself is unchanged.
     */
    @Test
    fun stabilizationModeAndProcessingReachTheCamera() {
        val application = RuntimeEnvironment.getApplication()
        FakeCamera2.addExposureAndStabilization(application, FakeCamera2.BACK_ID)
        val every = intArrayOf(CameraMetadata.NOISE_REDUCTION_MODE_OFF,
            CameraMetadata.NOISE_REDUCTION_MODE_FAST, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
            CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES, every)
        FakeCamera2.setCharacteristic(application, FakeCamera2.BACK_ID,
            CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, every)
        val settings = CameraSettings().apply { stabilizationEnabled = true }
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.StabilizationMode.PREVIEW, requireCameraView().stabilizationMode)
        assertEquals(CameraView.ProcessingLevel.AUTO, requireCameraView().noiseReduction)

        settings.stabilizationMode = StabilizationMode.OPTICAL
        settings.noiseReduction = ProcessingLevel.OFF
        settings.sharpening = ProcessingLevel.HIGH_QUALITY
        compose.waitForIdle()

        assertEquals(CameraView.StabilizationMode.OPTICAL, requireCameraView().stabilizationMode)
        assertEquals(CameraView.ProcessingLevel.OFF, requireCameraView().noiseReduction)
        assertEquals(CameraView.ProcessingLevel.HIGH_QUALITY, requireCameraView().sharpening)

        settings.stabilizationMode = null
        compose.waitForIdle()

        assertTrue(requireCameraView().isStabilizationEnabled)
        assertEquals("back to the best available", CameraView.StabilizationMode.PREVIEW,
            requireCameraView().stabilizationMode)
    }

    /** A setting changed after the camera shows reaches the camera. */
    @Test
    fun aChangedSettingReachesTheCamera() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        compose.waitForIdle()
        assertEquals(CameraView.Flash.AUTO, requireCameraView().flash)

        settings.flash = Flash.OFF
        settings.lensFacing = LensFacing.FRONT
        settings.timeLapseSpeed = 30
        settings.barcodeHighlightEnabled = true
        compose.waitForIdle()

        assertEquals(CameraView.Flash.OFF, requireCameraView().flash)
        assertEquals(CameraView.LensFacing.FRONT, requireCameraView().lensFacing)
        assertEquals(30, requireCameraView().timeLapseSpeed)
        assertTrue(requireCameraView().isBarcodeHighlightEnabled)
    }

    /**
     * The controller exists before the camera does, publishes what the camera can do once it is
     * open, and switches the lens in the settings, which the camera then follows.
     */
    @Test
    fun theControllerTogglesTheLensInTheSettings() {
        val settings = CameraSettings()
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(settings = settings, controller = controller)
        }
        awaitUntil { controller.state != null }
        assertTrue(controller.state!!.hasFrontFacingCamera)

        controller.toggleCamera()
        compose.waitForIdle()

        assertEquals(LensFacing.FRONT, settings.lensFacing)
        assertEquals(CameraView.LensFacing.FRONT, requireCameraView().lensFacing)
    }

    /** A zoom the camera reports, as a pinch does, is written back into the settings. */
    @Test
    fun aPinchedZoomIsWrittenBack() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        awaitUntil { requireCameraView().isOpen }
        val view = requireCameraView()
        val ratio = view.maxZoomRatio.coerceAtMost(2f)

        // What a pinch does: the view zooms, and tells its listener.
        view.setZoomRatio(ratio)
        compose.waitForIdle()

        assertEquals(view.zoomRatio, settings.zoomRatio!!, 0.01f)
    }

    /**
     * Each step of a pinch is written back into the settings, which runs the camera's update
     * again. The session survives it: only a setting that changed reaches the camera, where a
     * quality pushed again would rebuild the session on every step.
     */
    @Test
    fun aPinchKeepsTheSession() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        awaitUntil { requireCameraView().isOpen && activeSession() != null }
        val view = requireCameraView()
        val session = activeSession()

        view.setZoomRatio(2f)
        compose.waitForIdle()
        ShadowLooper.idleMainLooper()

        assertEquals("the pinch was written back", 2f, settings.zoomRatio!!, 0.01f)
        assertSame("a step of the pinch rebuilt the session", session, activeSession())
    }

    /** A setting the session is built around still rebuilds it when it does change. */
    @Test
    fun aChangedQualityRebuildsTheSession() {
        val settings = CameraSettings()
        compose.setContent { Camera(settings = settings) }
        awaitUntil { requireCameraView().isOpen && activeSession() != null }
        val session = activeSession()

        settings.quality = Quality.LOW
        compose.waitForIdle()
        awaitUntil { activeSession() != null }

        assertEquals(CameraView.Quality.LOW, requireCameraView().quality)
        assertNotSame("the session carries the quality", session, activeSession())
    }

    /**
     * The volume keys and the hold action, asked of the controller before the camera shows it, as
     * an app asks once at the start, reach the camera once it binds.
     */
    @Test
    fun keySettingsAskedBeforeTheCameraReachIt() {
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            controller.setVolumeKeysEnabled(true)
            controller.setKeyHoldAction(KeyHoldAction.BURST)
            Camera(controller = controller)
        }
        awaitUntil { requireCameraView().isOpen }
        compose.waitForIdle()

        assertTrue(requireCameraView().isVolumeKeysEnabled)
        assertEquals(CameraView.KeyHoldAction.BURST, requireCameraView().keyHoldAction)
    }

    /** Calls before any camera shows the controller are dropped, and say so, rather than throw. */
    @Test
    fun anUnboundControllerDropsItsCalls() {
        lateinit var controller: CameraController
        compose.setContent { controller = rememberCameraController() }
        compose.waitForIdle()

        controller.takePicture(File("unused.jpg"))
        var finished = -1
        controller.startBurst(3, onFinished = { finished = it })
        val picture = runBlocking { controller.capturePicture() }

        assertNull(controller.state)
        assertEquals("a burst that cannot start finishes with none", 0, finished)
        assertTrue("a picture that cannot start is called off, not left waiting",
            (picture as CaptureResult.Failure).error is CameraError.Cancelled)

        var bracketed = -1
        controller.takeBracket(Bracket.exposure(-1f, 1f), onFinished = { bracketed = it })
        assertEquals("so does a bracket", 0, bracketed)
    }

    /** A bracket asked of the controller reaches the camera showing it, which takes its steps. */
    @Test
    fun aBracketReachesTheCamera() {
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(settings = rememberCameraSettings(), controller = controller)
        }
        awaitUntil { requireCameraView().isOpen }
        var finished = -1

        controller.takeBracket(Bracket.focus(1f), onFinished = { finished = it })
        compose.waitForIdle()

        assertEquals("the fake camera does not focus by hand, and says so", 0, finished)
    }

    /**
     * The hoisted controller promises no lens switch during a recording before a camera shows it,
     * and defers a toggle during one to the camera showing it.
     */
    @Test
    fun theHoistedControllerDefersAToggleDuringARecording() {
        lateinit var controller: CameraController
        val shown = mutableStateOf(false)
        compose.setContent {
            controller = rememberCameraController()
            if (shown.value) Camera(controller = controller)
        }
        compose.waitForIdle()
        assertFalse(controller.isLensSwitchWhileRecordingSupported())

        shown.value = true
        compose.waitForIdle()
        controller.startRecording()
        compose.waitForIdle()
        assertFalse(controller.isLensSwitchWhileRecordingSupported())
        controller.toggleCamera()
        compose.waitForIdle()
        assertTrue(requireCameraView().isRecording)
        assertEquals(CameraView.LensFacing.BACK, requireCameraView().lensFacing)

        controller.stopRecording()
        // The recording is filed and reported off the main thread before the switch.
        CaptureResultsAccess.idleUntil({ compose.waitForIdle() }) {
            requireCameraView().lensFacing == CameraView.LensFacing.FRONT
        }
        assertEquals(CameraView.LensFacing.FRONT, requireCameraView().lensFacing)
    }

    /** The controller answers for the camera showing it, and promises nothing before one does. */
    @Test
    @Config(shadows = [ShadowConcurrentCameraManager::class])
    fun theControllerSaysWhichLensCanStreamBesideIt() {
        ShadowConcurrentCameraManager.setConcurrentCameraIds(
            FakeCamera2.BACK_ID, FakeCamera2.FRONT_ID)
        try {
            lateinit var controller: CameraController
            val shown = mutableStateOf(false)
            compose.setContent {
                controller = rememberCameraController()
                if (shown.value) Camera(controller = controller)
            }
            compose.waitForIdle()
            assertFalse(controller.canStreamWith(LensFacing.FRONT))

            shown.value = true
            compose.waitForIdle()

            assertTrue(controller.canStreamWith(LensFacing.FRONT))
            assertFalse(controller.canStreamWith(LensFacing.BACK))
        } finally {
            // Robolectric runs no resetter for a shadow named in a test's own @Config.
            ShadowConcurrentCameraManager.reset()
        }
    }

    /**
     * A face mask goes through the remembered controller to the camera. Without the landmarker's
     * model, which a unit test does not have, it is refused and the renderer stays; null, which
     * clears a mask, is taken, which only the camera answers.
     */
    @Test
    fun aFaceMaskGoesThroughTheRememberedController() {
        val renderer = FrameRenderer { false }
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(controller = controller, frameRenderer = renderer)
        }
        awaitUntil { controller.state != null }
        val mask = FaceMask(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))

        assertFalse("no face model here", controller.applyFaceMask(mask))
        compose.waitForIdle()
        assertSame(renderer, requireCameraView().frameRenderer)

        assertTrue("null clears, with or without a mask shown", controller.applyFaceMask(null))
        compose.waitForIdle()
        assertSame(renderer, requireCameraView().frameRenderer)
        assertFalse(requireCameraView().isShowingFaceMask)
    }

    /**
     * The remembered controller pauses and resumes a recording, and the state Camera publishes
     * through it says so.
     */
    @Test
    fun theRememberedControllerPausesAndResumesARecording() {
        lateinit var controller: CameraController
        compose.setContent {
            controller = rememberCameraController()
            Camera(settings = rememberCameraSettings(), controller = controller)
        }
        awaitUntil { controller.state != null }
        assertEquals(true, controller.state?.isRecordingPauseSupported)
        controller.startRecording()
        compose.waitForIdle()

        controller.pauseRecording()
        compose.waitForIdle()
        assertTrue(requireCameraView().isRecordingPaused)
        assertEquals(true, controller.state?.isRecordingPaused)

        controller.resumeRecording()
        compose.waitForIdle()
        assertFalse(requireCameraView().isRecordingPaused)
        assertEquals(false, controller.state?.isRecordingPaused)
        controller.stopRecording()
        compose.waitForIdle()
    }

    /** A controller from elsewhere, such as a test's fake, still shows a camera run by settings. */
    @Test
    fun anotherControllerStillShowsTheCamera() {
        val settings = CameraSettings().apply { flash = Flash.ON }
        val fake = object : CameraController by rememberlessController() {}
        compose.setContent { Camera(settings = settings, controller = fake) }
        compose.waitForIdle()

        assertEquals(CameraView.Flash.ON, requireCameraView().flash)
        assertNull(fake.state)
    }

    /**
     * Every member of [CameraController] reaches the camera the remembered controller is bound
     * to, so a member added to the interface with a default body cannot answer for itself here.
     */
    @Test
    fun theRememberedControllerForwardsEveryMember() {
        val camera = Mockito.mock(CameraController::class.java)
        val hoisted = HoistedCameraController()
        hoisted.bound.value = camera
        val members = CameraController::class.java.methods.filter { member ->
            !Modifier.isStatic(member.modifiers) && !member.isSynthetic &&
                // What the camera can do is published to the controller, not asked of it.
                member.name != "getState"
        }

        for (member in members) {
            member.invoke(hoisted, *member.parameterTypes.map(::standIn).toTypedArray())
        }

        val forwarded = Mockito.mockingDetails(camera).invocations
            .map { it.method.name to it.method.parameterTypes.toList() }
            .toSet()
        for (member in members) {
            assertTrue("${member.name} is not forwarded",
                member.name to member.parameterTypes.toList() in forwarded)
        }
    }

    /** An argument of [type] for a call whose arguments the test does not read. */
    private fun standIn(type: Class<*>): Any = when {
        // The primitive's zero, read out of a new array of one.
        type.isPrimitive -> ReflectArray.get(ReflectArray.newInstance(type, 1), 0)!!
        type.isArray -> ReflectArray.newInstance(type.componentType!!, 0)
        type.isEnum -> type.enumConstants!!.first()
        type == File::class.java -> File("unused")
        type == Rect::class.java -> Rect()
        type == KeyEvent::class.java -> KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CAMERA)
        else -> Mockito.mock(type)
    }

    /**
     * A swipe 400 pixels up, as a finger draws one: past a tenth of any height the view can have
     * in this window, and handed straight to the view, so wherever it was laid out.
     */
    private fun swipeUp(camera: CameraView) {
        val down = SystemClock.uptimeMillis()
        val x = 100f
        val fromY = 450f
        val toY = 50f
        val events = listOf(
            MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, fromY, 0),
            MotionEvent.obtain(down, down + 50, MotionEvent.ACTION_MOVE, x, (fromY + toY) / 2, 0),
            MotionEvent.obtain(down, down + 100, MotionEvent.ACTION_UP, x, toY, 0),
        )
        for (event in events) {
            camera.onTouchEvent(event)
            event.recycle()
        }
        compose.waitForIdle()
    }

    /** A controller to delegate a fake to, never bound to a camera. */
    private fun rememberlessController(): CameraController = HoistedCameraController()

    /** What a backend does with a frame's readings: hands them to the view. */
    private fun deliverReadings(view: CameraView) {
        val method = CameraView::class.java.getDeclaredMethod("onCameraReadings",
                CameraReadings::class.java)
        method.isAccessible = true
        val constructor = CameraReadings::class.java.getDeclaredConstructor(Int::class.java,
                Long::class.java, Float::class.java, Int::class.java)
        constructor.isAccessible = true
        method.invoke(view, constructor.newInstance(320, 16_666_667L, 2f, 5000))
    }

    private fun requireCameraView(): CameraView {
        val found = findCameraView(compose.activity.window.decorView)
        assertNotNull("the composable should have added a CameraView", found)
        return found!!
    }

    private fun findCameraView(view: View): CameraView? {
        if (view is CameraView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findCameraView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    /** The Camera2 session the camera runs, or null between sessions. */
    private fun activeSession(): Any? {
        val moduleField = CameraView::class.java.getDeclaredField("mCameraModule")
        moduleField.isAccessible = true
        val module = moduleField.get(requireCameraView())
        val sessionField = Camera2Module::class.java.getDeclaredField("mActiveSession")
        sessionField.isAccessible = true
        return sessionField.get(module)
    }

    private fun awaitUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!done() && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
        assertTrue("timed out", done())
    }
}
