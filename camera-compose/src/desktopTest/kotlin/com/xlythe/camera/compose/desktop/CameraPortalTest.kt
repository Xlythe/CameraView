package com.xlythe.camera.compose.desktop

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.CameraCallback
import com.xlythe.camera.compose.CameraCapabilities
import com.xlythe.camera.compose.CameraFailure
import com.xlythe.camera.compose.CameraFormat
import com.xlythe.camera.compose.InterruptionReason
import com.xlythe.camera.compose.OpenedCamera
import com.xlythe.camera.compose.Permission
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DBusBindings
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.DesktopPlatform
import com.xlythe.camera.compose.media.LibC
import com.xlythe.camera.compose.media.MediaRuntime
import com.xlythe.camera.compose.media.devices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Linux camera portal client against a portal of the test's own, on a private D-Bus daemon
 * with no services to start, so neither the desktop's real portal nor its permission store is
 * ever asked. The fake hands out a real connection to the machine's PipeWire where it runs, so
 * the sandbox's whole path, from the request to PipeWire's device provider, runs for real.
 */
class CameraPortalTest {
    @Test
    fun aSandboxedAppAsksThePortalAndReachesPipeWireThroughIt() {
        val bus = PrivateBus.start() ?: return
        bus.use {
            FakePortal(bus.address).use { portal ->
                val client = assertNotNull(CameraPortal.connect(bus.address))
                client.use {
                    assertEquals(3, client.version)

                    portal.response = 0
                    assertEquals(PermissionStatus.GRANTED, runBlocking { client.accessCamera() })
                    portal.response = 2
                    assertEquals(PermissionStatus.DENIED, runBlocking { client.accessCamera() })
                    // A dismissed dialog is a no the portal keeps, not a question still open.
                    portal.response = 1
                    assertEquals(PermissionStatus.DENIED, runBlocking { client.accessCamera() })
                    assertEquals(3, portal.asked)

                    val fd = assertNotNull(client.openPipeWireRemote())
                    assertTrue(fd >= 0)
                    LibC.INSTANCE.close(fd)
                    Unit
                }
            }
        }
    }

    @Test
    fun thePermissionStoreSaysAtOnceWhenTheUserChangesTheAnswer() {
        val bus = PrivateBus.start() ?: return
        bus.use {
            FakePortal(bus.address).use { portal ->
                CameraPortal.connect(bus.address)!!.use { client ->
                    val heard = LinkedBlockingQueue<PermissionStatus>()
                    val watch = client.watchPermission(APP) { heard += it }

                    portal.storeChanged("{'$APP': ['no'], 'org.example.Other': ['yes']}")
                    assertEquals(PermissionStatus.DENIED, heard.poll(5, TimeUnit.SECONDS))
                    portal.storeChanged("{'$APP': ['yes']}")
                    assertEquals(PermissionStatus.GRANTED, heard.poll(5, TimeUnit.SECONDS))
                    // Gone from the record, or set to ask, the portal would show its dialog again.
                    portal.storeChanged("{'org.example.Other': ['yes']}")
                    assertEquals(PermissionStatus.REQUESTABLE, heard.poll(5, TimeUnit.SECONDS))
                    portal.storeChanged("{'$APP': ['ask']}")
                    assertEquals(PermissionStatus.REQUESTABLE, heard.poll(5, TimeUnit.SECONDS))
                    portal.storeChanged("@a{sas} {}", deleted = true)
                    assertEquals(PermissionStatus.REQUESTABLE, heard.poll(5, TimeUnit.SECONDS))
                    // Another record is another device's.
                    portal.storeChanged("{'$APP': ['no']}", record = "microphone")
                    assertNull(heard.poll(300, TimeUnit.MILLISECONDS))

                    watch.close()
                    portal.storeChanged("{'$APP': ['no']}")
                    assertNull(heard.poll(300, TimeUnit.MILLISECONDS), "nothing once it's closed")
                }
            }
        }
    }

    @Test
    fun thePortalSaysWithoutADialogWhetherItStillLetsTheAppIn() {
        val bus = PrivateBus.start() ?: return
        bus.use {
            CameraPortal.connect(bus.address)!!.use { client ->
                FakePortal(bus.address).use { portal ->
                    assertEquals(true, client.stillAllowed())
                    portal.remoteAllowed = false
                    assertEquals(false, client.stillAllowed())
                    assertEquals(0, portal.asked, "no dialog")
                }
                assertNull(client.stillAllowed(), "a portal that's gone can't say")
            }
        }
    }

