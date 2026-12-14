package com.xlythe.camera.compose

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.util.Range
import android.util.Rational
import android.util.Size
import android.util.SizeF
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.ShadowCameraManager
import org.robolectric.shadows.StreamConfigurationMapBuilder

/**
 * A phone's cameras in Robolectric's camera service, which camera-view's Camera2 backend opens
 * and streams from as it would a device's. The service's shadows leave a camera's
 * characteristics empty, so each is given what the backend reads to open it and lay its preview
 * out: which way it faces, how its sensor is mounted and the sizes it streams.
 */
internal object FakeCameras {
    /** The back camera's identifier in the camera service. */
    const val BACK_ID = "0"

    /** The front camera's. */
    const val FRONT_ID = "1"

    /** The back camera's exposure compensation range, in steps. */
    val EXPOSURE_RANGE: Range<Int> = Range(-12, 12)

    /** A sixth of a stop per step, so the range above is two stops either way. */
    val EXPOSURE_STEP = Rational(1, 6)

    /** The back camera's digital zoom, which the front camera lacks. */
    const val BACK_MAX_ZOOM = 4f

    /** The frame rates the back camera holds steady, and the range it slows into in the dark. */
    val BACK_FRAME_RATES = arrayOf(Range(15, 30), Range(30, 30), Range(60, 60))

    /**
     * JPEG's format inside the stream map, which keeps JPEG sizes against it and answers for
     * ImageFormat.JPEG from them.
     */
    private const val HAL_PIXEL_FORMAT_BLOB = 0x21

    /** The sizes each camera streams, 16:9 and 4:3 among them. */
    private val SIZES = listOf(Size(1920, 1080), Size(1440, 1080), Size(1280, 720), Size(640, 480))

    /**
     * A back camera on a sensor mounted a quarter turn from the display, that zooms and takes
     * exposure compensation, and a front camera mounted three quarter turns round, that does
     * neither.
     */
    fun addBackAndFront(context: Context) {
        add(context, BACK_ID, characteristics(CameraMetadata.LENS_FACING_BACK, 90).also {
            val shadow = Shadow.extract<ShadowCameraCharacteristics>(it)
            shadow.set(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, BACK_MAX_ZOOM)
            shadow.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, EXPOSURE_RANGE)
            shadow.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, EXPOSURE_STEP)
            shadow.set(
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, BACK_FRAME_RATES)
        })
        add(context, FRONT_ID, characteristics(CameraMetadata.LENS_FACING_FRONT, 270))
    }

    /** Registers [characteristics] as camera [id]. */
    fun add(context: Context, id: String, characteristics: CameraCharacteristics) {
        val manager = context.getSystemService(CameraManager::class.java)
        Shadow.extract<ShadowCameraManager>(manager).addCamera(id, characteristics)
    }

    /** What a plain camera facing [lensFacing], on a sensor mounted [sensorOrientation], reports. */
    fun characteristics(lensFacing: Int, sensorOrientation: Int): CameraCharacteristics {
        val characteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        val shadow = Shadow.extract<ShadowCameraCharacteristics>(characteristics)
        shadow.set(CameraCharacteristics.LENS_FACING, lensFacing)
        shadow.set(CameraCharacteristics.SENSOR_ORIENTATION, sensorOrientation)
        // No flash, so nothing here can fire one.
        shadow.set(CameraCharacteristics.FLASH_INFO_AVAILABLE, false)
        shadow.set(CameraCharacteristics.CONTROL_MAX_REGIONS_AF, 1)
        shadow.set(CameraCharacteristics.CONTROL_MAX_REGIONS_AE, 1)
        shadow.set(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM, 1f)
        shadow.set(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, Rect(0, 0, 4000, 3000))
        shadow.set(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, SizeF(5.76f, 4.29f))
        shadow.set(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, floatArrayOf(4.3f))
        shadow.set(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
            intArrayOf(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE))
        shadow.set(
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL,
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL)
        shadow.set(
            CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES,
            intArrayOf(CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF))
        shadow.set(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT, 0)
        shadow.set(
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE,
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN)
        val streams = StreamConfigurationMapBuilder.newBuilder()
        for (size in SIZES) {
            streams.addOutputSize(size)
            streams.addOutputSize(HAL_PIXEL_FORMAT_BLOB, size)
            streams.addOutputSize(ImageFormat.YUV_420_888, size)
        }
        shadow.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, streams.build())
        return characteristics
    }
}
