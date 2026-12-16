@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.AVFoundation.AVCaptureFlashModeAuto
import platform.AVFoundation.AVCaptureFlashModeOff
import platform.AVFoundation.AVCaptureFlashModeOn
import platform.AVFoundation.AVCapturePhoto
import platform.AVFoundation.AVCapturePhotoCaptureDelegateProtocol
import platform.AVFoundation.AVCapturePhotoFileDataRepresentationCustomizerProtocol
import platform.AVFoundation.AVCapturePhotoOutput
import platform.AVFoundation.AVCapturePhotoSettings
import platform.AVFoundation.AVCaptureResolvedPhotoSettings
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVErrorSessionNotRunning
import platform.AVFoundation.AVErrorUnknown
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVVideoCodecKey
import platform.AVFoundation.AVVideoCodecTypeHEVC
import platform.AVFoundation.AVVideoCodecTypeJPEG
import platform.AVFoundation.fileDataRepresentation
import platform.AVFoundation.fileDataRepresentationWithCustomizer
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSLock
import platform.Foundation.NSNumber
import platform.Foundation.create
import platform.darwin.NSObject
import platform.posix.memcpy

/**
 * AVFoundation's photo pipeline on [session]: an AVCapturePhotoOutput added to it, which encodes
 * each picture in the camera's hardware, tags the EXIF orientation its connection turns and
 * mirrors the frames by, and has the metadata replaced before the file is written. Nothing is
 * encoded twice: the camera's own file is the picture's file.
 */
internal class AvfPhotoOutput(
    /** The capture session the camera streams into. */
    private val session: AVCaptureSession,
) : PhotoOutput {
    /** AVFoundation's photo output. */
    private val output = AVCapturePhotoOutput()

    /** Guards [pending]: AVFoundation calls each delegate on a queue of its own. */
    private val lock = NSLock()

    /** The delegates of the pictures under way, which AVFoundation holds only weakly. */
    private val pending = mutableSetOf<NSObject>()

    /** Whether the session took the output. */
    val isAdded: Boolean

    init {
        session.beginConfiguration()
        isAdded = session.canAddOutput(output)
        if (isAdded) session.addOutput(output)
        session.commitConfiguration()
    }

    override val codecs: Set<PhotoCodec>
        get() = output.availablePhotoCodecTypes.mapNotNull {
            when (it) {
                AVVideoCodecTypeJPEG -> PhotoCodec.JPEG
                AVVideoCodecTypeHEVC -> PhotoCodec.HEIF
                else -> null
            }
        }.toSet() + if (rawFormat() != null) setOf(PhotoCodec.RAW) else emptySet()

    /**
     * The RAW pixel format a picture is taken in: the first Bayer one, as a DNG editor expects
     * the sensor's readings, else the first listed; null where the camera lists none.
     */
    private fun rawFormat(): UInt? {
        val formats = output.availableRawPhotoPixelFormatTypes.mapNotNull { (it as? NSNumber)?.unsignedIntValue }
        return formats.firstOrNull { AVCapturePhotoOutput.isBayerRAWPixelFormat(it) } ?: formats.firstOrNull()
    }

    override val flashModes: Set<PhotoFlash>
        get() = output.supportedFlashModes.mapNotNull {
            when ((it as? NSNumber)?.longValue) {
                AVCaptureFlashModeOff -> PhotoFlash.OFF
                AVCaptureFlashModeOn -> PhotoFlash.ON
                AVCaptureFlashModeAuto -> PhotoFlash.AUTO
                else -> null
            }
        }.toSet()

    override fun capture(
        settings: PhotoSettings,
        metadata: (Map<Any?, Any?>) -> Map<Any?, Any?>,
        done: (PhotoResult) -> Unit,
    ) {
        val connection = output.connectionWithMediaType(AVMediaTypeVideo)
        if (connection == null || !connection.isEnabled() || !connection.isActive()) {
            done(PhotoResult.Failed(AVErrorSessionNotRunning))
            return
        }
        // As the preview's connection turns and mirrors the frames, which AVFoundation writes as
        // the picture's EXIF orientation rather than turning its pixels.
        if (connection.isVideoOrientationSupported()) {
            connection.videoOrientation = settings.orientation.videoOrientation
        }
        if (connection.isVideoMirroringSupported()) {
            connection.automaticallyAdjustsVideoMirroring = false
            connection.videoMirrored = settings.orientation.mirrored
        }
        val photoSettings = when (settings.codec) {
            PhotoCodec.RAW -> {
                val raw = rawFormat()
                if (raw == null) {
                    done(PhotoResult.Failed(AVErrorUnknown))
                    return
                }
                AVCapturePhotoSettings.photoSettingsWithRawPixelFormatType(raw)
            }
            else -> AVCapturePhotoSettings.photoSettingsWithFormat(
                mapOf<Any?, Any?>(
                    AVVideoCodecKey to if (settings.codec == PhotoCodec.HEIF) {
                        AVVideoCodecTypeHEVC
                    } else {
                        AVVideoCodecTypeJPEG
                    },
                ))
        }
        photoSettings.flashMode = when (settings.flash) {
            PhotoFlash.OFF -> AVCaptureFlashModeOff
            PhotoFlash.ON -> AVCaptureFlashModeOn
            PhotoFlash.AUTO -> AVCaptureFlashModeAuto
        }
        val delegate = PhotoDelegate(metadata) { delegate, result ->
            lock.lock()
            pending.remove(delegate)
            lock.unlock()
            done(result)
        }
        lock.lock()
        pending.add(delegate)
        lock.unlock()
        output.capturePhotoWithSettings(photoSettings, delegate)
    }

    override fun release() {
        session.beginConfiguration()
        if (isAdded) session.removeOutput(output)
        session.commitConfiguration()
    }
}

