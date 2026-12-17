package com.xlythe.camera.compose

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Streams the microphone a recording uses, the camcorder's, through [AudioRecord]: 48 kHz mono,
 * stamped on [SystemClock.elapsedRealtimeNanos], the clock most cameras stamp their frames on.
 */
internal class AndroidMicrophone(
    /** Where the permission is checked. */
    private val context: Context,
) : MicrophoneSource {
    // The session streams only with the permission granted, which record() checks again.
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun start(sink: AudioSink, failed: (Throwable) -> Unit): AutoCloseable {
        val open = AtomicBoolean(true)
        val reader = thread(name = "camera.audio.stream", isDaemon = true) {
            val record = try {
                record()
            } catch (e: RuntimeException) {
                failed(e)
                return@thread
            }
            try {
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    failed(IllegalStateException("The microphone didn't start"))
                    return@thread
                }
                val buffer = ShortArray(SAMPLE_RATE * READ_MILLIS / 1000)
                var position = 0L
                while (open.get()) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read < 0) {
                        if (open.get()) failed(IllegalStateException("The microphone failed: $read"))
                        break
                    }
                    if (read == 0) continue
                    val samples = if (read == buffer.size) buffer else buffer.copyOf(read)
                    sink.onAudio(samples, SAMPLE_RATE, 1, timestampOf(record, position, read))
                    position += read
                }
            } finally {
                record.release()
            }
        }
        return AutoCloseable {
            open.set(false)
            reader.join(CLOSE_MILLIS)
        }
    }

    /** A recorder of the camcorder's microphone, where the app may record. */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun record(): AudioRecord {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("The microphone permission was revoked")
        }
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, SAMPLE_RATE / 5 * 2))
        } catch (e: SecurityException) {
            // The permission, which the system can take away at any moment.
            throw IllegalStateException("The microphone permission was revoked", e)
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("The microphone isn't available")
        }
        return record
    }

    /**
     * When the [count] samples just read, from [position] on, began: from the platform's own
     * stamp where it has one, and otherwise from now, less how long they last.
     */
    private fun timestampOf(record: AudioRecord, position: Long, count: Int): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val stamp = AudioTimestamp()
            if (record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                return stamp.nanoTime + (position - stamp.framePosition) * NANOS_PER_SECOND / SAMPLE_RATE
            }
        }
        return SystemClock.elapsedRealtimeNanos() - count * NANOS_PER_SECOND / SAMPLE_RATE
    }

    private companion object {
        /** The rate sound is captured at. */
        const val SAMPLE_RATE = 48_000

        /** How much sound each read takes, in milliseconds. */
        const val READ_MILLIS = 20

        /** How long a close waits for the reader to stop. */
        const val CLOSE_MILLIS = 2_000L

        /** Nanoseconds in a second. */
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
