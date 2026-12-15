package com.xlythe.camera.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.AVFoundation.AVAssetImageGenerator
import platform.AVFoundation.AVAssetImageGeneratorSucceeded
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVLayerVideoGravityResize
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMutableComposition
import platform.AVFoundation.addMutableTrackWithMediaType
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerActionAtItemEndPause
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.actionAtItemEnd
import platform.AVFoundation.asset
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.naturalSize
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.preferredTransform
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.tracksWithMediaType
import platform.AVFoundation.valueWithCMTime
import platform.AVFoundation.volume
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRef
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextSetInterpolationQuality
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGInterpolationHigh
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeRangeMake
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSTimer
import platform.Foundation.NSValue
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithURL
import platform.ImageIO.kCGImageSourceCreateThumbnailFromImageAlways
import platform.ImageIO.kCGImageSourceCreateThumbnailWithTransform
import platform.ImageIO.kCGImageSourceThumbnailMaxPixelSize
import platform.QuartzCore.CATransaction
import platform.UIKit.UIView
import platform.darwin.NSObjectProtocol
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.max
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

/** iOS's media, reading Photos for a [MediaSource.Library] item. */
@Composable
internal actual fun rememberPlatformMedia(): MediaPlatform =
    remember { IosMedia(MediaIo(library = PhotosLibrary())) }

/**
 * iOS's media: pictures decoded by ImageIO, frames by AVAssetImageGenerator, and video played by
 * AVPlayer.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosMedia(
    /** Reads media as a file. */
    override val io: MediaIo,
    /**
     * Whether videos play their sound: false only in tests, whose process on the simulator has
     * no sound to play to, and whose player fails a file with a sound track (-12746).
     */
    private val sound: Boolean = true,
) : MediaPlatform {
    override suspend fun picture(path: String, mimeType: MimeType, size: IntSize): ImageBitmap =
        withContext(Dispatchers.Default) {
            if (!NSFileManager.defaultManager.fileExistsAtPath(path)) {
                throw MediaException(MediaFailure.NotFound)
            }
            val url = CFBridgingRetain(NSURL.fileURLWithPath(path))
            try {
                val source = CGImageSourceCreateWithURL(url?.reinterpret(), null)
                    ?: throw MediaException(MediaFailure.IoError)
                try {
                    // Read lazily, for its size alone.
                    val whole = CGImageSourceCreateImageAtIndex(source, 0u, null)
                        ?: throw MediaException(MediaFailure.IoError)
                    val width = CGImageGetWidth(whole).toInt()
                    val height = CGImageGetHeight(whole).toInt()
                    CGImageRelease(whole)
                    val scale = coverScale(width, height, size)
                    val side = max(1, ceil(max(width, height) * scale).toInt())
                    // The pixels as stored: the transform Exif's orientation gives is left out.
                    val options = CFBridgingRetain(mapOf<Any?, Any?>(
                        cfKey(kCGImageSourceCreateThumbnailFromImageAlways) to NSNumber(bool = true),
                        cfKey(kCGImageSourceCreateThumbnailWithTransform) to NSNumber(bool = false),
                        cfKey(kCGImageSourceThumbnailMaxPixelSize) to NSNumber(int = side),
                    ))
                    val image = try {
                        CGImageSourceCreateThumbnailAtIndex(source, 0u, options?.reinterpret())
                    } finally {
                        options?.let { CFRelease(it) }
                    } ?: throw MediaException(MediaFailure.IoError)
                    try {
                        image.toImageBitmap(CGImageGetWidth(image).toInt(), CGImageGetHeight(image).toInt())
                    } finally {
                        CGImageRelease(image)
                    }
                } finally {
                    CFRelease(source)
                }
            } finally {
                url?.let { CFRelease(it) }
            }
        }

    override suspend fun videoFrame(path: String, position: Duration, size: IntSize): ImageBitmap {
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) throw MediaException(MediaFailure.NotFound)
        val asset = AVURLAsset(uRL = NSURL.fileURLWithPath(path), options = null)
        val generator = AVAssetImageGenerator(asset = asset).apply {
            // Turned upright as the video says, and the very frame showing at the time.
            appliesPreferredTrackTransform = true
            requestedTimeToleranceBefore = CMTimeMake(0, 1)
            requestedTimeToleranceAfter = CMTimeMake(0, 1)
        }
        val length = CMTimeGetSeconds(asset.duration)
        val asked = position.inWholeMicroseconds.coerceAtLeast(0)
        // The last frame starts before the end, and a time past it finds no frame.
        val micros = if (length.isFinite() && length > 0) {
            minOf(asked, maxOf(0, (length * 1_000_000).toLong() - LAST_FRAME_MARGIN_US))
        } else {
            asked
        }
        val time = NSValue.valueWithCMTime(CMTimeMake(micros, 1_000_000))
        return suspendCancellableCoroutine { continuation ->
            generator.generateCGImagesAsynchronouslyForTimes(listOf(time)) { _, image, _, result, _ ->
                val frame = if (result == AVAssetImageGeneratorSucceeded && image != null) {
                    runCatching {
                        val width = CGImageGetWidth(image).toInt()
                        val height = CGImageGetHeight(image).toInt()
                        val scale = coverScale(width, height, size)
                        image.toImageBitmap(
                            max(1, ceil(width * scale).toInt()), max(1, ceil(height * scale).toInt()))
                    }.getOrNull()
                } else {
                    null
                }
                if (frame != null) {
                    continuation.resume(frame)
                } else {
                    continuation.resumeWithException(MediaException(MediaFailure.IoError))
                }
            }
            continuation.invokeOnCancellation { generator.cancelAllCGImageGeneration() }
        }
    }

    override fun openVideo(path: String, events: (VideoEvent) -> Unit): VideoPlayer =
        IosVideoPlayer(path, sound, events)

    private companion object {
        /** How far before the end a time past it is moved, to find the last frame. */
        const val LAST_FRAME_MARGIN_US = 1_000L
    }
}

