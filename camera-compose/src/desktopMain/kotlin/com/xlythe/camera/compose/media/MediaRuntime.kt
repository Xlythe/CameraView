package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File

/** A GStreamer version. */
internal data class GStreamerVersion(
    /** The major version, 1 for every runtime this bridge binds. */
    val major: Int,
    /** The minor version; even numbers are stable releases. */
    val minor: Int,
    /** The bug-fix release. */
    val micro: Int,
) : Comparable<GStreamerVersion> {
    override fun compareTo(other: GStreamerVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.micro })

    override fun toString(): String = "$major.$minor.$micro"
}

/** Why the media runtime couldn't start. */
internal enum class MediaRuntimeFailure {
    /** No runtime was found, or none that this JVM's architecture can load. */
    NOT_FOUND,

    /** A runtime was found, but it's older than [MediaRuntime.MINIMUM_VERSION]. */
    TOO_OLD,

    /** The runtime loaded but GStreamer refused to start. */
    INIT_FAILED,

    /** The runtime started but lacks elements the camera needs. */
    INCOMPLETE,
}

/** The media runtime can't do what was asked. The message says what was tried and what to do. */
internal class MediaRuntimeException(
    /** What went wrong. */
    val failure: MediaRuntimeFailure,
    message: String,
) : Exception(message)

/**
 * The desktop media runtime: GStreamer 1.x, loaded through JNA. It captures, converts, encodes and
 * muxes on macOS, Windows and Linux, on arm64 and x86_64.
 *
 * GStreamer starts once per process and can't be started again after it's shut down, so there is
 * one runtime per process ([get]) and it lives as long as the process. What has a shorter life is
 * disposed of explicitly: each [MediaPipeline] and [MediaSample] is closed by its owner, and the
 * bridge registers no finalizers.
 *
 * Every member may be called from any thread.
 */
