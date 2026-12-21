package com.xlythe.camera.compose.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.xlythe.camera.compose.CameraFacing
import com.xlythe.camera.compose.CameraId
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.MediaRuntime
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * GStreamer's real device monitor on this machine. The build machines have no camera, so it
 * lists none there; a machine that names how many it expects with
 * -Pcameraview.desktop.expectedCameras=N is held to it. Devices are only listed, never opened.
 * Hot-plug is simulated with devices of a test type posted as a provider posts them.
 */
class DeviceMonitorTest {
    /** The runtime. */
    private val runtime = MediaRuntime.get()

    /** This machine's OS. */
    private val os = runtime.platform.os

    @Test
    fun theMonitorListsThisMachinesCamerasAndStopsCleanly() {
        val system = DesktopSystem.of(os)
        for (polling in listOf(false, true)) {
            val started = System.nanoTime()
            val source = GstDeviceSource(runtime, polling, system::facing)
            val listedIn = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            val records = source.records.value
            val cameras = CameraSelection.select(os, system.sandboxed, records)
            println("$os monitor (${if (polling) "asked" else "watched"}, $listedIn ms): " +
                "${records.size} video sources, ${cameras.size} cameras " +
                records.map { "${it.displayName} ${SourceApi.of(it)}" })
            System.getProperty(EXPECTED_CAMERAS)?.toInt()?.let {
                assertEquals(it, cameras.size, "cameras: ${cameras.map { c -> c.info }}")
            }
            assertTrue(records.all { it.deviceClass.split('/').containsAll(listOf("Video", "Source")) })
            source.refresh()
            source.close()
            assertTrue(source.records.value.isEmpty(), "a closed monitor lists nothing")
        }
    }

    @Test
    fun devicesThatComeAndGoAreListedAndDropped() {
        val source = GstDeviceSource(runtime, polling = false, facingOf = { CameraFacing.EXTERNAL })
        val fakes = FakeDevices(runtime)
        val before = source.records.value.size
        val bus = source.watch.bus()!!
        try {
            val webcam = fakes.device(
                "Test Webcam",
                "video/x-raw, format=(string)YUY2, width=(int)640, height=(int)480, framerate=(fraction)30/1",
                "props, device.api=(string)v4l2, device.path=(string)/dev/video-test, " +
                    "device.serial=(string)test-serial")

            fakes.post(bus, webcam, added = true)
            awaitTrue { source.records.value.size == before + 1 }
            val record = source.records.value.last()
            assertEquals("Test Webcam", record.displayName)
            assertEquals("Video/Source", record.deviceClass)
            assertEquals("v4l2", record.properties["device.api"])
            assertTrue(record.caps.startsWith("video/x-raw"), record.caps)
            val camera = CameraSelection.select(DesktopOs.LINUX, false, listOf(record)).single()
            assertEquals(CameraId("v4l2:test-serial"), camera.info.id)
            assertNull(source.createSource(record), "a test device makes no element")

            fakes.post(bus, webcam, added = true)
            Thread.sleep(200)
            assertEquals(before + 1, source.records.value.size, "a device listed twice is one device")

            fakes.post(bus, webcam, added = false)
            awaitTrue { source.records.value.size == before }
            assertNull(source.createSource(record), "a device that's gone makes no element")
            fakes.unref(webcam)
        } finally {
            runtime.gst.gst_object_unref(bus)
            source.close()
        }
    }

