package com.xlythe.view.camera.gl;

import android.opengl.GLES20;

import androidx.annotation.NonNull;

import java.nio.ByteBuffer;

/** Transfers a tightly packed, single-channel mask into the currently bound texture. */
final class MaskTexture {
    private MaskTexture() {}

    static void upload(@NonNull SegmentationMask mask) {
        byte[] alpha = mask.toAlpha();
        ByteBuffer buffer = ByteBuffer.allocateDirect(alpha.length);
        buffer.put(alpha).position(0);
        // GL_ALPHA is one byte per pixel. A four-byte row stride would shear odd-width
        // masks and could read beyond the buffer on the last row.
        int[] previous = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_UNPACK_ALIGNMENT, previous, 0);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        try {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_ALPHA, mask.getWidth(),
                    mask.getHeight(), 0, GLES20.GL_ALPHA, GLES20.GL_UNSIGNED_BYTE, buffer);
        } finally {
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, previous[0]);
        }
    }
}
