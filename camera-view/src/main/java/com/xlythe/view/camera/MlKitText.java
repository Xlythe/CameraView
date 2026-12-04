package com.xlythe.view.camera;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizerOptionsInterface;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.xlythe.view.camera.text.RecognizedText;
import com.xlythe.view.camera.text.TextRecognizer;

import java.util.ArrayList;
import java.util.List;

/**
 * ML Kit's text recognition, turned into the library's own types. Every ML Kit type stays in
 * here and in the analyzers that call it, so nothing outside the library ever names one. It sits
 * in their package so that what names ML Kit's types is package-private; only
 * {@link #recognize}, which names none, is public, for {@link TextRecognizer}.
 *
 * <p>Each script's model is its own optional dependency. Only the ones an app includes can be
 * loaded, which {@link TextRecognizer#isAvailable} checks by name first.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(21)
public final class MlKitText {
    /** The tag this logs under. */
    private static final String TAG = "TextRecognizer";

    private MlKitText() {}

    /** Reads a picture for {@link TextRecognizer#recognize}, answering on the main thread. */
    public static void recognize(@NonNull Bitmap picture, @TextRecognizer.Script int script,
            @NonNull TextRecognizer.Callback callback, @NonNull Handler main) {
        com.google.mlkit.vision.text.TextRecognizer client;
        try {
            client = client(script);
        } catch (RuntimeException | LinkageError error) {
            // Building the client is what reaches for the model, and it throws rather than
            // answering when ML Kit was never initialised.
            Log.w(TAG, "Text recognition is unavailable on this device", error);
            main.post(callback::onFailure);
            return;
        }
        try {
            client.process(InputImage.fromBitmap(picture, 0))
                    .addOnSuccessListener(main::post,
                            text -> callback.onTextRecognized(map(text, new Matrix())))
                    .addOnFailureListener(main::post, error -> {
                        Log.w(TAG, "Text recognition failed", error);
                        callback.onFailure();
                    })
                    .addOnCompleteListener(main::post, ignored -> client.close());
        } catch (RuntimeException error) {
            Log.w(TAG, "Text recognition could not start", error);
            client.close();
            main.post(callback::onFailure);
        }
    }

    /**
     * A client for one script's model. Building it is what reaches for the model, so it throws
     * where ML Kit was never initialised or the model is missing.
     */
    @NonNull
    static com.google.mlkit.vision.text.TextRecognizer client(
            @TextRecognizer.Script int script) {
        return TextRecognition.getClient(options(script));
    }

    @NonNull
    private static TextRecognizerOptionsInterface options(@TextRecognizer.Script int script) {
        switch (script) {
            case TextRecognizer.SCRIPT_CHINESE:
                return new ChineseTextRecognizerOptions.Builder().build();
            case TextRecognizer.SCRIPT_DEVANAGARI:
                return new DevanagariTextRecognizerOptions.Builder().build();
            case TextRecognizer.SCRIPT_JAPANESE:
                return new JapaneseTextRecognizerOptions.Builder().build();
            case TextRecognizer.SCRIPT_KOREAN:
                return new KoreanTextRecognizerOptions.Builder().build();
            case TextRecognizer.SCRIPT_LATIN:
            default:
                return TextRecognizerOptions.DEFAULT_OPTIONS;
        }
    }

    /**
     * ML Kit's result for a picture read the right way up, with every corner mapped through a
     * matrix: from the picture's pixels to where it is to be drawn.
     */
    @AnyThread
    @NonNull
    static RecognizedText map(@NonNull Text text, @NonNull Matrix toTarget) {
        return map(text, new Frame(0, 0, 0), toTarget);
    }

    /**
     * ML Kit's result for a camera frame read with a rotation, with every corner mapped through
     * a matrix: from the upright frame to where it is to be drawn.
     *
     * @param rotationDegrees the clockwise turn the model was told stands the frame upright
     * @param rawWidth the frame's width as the camera wrote it
     * @param rawHeight the frame's height as the camera wrote it
     */
    @AnyThread
    @NonNull
    static RecognizedText map(@NonNull Text text, int rotationDegrees, int rawWidth,
            int rawHeight, @NonNull Matrix toTarget) {
        return map(text, new Frame(rotationDegrees, rawWidth, rawHeight), toTarget);
    }

    @NonNull
    private static RecognizedText map(@NonNull Text text, @NonNull Frame frame,
            @NonNull Matrix toTarget) {
        List<RecognizedText.Block> blocks = new ArrayList<>();
        for (Text.TextBlock block : text.getTextBlocks()) {
            List<RecognizedText.Line> lines = new ArrayList<>();
            float confidence = 0;
            for (Text.Line line : block.getLines()) {
                lines.add(line(line, frame, toTarget));
                confidence += line.getConfidence();
            }
            // A block gives no angle of its own; its lines run the way it does.
            float angle = block.getLines().isEmpty() ? Float.NaN
                    : block.getLines().get(0).getAngle();
            blocks.add(new RecognizedText.Block(block.getText(),
                    corners(block.getCornerPoints(), block.getBoundingBox(), angle, frame,
                            toTarget),
                    lines.isEmpty() ? 0 : confidence / lines.size(),
                    language(block.getRecognizedLanguage()), lines));
        }
        return new RecognizedText(blocks);
    }

    /** The frame a result was read from: how it was turned upright, and its size before. */
    @VisibleForTesting
    static final class Frame {
        /** The clockwise turn that stands the frame upright: 0, 90, 180 or 270. */
        final int rotation;
        /** The frame's width as written, before the turn. */
        final int rawWidth;
        /** The frame's height as written, before the turn. */
        final int rawHeight;

        Frame(int rotation, int rawWidth, int rawHeight) {
            this.rotation = TransformMath.within360(rotation);
            this.rawWidth = rawWidth;
            this.rawHeight = rawHeight;
        }

        /** Turns points in the frame as written into the upright frame, in place. */
        void rawToUpright(@NonNull float[] points) {
            for (int i = 0; i < points.length; i += 2) {
                float x = points[i];
                float y = points[i + 1];
                switch (rotation) {
                    case 90:
                        points[i] = rawHeight - y;
                        points[i + 1] = x;
                        break;
                    case 180:
                        points[i] = rawWidth - x;
                        points[i + 1] = rawHeight - y;
                        break;
                    case 270:
                        points[i] = y;
                        points[i + 1] = rawWidth - x;
                        break;
                    default:
                        break;
                }
            }
        }
    }

    @NonNull
    private static RecognizedText.Line line(@NonNull Text.Line line, @NonNull Frame frame,
            @NonNull Matrix toTarget) {
        String text = line.getText();
        List<RecognizedText.Word> words = new ArrayList<>();
        int cursor = 0;
        for (Text.Element element : line.getElements()) {
            String word = element.getText();
            int start = text.indexOf(word, cursor);
            int end = start < 0 ? -1 : start + word.length();
            if (start >= 0) {
                cursor = end;
            }
            words.add(new RecognizedText.Word(word,
                    corners(element.getCornerPoints(), element.getBoundingBox(),
                            element.getAngle(), frame, toTarget),
                    element.getConfidence(), language(element.getRecognizedLanguage()),
                    start, end));
        }
        return new RecognizedText.Line(text,
                corners(line.getCornerPoints(), line.getBoundingBox(), line.getAngle(), frame,
                        toTarget),
                line.getConfidence(), language(line.getRecognizedLanguage()), words);
    }

    /**
     * Four corners as eight numbers, upright and mapped: the model's own corners where it gives
     * four, which follow a slant, and the bounding box's otherwise.
     *
     * <p>For a frame read with a rotation, ML Kit gives the box in the upright frame but the
     * corners in the frame as the camera wrote it. Corners that don't sit on the box are turned
     * upright, and where they still don't, the box stands in for them. Which corner ML Kit puts
     * first there flips as the text crosses a quarter turn from the written frame's up, so they
     * are then put in order by the text's angle, which it gives in the written frame too.</p>
     *
     * @param angle the text's angle in the frame as written, in degrees, or NaN for none
     */
    @VisibleForTesting
    @NonNull
    static float[] corners(@Nullable Point[] points, @Nullable Rect bounds, float angle,
            @NonNull Frame frame, @NonNull Matrix toTarget) {
        float[] corners = new float[8];
        if (points != null && points.length == 4) {
            for (int i = 0; i < 4; i++) {
                corners[i * 2] = points[i].x;
                corners[i * 2 + 1] = points[i].y;
            }
            if (bounds != null && !fits(corners, bounds)) {
                frame.rawToUpright(corners);
                if (!fits(corners, bounds)) {
                    corners = boxCorners(bounds);
                }
            }
            if (frame.rotation != 0 && !Float.isNaN(angle)) {
                startWhereTheTextStarts(corners, angle + frame.rotation);
            }
        } else if (bounds != null) {
            corners = boxCorners(bounds);
        }
        toTarget.mapPoints(corners);
        return corners;
    }

    /**
     * Turns the order of four corners, keeping their winding, so that the first edge runs the
     * way the text does: from its top left to its top right.
     *
     * @param angle the way the text runs, in degrees clockwise from across
     */
    private static void startWhereTheTextStarts(@NonNull float[] corners, float angle) {
        int first = 0;
        double nearest = Double.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            int next = (i + 1) % 4;
            double edge = Math.toDegrees(Math.atan2(corners[next * 2 + 1] - corners[i * 2 + 1],
                    corners[next * 2] - corners[i * 2]));
            double off = Math.abs(((edge - angle) % 360 + 540) % 360 - 180);
            if (off < nearest) {
                nearest = off;
                first = i;
            }
        }
        if (first != 0) {
            float[] turned = new float[8];
            for (int i = 0; i < 4; i++) {
                turned[i * 2] = corners[((i + first) % 4) * 2];
                turned[i * 2 + 1] = corners[((i + first) % 4) * 2 + 1];
            }
            System.arraycopy(turned, 0, corners, 0, 8);
        }
    }

    /** A box's corners: top left, top right, bottom right, bottom left. */
    @NonNull
    private static float[] boxCorners(@NonNull Rect bounds) {
        return new float[] {bounds.left, bounds.top, bounds.right, bounds.top,
                bounds.right, bounds.bottom, bounds.left, bounds.bottom};
    }

    /**
     * Whether corners sit on a box: their own box is the same, give or take a quarter of the
     * box's shorter side, as rounding and a slant allow.
     */
    private static boolean fits(@NonNull float[] corners, @NonNull Rect bounds) {
        float left = Math.min(Math.min(corners[0], corners[2]), Math.min(corners[4], corners[6]));
        float right = Math.max(Math.max(corners[0], corners[2]), Math.max(corners[4], corners[6]));
        float top = Math.min(Math.min(corners[1], corners[3]), Math.min(corners[5], corners[7]));
        float bottom = Math.max(Math.max(corners[1], corners[3]), Math.max(corners[5], corners[7]));
        float slack = Math.max(2f, Math.min(bounds.width(), bounds.height()) / 4f);
        return Math.abs(left - bounds.left) <= slack && Math.abs(right - bounds.right) <= slack
                && Math.abs(top - bounds.top) <= slack && Math.abs(bottom - bounds.bottom) <= slack;
    }

    /** ML Kit says "und" for a language it cannot tell, which this says as null. */
    @Nullable
    private static String language(@Nullable String language) {
        return language == null || language.isEmpty() || "und".equals(language) ? null : language;
    }
}
