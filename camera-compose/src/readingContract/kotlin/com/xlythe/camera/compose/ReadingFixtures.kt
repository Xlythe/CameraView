package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlin.math.max
import kotlin.math.min

/**
 * Scenes every platform's detectors read in the same frames: barcodes, two lines of text and
 * documents, drawn in common code, so the pixels are the same on each platform, and handed over
 * as a camera held each way would: turned in its frame by a quarter turn at a time, and as YUV
 * with padded rows and interleaved chroma, as phones stream it, or as BGRA.
 *
 * Each scene is drawn upright, as the viewfinder shows it, [WIDTH] by [HEIGHT]. Where things are
 * is said in the scene's pixels, and [ReadingFrame.toFrame] says where that is in the frame.
 */
internal object ReadingFixtures {
    /** Each scene's width. */
    const val WIDTH = 960

    /** Each scene's height. */
    const val HEIGHT = 720

    /** The QR code's size in modules. */
    const val QR_MODULES = 29

    /** Each QR module's side, in pixels. */
    const val QR_MODULE = 8

    /** Where the QR code's top left corner is. */
    val QR_AT = Offset(60f, 244f)

    /** Code 128's module width, in pixels. */
    const val CODE_128_MODULE = 3

    /** Where Code 128's top left corner is. */
    val CODE_128_AT = Offset(360f, 150f)

    /** Code 128's bars' height. */
    const val CODE_128_HEIGHT = 150

    /** UPC-A's module width, in pixels. */
    const val UPC_A_MODULE = 4

    /** Where UPC-A's top left corner is. */
    val UPC_A_AT = Offset(430f, 430f)

    /** UPC-A's bars' height. */
    const val UPC_A_HEIGHT = 180

    /** The text bitmap's width. */
    const val TEXT_WIDTH = 545

    /** The text bitmap's height. */
    const val TEXT_HEIGHT = 162

    /** How much bigger the text is drawn than its bitmap. */
    const val TEXT_SCALE = 1.5f

    /** Where the text bitmap's top left corner is drawn. */
    val TEXT_AT = Offset(71f, 238f)

    /** The text's lines, and their ink's boxes in the bitmap: left, top, right, bottom. */
    val TEXT_LINES = listOf(
        "CAMERA VIEW" to listOf(11f, 19f, 464f, 67f),
        "SCANS TEXT 622" to listOf(11f, 106f, 533f, 154f),
    )

    /** A page's corners, clockwise from the top left: its sides are 1.45 to 1. */
    val PAGE =
        listOf(Offset(330f, 120f), Offset(640f, 140f), Offset(620f, 590f), Offset(310f, 570f))

    /** A card's corners: its sides are 1.6 to 1. */
    val CARD =
        listOf(Offset(250f, 230f), Offset(700f, 240f), Offset(695f, 520f), Offset(245f, 510f))

    /** A receipt's corners: its sides are 2.9 to 1. */
    val RECEIPT =
        listOf(Offset(400f, 60f), Offset(600f, 70f), Offset(580f, 660f), Offset(380f, 650f))

    /** The barcodes' scene: a QR code, Code 128 and UPC-A on light grey. */
    fun barcodes(): Scene = Scene(235).apply {
        for ((row, modules) in QR_ROWS.withIndex()) {
            for ((column, module) in modules.withIndex()) {
                if (module == '#') {
                    val x = QR_AT.x.toInt() + column * QR_MODULE
                    val y = QR_AT.y.toInt() + row * QR_MODULE
                    fill(x, y, x + QR_MODULE, y + QR_MODULE, 0)
                }
            }
        }
        bars(CODE_128, CODE_128_AT, CODE_128_MODULE, CODE_128_HEIGHT)
        bars(UPC_A, UPC_A_AT, UPC_A_MODULE, UPC_A_HEIGHT)
    }

    /** The QR code's corners in the scene, clockwise from the top left. */
    val qrCorners: List<Offset>
        get() = box(QR_AT, QR_MODULES * QR_MODULE.toFloat(), QR_MODULES * QR_MODULE.toFloat())

    /** Code 128's corners in the scene. */
    val code128Corners: List<Offset>
        get() = box(
            CODE_128_AT, CODE_128.length * CODE_128_MODULE.toFloat(), CODE_128_HEIGHT.toFloat())

