package com.xlythe.camera.compose.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

/**
 * A PipeWire graph of the test's own: a D-Bus daemon, PipeWire and WirePlumber, each a child of
 * the test's process, in one temporary folder. The bus starts no services and WirePlumber
 * watches no devices, so the graph reaches nothing of the machine's: not its sound cards,
 * cameras or Bluetooth, nor the PipeWire its own session runs. Cameras are published into it
 * with GStreamer's `pipewiresink`, as test patterns that come and go as a USB camera does.
 */
internal class PipeWireGraph private constructor(
    /** The folder everything runs in, removed on [close]. */
    private val folder: File,
) : AutoCloseable {
    /** The folder the graph's sockets are in, which its clients find it by. */
    val runtime: File = File(folder, "run")

    /** The graph's processes and the cameras published into it, in the order they started. */
    private val processes = mutableListOf<Process>()

    /** Stops the graph if the test's process ends first. */
    private val hook = Thread(::stopProcesses)

    /** What [connectThisProcess] replaced, to put back on [close]; null where it set nothing. */
    private var replaced: String? = null

    /** Whether [connectThisProcess] has run and not been undone. */
    private var connected = false

    /** The environment each of the graph's processes runs in. */
    private val environment: Map<String, String> = mapOf(
        "XDG_RUNTIME_DIR" to runtime.path,
        "PIPEWIRE_RUNTIME_DIR" to runtime.path,
        "XDG_CONFIG_HOME" to File(folder, "config").path,
        "XDG_STATE_HOME" to File(folder, "state").path,
        "XDG_DATA_HOME" to File(folder, "data").path,
        "DBUS_SESSION_BUS_ADDRESS" to "unix:path=" + File(runtime, "bus").path,
    )

    /** Starts the bus, PipeWire and WirePlumber, and waits until WirePlumber links streams. */
    private fun start() {
        Runtime.getRuntime().addShutdownHook(hook)
        // A runtime folder is the user's alone, as PipeWire and the bus expect.
        Files.createDirectory(runtime.toPath(), PosixFilePermissions.asFileAttribute(OWNER_ONLY))
        writeConfiguration()
        run("dbus", "dbus-daemon", "--config-file=${File(folder, "bus.conf").path}", "--nofork",
            "--nopidfile")
        awaitFile(File(runtime, "bus"))
        run("pipewire", "pipewire")
        awaitFile(File(runtime, PIPEWIRE_SOCKET))
        run("wireplumber", "wireplumber")
        // WirePlumber makes the default metadata as it starts its policy, which links streams.
        awaitTrue("started WirePlumber") {
            "metadata.name = \"default\"" in query("pw-cli", "ls", "Metadata")
        }
    }

    /**
     * Publishes a camera named [name], streaming a moving test pattern in [caps], as JPEG where
     * [jpeg] says so, and returns once a stream can link to it. [nodeName] names its node in the
     * graph, as a camera's own node is named, once per camera.
     */
    fun publish(name: String, nodeName: String, caps: String, jpeg: Boolean = false): Camera {
        val encode = if (jpeg) listOf("!", "jpegenc", "quality=85", "!", "image/jpeg") else emptyList()
        val properties = "props,media.class=(string)Video/Source,media.role=(string)Camera," +
            "node.name=(string)$nodeName,node.description=(string)\\\"$name\\\""
        val process = run(
            nodeName,
            "gst-launch-1.0", "-q", "videotestsrc", "is-live=true", "pattern=ball", "!", caps,
            *encode.toTypedArray(), "!", "pipewiresink", "mode=provide",
            "stream-properties=\"$properties\"")
        // pipewiresink lists its node a few tens of milliseconds before it says what buffers its
        // port streams in, and a stream that links in between gets no frames. A camera's own
        // node says so from the start, so the test waits for the stand-in to.
        awaitTrue("sized $name's buffers") {
            val node = objects("Node").entries
                .firstOrNull { "node.name = \"$nodeName\"" in it.value }?.key ?: return@awaitTrue false
            val port = objects("Port").entries
                .firstOrNull { "node.id = \"$node\"" in it.value }?.key ?: return@awaitTrue false
            "Param:Buffers" in query("pw-cli", "enum-params", port.toString(), "Buffers")
        }
        return Camera(process)
    }

    /** The graph's objects of [type], such as `Node`, as `pw-cli` lists them, by id. */
    private fun objects(type: String): Map<Int, String> =
        OBJECT.findAll(query("pw-cli", "ls", type)).associate { match ->
            match.groupValues[1].toInt() to match.groupValues[2]
        }

    /**
     * Points this process's own PipeWire clients, such as GStreamer's device provider and
     * source, at the graph from their next connection until [close]. PipeWire reads the
     * variable as each client connects, so the JVM's own copy of the environment isn't enough.
     */
    fun connectThisProcess() {
        replaced = System.getenv(RUNTIME_VARIABLE)
        LibC.INSTANCE.setenv(RUNTIME_VARIABLE, runtime.path, 1)
        connected = true
    }

    /** Stops every camera and the graph, and removes its folder. */
    override fun close() {
        if (connected) {
            replaced?.let { LibC.INSTANCE.setenv(RUNTIME_VARIABLE, it, 1) }
                ?: LibC.INSTANCE.unsetenv(RUNTIME_VARIABLE)
            connected = false
        }
        stopProcesses()
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        folder.deleteRecursively()
    }

    /** A published camera: the `gst-launch-1.0` process that streams it. */
    inner class Camera(
        /** The process; the camera is in the graph while it runs. */
        private val process: Process,
    ) {
        /** Takes the camera out of the graph, as a camera unplugged leaves it. */
        fun unplug() {
            stop(process)
            synchronized(processes) { processes -= process }
        }
    }

    /** Starts [command] in the graph's environment, logging to [log] in the folder. */
    private fun run(log: String, vararg command: String): Process {
        val builder = ProcessBuilder(*command)
            .redirectErrorStream(true)
            .redirectOutput(File(folder, "$log.log"))
        builder.environment().apply {
            for (variable in LEFT_OUT) remove(variable)
            putAll(environment)
        }
        val process = builder.start()
        synchronized(processes) { processes += process }
        return process
    }

    /** What [command] prints, run to its end in the graph's environment. */
    private fun query(vararg command: String): String {
        val builder = ProcessBuilder(*command).redirectErrorStream(true)
        builder.environment().apply {
            for (variable in LEFT_OUT) remove(variable)
            putAll(environment)
        }
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(STOP_SECONDS, TimeUnit.SECONDS)
        return output
    }

    /** Stops every process the graph started: the cameras, then WirePlumber, PipeWire and the bus. */
    private fun stopProcesses() {
        val all = synchronized(processes) { processes.toList().also { processes.clear() } }
        for (process in all.asReversed()) stop(process)
    }

    /** Asks [process] to end, and makes it if it doesn't in time. */
    private fun stop(process: Process) {
        process.destroy()
        if (!process.waitFor(STOP_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(STOP_SECONDS, TimeUnit.SECONDS)
        }
    }

    /** Writes the bus's, PipeWire's and WirePlumber's configuration into the folder. */
    private fun writeConfiguration() {
        File(folder, "bus.conf").writeText(
            """
            <!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
             "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
            <busconfig>
              <type>session</type>
              <listen>unix:path=${File(runtime, "bus").path}</listen>
              <auth>EXTERNAL</auth>
              <policy context="default">
                <allow send_destination="*" eavesdrop="true"/>
                <allow eavesdrop="true"/>
                <allow own="*"/>
              </policy>
            </busconfig>
            """.trimIndent())
        // PipeWire's own modules, without the real-time module, which asks the system's RTKit.
        File(folder, "config/pipewire").mkdirs()
        File(folder, "config/pipewire/pipewire.conf").writeText(
            """
            context.properties = {
                core.daemon = true
                core.name = $PIPEWIRE_SOCKET
                module.access = true
            }
            context.spa-libs = {
                audio.convert.* = audioconvert/libspa-audioconvert
                support.* = support/libspa-support
            }
            context.modules = [
                { name = libpipewire-module-protocol-native }
                { name = libpipewire-module-metadata }
                { name = libpipewire-module-spa-device-factory }
                { name = libpipewire-module-spa-node-factory }
                { name = libpipewire-module-client-node }
                { name = libpipewire-module-client-device }
                { name = libpipewire-module-portal flags = [ ifexists nofail ] }
                { name = libpipewire-module-access }
                { name = libpipewire-module-adapter }
                { name = libpipewire-module-link-factory }
                { name = libpipewire-module-session-manager }
            ]
            context.objects = [
                { factory = spa-node-factory
                    args = {
                        factory.name = support.node.driver
                        node.name = Dummy-Driver
                        node.group = pipewire.dummy
                        priority.driver = 20000
                    }
                }
            ]
            """.trimIndent())
        // WirePlumber 0.4 reads Lua fragments, which run in name order before its own
        // 90-enable-all.lua turns the monitors on; 0.5 reads profiles from wireplumber.conf.d.
        File(folder, "config/wireplumber/main.lua.d").mkdirs()
        File(folder, "config/wireplumber/main.lua.d/80-no-devices.lua").writeText(
            """
            alsa_monitor.enabled = false
            v4l2_monitor.enabled = false
            libcamera_monitor.enabled = false
            """.trimIndent())
        File(folder, "config/wireplumber/bluetooth.lua.d").mkdirs()
        File(folder, "config/wireplumber/bluetooth.lua.d/80-no-devices.lua")
            .writeText("bluez_monitor.enabled = false\n")
        File(folder, "config/wireplumber/wireplumber.conf.d").mkdirs()
        File(folder, "config/wireplumber/wireplumber.conf.d/80-no-devices.conf").writeText(
            """
            wireplumber.profiles = {
                main = {
                    monitor.alsa = disabled
                    monitor.alsa-midi = disabled
                    monitor.bluez = disabled
                    monitor.bluez-midi = disabled
                    monitor.v4l2 = disabled
                    monitor.libcamera = disabled
                }
            }
            """.trimIndent())
    }

    /** Waits for [file] to appear, as a daemon's socket does once it listens. */
    private fun awaitFile(file: File) = awaitTrue("made ${file.name}") { file.exists() }

    /** Waits until [done], or fails saying what didn't happen. */
    private fun awaitTrue(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_SECONDS)
        while (System.nanoTime() < deadline) {
            if (done()) return
            Thread.sleep(POLL_MILLIS)
        }
        val logs = folder.listFiles { file -> file.extension == "log" }.orEmpty()
            .joinToString("\n") { "${it.name}:\n${it.readText().takeLast(LOG_TAIL)}" }
        close()
        throw IllegalStateException("The graph never $what\n$logs")
    }

    /** The C library's environment functions, which the PipeWire library reads from. */
    private interface LibC : Library {
        fun setenv(name: String, value: String, overwrite: Int): Int

        fun unsetenv(name: String): Int

        companion object {
            /** Bound once. */
            val INSTANCE: LibC by lazy { Native.load("c", LibC::class.java) }
        }
    }

    companion object {
        /** The variable PipeWire's clients find their daemon's sockets by. */
        private const val RUNTIME_VARIABLE = "PIPEWIRE_RUNTIME_DIR"

        /** One object as `pw-cli ls` lists it: its id, then its properties up to the next. */
        private val OBJECT = Regex("""(?m)^\s*id (\d+), type [^\n]*\n((?:(?!\s*id \d+, type ).*\n?)*)""")

        /** Read, write and search for the owner alone. */
        private val OWNER_ONLY = PosixFilePermissions.fromString("rwx------")

        /** The graph's socket, as PipeWire names its default one. */
        private const val PIPEWIRE_SOCKET = "pipewire-0"

        /**
         * What the graph's processes don't take from the test's environment: a display, or a
         * daemon of the machine's to reach instead of the graph's own.
         */
        private val LEFT_OUT =
            listOf("DISPLAY", "WAYLAND_DISPLAY", "PIPEWIRE_REMOTE", "DBUS_SYSTEM_BUS_ADDRESS")

        /** The programs the graph runs. */
        private val PROGRAMS = listOf("dbus-daemon", "pipewire", "wireplumber", "pw-cli", "gst-launch-1.0")

        /** How long the graph has to start. */
        private const val START_SECONDS = 15L

        /** How long a process has to stop. */
        private const val STOP_SECONDS = 5L

        /** How often a start is checked on. */
        private const val POLL_MILLIS = 50L

        /** How much of each log a failure to start shows. */
        private const val LOG_TAIL = 2_000

        /** Whether this machine can run the graph: Linux with every program it runs on the path. */
        fun available(): Boolean {
            if (!System.getProperty("os.name").startsWith("Linux")) return false
            val path = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            return PROGRAMS.all { program -> path.any { File(it, program).canExecute() } }
        }

        /** Starts a graph, which [close] stops. */
        fun start(): PipeWireGraph {
            val folder = Files.createTempDirectory("cameraview-pipewire").toFile()
            return PipeWireGraph(folder).apply { start() }
        }
    }
}
