package com.xlythe.compose.camera

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.xlythe.view.camera.Barcode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [barcodes], collected the way a screen collects it: it scans while the camera is open and the
 * flow is collected, enters the scanner again when the camera opens again, and exits it when the
 * collection ends.
 */
@RunWith(RobolectricTestRunner::class)
// API 34: Compose's own view calls an InputManager method the platform removed afterwards.
@Config(sdk = [34])
class CameraFlowsTest {
    @get:Rule
    val compose = createComposeRule()

    /** A controller that publishes its state and records what the scanner was asked. */
    private class ScanningController(
        base: CameraController = mock(CameraController::class.java),
    ) : CameraController by base {
        var published by mutableStateOf<CameraState?>(null)
        override val state: CameraState? get() = published

        val entered = mutableListOf<IntArray>()
        var exits = 0
        var listener: ((List<Barcode>) -> Unit)? = null

        override fun enterBarcodeScanner(listener: (List<Barcode>) -> Unit,
                @Barcode.Format vararg formats: Int) {
            entered.add(formats.copyOf())
            this.listener = listener
        }

        override fun exitBarcodeScanner() {
            exits++
            listener = null
        }
    }

    @Test
    fun scanningWaitsForTheCameraToOpen() {
        val controller = ScanningController()
        compose.setContent {
            LaunchedEffect(Unit) { controller.barcodes(Barcode.Format.QR_CODE).collect {} }
        }
        compose.waitForIdle()
        assertEquals("nothing to scan while the camera is closed", 0, controller.entered.size)

        controller.published = CameraState()
        compose.waitForIdle()

        assertEquals(1, controller.entered.size)
        assertArrayEquals(intArrayOf(Barcode.Format.QR_CODE), controller.entered[0])
    }

    @Test
    fun eachFrameFoundIsCollected() {
        val controller = ScanningController().apply { published = CameraState() }
        val found = mutableListOf<List<Barcode>>()
        compose.setContent {
            LaunchedEffect(Unit) {
                controller.barcodes(Barcode.Format.EAN_13, Barcode.Format.QR_CODE)
                    .collect { found.add(it) }
            }
        }
        compose.waitForIdle()
        assertArrayEquals(intArrayOf(Barcode.Format.EAN_13, Barcode.Format.QR_CODE),
            controller.entered.single())

        val first = emptyList<Barcode>()
        requireNotNull(controller.listener).invoke(first)
        compose.waitForIdle()

        assertEquals(1, found.size)
        assertEquals(first, found[0])
    }

    /** A camera that closes and opens again, as it does around the background, scans again. */
    @Test
    fun aCameraThatOpensAgainScansAgain() {
        val controller = ScanningController().apply { published = CameraState() }
        compose.setContent {
            LaunchedEffect(Unit) { controller.barcodes().collect {} }
        }
        compose.waitForIdle()
        assertEquals(1, controller.entered.size)

        controller.published = null
        compose.waitForIdle()
        controller.published = CameraState(isRecording = true)
        compose.waitForIdle()

        assertEquals(2, controller.entered.size)
        assertEquals("no formats asked for are passed on as none", 0, controller.entered[1].size)
    }

    /** A camera whose answers change while it stays open is not asked to scan twice. */
    @Test
    fun aChangedStateWhileOpenDoesNotEnterAgain() {
        val controller = ScanningController().apply { published = CameraState() }
        compose.setContent {
            LaunchedEffect(Unit) { controller.barcodes().collect {} }
        }
        compose.waitForIdle()

        controller.published = CameraState(hasFlash = true)
        compose.waitForIdle()

        assertEquals(1, controller.entered.size)
    }

    /** Ending the collection, as leaving the screen does, exits the scanner. */
    @Test
    fun endingTheCollectionExitsTheScanner() {
        val controller = ScanningController().apply { published = CameraState() }
        var collecting by mutableStateOf(true)
        compose.setContent {
            if (collecting) {
                LaunchedEffect(Unit) { controller.barcodes().collect {} }
            }
        }
        compose.waitForIdle()
        assertEquals(0, controller.exits)

        collecting = false
        compose.waitForIdle()

        assertEquals(1, controller.exits)
        controller.published = null
        compose.waitForIdle()
        controller.published = CameraState()
        compose.waitForIdle()
        assertEquals("nothing scans once the collection has ended", 1, controller.entered.size)
    }
}
