package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * GStreamer loads a plugin on first use, inside the app's process. The JVM faults on purpose as it
 * runs, at safepoint polls among other places, so these tests load plugins while the JVM is busy
 * with garbage collection, in a process of their own so that a fault taken the wrong way ends
 * only that process. No camera or microphone is opened: the plugins loaded register codecs only.
 */
class PluginLoadTest {
    @Test
    fun theRuntimeLeavesSegmentationFaultsToTheJvm() {
        assertFalse(MediaRuntime.get().gst.gst_segtrap_is_enabled())
    }

    @Test
    fun aJvmCollectingGarbageSurvivesLoadingPlugins() {
        repeat(PROCESSES) {
            val (exit, output) = runLoader(CODEC_PLUGINS)

            assertEquals(0, exit, output)
            assertContains(output, PluginLoader.DONE)
        }
    }

    internal companion object {
        /** How many loader processes the test starts, one after another. */
        private const val PROCESSES = 3

        /**
         * Plugins every supported runtime has that register codecs without opening a device. The
         * libav plugin registers hundreds of elements, so its load takes long enough to meet the
         * JVM's faults.
         */
        private val CODEC_PLUGINS = listOf("libav", "isomp4", "videoparsersbad", "audioparsers")

        /** How long a loader process may take. */
        private const val TIMEOUT_SECONDS = 120L

        /** Runs [PluginLoader] in a new JVM on [plugins], returning its exit status and output. */
        fun runLoader(plugins: List<String>): Pair<Int, String> {
            val java = File(System.getProperty("java.home"), "bin/java").path
            val properties = System.getProperties().stringPropertyNames()
                .filter { it.startsWith("com.xlythe.camera.") || it.startsWith("jna.") }
                .map { "-D$it=${System.getProperty(it)}" }
            val command = listOf(java, "-Xmx256m") + properties +
                listOf("-cp", System.getProperty("java.class.path"), PluginLoader::class.java.name) +
                plugins
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return -1 to "timed out: $output"
            }
            return process.exitValue() to output
        }
    }
}

/** The registry calls the loader makes, beyond what the runtime binds. */
internal interface GstRegistryLibrary : Library {
    fun gst_plugin_load_by_name(name: String): Pointer?
}

/**
 * Loads the plugins named in its arguments while one thread per core allocates, so collections
 * stop the JVM's threads at safepoint polls throughout. Prints [DONE] and exits 0 when every
 * plugin has loaded.
 */
internal object PluginLoader {
    /** What the loader prints once every plugin has loaded. */
    const val DONE = "plugins loaded"

    /** How long the allocating threads run before the first plugin loads, for the JIT to compile them. */
    private const val WARM_UP_MILLIS = 500L

    /** How many arrays each allocating thread keeps reachable, so they can't live on its stack. */
    private const val KEPT = 1024

    @JvmStatic
    fun main(args: Array<String>) {
        repeat(Runtime.getRuntime().availableProcessors()) {
            Thread {
                val kept = arrayOfNulls<LongArray>(KEPT)
                var index = 0
                while (true) {
                    kept[index] = LongArray(64)
                    index = (index + 1) % KEPT
                }
            }.apply { isDaemon = true }.start()
        }
        Thread.sleep(WARM_UP_MILLIS)
        val runtime = MediaRuntime.get()
        val file = checkNotNull(MediaRuntime.libraryFiles(runtime.platform, runtime.location)).gstreamer
        val registry = Native.load(file, GstRegistryLibrary::class.java, MediaRuntime.LIBRARY_OPTIONS)
        val missing = args.filter { name ->
            val plugin = registry.gst_plugin_load_by_name(name)
            plugin?.let(runtime.gst::gst_object_unref)
            plugin == null
        }
        if (missing.isNotEmpty()) {
            println("couldn't load $missing")
            exitProcess(1)
        }
        println(DONE)
        exitProcess(0)
    }
}
