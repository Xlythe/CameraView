package com.xlythe.camera.compose.desktop

import com.sun.jna.Callback
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DesktopOs
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * What the OS says outside GStreamer: whether the app may use the camera and microphone, which
 * way a camera faces, and whether the app is sandboxed. Each OS has its own; tests stand in fakes.
 */
internal interface DesktopSystem {
    /** The OS. */
    val os: DesktopOs

    /** Whether the app runs in a Linux sandbox, such as Flatpak or Snap. */
    val sandboxed: Boolean

    /** Where [permission] stands now. Cheap enough to read every couple of seconds. */
    fun permission(permission: Permission): PermissionStatus

    /**
     * Shows the OS's prompt for [permission] and returns once it's answered, where the OS has a
     * prompt an app can show; elsewhere it returns at once. [permission] reads the answer.
     */
    suspend fun request(permission: Permission) {}

    /**
     * Calls [changed], from any thread, as soon as the OS says a permission may have changed,
     * until the returned handle is closed. [permission] then reads where each stands. Where the
     * OS says nothing, it never runs, and reading [permission] again finds the change.
     */
    fun watchPermissions(changed: () -> Unit): AutoCloseable = AutoCloseable {}

    /** Which way the device with these GStreamer [properties] faces. */
    fun facing(properties: Map<String, String>): CameraFacing

    companion object {
        /** The system this JVM runs on. */
        fun of(os: DesktopOs): DesktopSystem = when (os) {
            DesktopOs.MACOS -> MacSystem()
            DesktopOs.WINDOWS -> WindowsSystem()
            DesktopOs.LINUX -> LinuxSystem()
        }
    }
}

/**
 * macOS: AVFoundation's authorization for the app (TCC), read without asking, and its device
 * types, through the Objective-C runtime.
 */
internal class MacSystem : DesktopSystem {
    override val os: DesktopOs = DesktopOs.MACOS

    override val sandboxed: Boolean = false

    override fun permission(permission: Permission): PermissionStatus = withPool {
        val device = objc.objc_getClass("AVCaptureDevice")
            ?: return@withPool PermissionStatus.RESTRICTED
        authorization(sendLong(device, "authorizationStatusForMediaType:", mediaType(permission)))
    }

    /**
     * Shows macOS's prompt, through AVFoundation's requestAccessForMediaType, while the
     * permission hasn't been decided. An app bundle without a usage description for it isn't
     * asked, since macOS ends a process that asks without one; a JVM run from a terminal is
     * asked on the terminal's behalf.
     */
    override suspend fun request(permission: Permission) {
        if (permission(permission) != PermissionStatus.REQUESTABLE) return
        if (!mayAsk(permission)) return
        suspendCancellableCoroutine { continuation ->
            lateinit var block: ObjcBlock
            block = ObjcBlock(
                AccessHandler { _, _ ->
                    waiting -= block
                    continuation.resume(Unit)
                },
            )
            // Kept until AVFoundation calls it, from a queue of its own.
            waiting += block
            withPool {
                val device = objc.objc_getClass("AVCaptureDevice")!!
                send(device, "requestAccessForMediaType:completionHandler:",
                    mediaType(permission), block.pointer)
            }
        }
    }

    /**
     * Whether this process may ask for [permission]: an app bundle only with the Info.plist key
     * that says why it wants it.
     */
    private fun mayAsk(permission: Permission): Boolean = withPool {
        val bundle = send(objc.objc_getClass("NSBundle")!!, "mainBundle") ?: return@withPool true
        val path = send(bundle, "bundlePath")?.let { send(it, "UTF8String") }
            ?.getString(0, "UTF-8") ?: return@withPool true
        if (!path.endsWith(".app")) return@withPool true
        val key = when (permission) {
            Permission.CAMERA -> "NSCameraUsageDescription"
            Permission.MICROPHONE -> "NSMicrophoneUsageDescription"
        }
        send(bundle, "objectForInfoDictionaryKey:", nsString(key)) != null
    }

