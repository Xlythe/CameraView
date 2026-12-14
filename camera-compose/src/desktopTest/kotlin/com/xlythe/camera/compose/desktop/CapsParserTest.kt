package com.xlythe.camera.compose.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Caps strings as GStreamer's device providers write them, parsed into their structures. */
class CapsParserTest {
    @Test
    fun aWebcamsRawAndJpegStructuresAreReadWithTheirChoices() {
        // v4l2src's caps for a USB webcam, as gst-device-monitor-1.0 prints them.
        val caps = "video/x-raw, format=(string)YUY2, width=(int)1280, height=(int)720, " +
            "pixel-aspect-ratio=(fraction)1/1, framerate=(fraction){ 10/1, 5/1 }; " +
            "image/jpeg, width=(int)1920, height=(int)1080, pixel-aspect-ratio=(fraction)1/1, " +
            "framerate=(fraction){ 30/1, 24/1, 20/1, 15/1, 10/1, 15/2, 5/1 }"

        val structures = CapsParser.parse(caps)

        assertEquals(2, structures.size)
        val raw = structures[0]
        assertEquals("video/x-raw", raw.name)
        assertNull(raw.features)
        assertEquals(CapsValue.Scalar("string", "YUY2"), raw.fields["format"])
        assertEquals(CapsValue.Scalar("int", "1280"), raw.fields["width"])
        assertEquals(
            CapsValue.Choice(listOf(CapsValue.Scalar("fraction", "10/1"), CapsValue.Scalar("fraction", "5/1"))),
            raw.fields["framerate"])
        val jpeg = structures[1]
        assertEquals("image/jpeg", jpeg.name)
        assertEquals(7, (jpeg.fields["framerate"] as CapsValue.Choice).values.size)
        assertEquals(CapsValue.Scalar("fraction", "15/2"),
            (jpeg.fields["framerate"] as CapsValue.Choice).values[5])
    }

    @Test
    fun rangesFeaturesAndQuotedStringsAreRead() {
        val caps = "video/x-raw(memory:GLMemory), format=(string)UYVY, width=(int)[ 1, 4096 ], " +
            "height=(int)[ 1, 2160, 2 ], framerate=(fraction)[ 0/1, 2147483647/1 ], " +
            "texture-target=(string)rectangle; " +
            "video/x-raw, format=(string){ NV12, \"BGRA\" }, colorimetry=(string)2:4:7:1, " +
            "name=(string)\"C922\\ Pro\\ Stream\\ Webcam\\303\\251\""

        val (gl, raw) = CapsParser.parse(caps)

        assertEquals("memory:GLMemory", gl.features)
        assertEquals(
            CapsValue.Span(CapsValue.Scalar("int", "1"), CapsValue.Scalar("int", "4096"), null),
            gl.fields["width"])
        assertEquals(
            CapsValue.Span(
                CapsValue.Scalar("int", "1"), CapsValue.Scalar("int", "2160"), CapsValue.Scalar("int", "2")),
            gl.fields["height"])
        assertEquals(
            CapsValue.Choice(listOf(CapsValue.Scalar("string", "NV12"), CapsValue.Scalar("string", "BGRA"))),
            raw.fields["format"])
        assertEquals(CapsValue.Scalar("string", "2:4:7:1"), raw.fields["colorimetry"])
        assertEquals(CapsValue.Scalar("string", "C922 Pro Stream Webcamé"), raw.fields["name"])
    }

    @Test
    fun capsWithNoStructuresParseToNone() {
        for (caps in listOf("", "ANY", "EMPTY", "NONE", "  ")) {
            assertTrue(CapsParser.parse(caps).isEmpty(), caps)
        }
    }

    @Test
    fun aStructureWithNoFieldsAndArraysAreRead() {
        val (bare, withArray) = CapsParser.parse(
            "image/jpeg; video/x-raw, multiview-flags=(GstVideoMultiviewFlagsSet)0:ffffffff, " +
                "planes=(int)< 1, 2 >")

        assertEquals(CapsStructure("image/jpeg", null, emptyMap()), bare)
        assertEquals(
            CapsValue.Sequence(listOf(CapsValue.Scalar("int", "1"), CapsValue.Scalar("int", "2"))),
            withArray.fields["planes"])
        assertEquals(
            CapsValue.Scalar("GstVideoMultiviewFlagsSet", "0:ffffffff"),
            withArray.fields["multiview-flags"])
    }

    @Test
    fun capsGStreamerWouldNotWriteAreRefused() {
        assertFailsWith<IllegalArgumentException> { CapsParser.parse("video/x-raw, width=(int)[ 1 ]") }
        assertFailsWith<IllegalArgumentException> { CapsParser.parse("video/x-raw, name=(string)\"open") }
        assertFailsWith<IllegalArgumentException> { CapsParser.parse("video/x-raw, width=(int)") }
    }
}
