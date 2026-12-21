package com.xlythe.camera.compose.web

import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.FaceEngine
import com.xlythe.camera.compose.FoundFace
import com.xlythe.camera.compose.FoundHand
import com.xlythe.camera.compose.FoundMatte
import com.xlythe.camera.compose.HandEngine
import com.xlythe.camera.compose.MatteEngine
import com.xlythe.camera.compose.PortraitEngine
import com.xlythe.camera.compose.UnavailableReason
import com.xlythe.camera.compose.UprightImage
import com.xlythe.camera.compose.portrait.OnnxFaces
import com.xlythe.camera.compose.portrait.OnnxHands
import com.xlythe.camera.compose.portrait.OnnxMatte
import com.xlythe.camera.compose.portrait.PortraitModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.js.Promise

/**
 * The browser's face, hand and person detectors: the desktop's models from OpenCV's model zoo,
 * run by onnxruntime-web, both of which the page adds, as a desktop app adds ONNX Runtime and the
 * models. The runtime is the one the page puts on `globalThis.ort`, by a script tag or its
 * bundler. The models are the zoo's files, by their names there, wherever
 * `globalThis['com.xlythe.camera.models']` says, the browser's stand-in for the desktop's system
 * property of that name: a folder's URL, or an object that maps each file's name to its URL or
 * its bytes. Without the runtime or a detector's models, that detector is unavailable, and its
 * availability says so.
 */
internal object WebPortrait {
    /** The page's own setting that names the models, as the desktop's system property does. */
    private const val MODELS_KEY = "com.xlythe.camera.models"

    /** YuNet, the face detector. */
    const val FACE_MODEL = "face_detection_yunet_2023mar.onnx"

    /** MediaPipe's palm detector. */
    const val PALM_MODEL = "palm_detection_mediapipe_2023feb.onnx"

    /** MediaPipe's hand landmark model. */
    const val HAND_MODEL = "handpose_estimation_mediapipe_2023feb.onnx"

    /** PP-HumanSeg, the person segmenter. */
    const val MATTE_MODEL = "human_segmentation_pphumanseg_2023mar.onnx"

    /** Each model's bytes, fetched once for the page however many detectors load it. */
    private val fetched = mutableMapOf<String, Promise<JsAny>>()

    /** Whether the runtime and each of [models] are named on the page. */
    fun availability(vararg models: String): Capability<Unit> =
        if (hasRuntime() && models.all { modelSource(MODELS_KEY, it) != null }) Capability.Supported(Unit)
        else Capability.Unavailable(UnavailableReason.ModelMissing)

    /** The face detector, or null where it can't run here. */
    fun faces(): FaceEngine? {
        if (availability(FACE_MODEL) !is Capability.Supported) return null
        return WebFaces(OrtModel(bytes(FACE_MODEL)))
    }

    /** The detector of up to [maxHands] hands, or null where it can't run here. */
    fun hands(maxHands: Int): HandEngine? {
        if (availability(PALM_MODEL, HAND_MODEL) !is Capability.Supported) return null
        return WebHands(OrtModel(bytes(PALM_MODEL)), OrtModel(bytes(HAND_MODEL)), maxHands)
    }

    /** The person segmenter, or null where it can't run here. */
    fun matte(): MatteEngine? {
        if (availability(MATTE_MODEL) !is Capability.Supported) return null
        return WebMatte(OrtModel(bytes(MATTE_MODEL)))
    }

    /** [model]'s bytes, fetched where the page names a URL. */
    private fun bytes(model: String): Promise<JsAny> =
        fetched.getOrPut(model) { bytesOf(checkNotNull(modelSource(MODELS_KEY, model))) }
}

/**
 * Reads frames behind the camera, as a detector must where the page's one thread can't wait for
 * its runtime: each read hands the frame over where the runtime is free, and returns what the
 * last frame it finished found, in [foundIn].
 */
