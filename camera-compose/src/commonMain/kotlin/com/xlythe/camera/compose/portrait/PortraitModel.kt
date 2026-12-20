package com.xlythe.camera.compose.portrait

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * One of OpenCV's model zoo models in a platform's ONNX Runtime: ONNX Runtime's Java binding on
 * the desktop, onnxruntime-web in a browser. A model takes one float input and gives float
 * outputs, as every portrait model does. It runs one input at a time.
 */
internal interface PortraitModel : AutoCloseable {
    /**
     * Runs the model on [input], shaped as [shape], fed to the model's input [name]: its outputs,
     * by name, or null where [cancel] ended the run. The desktop's runtime answers before it
     * returns; a browser's answers later.
     */
    suspend fun run(name: String, input: FloatArray, shape: LongArray): Map<String, FloatArray>?

    /** Ends a run under way, and every later one, early. */
    fun cancel()
}

/**
 * [block]'s result, where it never suspends, as a model whose runtime answers at once never
 * makes it: the desktop's engines read a frame on the analyzer's thread this way.
 */
internal fun <T> runNow(block: suspend () -> T): T {
    var result: Result<T>? = null
    block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
    return checkNotNull(result) { "A model suspended where its runtime answers at once" }.getOrThrow()
}
