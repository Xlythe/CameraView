package com.xlythe.camera.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.time.Duration

/**
 * Shows [media], as a capture returns it: a picture, upright as its orientation says, or a
 * video, which [state] plays and pauses. It's placed as Compose's Image places a picture of its
 * shape over the space [modifier] gives it: scaled by [contentScale] and placed by [alignment],
 * with nothing drawn outside it.
 *
 * The viewer has no background, controls or text of its own: whatever is behind it shows until
 * the media does, or where it fails, and an app draws its own controls from [state]. Taps reach
 * the app. A video stops and lets go of its player as the call leaves the composition, or as
 * [media] changes. Closing [media] is the app's, once nothing shows it.
 *
 * While a video plays, the viewer reads its position each frame, as an animation runs, so a UI
 * test of a screen with a playing video steps the test's clock or pauses the video first.
 *
 * @param media What to show.
 * @param modifier Modifier for layout. The viewer has no size of its own, so it's sized here.
 * @param state Plays a video, and says where it is. See [rememberPlaybackState].
 * @param contentScale How the media is scaled to the viewer.
 * @param alignment Where the scaled media sits in the viewer.
 */
@Composable
public fun MediaViewer(
    media: Media,
    modifier: Modifier = Modifier,
    state: PlaybackState = rememberPlaybackState(),
    contentScale: ContentScale = ContentScale.Fit,
    alignment: Alignment = Alignment.Center,
) {
    val platform = rememberMediaPlatform()
    BoxWithConstraints(modifier.clipToBounds()) {
        val bounds = IntSize(constraints.maxWidthOrMin(), constraints.maxHeightOrMin())
        // Keyed, so other media is a new piece of composition and the last one's player leaves.
        key(media, platform) {
            if (media.mimeType.isVideo) {
                VideoContent(media, platform, state, bounds, contentScale, alignment)
            } else {
                PictureContent(media, platform, state, bounds, contentScale, alignment)
            }
        }
    }
}

/** Decodes [media]'s picture at the viewer's size, upright, and shows it. */
@Composable
private fun PictureContent(
    media: Media,
    platform: MediaPlatform,
    state: PlaybackState,
    bounds: IntSize,
    contentScale: ContentScale,
    alignment: Alignment,
) {
    var picture by remember { mutableStateOf<ImageBitmap?>(null) }
    var failure by remember { mutableStateOf<MediaFailure?>(null) }
    val currentState by rememberUpdatedState(state)
    // A new state learns what shows from scratch.
    LaunchedEffect(state) {
        state.reset(video = false)
        if (picture != null) state.pictureShown() else failure?.let(state::failed)
    }
    // The size it's decoded for, which only a larger viewer decodes it again for.
    val decodeSize = rememberCoveringSize(bounds)
    LaunchedEffect(decodeSize) {
        if (decodeSize.width <= 0 || decodeSize.height <= 0) return@LaunchedEffect
        try {
            picture = decodeUpright(platform, media, decodeSize)
            currentState.pictureShown()
        } catch (e: MediaException) {
            // A picture already shown stays, where a larger one can't be decoded.
            if (picture == null) {
                failure = e.failure
                currentState.failed(e.failure)
            }
        }
    }
    picture?.let {
        Image(it, null, Modifier.fillMaxSize(), alignment, contentScale)
    }
}

/** Opens [media]'s video, binds it to [state] while it's shown, and shows its frames. */
@Composable
private fun VideoContent(
    media: Media,
    platform: MediaPlatform,
    state: PlaybackState,
    bounds: IntSize,
    contentScale: ContentScale,
    alignment: Alignment,
) {
    var player by remember { mutableStateOf<VideoPlayer?>(null) }
    // A new state opens the video again, for it alone to play.
    LaunchedEffect(state) {
        val playback = state
        playback.reset(video = true)
        val source = media.source ?: return@LaunchedEffect playback.failed(MediaFailure.NotFound)
        val file = try {
            platform.io.asFile(source, media.mimeType, media.orientation)
        } catch (e: MediaException) {
            return@LaunchedEffect playback.failed(e.failure)
        }
        val path = (file.source as MediaSource.File).path
        // What the video says arrives from any thread, and is applied here, on the main thread.
        val events = Channel<VideoEvent>(Channel.UNLIMITED)
        val opened = platform.openVideo(path) { events.trySend(it) }
        try {
            playback.bind(opened)
            player = opened
            launch { for (event in events) playback.apply(event) }
            // Reads the position each frame while it plays, and asks for no frames otherwise.
            snapshotFlow { playback.isPlaying && playback.status == PlaybackStatus.Ready }.collectLatest { playing ->
                if (playing) while (true) withFrameNanos { playback.follow(opened) }
            }
        } finally {
            player = null
            playback.unbind(opened)
            // The file is deleted only once the player has let go of it, which a system that
            // locks open files needs.
            withContext(NonCancellable) {
                opened.release()
                file.close()
            }
        }
    }
    val layoutDirection = LocalLayoutDirection.current
    player?.let { open ->
        val size = state.videoSize
        val placement = size?.let { placement(it, bounds, contentScale, alignment, layoutDirection) }
        open.Content(placement, Modifier.fillMaxSize())
    }
}

