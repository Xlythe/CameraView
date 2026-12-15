package com.xlythe.camera.compose

import okio.Buffer
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Mp4PrimingTest {
    /** A folder for this test's files, deleted after it. */
    private val folder: Path = (FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "mp4-priming-${Random.nextLong().toULong()}")
        .also { FileSystem.SYSTEM.createDirectory(it) }

    @AfterTest
    fun deleteFolder() {
        FileSystem.SYSTEM.deleteRecursively(folder)
    }

    @Test
    fun aSoundTrackStartsPastItsPrimingAndSaysSo() {
        val path = write("last.mp4", movie(moovFirst = false))
        Mp4Priming.mark(path, primingSamples = 2112, lengthUs = 4_000_000)
        val info = Mp4Info.read(path)!!
        val sound = info.audio!!
        assertEquals(1, sound.edits.size)
        assertEquals(2112, sound.edits.single().mediaTime, "The priming is skipped")
        assertEquals(4000, sound.edits.single().duration, "Four seconds in the movie's scale")
        assertEquals(4000, info.duration, "The movie lasts as long as its longest track")
        assertEquals(0, info.video!!.edits.size, "The video is left alone")
        assertEquals(2, occurrences(read(path), "roll"), "A roll group and its samples")
        assertContentEquals(PAYLOAD, mdatOf(read(path)), "The media data is left alone")
    }

    @Test
    fun aSoundTrackLastsNoLongerThanItsMedia() {
        val path = write("short.mp4", movie(moovFirst = false))
        Mp4Priming.mark(path, primingSamples = 1024)
        val edit = Mp4Info.read(path)!!.audio!!.edits.single()
        assertEquals(1024, edit.mediaTime)
        assertEquals((SOUND_MEDIA - 1024) * MOVIE_SCALE / SOUND_SCALE, edit.duration)
    }

    @Test
    fun aMovieBoxBeforeItsMediaMovesTheChunkOffsets() {
        val path = write("first.mp4", movie(moovFirst = true))
        Mp4Priming.mark(path, primingSamples = 2112, lengthUs = 4_000_000)
        val bytes = read(path)
        val mdat = indexOf(bytes, "mdat") + 4
        for (offset in chunkOffsets(bytes)) {
            assertEquals(mdat.toLong(), offset, "Each chunk offset still points at the media data")
        }
        assertEquals(2112, Mp4Info.read(path)!!.audio!!.edits.single().mediaTime)
        assertContentEquals(PAYLOAD, mdatOf(bytes))
    }

    @Test
    fun markingTwiceChangesNothingMore() {
        val path = write("twice.mp4", movie(moovFirst = true))
        Mp4Priming.mark(path, primingSamples = 2112, lengthUs = 4_000_000)
        val once = read(path)
        Mp4Priming.mark(path, primingSamples = 2112, lengthUs = 4_000_000)
        assertContentEquals(once, read(path))
    }

    @Test
    fun aMovieWithoutSoundIsLeftAlone() {
        val bytes = movie(moovFirst = false, sound = false)
        val path = write("silent.mp4", bytes)
        Mp4Priming.mark(path, primingSamples = 2112)
        assertContentEquals(bytes, read(path))
    }

    @Test
    fun theCorpusRecordingKeepsWhatItSays() {
        val path = write("corpus.mp4", VideoCorpus.VIDEO)
        Mp4Priming.mark(path, primingSamples = 2112, lengthUs = 4_000_000)
        val info = Mp4Info.read(path)!!
        assertEquals(12000, info.audio!!.edits.single().duration)
        assertEquals(2112, info.audio!!.edits.single().mediaTime)
        assertEquals(2, occurrences(read(path), "roll"), "No second roll group")
        assertTrue(chunkOffsets(read(path)).all { it < read(path).size })
    }

    private fun write(name: String, bytes: ByteArray): String {
        val path = folder / name
        FileSystem.SYSTEM.write(path) { write(bytes) }
        return path.toString()
    }

    private fun read(path: String): ByteArray = FileSystem.SYSTEM.read(path.toPath()) { readByteArray() }

    private companion object {
        /** The media data's bytes. */
        val PAYLOAD = "the media data".encodeToByteArray()

        /** The movie's time scale. */
        const val MOVIE_SCALE = 1000L

        /** The sound's time scale and length in it. */
        const val SOUND_SCALE = 48_000L
        const val SOUND_MEDIA = 194_560L

        /** A small MP4: a video track and, where [sound] says, a sound track, each one chunk of [PAYLOAD]. */
        fun movie(moovFirst: Boolean, sound: Boolean = true): ByteArray {
            val ftyp = box("ftyp", "isom".encodeToByteArray() + int(0) + "isommp41".encodeToByteArray())
            fun moov(mdatAt: Int): ByteArray {
                val tracks = mutableListOf(track("vide", 30_000, 120_000, 120, mdatAt))
                if (sound) tracks += track("soun", SOUND_SCALE.toInt(), SOUND_MEDIA.toInt(), 190, mdatAt)
                val mvhd = box("mvhd", int(0) + int(0) + int(0) + int(MOVIE_SCALE.toInt()) + int(4000) + ByteArray(80))
                return box("moov", mvhd + tracks.reduce { a, b -> a + b })
            }
            val mdat = box("mdat", PAYLOAD)
            return if (moovFirst) {
                val size = moov(0).size
                ftyp + moov(ftyp.size + size + 8) + mdat
            } else {
                ftyp + mdat + moov(ftyp.size + 8)
            }
        }

        fun track(handler: String, scale: Int, media: Int, samples: Int, chunkAt: Int): ByteArray {
            val tkhd = box("tkhd", int(0) + int(0) + int(0) + int(1) + int(0) + int(media.toLong().times(MOVIE_SCALE).div(scale).toInt()) + ByteArray(60))
            val mdhd = box("mdhd", int(0) + int(0) + int(0) + int(scale) + int(media) + int(0))
            val hdlr = box("hdlr", int(0) + int(0) + handler.encodeToByteArray() + ByteArray(13))
            val stsz = box("stsz", int(0) + int(1) + int(samples))
            val stco = box("stco", int(0) + int(1) + int(chunkAt))
            val stbl = box("stbl", stsz + stco)
            val minf = box("minf", stbl)
            return box("trak", tkhd + box("mdia", mdhd + hdlr + minf))
        }

        fun box(type: String, body: ByteArray): ByteArray = int(8 + body.size) + type.encodeToByteArray() + body

        fun int(value: Int): ByteArray = Buffer().writeInt(value).readByteArray()

        fun indexOf(bytes: ByteArray, text: String): Int {
            val needle = text.encodeToByteArray()
            return (0..bytes.size - needle.size).first { i -> needle.indices.all { bytes[i + it] == needle[it] } }
        }

        fun occurrences(bytes: ByteArray, text: String): Int {
            val needle = text.encodeToByteArray()
            return (0..bytes.size - needle.size).count { i -> needle.indices.all { bytes[i + it] == needle[it] } }
        }

        /** The media data box's body. */
        fun mdatOf(bytes: ByteArray): ByteArray {
            val at = indexOf(bytes, "mdat") - 4
            val size = Buffer().write(bytes, at, 4).readInt()
            return bytes.copyOfRange(at + 8, at + size)
        }

        /** Every chunk offset in every stco box. */
        fun chunkOffsets(bytes: ByteArray): List<Long> {
            val needle = "stco".encodeToByteArray()
            return (0..bytes.size - needle.size).filter { i -> needle.indices.all { bytes[i + it] == needle[it] } }.flatMap { at ->
                val buffer = Buffer().write(bytes, at + 4, bytes.size - at - 4)
                buffer.readInt()
                val count = buffer.readInt()
                List(count) { buffer.readInt().toLong() and 0xFFFFFFFFL }
            }
        }
    }
}
