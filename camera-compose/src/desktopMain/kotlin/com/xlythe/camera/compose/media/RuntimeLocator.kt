package com.xlythe.camera.compose.media

import java.io.File

/** The desktop operating systems the media runtime is built for. */
internal enum class DesktopOs {
    MACOS,
    WINDOWS,
    LINUX,
}

/** The processor architectures the media runtime is built for. */
internal enum class DesktopArch {
    ARM64,
    X86_64,
}

/** The OS and architecture of the JVM, which decide which runtime build can load. */
internal data class DesktopPlatform(
    /** The operating system. */
    val os: DesktopOs,
    /** The JVM's architecture, which is the process's, even where the OS emulates another. */
    val arch: DesktopArch,
) {
    companion object {
        /** This JVM's platform, or null on one GStreamer ships no desktop build for. */
        fun current(): DesktopPlatform? =
            of(System.getProperty("os.name").orEmpty(), System.getProperty("os.arch").orEmpty())

        /** The platform that the JVM's `os.name` and `os.arch` describe. */
        fun of(osName: String, osArch: String): DesktopPlatform? {
            val os = when {
                osName.startsWith("Mac", ignoreCase = true) -> DesktopOs.MACOS
                osName.startsWith("Windows", ignoreCase = true) -> DesktopOs.WINDOWS
                osName.startsWith("Linux", ignoreCase = true) -> DesktopOs.LINUX
                else -> return null
            }
            val arch = when (osArch.lowercase()) {
                "aarch64", "arm64" -> DesktopArch.ARM64
                "amd64", "x86_64" -> DesktopArch.X86_64
                else -> return null
            }
            return DesktopPlatform(os, arch)
        }
    }
}

/** A place a GStreamer runtime may be. */
internal sealed interface RuntimeLocation {
    /** Where this is and why it's looked at, for the error that lists every place tried. */
    val description: String

    /**
     * A runtime in a folder of its own: on Windows the folder that holds `bin`, and on macOS
     * `GStreamer.framework`. GStreamer's Windows and macOS builds find their plugins relative to
     * their own libraries, so a folder can be anywhere.
     */
    data class Folder(
        /** The folder. */
        val root: File,
        /** Why it's looked at. */
        val source: String,
    ) : RuntimeLocation {
        override val description: String
            get() = "$root ($source)"
    }

    /** The runtime the system's dynamic linker finds: a Linux distribution's or Flatpak's. */
    data object System : RuntimeLocation {
        override val description: String
            get() = "the system's libraries"
    }
}

/** Lists where a runtime may be, in the order they're tried. */
internal object RuntimeLocator {
    /** The system property that names a runtime folder. When it's set, nowhere else is looked. */
    const val ROOT_PROPERTY: String = "com.xlythe.camera.gstreamer.root"

    /**
     * The system property Compose Multiplatform's packaged apps set to the folder of the resources
     * the app ships (`appResourcesRootDir`). A runtime bundled there is found with no setup.
     */
    const val COMPOSE_RESOURCES_PROPERTY: String = "compose.application.resources.dir"

    /**
     * The places to look on [platform], reading system properties and environment variables
     * through [property] and [env]. Each OS has its own conventions:
     * - Windows: the app's resources, then the variable GStreamer's installer sets for the
     *   architecture, then its per-user and its per-machine install folders.
     * - macOS: the app's resources, then the framework GStreamer's package installs.
     * - Linux: the system's libraries. Desktop Linux apps get GStreamer from the distribution or
     *   their Flatpak runtime, which also carries the PipeWire plugin the camera portal needs.
     */
    fun locations(
        platform: DesktopPlatform,
        property: (String) -> String? = System::getProperty,
        env: (String) -> String? = System::getenv,
    ): List<RuntimeLocation> {
        property(ROOT_PROPERTY)?.takeIf { it.isNotBlank() }?.let {
            return listOf(RuntimeLocation.Folder(File(it), "-D$ROOT_PROPERTY"))
        }
        val resources = property(COMPOSE_RESOURCES_PROPERTY)?.takeIf { it.isNotBlank() }
        return when (platform.os) {
            DesktopOs.WINDOWS -> buildList {
                val arch = windowsArch(platform.arch)
                resources?.let { add(RuntimeLocation.Folder(File(it, "gstreamer"), APP_RESOURCES)) }
                val variable = "GSTREAMER_1_0_ROOT_MSVC_" + arch.uppercase()
                env(variable)?.takeIf { it.isNotBlank() }?.let {
                    add(RuntimeLocation.Folder(File(it), variable))
                }
                val install = "gstreamer\\1.0\\msvc_$arch"
                env("LOCALAPPDATA")?.let {
                    add(RuntimeLocation.Folder(File(it, "Programs\\$install"), "per-user install"))
                }
                env("ProgramFiles")?.let {
                    add(RuntimeLocation.Folder(File(it, install), "per-machine install"))
                }
            }
            DesktopOs.MACOS -> buildList {
                resources?.let { add(RuntimeLocation.Folder(File(it, FRAMEWORK), APP_RESOURCES)) }
                add(RuntimeLocation.Folder(File("/Library/Frameworks", FRAMEWORK), "its installer"))
            }
            DesktopOs.LINUX -> listOf(RuntimeLocation.System)
        }
    }

    /** How GStreamer's Windows builds name [arch] in their folders and variables. */
    fun windowsArch(arch: DesktopArch): String = when (arch) {
        DesktopArch.ARM64 -> "arm64"
        DesktopArch.X86_64 -> "x86_64"
    }

    /** Why a runtime in the app's resources is looked at. */
    private const val APP_RESOURCES = "the app's resources"

    /** The macOS runtime's folder name. */
    const val FRAMEWORK: String = "GStreamer.framework"
}
