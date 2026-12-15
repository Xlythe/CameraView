package com.xlythe.camera.compose

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.ceil
import kotlin.math.min

/**
 * Shows [media], a picture, with [edits], as [PictureExporter] writes it: a preview that follows
 * the edits as they change, decoded at the detail its space needs. It's sized and placed as
 * Compose's `Image` sizes and places a picture, the edited picture's proportions and all, by
 * [contentScale] and [alignment], and draws nothing else: no background, no controls, and
 * nothing while it decodes or where it can't.
 */
@Composable
public fun EditedPicture(
    media: Media,
    edits: PictureEdits,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    alignment: Alignment = Alignment.Center,
) {
    val platform = rememberPicturePlatform()
    val painter = remember(media, platform) { EditedPainter(media.orientation) }
    painter.edits = edits
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    val currentScale by rememberUpdatedState(contentScale)

    LaunchedEffect(painter) {
        val source = media.source ?: return@LaunchedEffect
        val file = try {
            platform.io.asFile(source, media.mimeType, media.orientation)
        } catch (e: MediaException) {
            return@LaunchedEffect
        }
        file.use {
            val path = (file.source as MediaSource.File).path
            val stored = try {
                platform.storedSize(path, media.mimeType)
            } catch (e: MediaException) {
                return@LaunchedEffect
            }
            painter.stored = stored
            // Decoded again only when the space or a crop asks for more detail than there is.
            snapshotFlow { decodeSize(stored, media.orientation, painter.edits, currentScale, bounds) }
                .collectLatest { needed ->
                    if (needed == null) return@collectLatest
                    val shown = painter.picture
                    if (shown != null && shown.width >= needed.width && shown.height >= needed.height) return@collectLatest
                    try {
                        painter.picture = platform.decode(path, media.mimeType, needed)
                    } catch (e: MediaException) {
                        // A picture already shown stays; one that can't be read shows nothing.
                    }
                }
        }
    }

    Image(
        painter = painter,
        contentDescription = null,
        modifier = modifier.onSizeChanged { bounds = it },
        alignment = alignment,
        contentScale = contentScale,
    )
}

/** Draws a decoded picture with edits, at the edited picture's proportions. */
private class EditedPainter(
    /** How the stored picture turns upright. */
    private val orientation: MediaOrientation,
) : Painter() {
    /** The edits drawn. */
    var edits by mutableStateOf(PictureEdits())

    /** The stored picture's size, once its header is read. */
    var stored by mutableStateOf<IntSize?>(null)

    /** The stored picture, decoded at some size, once it is. */
    var picture by mutableStateOf<ImageBitmap?>(null)

    override val intrinsicSize: Size
        get() = stored?.let { PictureRenderer.outputSize(it, orientation, edits).toSize() } ?: Size.Unspecified

    override fun DrawScope.onDraw() {
        val image = picture ?: return
        val geometry = EditGeometry(image.width, image.height, orientation, edits)
        clipRect {
            drawIntoCanvas { canvas ->
                PictureRenderer.draw(
                    canvas, image, orientation, edits,
                    Matrix3.scale(size.width / geometry.outputWidth.toDouble(), size.height / geometry.outputHeight.toDouble()),
                )
            }
        }
    }
}

/**
 * The stored size to decode a picture of [stored] size at, so that, edited, it shows as sharp as
 * its place in [bounds] allows; or null before there's a place.
 */
internal fun decodeSize(
    stored: IntSize,
    orientation: MediaOrientation,
    edits: PictureEdits,
    contentScale: ContentScale,
    bounds: IntSize,
): IntSize? {
    if (bounds.width <= 0 || bounds.height <= 0) return null
    val output = PictureRenderer.outputSize(stored, orientation, edits)
    val factor = contentScale.computeScaleFactor(output.toSize(), bounds.toSize())
    val scale = min(1f, maxOf(factor.scaleX, factor.scaleY))
    return IntSize(
        min(stored.width, ceil(stored.width * scale).toInt().coerceAtLeast(1)),
        min(stored.height, ceil(stored.height * scale).toInt().coerceAtLeast(1)),
    )
}
