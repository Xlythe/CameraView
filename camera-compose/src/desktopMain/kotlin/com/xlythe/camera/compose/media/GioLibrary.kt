package com.xlythe.camera.compose.media

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference

/**
 * The functions of libgio-2.0 the Linux camera portal calls: GDBus, the D-Bus client that
 * GLib, and so every GStreamer on Linux, already brings.
 */
internal interface GioLibrary : Library {
    fun g_bus_get_sync(type: Int, cancellable: Pointer?, error: PointerByReference): Pointer?

    fun g_dbus_connection_new_for_address_sync(
        address: String,
        flags: Int,
        observer: Pointer?,
        cancellable: Pointer?,
        error: PointerByReference,
    ): Pointer?

    fun g_dbus_connection_get_unique_name(connection: Pointer): String?

    fun g_dbus_connection_call_sync(
        connection: Pointer,
        busName: String?,
        path: String,
        interfaceName: String,
        method: String,
        parameters: Pointer?,
        replyType: Pointer?,
        flags: Int,
        timeoutMillis: Int,
        cancellable: Pointer?,
        error: PointerByReference,
    ): Pointer?

    fun g_dbus_connection_call_with_unix_fd_list_sync(
        connection: Pointer,
        busName: String?,
        path: String,
        interfaceName: String,
        method: String,
        parameters: Pointer?,
        replyType: Pointer?,
        flags: Int,
        timeoutMillis: Int,
        fdList: Pointer?,
        outFdList: PointerByReference,
        cancellable: Pointer?,
        error: PointerByReference,
    ): Pointer?

    fun g_dbus_connection_signal_subscribe(
        connection: Pointer,
        sender: String?,
        interfaceName: String?,
        member: String?,
        path: String?,
        arg0: String?,
        flags: Int,
        callback: SignalCallback,
        userData: Pointer?,
        freeUserData: Pointer?,
    ): Int

    fun g_dbus_connection_signal_unsubscribe(connection: Pointer, subscription: Int)

    fun g_unix_fd_list_get(list: Pointer, index: Int, error: PointerByReference): Int

    /** A D-Bus signal, delivered in the main context that subscribed to it. */
    fun interface SignalCallback : Callback {
        fun invoke(
            connection: Pointer?,
            sender: String?,
            path: String?,
            interfaceName: String?,
            signal: String?,
            parameters: Pointer?,
            userData: Pointer?,
        )
    }
}

/** The functions of libglib-2.0 GDBus needs alongside it: variants and main contexts. */
internal interface GLibVariantLibrary : Library {
    fun g_variant_parse(
        type: Pointer?,
        text: String,
        limit: Pointer?,
        end: Pointer?,
        error: PointerByReference,
    ): Pointer?

    fun g_variant_get_child_value(value: Pointer, index: Long): Pointer

    fun g_variant_get_variant(value: Pointer): Pointer

    fun g_variant_get_uint32(value: Pointer): Int

    fun g_variant_get_handle(value: Pointer): Int

    fun g_variant_get_string(value: Pointer, length: Pointer?): String?

    fun g_variant_get_boolean(value: Pointer): Boolean

    fun g_variant_n_children(value: Pointer): Long

    fun g_variant_lookup_value(dictionary: Pointer, key: String, type: Pointer?): Pointer?

    fun g_variant_unref(value: Pointer)

    fun g_variant_type_new(type: String): Pointer

    fun g_variant_type_free(type: Pointer)

    fun g_main_context_new(): Pointer

    fun g_main_context_push_thread_default(context: Pointer)

    fun g_main_context_pop_thread_default(context: Pointer)

    fun g_main_context_iteration(context: Pointer, mayBlock: Boolean): Boolean

    fun g_main_context_wakeup(context: Pointer)

    fun g_main_context_unref(context: Pointer)

    fun g_error_free(error: Pointer)
}

/** The functions of libgobject-2.0 the desktop camera calls. */
internal interface GObjectLibrary : Library {
    fun g_object_new_with_properties(
        type: Long,
        count: Int,
        names: Pointer?,
        values: Pointer?,
    ): Pointer?

    fun g_object_ref(instance: Pointer): Pointer

    fun g_object_unref(instance: Pointer)
}

/** GDBus and what it needs from GLib and GObject, bound from Linux's own libraries. */
internal class DBusBindings private constructor(
    /** libgio-2.0. */
    val gio: GioLibrary,
    /** libglib-2.0's variants and main contexts. */
    val glib: GLibVariantLibrary,
    /** libgobject-2.0. */
    val gobject: GObjectLibrary,
) {
    /** The message of [error], a GError that this frees. */
    fun takeError(error: PointerByReference): String? {
        val value = error.value ?: return null
        val message = value.getPointer(GError.MESSAGE_OFFSET)?.getString(0, UTF_8)
        glib.g_error_free(value)
        return message
    }

    /** A variant parsed from GVariant's text format, floating, so a call taking it consumes it. */
    fun variant(text: String): Pointer {
        val error = PointerByReference()
        return glib.g_variant_parse(null, text, null, null, error)
            ?: throw IllegalArgumentException("Bad variant $text: ${takeError(error)}")
    }

    companion object {
        /** Guards [bound]. */
        private val lock = Any()

        /** The process's bindings, once bound. */
        private var bound: DBusBindings? = null

        /** The bindings, bound on first use from the libraries Linux's GStreamer loads. */
        fun get(): DBusBindings = synchronized(lock) {
            bound ?: run {
                val options = MediaRuntime.LIBRARY_OPTIONS
                DBusBindings(
                    Native.load("libgio-2.0.so.0", GioLibrary::class.java, options),
                    Native.load("libglib-2.0.so.0", GLibVariantLibrary::class.java, options),
                    Native.load("libgobject-2.0.so.0", GObjectLibrary::class.java, options),
                ).also { bound = it }
            }
        }

        /** The encoding of GLib's strings. */
        private const val UTF_8 = "UTF-8"
    }
}

/** The C library's file functions, on Linux. */
internal interface LibC : Library {
    fun close(fd: Int): Int

    companion object {
        /** Linux's C library, bound on first use. */
        val INSTANCE: LibC by lazy { Native.load("c", LibC::class.java) }
    }
}

/** Where a GError's fields are: a 32-bit domain quark, a 32-bit code, then the message. */
internal object GError {
    /** The message's offset. */
    const val MESSAGE_OFFSET = 8L
}
