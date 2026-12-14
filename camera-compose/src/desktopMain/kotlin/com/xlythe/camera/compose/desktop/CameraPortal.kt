package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DBusBindings
import com.xlythe.camera.compose.media.GioLibrary
import com.xlythe.camera.compose.media.LibC
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** How a sandboxed app asks for the camera; the portal, or a test's fake. */
internal interface CameraAccess {
    /** Whether there's a portal to ask. */
    val available: Boolean

    /** Asks for the camera; see [CameraPortal.accessCamera]. */
    suspend fun accessCamera(): PermissionStatus?

    /** A connection to PipeWire's cameras; see [CameraPortal.openPipeWireRemote]. */
    fun openPipeWireRemote(): Int?

    /** Whether the app may still reach the cameras; see [CameraPortal.stillAllowed]. */
    fun stillAllowed(): Boolean?

    /** Follows the user's answer as they change it; see [CameraPortal.watchPermission]. */
    fun watchPermission(appId: String, changed: (PermissionStatus) -> Unit): AutoCloseable
}

/**
 * The XDG desktop portal's camera, through which a sandboxed Linux app, as under Flatpak, asks
 * for the camera and then reaches it through PipeWire. The portal shows its own dialog and keeps
 * the user's answer, so asking again after a refusal comes back refused without a dialog.
 */
