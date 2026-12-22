package com.xlythe.camera.compose

import android.os.Build
import androidx.annotation.WorkerThread
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Moves the emulator's virtual scene camera through its room, for a test that needs the camera
 * to move, as camera-view's own device tests do.
 *
 * The emulator moves the virtual scene camera and the motion sensors from one physical model, so
 * what the camera sees and what the sensors feel agree, which is what AR tracks by. The model is
 * driven through the emulator's gRPC endpoint on the host, which the emulator reaches at [HOST].
 * Nothing the tests depend on speaks HTTP/2, so this speaks the least of it that unary gRPC calls
 * need: one connection, a stream for each call, literal headers, and the reply's data frame as the
 * answer. The connection stays open between calls, because a busy emulator is slow to let the
 * guest open a new one to the host.
 *
 * Launch the emulator with `-grpc <port> -grpc-use-token`, read the token from its discovery file
 * (`grpc.token` in `avd/running/pid_<pid>.ini` under the temp directory), and pass both to the
 * instrumentation: `-e emulatorGrpcPort <port> -e emulatorGrpcToken <token>`.
 */
internal class EmulatorScene private constructor(
    /** The port the emulator's gRPC endpoint listens on, on the host. */
    private val port: Int,
    /** The endpoint's token, or null for an endpoint that asks for none. */
    private val token: String?,
) : Closeable {
    /** The connection calls go over, or null before the first call and after a failed one. */
    private var socket: Socket? = null

    /** The stream the next call opens: odd and rising, as a client's must be. */
    private var nextStream = 1

    /** Glides the camera to a place in the room, in metres from where it started. */
    @WorkerThread
    fun moveTo(x: Float, y: Float, z: Float) = set(POSITION, x, y, z)

    /** Sets the camera moving, in metres a second along each axis of the room, until told again. */
    @WorkerThread
    fun moveAt(x: Float, y: Float, z: Float) = set(VELOCITY, x, y, z)

    /** Glides the camera to face a way, in degrees about each axis of the room. */
    @WorkerThread
    fun turnTo(x: Float, y: Float, z: Float) = set(ROTATION, x, y, z)

    /** Where the camera is now, in metres. */
    @WorkerThread
    fun position(): FloatArray = floats(call("getPhysicalModel", target(POSITION)))

    /** Which way the camera faces now, in degrees about each axis of the room. */
    @WorkerThread
    fun rotation(): FloatArray = floats(call("getPhysicalModel", target(ROTATION)))

    @WorkerThread
    private fun set(target: Int, x: Float, y: Float, z: Float) {
        val values = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        values.putFloat(x).putFloat(y).putFloat(z)
        val parameter = ByteArrayOutputStream()
        // ParameterValue.data, field 1, packed floats.
        parameter.write(0x0a)
        parameter.write(values.capacity())
        parameter.write(values.array(), 0, values.capacity())
        val message = ByteArrayOutputStream()
        message.write(target(target))
        // PhysicalModelValue.value, field 3. Interpolation is left SMOOTH, so the camera glides
        // and the sensors feel it accelerate, as a hand-held phone would.
        message.write(0x1a)
        message.write(parameter.size())
        parameter.writeTo(message)
        call("setPhysicalModel", message.toByteArray())
    }

    /**
     * Makes one unary call and returns the reply's message.
     *
     * @throws IOException if the endpoint can't be reached or doesn't answer with a message, which
     *  is how a wrong token is refused
     */
    @WorkerThread
    @Synchronized
    private fun call(method: String, message: ByteArray): ByteArray = try {
        exchange(method, message)
    } catch (error: IOException) {
        // Whatever state the connection was left in, the next call starts a new one.
        close()
        throw error
    }

    @WorkerThread
    private fun exchange(method: String, message: ByteArray): ByteArray {
        val socket = socket ?: Socket().also {
            socket = it
            nextStream = 1
            it.connect(InetSocketAddress(HOST, port), TIMEOUT_MILLIS)
            it.soTimeout = TIMEOUT_MILLIS
            it.getOutputStream().write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII))
            writeFrame(it.getOutputStream(), SETTINGS, 0, 0, ByteArray(0))
        }
        val id = nextStream
        nextStream += 2
        val out = socket.getOutputStream()
        val headers = ByteArrayOutputStream()
        literal(headers, ":method", "POST")
        literal(headers, ":scheme", "http")
        literal(headers, ":path", SERVICE + method)
        literal(headers, ":authority", "localhost")
        literal(headers, "content-type", "application/grpc")
        literal(headers, "te", "trailers")
        token?.let { literal(headers, "authorization", "Bearer $it") }
        val body = ByteBuffer.allocate(5 + message.size)
        body.put(0).putInt(message.size).put(message)
        writeFrame(out, HEADERS, END_HEADERS, id, headers.toByteArray())
        writeFrame(out, DATA, END_STREAM, id, body.array())
        out.flush()

        val input = DataInputStream(socket.getInputStream())
        val reply = ByteArrayOutputStream()
        var answered = false
        while (true) {
            val length = (input.readUnsignedByte() shl 16) or input.readUnsignedShort()
            val type = input.readUnsignedByte()
            val flags = input.readUnsignedByte()
            val stream = input.readInt() and 0x7fffffff
            val payload = ByteArray(length)
            input.readFully(payload)
            if (type == SETTINGS && flags and ACK == 0) {
                writeFrame(out, SETTINGS, ACK, 0, ByteArray(0))
            } else if (type == PING && flags and ACK == 0) {
                writeFrame(out, PING, ACK, 0, payload)
            } else if (type == DATA) {
                if (length > 0) {
                    // Gives back the room the reply took, or over a long walk the emulator runs
                    // out of it and stops answering.
                    writeFrame(out, WINDOW_UPDATE, 0, 0, ByteBuffer.allocate(4).putInt(length).array())
                }
                if (stream == id) {
                    reply.write(payload)
                    answered = true
                }
            } else if (type == GOAWAY) {
                throw IOException("The emulator closed the connection")
            }
            if (stream == id && flags and END_STREAM != 0) break
        }
        val framed = reply.toByteArray()
        if (!answered || framed.size < 5) {
            throw IOException("The emulator refused $method; check $PORT_ARGUMENT and $TOKEN_ARGUMENT")
        }
        return framed.copyOfRange(5, framed.size)
    }

    /** Closes the connection to the emulator, which the next call opens again. */
    @Synchronized
    override fun close() {
        val open = socket
        socket = null
        try {
            open?.close()
        } catch (_: IOException) {
            // Already gone, which is all closing asks.
        }
    }

    companion object {
        /** The host, as the emulator sees it. */
        private const val HOST = "10.0.2.2"

        /** The instrumentation argument naming the gRPC port. */
        private const val PORT_ARGUMENT = "emulatorGrpcPort"

        /** The instrumentation argument carrying the gRPC token, if the endpoint wants one. */
        private const val TOKEN_ARGUMENT = "emulatorGrpcToken"

        /** The service every call goes to. */
        private const val SERVICE = "/android.emulation.control.EmulatorController/"

        /** How long a call is given, connecting and answering both. */
        private const val TIMEOUT_MILLIS = 5_000

        /** `PhysicalModelValue.PhysicalType.POSITION`: metres, x right, y up, z backwards. */
        private const val POSITION = 0

        /** `PhysicalModelValue.PhysicalType.ROTATION`: degrees about x, y and z. */
        private const val ROTATION = 1

        /** `PhysicalModelValue.PhysicalType.VELOCITY`: metres a second along x, y and z. */
        private const val VELOCITY = 8

        /** The HTTP/2 frame carrying a message. */
        private const val DATA = 0

        /** The HTTP/2 frame opening a stream. */
        private const val HEADERS = 1

        /** The HTTP/2 frame each side opens the connection with, and acknowledges. */
        private const val SETTINGS = 4

        /** The HTTP/2 frame a peer checks the connection with, which is answered in kind. */
        private const val PING = 6

        /** The HTTP/2 frame closing the connection. */
        private const val GOAWAY = 7

        /** The HTTP/2 frame giving the sender room for more data. */
        private const val WINDOW_UPDATE = 8

        /** The flag on the last frame of a stream. */
        private const val END_STREAM = 0x1

        /** The flag acknowledging a SETTINGS or PING frame. */
        private const val ACK = 0x1

        /** The flag saying a HEADERS frame holds every header. */
        private const val END_HEADERS = 0x4

        /** The scene the instrumentation was told how to reach, or null on a phone or without it. */
        fun fromArguments(): EmulatorScene? {
            val arguments = InstrumentationRegistry.getArguments()
            val port = arguments.getString(PORT_ARGUMENT) ?: return null
            val emulator = Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish"
            if (!emulator) return null
            return EmulatorScene(port.toInt(), arguments.getString(TOKEN_ARGUMENT))
        }

        /** `PhysicalModelValue.target`, field 1, left out when it's the default. */
        private fun target(target: Int): ByteArray =
            if (target == 0) ByteArray(0) else byteArrayOf(0x08, target.toByte())

        /** `PhysicalModelValue.value.data`, from a reply. */
        private fun floats(reply: ByteArray): FloatArray {
            var i = 0
            while (i + 3 < reply.size) {
                val tag = reply[i].toInt() and 0xff
                if (tag == 0x1a && reply[i + 2].toInt() == 0x0a) {
                    val length = reply[i + 3].toInt() and 0xff
                    val data = ByteBuffer.wrap(reply, i + 4, length).order(ByteOrder.LITTLE_ENDIAN)
                    return FloatArray(length / 4) { data.getFloat() }
                }
                if (tag and 7 != 0) break
                // A varint field: the tag, then bytes until one without its high bit.
                i++
                while (i < reply.size && reply[i].toInt() and 0x80 != 0) i++
                i++
            }
            throw IOException("The emulator described its physical model in a way not understood")
        }

        private fun writeFrame(out: OutputStream, type: Int, flags: Int, stream: Int, payload: ByteArray) {
            val header = ByteBuffer.allocate(9)
            header.put((payload.size shr 16).toByte()).put((payload.size shr 8).toByte())
                .put(payload.size.toByte()).put(type.toByte()).put(flags.toByte()).putInt(stream)
            out.write(header.array())
            out.write(payload)
        }

        /** An HPACK literal header field, never indexed and never Huffman coded. */
        private fun literal(out: ByteArrayOutputStream, name: String, value: String) {
            out.write(0x00)
            string(out, name.toByteArray(Charsets.US_ASCII))
            string(out, value.toByteArray(Charsets.US_ASCII))
        }

        /** An HPACK string: its length as a 7-bit-prefixed integer, then its bytes. */
        private fun string(out: ByteArrayOutputStream, bytes: ByteArray) {
            var length = bytes.size
            if (length < 0x7f) {
                out.write(length)
            } else {
                out.write(0x7f)
                length -= 0x7f
                while (length >= 0x80) {
                    out.write((length and 0x7f) or 0x80)
                    length = length shr 7
                }
                out.write(length)
            }
            out.write(bytes, 0, bytes.size)
        }
    }
}
