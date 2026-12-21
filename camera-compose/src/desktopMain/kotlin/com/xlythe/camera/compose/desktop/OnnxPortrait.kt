package com.xlythe.camera.compose.desktop

import com.xlythe.camera.compose.Capability
import com.xlythe.camera.compose.UnavailableReason
import com.xlythe.camera.compose.portrait.OnnxFaces
import com.xlythe.camera.compose.portrait.OnnxHands
import com.xlythe.camera.compose.portrait.OnnxMatte
import java.io.File

/**
 * The desktop's face, hand and person detectors: models from OpenCV's model zoo, run by ONNX
 * Runtime, both of which an app adds. The runtime is `com.microsoft.onnxruntime:onnxruntime`,
 * whose one jar carries its natives for macOS on Apple silicon, Windows on x64 and Linux on x64
 * and arm64; a runtime built for another machine works too. The models are the zoo's files, by
 * their names there, in the folder the system property [MODELS_PROPERTY] names, or else on the
 * classpath under [MODELS_RESOURCES]. Without the runtime or a detector's models, that detector
 * is unavailable, and its availability says so.
 *
 * Nothing here names the runtime's classes, which the app may leave out: [OnnxModel] does, and
 * is only loaded once the runtime is known to be there.
 */
internal object OnnxPortrait {
    /** A class of the runtime's, which is only there where the app added it. */
    private const val RUNTIME_CLASS = "ai.onnxruntime.OrtEnvironment"

    /** A folder of the models named for a test machine or an app's own install. */
    const val MODELS_PROPERTY = "com.xlythe.camera.models"

    /** Where on the classpath an app that bundles the models puts them. */
    const val MODELS_RESOURCES = "/com/xlythe/camera/compose/models/"

    /** YuNet, the face detector, MIT licensed. */
    const val FACE_MODEL = "face_detection_yunet_2023mar.onnx"

    /** MediaPipe's palm detector, Apache 2.0 licensed. */
    const val PALM_MODEL = "palm_detection_mediapipe_2023feb.onnx"

    /** MediaPipe's hand landmark model, Apache 2.0 licensed. */
    const val HAND_MODEL = "handpose_estimation_mediapipe_2023feb.onnx"

    /** PP-HumanSeg, the person segmenter, Apache 2.0 licensed. */
    const val MATTE_MODEL = "human_segmentation_pphumanseg_2023mar.onnx"

    /**
     * Whether the runtime is in the app, with natives that load on this machine. A jar without
     * a build for this OS and architecture is a runtime missing here, as no jar is: another
     * build of the runtime would run.
     */
    private val runtime: Capability<Unit> by lazy {
        val loader = OnnxPortrait::class.java.classLoader
        try {
            Class.forName(RUNTIME_CLASS, false, loader)
        } catch (_: Throwable) {
            return@lazy Capability.Unavailable(UnavailableReason.ModelMissing)
        }
        try {
            // Initializing the class loads its natives, which fails where there are none for
            // this machine.
            Class.forName(RUNTIME_CLASS, true, loader)
            Capability.Supported(Unit)
        } catch (_: Throwable) {
            Capability.Unavailable(UnavailableReason.ModelMissing)
        }
    }

    /** Whether the runtime and each of [models] are here. */
    fun availability(vararg models: String): Capability<Unit> {
        val runtime = runtime
        if (runtime !is Capability.Supported) return runtime
        return if (models.all { has(it) }) runtime
        else Capability.Unavailable(UnavailableReason.ModelMissing)
    }

    /** The face detector, or null where it can't run here. */
    fun faces(): OnnxFaces? {
        if (availability(FACE_MODEL) !is Capability.Supported) return null
        return OnnxFaces(OnnxModel.open(read(FACE_MODEL) ?: return null))
    }

    /** The detector of up to [maxHands] hands, or null where it can't run here. */
    fun hands(maxHands: Int): OnnxHands? {
        if (availability(PALM_MODEL, HAND_MODEL) !is Capability.Supported) return null
        val palm = read(PALM_MODEL) ?: return null
        val hand = read(HAND_MODEL) ?: return null
        return OnnxHands(OnnxModel.open(palm), OnnxModel.open(hand), maxHands)
    }

    /** The person segmenter, or null where it can't run here. */
    fun matte(): OnnxMatte? {
        if (availability(MATTE_MODEL) !is Capability.Supported) return null
        return OnnxMatte(OnnxModel.open(read(MATTE_MODEL) ?: return null))
    }

    /** Whether [model] is in the models folder or on the classpath. */
    private fun has(model: String): Boolean =
        file(model) != null ||
            OnnxPortrait::class.java.getResource(MODELS_RESOURCES + model) != null

    /** [model]'s bytes, or null where it isn't here. */
    private fun read(model: String): ByteArray? {
        file(model)?.let { return it.readBytes() }
        return OnnxPortrait::class.java.getResourceAsStream(MODELS_RESOURCES + model)
            ?.use { it.readBytes() }
    }

    /** [model] in the folder [MODELS_PROPERTY] names, where it's there. */
    private fun file(model: String): File? =
        System.getProperty(MODELS_PROPERTY)?.let { File(it, model) }?.takeIf { it.isFile }
}
