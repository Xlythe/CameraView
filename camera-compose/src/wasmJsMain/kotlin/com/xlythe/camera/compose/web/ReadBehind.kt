package com.xlythe.camera.compose.web

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Reads frames behind the camera, as a detector must where the page's one thread can't wait for
 * its runtime: each read hands the frame over where the runtime is free, and returns what the
 * last frame it finished, [foundIn], held.
 *
 * [F] is a detector's copy of a frame, which it keeps while the runtime reads it, and [R] what
 * the runtime finds in one.
 */
internal class ReadBehind<F, R>(
    /** What's found before the first frame is done. */
    private var found: R,
    /** A new, empty copy of a frame. */
    private val newFrame: () -> F,
    /** Copies the second frame into the first. */
    private val copy: (F, F) -> Unit,
    /** What a frame holds, found by the runtime, which answers later. */
    private val findIn: suspend (F) -> R,
) {
    /** The frame being read. */
    private var reading = newFrame()

    /** The frame [found] was found in, once one is done. */
    var foundIn: F? = null
        private set

    /** Whether a frame is being read. */
    private var busy = false

    /** Whether this was closed. */
    private var closed = false

    /** What the last read failed with, which the next read throws. */
    private var failure: Throwable? = null

    /** Runs the reads, on the page's event loop. */
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /**
     * Hands [frame] over where nothing's being read, and returns what was last found.
     *
     * @throws IllegalStateException where the last frame handed over couldn't be read.
     */
    fun read(frame: F): R {
        failure?.let {
            failure = null
            throw IllegalStateException("The detector failed to read a frame", it)
        }
        if (!busy && !closed) {
            busy = true
            copy(reading, frame)
            scope.launch {
                try {
                    val result = findIn(reading)
                    if (!closed) {
                        val read = reading
                        reading = foundIn ?: newFrame()
                        foundIn = read
                        found = result
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    failure = e
                } finally {
                    busy = false
                }
            }
        }
        return found
    }

    /** Stops reading: a read under way is dropped, and later frames aren't read. */
    fun close() {
        closed = true
        scope.cancel()
    }
}
