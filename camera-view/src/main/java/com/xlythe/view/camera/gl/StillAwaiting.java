package com.xlythe.view.camera.gl;

import androidx.annotation.RestrictTo;

/**
 * A renderer whose stills wait on a model's answer for their own moment, as a
 * {@link BackgroundReplacer} waits for its mask, for a renderer that draws with one inside it:
 * the render thread holds a still back while this says so, within the bound it holds any.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
public interface StillAwaiting {
    /** Whether a still taken at {@code timestampNanos} still waits on the model. */
    boolean awaitsAnalysisFor(long timestampNanos);
}
