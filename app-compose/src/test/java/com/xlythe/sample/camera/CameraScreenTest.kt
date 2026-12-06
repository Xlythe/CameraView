package com.xlythe.sample.camera

import com.xlythe.compose.camera.PhotoMode
import com.xlythe.view.camera.CameraView
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/** The camera's modes, timer, pro panel and settings sheet, as the View sample's tests have them. */
class CameraScreenTest {
    /**
     * Photo, Bracket, Video and Panorama are on every lens; Night and Portrait where it has them.
     */
    @Test
    fun eachLensOffersTheModesItHas() {
        assertEquals(listOf(CameraMode.PHOTO, CameraMode.BRACKET, CameraMode.VIDEO,
                CameraMode.PANORAMA),
            offeredModes(setOf(PhotoMode.NONE)))
        assertEquals(CameraMode.entries.toList(),
            offeredModes(setOf(PhotoMode.NONE, PhotoMode.NIGHT, PhotoMode.BACKGROUND_BLUR)))
    }

    /** The timer counts the photo modes down; Video, Panorama and Bracket start at the tap. */
    @Test
    fun onlyThePhotoModesCountDown() {
        assertEquals(listOf(CameraMode.NIGHT, CameraMode.PORTRAIT, CameraMode.PHOTO),
            CameraMode.entries.filter { it.countsDown })
    }

    /** The timer steps off, 3 seconds, 10 seconds and round to off, and anything else to off. */
    @Test
    fun theTimerStepsThroughItsDelays() {
        assertEquals(3_000L, nextTimerDelay(0))
        assertEquals(10_000L, nextTimerDelay(3_000))
        assertEquals(0L, nextTimerDelay(10_000))
        assertEquals(0L, nextTimerDelay(5_000))
    }

    /** A pro slider moves only through the stops the camera can take, from the nearest. */
    @Test
    fun proSlidersMoveThroughTheCamerasStops() {
        assertEquals(listOf(100, 125, 160, 200), stopsWithin(ISO_STOPS, 100, 200))
        assertEquals(listOf(1000, 500, 250), stopsWithin(SHUTTER_STOPS, 250, 1000))
        assertEquals(1, nearest(listOf(100, 200, 400), 250))
    }

    /** Pro values read as photographers write them. */
    @Test
    fun proValuesReadAsPhotographersWriteThem() {
        Locale.setDefault(Locale.US)
        assertEquals("0", formatEv(0, 1 / 3f))
        assertEquals("+0.7", formatEv(2, 1 / 3f))
        assertEquals("1/125", formatShutter(8_000_000))
        assertEquals("2s", formatShutter(2_000_000_000L))
        assertEquals("∞", formatDistance(0f))
        assertEquals("50cm", formatDistance(2f))
    }

    /** The settings sheet's frame rates are a short row, never #338's long list. */
    @Test
    fun theFrameRatesAreAutoAndTheCommonOnesTheCameraHas() {
        assertEquals(listOf(CameraView.VIDEO_FRAME_RATE_AUTO), offeredFrameRates(emptyList()))
        assertEquals(listOf(CameraView.VIDEO_FRAME_RATE_AUTO, 24, 30, 60),
            offeredFrameRates(listOf(15, 24, 30, 60, 120)))
    }
}
