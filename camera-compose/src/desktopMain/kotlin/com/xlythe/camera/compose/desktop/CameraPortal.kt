package com.xlythe.camera.compose.desktop

import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.PermissionStatus
import com.xlythe.camera.compose.media.DBusBindings
import com.xlythe.camera.compose.media.GioLibrary
import kotlinx.coroutines.suspendCancellableCoroutine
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
    override fun openPipeWireRemote(): Int? {
        val error = PointerByReference()
        val fds = PointerByReference()
        val type = glib.g_variant_type_new("(h)")
        val reply = gio.g_dbus_connection_call_with_unix_fd_list_sync(
            connection, PORTAL, PATH, CAMERA, "OpenPipeWireRemote",
            dbus.variant("(@a{sv} {},)"), type, 0, TIMEOUT_MILLIS, null, fds, null, error)
        glib.g_variant_type_free(type)
        if (reply == null) {
            dbus.takeError(error)
            return null
        }
        val handle = glib.g_variant_get_child_value(reply, 0)
        val index = glib.g_variant_get_handle(handle)
        glib.g_variant_unref(handle)
        glib.g_variant_unref(reply)
        val list = fds.value ?: return null
        val fd = gio.g_unix_fd_list_get(list, index, error)
        dbus.gobject.g_object_unref(list)
        dbus.takeError(error)
        return fd.takeIf { it >= 0 }
    }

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
