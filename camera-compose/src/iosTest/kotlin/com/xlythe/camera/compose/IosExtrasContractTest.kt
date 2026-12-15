@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.reinterpret
import kotlinx.coroutines.runBlocking
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRef
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.NSData
import platform.Foundation.NSMutableData
import platform.Foundation.NSNumber
import platform.ImageIO.CGImageDestinationAddAuxiliaryDataInfo
import platform.ImageIO.CGImageDestinationAddImage
import platform.ImageIO.CGImageDestinationCreateWithData
import platform.ImageIO.CGImageDestinationFinalize
import platform.ImageIO.CGImageMetadataCreateXMPData
import platform.ImageIO.CGImageSourceCopyAuxiliaryDataInfoAtIndex
import platform.ImageIO.CGImageSourceCopyMetadataAtIndex
import platform.ImageIO.CGImageSourceCreateImageAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.kCGImageAuxiliaryDataInfoData
import platform.ImageIO.kCGImageAuxiliaryDataInfoDataDescription
import platform.ImageIO.kCGImageAuxiliaryDataTypeHDRGainMap
import platform.ImageIO.kCGImageAuxiliaryDataTypeISOGainMap

/**
 * [ExtrasContract] on ImageIO's codecs, in the simulator: ImageIO reads the gain maps back, and a
 * HEIF's XMP, which says where its clip is. A HEIF keeps its gain map where ImageIO writes one,
 * which the simulator's doesn't: it reads a gain map without the metadata it needs to write one.
 */
class IosExtrasContractTest : ExtrasContract() {
    override fun withExtras(test: suspend ExtrasScene.() -> Unit) {
        val scene = TestExtrasScene(
            TestEditScene({ IosPictures(it) }) { println("$it (iOS)") },
            readsGainMaps = true,
            heifKeepsGainMap = writesHeifGainMaps(),
            exactClips = true,
            gainMaps = { path ->
                val file = read(path)
                // ImageIO hands over a gain map's pixels only where they're grey or blue, green, red
                // and alpha; a JPEG's colour gain map it finds is decoded from its own bytes.
                gainMapOf(file) ?: PictureExtras.read(file).gainMap?.takeIf { findsGainMap(file) }?.let {
                    pixels(platform.decode(write("read-gain-map.jpg", it.jpeg), MimeType.JPEG, null))
                }
            },
            clips = { path -> clipOf(read(path)) },
        )
        try {
            runBlocking { scene.test() }
        } finally {
            scene.close()
        }
    }

    /** Whether ImageIO finds a gain map in [file]. */
    private fun findsGainMap(file: ByteArray): Boolean = withSource(file) { source ->
        listOf(kCGImageAuxiliaryDataTypeISOGainMap, kCGImageAuxiliaryDataTypeHDRGainMap).any { type ->
            CGImageSourceCopyAuxiliaryDataInfoAtIndex(source, 0u, type)?.also { CFRelease(it) } != null
        }
    }

    /**
     * The gain map ImageIO reads in [file], one byte a pixel, or four, as grey or colour pixels;
     * null where it finds none, or doesn't hand its pixels over.
     */
    private fun gainMapOf(file: ByteArray): Pixels? = withSource(file) { source ->
        for (type in listOf(kCGImageAuxiliaryDataTypeISOGainMap, kCGImageAuxiliaryDataTypeHDRGainMap)) {
            val info = CFBridgingRelease(CGImageSourceCopyAuxiliaryDataInfoAtIndex(source, 0u, type)) as? Map<*, *> ?: continue
            val data = (info[key(kCGImageAuxiliaryDataInfoData)] as? NSData)?.toByteArray() ?: return@withSource null
            val description = info[key(kCGImageAuxiliaryDataInfoDataDescription)] as Map<*, *>
            fun number(key: String) = (description[key] as NSNumber).intValue
            val width = number("Width")
            val height = number("Height")
            val rowBytes = number("BytesPerRow")
            val bytesPerPixel = rowBytes / width
            val argb = IntArray(width * height) { i ->
                val at = (i / width) * rowBytes + (i % width) * bytesPerPixel
                if (bytesPerPixel == 1) {
                    val v = data[at].toInt() and 0xFF
                    (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                } else {
                    // Blue, green, red and alpha.
                    (0xFF shl 24) or ((data[at + 2].toInt() and 0xFF) shl 16) or ((data[at + 1].toInt() and 0xFF) shl 8) or (data[at].toInt() and 0xFF)
                }
            }
            return@withSource Pixels(width, height, argb)
        }
        null
    }

    /** Whether ImageIO here writes a HEIF with the corpus's own gain map, as it read it. */
    private fun writesHeifGainMaps(): Boolean = withSource(ExtrasContract.ultraHdr()) { source ->
        val image = CGImageSourceCreateImageAtIndex(source, 0u, null) ?: return@withSource false
        val info = CGImageSourceCopyAuxiliaryDataInfoAtIndex(source, 0u, kCGImageAuxiliaryDataTypeISOGainMap)
        val out = CFBridgingRetain(NSMutableData())!!
        val type = CFBridgingRetain("public.heic")!!
        try {
            val destination = CGImageDestinationCreateWithData(out.reinterpret(), type.reinterpret(), 1u, null) ?: return@withSource false
            try {
                CGImageDestinationAddImage(destination, image, null)
                if (info != null) CGImageDestinationAddAuxiliaryDataInfo(destination, kCGImageAuxiliaryDataTypeISOGainMap, info)
                info != null && CGImageDestinationFinalize(destination)
            } finally {
                CFRelease(destination)
            }
        } finally {
            info?.let { CFRelease(it) }
            CGImageRelease(image)
            CFRelease(out)
            CFRelease(type)
        }
    }

    /** The motion photo's clip in [file]: where a JPEG's XMP says, or a HEIF's as ImageIO reads it. */
    private fun clipOf(file: ByteArray): ByteArray? {
        if (ExifBlock.isJpeg(file)) return PictureExtras.read(file).clip?.mp4
        val xmp = withSource(file) { source ->
            CGImageSourceCopyMetadataAtIndex(source, 0u, null)?.let { metadata ->
                try {
                    (CFBridgingRelease(CGImageMetadataCreateXMPData(metadata, null)) as? NSData)?.toByteArray()?.let { XmpPacket.parse(it) }
                } finally {
                    CFRelease(metadata)
                }
            }
        }
        return PictureExtras.clipIn(file, xmp)?.mp4
    }

    /** [ref], a constant of ImageIO's, as the string it is. */
    private fun key(ref: CFStringRef?): String = CFBridgingRelease(CFRetain(ref)) as String

    /** Runs [use] on an image source for [file]. */
    private inline fun <T> withSource(file: ByteArray, use: (platform.ImageIO.CGImageSourceRef) -> T): T {
        val data = CFBridgingRetain(file.toNSData())!!
        try {
            val source = CGImageSourceCreateWithData(data.reinterpret(), null)!!
            try {
                return use(source)
            } finally {
                CFRelease(source)
            }
        } finally {
            CFRelease(data)
        }
    }
}
