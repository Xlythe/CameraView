package com.xlythe.camera.compose.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RuntimeLocatorTest {
    private val windowsArm64 = DesktopPlatform(DesktopOs.WINDOWS, DesktopArch.ARM64)

    @Test
    fun eachJvmPlatformMapsToARuntimeBuild() {
        assertEquals(
            DesktopPlatform(DesktopOs.MACOS, DesktopArch.ARM64),
            DesktopPlatform.of("Mac OS X", "aarch64"),
        )
        assertEquals(
            DesktopPlatform(DesktopOs.MACOS, DesktopArch.X86_64),
            DesktopPlatform.of("Mac OS X", "x86_64"),
        )
        assertEquals(windowsArm64, DesktopPlatform.of("Windows 11", "aarch64"))
        assertEquals(
            DesktopPlatform(DesktopOs.WINDOWS, DesktopArch.X86_64),
            DesktopPlatform.of("Windows 11", "amd64"),
        )
        assertEquals(
            DesktopPlatform(DesktopOs.LINUX, DesktopArch.ARM64),
            DesktopPlatform.of("Linux", "aarch64"),
        )
        assertEquals(
            DesktopPlatform(DesktopOs.LINUX, DesktopArch.X86_64),
            DesktopPlatform.of("Linux", "amd64"),
        )
    }

    @Test
    fun platformsWithoutARuntimeBuildHaveNone() {
        assertNull(DesktopPlatform.of("Windows 11", "x86"))
        assertNull(DesktopPlatform.of("Linux", "riscv64"))
        assertNull(DesktopPlatform.of("FreeBSD", "amd64"))
    }

    @Test
    fun windowsLooksInTheAppThenTheInstallersPlacesForItsArchitecture() {
        val env = mapOf(
            "GSTREAMER_1_0_ROOT_MSVC_ARM64" to "D:\\gst",
            "GSTREAMER_1_0_ROOT_MSVC_X86_64" to "D:\\gst-x64",
            "LOCALAPPDATA" to "C:\\Users\\u\\AppData\\Local",
            "ProgramFiles" to "C:\\Program Files",
        )
        val properties = mapOf(RuntimeLocator.COMPOSE_RESOURCES_PROPERTY to "C:\\App\\resources")

        val roots = RuntimeLocator.locations(windowsArm64, properties::get, env::get).map(::root)

        assertEquals(
            listOf(
                "C:/App/resources/gstreamer",
                "D:/gst",
                "C:/Users/u/AppData/Local/Programs/gstreamer/1.0/msvc_arm64",
                "C:/Program Files/gstreamer/1.0/msvc_arm64",
            ),
            roots,
        )
    }

    @Test
    fun x64WindowsLooksForTheX64Runtime() {
        val env = mapOf(
            "GSTREAMER_1_0_ROOT_MSVC_ARM64" to "D:\\gst",
            "GSTREAMER_1_0_ROOT_MSVC_X86_64" to "D:\\gst-x64",
        )
        val platform = DesktopPlatform(DesktopOs.WINDOWS, DesktopArch.X86_64)

        val roots = RuntimeLocator.locations(platform, { null }, env::get).map(::root)

        assertEquals(listOf("D:/gst-x64"), roots)
    }

    @Test
    fun macOsLooksInTheAppThenTheInstalledFramework() {
        val properties =
            mapOf(RuntimeLocator.COMPOSE_RESOURCES_PROPERTY to "/Apps/A.app/Contents/app/resources")
        val platform = DesktopPlatform(DesktopOs.MACOS, DesktopArch.ARM64)

        val roots = RuntimeLocator.locations(platform, properties::get) { null }.map(::root)

        assertEquals(
            listOf(
                "/Apps/A.app/Contents/app/resources/GStreamer.framework",
                "/Library/Frameworks/GStreamer.framework",
            ),
            roots,
        )
    }

    @Test
    fun linuxUsesTheSystemsRuntime() {
        val properties = mapOf(RuntimeLocator.COMPOSE_RESOURCES_PROPERTY to "/opt/app/resources")
        val platform = DesktopPlatform(DesktopOs.LINUX, DesktopArch.X86_64)

        assertEquals(
            listOf<RuntimeLocation>(RuntimeLocation.System),
            RuntimeLocator.locations(platform, properties::get) { null },
        )
    }

    @Test
    fun aNamedFolderIsTheOnlyPlaceLooked() {
        val properties = mapOf(
            RuntimeLocator.ROOT_PROPERTY to "E:\\runtime",
            RuntimeLocator.COMPOSE_RESOURCES_PROPERTY to "C:\\App\\resources",
        )
        val env = mapOf("GSTREAMER_1_0_ROOT_MSVC_ARM64" to "D:\\gst")

        val roots = RuntimeLocator.locations(windowsArm64, properties::get, env::get).map(::root)

        assertEquals(listOf("E:/runtime"), roots)
    }

    /** A folder location's path with forward slashes, so the test reads the same on every OS. */
    private fun root(location: RuntimeLocation): String =
        (location as RuntimeLocation.Folder).root.path.replace('\\', '/')
}
