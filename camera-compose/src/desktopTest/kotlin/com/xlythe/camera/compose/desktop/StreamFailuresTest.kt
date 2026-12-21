package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.PermissionStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The errors each OS's camera source reports, as the session hears them. The texts are the
 * sources' own: v4l2src's from errno, mfvideosrc's and ksvideosrc's with the HRESULT, and
 * avfvideosrc's.
 */
class StreamFailuresTest {
    @Test
    fun aBusyCameraIsInUseOnEveryOs() {
        val v4l2 = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_BUSY,
            "Device '/dev/video0' is busy", "v4l2_calls.c(679): gst_v4l2_open (): system error: Device or resource busy")
        val mf = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_FAILED,
            "Failed to start capture", "gstmfsourcereader.cpp: hr: 0xc00d3704, The hardware MFT failed to start streaming")
        val ks = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_OPEN_READ,
            "Failed to open device", "CreatePin failed: 0x80070020")

        for (error in listOf(v4l2, mf, ks)) {
            assertEquals(CameraFailure.InUse, StreamFailures.of(error, PermissionStatus.GRANTED), error.debug)
            assertFalse(StreamFailures.isTheSources(error, CameraFailure.InUse))
        }
    }

    @Test
    fun aRefusalIsPermissionDeniedAndAPolicysWhenTheSettingReadsGranted() {
        val avf = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_NOT_AUTHORIZED,
            "Device video access permission was denied", null)
        val v4l2 = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_OPEN_READ_WRITE,
            "Could not open device '/dev/video0' for reading and writing.",
            "v4l2_calls.c(637): gst_v4l2_open (): system error: Permission denied")
        val mf = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_FAILED,
            "Failed to activate source", "hr: 0x80070005, Access is denied.")

        for (error in listOf(avf, v4l2, mf)) {
            assertEquals(CameraFailure.PermissionDenied(PermissionStatus.DENIED),
                StreamFailures.of(error, PermissionStatus.DENIED))
            assertEquals(CameraFailure.PermissionDenied(PermissionStatus.RESTRICTED),
                StreamFailures.of(error, PermissionStatus.GRANTED))
        }
    }

    @Test
    fun aCameraThatWentIsDisconnected() {
        val v4l2 = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_READ,
            "Could not read from resource.", "system error: No such device")
        val mf = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_READ,
            "Failed to read sample", "hr: 0xc00d3e85")
        val gone = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_NOT_FOUND, "gone", null)

        for (error in listOf(v4l2, mf, gone)) {
            assertEquals(CameraFailure.Disconnected, StreamFailures.of(error, PermissionStatus.GRANTED))
        }
    }

    @Test
    fun anythingElseIsASystemErrorWithTheOsesCodeWhereItGaveOneAndAnotherSourceMayTry() {
        val mf = StreamError(StreamError.RESOURCE, StreamError.RESOURCE_SETTINGS,
            "Failed to set media type", "hr: 0xc00d5212")
        val negotiation = StreamError(StreamError.STREAM, 4, "Internal data stream error.",
            "streaming stopped, reason not-negotiated (-4)")

        assertEquals(CameraFailure.SystemError(0xc00d5212.toInt()), StreamFailures.of(mf, PermissionStatus.GRANTED))
        assertEquals(CameraFailure.SystemError(4), StreamFailures.of(negotiation, PermissionStatus.GRANTED))
        assertTrue(StreamFailures.isTheSources(mf, StreamFailures.of(mf, PermissionStatus.GRANTED)))
        assertTrue(StreamFailures.isTheSources(negotiation, StreamFailures.of(negotiation, PermissionStatus.GRANTED)))
    }

    @Test
    fun framesTheStreamCantTakeAreASystemErrorWhateverTheExceptionSays() {
        val skia = StreamError(StreamError.FRAMES, 0,
            "java.lang.UnsatisfiedLinkError: libskiko-linux-x64.so: libGL.so.1: cannot open shared object " +
                "file: No such file or directory", null)

        for (permission in PermissionStatus.entries) {
            assertEquals(CameraFailure.SystemError(0), StreamFailures.of(skia, permission))
        }
    }
}
