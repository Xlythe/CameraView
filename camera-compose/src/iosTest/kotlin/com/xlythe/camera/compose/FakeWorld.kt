package com.xlythe.camera.compose

/** ARKit's world tracking as a test wants it, since the simulator has none. */
internal class FakeWorld(
    /** Whether the device follows the world. */
    override var isSupported: Boolean = true,
    /** Whether it measures depth. */
    override var isDepthSupported: Boolean = false,
) : WorldTracking {
    /** Every session started, in order. */
    val sessions = mutableListOf<FakeWorldSession>()

    /** Whether the next start fails, as ARKit's would on a camera it can't take. */
    var refuseNext = false

    override fun start(depth: Boolean, aspectRatio: Float, listener: WorldListener): WorldSession? {
        if (refuseNext) {
            refuseNext = false
            return null
        }
        return FakeWorldSession(depth, aspectRatio, listener).also { sessions += it }
    }
}

/** One session of [FakeWorld], which reports what the test hands it. */
internal class FakeWorldSession(
    /** Whether it was asked to measure depth. */
    val depth: Boolean,
    /** The shape of video it was asked for. */
    val aspectRatio: Float,
    /** Who hears of its frames, as ARKit's delegate would. */
    val listener: WorldListener,
) : WorldSession {
    /** Whether it has been stopped. */
    var stopped = false
        private set

    /** The anchors it keeps, by name. */
    val anchors = mutableMapOf<String, FloatArray>()

    /** What every raycast finds. */
    var hit: WorldHit? = null

    /** Every point raycast, in order. */
    val raycasts = mutableListOf<Pair<Float, Float>>()

    override fun raycast(x: Float, y: Float): WorldHit? {
        raycasts += x to y
        return hit
    }

    override fun addAnchor(transform: FloatArray): String =
        "anchor-${anchors.size + 1}".also { anchors[it] = transform }

    override fun removeAnchor(id: String) {
        anchors.remove(id)
    }

    override fun stop() {
        stopped = true
    }
}
