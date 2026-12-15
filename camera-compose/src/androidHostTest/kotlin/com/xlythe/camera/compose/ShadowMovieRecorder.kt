package com.xlythe.camera.compose

import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowMediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A recorder that writes the boxes an MP4 starts and ends with as it starts and stops, as a real
 * one writes a movie, and says its duration limit is reached once that much of the main looper's
 * time has passed, as a real one does. Robolectric's writes nothing and never reaches a limit.
 */
@Implements(MediaRecorder::class)
class ShadowMovieRecorder : ShadowMediaRecorder() {
    /** The recorder this stands in for, handed back as its limit is reached. */
    @RealObject
    private lateinit var realRecorder: MediaRecorder

    /** Says the limit is reached, once it's posted. */
    private val limitReached = Runnable {
        infoListener?.onInfo(realRecorder, MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED, 0)
    }

    /** The main looper's handler, which a real recorder's events arrive on. */
    private val main = Handler(Looper.getMainLooper())

    @Implementation
    override fun start() {
        super.start()
        File(checkNotNull(outputPath)).writeBytes(MOVIE)
        if (maxDuration > 0) main.postDelayed(limitReached, maxDuration.toLong())
    }

    @Implementation
    override fun stop() {
        main.removeCallbacks(limitReached)
        super.stop()
    }

    @Implementation
    override fun release() {
        main.removeCallbacks(limitReached)
        super.release()
    }

    private companion object {
        /** What every recording is: an ftyp box, room for frames, and an empty movie box. */
        val MOVIE: ByteArray = ByteArrayOutputStream().apply {
            box("ftyp", "isom".toByteArray() + ByteArray(4) + "isommp41".toByteArray())
            box("free", ByteArray(2_048))
            box("moov", ByteArray(0))
        }.toByteArray()

        /** Writes an ISO box of [type] holding [payload]. */
        fun ByteArrayOutputStream.box(type: String, payload: ByteArray) {
            val size = 8 + payload.size
            write(byteArrayOf(
                (size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(),
                size.toByte()))
            write(type.toByteArray())
            write(payload)
        }
    }
}