internal class CameraPortal private constructor(
    /** GDBus and the rest of GLib it needs. */
    private val dbus: DBusBindings,
    /** The connection to the session bus. */
    private val connection: Pointer,
) : CameraAccess, AutoCloseable {
    /** The functions of libgio. */
    private val gio = dbus.gio

    /** The functions of libglib. */
    private val glib = dbus.glib

    /** The camera interface's version, or null where the portal has none, read once. */
    val version: Int? by lazy {
        val reply = call(
            PROPERTIES, "Get", "('$CAMERA', 'version')", "(v)") ?: return@lazy null
        val boxed = glib.g_variant_get_child_value(reply, 0)
        val value = glib.g_variant_get_variant(boxed)
        glib.g_variant_get_uint32(value).also {
            glib.g_variant_unref(value)
            glib.g_variant_unref(boxed)
            glib.g_variant_unref(reply)
        }
    }

    override val available: Boolean
        get() = version != null

    /**
     * Asks for the camera, and returns the user's answer: [PermissionStatus.GRANTED], or
     * [PermissionStatus.DENIED] for anything else. The portal answers only yes or no, and keeps a
     * dialog dismissed without an answer as a no, which it gives again without a dialog until
     * the user changes it in their settings. Null where the portal couldn't be asked. Cancelling
     * the caller closes the dialog.
     */
    override suspend fun accessCamera(): PermissionStatus? = suspendCancellableCoroutine { continuation ->
        val request = AccessRequest { continuation.resume(it) }
        continuation.invokeOnCancellation { request.cancel() }
        request.start()
    }

    /**
     * A connection to PipeWire that reaches the cameras the user has let the app use, as a file
     * descriptor the caller closes, or null where the portal refused it.
     */
    override fun openPipeWireRemote(): Int? = openRemote().fd

    /**
     * Whether the user still lets the app reach the cameras: true or false, or null where the
     * portal couldn't be asked. The portal gives a PipeWire connection only while it keeps a yes
     * for the app, and refuses one without a dialog otherwise, so asking for one, and closing it
     * at once, reads the answer even where the sandbox hides the permission store.
     */
    override fun stillAllowed(): Boolean? {
        val remote = openRemote()
        remote.fd?.let {
            LibC.INSTANCE.close(it)
            return true
        }
        return if (remote.error?.contains(NOT_ALLOWED) == true) false else null
    }

    /**
     * Follows the permission store's record of the camera permission of the app with [appId],
     * as the portal identifies it, and calls [changed] with where it stands each time the store
     * changes it: [PermissionStatus.GRANTED] for a yes, [PermissionStatus.DENIED] for a no, and
     * [PermissionStatus.REQUESTABLE] where the record is gone or says to ask, so the portal would
     * show its dialog again. Closing it stops following. Only a sandbox that lets the app talk to
     * the store hears from it; Flatpak's doesn't by default, and there [changed] never runs.
     */
    override fun watchPermission(appId: String, changed: (PermissionStatus) -> Unit): AutoCloseable =
        PermissionWatch(appId, changed).also { it.start() }

    /** Asks the portal for a PipeWire connection. */
    private fun openRemote(): Remote {
        val error = PointerByReference()
        val fds = PointerByReference()
        val type = glib.g_variant_type_new("(h)")
        val reply = gio.g_dbus_connection_call_with_unix_fd_list_sync(
            connection, PORTAL, PATH, CAMERA, "OpenPipeWireRemote",
            dbus.variant("(@a{sv} {},)"), type, 0, TIMEOUT_MILLIS, null, fds, null, error)
        glib.g_variant_type_free(type)
        if (reply == null) return Remote(null, dbus.takeError(error))
        val handle = glib.g_variant_get_child_value(reply, 0)
        val index = glib.g_variant_get_handle(handle)
        glib.g_variant_unref(handle)
        glib.g_variant_unref(reply)
        val list = fds.value ?: return Remote(null, null)
        val fd = gio.g_unix_fd_list_get(list, index, error)
        dbus.gobject.g_object_unref(list)
        return Remote(fd.takeIf { it >= 0 }, dbus.takeError(error))
    }

    /** What asking for a PipeWire connection gave. */
    private class Remote(
        /** The connection's file descriptor, or null where there's none. */
        val fd: Int?,
        /** Why there's none, as GDBus says it, where it said. */
        val error: String?,
    )

    override fun close() = dbus.gobject.g_object_unref(connection)

    /** Calls [method] on the portal's [interfaceName] with [parameters], expecting [replyType]. */
    private fun call(
        interfaceName: String,
        method: String,
        parameters: String,
        replyType: String,
        path: String = PATH,
    ): Pointer? {
        val error = PointerByReference()
        val type = glib.g_variant_type_new(replyType)
        val reply = gio.g_dbus_connection_call_sync(
            connection, PORTAL, path, interfaceName, method, dbus.variant(parameters), type, 0,
            TIMEOUT_MILLIS, null, error)
        glib.g_variant_type_free(type)
        if (reply == null) dbus.takeError(error)
        return reply
    }

    /**
     * One AccessCamera call: its own thread runs its own main context, which the portal's
     * Response signal is delivered in, until the answer comes or the caller gives up.
     */
    private inner class AccessRequest(
        /** Takes the answer, once. */
        private val answered: (PermissionStatus?) -> Unit,
    ) {
        /** The context the signal is delivered in. */
        private val context = glib.g_main_context_new()

        /** Whether the caller has given up. */
        @Volatile
        private var cancelled = false

        /** The portal's response code, once it has answered: 0 yes, anything else no. */
        @Volatile
        private var response: Int? = null

        /** Takes the Response signal; held here so it isn't collected while subscribed. */
        private val onResponse = GioLibrary.SignalCallback { _, _, _, _, _, parameters, _ ->
            if (parameters != null) {
                val code = glib.g_variant_get_child_value(parameters, 0)
                response = glib.g_variant_get_uint32(code)
                glib.g_variant_unref(code)
            }
        }

        fun start() {
            // The request keeps the connection until its thread is done with it, since the
            // portal may close while the thread still closes the dialog and unsubscribes.
            dbus.gobject.g_object_ref(connection)
            Thread(::run, "camera-portal").apply {
                isDaemon = true
                start()
            }
        }

        fun cancel() {
            cancelled = true
            glib.g_main_context_wakeup(context)
        }

        private fun run() {
            glib.g_main_context_push_thread_default(context)
            val subscriptions = mutableListOf<Int>()
            var handle: String? = null
            try {
                // Subscribed before asking, at the path the token gives, so a portal that
                // answers at once, as for an app it remembers, isn't missed.
                val token = "cameraview${TOKENS.incrementAndGet()}"
                val expected = requestPath(token)
                subscriptions += subscribe(expected)
                val reply = call(CAMERA, "AccessCamera", "({'handle_token': <'$token'>},)", "(o)")
                    ?: return answered(null)
                val path = glib.g_variant_get_child_value(reply, 0)
                handle = glib.g_variant_get_string(path, null)
                glib.g_variant_unref(path)
                glib.g_variant_unref(reply)
                // A portal older than handle tokens names its own path.
                if (handle != null && handle != expected) subscriptions += subscribe(handle)
                while (response == null && !cancelled) {
                    glib.g_main_context_iteration(context, true)
                }
                if (cancelled) {
                    handle?.let { call(REQUEST, "Close", "()", "()", path = it) }
                }
                answered(
                    when (response) {
                        0 -> PermissionStatus.GRANTED
                        null -> null
                        else -> PermissionStatus.DENIED
                    },
                )
            } finally {
                subscriptions.forEach { gio.g_dbus_connection_signal_unsubscribe(connection, it) }
                // Signals already queued for the context are dropped with it.
                while (glib.g_main_context_iteration(context, false)) Unit
                glib.g_main_context_pop_thread_default(context)
                glib.g_main_context_unref(context)
                dbus.gobject.g_object_unref(connection)
            }
        }

        /** Subscribes to the Response signal of the request at [path]. */
        private fun subscribe(path: String): Int = gio.g_dbus_connection_signal_subscribe(
            connection, PORTAL, REQUEST, "Response", path, null, 0, onResponse, null, null)

        /** The path the portal gives the request with [token]. */
        private fun requestPath(token: String): String {
            val sender = gio.g_dbus_connection_get_unique_name(connection).orEmpty()
                .removePrefix(":").replace('.', '_')
            return "$PATH/request/$sender/$token"
        }
    }

    /**
     * Follows the store's Changed signal on its own thread, which runs its own main context for
     * the signal to be delivered in, until closed.
     */
    private inner class PermissionWatch(
        /** The app whose record is followed, as the portal identifies it. */
        private val appId: String,
        /** Takes where the permission stands after each change. */
        private val changed: (PermissionStatus) -> Unit,
    ) : AutoCloseable {
        /** The context the signal is delivered in. */
        private val context = glib.g_main_context_new()

        /** Whether [close] has run. */
        @Volatile
        private var closed = false

        /** Counted down once the bus routes the signal to the watch. */
        private val subscribed = CountDownLatch(1)

        /** Takes the Changed signal; held here so it isn't collected while subscribed. */
        private val onChanged = GioLibrary.SignalCallback { _, _, _, _, _, parameters, _ ->
            parameters?.let(::statusIn)?.let(changed)
        }

        /** Runs [context]. */
        private val thread = Thread(::run, "camera-permission-watch").apply { isDaemon = true }

        /** Starts following, and returns once the store's next change is sure to be heard. */
        fun start() {
            // As a request does, the watch keeps the connection until its thread is done with it.
            dbus.gobject.g_object_ref(connection)
            thread.start()
            subscribed.await(TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
        }

        override fun close() {
            closed = true
            glib.g_main_context_wakeup(context)
            thread.join(TIMEOUT_MILLIS.toLong())
        }

        private fun run() {
            glib.g_main_context_push_thread_default(context)
            val subscription = gio.g_dbus_connection_signal_subscribe(
                connection, STORE, STORE, "Changed", STORE_PATH, DEVICES, 0, onChanged, null, null)
            try {
                // The bus takes the match rule before this call, as it answers in order.
                busCall("GetId")?.let(glib::g_variant_unref)
                subscribed.countDown()
                while (!closed) glib.g_main_context_iteration(context, true)
            } finally {
                gio.g_dbus_connection_signal_unsubscribe(connection, subscription)
                // Signals already queued for the context are dropped with it.
                while (glib.g_main_context_iteration(context, false)) Unit
                glib.g_main_context_pop_thread_default(context)
                glib.g_main_context_unref(context)
                dbus.gobject.g_object_unref(connection)
            }
        }

        /**
         * Where the app's camera permission stands after the change in [parameters]: the
         * signal's table, record, whether the record was deleted, its data and every app's
         * answers. Null where the change is to another record.
         */
        private fun statusIn(parameters: Pointer): PermissionStatus? {
            val record = glib.g_variant_get_child_value(parameters, 1)
            val camera = glib.g_variant_get_string(record, null) == CAMERA_RECORD
            glib.g_variant_unref(record)
            if (!camera) return null
            val deletion = glib.g_variant_get_child_value(parameters, 2)
            val deleted = glib.g_variant_get_boolean(deletion)
            glib.g_variant_unref(deletion)
            if (deleted) return PermissionStatus.REQUESTABLE
            val apps = glib.g_variant_get_child_value(parameters, 4)
            val type = glib.g_variant_type_new("as")
            val answers = glib.g_variant_lookup_value(apps, appId, type)
            glib.g_variant_type_free(type)
            glib.g_variant_unref(apps)
            val values = answers?.let { array ->
                val strings = (0 until glib.g_variant_n_children(array)).map { index ->
                    val value = glib.g_variant_get_child_value(array, index)
                    glib.g_variant_get_string(value, null).also { glib.g_variant_unref(value) }
                }
                glib.g_variant_unref(array)
                strings
            }.orEmpty()
            return when {
                YES in values -> PermissionStatus.GRANTED
                NO in values -> PermissionStatus.DENIED
                else -> PermissionStatus.REQUESTABLE
            }
        }

        /** Calls [method] on the bus itself. */
        private fun busCall(method: String): Pointer? {
            val error = PointerByReference()
            val reply = gio.g_dbus_connection_call_sync(
                connection, BUS, BUS_PATH, BUS, method, null, null, 0, TIMEOUT_MILLIS, null, error)
            if (reply == null) dbus.takeError(error)
            return reply
        }
    }

    companion object {
        /** The portal's bus name. */
        const val PORTAL = "org.freedesktop.portal.Desktop"

        /** The portal's object. */
        const val PATH = "/org/freedesktop/portal/desktop"

        /** The camera interface. */
        const val CAMERA = "org.freedesktop.portal.Camera"

        /** The interface of each request the portal answers later. */
        const val REQUEST = "org.freedesktop.portal.Request"

        /** The standard properties interface. */
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"

        /** The permission store: its bus name and interface, which are the same. */
        private const val STORE = "org.freedesktop.impl.portal.PermissionStore"

        /** The permission store's object. */
        private const val STORE_PATH = "/org/freedesktop/impl/portal/PermissionStore"

        /** The store's table of device permissions. */
        private const val DEVICES = "devices"

        /** The record in [DEVICES] of every app's answer for the camera. */
        private const val CAMERA_RECORD = "camera"

        /** An app's answer in the store where the user let it use the camera. */
        private const val YES = "yes"

        /** An app's answer in the store where the user refused it the camera. */
        private const val NO = "no"

        /** The error the portal refuses a PipeWire connection with, where it keeps no yes. */
        private const val NOT_ALLOWED = "org.freedesktop.portal.Error.NotAllowed"

        /** The message bus itself: its name and interface, which are the same. */
        private const val BUS = "org.freedesktop.DBus"

        /** The message bus's object. */
        private const val BUS_PATH = "/org/freedesktop/DBus"

        /** The session bus, as GDBus numbers it. */
        private const val SESSION_BUS = 2

        /** A client connection to a message bus, as GDBus's flags say it. */
        private const val CLIENT_OF_BUS = 1 or 8

        /**
         * How long a call may take. Each returns at once, as the dialog's answer comes later by
         * signal, and the first, the version, is read as the provider starts.
         */
        private const val TIMEOUT_MILLIS = 5_000

        /** Makes each request's token unique in the process. */
        private val TOKENS = AtomicInteger()

        /**
         * The portal on the session bus, or on the bus at [address] where given, as a test's;
         * null where there's no bus to reach.
         */
        fun connect(address: String? = null): CameraPortal? {
            val dbus = try {
                DBusBindings.get()
            } catch (e: UnsatisfiedLinkError) {
                return null
            }
            val error = PointerByReference()
            val connection = if (address == null) {
                dbus.gio.g_bus_get_sync(SESSION_BUS, null, error)
            } else {
                dbus.gio.g_dbus_connection_new_for_address_sync(
                    address, CLIENT_OF_BUS, null, null, error)
            }
            dbus.takeError(error)
            return connection?.let { CameraPortal(dbus, it) }
        }
    }
}