/** How far a [width] by [height] picture scales down to cover [size]; 1 where it's no larger. */
internal fun coverScale(width: Int, height: Int, size: IntSize): Float {
    if (width <= 0 || height <= 0 || size.width <= 0 || size.height <= 0) return 1f
    return minOf(1f, max(size.width / width.toFloat(), size.height / height.toFloat()))
}

/**
 * An item of [path]'s pictures alone, turned as the file says, or of the whole file where it has
 * no pictures to take, which fails as the file does.
 */
@OptIn(ExperimentalForeignApi::class)
private fun silentItem(path: String): AVPlayerItem {
    val url = NSURL.fileURLWithPath(path)
    val asset = AVURLAsset(uRL = url, options = null)
    val tracks = asset.tracksWithMediaType(AVMediaTypeVideo).filterIsInstance<AVAssetTrack>()
    if (tracks.isEmpty()) return AVPlayerItem(uRL = url)
    val composition = AVMutableComposition.composition()
    val zero = CMTimeMake(0, 1)
    for (track in tracks) {
        val copy = composition.addMutableTrackWithMediaType(AVMediaTypeVideo, preferredTrackID = 0) ?: continue
        copy.insertTimeRange(CMTimeRangeMake(zero, asset.duration), ofTrack = track, atTime = zero, error = null)
        copy.preferredTransform = track.preferredTransform
    }
    return AVPlayerItem(asset = composition)
}

