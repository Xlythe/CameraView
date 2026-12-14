package com.xlythe.camera.compose

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CameraInfoTest {
    private fun camera(lenses: List<CameraLens>) = CameraInfo(
        id = CameraId("0"),
        facing = CameraFacing.BACK,
        name = null,
        lenses = lenses,
        formats = emptyList(),
    )

    @Test
    fun anIdSavedAsTextNamesTheSameCamera() {
        val saved = FakeCameraProvider.BACK.id.value

        assertEquals(FakeCameraProvider.BACK.id, CameraId(saved))
    }

    @Test
    fun aCameraHasALens() {
        assertFailsWith<IllegalArgumentException> { camera(emptyList()) }
    }

    @Test
    fun lensesAreInIncreasingZoomRatio() {
        assertFailsWith<IllegalArgumentException> {
            camera(listOf(CameraLens(1f), CameraLens(0.5f)))
        }
        assertFailsWith<IllegalArgumentException> {
            camera(listOf(CameraLens(1f), CameraLens(1f)))
        }
        assertEquals(3, camera(listOf(CameraLens(0.5f), CameraLens(1f), CameraLens(3f))).lenses.size)
    }
}
