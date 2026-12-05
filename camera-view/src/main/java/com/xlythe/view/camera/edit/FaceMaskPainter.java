package com.xlythe.view.camera.edit;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.Shader;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import com.xlythe.view.camera.FaceTracker;
import com.xlythe.view.camera.gl.FaceMask;
import com.xlythe.view.camera.gl.FaceMeshGeometry;
import com.xlythe.view.camera.gl.FaceTopology;
import com.xlythe.view.camera.gl.TrackedFaces;

import java.io.IOException;

/**
 * Paints a face mask onto the faces in a picture, as the live renderer paints it onto the
 * preview's: the same mesh, laid out by the same geometry, drawn furthest triangle first.
 */
final class FaceMaskPainter {
    /** The longest side of the picture the faces are looked for in. */
    @VisibleForTesting
    static final int MAX_DETECTION_SIDE = 1280;

    private FaceMaskPainter() {}

    /**
     * Finds the faces in an upright picture.
     *
     * @throws IOException when MediaPipe or the mask's model is missing, so the edit fails
     */
    @WorkerThread
    @NonNull
    static TrackedFaces findFaces(@NonNull Context context, @NonNull FaceMask mask,
            @NonNull Bitmap upright) throws IOException {
        if (Build.VERSION.SDK_INT < 21) {
            throw new IOException("Face masks need API 24 and MediaPipe's tasks-vision");
        }
        FaceTracker tracker = FaceTracker.create(context, mask, false /* video */,
                null /* listener */);
        if (tracker == null) {
            throw new IOException("Faces cannot be found without MediaPipe and the model");
        }
        try {
            return tracker.findFaces(upright);
        } finally {
            tracker.close();
        }
    }

    /**
     * Draws part of a picture, upright and no larger than the faces need, for finding them in.
     *
     * @param decoded the decoded part of the stored picture
     * @param decodedToUpright maps the decoded pixels to the upright picture's
     */
    @NonNull
    static Bitmap detectionBitmap(@NonNull Bitmap decoded, @NonNull Matrix decodedToUpright,
            int uprightWidth, int uprightHeight) {
        float scale = Math.min(1f,
                MAX_DETECTION_SIDE / (float) Math.max(uprightWidth, uprightHeight));
        int width = Math.max(1, Math.round(uprightWidth * scale));
        int height = Math.max(1, Math.round(uprightHeight * scale));
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Matrix matrix = new Matrix(decodedToUpright);
        matrix.postScale(width / (float) uprightWidth, height / (float) uprightHeight);
        new Canvas(bitmap).drawBitmap(decoded, matrix, new Paint(Paint.FILTER_BITMAP_FLAG));
        return bitmap;
    }

    /**
     * Paints the mask onto each face, in a canvas whose matrix maps the upright picture's pixels.
     *
     * @param filter the colour filter the picture is drawn with, or null
     */
    static void paint(@NonNull Canvas canvas, @NonNull FaceMask mask,
            @NonNull TrackedFaces faces, int uprightWidth, int uprightHeight,
            @Nullable ColorFilter filter) {
        if (faces.getFaces().isEmpty()) {
            return;
        }
        Bitmap texture = mask.getTexture();
        if (texture.isRecycled()) {
            return;
        }
        int blendMode = mask.getBlendMode();
        FaceTopology topology = faces.getTopology();
        FaceMeshGeometry geometry = new FaceMeshGeometry(topology);
        int vertices = topology.getVertexCount();
        float[] positions = new float[vertices * 2];
        float[] textureCoordinates = new float[vertices * 2];
        // Every face's texture is the size of the mask's own, so they share coordinates.
        for (int v = 0; v < vertices; v++) {
            textureCoordinates[v * 2] = topology.getU(v) * texture.getWidth();
            textureCoordinates[v * 2 + 1] = topology.getV(v) * texture.getHeight();
        }
        for (int f = 0; f < faces.getFaces().size(); f++) {
            geometry.layOut(faces, faces.getFaces().get(f), uprightWidth, uprightHeight);
            if (geometry.getIndexCount() == 0) {
                continue;
            }
            float[] points = geometry.getPoints();
            for (int v = 0; v < vertices; v++) {
                positions[v * 2] = points[v * 2] * uprightWidth;
                positions[v * 2 + 1] = points[v * 2 + 1] * uprightHeight;
            }
            Bitmap own = textureFor(mask, faces.getExpressions().get(f));
            Bitmap shaded = blendMode == FaceMask.BLEND_MULTIPLY ? overWhite(own) : own;
            canvas.drawVertices(Canvas.VertexMode.TRIANGLES, positions.length, positions, 0,
                    textureCoordinates, 0, null, 0, geometry.getIndices(), 0,
                    geometry.getIndexCount(), paint(shaded, blendMode, filter));
            if (shaded != own) {
                shaded.recycle();
            }
            if (own != texture) {
                own.recycle();
            }
        }
    }

    /** Draws a face's texture with the mask's blend mode and the picture's colour filter. */
    @NonNull
    private static Paint paint(@NonNull Bitmap texture, @FaceMask.BlendMode int blendMode,
            @Nullable ColorFilter filter) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        paint.setShader(new BitmapShader(texture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
        paint.setColorFilter(filter);
        if (blendMode == FaceMask.BLEND_MULTIPLY) {
            // Android's MULTIPLY multiplies alpha too, so it is given the texture over white,
            // where a transparent part multiplies the face by one and leaves it.
            paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.MULTIPLY));
        } else if (blendMode == FaceMask.BLEND_SCREEN) {
            paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SCREEN));
        }
        return paint;
    }

    /**
     * The mask's texture for one face: its own, faded into each expression's as far as the face
     * makes it, in order, as the GPU mixes them. The mask's own texture where the face makes
     * none that has a texture; otherwise a new bitmap the caller recycles.
     */
    @VisibleForTesting
    @NonNull
    static Bitmap textureFor(@NonNull FaceMask mask, @NonNull float[] expressions) {
        Bitmap texture = mask.getTexture();
        Bitmap blended = null;
        Rect whole = new Rect(0, 0, texture.getWidth(), texture.getHeight());
        for (int i = 0; i < FaceMask.EXPRESSION_COUNT; i++) {
            Bitmap expression = mask.getExpressionTexture(i);
            float strength = i < expressions.length ? expressions[i] : 0f;
            if (expression == null || expression.isRecycled() || strength <= 0f) {
                continue;
            }
            Bitmap next = Bitmap.createBitmap(texture.getWidth(), texture.getHeight(),
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(next);
            // Premultiplied, so the two faded and added are the mix the shader takes.
            Paint fade = new Paint(Paint.FILTER_BITMAP_FLAG);
            fade.setAlpha(Math.round(255 * (1 - strength)));
            canvas.drawBitmap(blended != null ? blended : texture, null, whole, fade);
            Paint add = new Paint(Paint.FILTER_BITMAP_FLAG);
            add.setAlpha(Math.round(255 * strength));
            add.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
            canvas.drawBitmap(expression, null, whole, add);
            if (blended != null) {
                blended.recycle();
            }
            blended = next;
        }
        return blended != null ? blended : texture;
    }

    /** The texture composited over white, which is what multiplying by it leaves alone. */
    @NonNull
    private static Bitmap overWhite(@NonNull Bitmap texture) {
        Bitmap opaque = Bitmap.createBitmap(texture.getWidth(), texture.getHeight(),
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(opaque);
        canvas.drawColor(Color.WHITE);
        canvas.drawBitmap(texture, 0f, 0f, null);
        return opaque;
    }
}
