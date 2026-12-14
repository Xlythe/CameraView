package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DesktopPlatform
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    /** A camera portal that answers [answer], where [available]. */
    private class FakeAccess(
        override val available: Boolean,
        private val answer: PermissionStatus?,
    ) : CameraAccess {
        /** How many times the app has asked. */
        var asked = 0

        /** How many PipeWire connections the app has taken. */
        var remotes = 0

        override suspend fun accessCamera(): PermissionStatus? {
            asked++
            return answer
        }

        override fun openPipeWireRemote(): Int {
            remotes++
            return PIPEWIRE_FD
        }

        /** Whether the portal still says yes, as the test sets it; null where it can't be asked. */
        @Volatile
        var allowed: Boolean? = true

        /** The app whose answer is followed, once a watch starts. */
        @Volatile
        var watchedApp: String? = null

        /** Takes the user's changed answer, while a watch runs. */
        @Volatile
        var watcher: ((PermissionStatus) -> Unit)? = null

        override fun stillAllowed(): Boolean? = allowed

        override fun watchPermission(appId: String, changed: (PermissionStatus) -> Unit): AutoCloseable {
            watchedApp = appId
            watcher = changed
            return AutoCloseable { watcher = null }
        }
    }

    /** A Flatpak's file system, with no device nodes shared. */
    private fun sandbox(): File = tempDir().also {
        File(it, ".flatpak-info").writeText("[Application]\nname=com.example.Camera\n")
    }

    @Test
    fun aSandboxAsksThePortalOnlyWhenTheAppDoes() {
        val access = FakeAccess(available = true, answer = PermissionStatus.GRANTED)
        val linux = LinuxSystem(sandbox(), portal = { access }) { null }

        assertEquals(PermissionStatus.REQUESTABLE, linux.permission(Permission.CAMERA))
        assertNull(linux.pipeWireRemote())
        // The portal has no microphone; a sandbox reaches it through its audio socket.
        runBlocking { linux.request(Permission.MICROPHONE) }
        assertEquals(0, access.asked)
        assertEquals(0, access.remotes)

        runBlocking { linux.request(Permission.CAMERA) }
        assertEquals(1, access.asked)
        assertEquals(PermissionStatus.GRANTED, linux.permission(Permission.CAMERA))
        assertEquals(PIPEWIRE_FD, linux.pipeWireRemote())
    }

    @Test
    fun aSandboxSaysWhatThePortalAnswered() {
        val access = FakeAccess(available = true, answer = PermissionStatus.DENIED)
        val linux = LinuxSystem(sandbox(), portal = { access }) { null }
        runBlocking { linux.request(Permission.CAMERA) }
        assertEquals(PermissionStatus.DENIED, linux.permission(Permission.CAMERA))
        assertNull(linux.pipeWireRemote(), "no PipeWire without the portal's yes")
        // A portal that couldn't be asked leaves the status as it was.
        val silent = LinuxSystem(sandbox(), portal = { FakeAccess(true, null) }) { null }
        runBlocking { silent.request(Permission.CAMERA) }
        assertEquals(PermissionStatus.REQUESTABLE, silent.permission(Permission.CAMERA))
    }

    @Test
    fun aSandboxFollowsTheAnswerAsTheUserChangesItInTheirSettings() {
        val access = FakeAccess(available = true, answer = PermissionStatus.GRANTED)
        val linux = LinuxSystem(sandbox(), portal = { access }, portalCheckMillis = 60_000) { null }
        runBlocking { linux.request(Permission.CAMERA) }
        var changes = 0
        val watch = linux.watchPermissions { changes++ }
        assertEquals("com.example.Camera", access.watchedApp)

        access.watcher!!(PermissionStatus.DENIED)
        assertEquals(PermissionStatus.DENIED, linux.permission(Permission.CAMERA))
        assertNull(linux.pipeWireRemote(), "no PipeWire once the yes is taken back")
        // A reset record has the portal ask again.
        access.watcher!!(PermissionStatus.REQUESTABLE)
        assertEquals(PermissionStatus.REQUESTABLE, linux.permission(Permission.CAMERA))
        access.watcher!!(PermissionStatus.GRANTED)
        assertEquals(PermissionStatus.GRANTED, linux.permission(Permission.CAMERA))
        assertEquals(3, changes)

        watch.close()
        assertNull(access.watcher)
    }

    @Test
    fun aSandboxThatCantHearTheStoreStillFindsTheYesTakenBack() {
        val access = FakeAccess(available = true, answer = PermissionStatus.GRANTED)
        val linux = LinuxSystem(sandbox(), portal = { access }, portalCheckMillis = 20) { null }
        val changes = AtomicInteger()
        linux.watchPermissions { changes.incrementAndGet() }.use {
            // Nothing to check before the portal has said yes.
            access.allowed = false
            Thread.sleep(100)
            assertEquals(0, changes.get())
            access.allowed = true
            runBlocking { linux.request(Permission.CAMERA) }

            // A portal that can't be asked isn't a refusal.
            access.allowed = null
            Thread.sleep(100)
            assertEquals(PermissionStatus.GRANTED, linux.permission(Permission.CAMERA))

            // A refusal and a reset look the same from here; asking again tells them apart.
            access.allowed = false
            DesktopCameraProviderTest.awaitTrue { changes.get() == 1 }
            assertEquals(PermissionStatus.REQUESTABLE, linux.permission(Permission.CAMERA))
            Thread.sleep(100)
            assertEquals(1, changes.get(), "nothing more to check once the yes is gone")
        }
    }

    @Test
    fun aSnapIsKnownToThePortalByItsSnapName() {
        val access = FakeAccess(available = true, answer = PermissionStatus.GRANTED)
        val env = mapOf("SNAP" to "/snap/camera/7", "SNAP_INSTANCE_NAME" to "camera_beta")
        val linux = LinuxSystem(tempDir(), portal = { access }) { env[it] }
        linux.watchPermissions {}.close()
        assertEquals("snap.camera_beta", access.watchedApp)
    }

    @Test
    fun anAppOutsideASandboxWatchesNoPortal() {
        var connected = false
        val linux = LinuxSystem(tempDir(), portal = { connected = true; null }) { null }
        linux.watchPermissions {}.close()
        assertFalse(connected)
    }

    @Test
    fun aSandboxWithNoPortalCantReachACameraUnlessItSharesTheDevices() {
        val missing = FakeAccess(available = false, answer = PermissionStatus.GRANTED)
        val root = sandbox()
        val linux = LinuxSystem(root, portal = { missing }) { null }
        assertEquals(PermissionStatus.RESTRICTED, linux.permission(Permission.CAMERA))
        runBlocking { linux.request(Permission.CAMERA) }
        assertEquals(0, missing.asked)
        assertEquals(
            PermissionStatus.RESTRICTED,
            LinuxSystem(sandbox(), portal = { null }) { null }.permission(Permission.CAMERA))

        // A sandbox given the device nodes themselves, as with --device=all, needs no portal.
        File(root, "dev").mkdirs()
        File(root, "dev/video0").writeText("")
        assertEquals(PermissionStatus.GRANTED, linux.permission(Permission.CAMERA))
    }

    @Test
    fun anAppOutsideASandboxNeverReachesThePortal() {
        var connected = false
        val linux = LinuxSystem(tempDir(), portal = { connected = true; null }) { null }
        assertEquals(PermissionStatus.GRANTED, linux.permission(Permission.CAMERA))
        runBlocking { linux.request(Permission.CAMERA) }
        assertFalse(connected)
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

    private companion object {
        /** The file descriptor the fake portal hands out, which nothing reads. */
        const val PIPEWIRE_FD = 42
    }
}
