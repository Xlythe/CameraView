package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.portrait.PortraitModel
import kotlinx.coroutines.await
import kotlin.js.Promise
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator

/**
 * One model in the onnxruntime-web the page put on `globalThis.ort`, the only class that names
 * the runtime's API. The session loads as it's made; each run answers later, as every one of the
 * runtime's does.
 */
@OptIn(UnsafeWasmMemoryApi::class)
internal class OrtModel(
    /** The model's bytes, or a promise of them. */
    bytes: Promise<JsAny>,
) : PortraitModel {
    /** The runtime's session, once loaded. */
    private val session: Promise<JsAny> = sessionOf(bytes)

    /** Whether [cancel] was called. */
    private var cancelled = false

    /** Whether a run is under way, which [close] waits for before it lets the session go. */
    private var running = false

    /** Whether [close] was called. */
    private var closed = false

    override suspend fun run(name: String, input: FloatArray, shape: LongArray): Map<String, FloatArray>? {
        if (cancelled || closed) return null
        running = true
        val results = try {
            val loaded = valueOf(settled(session).await<JsAny>())
            if (cancelled || closed) return null
            valueOf(settled(runSession(loaded, name, floatsOf(input), shape.joinToString(","))).await<JsAny>())
        } finally {
            running = false
            if (closed) release(session)
        }
        if (cancelled || closed) return null
        val names = outputNames(results)
        return (0 until names.length).associate { index ->
            val output = names[index].toString()
            output to floatsIn(outputData(results, output))
        }
    }

    override fun cancel() {
        cancelled = true
    }

    override fun close() {
        if (closed) return
        closed = true
        if (!running) release(session)
    }

    /** [floats] as a Float32Array, copied through the module's memory in one call. */
    private fun floatsOf(floats: FloatArray): JsAny = withScopedMemoryAllocator { allocator ->
        val address = aligned(allocator.allocate(floats.size * 4 + 4).address.toInt())
        val pointer = Pointer(address.toUInt())
        for (i in floats.indices) (pointer + i * 4).storeInt(floats[i].toRawBits())
        copyFloatsOut(address, floats.size)
    }

    /** [floats], a Float32Array, as a Kotlin array, copied through the module's memory in one call. */
    private fun floatsIn(floats: JsAny): FloatArray {
        val count = floatsLength(floats)
        val out = FloatArray(count)
        if (count == 0) return out
        withScopedMemoryAllocator { allocator ->
            val address = aligned(allocator.allocate(count * 4 + 4).address.toInt())
            copyFloatsIn(floats, address)
            val pointer = Pointer(address.toUInt())
            for (i in 0 until count) out[i] = Float.fromBits((pointer + i * 4).loadInt())
        }
        return out
    }

    private companion object {
        /** What [outcome] holds, or the runtime's failure, with its message, where it failed. */
        fun valueOf(outcome: JsAny): JsAny {
            failureOf(outcome)?.let { throw IllegalStateException("onnxruntime-web: $it") }
            return checkNotNull(resultOf(outcome))
        }

        /** [address] moved up to a float's alignment, as a Float32Array over memory needs. */
        fun aligned(address: Int): Int = (address + 3) and 3.inv()
    }
}

/**
 * The runtime's session of the model whose bytes [bytes] promises: on the GPU through WebGPU
 * where the browser has an adapter, and else on the CPU through WebAssembly, in the runtime's own
 * worker where the page hasn't said whether to use it, so a frame's run never stalls the page.
 */
private fun sessionOf(bytes: Promise<JsAny>): Promise<JsAny> = js("""
    bytes.then(function (model) {
        var gpu = typeof navigator !== 'undefined' && navigator.gpu
            ? navigator.gpu.requestAdapter().catch(function () { return null; }) : Promise.resolve(null);
        return gpu.then(function (adapter) {
            var wasm = globalThis.ort.env.wasm;
            if (!adapter && wasm.proxy === undefined) wasm.proxy = true;
            // A copy, as the worker takes the bytes it's handed, and the page keeps them for the
            // next detector.
            return globalThis.ort.InferenceSession.create(model.slice(),
                { executionProviders: adapter ? ['webgpu', 'wasm'] : ['wasm'], graphOptimizationLevel: 'all' });
        });
    })
""")

/** Runs [session] on [input], shaped as [shape], numbers between commas, fed to its input [name]. */
private fun runSession(session: JsAny, name: String, input: JsAny, shape: String): Promise<JsAny> = js("""
    (function () {
        var feeds = {};
        feeds[name] = new globalThis.ort.Tensor('float32', input, shape.split(',').map(Number));
        return session.run(feeds);
    })()
""")

/**
 * [promise], settled either way: what it resolves to, or the message it's rejected with, which
 * a rejection that reaches Kotlin would lose.
 */
private fun settled(promise: Promise<JsAny>): Promise<JsAny> = js("""
    promise.then(function (value) { return { value: value }; },
        function (e) { return { failure: String((e && e.message) || e) }; })
""")

/** The message an outcome of [settled] failed with, or null where it resolved. */
private fun failureOf(outcome: JsAny): String? = js("outcome.failure === undefined ? null : outcome.failure")

/** What an outcome of [settled] resolved to. */
private fun resultOf(outcome: JsAny): JsAny? = js("outcome.value")

/** Lets [session]'s model go, once it's loaded; one that failed to load has nothing to let go. */
private fun release(session: Promise<JsAny>): Unit =
    js("session.then(function (s) { return s.release(); }).catch(function () {})")

/** The names of a run's [results]. */
private fun outputNames(results: JsAny): JsArray<JsString> = js("Object.keys(results)")

/** The output [name] of a run's [results], as a Float32Array. */
private fun outputData(results: JsAny, name: String): JsAny = js("results[name].data")

/** How many floats a Float32Array holds. */
private fun floatsLength(floats: JsAny): Int = js("floats.length")

/** Copies [floats], a Float32Array, into the module's memory at [address]. */
private fun copyFloatsIn(floats: JsAny, address: Int): Unit =
    js("new Float32Array(wasmExports.memory.buffer, address, floats.length).set(floats)")

/** A Float32Array of its own, copied from [count] floats of the module's memory at [address]. */
private fun copyFloatsOut(address: Int, count: Int): JsAny =
    js("new Float32Array(wasmExports.memory.buffer, address, count).slice()")
