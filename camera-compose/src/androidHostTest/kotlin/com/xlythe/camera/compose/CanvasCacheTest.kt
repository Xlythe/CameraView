package com.xlythe.camera.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The offscreen canvases a look drawn over a background grades through: one per size drawn, kept
 * while the preview, a recording and a picture take turns, and let go of once a size stops being
 * drawn, as the camera changes size, or all at once as the context goes.
 */
class CanvasCacheTest {
    /** Every canvas made, as its size. */
    private val made = mutableListOf<String>()

    /** Every canvas let go of, as its size. */
    private val released = mutableListOf<String>()

    /** Canvases named after their size. */
    private val cache = CanvasCache({ width, height -> "${width}x$height".also { made += it } }, { released += it })

    @Test
    fun eachSizeIsMadeOnceWhileItsDrawn() {
        repeat(10) {
            assertEquals("1920x1080", cache.take(1920, 1080))
            cache.drew()
            assertEquals("1280x720", cache.take(1280, 720))
            cache.drew()
        }
        assertEquals(listOf("1920x1080", "1280x720"), made)
        assertTrue(released.isEmpty())
        assertEquals(2, cache.size)
    }

    @Test
    fun theLeastLatelyDrawnGoesPastTheMost() {
        cache.take(1, 1)
        cache.take(2, 2)
        cache.take(3, 3)
        cache.take(1, 1)
        cache.take(4, 4)
        assertEquals(listOf("2x2"), released, "the least lately drawn")
        assertEquals(CanvasCache.MOST, cache.size)
    }

    @Test
    fun aSizeNoLongerDrawnIsLetGoOf() {
        // A picture's size, drawn once between preview frames.
        cache.take(4000, 3000)
        repeat(CanvasCache.IDLE_DRAWS.toInt() + 1) {
            cache.take(1920, 1080)
            cache.drew()
        }
        assertEquals(listOf("4000x3000"), released)
        assertEquals(1, cache.size)
    }

    @Test
    fun aNewContextForgetsEveryCanvasAndAStopLetsThemGo() {
        cache.take(1, 1)
        cache.take(2, 2)
        cache.forget()
        assertEquals(0, cache.size)
        assertTrue(released.isEmpty(), "the old context's canvases went with it")
        assertEquals("1x1", cache.take(1, 1))
        assertEquals(listOf("1x1", "2x2", "1x1"), made, "made again in the new one")
        cache.clear()
        assertEquals(listOf("1x1"), released)
        assertEquals(0, cache.size)
    }

    @Test
    fun aCanvasThatCantBeMadeIsNotKept() {
        val failing = CanvasCache<String>({ _, _ -> null }, { released += it })
        assertNull(failing.take(1, 1))
        assertEquals(0, failing.size)
        val same = CanvasCache({ _, _ -> Any() }, {})
        assertSame(same.take(5, 5), same.take(5, 5))
    }
}