/**
 * Hears how one picture went, on AVFoundation's queue, and hands its file on once, with the
 * metadata [metadata] makes of the camera's.
 */
private class PhotoDelegate(
    /** Turns the camera's metadata into the file's. */
    private val metadata: (Map<Any?, Any?>) -> Map<Any?, Any?>,
    /** Takes this delegate and how the picture came out. */
    private val done: (PhotoDelegate, PhotoResult) -> Unit,
) : NSObject(), AVCapturePhotoCaptureDelegateProtocol {
    /** Whether [done] has been called; AVFoundation calls one delegate on one queue. */
    private var finished = false

    override fun captureOutput(
        output: AVCapturePhotoOutput,
        didFinishProcessingPhoto: AVCapturePhoto,
        error: NSError?,
    ) {
        if (finished) return
        finished = true
        if (error != null) {
            done(this, PhotoResult.Failed(error.code))
            return
        }
        val camera = didFinishProcessingPhoto.metadata.entries.associate { (key, value) ->
            key to value
        }
        val written = metadata(camera)
        val data = fileData(didFinishProcessingPhoto, written)
        done(
            this,
            if (data == null) PhotoResult.Failed(AVErrorUnknown)
            else PhotoResult.Taken(data.toByteArray(), written))
    }

    override fun captureOutput(
        output: AVCapturePhotoOutput,
        didFinishCaptureForResolvedSettings: AVCaptureResolvedPhotoSettings,
        error: NSError?,
    ) {
        // Always last: where the picture wasn't processed, this is how it failed.
        if (finished) return
        finished = true
        done(this, PhotoResult.Failed(error?.code ?: AVErrorUnknown))
    }

    /**
     * [photo]'s file with [metadata] in place of the camera's: through a customizer from iOS 14,
     * and before that by writing the camera's file again with it, which encodes it again.
     */
    private fun fileData(photo: AVCapturePhoto, metadata: Map<Any?, Any?>): NSData? =
        if (atLeastIos(14)) {
            photo.fileDataRepresentationWithCustomizer(MetadataCustomizer(metadata))
        } else {
            photo.fileDataRepresentation()?.let { withMetadata(it, metadata) }
        }
}

/** Tells AVFoundation to write [metadata] into a picture's file in place of its own. */
private class MetadataCustomizer(
    /** The file's metadata. */
    private val metadata: Map<Any?, Any?>,
) : NSObject(), AVCapturePhotoFileDataRepresentationCustomizerProtocol {
    override fun replacementMetadataForPhoto(photo: AVCapturePhoto): Map<Any?, *> = metadata
}

/** These bytes as Foundation data. */
@OptIn(BetaInteropApi::class)
internal fun ByteArray.toNSData(): NSData =
    if (isEmpty()) {
        NSData()
    } else {
        usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }
    }

/** The bytes of [this]. */
internal fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    val bytes = ByteArray(size)
    if (size > 0) bytes.usePinned { memcpy(it.addressOf(0), this.bytes, length) }
    return bytes
}
