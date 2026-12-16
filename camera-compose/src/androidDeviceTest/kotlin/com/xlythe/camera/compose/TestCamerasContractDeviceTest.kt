package com.xlythe.camera.compose

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toOkioPath
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The shared capture contract on Android's test cameras, as an app's tests get them from
 * TestCameras, with no camera and no permission: the back test camera, its pictures encoded by
 * Bitmap.compress and its recordings by the device's H.264 encoder and MediaMuxer.
 */
@RunWith(AndroidJUnit4::class)
class TestCamerasContractDeviceTest : CaptureContract() {
    /** Where this run's captures are written, and deleted from. */
    private val folder =
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "test-cameras")

    /**
     * Each camera's pictures decode at its size, and a recording paused for half a second of two
     * holds the second and a half recorded, at its size.
     */
    @Test
    fun bothCamerasPicturesDecodeAndTheirRecordingsPlay() = withCamera {
        for (camera in session.cameras.value) {
            assertIs<CameraSessionState.Open>(session.open(camera.id))
            stream(300)
            for (format in listOf(PictureFormat.JPEG, PictureFormat.PNG)) {
                val path = file("${camera.id.value}.${format.mimeType.extension}")
                session.setPictureFormat(format)
                session.takePicture(MediaDestination.File(path))
                val bitmap = assertNotNull(BitmapFactory.decodeFile(path), path)
                assertEquals(640 to 480, bitmap.width to bitmap.height, path)
                bitmap.recycle()
            }

            val movie = file("${camera.id.value}.mp4")
            val recording = session.startRecording(
                MediaDestination.File(movie), RecordingOptions(audio = false))
            stream(1_000)
            recording.pause()
            stream(500)
            recording.resume()
            stream(500)
            recording.stop()
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(movie)
                fun read(key: Int) = retriever.extractMetadata(key)
                val millis = read(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
                val size = "${read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)}x" +
                    read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val frames = if (Build.VERSION.SDK_INT >= 28) {
                    read(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toInt()
                } else {
                    null
                }
                println("ANDROID test camera ${camera.facing}: $millis ms, $frames frames, $size")
                assertEquals("640x480", size)
                assertTrue(millis in 1_200L..1_900L, "$millis ms")
                frames?.let { assertTrue(it in 35..50, "$it frames") }
                assertNotNull(retriever.getFrameAtTime(millis * 500), "a frame halfway decodes")
            } finally {
                retriever.release()
            }
        }
    }

    override fun withCamera(test: suspend CaptureScene.() -> Unit) = runBlocking {
        folder.deleteRecursively()
        folder.mkdirs()
        val provider = SyntheticCameraProvider(AndroidSyntheticMedia, library = null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val cameraSession =
            CameraSession(provider, scope, io = MediaIo(temporaryDirectory = folder.toOkioPath()))
        try {
            val open = assertIs<CameraSessionState.Open>(
                cameraSession.open(provider.cameras.value.first().id))
            object : CaptureScene {
                override val session = cameraSession
                override val capabilities = open.capabilities
                override fun file(name: String): String = File(folder, name).path
                override suspend fun stream(millis: Long) = delay(millis)
            }.test()
        } finally {
            cameraSession.close()
            scope.cancel()
            provider.close()
            folder.deleteRecursively()
        }
    }
}
