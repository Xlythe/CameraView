package com.xlythe.sample.camera

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.xlythe.view.camera.Histogram
import com.xlythe.view.camera.Waveform

/** The exposure tools the scope button steps through, in order, with the label each shows. */
enum class ScopeMode(val label: String) {
    OFF("Scopes off"),
    HISTOGRAM("Histogram"),
    WAVEFORM("Waveform"),
    ZEBRAS("Zebras"),
    FALSE_COLOR("False colour");

    /** The tool after this one, back to off after the last. */
    fun next(): ScopeMode = entries[(ordinal + 1) % entries.size]
}

/** How much brighter than its share of the column a waveform level is drawn. */
private const val WAVEFORM_GAIN = 6

/** Draws the histogram the camera reports: luma filled, red, green and blue as lines. */
@Composable
fun HistogramScope(histogram: Histogram?, modifier: Modifier = Modifier) {
    Canvas(modifier.background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(4.dp)) {
        histogram ?: return@Canvas
        val tallest = (0 until Histogram.LEVELS).maxOf { histogram.getLuma(it) }.coerceAtLeast(1)
        drawPath(histogramPath(tallest, close = true) { histogram.getLuma(it) },
            Color(0x99FFFFFF))
        val stroke = Stroke(width = 1.dp.toPx())
        drawPath(histogramPath(tallest) { histogram.getRed(it) }, Color(0xCCFF5252), style = stroke)
        drawPath(histogramPath(tallest) { histogram.getGreen(it) }, Color(0xCC69F0AE), style = stroke)
        drawPath(histogramPath(tallest) { histogram.getBlue(it) }, Color(0xCC448AFF), style = stroke)
    }
}

/** One channel of a histogram as a line across the scope, closed below for a fill. */
private fun DrawScope.histogramPath(tallest: Int, close: Boolean = false,
        count: (level: Int) -> Int): Path = Path().apply {
    val step = size.width / (Histogram.LEVELS - 1)
    for (level in 0 until Histogram.LEVELS) {
        val point = Offset(level * step,
            size.height * (1f - (count(level).toFloat() / tallest).coerceAtMost(1f)))
        when {
            level > 0 -> lineTo(point.x, point.y)
            close -> { moveTo(0f, size.height); lineTo(point.x, point.y) }
            else -> moveTo(point.x, point.y)
        }
    }
    if (close) {
        lineTo(size.width, size.height)
        close()
    }
}

/** Draws the waveform the camera reports, white at the top as a waveform monitor draws it. */
@Composable
fun WaveformScope(waveform: Waveform?, modifier: Modifier = Modifier) {
    val trace = remember(waveform) { waveform?.let(::trace) }
    Canvas(modifier.background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(4.dp)) {
        trace ?: return@Canvas
        drawImage(trace, dstSize = IntSize(size.width.toInt(), size.height.toInt()),
            dstOffset = IntOffset.Zero, filterQuality = FilterQuality.Low)
    }
}

/** A waveform as an image, a pixel per column and level, each as bright as its count. */
private fun trace(waveform: Waveform): ImageBitmap? {
    val columns = waveform.columnCount
    if (columns == 0) {
        return null
    }
    val rows = waveform.rowCount.coerceAtLeast(1)
    val pixels = IntArray(columns * Waveform.LEVELS)
    for (column in 0 until columns) {
        for (level in 0 until Waveform.LEVELS) {
            val alpha = (waveform.getCount(column, level) * 255 * WAVEFORM_GAIN / rows)
                .coerceAtMost(255)
            pixels[(Waveform.LEVELS - 1 - level) * columns + column] = (alpha shl 24) or 0xFFFFFF
        }
    }
    return Bitmap.createBitmap(pixels, columns, Waveform.LEVELS,
        Bitmap.Config.ARGB_8888).asImageBitmap()
}