    /** AVFoundation's media type for [permission]. */
    private fun mediaType(permission: Permission): Pointer =
        avFoundation.getGlobalVariableAddress(
            when (permission) {
                Permission.CAMERA -> AV_MEDIA_TYPE_VIDEO
                Permission.MICROPHONE -> AV_MEDIA_TYPE_AUDIO
            },
        ).getPointer(0)

    /** The body of requestAccessForMediaType's completion block: the block, then the answer. */
    private fun interface AccessHandler : Callback {
        fun invoke(block: Pointer?, granted: Byte)
    }

    override fun facing(properties: Map<String, String>): CameraFacing = withPool {
        val id = properties["avf.unique_id"] ?: return@withPool CameraFacing.EXTERNAL
        val device = objc.objc_getClass("AVCaptureDevice")
            ?.let { send(it, "deviceWithUniqueID:", nsString(id)) }
            ?: return@withPool CameraFacing.EXTERNAL
        val type = send(device, "deviceType")?.let { send(it, "UTF8String") }
            ?.getString(0, "UTF-8")
        facingOf(type, sendLong(device, "position"))
    }

    /** Runs [block] in an autorelease pool, for the objects AVFoundation hands back. */
    private fun <T> withPool(block: () -> T): T {
        val pool = objc.objc_autoreleasePoolPush()
        try {
            return block()
        } finally {
            objc.objc_autoreleasePoolPop(pool)
        }
    }

    /** An NSString of [text]. */
    private fun nsString(text: String): Pointer {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val utf8 = Memory(bytes.size + 1L).apply {
            write(0, bytes, 0, bytes.size)
            setByte(bytes.size.toLong(), 0)
        }
        return send(objc.objc_getClass("NSString")!!, "stringWithUTF8String:", utf8)!!
    }

    /** Sends [selector] to [receiver] with [arguments], for an object back. */
    private fun send(receiver: Pointer, selector: String, vararg arguments: Any): Pointer? =
        msgSend.invoke(
            Pointer::class.java, arrayOf(receiver, objc.sel_registerName(selector), *arguments),
        ) as Pointer?

    /** Sends [selector] to [receiver] with [arguments], for an NSInteger back. */
    private fun sendLong(receiver: Pointer, selector: String, vararg arguments: Any): Long =
        msgSend.invokeLong(arrayOf(receiver, objc.sel_registerName(selector), *arguments))

    /** The Objective-C runtime's functions. */
    private interface ObjC : Library {
        fun objc_getClass(name: String): Pointer?

        fun sel_registerName(name: String): Pointer

        fun objc_autoreleasePoolPush(): Pointer

        fun objc_autoreleasePoolPop(pool: Pointer)
    }

    companion object {
        /** The Objective-C runtime. */
        private val objc: ObjC by lazy { Native.load("objc", ObjC::class.java) }

        /** The completion blocks AVFoundation hasn't called yet, kept alive until it does. */
        private val waiting: MutableSet<ObjcBlock> = ConcurrentHashMap.newKeySet()

        /** objc_msgSend, called with each selector's own arguments. */
        private val msgSend: Function by lazy { Function.getFunction("objc", "objc_msgSend") }

        /** AVFoundation, for its media type constants. */
        private val avFoundation: NativeLibrary by lazy { NativeLibrary.getInstance("AVFoundation") }

        /** AVMediaTypeVideo's symbol. */
        private const val AV_MEDIA_TYPE_VIDEO = "AVMediaTypeVideo"

        /** AVMediaTypeAudio's symbol. */
        private const val AV_MEDIA_TYPE_AUDIO = "AVMediaTypeAudio"

        /**
         * AVAuthorizationStatus as the session says it: not determined is a prompt away;
         * restricted is parental controls or a device profile; denied is System Settings only.
         */
        fun authorization(status: Long): PermissionStatus = when (status) {
            AUTHORIZED -> PermissionStatus.GRANTED
            NOT_DETERMINED -> PermissionStatus.REQUESTABLE
            DENIED -> PermissionStatus.DENIED
            else -> PermissionStatus.RESTRICTED
        }

        /**
         * Which way a camera of AVFoundation's [deviceType] at [position] faces: a Mac's own
         * camera faces its user; an iPhone as a Continuity Camera, a USB camera or a capture card
         * points wherever it's put.
         */
        fun facingOf(deviceType: String?, position: Long): CameraFacing = when {
            position == POSITION_FRONT -> CameraFacing.FRONT
            position == POSITION_BACK -> CameraFacing.BACK
            deviceType == BUILT_IN_WIDE_ANGLE -> CameraFacing.FRONT
            else -> CameraFacing.EXTERNAL
        }

        /** AVAuthorizationStatusNotDetermined. */
        private const val NOT_DETERMINED = 0L

        /** AVAuthorizationStatusDenied. */
        private const val DENIED = 2L

        /** AVAuthorizationStatusAuthorized. */
        private const val AUTHORIZED = 3L

        /** AVCaptureDevicePositionBack. */
        private const val POSITION_BACK = 1L

        /** AVCaptureDevicePositionFront. */
        private const val POSITION_FRONT = 2L

        /** AVCaptureDeviceTypeBuiltInWideAngleCamera, a Mac's own camera. */
        const val BUILT_IN_WIDE_ANGLE = "AVCaptureDeviceTypeBuiltInWideAngleCamera"
    }
}

