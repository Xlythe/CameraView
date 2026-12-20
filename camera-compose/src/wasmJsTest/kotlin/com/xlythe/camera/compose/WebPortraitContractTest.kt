package com.xlythe.camera.compose

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds

/**
 * The portrait contract in the browser, with onnxruntime-web and OpenCV's model zoo on the page,
 * where the run names the models' folder with `-Pcameraview.models=<folder>`. Without it, the
 * contract holds each detector to saying its models are missing.
 */
class WebPortraitContractTest : PortraitContract() {
    override fun blocking(block: suspend CoroutineScope.() -> Unit): TestResult =
        runTest(timeout = 300.seconds) { block() }

    /** Whether the page has the runtime and names the models. */
    private val hasModels = pageHasModels()

    override fun decode(jpeg: ByteArray): Picture {
        val image = WebPictures.decodePicture(jpeg, MimeType.JPEG)
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        return Picture(image.width, image.height, pixels)
    }

    override val faceAvailability: Capability<Unit> = expected()

    override val handAvailability: Capability<Unit> = expected()

    override val matteAvailability: Capability<Unit> = expected()

    /** Every detector runs where the models are on the page, and none does where they aren't. */
    private fun expected(): Capability<Unit> =
        if (hasModels) Capability.Supported(Unit)
        else Capability.Unavailable(UnavailableReason.ModelMissing)
}

/** Whether the page has onnxruntime-web and names the models' folder, as karma.config.d sets it up. */
private fun pageHasModels(): Boolean =
    js("typeof globalThis.ort === 'object' && typeof globalThis['com.xlythe.camera.models'] === 'string'")
