package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DesktopPlatform
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What each OS says of the camera permission and of which way a camera faces. */
class DesktopSystemTest {
    /** Folders the test made, deleted after it. */
    private val made = mutableListOf<File>()

    @AfterTest
    fun deleteWhatWasMade() {
        made.forEach { it.deleteRecursively() }
    }

    @Test
    fun avFoundationsAuthorizationIsTheSessionsPermission() {
        assertEquals(PermissionStatus.REQUESTABLE, MacSystem.authorization(0))
        assertEquals(PermissionStatus.RESTRICTED, MacSystem.authorization(1))
        assertEquals(PermissionStatus.DENIED, MacSystem.authorization(2))
        assertEquals(PermissionStatus.GRANTED, MacSystem.authorization(3))
    }

    @Test
    fun aMacsOwnCameraFacesItsUserAndAnyOtherIsExternal() {
        assertEquals(CameraFacing.FRONT, MacSystem.facingOf(MacSystem.BUILT_IN_WIDE_ANGLE, 0))
        assertEquals(CameraFacing.EXTERNAL, MacSystem.facingOf("AVCaptureDeviceTypeContinuityCamera", 0))
        assertEquals(CameraFacing.EXTERNAL, MacSystem.facingOf("AVCaptureDeviceTypeExternal", 0))
        assertEquals(CameraFacing.BACK, MacSystem.facingOf("AVCaptureDeviceTypeExternal", 1))
        assertEquals(CameraFacing.FRONT, MacSystem.facingOf(null, 2))
    }

    @Test
    fun windowsPolicyWinsThenAnySwitchThatsOff() {
        assertEquals(PermissionStatus.GRANTED, WindowsSystem.privacy(null, null, null, null))
        assertEquals(PermissionStatus.GRANTED, WindowsSystem.privacy(null, "Allow", "Allow", "Allow"))
        assertEquals(PermissionStatus.DENIED, WindowsSystem.privacy(null, "Deny", "Allow", "Allow"))
        assertEquals(PermissionStatus.DENIED, WindowsSystem.privacy(null, "Allow", "Deny", null))
        assertEquals(PermissionStatus.DENIED, WindowsSystem.privacy(null, "Allow", "Allow", "Deny"))
        assertEquals(PermissionStatus.RESTRICTED, WindowsSystem.privacy(2, "Allow", "Allow", "Allow"))
        assertEquals(PermissionStatus.GRANTED, WindowsSystem.privacy(1, "Deny", "Deny", "Deny"))
        assertEquals(PermissionStatus.DENIED, WindowsSystem.privacy(0, "Deny", null, null))
    }

    @Test
    fun aWindowsCamerasPanelComesFromItsAcpiLocation() {
        // A Surface's front camera: _PLD revision 2, panel 4 (front) in byte 8's bits 3 to 5.
        val front = ByteArray(20).also { it[0] = 0x82.toByte(); it[8] = (4 shl 3 or 0x1).toByte() }
        val back = ByteArray(20).also { it[8] = (5 shl 3).toByte() }
        val top = ByteArray(16)

        assertEquals(4, WindowsSystem.pldPanel(front))
        assertEquals(CameraFacing.FRONT, WindowsSystem.panelFacing(WindowsSystem.pldPanel(front)))
        assertEquals(CameraFacing.BACK, WindowsSystem.panelFacing(WindowsSystem.pldPanel(back)))
        assertEquals(CameraFacing.EXTERNAL, WindowsSystem.panelFacing(WindowsSystem.pldPanel(top)))
        assertEquals(CameraFacing.EXTERNAL, WindowsSystem.panelFacing(null))
    }

    @Test
    fun linuxFacesFromLibcameraOrFromWhetherTheUsbPortIsFixed() {
        // Sysfs as udev names it, less the colons, which not every test machine's files allow.
        val root = tempDir()
        val port = File(root, "sys/devices/pci0000_00/usb3/3-6").apply { mkdirs() }
        File(port, "removable").writeText("fixed\n")
        File(port, "3-6.1.0/video4linux/video0").mkdirs()
        val plugged = File(root, "sys/devices/pci0000_00/usb3/3-2").apply { mkdirs() }
        File(plugged, "removable").writeText("removable\n")
        File(plugged, "3-2.1.0/video4linux/video2").mkdirs()
        val linux = LinuxSystem(root) { null }

        assertEquals(CameraFacing.FRONT,
            linux.facing(mapOf("sysfs.path" to "/sys/devices/pci0000_00/usb3/3-6/3-6.1.0/video4linux/video0")))
        assertEquals(CameraFacing.EXTERNAL,
            linux.facing(mapOf("sysfs.path" to "/sys/devices/pci0000_00/usb3/3-2/3-2.1.0/video4linux/video2")))
        assertEquals(CameraFacing.EXTERNAL, linux.facing(emptyMap()))
        assertEquals(CameraFacing.BACK, linux.facing(mapOf("api.libcamera.location" to "back")))
        assertEquals(CameraFacing.FRONT, linux.facing(mapOf("api.libcamera.location" to "front")))
    }

    @Test
    fun linuxGrantsTheCameraUnlessEveryNodeIsClosedToTheUser() {
        val root = tempDir()
        val dev = File(root, "dev").apply { mkdirs() }
        val linux = LinuxSystem(root) { null }
        assertEquals(PermissionStatus.GRANTED, linux.permission(Permission.CAMERA), "no camera isn't a refusal")

        val node = File(dev, "video0").apply { writeText("") }
        assertEquals(PermissionStatus.GRANTED, linux.permission(Permission.CAMERA))
        // A root user reads anything, so only check the refusal where the file's mode binds.
        if (node.setReadable(false, false) && !node.canRead()) {
            assertEquals(PermissionStatus.DENIED, linux.permission(Permission.CAMERA))
        }
        node.setReadable(true, false)
    }

    @Test
    fun aFlatpakOrSnapIsSandboxed() {
        val root = tempDir()
        assertFalse(LinuxSystem(root) { null }.sandboxed)
        assertTrue(LinuxSystem(root) { if (it == "SNAP") "/snap/app/1" else null }.sandboxed)
        File(root, ".flatpak-info").writeText("[Application]\n")
        assertTrue(LinuxSystem(root) { null }.sandboxed)
    }

    @Test
    fun thisMachinesPermissionReadsWithoutAsking() {
        // Reads the real setting: TCC on macOS, the registry on Windows, device nodes on Linux.
        // None of them prompts, and none opens a camera.
        val os = DesktopPlatform.current()?.os ?: return
        val system = DesktopSystem.of(os)
        for (permission in Permission.entries) {
            println("$os $permission: ${system.permission(permission)}")
        }
        assertEquals(os, system.os)
    }

    private fun tempDir(): File = Files.createTempDirectory("desktop-system").toFile().also { made += it }
}