/**
 * Windows: the privacy settings for the camera and microphone, from the registry where Settings
 * keeps them, and the panel a camera's enclosure puts it on, from its ACPI location.
 */
internal class WindowsSystem : DesktopSystem {
    override val os: DesktopOs = DesktopOs.WINDOWS

    override val sandboxed: Boolean = false

    override fun permission(permission: Permission): PermissionStatus {
        val (store, policy) = when (permission) {
            Permission.CAMERA -> "webcam" to "LetAppsAccessCamera"
            Permission.MICROPHONE -> "microphone" to "LetAppsAccessMicrophone"
        }
        val consent = "$CONSENT_STORE\\$store"
        return privacy(
            policy = readDword(HKEY_LOCAL_MACHINE, APP_PRIVACY_POLICY, policy),
            device = readString(HKEY_LOCAL_MACHINE, consent, "Value"),
            user = readString(HKEY_CURRENT_USER, consent, "Value"),
            desktopApps = readString(HKEY_CURRENT_USER, "$consent\\NonPackaged", "Value"),
        )
    }

    override fun facing(properties: Map<String, String>): CameraFacing {
        val path = properties["device.path"] ?: return CameraFacing.EXTERNAL
        return panelFacing(panel(CameraSelection.windowsInstance(path)))
    }

    /**
     * The panel of the enclosure the device instance [instance], or the first of its parents
     * that has an ACPI location, sits on: _PLD's panel field, or null where none says.
     */
    private fun panel(instance: String): Int? {
        val node = IntByReference()
        if (cfgmgr.CM_Locate_DevNodeW(node, WString(instance), 0) != CR_SUCCESS) return null
        var current = node.value
        repeat(MAX_PARENTS) {
            val type = IntByReference()
            val size = IntByReference(PLD_BUFFER)
            val buffer = Memory(PLD_BUFFER.toLong())
            val result = cfgmgr.CM_Get_DevNode_PropertyW(
                current, physicalDeviceLocation, type, buffer, size, 0)
            if (result == CR_SUCCESS && size.value >= PLD_MIN_SIZE) {
                return pldPanel(buffer.getByteArray(0, size.value))
            }
            val parent = IntByReference()
            if (cfgmgr.CM_Get_Parent(parent, current, 0) != CR_SUCCESS) return null
            current = parent.value
        }
        return null
    }

    /** The registry's functions. */
    private interface Advapi32 : Library {
        fun RegGetValueW(
            key: Pointer,
            subKey: WString,
            value: WString,
            flags: Int,
            type: IntByReference?,
            data: Pointer?,
            size: IntByReference,
        ): Int
    }