private abstract class ReadBehind<R>(
    /** What's found before the first frame is done. */
    private var found: R,
    /** The models, which closing lets go. */
    private val models: List<PortraitModel>,
) : PortraitEngine {
    /** The frame being read. */
    private var reading = UprightImage()

    /** The frame [found] was found in, once one is done. */
    private var done: UprightImage? = null

    /** Whether a frame is being read. */
    private var busy = false

    /** Whether this was closed. */
    private var closed = false

    /** What the last read failed with, which the next read throws. */
    private var failure: Throwable? = null

    /** Runs the reads, on the page's event loop. */
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    override val foundIn: UprightImage
        get() = done ?: UprightImage.UNREAD

    /** What [image] holds, found by the runtime, which answers later. */
    protected abstract suspend fun findIn(image: UprightImage): R

    /** Hands [image] over where nothing's being read, and returns what was last found. */
    protected fun readBehind(image: UprightImage): R {
        failure?.let {
            failure = null
            throw IllegalStateException("The detector failed to read a frame", it)
        }
        if (!busy && !closed) {
            busy = true
            reading.copyFrom(image)
            scope.launch {
                try {
                    val result = findIn(reading)
                    if (!closed) {
                        val read = reading
                        reading = done ?: UprightImage()
                        done = read
                        found = result
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    failure = e
                } finally {
                    busy = false
                }
            }
        }
        return found
    }

    override fun cancel() {
        models.forEach { it.cancel() }
    }

    override fun close() {
        closed = true
        scope.cancel()
        models.forEach { it.close() }
    }
}

/** YuNet through the page's runtime. */
private class WebFaces(model: PortraitModel) :
    ReadBehind<List<FoundFace>>(emptyList(), listOf(model)), FaceEngine {
    /** The shared engine, whose model answers later. */
    private val faces = OnnxFaces(model)

    override fun detect(image: UprightImage): List<FoundFace> = readBehind(image)

    override suspend fun find(image: UprightImage): List<FoundFace> = faces.find(image)

    override suspend fun findIn(image: UprightImage): List<FoundFace> = faces.find(image)
}

/** MediaPipe's hand models through the page's runtime. */
private class WebHands(palms: PortraitModel, joints: PortraitModel, maxHands: Int) :
    ReadBehind<List<FoundHand>>(emptyList(), listOf(palms, joints)), HandEngine {
    /** The shared engine, whose models answer later. */
    private val hands = OnnxHands(palms, joints, maxHands)

    override fun detect(image: UprightImage): List<FoundHand> = readBehind(image)

    override suspend fun find(image: UprightImage): List<FoundHand> = hands.find(image)

    override suspend fun findIn(image: UprightImage): List<FoundHand> = hands.find(image)
}

/** PP-HumanSeg through the page's runtime. */
private class WebMatte(model: PortraitModel) :
    ReadBehind<FoundMatte>(FoundMatte(0, 0, FloatArray(0)), listOf(model)), MatteEngine {
    /** The shared engine, whose model answers later. */
    private val matte = OnnxMatte(model)

    override fun segment(image: UprightImage): FoundMatte = readBehind(image)

    override suspend fun find(image: UprightImage): FoundMatte = matte.find(image)

    override suspend fun findIn(image: UprightImage): FoundMatte = matte.find(image)
}

/** Whether the page has put onnxruntime-web on `globalThis.ort`. */
private fun hasRuntime(): Boolean = js("""
    typeof globalThis.ort === 'object' && globalThis.ort !== null &&
        !!globalThis.ort.InferenceSession && typeof globalThis.ort.InferenceSession.create === 'function' &&
        typeof globalThis.ort.Tensor === 'function'
""")

/**
 * Where the page's setting [key] says the model [name] is: a URL, or its bytes as a Uint8Array;
 * or null where it names none.
 */
private fun modelSource(key: String, name: String): JsAny? = js("""
    (function () {
        var models = globalThis[key];
        if (typeof models === 'string') return models + (models.charAt(models.length - 1) === '/' ? '' : '/') + name;
        if (!models || typeof models !== 'object') return null;
        var model = models[name];
        if (typeof model === 'string') return model;
        if (model instanceof ArrayBuffer) return new Uint8Array(model);
        if (ArrayBuffer.isView(model)) return new Uint8Array(model.buffer, model.byteOffset, model.byteLength);
        return null;
    })()
""")

/** The bytes [source] names: fetched from its URL, or the bytes themselves. */
private fun bytesOf(source: JsAny): Promise<JsAny> = js("""
    typeof source !== 'string' ? Promise.resolve(source) : fetch(source).then(function (response) {
        if (!response.ok) throw new Error('No model at ' + source + ': ' + response.status);
        return response.arrayBuffer();
    }).then(function (buffer) { return new Uint8Array(buffer); })
""")
