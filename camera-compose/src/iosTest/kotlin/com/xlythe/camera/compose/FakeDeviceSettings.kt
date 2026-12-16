package com.xlythe.camera.compose

/** A camera's settings in memory, recording what each call asked for. */
internal class FakeDeviceSettings(
    override val zoomFactors: ClosedFloatingPointRange<Double> = 1.0..10.0,
    override val mainLensFactor: Double = 1.0,
    override val exposureBiases: ClosedFloatingPointRange<Float> = -8f..8f,
    override val focusPointSupported: Boolean = true,
    override val exposurePointSupported: Boolean = true,
    override val focusLockSupported: Boolean = true,
    override val exposureLockSupported: Boolean = true,
    override val hasTorch: Boolean = true,
    override val isos: ClosedFloatingPointRange<Float>? = 32f..3200f,
    override val exposureDurations: ClosedFloatingPointRange<Double>? = 0.0001..0.5,
    override val lensPositionSupported: Boolean = true,
    override val whiteBalanceGainsSupported: Boolean = true,
) : DeviceSettings {
    override var currentIso: Float = 100f

    override var currentExposureDuration: Double = 0.01

    /** What was asked, in order. */
    val calls = mutableListOf<String>()

    /** What the camera makes of a zoom factor. */
    var zoomsTo: (Double) -> Double = { it }

    override fun setZoomFactor(factor: Double): Double {
        calls += "zoom $factor"
        return zoomsTo(factor)
    }

    override suspend fun setExposureBias(ev: Float) {
        calls += "bias $ev"
    }

    override suspend fun focusAt(
        x: Double,
        y: Double,
        focus: Boolean,
        meter: Boolean,
        holdFocus: Boolean,
        holdExposure: Boolean,
    ): Boolean {
        calls += listOfNotNull(
            "focus $x,$y", "focus".takeIf { focus }, "meter".takeIf { meter },
            "holdFocus".takeIf { holdFocus }, "holdExposure".takeIf { holdExposure },
        ).joinToString(" ")
        return true
    }

    override fun setTorch(on: Boolean) {
        calls += "torch $on"
    }

    override fun setFocusLocked(locked: Boolean) {
        calls += "focusLock $locked"
    }

    override fun setExposureLocked(locked: Boolean) {
        calls += "exposureLock $locked"
    }

    override fun setCustomExposure(iso: Float, seconds: Double) {
        calls += "exposure iso $iso for $seconds"
        currentIso = iso
        currentExposureDuration = seconds
    }

    override fun setAutoExposure() {
        calls += "exposure auto"
    }

    override fun setLensPosition(position: Float?) {
        calls += "lens $position"
    }

    override fun setWhiteBalanceTemperature(kelvin: Float?) {
        calls += "white $kelvin"
    }

    override fun resetManualSettings() {
        calls += "reset manual"
    }
}