    /** The configuration manager's functions, for device properties. */
    private interface CfgMgr32 : Library {
        fun CM_Locate_DevNodeW(node: IntByReference, instance: WString, flags: Int): Int

        fun CM_Get_DevNode_PropertyW(
            node: Int,
            key: Pointer,
            type: IntByReference,
            buffer: Pointer,
            size: IntByReference,
            flags: Int,
        ): Int

        fun CM_Get_Parent(parent: IntByReference, node: Int, flags: Int): Int
    }

    companion object {
        /** The registry. */
        private val advapi: Advapi32 by lazy { Native.load("advapi32", Advapi32::class.java) }

        /** The configuration manager. */
        private val cfgmgr: CfgMgr32 by lazy { Native.load("cfgmgr32", CfgMgr32::class.java) }

        /** HKEY_CURRENT_USER, sign-extended as Windows defines it. */
        private val HKEY_CURRENT_USER = Pointer(0x80000001.toInt().toLong())

        /** HKEY_LOCAL_MACHINE. */
        private val HKEY_LOCAL_MACHINE = Pointer(0x80000002.toInt().toLong())

        /** Where Settings keeps each capability's consent. */
        private const val CONSENT_STORE =
            "Software\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore"

        /** Where Group Policy forces app privacy. */
        private const val APP_PRIVACY_POLICY = "SOFTWARE\\Policies\\Microsoft\\Windows\\AppPrivacy"

        /** RRF_RT_REG_SZ. */
        private const val RRF_RT_REG_SZ = 0x2

        /** RRF_RT_REG_DWORD. */
        private const val RRF_RT_REG_DWORD = 0x10

        /** ERROR_SUCCESS and CR_SUCCESS. */
        private const val CR_SUCCESS = 0

        /** How far up the device tree an ACPI location is looked for. */
        private const val MAX_PARENTS = 4

        /** Room for a _PLD buffer, which is 16 or 20 bytes. */
        private const val PLD_BUFFER = 64

        /** The smallest _PLD buffer: revision 1's 16 bytes. */
        private const val PLD_MIN_SIZE = 16

        /** DEVPKEY_Device_PhysicalDeviceLocation: {540b947e-8b40-45bc-a8a2-6a0b894cbda2}, 9. */
        private val physicalDeviceLocation: Memory by lazy {
            Memory(20).apply {
                setInt(0, 0x540b947e)
                setShort(4, 0x8b40.toShort())
                setShort(6, 0x45bc.toShort())
                write(8, byteArrayOf(0xa8.toByte(), 0xa2.toByte(), 0x6a, 0x0b, 0x89.toByte(),
                    0x4c, 0xbd.toByte(), 0xa2.toByte()), 0, 8)
                setInt(16, 9)
            }
        }

        /**
         * The camera privacy setting as the session says it. Group Policy wins (2 forces
         * deny, which the user can't change, 1 forces allow); then the device-wide switch, the
         * user's own and the one for desktop apps, each of which Settings can turn back on.
         */
        fun privacy(policy: Int?, device: String?, user: String?, desktopApps: String?):
            PermissionStatus = when {
                policy == POLICY_FORCE_DENY -> PermissionStatus.RESTRICTED
                policy == POLICY_FORCE_ALLOW -> PermissionStatus.GRANTED
                device == DENY || user == DENY || desktopApps == DENY -> PermissionStatus.DENIED
                else -> PermissionStatus.GRANTED
            }

        /** AppPrivacy's value that forces every app to be denied. */
        private const val POLICY_FORCE_DENY = 2

        /** AppPrivacy's value that forces every app to be allowed. */
        private const val POLICY_FORCE_ALLOW = 1

        /** The consent store's refusal. */
        private const val DENY = "Deny"

        /**
         * _PLD's panel field, bits 67 to 69: 0 top, 1 bottom, 2 left, 3 right, 4 front (the
         * display's side), 5 back, 6 unknown.
         */
        fun pldPanel(pld: ByteArray): Int = (pld[8].toInt() ushr 3) and 0x7

        /** Which way a camera on [panel] faces: the display's side faces its user. */
        fun panelFacing(panel: Int?): CameraFacing = when (panel) {
            PANEL_FRONT -> CameraFacing.FRONT
            PANEL_BACK -> CameraFacing.BACK
            else -> CameraFacing.EXTERNAL
        }

        /** _PLD's front panel, the display's side. */
        private const val PANEL_FRONT = 4

        /** _PLD's back panel. */
        private const val PANEL_BACK = 5

        /** A string value from the registry, or null where it isn't there. */
        private fun readString(key: Pointer, subKey: String, value: String): String? {
            val size = IntByReference(0)
            if (advapi.RegGetValueW(key, WString(subKey), WString(value), RRF_RT_REG_SZ, null,
                    null, size) != CR_SUCCESS || size.value <= 0) {
                return null
            }
            val buffer = Memory(size.value.toLong())
            if (advapi.RegGetValueW(key, WString(subKey), WString(value), RRF_RT_REG_SZ, null,
                    buffer, size) != CR_SUCCESS) {
                return null
            }
            return buffer.getWideString(0)
        }

        /** A DWORD value from the registry, or null where it isn't there. */
        private fun readDword(key: Pointer, subKey: String, value: String): Int? {
            val buffer = Memory(4)
            val size = IntByReference(4)
            return if (advapi.RegGetValueW(key, WString(subKey), WString(value), RRF_RT_REG_DWORD,
                    null, buffer, size) == CR_SUCCESS) {
                buffer.getInt(0)
            } else {
                null
            }
        }
    }
}

