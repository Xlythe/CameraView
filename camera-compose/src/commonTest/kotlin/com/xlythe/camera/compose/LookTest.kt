package com.xlythe.camera.compose

import androidx.compose.ui.graphics.ColorMatrix
import com.xlythe.camera.compose.FakeCameraProvider.Companion.BACK
import com.xlythe.camera.compose.FakeCameraProvider.Companion.FRONT
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a look and a `.cube` file mean, the same on every platform, and how a session holds one. */
@OptIn(ExperimentalCoroutinesApi::class)
class LookTest {
    @Test
    fun aCubeFileMapsEachColourThroughItsTable() {
        val lut = ColorLut.parseCube(SWAP_RED_AND_BLUE)

        assertClose(floatArrayOf(0.8f, 0.5f, 0.2f), lut.apply(floatArrayOf(0.2f, 0.5f, 0.8f)))
        assertClose(floatArrayOf(0.1f, 0.9f, 0.6f), lut.apply(floatArrayOf(0.6f, 0.9f, 0.1f)))
        // Held to the table's sides.
        assertClose(floatArrayOf(0f, 0f, 1f), lut.apply(floatArrayOf(1.5f, -0.5f, -1f)))
    }

    @Test
    fun theDomainScalesTheInput() {
        val lut = ColorLut.parseCube("DOMAIN_MIN 0 0 0\nDOMAIN_MAX 2 2 2\n$IDENTITY_TABLE")

        assertClose(floatArrayOf(0.5f, 0.25f, 0f), lut.apply(floatArrayOf(1f, 0.5f, 0f)))
    }

    @Test
    fun aOneDimensionalTableMapsEachChannelOnItsOwn() {
        val lut = ColorLut.parseCube("LUT_1D_SIZE 3\n1 1 1\n0.25 0.5 0.75\n0 0 0\n")

        assertClose(floatArrayOf(0.625f, 0.75f, 0.875f), lut.apply(floatArrayOf(0.25f, 0.25f, 0.25f)))
        assertClose(floatArrayOf(0f, 0f, 0f), lut.apply(floatArrayOf(1f, 1f, 1f)))
    }

    @Test
    fun aOneDimensionalTableShapesTheInputOfAThreeDimensionalOne() {
        // The 1D table doubles each channel, and the 3D table reads 0 to 2.
        val lut = ColorLut.parseCube(
            "LUT_1D_SIZE 2\nLUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 0 2\n0 0 0\n2 2 2\n$SWAPPED_SAMPLES")

        assertClose(floatArrayOf(0.4f, 0.3f, 0.2f), lut.apply(floatArrayOf(0.2f, 0.3f, 0.4f)))
    }

    @Test
    fun aThreeDimensionalInputRangeAloneIsTheDomain() {
        val lut = ColorLut.parseCube("LUT_3D_INPUT_RANGE 0 2\n$IDENTITY_TABLE")

        assertEquals(ColorLut.parseCube("DOMAIN_MIN 0 0 0\nDOMAIN_MAX 2 2 2\n$IDENTITY_TABLE"), lut)
    }

    @Test
    fun titlesCommentsBlankLinesTabsAndAByteOrderMarkAreRead() {
        val lut = ColorLut.parseCube(
            "\uFEFF# A comment\nTITLE \"Warm \"film\"\"\n\n\tLUT_3D_SIZE\t2\n${SWAPPED_SAMPLES.replace(' ', '\t')}")

        assertEquals("Warm \"film\"", lut.title)
        assertClose(floatArrayOf(0.8f, 0.5f, 0.2f), lut.apply(floatArrayOf(0.2f, 0.5f, 0.8f)))
    }

    @Test
    fun whatIsNotACubeFileIsRefused() {
        val refused = listOf(
            "",
            "# nothing but a comment",
            "LUT_3D_SIZE 2\n0 0 0\n",
            "LUT_3D_SIZE 1\n0 0 0\n",
            "LUT_3D_SIZE 257\n",
            "LUT_1D_SIZE 1\n0 0 0\n",
            "LUT_3D_SIZE two\n",
            "LUT_3D_SIZE 2 2\n",
            "LUT_4D_SIZE 2\n",
            "$IDENTITY_TABLE\nTITLE \"late\"\n",
            "LUT_1D_SIZE 2\n0 0\n1 1 1\n",
            "LUT_1D_SIZE 2\n0 0 0 0\n1 1 1\n",
            "LUT_1D_SIZE 2\n0 zero 0\n1 1 1\n",
            "LUT_1D_SIZE 2\n0 NaN 0\n1 1 1\n",
            "LUT_1D_SIZE 2\n0 Infinity 0\n1 1 1\n",
            "TITLE unquoted\n$IDENTITY_TABLE",
            "DOMAIN_MIN 1 0 0\nDOMAIN_MAX 1 1 1\n$IDENTITY_TABLE",
            "DOMAIN_MIN 0 0\n$IDENTITY_TABLE",
            "LUT_1D_SIZE 2\nLUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 1 1\n0 0 0\n1 1 1\n$SWAPPED_SAMPLES",
            "LUT_1D_SIZE 2\nLUT_1D_INPUT_RANGE 1 0\n0 0 0\n1 1 1\n",
        )
        for (text in refused) {
            assertFailsWith<IllegalArgumentException>(text) { ColorLut.parseCube(text) }
        }
    }

