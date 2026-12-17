package com.xlythe.camera.compose

import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.CompletableDeferred

/**
 * A camera's controls that note every call, so a test sees what reached the camera and in what
 * order, and that answer when the test says: setters at once unless [holding], and a focus once
 * the test answers it.
 */
internal class FakeCameraControl : CameraControl {
    /** Every call, in the order made, such as "zoom 2.0". */
    val calls = mutableListOf<String>()

    /** Whether setters wait for [release] before they return, as a slow camera's do. */
    var holding = false

    /** Setters waiting for [release]. */
    private val held = mutableListOf<CompletableDeferred<Unit>>()

    /** What the next call throws, once, as a camera that refuses it does. */
    var refusal: ControlException? = null

    /**
     * The focus waiting for the camera's answer, which a new one replaces, answering it false as
     * camera-view drops the old point.
     */
    private var focusing: CompletableDeferred<Boolean>? = null

    /** What a focus returns at once where not null, as a camera that only meters returns false. */
    var focusAnswersAtOnce: Boolean? = null

    /** What the camera makes of a zoom ratio, as one that zooms in steps rounds it. */
    var zoomsTo: (Float) -> Float = { it }

    override suspend fun setZoomRatio(ratio: Float): Float {
        set("zoom $ratio")
        return zoomsTo(ratio)
    }

    override suspend fun setExposureCompensation(ev: Float) = set("exposure $ev")

    override suspend fun focusAt(framePoint: Offset): Boolean {
        calls += "focus ${framePoint.x},${framePoint.y}"
        refuse()
        focusAnswersAtOnce?.let { return it }
        focusing?.complete(false)
        val answer = CompletableDeferred<Boolean>()
        focusing = answer
        return answer.await()
    }

    override suspend fun setTorchEnabled(enabled: Boolean) = set("torch $enabled")

    override suspend fun setFocusLocked(locked: Boolean) = set("focus lock $locked")

    override suspend fun setExposureLocked(locked: Boolean) = set("exposure lock $locked")

    override suspend fun setLens(lens: CameraLens?) = set("lens ${lens?.zoomRatio}")

    /**
     * What the camera makes of an ISO and exposure time, as iOS's derives the one left to it
     * from what it metered.
     */
    var exposesAs: (ManualExposure) -> ManualExposure = { it }

    override suspend fun setManualExposure(iso: Float?, exposureTime: Float?): ManualExposure {
        set("manual exposure $iso $exposureTime")
        return exposesAs(ManualExposure(iso, exposureTime))
    }

    override suspend fun setFocusDistance(distance: Float?): Float? {
        set("focus distance $distance")
        return distance
    }

    override suspend fun setColorTemperature(kelvin: Float?): Float? {
        set("white balance $kelvin")
        return kelvin
    }
    override suspend fun setPhotoMode(mode: PhotoMode?) = set("photo mode $mode")

    override suspend fun setMotionPhoto(enabled: Boolean) = set("motion photo $enabled")

    override suspend fun setStabilization(mode: Stabilization?) = set("stabilization $mode")

    override suspend fun setDynamicRange(range: DynamicRange) = set("dynamic range $range")

    override suspend fun setFrameRates(steady: Int?, slowMotion: Int?) =
        set("frame rates $steady $slowMotion")

    /** Lets every held setter return. */
    fun release() {
        held.forEach { it.complete(Unit) }
        held.clear()
    }

    /** Answers the focus waiting, as the camera reporting whether it [locked]. */
    fun answerFocus(locked: Boolean) {
        checkNotNull(focusing) { "No focus is waiting" }.complete(locked)
        focusing = null
    }

    /** Notes [call], and returns, or throws or waits as the test says. */
    private suspend fun set(call: String) {
        calls += call
        refuse()
        if (holding) CompletableDeferred<Unit>().also { held += it }.await()
    }

    /** Throws [refusal], once, where there is one. */
    private fun refuse() {
        val failure = refusal ?: return
        refusal = null
        throw failure
    }
}
