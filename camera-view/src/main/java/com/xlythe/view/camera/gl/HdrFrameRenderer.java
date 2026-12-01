package com.xlythe.view.camera.gl;

import androidx.annotation.RestrictTo;

/**
 * A renderer that draws an HLG camera frame as well as an SDR one, so a camera that frames HDR
 * can keep streaming HDR through it.
 *
 * <p>When {@link GlFrame#getColorSpace()} is {@link HdrEglSurface#HLG}, the frame is a
 * {@code GL_TEXTURE_2D} ({@link GlFrame#getTextureTarget()}) holding BT.2020 R'G'B' in HLG, and
 * whatever is drawn is HLG too: it goes into a 10-bit canvas that each output then shows in its
 * own colour space, tone-mapped to SDR where the output is SDR. A colour from SDR, such as a
 * background colour, is moved into HLG first, and arithmetic written for SDR is done in extended
 * sRGB, both with {@link HdrToneMap#EXTENDED_SRGB}. Otherwise the frame is the usual external
 * texture, in SDR.</p>
 *
 * <p>Only the library's own renderers say this. A caller's renderer is handed SDR frames exactly
 * as it always has been, and the camera streams SDR while it draws.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
public interface HdrFrameRenderer extends FrameRenderer {}