/**
 * Shows a small picture of [media]: a picture scaled down to the space [modifier] gives it, or
 * the frame of a video showing at [position], upright, placed by [contentScale] and [alignment].
 *
 * It decodes only what that space needs, so a grid of them stays light; it shows nothing until
 * it has decoded, or where it can't, and has no background of its own. Closing [media] is the
 * app's, once nothing shows it.
 *
 * @param media What to show.
 * @param modifier Modifier for layout. The thumbnail has no size of its own, so it's sized here.
 * @param position For a video, the moment whose frame it shows.
 * @param contentScale How the picture is scaled to the thumbnail.
 * @param alignment Where the scaled picture sits in the thumbnail.
 */
@Composable
public fun MediaThumbnail(
    media: Media,
    modifier: Modifier = Modifier,
    position: Duration = Duration.ZERO,
    contentScale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
) {
    val platform = rememberMediaPlatform()
    BoxWithConstraints(modifier.clipToBounds()) {
        val bounds = IntSize(constraints.maxWidthOrMin(), constraints.maxHeightOrMin())
        val decodeSize = rememberCoveringSize(bounds)
        var picture by remember(media, platform, position) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(media, platform, position, decodeSize) {
            if (decodeSize.width <= 0 || decodeSize.height <= 0) return@LaunchedEffect
            picture = try {
                thumbnail(platform, media, position, decodeSize)
            } catch (e: MediaException) {
                null
            }
        }
        picture?.let { Image(it, null, Modifier.fillMaxSize(), alignment, contentScale) }
    }
}

/**
 * A size that covers every [bounds] seen so far, so a picture decoded for it is decoded again
 * only as the space grows past it, and not on every step of a resize.
 */
@Composable
private fun rememberCoveringSize(bounds: IntSize): IntSize {
    var covering by remember { mutableStateOf(IntSize.Zero) }
    if (bounds.width > covering.width || bounds.height > covering.height) {
        covering = IntSize(maxOf(bounds.width, covering.width), maxOf(bounds.height, covering.height))
    }
    return covering
}

/** [media]'s picture, upright, covering [size]. */
internal suspend fun decodeUpright(platform: MediaPlatform, media: Media, size: IntSize): ImageBitmap {
    val source = media.source ?: throw MediaException(MediaFailure.NotFound)
    platform.io.asFile(source, media.mimeType, media.orientation).use { file ->
        val path = (file.source as MediaSource.File).path
        // The stored pixels lie across where the picture turns a quarter.
        val stored = if (media.orientation.rotationDegrees % 180 == 0) size else IntSize(size.height, size.width)
        return platform.picture(path, media.mimeType, stored).upright(media.orientation)
    }
}

/** A small picture of [media], upright and covering [size]: for a video, its frame at [position]. */
internal suspend fun thumbnail(
    platform: MediaPlatform,
    media: Media,
    position: Duration,
    size: IntSize,
): ImageBitmap {
    if (!media.mimeType.isVideo) return decodeUpright(platform, media, size)
    val source = media.source ?: throw MediaException(MediaFailure.NotFound)
    platform.io.asFile(source, media.mimeType, media.orientation).use { file ->
        // The platform turns the frame as the file says, which is what the orientation says too.
        return platform.videoFrame((file.source as MediaSource.File).path, position, size)
    }
}

/** Whether this is a kind of video, which plays, rather than a picture. */
internal val MimeType.isVideo: Boolean
    get() = value.startsWith("video/")

/**
 * Where content of [content]'s size shows in [bounds], scaled by [contentScale] and placed by
 * [alignment] as Compose's Image places a picture, or null where either is empty.
 */
internal fun placement(
    content: IntSize,
    bounds: IntSize,
    contentScale: ContentScale,
    alignment: Alignment,
    layoutDirection: LayoutDirection,
): IntRect? {
    if (content.width <= 0 || content.height <= 0 || bounds.width <= 0 || bounds.height <= 0) {
        return null
    }
    val scale = contentScale.computeScaleFactor(content.toSize(), bounds.toSize())
    val scaled = IntSize(
        (content.width * scale.scaleX).roundToInt(), (content.height * scale.scaleY).roundToInt())
    val offset: IntOffset = alignment.align(scaled, bounds, layoutDirection)
    return IntRect(offset, scaled)
}

/**
 * This picture turned upright as [orientation] says: rotated clockwise by its degrees, then
 * mirrored left to right.
 */
internal fun ImageBitmap.upright(orientation: MediaOrientation): ImageBitmap {
    if (orientation == MediaOrientation.NORMAL) return this
    val quarter = orientation.rotationDegrees % 180 != 0
    val width = if (quarter) height else width
    val height = if (quarter) this.width else this.height
    val turned = ImageBitmap(width, height)
    val canvas = Canvas(turned)
    // The last transform set applies first: the turn, then the mirroring.
    if (orientation.isMirrored) {
        canvas.translate(width.toFloat(), 0f)
        canvas.scale(-1f, 1f)
    }
    when (orientation.rotationDegrees) {
        90 -> canvas.translate(width.toFloat(), 0f)
        180 -> canvas.translate(width.toFloat(), height.toFloat())
        270 -> canvas.translate(0f, height.toFloat())
    }
    canvas.rotate(orientation.rotationDegrees.toFloat())
    canvas.drawImage(this, Offset.Zero, Paint())
    return turned
}

/** The largest width the constraints allow, or the smallest where they're unbounded. */
private fun androidx.compose.ui.unit.Constraints.maxWidthOrMin(): Int =
    if (hasBoundedWidth) maxWidth else minWidth

/** The largest height the constraints allow, or the smallest where they're unbounded. */
private fun androidx.compose.ui.unit.Constraints.maxHeightOrMin(): Int =
    if (hasBoundedHeight) maxHeight else minHeight
