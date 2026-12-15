package com.xlythe.camera.compose.media

import com.xlythe.camera.compose.GeoLocation
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A finished MP4's location: the movie index's `©xyz` user data, written where the index ends the
 * file and where it doesn't, without moving a sample.
 */
class Mp4LocationTest {
    /** The movie each test writes. */
    private val file = File.createTempFile("location", ".mp4")

    @AfterTest
    fun tearDown() {
        file.delete()
    }

    /** Where the index ends the file, as the muxer writes it, it grows in place by the box. */
    @Test
    fun anIndexAtTheEndGrowsInPlace() {
        val samples = ByteArray(64) { it.toByte() }
        file.writeBytes(box("ftyp", "isom".toByteArray()) + box("mdat", samples) + box("moov", box("mvhd", ByteArray(12))))
        val before = file.length()

        Mp4Location.tag(file, GeoLocation(-33.8568, 151.2153))

        val boxes = topLevel(file.readBytes())
        assertEquals(listOf("ftyp", "mdat", "moov"), boxes.map { it.first })
        assertContentEquals(samples, boxes[1].second, "the samples stay where they were")
        val moov = children(boxes[2].second)
        assertEquals(listOf("mvhd", "udta"), moov.map { it.first })
        assertEquals("-33.8568+151.2153/", location(children(moov[1].second).single().second))
        assertEquals(before + Mp4Location.bytesFor(GeoLocation(-33.8568, 151.2153)), file.length())
    }

    /**
     * Where the index comes before the samples, it becomes free space and a new one ends the
     * file, so every chunk offset still points at its sample.
     */
    @Test
    fun anIndexBeforeTheSamplesMovesToTheEnd() {
        val samples = ByteArray(64) { (it * 3).toByte() }
        val ftyp = box("ftyp", "isom".toByteArray())
        val moov = box("moov", box("mvhd", ByteArray(12)) + box("udta", box("meta", ByteArray(4))))
        file.writeBytes(ftyp + moov + box("mdat", samples))
        val samplesAt = ftyp.size + moov.size + 8

        Mp4Location.tag(file, GeoLocation(51.5, -0.12, altitude = 35.0))

        val bytes = file.readBytes()
        assertContentEquals(samples, bytes.copyOfRange(samplesAt, samplesAt + samples.size))
        val boxes = topLevel(bytes)
        assertEquals(listOf("ftyp", "free", "mdat", "moov"), boxes.map { it.first })
        assertEquals(moov.size - 8, boxes[1].second.size, "the old index's space")
        val udta = children(children(boxes[3].second).single { it.first == "udta" }.second)
        assertEquals(listOf("meta", "©xyz"), udta.map { it.first }, "the user data kept")
        assertEquals("+51.5000-000.1200+035.000/", location(udta[1].second))
    }

    /** Tagged again, a movie has one location, the latest. */
    @Test
    fun aSecondLocationReplacesTheFirst() {
        file.writeBytes(box("ftyp", "isom".toByteArray()) + box("mdat", ByteArray(8)) + box("moov", box("mvhd", ByteArray(12))))
        Mp4Location.tag(file, GeoLocation(1.0, 2.0))
        Mp4Location.tag(file, GeoLocation(3.0, 4.0))

        val udta = children(children(topLevel(file.readBytes()).last().second).single { it.first == "udta" }.second)
        assertEquals(1, udta.size)
        assertEquals("+03.0000+004.0000/", location(udta.single().second))
    }

    /** A file with no index isn't a movie it can tag. */
    @Test
    fun aFileWithoutAnIndexIsRefused() {
        file.writeBytes(box("ftyp", "isom".toByteArray()) + box("mdat", ByteArray(8)))
        assertFailsWith<IOException> { Mp4Location.tag(file, GeoLocation(1.0, 2.0)) }
    }

    /** A box of [type] holding [body]. */
    private fun box(type: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(4).putInt(8 + body.size).array())
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    /** The boxes in [bytes], one after another: each type and body. */
    private fun topLevel(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val boxes = mutableListOf<Pair<String, ByteArray>>()
        var at = 0
        while (at + 8 <= bytes.size) {
            val size = ByteBuffer.wrap(bytes, at, 4).int
            boxes += String(bytes, at + 4, 4, Charsets.ISO_8859_1) to bytes.copyOfRange(at + 8, at + size)
            at += size
        }
        assertEquals(bytes.size, at, "boxes fill the file exactly")
        return boxes
    }

    /** The boxes in a container's [body]. */
    private fun children(body: ByteArray) = topLevel(body)

    /** A `©xyz` box's text, after its length and language. */
    private fun location(body: ByteArray): String {
        val length = ByteBuffer.wrap(body, 0, 2).short.toInt()
        assertEquals(0x15C7, ByteBuffer.wrap(body, 2, 2).short.toInt(), "Android's language")
        assertEquals(body.size - 4, length)
        return String(body, 4, length, Charsets.US_ASCII)
    }
}