    @Test
    fun aTableWrittenOutReadsBackTheSame() {
        val luts = listOf(
            ColorLut.parseCube(SWAP_RED_AND_BLUE),
            ColorLut.parseCube("TITLE \"Shaped\"\nLUT_1D_SIZE 2\nLUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 0 2\n" +
                "0 0 0\n2 2 2\n$SWAPPED_SAMPLES"),
            ColorLut.parseCube("DOMAIN_MIN -0.1 0 0.000001\nDOMAIN_MAX 1.1 1 0.3333333\nLUT_1D_SIZE 3\n" +
                "0.1 0.2 0.3\n0.30000001 1e-7 0.5\n1 1 1\n"),
        )
        for (lut in luts) assertEquals(lut, ColorLut.parseCube(lut.toCube()))
    }

    @Test
    fun aLookChecksWhatItIsGivenAndKeepsItsOwnMatrix() {
        assertFailsWith<IllegalArgumentException> { Look(intensity = 1.5f) }
        assertFailsWith<IllegalArgumentException> { Look(intensity = -0.1f) }
        assertFailsWith<IllegalArgumentException> { Look(intensity = Float.NaN) }
        assertFailsWith<IllegalArgumentException> { Look(ColorMatrix(FloatArray(20) { Float.NaN })) }

        val matrix = ColorMatrix().apply { setToSaturation(0f) }
        val look = Look(matrix)
        matrix.setToSaturation(1f)
        assertNotEquals(matrix.values.toList(), look.colorMatrix!!.values.toList())
        look.colorMatrix!!.values[0] = 5f
        assertEquals(Look(ColorMatrix().apply { setToSaturation(0f) }), look)
        assertEquals(look.hashCode(), Look(ColorMatrix().apply { setToSaturation(0f) }).hashCode())
        assertEquals(Look(matrix, intensity = 0.5f), look.copy(colorMatrix = matrix, intensity = 0.5f))
        assertNotEquals(look, look.copy(lut = ColorLut.parseCube(SWAP_RED_AND_BLUE)))
        assertTrue("intensity=1.0" in look.toString(), look.toString())
    }

    @Test
    fun aLookWithNothingToGradeBakesNothing() {
        assertNull(LookTable.of(null))
        assertNull(LookTable.of(Look()))
        assertNull(LookTable.of(Look(GREY, intensity = 0f)))
        assertNotNull(LookTable.of(Look(GREY)))
    }

    @Test
    fun theMatrixRecoloursWithItsOffsetsOnTheChannelsScaleAndIsHeldToIt() {
        // Red to green, green to blue, blue to red, plus a fifth; alpha's row and column ignored.
        val rotate = ColorMatrix(floatArrayOf(
            0f, 0f, 1f, 7f, 51f,
            1f, 0f, 0f, 7f, 51f,
            0f, 1f, 0f, 7f, 51f,
            3f, 3f, 3f, 3f, 3f,
        ))
        val look = Look(rotate)

        assertClose(floatArrayOf(0.5f, 0.3f, 0.4f), look.grade(floatArrayOf(0.1f, 0.2f, 0.3f)))
        assertClose(floatArrayOf(1f, 1f, 0.2f), look.grade(floatArrayOf(0.9f, 0f, 0.95f)))
    }

    @Test
    fun theTableFollowsTheMatrixAndTheIntensityMixesTheGradeIn() {
        val sepia = ColorMatrix(floatArrayOf(
            0.393f, 0.769f, 0.189f, 0f, 0f,
            0.349f, 0.686f, 0.168f, 0f, 0f,
            0.272f, 0.534f, 0.131f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ))
        val look = Look(sepia, ColorLut.parseCube(SWAP_RED_AND_BLUE), intensity = 0.25f)
        val table = assertNotNull(LookTable.of(look))
        val out = FloatArray(3)
        // At the lattice's points, the table is the grade mixed in by a quarter.
        for (point in listOf(intArrayOf(0, 0, 0), intArrayOf(32, 0, 16), intArrayOf(8, 24, 32))) {
            val rgb = FloatArray(3) { point[it] / 32f }
            table.apply(rgb[0], rgb[1], rgb[2], out)
            val graded = look.grade(rgb)
            assertClose(FloatArray(3) { rgb[it] + (graded[it] - rgb[it]) * 0.25f }, out)
        }
    }