    @Test
    fun cancellingTheRequestClosesThePortalsDialog() {
        val bus = PrivateBus.start() ?: return
        bus.use {
            FakePortal(bus.address).use { portal ->
                portal.response = null
                CameraPortal.connect(bus.address)!!.use { client ->
                    runBlocking {
                        // Elsewhere, since this thread blocks waiting for the dialog.
                        val request = async(Dispatchers.Default) { client.accessCamera() }
                        assertTrue(portal.shown.await(5, TimeUnit.SECONDS))
                        request.cancel()
                    }
                    assertTrue(portal.closed.await(5, TimeUnit.SECONDS), "the dialog is closed")
                }
            }
        }
    }

    @Test
    fun aRequestOutlivesThePortalItWasMadeThrough() {
        val bus = PrivateBus.start() ?: return
        bus.use {
            FakePortal(bus.address).use { portal ->
                portal.response = null
                val client = CameraPortal.connect(bus.address)!!
                runBlocking {
                    val request = async(Dispatchers.Default) { client.accessCamera() }
                    assertTrue(portal.shown.await(5, TimeUnit.SECONDS))
                    request.cancel()
                }
                // Closed at once, while the request's thread still closes the dialog over the
                // same connection and then unsubscribes from it.
                client.close()
                assertTrue(portal.closed.await(5, TimeUnit.SECONDS), "the dialog is closed")
            }
        }
    }

    @Test
    fun theSandboxAsksOnlyWhenTheAppDoesAndThenListsPipeWiresCameras() {
        val bus = PrivateBus.start() ?: return
        val runtime = MediaRuntime.get()
        val root = Files.createTempDirectory("sandbox").toFile()
        File(root, ".flatpak-info").writeText("[Application]\nname=com.example.Camera\n")
        bus.use {
            FakePortal(bus.address).use { portal ->
                portal.response = 0
                val system = LinuxSystem(root, portal = { CameraPortal.connect(bus.address) })
                val monitor = GstDeviceSource(runtime, polling = false, system::facing)
                var connected: ProviderWatch? = null
                val devices = PortalDeviceSource(monitor) {
                    system.pipeWireRemote()
                        ?.let { ProviderWatch.pipeWire(runtime, it, DBusBindings.get()) }
                        ?.also { connected = it }
                        ?.let { GstDeviceSource(runtime, polling = false, system::facing, watch = it) }
                }
                val provider = DesktopCameraProvider(
                    system, devices, GstStreamFactory(runtime, devices))
                provider.use {
                    assertEquals(
                        PermissionStatus.REQUESTABLE,
                        provider.permissionStatus(Permission.CAMERA).value)
                    assertEquals(0, portal.asked, "nothing asks until the app does")

                    runBlocking { withTimeout(10_000) { provider.request(Permission.CAMERA) } }

                    assertEquals(1, portal.asked)
                    assertEquals(
                        PermissionStatus.GRANTED, provider.permissionStatus(Permission.CAMERA).value)
                    val hasPlugin = runtime.devices.gst
                        .gst_device_provider_factory_find("pipewiredeviceprovider")
                        ?.also(runtime.gst::gst_object_unref) != null
                    println("PipeWire through the portal: plugin $hasPlugin, PipeWire running " +
                        "${portal.pipeWireRunning}, provider ${connected != null}, " +
                        "cameras ${provider.cameras.value.size}")
                    if (hasPlugin) assertNotNull(connected, "PipeWire's provider is connected")
                    if (hasPlugin && portal.pipeWireRunning) {
                        // Expected to be none on a machine with no camera, through PipeWire too.
                        System.getProperty("cameraview.desktop.expectedCameras")?.toInt()?.let {
                            assertEquals(it, provider.cameras.value.size)
                        }
                    }
                }
            }
        }
        root.deleteRecursively()
    }

