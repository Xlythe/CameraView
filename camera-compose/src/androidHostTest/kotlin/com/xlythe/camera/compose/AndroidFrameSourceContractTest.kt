package com.xlythe.camera.compose

import android.graphics.ImageFormat
import android.media.Image
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The frame contract on the Android bridge's frame path: YUV images of a phone's layout, padded
 * rows and U and V interleaved, through [cameraFrameOf] as camera-view's analyzer thread hands
 * them over. camera-view keeps only the newest image while its analyzer is busy, as
 * ImageReader's acquireLatestImage does, so this camera does too; the real camera's frames are
 * the device test's.
 */
internal class AndroidFrameSourceContractTest : FrameSourceContract() {
    override fun startCamera(): ContractCamera = PhoneCamera()

    /** A 640x480 back camera streaming one colour at 30 fps, held upright by a quarter turn. */
    private class PhoneCamera : ContractCamera {
        override val width = 640
        override val height = 480
        override val rotationDegrees = 90
        override val mirrored = false
        override val colour = Triple(200, 120, 40)
        override val framesPerSecond = 30

        /** Frames streamed so far. */
        private val count = AtomicInteger()

        override val streamed: Int
            get() = count.get()

        /** The newest image not yet analyzed. */
        private val newest = AtomicReference<Image?>()

        /** Whether the camera is closed. */
        @Volatile
        private var closed = false

        /** Streams frames, as the camera does. */
        private val camera = Thread {
            while (!closed) {
                newest.set(image(System.nanoTime()))
                count.incrementAndGet()
                Thread.sleep(1000L / framesPerSecond)
            }
        }.apply { isDaemon = true; start() }

        override val source = FrameSource { options, sink ->
            val reshaper = FrameReshaper(options)
            val copies = arrayOf(ByteArray(0), ByteArray(0), ByteArray(0))
            var stopped = false
            // camera-view's analyzer thread.
            val analyzer = Thread {
                while (!stopped && !closed) {
                    val image = newest.getAndSet(null)
                    if (image == null) {
                        Thread.sleep(2)
                        continue
                    }
                    sink.onFrame(cameraFrameOf(image, rotationDegrees, mirrored, reshaper) { i, size ->
                        if (copies[i].size < size) copies[i] = ByteArray(size)
                        copies[i]
                    })
                }
            }.apply { isDaemon = true; start() }
            AutoCloseable {
                stopped = true
                analyzer.join()
            }
        }

        override fun nowNanos(): Long = System.nanoTime()

        override fun close() {
            closed = true
            camera.join()
        }

        /** A frame of [colour] taken at [timestampNanos], as a phone's camera streams it. */
        private fun image(timestampNanos: Long): Image {
            val (r, g, b) = colour
            val luma = (0.299 * r + 0.587 * g + 0.114 * b).toInt().toByte()
            val cb = (-0.168736 * r - 0.331264 * g + 0.5 * b + 128).toInt().toByte()
            val cr = (0.5 * r - 0.418688 * g - 0.081312 * b + 128).toInt().toByte()
            val stride = width + PADDING
            val y = ByteBuffer.allocateDirect(stride * (height - 1) + width)
            for (i in 0 until y.capacity()) y.put(i, if (i % stride < width) luma else PAD)
            // U and V interleaved in one buffer, V first, as NV21: each plane a view of it.
            val chroma = ByteBuffer.allocateDirect(stride * (height / 2 - 1) + width)
            for (i in 0 until chroma.capacity()) {
                chroma.put(i, if (i % stride >= width) PAD else if (i % 2 == 0) cr else cb)
            }
            val v = chroma.duplicate().apply { limit(capacity() - 1) }.slice()
            val u = chroma.duplicate().apply { position(1) }.slice()
            val planes = arrayOf(plane(y, stride, 1), plane(u, stride, 2), plane(v, stride, 2))
            return mock(Image::class.java).also {
                `when`(it.format).thenReturn(ImageFormat.YUV_420_888)
                `when`(it.width).thenReturn(width)
                `when`(it.height).thenReturn(height)
                `when`(it.timestamp).thenReturn(timestampNanos)
                `when`(it.planes).thenReturn(planes)
            }
        }

        /** A plane over [buffer] with the given strides. */
        private fun plane(buffer: ByteBuffer, rowStride: Int, pixelStride: Int): Image.Plane =
            mock(Image.Plane::class.java).also {
                `when`(it.buffer).thenReturn(buffer)
                `when`(it.rowStride).thenReturn(rowStride)
                `when`(it.pixelStride).thenReturn(pixelStride)
            }

        private companion object {
            /** The junk after each row, as a phone's camera pads rows to its alignment. */
            const val PADDING = 64

            /** What the padding holds, which no sample is read from. */
            const val PAD: Byte = 0x55
        }
    }
}
