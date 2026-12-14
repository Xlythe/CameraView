package com.xlythe.camera.compose

import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.View
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowView

/**
 * Gives a [TextureView] the surface a device gives it while it's on screen, and takes it away as
 * it leaves, as a device does.
 *
 * A TextureView makes its SurfaceTexture only once it has a hardware layer, which never happens
 * off a device, so a camera preview waits for a surface forever. This one has a surface from the
 * moment the view is attached to a window until it's detached, and tells the view's listener of
 * each, on the next main-looper pass for the first, as a device tells it after drawing, and at
 * once for the second.
 */
@Implements(TextureView::class)
class ShadowSurfaceTextureView : ShadowView() {
    /** The view this stands in for. */
    @RealObject
    private lateinit var realView: TextureView

    /** The surface, while the view has one. */
    private var texture: SurfaceTexture? = null

    /** The view's listener. */
    private var listener: TextureView.SurfaceTextureListener? = null

    /** Whether this follows the view's attachment yet. */
    private var following = false

    @Implementation
    protected fun isAvailable(): Boolean = texture != null

    @Implementation
    protected fun getSurfaceTexture(): SurfaceTexture? = texture

    @Implementation
    protected fun setSurfaceTextureListener(listener: TextureView.SurfaceTextureListener?) {
        this.listener = listener
        if (!following) {
            following = true
            realView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = makeAvailable()

                override fun onViewDetachedFromWindow(view: View) = destroy()
            })
        }
        if (realView.isAttachedToWindow) makeAvailable()
    }

    /** Gives the view a surface on the next pass, if it's still on screen then. */
    private fun makeAvailable() {
        realView.post {
            if (realView.isAttachedToWindow && texture == null) {
                val surface = SurfaceTexture(0)
                texture = surface
                listener?.onSurfaceTextureAvailable(
                    surface, realView.width.coerceAtLeast(1), realView.height.coerceAtLeast(1))
            }
        }
    }

    /** Takes the surface away, releasing it unless the listener keeps it. */
    private fun destroy() {
        val surface = texture ?: return
        texture = null
        if (listener?.onSurfaceTextureDestroyed(surface) != false) surface.release()
    }
}