    /** UPC-A's corners in the scene. */
    val upcACorners: List<Offset>
        get() = box(UPC_A_AT, UPC_A.length * UPC_A_MODULE.toFloat(), UPC_A_HEIGHT.toFloat())

    /** The text's scene: two lines, black on white. */
    fun text(): Scene = Scene(250).apply {
        val bitmap = textBitmap()
        val width = (TEXT_WIDTH * TEXT_SCALE).toInt()
        val height = (TEXT_HEIGHT * TEXT_SCALE).toInt()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val source = (y / TEXT_SCALE).toInt() * TEXT_WIDTH + (x / TEXT_SCALE).toInt()
                if (bitmap[source]) set(TEXT_AT.x.toInt() + x, TEXT_AT.y.toInt() + y, 0)
            }
        }
    }

    /** A line's ink box in the scene, clockwise from the top left. */
    fun lineCorners(index: Int): List<Offset> {
        val (left, top, right, bottom) = TEXT_LINES[index].second
        val at = { x: Float, y: Float ->
            Offset(TEXT_AT.x + x * TEXT_SCALE, TEXT_AT.y + y * TEXT_SCALE)
        }
        return listOf(at(left, top), at(right, top), at(right, bottom), at(left, bottom))
    }

    /** A document's scene: [corners]' shape in near white, with lines of print, on dark grey. */
    fun document(corners: List<Offset>): Scene = Scene(70).apply {
        quad(corners, 235)
        // Print across the middle of the document, as a page's lines are.
        val left = max(corners[0].x, corners[3].x) + 30
        val right = min(corners[1].x, corners[2].x) - 30
        val top = max(corners[0].y, corners[1].y) + 30
        val bottom = min(corners[2].y, corners[3].y) - 30
        var y = top
        while (y + 8 < bottom) {
            fill(left.toInt(), y.toInt(), right.toInt(), (y + 8).toInt(), 90)
            y += 28
        }
    }

    /** The corners of a [width] by [height] box at [at], clockwise from the top left. */
    private fun box(at: Offset, width: Float, height: Float): List<Offset> = listOf(
        at, Offset(at.x + width, at.y), Offset(at.x + width, at.y + height),
        Offset(at.x, at.y + height))

    /** The text bitmap, [TEXT_WIDTH] by [TEXT_HEIGHT], true where it's dark. */
    private fun textBitmap(): BooleanArray {
        val bitmap = BooleanArray(TEXT_WIDTH * TEXT_HEIGHT)
        var at = 0
        var dark = false
        for (run in TEXT_RUNS.split(',')) {
            val length = run.toInt(16)
            if (dark) bitmap.fill(true, at, at + length)
            at += length
            dark = !dark
        }
        check(at == bitmap.size) { "The text's runs cover $at pixels" }
        return bitmap
    }

    /** A scene drawn upright, a byte of brightness a pixel. */
    class Scene(
        /** The background's brightness. */
        background: Int,
    ) {
        /** The pixels, [WIDTH] a row. */
        val luma = ByteArray(WIDTH * HEIGHT) { background.toByte() }

        /** Sets one pixel, where it's in the scene. */
        fun set(x: Int, y: Int, value: Int) {
            if (x in 0 until WIDTH && y in 0 until HEIGHT) luma[y * WIDTH + x] = value.toByte()
        }

        /** Fills a box. */
        fun fill(left: Int, top: Int, right: Int, bottom: Int, value: Int) {
            for (y in top until bottom) for (x in left until right) set(x, y, value)
        }

        /** Draws a 1D code's [modules] from [at], each [module] wide and [height] tall. */
        fun bars(modules: String, at: Offset, module: Int, height: Int) {
            for ((index, bar) in modules.withIndex()) {
                if (bar == '1') {
                    val x = at.x.toInt() + index * module
                    fill(x, at.y.toInt(), x + module, at.y.toInt() + height, 0)
                }
            }
        }

        /** Fills a convex shape whose [corners] run clockwise, sampling each pixel's middle. */
        fun quad(corners: List<Offset>, value: Int) {
            for (y in 0 until HEIGHT) {
                for (x in 0 until WIDTH) {
                    val px = x + 0.5f
                    val py = y + 0.5f
                    val inside = corners.indices.all {
                        val a = corners[it]
                        val b = corners[(it + 1) % corners.size]
                        (b.x - a.x) * (py - a.y) - (b.y - a.y) * (px - a.x) >= 0
                    }
                    if (inside) set(x, y, value)
                }
            }
        }
    }

    /**
     * A scene as a camera hands it over: [frame] is the scene turned anticlockwise by
     * [rotationDegrees], so turning it clockwise by as much makes it upright.
     */
    class ReadingFrame(
        /** The frame. */
        val frame: CameraFrame,
        /** The clockwise turn the frame needs. */
        private val rotationDegrees: Int,
    ) {
        /** Where a point of the scene, in its pixels, is in frame coordinates. */
        fun toFrame(point: Offset): Offset {
            val u = point.x / WIDTH
            val v = point.y / HEIGHT
            // Undoes the clockwise turn that makes the frame the scene.
            return when (rotationDegrees) {
                90 -> Offset(v, 1f - u)
                180 -> Offset(1f - u, 1f - v)
                270 -> Offset(1f - v, u)
                else -> Offset(u, v)
            }
        }
    }

    /** The padding at the end of each row of a frame, as a phone's camera aligns them. */
    private const val PADDING = 64

    /**
     * [scene] as a camera hands it over, turned anticlockwise by [rotationDegrees] in its frame
     * and showing [mirrored] in the viewfinder, as YUV or BGRA.
     */
    fun frame(
        scene: Scene,
        rotationDegrees: Int,
        mirrored: Boolean = false,
        format: FrameFormat = FrameFormat.YUV_420,
    ): ReadingFrame {
        val quarter = rotationDegrees == 90 || rotationDegrees == 270
        val width = if (quarter) HEIGHT else WIDTH
        val height = if (quarter) WIDTH else HEIGHT
        // Each frame pixel's scene pixel: where turning the frame clockwise takes it.
        fun sceneAt(x: Int, y: Int): Byte {
            val (sx, sy) = when (rotationDegrees) {
                90 -> (height - 1 - y) to x
                180 -> (width - 1 - x) to (height - 1 - y)
                270 -> y to (width - 1 - x)
                else -> x to y
            }
            return scene.luma[sy * WIDTH + sx]
        }
        val planes = when (format) {
            FrameFormat.YUV_420 -> {
                val stride = width + PADDING
                val luma = ByteArray(stride * (height - 1) + width)
                for (y in 0 until height) {
                    for (x in 0 until width) luma[y * stride + x] = sceneAt(x, y)
                }
                // V and U interleaved in one buffer, as NV21: grey, which no detector reads.
                val chroma = ByteArray(stride * (height / 2 - 1) + width) { 128.toByte() }
                listOf(
                    FramePlane(stride, 1, ArrayPlaneData(luma)),
                    FramePlane(stride, 2, ArrayPlaneData(chroma.copyOfRange(1, chroma.size))),
                    FramePlane(stride, 2, ArrayPlaneData(chroma, chroma.size - 1)))
            }
            FrameFormat.BGRA_8888 -> {
                val stride = width * 4 + PADDING
                val pixels = ByteArray(stride * (height - 1) + width * 4)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val value = sceneAt(x, y)
                        val at = y * stride + x * 4
                        pixels[at] = value
                        pixels[at + 1] = value
                        pixels[at + 2] = value
                        pixels[at + 3] = 0xFF.toByte()
                    }
                }
                listOf(FramePlane(stride, 4, ArrayPlaneData(pixels)))
            }
        }
        timestamp += FRAME_NANOS
        return ReadingFrame(
            CameraFrame(width, height, format, planes, rotationDegrees, mirrored, timestamp),
            rotationDegrees)
    }

    /** The last frame's timestamp: each frame comes a frame's time after the one before. */
    private var timestamp = 1_000_000_000L

    /** A frame's time at 30 frames a second, in nanoseconds. */
    private const val FRAME_NANOS = 33_333_333L

    /**
     * The QR code's modules, a row a string, '#' dark: "https://github.com/Xlythe/CameraView",
     * version 3, level M, as ZXing encodes it.
     */
    val QR_ROWS: List<String> = listOf(
        "#######.##...#.#.###..#######",
        "#.....#.##.##....#..#.#.....#",
        "#.###.#.#....##..#..#.#.###.#",
        "#.###.#..##.##....#.#.#.###.#",
        "#.###.#.####...#.#..#.#.###.#",
        "#.....#...#....##..##.#.....#",
        "#######.#.#.#.#.#.#.#.#######",
        ".........#.#.####..#.........",
        "#..######.#..#.##..###..#.###",
        "..#.##.#..#.####..##..#####.#",
        ".##.###.#.#..#.##..##....#...",
        "##.#.#.#.#.###....##....##.#.",
        "#.#..###.#...#.#.###.#..###.#",
        "#.##.#..####.##...##......#..",
        ".#...#####...#.###....#...##.",
        "#..#....#...#..#..##.#.##.#..",
        "#####.#.#.....##.#........#..",
        "#....#...##..#####.####.##..#",
        "##.#..#.##..#..#..#.#.##....#",
        "###..#..###...#####...#####.#",
        "##...##....#####.#.######.###",
        "........#..#..#....##...#.#.#",
        "#######.#.#.#.##.#.##.#.##...",
        "#.....#.#.#.#.##.##.#...#.###",
        "#.###.#.#..#####..########.##",
        "#.###.#.#####...#..#...#.##..",
        "#.###.#..###.#..##...#.#.####",
        "#.....#..##...##..#...#..#.#.",
        "#######.#.##.#.#####.#####...",
    )

    /**
     * Code 128's modules for "CAMERAVIEW-622", '1' dark, without its quiet zones, as ZXing
     * encodes it.
     */
    const val CODE_128 =
        "11010010000100010001101010001100010111011000100011010001100010111010100011000111" +
        "01011000110001000101000110100011101000110100110111001100111010011001110010110011" +
        "10010110010111001100011101011"

    /** UPC-A's modules for 036000291452, which is EAN-13's 0036000291452, as ZXing encodes it. */
    const val UPC_A =
        "10100011010111101010111100011010001101000110101010110110011101001100110101110010" +
        "011101101100101"

    /**
     * The two lines of text, set in Arial at 64 px, as a 545 by 162 bitmap: runs of light and
     * dark pixels, alternating from light, each in hex.
     */
    const val TEXT_RUNS =
        "288f,9,215,10,1e,7,18,9,1a,8,a,21,a,1b,1f,7,25,7,1d,6,7,6,b,21,6,6,14,7,13,7,67,15,1c,8," +
        "17,9,1a,8,a,21,a,1e,1c,8,25,6,1c,7,7,6,b,21,6,6,13,8,13,6,67,17,1b,8,17,a,18,9,a,21,a,20" +
        ",1a,8,25,7,1b,6,8,6,b,21,6,7,12,9,12,6,65,1a,19,9,17,a,18,9,a,21,a,21,18,9,26,6,1b,6,8,6" +
        ",b,21,7,6,12,9,12,6,64,c,5,b,18,a,16,a,18,9,a,21,a,22,17,a,25,6,1a,6,9,6,b,21,7,6,11,a,1" +
        "1,6,64,9,d,8,16,b,16,b,16,a,a,6,25,6,12,b,15,b,25,7,19,6,9,6,b,6,22,6,11,b,10,6,63,8,10," +
        "8,15,5,1,6,15,b,16,a,a,6,25,6,15,8,15,5,1,6,25,6,19,6,9,6,b,6,22,6,11,b,10,6,62,8,12,8,1" +
        "4,5,1,6,15,b,16,a,a,6,25,6,16,8,14,5,1,6,25,7,17,6,a,6,b,6,23,6,10,5,1,5,10,6,62,7,14,7," +
        "13,6,2,5,15,c,14,b,a,6,25,6,17,7,13,6,2,5,26,6,17,6,a,6,b,6,23,6,f,5,2,5,10,5,62,7,16,7," +
        "12,5,3,6,14,c,14,5,1,5,a,6,25,6,18,6,13,5,3,6,25,6,16,6,b,6,b,6,23,6,f,5,2,6,e,6,62,6,17" +
        ",7,11,6,3,6,14,6,1,5,14,5,1,5,a,6,25,6,18,7,11,6,3,6,25,7,15,6,b,6,b,6,24,5,f,5,3,5,e,6," +
        "61,7,18,7,10,6,4,6,13,6,1,6,12,5,2,5,a,6,25,6,18,7,11,6,4,6,25,6,15,6,b,6,b,6,24,6,d,6,3" +
        ",5,e,6,61,6,19,7,10,5,5,6,13,6,2,5,12,5,2,5,a,6,25,6,18,7,11,5,5,6,25,6,14,6,c,6,b,6,24," +
        "6,d,5,4,6,d,5,62,6,1a,2,13,6,6,6,12,6,2,5,12,5,2,5,a,6,25,6,18,7,10,6,6,6,24,7,13,6,c,6," +
        "b,6,24,6,d,5,4,6,c,6,61,7,2f,6,6,6,12,6,2,6,10,5,3,5,a,6,25,6,18,6,11,6,6,6,25,6,13,6,c," +
        "6,b,6,25,5,d,5,5,5,c,6,61,6,30,5,7,6,12,6,3,5,10,5,3,5,a,6,25,6,18,6,11,5,7,6,25,6,12,6," +
        "d,6,b,6,25,6,b,6,5,5,c,5,62,6,2f,6,8,6,11,6,3,5,10,5,3,5,a,6,25,6,17,7,10,6,8,6,25,6,11," +
        "6,d,6,b,6,25,6,b,5,6,6,b,5,62,6,2f,6,8,6,11,6,3,6,e,5,4,5,a,6,25,6,16,8,10,6,8,6,25,6,11" +
        ",5,e,6,b,6,25,6,b,5,6,6,a,6,61,7,2e,6,9,7,10,6,4,5,e,5,4,5,a,6,25,6,15,8,10,6,9,7,24,6,1" +
        "0,6,e,6,b,6,26,5,a,6,7,5,a,6,61,7,2e,6,a,6,10,6,4,5,e,4,5,5,a,6,25,6,12,a,11,6,a,6,25,6," +
        "f,6,e,6,b,6,26,6,9,5,8,5,a,5,62,7,2e,6,a,6,10,6,4,6,c,5,5,5,a,1f,c,21,12,6,a,6,25,6,e,6," +
        "f,6,b,1f,d,6,9,5,8,6,9,5,62,6,2e,6,c,6,f,6,5,5,c,5,5,5,a,1f,c,20,12,6,c,6,25,5,e,6,f,6,b" +
        ",1f,d,6,9,5,9,5,8,6,62,6,2e,6,c,6,f,6,5,5,c,4,6,5,a,1f,c,1f,13,6,c,6,25,6,d,5,10,6,b,1f," +
        "e,5,8,6,9,5,8,6,62,6,2e,5,d,7,e,6,5,6,a,5,6,5,a,1f,c,1d,15,5,d,7,24,6,c,6,10,6,b,1f,e,5," +
        "8,5,a,6,7,5,63,7,2c,6,e,6,e,6,6,5,a,5,6,5,a,1f,c,19,18,6,e,6,25,6,b,6,10,6,b,1f,e,6,7,5," +
        "a,6,7,5,63,7,2c,6,e,6,e,6,6,5,a,4,7,5,a,6,25,6,b,8,18,6,e,6,25,6,b,5,11,6,b,6,28,5,7,5,b" +
        ",5,6,6,63,7,2b,6,f,7,d,6,6,6,8,5,7,5,a,6,25,6,d,8,15,6,f,7,25,5,a,6,11,6,b,6,28,5,6,6,b," +
        "5,6,5,65,6,2b,1c,d,6,7,5,8,5,7,5,a,6,25,6,e,8,14,1c,25,6,9,5,12,6,b,6,28,5,6,5,c,6,5,5,6" +
        "5,6,2b,1d,c,6,7,5,8,4,8,5,a,6,25,6,f,8,13,1d,24,6,8,6,12,6,b,6,28,6,5,5,c,6,5,5,65,6,2a," +
        "1e,c,6,7,6,6,5,8,5,a,6,25,6,10,8,11,1e,25,5,8,6,12,6,b,6,29,5,4,6,d,5,4,6,65,6,1c,2,c,1e" +
        ",c,6,8,5,6,5,8,5,a,6,25,6,11,7,11,1e,25,6,7,5,13,6,b,6,29,5,4,5,e,5,4,5,66,7,1a,6,8,20,b" +
        ",6,8,5,6,4,9,5,a,6,25,6,12,7,f,20,24,6,6,6,13,6,b,6,29,5,4,5,e,6,3,5,67,6,1a,6,8,6,14,6," +
        "b,6,8,6,4,5,9,5,a,6,25,6,12,8,e,6,14,6,25,5,6,6,13,6,b,6,29,5,4,5,f,5,3,5,67,6,1a,6,8,6," +
        "14,7,a,6,9,5,4,5,9,5,a,6,25,6,13,8,d,6,14,7,24,6,5,5,14,6,b,6,2a,5,2,6,f,5,2,6,67,7,18,7" +
        ",7,6,15,7,a,6,9,5,4,4,a,5,a,6,25,6,14,7,c,6,15,7,25,5,4,6,14,6,b,6,2a,5,2,5,10,5,2,5,69," +
        "6,18,6,8,6,16,7,9,6,9,6,2,5,a,5,a,6,25,6,14,8,b,6,16,7,24,5,4,5,15,6,b,6,2a,5,2,5,10,5,2" +
        ",5,69,7,16,7,8,6,16,7,9,6,a,5,2,5,a,5,a,6,25,6,15,7,b,6,16,7,24,6,3,5,15,6,b,6,2a,5,2,5," +
        "11,5,1,5,6a,7,14,7,8,6,18,6,9,6,a,5,2,4,b,5,a,6,25,6,15,8,9,6,18,6,25,5,2,6,15,6,b,6,2b," +
        "a,12,5,1,4,6b,8,12,8,8,6,18,7,8,6,a,b,b,5,a,6,25,6,16,8,8,6,18,7,24,5,2,5,16,6,b,6,2b,a," +
        "12,a,6c,8,10,8,8,7,18,7,8,6,b,a,b,5,a,6,25,6,17,7,7,7,18,7,25,5,1,5,16,6,b,6,2b,a,12,a,6" +
        "d,9,c,9,9,6,1a,7,7,6,b,9,c,5,a,6,25,6,17,8,6,6,1a,7,24,a,17,6,b,6,2b,a,13,9,6e,c,5,b,a,6" +
        ",1a,7,7,6,b,9,c,5,a,22,9,6,18,8,5,6,1a,7,24,a,17,6,b,22,10,8,14,8,70,1a,a,7,1b,6,7,6,c,8" +
        ",c,5,a,22,9,6,19,7,4,7,1b,6,25,9,17,6,b,22,10,8,14,8,71,18,b,6,1c,7,6,6,c,7,d,5,a,22,9,6" +
        ",19,8,3,6,1c,7,24,8,18,6,b,22,10,8,15,7,73,15,b,7,1c,7,6,6,c,7,d,5,a,22,9,6,1a,7,2,7,1c," +
        "7,24,8,18,6,b,22,11,7,15,7,75,11,d,7,1d,7,5,6,d,5,e,5,a,22,9,6,1a,8,1,7,1d,7,24,6,19,6,b" +
        ",22,11,6,16,6,79,a,551b,a,25,9,7a,a,162,10,1f,10,1e,7,18,6,18,6,12,10,21,25,6,21,8,7,18," +
        "7,3,25,22,8,1b,8,1c,8,28,15,1a,15,1c,8,17,7,17,6,f,15,1f,25,6,21,8,8,16,7,4,25,1f,d,16,e" +
        ",16,e,24,18,17,17,1b,8,17,8,16,6,e,18,1d,25,6,21,9,7,16,6,5,25,1d,11,12,12,12,12,21,1a,1" +
        "4,1a,19,9,17,8,16,6,d,1a,1c,25,6,21,a,7,14,6,6,25,1c,13,f,15,f,15,1f,b,6,b,12,c,5,b,18,a" +
        ",16,9,15,6,c,b,6,b,1b,25,6,21,b,7,12,7,6,25,1b,15,d,17,d,17,1d,8,d,9,10,9,d,8,16,b,16,a," +
        "14,6,b,8,d,9,29,7,15,6,26,7,11,7,16,7,29,8,7,8,c,8,8,8,c,8,8,8,1c,7,10,7,f,8,10,8,15,5,1" +
        ",6,15,a,14,6,b,7,10,7,2a,6,15,6,27,7,10,6,18,6,28,7,a,7,b,7,b,7,b,7,b,7,1b,7,12,7,d,8,12" +
        ",8,14,5,1,6,15,b,13,6,a,7,12,7,29,6,15,6,28,7,e,6,19,6,28,6,c,7,a,6,d,7,a,6,d,7,1a,6,14," +
        "6,d,7,14,7,13,6,2,5,15,c,12,6,a,6,14,6,29,6,15,6,28,8,c,7,19,6,27,6,e,6,9,6,f,6,9,6,f,6," +
        "1a,6,14,6,c,7,16,7,12,5,3,6,14,c,12,6,a,6,14,6,29,6,15,6,29,7,b,7,1a,6,27,6,e,6,9,6,10,6" +
        ",8,6,10,6,19,6,15,6,b,6,17,7,11,6,3,6,14,d,11,6,a,6,15,6,28,6,15,6,2a,7,9,7,1b,6,26,6,10" +
        ",6,7,6,11,6,7,6,11,6,19,6,15,6,a,7,18,7,10,6,4,6,13,6,1,7,10,6,a,6,15,6,28,6,15,6,2b,7,8" +
        ",6,1c,6,26,6,10,5,8,6,11,6,7,6,11,6,19,6,15,6,a,6,19,7,10,5,5,6,13,6,1,7,10,6,a,6,15,6,2" +
        "8,6,15,6,2b,7,7,7,1c,6,26,5,1e,6,11,6,7,6,11,6,19,6,25,6,1a,2,13,6,6,6,12,6,2,7,f,6,a,6," +
        "43,6,15,6,2c,7,5,7,1d,6,26,5,1f,5,11,6,8,5,11,6,19,7,23,7,2f,6,6,6,12,6,3,7,e,6,a,7,42,6" +
        ",15,6,2d,7,3,7,1e,6,25,6,35,6,1e,6,19,8,22,6,30,5,7,6,12,6,3,7,e,6,a,8,41,6,15,6,2d,7,3," +
        "7,1e,6,25,6,35,6,1e,6,1a,9,20,6,2f,6,8,6,11,6,4,7,d,6,b,9,3f,6,15,6,2e,7,1,7,1f,6,25,5,8" +
        ",7,26,7,1d,7,1a,c,1d,6,2f,6,8,6,11,6,5,7,c,6,b,c,3c,6,15,6,2f,d,20,6,25,5,5,c,24,6,1e,6," +
        "1c,f,18,7,2e,6,9,7,10,6,5,7,c,6,c,f,38,6,15,6,2f,c,21,6,25,5,3,10,21,7,1d,7,1d,12,14,7,2" +
        "e,6,a,6,10,6,6,7,b,6,d,12,34,6,15,6,30,b,21,6,25,5,2,12,20,6,1e,6,1f,15,10,7,2e,6,a,6,10" +
        ",6,7,7,a,6,e,15,30,6,15,1f,18,9,22,6,25,5,1,14,1e,7,1d,7,21,15,e,6,2e,6,c,6,f,6,7,7,a,6," +
        "10,15,2e,6,15,1f,19,7,23,6,24,c,8,8,1c,7,1d,7,25,14,c,6,2e,6,c,6,f,6,8,7,9,6,13,14,2c,6," +
        "15,1f,19,8,22,6,24,b,a,7,1b,7,1d,7,29,12,b,6,2e,5,d,7,e,6,9,7,8,6,16,12,2b,6,15,1f,18,9," +
        "22,6,24,a,c,7,19,8,1c,8,2d,f,a,7,2c,6,e,6,e,6,9,7,8,6,1a,f,2a,6,15,1f,17,b,21,6,24,9,e,6" +
        ",18,8,1c,8,32,c,9,7,2c,6,e,6,e,6,a,7,7,6,1e,c,29,6,15,6,2f,d,20,6,24,8,10,6,16,8,1c,8,36" +
        ",a,8,7,2b,6,f,7,d,6,b,7,6,6,21,a,28,6,15,6,2f,d,20,6,24,8,10,6,15,8,1c,8,39,8,9,6,2b,1c," +
        "d,6,b,7,6,6,23,8,28,6,15,6,2e,7,1,7,1f,6,24,7,11,6,14,8,1c,8,3b,8,8,6,2b,1d,c,6,c,7,5,6," +
        "24,8,27,6,15,6,2d,7,2,8,1e,6,25,6,12,5,13,8,1c,8,3d,7,8,6,2a,1e,c,6,d,7,4,6,25,7,27,6,15" +
        ",6,2c,7,4,8,1d,6,25,6,12,6,10,8,1c,8,22,6,18,6,8,6,1c,2,c,1e,c,6,d,7,4,6,8,6,18,6,27,6,1" +
        "5,6,2c,7,5,7,1d,6,25,6,12,6,f,8,1c,8,23,6,18,6,8,7,1a,6,8,20,b,6,e,7,3,6,8,6,18,6,27,6,1" +
        "5,6,2b,7,7,7,1c,6,25,6,12,6,e,8,1c,8,24,6,18,6,9,6,1a,6,8,6,14,6,b,6,f,7,2,6,8,6,18,6,27" +
        ",6,15,6,2a,7,8,8,1b,6,25,6,12,6,d,8,1c,8,25,6,18,6,9,6,1a,6,8,6,14,7,a,6,f,7,2,6,8,6,18," +
        "6,27,6,15,6,2a,7,9,7,1b,6,25,6,12,5,d,8,1c,8,26,7,17,6,9,7,18,7,7,6,15,7,a,6,10,7,1,6,8," +
        "7,17,6,27,6,15,6,29,7,b,7,1a,6,25,6,12,5,c,8,1c,8,28,6,17,6,a,6,18,6,8,6,16,7,9,6,11,d,9" +
        ",6,17,6,27,6,15,6,28,7,c,8,19,6,26,6,10,6,b,7,1d,7,2a,7,15,7,a,7,16,7,8,6,16,7,9,6,11,d," +
        "9,7,15,7,27,6,15,6,27,7,e,8,18,6,26,6,10,6,a,7,1d,7,2c,7,14,6,c,7,14,7,8,6,18,6,9,6,12,c" +
        ",a,7,14,6,28,6,15,6,27,7,f,7,18,6,26,7,f,6,9,7,1d,7,2d,8,12,7,c,8,12,8,8,6,18,7,8,6,13,b" +
        ",a,8,12,7,28,6,15,6,26,7,10,8,17,6,27,6,e,6,9,7,1d,7,2f,9,e,8,e,8,10,8,8,7,18,7,8,6,13,b" +
        ",b,9,e,8,29,6,15,6,25,7,12,8,16,6,27,7,c,7,9,7,1d,7,30,c,6,b,10,9,c,9,9,6,1a,7,7,6,14,a," +
        "c,c,6,b,2a,6,15,6,24,8,13,7,16,6,28,7,a,7,9,7,1d,7,32,1b,12,c,5,b,a,6,1a,7,7,6,15,9,d,1b" +
        ",2b,6,15,22,8,7,15,7,15,6,29,8,6,8,a,1d,7,1d,1d,19,14,1a,a,7,1b,6,7,6,15,9,e,19,2c,6,15," +
        "22,7,7,16,8,14,6,29,16,9,1e,6,1e,1f,16,16,18,b,6,1c,7,6,6,16,8,10,16,2d,6,15,22,6,7,18,7" +
        ",14,6,2b,13,a,1e,6,1e,21,12,1a,15,b,7,1c,7,6,6,17,7,12,12,2f,6,15,22,5,8,19,7,13,6,2c,10" +
        ",c,1e,6,1e,25,a,20,11,d,7,1d,7,5,6,17,7,16,a,33,6,15,22,5,7,1a,8,12,6,2e,d,d,1e,6,1e,52," +
        "a,16b,8,1166"
}