    @Test
    fun loopbackFeedsAreReadFromSysfsWhereTheModuleIsLoaded() {
        val root = Files.createTempDirectory("sysfs").toFile()
        try {
            val nodes = File(root, "sys/class/video4linux")
            for ((name, format) in listOf("video0" to null, "video40" to "YUYV:640x480@30\n", "video41" to "")) {
                val node = File(nodes, name).apply { mkdirs() }
                format?.let { File(node, "format").writeText(it) }
            }
            val loopbacks = V4l2Loopbacks(runtime, root)
            assertEquals(emptyMap(), loopbacks.feeds(), "without the module, nothing is read")

            File(root, "sys/module/v4l2loopback").mkdirs()
            assertEquals(mapOf("/dev/video40" to "YUYV:640x480@30", "/dev/video41" to ""), loopbacks.feeds())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun aLoopbackDeviceIsListedOnceFedAndDroppedOnceNot() {
        val loopbacks = FakeLoopbacks(FakeDevices(runtime))
        val source = GstDeviceSource(
            runtime, polling = false, facingOf = { CameraFacing.EXTERNAL }, loopbacks = loopbacks)
        try {
            fun listed() = source.records.value.filter { it.displayName == FakeLoopbacks.NAME }
            Thread.sleep(1_200)
            assertEquals(0, loopbacks.probes.get(), "nothing is probed while no feed changes")
            assertEquals(emptyList(), listed())

            loopbacks.fed = true
            awaitTrue { listed().size == 1 }
            val record = listed().single()
            assertEquals("Video/Source", record.deviceClass)
            assertEquals(CameraId("v4l2:${FakeLoopbacks.NODE}"),
                CameraSelection.select(DesktopOs.LINUX, false, listOf(record)).single().info.id)
            source.refresh()
            assertEquals(listOf(record), listed(), "listing again keeps the camera the probe found")

            loopbacks.fed = false
            awaitTrue { listed().isEmpty() }
            Thread.sleep(1_200)
            assertEquals(2, loopbacks.probes.get(), "probed once for each change")
        } finally {
            source.close()
        }
    }

    /**
     * One loopback device, fed or not as the test says, which a probe finds as GStreamer does: a
     * camera while it's fed, and an output while it isn't.
     */
    private class FakeLoopbacks(private val fakes: FakeDevices) : LoopbackWatch {
        /** Whether a producer feeds it. */
        @Volatile
        var fed = false

        /** How many times it's been probed. */
        val probes = AtomicInteger()

        override fun feeds(): Map<String, String> = mapOf(NODE to if (fed) "YUYV:640x480@30" else "")

        override fun probe(): List<Pointer> {
            probes.incrementAndGet()
            return listOf(fakes.device(
                NAME,
                "video/x-raw, format=(string)YUY2, width=(int)640, height=(int)480, framerate=(fraction)30/1",
                "props, device.api=(string)v4l2, device.path=(string)$NODE",
                if (fed) "Video/Source" else "Video/Sink"))
        }

        companion object {
            /** Its node. */
            const val NODE = "/dev/video-test-loopback"

            /** Its name. */
            const val NAME = "Test Loopback"
        }
    }

    /** Devices of a GstDevice subclass registered for the test, which a provider would make. */
    private class FakeDevices(private val runtime: MediaRuntime) {
        /** GStreamer's functions the test needs. */
        private interface Gst : Library {
            fun gst_device_get_type(): Long
            fun gst_caps_get_type(): Long
            fun gst_structure_get_type(): Long
            fun gst_caps_from_string(caps: String): Pointer?
            fun gst_structure_new_from_string(structure: String): Pointer?
            fun gst_structure_free(structure: Pointer)
            fun gst_message_new_device_added(source: Pointer?, device: Pointer): Pointer
            fun gst_message_new_device_removed(source: Pointer?, device: Pointer): Pointer
            fun gst_bus_post(bus: Pointer, message: Pointer): Boolean
        }

        /** GObject's functions the test needs. */
        private interface GObject : Library {
            fun g_type_query(type: Long, query: Pointer)
            fun g_type_from_name(name: String): Long
            fun g_type_register_static_simple(
                parent: Long,
                name: String,
                classSize: Int,
                classInit: Pointer?,
                instanceSize: Int,
                instanceInit: Pointer?,
                flags: Int,
            ): Long

            fun g_object_new_with_properties(
                type: Long,
                count: Int,
                names: Array<String>,
                values: Pointer,
            ): Pointer?

            fun g_value_init(value: Pointer, type: Long): Pointer

            fun g_value_set_string(value: Pointer, string: String)

            fun g_value_set_boxed(value: Pointer, boxed: Pointer)

            fun g_value_unset(value: Pointer)
        }

        /** The library files. */
        private val files = MediaRuntime.libraryFiles(runtime.platform, runtime.location)!!

        private val gst = Native.load(files.gstreamer, Gst::class.java, MediaRuntime.LIBRARY_OPTIONS)

        /** GObject's library, named as GLib's is. */
        private val gobjectFile = files.glib.replace("glib-2.0", "gobject-2.0")

        private val gobject = Native.load(gobjectFile, GObject::class.java, MediaRuntime.LIBRARY_OPTIONS)

        /** The test's device type. */
        private val type: Long = synchronized(FakeDevices::class.java) {
            gobject.g_type_from_name(TYPE_NAME).takeIf { it != 0L } ?: run {
                val parent = gst.gst_device_get_type()
                val query = Memory(QUERY_SIZE).apply { clear() }
                gobject.g_type_query(parent, query)
                gobject.g_type_register_static_simple(
                    parent, TYPE_NAME, query.getInt(CLASS_SIZE_OFFSET), null,
                    query.getInt(INSTANCE_SIZE_OFFSET), null, 0)
            }
        }

        /** A new device of [deviceClass], as a provider makes one. */
        fun device(name: String, caps: String, properties: String, deviceClass: String = "Video/Source"): Pointer {
            val capsHandle = gst.gst_caps_from_string(caps)!!
            val structure = gst.gst_structure_new_from_string(properties)!!
            // Not g_object_new, whose variable arguments JNA can't place for every ABI.
            val values = Memory(GVALUE_SIZE * 4).apply { clear() }
            val value = { index: Int, type: Long -> gobject.g_value_init(values.share(GVALUE_SIZE * index), type) }
            try {
                gobject.g_value_set_string(value(0, G_TYPE_STRING), name)
                gobject.g_value_set_string(value(1, G_TYPE_STRING), deviceClass)
                gobject.g_value_set_boxed(value(2, gst.gst_caps_get_type()), capsHandle)
                gobject.g_value_set_boxed(value(3, gst.gst_structure_get_type()), structure)
                return gobject.g_object_new_with_properties(
                    type, 4, arrayOf("display-name", "device-class", "caps", "properties"), values)!!
            } finally {
                for (index in 0 until 4) gobject.g_value_unset(values.share(GVALUE_SIZE * index))
                runtime.gst.gst_mini_object_unref(capsHandle)
                gst.gst_structure_free(structure)
            }
        }

        /** Posts [device]'s arrival or departure on [bus], as a provider does. */
        fun post(bus: Pointer, device: Pointer, added: Boolean) {
            val message = if (added) {
                gst.gst_message_new_device_added(null, device)
            } else {
                gst.gst_message_new_device_removed(null, device)
            }
            assertTrue(gst.gst_bus_post(bus, message))
        }

        /** Releases the test's own reference to [device]. */
        fun unref(device: Pointer) {
            runtime.gst.gst_object_unref(device)
        }

        companion object {
            /** The test type's name. */
            const val TYPE_NAME = "CameraViewTestDevice"

            /** G_TYPE_STRING: fundamental type 16, shifted as GLib does. */
            const val G_TYPE_STRING = 16L shl 2

            /** A GValue's size: its GType and two words of data. */
            const val GVALUE_SIZE = 24L

            /** GTypeQuery's size: a GType, a name and two sizes. */
            const val QUERY_SIZE = 24L

            /** GTypeQuery's class_size. */
            const val CLASS_SIZE_OFFSET = 16L

            /** GTypeQuery's instance_size. */
            const val INSTANCE_SIZE_OFFSET = 20L
        }
    }

    private companion object {
        /** How many cameras the machine is known to have, where it says. */
        const val EXPECTED_CAMERAS = "cameraview.desktop.expectedCameras"

        fun awaitTrue(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition()) {
                if (System.nanoTime() > deadline) fail("Timed out")
                Thread.sleep(10)
            }
        }
    }
}
