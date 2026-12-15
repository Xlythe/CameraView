package com.xlythe.camera.compose.desktop

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * One model in ONNX Runtime, the only class here that names the runtime's: it's loaded once
 * [OnnxPortrait] knows the runtime is in the app. A model takes one float input and gives float
 * outputs, as every portrait model does. It runs one input at a time.
 */
internal class OnnxModel private constructor(
    /** The runtime's session of the model. */
    private val session: OrtSession,
) : AutoCloseable {
    /** The options each run takes, through which [cancel] ends one early. */
    private val runOptions = OrtSession.RunOptions()

    /** Whether [cancel] was called. */
    @Volatile
    private var cancelled = false

    /**
     * Runs the model on [input], shaped as [shape], fed to the model's input [name]: its outputs,
     * by name, or null where [cancel] ended the run.
     */
    fun run(name: String, input: FloatArray, shape: LongArray): Map<String, FloatArray>? {
        try {
            OnnxTensor.createTensor(ENVIRONMENT, FloatBuffer.wrap(input), shape).use { tensor ->
                session.run(mapOf(name to tensor), runOptions).use { result ->
                    return result.associate { (output, value) ->
                        val buffer = (value as OnnxTensor).floatBuffer
                        output to FloatArray(buffer.remaining()).also { buffer.get(it) }
                    }
                }
            }
        } catch (e: OrtException) {
            if (cancelled) return null
            throw e
        }
    }

    /** Ends a run under way on another thread, and every later one, early. */
    fun cancel() {
        cancelled = true
        runOptions.setTerminate(true)
    }

    override fun close() {
        session.close()
        runOptions.close()
    }

    companion object {
        /** The runtime, which every model shares. */
        private val ENVIRONMENT: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }

        /** The model whose ONNX file is [bytes]. */
        fun open(bytes: ByteArray): OnnxModel =
            OnnxModel(ENVIRONMENT.createSession(bytes, OrtSession.SessionOptions()))
    }
}