internal class MediaRuntime private constructor(
    /** Where the runtime was loaded from. */
    val location: RuntimeLocation,
    /** The version that loaded. */
    val version: GStreamerVersion,
    /** libgstreamer-1.0. */
    internal val gst: GstLibrary,
    /** libgstapp-1.0. */
    internal val app: GstAppLibrary,
    /** libglib-2.0. */
    internal val glib: GLibLibrary,
    /** The platform it was loaded for, which decides the encoders and the advice in errors. */
    val platform: DesktopPlatform,
) {
    /** Whether the runtime has the element factory [name]. */
    fun hasElement(name: String): Boolean {
        val factory = gst.gst_element_factory_find(name) ?: return false
        gst.gst_object_unref(factory)
        return true
    }

    /** The first of [names] the runtime has, or null when it has none of them. */
    fun firstElement(names: List<String>): String? = names.firstOrNull(::hasElement)

    /**
     * The elements that record H.264 and AAC into MP4, or a [MediaRuntimeFailure.INCOMPLETE]
     * failure that names what's missing and what provides it on this OS.
     */
    fun recordingElements(): RecordingElements {
        val h264 = h264Encoders(platform.os)
        val aac = aacEncoders(platform.os)
        val video = firstElement(h264)
        val audio = firstElement(aac)
        val missing = RECORDING_ELEMENTS.filterNot(::hasElement).toMutableList()
        if (video == null) missing += h264.joinToString(" or ")
        if (audio == null) missing += aac.joinToString(" or ")
        if (missing.isNotEmpty() || video == null || audio == null) {
            throw incomplete(missing)
        }
        return RecordingElements(video, audio)
    }

    /**
     * Builds a pipeline from GStreamer's launch syntax. The caller owns it and closes it. Values
     * that come from outside, such as file paths, are set with [MediaPipeline.set] rather than
     * written into [description], so they need no quoting.
     */
    fun pipeline(description: String): MediaPipeline {
        val error = PointerByReference()
        val handle = gst.gst_parse_launch(description, error)
        val message = error.value?.let { takeError(it) }
        if (handle == null || message != null) {
            handle?.let(gst::gst_object_unref)
            throw IllegalArgumentException("GStreamer can't build \"$description\": $message")
        }
        return MediaPipeline(this, handle)
    }

    /** Reads a GError's message and frees the error. */
    internal fun takeError(error: Pointer): String {
        val message = error.getPointer(GstConstants.ERROR_MESSAGE_OFFSET)?.getString(0, UTF_8)
        glib.g_error_free(error)
        return message.orEmpty()
    }

    /** Reads a string GStreamer allocated, then frees it. */
    internal fun takeString(string: Pointer?): String? {
        string ?: return null
        val value = string.getString(0, UTF_8)
        glib.g_free(string)
        return value
    }

    private fun incomplete(missing: List<String>) = MediaRuntimeException(
        MediaRuntimeFailure.INCOMPLETE,
        "GStreamer $version from ${location.description} lacks ${missing.joinToString()}. " +
            completeAdvice(platform.os),
    )

    /** The elements recording uses, chosen for this runtime. */
    data class RecordingElements(
        /** The H.264 encoder. */
        val h264Encoder: String,
        /** The AAC encoder. */
        val aacEncoder: String,
    )

    companion object {
        /** The oldest GStreamer accepted: 1.24, which Ubuntu 24.04 and Flatpak 24.08 ship. */
        val MINIMUM_VERSION: GStreamerVersion = GStreamerVersion(1, 24, 0)

        /** The release tested on macOS and Windows, and the one an app that bundles one ships. */
        val TESTED_VERSION: GStreamerVersion = GStreamerVersion(1, 28, 9)

        /** What the bridge itself needs, from GStreamer's core and gst-plugins-base. */
        val CORE_ELEMENTS: List<String> =
            listOf("queue", "appsrc", "appsink", "videoconvert", "audioconvert", "audioresample")

        /** What recording needs besides encoders: a muxer, and parsers for both streams. */
        val RECORDING_ELEMENTS: List<String> = listOf("mp4mux", "h264parse", "aacparse")

        /**
         * [os]'s H.264 encoders, in the order they're picked. On macOS and Windows the OS's own
         * comes first (VideoToolbox, Media Foundation), whose codec licence comes with the OS;
         * OpenH264 is the fallback for a runtime without it. Linux has no OS encoder, so it's
         * OpenH264, then VA-API's hardware encoder. x264enc is never picked: it's GPL.
         */
        fun h264Encoders(os: DesktopOs): List<String> = when (os) {
            DesktopOs.MACOS -> listOf("vtenc_h264", "openh264enc")
            DesktopOs.WINDOWS -> listOf("mfh264enc", "openh264enc")
            DesktopOs.LINUX -> listOf("openh264enc", "vah264enc")
        }

        /** [os]'s AAC encoders, in the same order: the OS's own, then FFmpeg's and others. */
        fun aacEncoders(os: DesktopOs): List<String> = when (os) {
            DesktopOs.MACOS -> listOf("atenc", "avenc_aac")
            DesktopOs.WINDOWS -> listOf("mfaacenc", "avenc_aac")
            DesktopOs.LINUX -> listOf("avenc_aac", "fdkaacenc", "voaacenc")
        }

        /** Where GStreamer publishes its macOS and Windows runtimes. */
        private const val DOWNLOAD_PAGE = "https://gstreamer.freedesktop.org/download/"

        /** GStreamer's strings are UTF-8 on every OS, whatever the JVM's default charset. */
        private const val UTF_8 = "UTF-8"

        /** Strings as UTF-8, so paths outside ASCII survive a JVM whose default charset differs. */
        internal val LIBRARY_OPTIONS: Map<String, String> =
            mapOf(Library.OPTION_STRING_ENCODING to UTF_8)

        /** Guards [loaded]. */
        private val lock = Any()

        /** The process's runtime, once one has started. */
        private var loaded: MediaRuntime? = null

        /**
         * The process's runtime, loaded on first use from the first of [RuntimeLocator.locations]
         * that works. A failure isn't remembered, so a later call looks again.
         *
         * @throws MediaRuntimeException when no usable runtime is found
         */
        fun get(): MediaRuntime = synchronized(lock) {
            loaded ?: run {
                val platform = DesktopPlatform.current() ?: throw MediaRuntimeException(
                    MediaRuntimeFailure.NOT_FOUND,
                    "GStreamer has no desktop build for ${System.getProperty("os.name")} on " +
                        "${System.getProperty("os.arch")}; the desktop camera runs on macOS, " +
                        "Windows and Linux, on arm64 and x86_64.",
                )
                load(platform, RuntimeLocator.locations(platform)).also { loaded = it }
            }
        }

        /**
         * Loads and starts the runtime from the first of [locations] that holds one. Starting
         * GStreamer is once per process, so only [get] calls this outside tests, and tests call it
         * only with locations that fail before anything is loaded.
         */
        fun load(platform: DesktopPlatform, locations: List<RuntimeLocation>): MediaRuntime {
            val tried = mutableListOf<String>()
            for (location in locations) {
                val files = libraryFiles(platform, location)
                if (files == null) {
                    tried += if (platform.os == DesktopOs.LINUX) {
                        "${location.description}: a runtime folder is for Windows and macOS; " +
                            "Linux uses the system's"
                    } else {
                        "${location.description}: not where ${platform.os} keeps a runtime"
                    }
                    continue
                }
                if (location is RuntimeLocation.Folder && !File(files.gstreamer).isFile) {
                    tried += "${location.description}: no ${File(files.gstreamer).name}"
                    continue
                }
                // Plugins find the runtime's DLLs by name, so on Windows its bin folder joins the
                // process's search before anything loads, and leaves it again if loading fails.
                val kernel32 = when {
                    platform.os != DesktopOs.WINDOWS || location !is RuntimeLocation.Folder -> null
                    else -> Native.load("kernel32", Kernel32Library::class.java).also {
                        it.SetDllDirectoryW(WString(File(location.root, "bin").path))
                    }
                }
                val libraries = try {
                    Triple(
                        Native.load(files.gstreamer, GstLibrary::class.java, LIBRARY_OPTIONS),
                        Native.load(files.app, GstAppLibrary::class.java, LIBRARY_OPTIONS),
                        Native.load(files.glib, GLibLibrary::class.java, LIBRARY_OPTIONS),
                    )
                } catch (e: UnsatisfiedLinkError) {
                    kernel32?.SetDllDirectoryW(null)
                    tried += "${location.description}: can't load it on ${platform.arch} " +
                        "(${linkFailureReason(e.message)})"
                    continue
                }
                return start(platform, location, libraries.first, libraries.second, libraries.third)
            }
            throw MediaRuntimeException(
                MediaRuntimeFailure.NOT_FOUND,
                "GStreamer $MINIMUM_VERSION or newer wasn't found for ${platform.os} on " +
                    "${platform.arch}. Looked in: ${tried.joinToString("; ")}. " +
                    installAdvice(platform),
            )
        }

        private fun start(
            platform: DesktopPlatform,
            location: RuntimeLocation,
            gst: GstLibrary,
            app: GstAppLibrary,
            glib: GLibLibrary,
        ): MediaRuntime {
            val major = IntByReference()
            val minor = IntByReference()
            val micro = IntByReference()
            gst.gst_version(major, minor, micro, IntByReference())
            val version = GStreamerVersion(major.value, minor.value, micro.value)
            if (version.major != MINIMUM_VERSION.major || version < MINIMUM_VERSION) {
                throw MediaRuntimeException(
                    MediaRuntimeFailure.TOO_OLD,
                    "GStreamer $version from ${location.description} is older than " +
                        "$MINIMUM_VERSION. " + installAdvice(platform),
                )
            }
            // GStreamer's segtrap catches any SIGSEGV while a plugin loads and exits the process.
            // The JVM raises SIGSEGV on purpose, at safepoint polls and implicit null checks, and
            // handles it, so a JVM thread faulting during a plugin load would end the app. With
            // the trap off, the JVM's own handler sees every fault.
            gst.gst_segtrap_set_enabled(false)
            val error = PointerByReference()
            if (!gst.gst_init_check(null, null, error)) {
                val message = error.value?.let {
                    val text = it.getPointer(GstConstants.ERROR_MESSAGE_OFFSET)?.getString(0, UTF_8)
                    glib.g_error_free(it)
                    text
                }
                throw MediaRuntimeException(
                    MediaRuntimeFailure.INIT_FAILED,
                    "GStreamer $version from ${location.description} didn't start: $message",
                )
            }
            val runtime = MediaRuntime(location, version, gst, app, glib, platform)
            val missing = CORE_ELEMENTS.filterNot(runtime::hasElement)
            if (missing.isNotEmpty()) throw runtime.incomplete(missing)
            return runtime
        }

        /** The three libraries' files at [location], or null where a folder isn't supported. */
        internal fun libraryFiles(
            platform: DesktopPlatform,
            location: RuntimeLocation,
        ): LibraryFiles? =
            when (location) {
                is RuntimeLocation.Folder -> when (platform.os) {
                    DesktopOs.WINDOWS -> File(location.root, "bin").let {
                        LibraryFiles(
                            File(it, "gstreamer-1.0-0.dll").path,
                            File(it, "gstapp-1.0-0.dll").path,
                            File(it, "glib-2.0-0.dll").path,
                        )
                    }
                    DesktopOs.MACOS -> File(location.root, "Versions/1.0/lib").let {
                        LibraryFiles(
                            File(it, "libgstreamer-1.0.0.dylib").path,
                            File(it, "libgstapp-1.0.0.dylib").path,
                            File(it, "libglib-2.0.0.dylib").path,
                        )
                    }
                    DesktopOs.LINUX -> null
                }
                RuntimeLocation.System -> when (platform.os) {
                    DesktopOs.LINUX -> LibraryFiles(
                        "libgstreamer-1.0.so.0",
                        "libgstapp-1.0.so.0",
                        "libglib-2.0.so.0",
                    )
                    else -> null
                }
            }

        /**
         * The OS's reason in a load failure's [message]. JNA's first line only names the library,
         * which the error already does; the loader's reason, such as a library built for another
         * architecture, is on the next line.
         */
        internal fun linkFailureReason(message: String?): String {
            val lines = message.orEmpty().lines().map(String::trim).filter(String::isNotEmpty)
            return lines.getOrNull(1) ?: lines.firstOrNull() ?: "no reason given"
        }

        /** What to do when no usable runtime is found. */
        private fun installAdvice(platform: DesktopPlatform): String = when (platform.os) {
            DesktopOs.WINDOWS ->
                "Install GStreamer's MSVC ${RuntimeLocator.windowsArch(platform.arch)} runtime " +
                    "($TESTED_VERSION is tested) from $DOWNLOAD_PAGE, bundle it in the app's " +
                    "resources as gstreamer\\, or name its folder with " +
                    "-D${RuntimeLocator.ROOT_PROPERTY}."
            DesktopOs.MACOS ->
                "Install GStreamer's runtime package ($TESTED_VERSION is tested) from " +
                    "$DOWNLOAD_PAGE, bundle ${RuntimeLocator.FRAMEWORK} in the app's resources, " +
                    "or name it with -D${RuntimeLocator.ROOT_PROPERTY}."
            DesktopOs.LINUX ->
                "Install the distribution's GStreamer (on Debian and Ubuntu: libgstreamer1.0-0, " +
                    "gstreamer1.0-plugins-base, -good and -bad, and gstreamer1.0-libav), or run " +
                    "in a Flatpak runtime, which includes it."
        }

        /** What provides the elements a started runtime lacks. */
        private fun completeAdvice(os: DesktopOs): String = when (os) {
            DesktopOs.LINUX ->
                "On Debian and Ubuntu, gstreamer1.0-plugins-base, -good and -bad and " +
                    "gstreamer1.0-libav provide them."
            else ->
                "GStreamer's runtime from $DOWNLOAD_PAGE includes them; a bundled runtime has " +
                    "to keep the plugins that provide them."
        }
    }

    /** The paths, or names for the dynamic linker, of the libraries the bridge binds. */
    internal class LibraryFiles(
        /** libgstreamer-1.0. */
        val gstreamer: String,
        /** libgstapp-1.0. */
        val app: String,
        /** libglib-2.0. */
        val glib: String,
    )
}