    /**
     * A sandboxed app's camera, from start to frames, through the portal alone: PipeWire here is
     * a graph of the test's own, which the portal's connection is the only way to, and its
     * camera streams a test pattern as a USB camera's YUY2. Runs with
     * -Pcameraview.desktop.pipewire=true where PipeWire, WirePlumber and the GStreamer PipeWire
     * plugin are installed.
     */
    @Test
    fun aSandboxedAppPreviewsPipeWiresCameraThroughThePortal() {
        if (System.getProperty("cameraview.desktop.pipewire") != "true" || !PipeWireGraph.available()) return
        val runtime = MediaRuntime.get()
        val root = Files.createTempDirectory("sandbox").toFile()
        File(root, ".flatpak-info").writeText("[Application]\nname=com.example.Camera\n")
        PipeWireGraph.start().use { graph ->
            val bus = PrivateBus.start() ?: return
            bus.use {
                FakePortal(bus.address) { File(graph.runtime, "pipewire-0") }.use { portal ->
                    val system = LinuxSystem(root, portal = { CameraPortal.connect(bus.address) })
                    val devices = PortalDeviceSource(
                        GstDeviceSource(runtime, polling = false, system::facing)) {
                        system.pipeWireRemote()
                            ?.let { ProviderWatch.pipeWire(runtime, it, DBusBindings.get()) }
                            ?.let { GstDeviceSource(runtime, polling = false, system::facing, watch = it) }
                    }
                    DesktopCameraProvider(system, devices, GstStreamFactory(runtime, devices)).use { provider ->
                        val camera = graph.publish("Test YUY2 Camera", "cameraview-test-portal",
                            "video/x-raw,format=YUY2,width=640,height=480,framerate=30/1")
                        assertTrue(provider.cameras.value.isEmpty(), "no camera before the app asks")

                        runBlocking { withTimeout(10_000) { provider.request(Permission.CAMERA) } }
                        awaitTrue { provider.cameras.value.size == 1 }
                        val info = provider.cameras.value.single()
                        println("Through the portal: ${info.id} after ${portal.asked} question")

                        val opened = LinkedBlockingQueue<Any>()
                        provider.open(info, null, object : CameraCallback {
                            override fun onOpened(
                                camera: OpenedCamera,
                                format: CameraFormat,
                                capabilities: CameraCapabilities,
                            ) {
                                opened += camera
                            }

                            override fun onFailed(failure: CameraFailure) {
                                opened += failure
                            }

                            override fun onCapabilitiesChanged(capabilities: CameraCapabilities) = Unit

                            override fun onInterrupted(reason: InterruptionReason) = Unit

                            override fun onInterruptionEnded() = Unit
                        })
                        val open = opened.poll(10, TimeUnit.SECONDS)
                        assertIs<OpenedCamera>(open, "opened, not $open")
                        try {
                            val preview = assertIs<DesktopPreview>(open.preview)
                            val start = System.nanoTime()
                            awaitTrue { preview.frames.stats.received.get() >= 30 }
                            println("30 frames through the portal's PipeWire in " +
                                "${(System.nanoTime() - start) / 1_000_000} ms")

                            camera.unplug()
                            assertEquals(CameraFailure.Disconnected, opened.poll(10, TimeUnit.SECONDS))
                            awaitTrue { provider.cameras.value.isEmpty() }
                        } finally {
                            open.close()
                        }
                    }
                }
            }
        }
        root.deleteRecursively()
    }

