package com.xlythe.camera.compose

import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

/**
 * The portrait contract on the desktop, with ONNX Runtime and OpenCV's model zoo, where the run
 * names the models' folder with `-Pcameraview.models=<folder>`. Without it, the contract holds
 * each detector to saying its models are missing.
 */
class DesktopPortraitContractTest : PortraitContract() {
    override fun blocking(block: suspend CoroutineScope.() -> Unit) = runBlocking(block = block)

    /** Whether the run named the models' folder. */
    private val hasModels = System.getProperty("com.xlythe.camera.models") != null

    override fun decode(jpeg: ByteArray): Picture {
        val image = checkNotNull(ImageIO.read(ByteArrayInputStream(jpeg)))
        val argb = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        return Picture(image.width, image.height, argb)
    }

    override val faceAvailability: Capability<Unit> = expected()

    override val handAvailability: Capability<Unit> = expected()

    override val matteAvailability: Capability<Unit> = expected()

    /** Every detector runs where the models are here, and none does where they aren't. */
    private fun expected(): Capability<Unit> =
        if (hasModels) Capability.Supported(Unit)
        else Capability.Unavailable(UnavailableReason.ModelMissing)
}