    @Test
    fun betweenItsPointsTheTableIsReadTrilinearly() {
        // A grade that's linear in each channel is read back exactly between the points.
        val table = assertNotNull(LookTable.of(Look(lut = ColorLut.parseCube(SWAP_RED_AND_BLUE))))
        val out = FloatArray(3)
        for (rgb in listOf(floatArrayOf(0.123f, 0.456f, 0.789f), floatArrayOf(1f, 0.5f, 0.0001f))) {
            table.apply(rgb[0], rgb[1], rgb[2], out)
            assertClose(floatArrayOf(rgb[2], rgb[1], rgb[0]), out)
        }
    }

    @Test
    fun aGreyLookGivesEveryColourEqualChannels() {
        val table = assertNotNull(LookTable.of(Look(GREY)))
        val out = FloatArray(3)
        for (rgb in listOf(floatArrayOf(1f, 0f, 0f), floatArrayOf(0.2f, 0.7f, 0.4f), floatArrayOf(0f, 0f, 1f))) {
            table.apply(rgb[0], rgb[1], rgb[2], out)
            assertTrue(abs(out[0] - out[1]) < 1e-5f && abs(out[1] - out[2]) < 1e-5f, out.contentToString())
        }
    }

    @Test
    fun theSessionHandsThePlatformEachLookAndKeepsItAcrossCameras() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val look = Look(GREY)

        session.setLook(look)
        runCurrent()
        assertEquals(listOf<Look?>(look), provider.looks)
        assertEquals(look, session.look.value)

        openNow(session, provider, BACK)
        openNow(session, provider, FRONT)
        session.close()
        runCurrent()
        // Set once, for every camera the platform opens.
        assertEquals(listOf<Look?>(look), provider.looks)
        assertEquals(look, session.look.value)

        session.setLook(null)
        runCurrent()
        assertEquals(listOf(look, null), provider.looks)
        assertNull(session.look.value)
    }

    @Test
    fun aCameraThatCannotGradeSaysSoWhileInterrupted() = runTest {
        val provider = FakeCameraProvider()
        val session = sessionOn(provider)
        val result = async { session.open(BACK.id) }
        runCurrent()
        provider.opens.last().succeed(
            capabilities = FakeCameraProvider.PHONE_CAPABILITIES.copy(look = Capability.Supported(Unit)))
        runCurrent()
        assertEquals(Capability.Supported(Unit), assertIs<CameraSessionState.Open>(result.await()).capabilities.look)

        provider.opens.last().callback.onInterrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP)
        runCurrent()
        assertEquals(
            Capability.Unavailable(UnavailableReason.Interrupted(InterruptionReason.IN_USE_BY_ANOTHER_APP)),
            assertIs<CameraSessionState.Interrupted>(session.state.value).capabilities.look)
    }

    /** A session on [provider] that lives as long as the test, with its loop already running. */
    private fun TestScope.sessionOn(provider: FakeCameraProvider): CameraSession =
        CameraSession(provider, backgroundScope).also { runCurrent() }

    /** Opens [camera] and lets the fake open it. */
    private fun TestScope.openNow(session: CameraSession, provider: FakeCameraProvider, camera: CameraInfo) {
        val result = async { session.open(camera.id) }
        runCurrent()
        provider.opens.last().succeed()
        runCurrent()
        assertIs<CameraSessionState.Open>(result.getCompleted())
    }

    private fun assertClose(expected: FloatArray, actual: FloatArray) {
        assertTrue(
            expected.indices.all { abs(expected[it] - actual[it]) < 1e-5f },
            "${expected.contentToString()} != ${actual.contentToString()}")
    }

    private companion object {
        /** Black and white: each channel the colour's Rec. 601 luma. */
        val GREY = ColorMatrix().apply { setToSaturation(0f) }

        /** A 2x2x2 table's samples that swap red and blue, red changing fastest. */
        val SWAPPED_SAMPLES = buildString {
            for (b in 0..1) for (g in 0..1) for (r in 0..1) append("$b $g $r\n")
        }

        /** A 2x2x2 table that swaps red and blue. */
        val SWAP_RED_AND_BLUE = "LUT_3D_SIZE 2\n$SWAPPED_SAMPLES"

        /** A 2x2x2 table that changes nothing. */
        val IDENTITY_TABLE = "LUT_3D_SIZE 2\n" + buildString {
            for (b in 0..1) for (g in 0..1) for (r in 0..1) append("$r $g $b\n")
        }
    }
}