    /** Waits up to ten seconds for [condition]. */
    private fun awaitTrue(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            assertTrue(System.nanoTime() < end, "timed out")
            Thread.sleep(20)
        }
    }

    /** A D-Bus daemon of the test's own, which starts no services, and is stopped by [close]. */
    private class PrivateBus private constructor(
        /** The daemon. */
        private val process: Process,
        /** The folder its socket and configuration are in. */
        private val folder: File,
        /** Its address. */
        val address: String,
    ) : AutoCloseable {
        override fun close() {
            process.destroy()
            process.waitFor(5, TimeUnit.SECONDS)
            folder.deleteRecursively()
        }

        companion object {
            /** A daemon, or null where this isn't Linux or there's no dbus-daemon to run. */
            fun start(): PrivateBus? {
                if (DesktopPlatform.current()?.os != DesktopOs.LINUX) return null
                val daemon = listOf("/usr/bin/dbus-daemon", "/bin/dbus-daemon")
                    .map(::File).firstOrNull { it.canExecute() }
                if (daemon == null) {
                    println("No dbus-daemon, so the portal isn't tested here")
                    return null
                }
                val folder = Files.createTempDirectory("cameraview-bus").toFile()
                val config = File(folder, "bus.conf")
                config.writeText(
                    """
                    <!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
                     "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
                    <busconfig>
                      <type>session</type>
                      <listen>unix:path=${File(folder, "bus").path}</listen>
                      <auth>EXTERNAL</auth>
                      <policy context="default">
                        <allow send_destination="*" eavesdrop="true"/>
                        <allow eavesdrop="true"/>
                        <allow own="*"/>
                      </policy>
                    </busconfig>
                    """.trimIndent(),
                )
                val process = ProcessBuilder(
                    daemon.path, "--config-file=${config.path}", "--nofork", "--print-address")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                val address = process.inputStream.bufferedReader().readLine()
                return PrivateBus(process, folder, address.trim())
            }
        }
    }

    /**
     * The portal's camera interface, on its own connection and thread: AccessCamera answers with
     * [response] by the Response signal, as the portal does once its dialog is answered, or
     * never where that's null; Close on a request counts down [closed]; OpenPipeWireRemote hands
     * out a connection to the machine's PipeWire, or one end of a socket pair where it isn't
     * running.
     */
    private class FakePortal(
        address: String,
        /** PipeWire's socket, which OpenPipeWireRemote connects to where it exists. */
        private val socket: () -> File? = ::pipeWireSocket,
    ) : AutoCloseable {
        /** The functions of libgio a service needs. */
        private val server: GioServer =
            Native.load("libgio-2.0.so.0", GioServer::class.java, MediaRuntime.LIBRARY_OPTIONS)

        /** GDBus and GLib. */
        private val dbus = DBusBindings.get()

        /** The response the next AccessCamera gets, or null for none. */
        @Volatile
        var response: Int? = 0

        /** Whether OpenPipeWireRemote hands out a connection, as the portal does after a yes. */
        @Volatile
        var remoteAllowed = true

        /** How many times the app has asked. */
        @Volatile
        var asked = 0

        /** Counted down when a dialog shows. */
        val shown = CountDownLatch(1)

        /** Counted down when the app closes a dialog. */
        val closed = CountDownLatch(1)

        /** Whether the machine runs PipeWire, whose connections the fake hands out. */
        val pipeWireRunning: Boolean
            get() = socket()?.exists() == true

        /** The service's main context, which its calls are dispatched in. */
        private val context = dbus.glib.g_main_context_new()

        /** Whether [close] has begun. */
        @Volatile
        private var stopping = false

        /** The interfaces, kept for as long as their objects are registered. */
        private val nodeInfo: Pointer

        /** The connection, once made. */
        @Volatile
        private var connection: Pointer? = null

        /** Takes every method call. */
        private val onCall = GioServer.MethodCall { _, sender, path, _, method, parameters, invocation, _ ->
            when (method) {
                "AccessCamera" -> accessCamera(sender!!, parameters!!, invocation!!)
                "OpenPipeWireRemote" -> if (remoteAllowed) {
                    openPipeWireRemote(invocation!!)
                } else {
                    server.g_dbus_method_invocation_return_dbus_error(
                        invocation!!, "org.freedesktop.portal.Error.NotAllowed", "Permission denied")
                }
                "Close" -> {
                    server.g_dbus_method_invocation_return_value(invocation!!, null)
                    closed.countDown()
                }
                else -> server.g_dbus_method_invocation_return_dbus_error(
                    invocation!!, "org.freedesktop.DBus.Error.UnknownMethod", "$path $method")
            }
        }

        /** Answers every property read. */
        private val onProperty = GioServer.GetProperty { _, _, _, _, property, _, _ ->
            when (property) {
                "version" -> dbus.variant("uint32 3")
                else -> dbus.variant("false")
            }
        }

        /** The vtable both interfaces are registered with: method call, get, set, padding. */
        private val vtable = Memory(Native.POINTER_SIZE * 11L).apply {
            clear()
            setPointer(0, CallbackReference.getFunctionPointer(onCall))
            setPointer(Native.POINTER_SIZE.toLong(), CallbackReference.getFunctionPointer(onProperty))
        }

        /** Runs the service. */
        private val thread: Thread

        init {
            val error = PointerByReference()
            nodeInfo = server.g_dbus_node_info_new_for_xml(INTROSPECTION, error)
                ?: error("Bad introspection: ${dbus.takeError(error)}")
            val ready = CountDownLatch(1)
            thread = Thread({
                dbus.glib.g_main_context_push_thread_default(context)
                val connection = dbus.gio.g_dbus_connection_new_for_address_sync(
                    address, 1 or 8, null, null, error)!!
                this.connection = connection
                val camera = server.g_dbus_node_info_lookup_interface(nodeInfo, CameraPortal.CAMERA)!!
                server.g_dbus_connection_register_object(
                    connection, CameraPortal.PATH, camera, vtable, null, null, error)
                for (name in listOf(CameraPortal.PORTAL, STORE)) {
                    val owned = dbus.gio.g_dbus_connection_call_sync(
                        connection, "org.freedesktop.DBus", "/org/freedesktop/DBus",
                        "org.freedesktop.DBus", "RequestName",
                        dbus.variant("('$name', uint32 4)"), null, 0, 5_000, null, error)
                    owned?.let(dbus.glib::g_variant_unref)
                }
                ready.countDown()
                while (!stopping) dbus.glib.g_main_context_iteration(context, true)
                dbus.gobject.g_object_unref(connection)
                dbus.glib.g_main_context_pop_thread_default(context)
            }, "fake-portal").apply {
                isDaemon = true
                start()
            }
            check(ready.await(5, TimeUnit.SECONDS)) { "the fake portal didn't start" }
        }

        /** Answers AccessCamera with a request whose Response follows, if [response] says. */
        private fun accessCamera(sender: String, parameters: Pointer, invocation: Pointer) {
            asked++
            val printed = server.g_variant_print(parameters, false)
            val token = Regex("'handle_token': <'([^']+)'>").find(printed.getString(0))!!
                .groupValues[1]
            server.g_free(printed)
            val handle = "${CameraPortal.PATH}/request/" +
                "${sender.removePrefix(":").replace('.', '_')}/$token"
            val error = PointerByReference()
            val request = server.g_dbus_node_info_lookup_interface(nodeInfo, CameraPortal.REQUEST)!!
            server.g_dbus_connection_register_object(
                connection!!, handle, request, vtable, null, null, error)
            server.g_dbus_method_invocation_return_value(
                invocation, dbus.variant("(objectpath '$handle',)"))
            shown.countDown()
            val code = response ?: return
            server.g_dbus_connection_emit_signal(
                connection!!, sender, handle, CameraPortal.REQUEST, "Response",
                dbus.variant("(uint32 $code, @a{sv} {})"), error)
        }

        /**
         * Says, as the permission store does, that [record] in its device table changed to
         * [answers], every app's, in GVariant's text format, or was [deleted].
         */
        fun storeChanged(answers: String, record: String = "camera", deleted: Boolean = false) {
            val error = PointerByReference()
            server.g_dbus_connection_emit_signal(
                connection!!, null, STORE_PATH, STORE, "Changed",
                dbus.variant("('devices', '$record', $deleted, <byte 0>, $answers)"), error)
            dbus.takeError(error)?.let { error(it) }
        }

        /** Hands out a connection to PipeWire, or a socket pair's end where it isn't running. */
        private fun openPipeWireRemote(invocation: Pointer) {
            val socket = socket()?.takeIf { it.exists() }
            val fd = if (socket != null) {
                connectTo(socket)
            } else {
                IntArray(2).also { Sockets.INSTANCE.socketpair(AF_UNIX, SOCK_STREAM, 0, it) }[0]
            }
            val list = server.g_unix_fd_list_new_from_array(intArrayOf(fd), 1)
            server.g_dbus_method_invocation_return_value_with_unix_fd_list(
                invocation, dbus.variant("(handle 0,)"), list)
            dbus.gobject.g_object_unref(list)
        }

        override fun close() {
            stopping = true
            dbus.glib.g_main_context_wakeup(context)
            thread.join(5_000)
        }

        companion object {
            /** PipeWire's socket, where it runs for this user. */
            fun pipeWireSocket(): File? = System.getenv("XDG_RUNTIME_DIR")
                ?.let { File(it, "pipewire-0") }

            /** A new connection to the Unix socket at [path]. */
            fun connectTo(path: File): Int {
                val fd = Sockets.INSTANCE.socket(AF_UNIX, SOCK_STREAM, 0)
                val bytes = path.path.toByteArray()
                val address = Memory(SOCKADDR_UN_SIZE).apply {
                    clear()
                    setShort(0, AF_UNIX.toShort())
                    write(2, bytes, 0, bytes.size)
                }
                check(Sockets.INSTANCE.connect(fd, address, SOCKADDR_UN_SIZE.toInt()) == 0) {
                    "couldn't connect to $path"
                }
                return fd
            }

            /** The permission store: its bus name and interface, which are the same. */
            private const val STORE = "org.freedesktop.impl.portal.PermissionStore"

            /** The permission store's object. */
            private const val STORE_PATH = "/org/freedesktop/impl/portal/PermissionStore"

            /** AF_UNIX. */
            private const val AF_UNIX = 1

            /** SOCK_STREAM. */
            private const val SOCK_STREAM = 1

            /** The size of a sockaddr_un. */
            private const val SOCKADDR_UN_SIZE = 110L

            /** The portal's interfaces, as far as the client uses them. */
            private val INTROSPECTION = """
                <node>
                  <interface name="${CameraPortal.CAMERA}">
                    <method name="AccessCamera">
                      <arg type="a{sv}" name="options" direction="in"/>
                      <arg type="o" name="handle" direction="out"/>
                    </method>
                    <method name="OpenPipeWireRemote">
                      <arg type="a{sv}" name="options" direction="in"/>
                      <arg type="h" name="fd" direction="out"/>
                    </method>
                    <property name="IsCameraPresent" type="b" access="read"/>
                    <property name="version" type="u" access="read"/>
                  </interface>
                  <interface name="${CameraPortal.REQUEST}">
                    <method name="Close"/>
                    <signal name="Response">
                      <arg type="u" name="response"/>
                      <arg type="a{sv}" name="results"/>
                    </signal>
                  </interface>
                </node>
            """.trimIndent()
        }
    }

    /** The functions of libgio a D-Bus service calls, which the library itself never does. */
    private interface GioServer : Library {
        fun g_dbus_node_info_new_for_xml(xml: String, error: PointerByReference): Pointer?

        fun g_dbus_node_info_lookup_interface(info: Pointer, name: String): Pointer?

        fun g_dbus_connection_register_object(
            connection: Pointer,
            path: String,
            info: Pointer,
            vtable: Pointer,
            userData: Pointer?,
            freeUserData: Pointer?,
            error: PointerByReference,
        ): Int

        fun g_dbus_method_invocation_return_value(invocation: Pointer, value: Pointer?)

        fun g_dbus_method_invocation_return_value_with_unix_fd_list(
            invocation: Pointer,
            value: Pointer?,
            fdList: Pointer?,
        )

        fun g_dbus_method_invocation_return_dbus_error(
            invocation: Pointer,
            name: String,
            message: String,
        )

        fun g_dbus_connection_emit_signal(
            connection: Pointer,
            destination: String?,
            path: String,
            interfaceName: String,
            signal: String,
            parameters: Pointer?,
            error: PointerByReference,
        ): Boolean

        fun g_unix_fd_list_new_from_array(fds: IntArray, count: Int): Pointer

        fun g_variant_print(value: Pointer, typeAnnotate: Boolean): Pointer

        fun g_free(memory: Pointer?)

        /** A method call on a registered object. */
        fun interface MethodCall : Callback {
            fun invoke(
                connection: Pointer?,
                sender: String?,
                path: String?,
                interfaceName: String?,
                method: String?,
                parameters: Pointer?,
                invocation: Pointer?,
                userData: Pointer?,
            )
        }

        /** A property read on a registered object. */
        fun interface GetProperty : Callback {
            fun invoke(
                connection: Pointer?,
                sender: String?,
                path: String?,
                interfaceName: String?,
                property: String?,
                error: Pointer?,
                userData: Pointer?,
            ): Pointer?
        }
    }

    /** The C library's socket functions. */
    private interface Sockets : Library {
        fun socket(domain: Int, type: Int, protocol: Int): Int

        fun connect(fd: Int, address: Pointer, length: Int): Int

        fun socketpair(domain: Int, type: Int, protocol: Int, fds: IntArray): Int

        companion object {
            /** Linux's C library. */
            val INSTANCE: Sockets by lazy { Native.load("c", Sockets::class.java) }
        }
    }

    private companion object {
        /** The app the tests' changes are for, as the portal identifies it. */
        const val APP = "com.example.Camera"
    }
}
