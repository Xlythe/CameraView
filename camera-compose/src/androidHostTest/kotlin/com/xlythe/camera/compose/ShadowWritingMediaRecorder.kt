package com.xlythe.camera.compose

import android.media.MediaRecorder
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaRecorder
import java.io.File

/**
 * A recorder that writes [CONTENT] to its file as it starts, as a real one writes frames, so that
 * the file it leaves can be followed to where the session puts it.
 */
@Implements(MediaRecorder::class)
class ShadowWritingMediaRecorder : ShadowMediaRecorder() {
    @Implementation
    override fun start() {
        super.start()
        File(checkNotNull(outputPath)).writeBytes(CONTENT)
        started++
    }

    companion object {
        /** What every recorder writes. */
        val CONTENT = "not a video, but written by the recorder".toByteArray()

        /** How many recorders have started since [reset]. */
        @Volatile
        var started = 0

        /** Forgets the recorders started before. */
        fun reset() {
            started = 0
        }
    }
}