/** A CF string key, as Kotlin's maps take it. */
@OptIn(ExperimentalForeignApi::class)
private fun cfKey(ref: CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String

/** This picture drawn at [width] x [height], in Skia's RGBA. */
@OptIn(ExperimentalForeignApi::class)
private fun CGImageRef.toImageBitmap(width: Int, height: Int): ImageBitmap {
    val rowBytes = width * 4
    val pixels = ByteArray(rowBytes * height)
    val space = CGColorSpaceCreateDeviceRGB()
    try {
        pixels.usePinned { pinned ->
            // Red, green, blue and alpha bytes in that order, premultiplied, top row first.
            val context = CGBitmapContextCreate(
                pinned.addressOf(0), width.convert(), height.convert(), 8u, rowBytes.convert(), space,
                CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value,
            ) ?: throw MediaException(MediaFailure.IoError)
            try {
                CGContextSetInterpolationQuality(context, kCGInterpolationHigh)
                CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), this)
            } finally {
                CGContextRelease(context)
            }
        }
    } finally {
        CGColorSpaceRelease(space)
    }
    val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    return Image.makeRaster(info, pixels, rowBytes).toComposeImageBitmap()
}

/**
 * A video file played by AVPlayer, which turns it upright as the file says, drawn by an
 * AVPlayerLayer placed where the viewer puts the video.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosVideoPlayer(
    /** The file. */
    path: String,
    /** Whether it plays its sound, rather than its pictures alone. */
    sound: Boolean,
    /** Hears what the video says of itself, on the main thread. */
    private val events: (VideoEvent) -> Unit,
) : VideoPlayer {
    /** The file's item. */
    private val item = if (sound) AVPlayerItem(uRL = NSURL.fileURLWithPath(path)) else silentItem(path)

    /** The player, which pauses at the end rather than moving on. */
    internal val player = AVPlayer(playerItem = item).apply {
        actionAtItemEnd = AVPlayerActionAtItemEndPause
    }

    /** The layer that draws it, stretched to the placement, which already has its shape. */
    private val layer = AVPlayerLayer.playerLayerWithPlayer(player).apply {
        videoGravity = AVLayerVideoGravityResize
    }

    /**
     * Reads the item's status each 20 ms until it's ready or failed, as Kotlin can't observe a
     * key's value.
     */
    private var statusTimer: NSTimer? = null

    /** The notification observers to remove on close. */
    private val tokens = mutableListOf<NSObjectProtocol>()

    /** Whether the item is ready, from which it can seek. */
    private var ready = false

    /** Whether [close] has run, after which it says nothing more. */
    private var closed = false

    /** Where it's to show once ready, asked for before then, in microseconds. */
    private var pendingSeekMicros: Long? = null

    /** Its length once ready, in microseconds. */
    private var lengthMicros = 0L

    init {
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) {
            NSOperationQueue.mainQueue.addOperationWithBlock {
                if (!closed) events(VideoEvent.Failed(MediaFailure.NotFound))
            }
        }
        statusTimer = NSTimer.scheduledTimerWithTimeInterval(STATUS_INTERVAL_SECONDS, repeats = true) {
            statusChanged()
        }
        val center = NSNotificationCenter.defaultCenter
        tokens += center.addObserverForName(
            AVPlayerItemDidPlayToEndTimeNotification, item, NSOperationQueue.mainQueue) { ended() }
        tokens += center.addObserverForName(
            AVPlayerItemFailedToPlayToEndTimeNotification, item, NSOperationQueue.mainQueue) {
            if (!closed) events(VideoEvent.Failed(MediaFailure.IoError))
        }
    }

    override fun play() {
        player.play()
    }

    override fun pause() {
        player.pause()
    }

    override fun seekTo(position: Duration) {
        val micros = position.inWholeMicroseconds.coerceAtLeast(0)
        if (!ready) {
            pendingSeekMicros = micros
            return
        }
        seekMicros(micros)
    }

    /** Where it is, as the player says. */
    override val position: Duration
        get() {
            val seconds = CMTimeGetSeconds(player.currentTime())
            return if (seconds.isFinite() && seconds > 0) seconds.seconds else Duration.ZERO
        }

    /** Whether it plays again from the start at its end. */
    override var looping: Boolean = false

    /** How loud it plays, which the player takes at once. */
    override var volume: Float = 1f
        set(value) {
            field = value
            player.volume = value
        }

    @Composable
    override fun Content(placement: IntRect?, modifier: Modifier) {
        val place by rememberUpdatedState(placement)
        val density by rememberUpdatedState(LocalDensity.current.density)
        UIKitView(
            factory = {
                // Takes no touches, which reach the app, and shows nothing past the viewer.
                UIView(CGRectMake(0.0, 0.0, 0.0, 0.0)).apply {
                    userInteractionEnabled = false
                    clipsToBounds = true
                    layer.addSublayer(this@IosVideoPlayer.layer)
                }
            },
            modifier = modifier,
            // Reads both through state, so it runs again whenever either changes.
            update = { placeLayer(place, density) },
            onRelease = { layer.removeFromSuperlayer() },
            properties = UIKitInteropProperties(interactionMode = null, isNativeAccessibilityEnabled = false),
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        statusTimer?.invalidate()
        statusTimer = null
        tokens.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        tokens.clear()
        player.pause()
        player.replaceCurrentItemWithPlayerItem(null)
    }

    /** Places the layer at [placement], in pixels at [density] a point, or hides it. */
    private fun placeLayer(placement: IntRect?, density: Float) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if (placement == null) {
            layer.hidden = true
        } else {
            layer.frame = CGRectMake(
                placement.left / density.toDouble(), placement.top / density.toDouble(),
                placement.width / density.toDouble(), placement.height / density.toDouble())
            layer.hidden = false
        }
        CATransaction.commit()
    }

    /** Says the item is ready, with its length and upright size, or that it failed. */
    private fun statusChanged() {
        if (closed || ready) return
        when (item.status) {
            AVPlayerItemStatusReadyToPlay -> {
                ready = true
                statusTimer?.invalidate()
                statusTimer = null
                val seconds = CMTimeGetSeconds(item.duration)
                lengthMicros = if (seconds.isFinite() && seconds > 0) (seconds * 1_000_000).toLong() else 0L
                pendingSeekMicros?.let { seekMicros(it) }
                pendingSeekMicros = null
                events(VideoEvent.Ready(lengthMicros.microseconds, uprightSize()))
            }
            AVPlayerItemStatusFailed -> {
                statusTimer?.invalidate()
                statusTimer = null
                events(VideoEvent.Failed(MediaFailure.IoError))
            }
            else -> Unit
        }
    }

    /** At the end: plays again from the start, or says it ended. */
    private fun ended() {
        if (closed) return
        if (looping) {
            player.seekToTime(CMTimeMake(0, 1))
            player.play()
        } else {
            events(VideoEvent.Ended)
        }
    }

    /** Shows the frame at [micros], moved back onto the last frame where it's past the end. */
    private fun seekMicros(micros: Long) {
        val target = if (lengthMicros > 0) minOf(micros, lengthMicros) else micros
        val zero = CMTimeMake(0, 1)
        player.seekToTime(CMTimeMake(target, 1_000_000), toleranceBefore = zero, toleranceAfter = zero)
    }

    /** The video's size as shown: its stored size, turned as its transform says. */
    private fun uprightSize(): IntSize {
        val track = item.asset.tracksWithMediaType(AVMediaTypeVideo).firstOrNull() as? AVAssetTrack
            ?: return IntSize.Zero
        val (width, height) = track.naturalSize.useContents { width to height }
        // A quarter turn's matrix has its a and d at zero.
        val quarterTurn = track.preferredTransform.useContents { a == 0.0 && d == 0.0 }
        return if (quarterTurn) {
            IntSize(height.toInt(), width.toInt())
        } else {
            IntSize(width.toInt(), height.toInt())
        }
    }

    private companion object {
        /** How often the item's status is read until it's settled. */
        const val STATUS_INTERVAL_SECONDS = 0.02
    }
}