/**
 * Linux: no prompt guards a device node, so the camera is the app's wherever it can open one.
 * A sandboxed app reaches cameras through the camera portal instead, which asks the user.
 */
internal class LinuxSystem(
    /** The root of the file system, which tests replace. */
    private val root: File = File("/"),
    /** Connects to the camera portal, which a sandboxed app asks; null where there's none. */
    portal: () -> CameraAccess? = { CameraPortal.connect() },
    /** How often, once the portal has said yes, it's asked again whether it still does. */
    private val portalCheckMillis: Long = PORTAL_CHECK_MILLIS,
    /** The process's environment. */
    private val env: (String) -> String? = System::getenv,
) : DesktopSystem {
    override val os: DesktopOs = DesktopOs.LINUX

    override val sandboxed: Boolean
        get() = File(root, ".flatpak-info").exists() || env("SNAP") != null

    /** The camera portal, connected on first use, and only in a sandbox. */
    private val cameraPortal: CameraAccess? by lazy { if (sandboxed) portal() else null }

    /**
     * The portal's answer, or null until it has been asked, or since the user changed it in a way
     * that would have the portal ask again.
     */
    @Volatile
    private var portalAnswer: PermissionStatus? = null

    /**
     * The app's id as the portal knows it: the application's name in a Flatpak, and `snap.` and
     * the snap's name in a Snap; null outside a sandbox.
     */
    private val appId: String? by lazy {
        flatpakName() ?: (env("SNAP_INSTANCE_NAME") ?: env("SNAP_NAME"))?.let { "snap.$it" }
    }

    override fun permission(permission: Permission): PermissionStatus {
        if (permission == Permission.MICROPHONE) return PermissionStatus.GRANTED
        val nodes = File(root, "dev").listFiles { file -> file.name.matches(VIDEO_NODE) }
            .orEmpty()
        val usable = nodes.any { it.canRead() && it.canWrite() }
        if (sandboxed) {
            // A sandbox that shares the devices themselves needs no portal. Otherwise only the
            // portal's answer says, and it can't be read without asking: unasked is
            // requestable, and a sandbox with no portal to ask can't reach a camera at all.
            if (usable) return PermissionStatus.GRANTED
            portalAnswer?.let { return it }
            return if (cameraPortal?.available == true) {
                PermissionStatus.REQUESTABLE
            } else {
                PermissionStatus.RESTRICTED
            }
        }
        // No node is no camera, not a refusal; nodes the user can't open are a group the
        // administrator hasn't put them in.
        return if (nodes.isEmpty() || usable) {
            PermissionStatus.GRANTED
        } else {
            PermissionStatus.DENIED
        }
    }

    override suspend fun request(permission: Permission) {
        if (permission != Permission.CAMERA) return
        val portal = cameraPortal?.takeIf { it.available } ?: return
        portal.accessCamera()?.let { portalAnswer = it }
    }

    /**
     * In a sandbox, follows the user's answer for the camera as they change it in their settings,
     * whatever the session manager does with the PipeWire connections already made. The
     * permission store says at once, where the sandbox lets the app hear it. Flatpak's doesn't by
     * default, so once the portal has said yes, it's also asked every [portalCheckMillis] whether
     * it still does, which it answers without a dialog: where it doesn't, the answer is unknown
     * again, as a refusal and a reset look the same from there, and asking again tells them apart.
     */
    override fun watchPermissions(changed: () -> Unit): AutoCloseable {
        val portal = cameraPortal?.takeIf { it.available } ?: return AutoCloseable {}
        val store = appId?.let { app ->
            portal.watchPermission(app) { status ->
                portalAnswer = status.takeIf { it != PermissionStatus.REQUESTABLE }
                changed()
            }
        }
        val checks = ScheduledThreadPoolExecutor(1) {
            Thread(it, "camera-permission-check").apply { isDaemon = true }
        }
        checks.scheduleWithFixedDelay({
            if (portalAnswer == PermissionStatus.GRANTED && portal.stillAllowed() == false) {
                portalAnswer = null
                changed()
            }
        }, portalCheckMillis, portalCheckMillis, TimeUnit.MILLISECONDS)
        return AutoCloseable {
            checks.shutdownNow()
            store?.close()
        }
    }

    /**
     * A connection to PipeWire that reaches the cameras the portal has let the app use, which
     * the caller closes, or null until the portal has.
     */
    fun pipeWireRemote(): Int? =
        if (portalAnswer == PermissionStatus.GRANTED) cameraPortal?.openPipeWireRemote() else null

    override fun facing(properties: Map<String, String>): CameraFacing {
        properties["api.libcamera.location"]?.let { return libcameraFacing(it) }
        val sysfs = properties["sysfs.path"] ?: return CameraFacing.EXTERNAL
        return removableFacing(removable(File(root, sysfs.removePrefix("/"))))
    }

    /** The application's name in `/.flatpak-info`, in a Flatpak. */
    private fun flatpakName(): String? {
        val info = File(root, ".flatpak-info").takeIf { it.isFile } ?: return null
        var section = ""
        for (line in info.readLines().map(String::trim)) {
            when {
                line.startsWith("[") -> section = line
                section == "[Application]" && line.startsWith("name=") ->
                    return line.substringAfter('=')
            }
        }
        return null
    }

    /** The `removable` attribute of the nearest USB device above [device] in sysfs. */
    private fun removable(device: File): String? {
        var current: File? = device
        while (current != null && current.path.length > root.path.length) {
            val attribute = File(current, "removable")
            if (attribute.isFile) return attribute.readText().trim()
            current = current.parentFile
        }
        return null
    }

    companion object {
        /** A V4L2 device node's name. */
        private val VIDEO_NODE = Regex("video[0-9]+")

        /** How often the portal is asked whether it still says yes, as the provider polls. */
        private const val PORTAL_CHECK_MILLIS = 2_000L

        /** libcamera's location property: front, back or external. */
        fun libcameraFacing(location: String): CameraFacing = when (location) {
            "front" -> CameraFacing.FRONT
            "back" -> CameraFacing.BACK
            else -> CameraFacing.EXTERNAL
        }

        /**
         * Which way a USB camera faces from its port's `removable` attribute: a camera wired
         * to a fixed port is built in, which on a laptop or all-in-one faces the user.
         */
        fun removableFacing(removable: String?): CameraFacing =
            if (removable == "fixed") CameraFacing.FRONT else CameraFacing.EXTERNAL
    }
}
