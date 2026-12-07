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
import androidx.annotation.WorkerThread;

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

    /**
     * Reads a picture for {@link TextRecognizer#recognize}, answering on the main thread. The
     * client is built and the read started off the caller's thread, which may be the main one.
     */
    public static void recognize(@NonNull Bitmap picture, @TextRecognizer.Script int script,
            @NonNull TextRecognizer.Callback callback, @NonNull Handler main) {
        TextClient client;
        try {
            client = new TextClient(script);
        } catch (RuntimeException | LinkageError error) {
            // ML Kit was never initialised, so it would throw rather than build the client.
            Log.w(TAG, "Text recognition is unavailable: ML Kit was never initialised", error);
            main.post(callback::onFailure);
            return;
        }
        client.whenBuilt(() -> read(client, picture, callback, main));
    }

    /** Reads a picture with a client whose build has ended, answering on the main thread. */
    @WorkerThread
    private static void read(@NonNull TextClient client, @NonNull Bitmap picture,
            @NonNull TextRecognizer.Callback callback, @NonNull Handler main) {
        TextReader reader = client.reader();
        if (reader == null) {
            // The client could not be built, which it logged.
            main.post(callback::onFailure);
            return;
        }
        try {
            reader.read(picture)
                    .addOnSuccessListener(main::post, read -> callback.onTextRecognized(
                            map(read.text, TextRecognizer.uprightToView(read.width, read.height,
                                    read.turn, false, picture.getWidth(), picture.getHeight()))))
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
     * where ML Kit was never initialised or the model is missing. The first in a process reads
     * from the app's files, so {@link TextClient} builds it off the main thread.
     */
    @WorkerThread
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
     * ML Kit's result, with every corner mapped through a matrix: from the pixels it read, which
     * it was told need no turn, to where they are to be drawn.
     */
    @AnyThread
    @NonNull
    static RecognizedText map(@NonNull Text text, @NonNull Matrix toTarget) {
        List<RecognizedText.Block> blocks = new ArrayList<>();
        for (Text.TextBlock block : text.getTextBlocks()) {
            List<RecognizedText.Line> lines = new ArrayList<>();
            float confidence = 0;
            for (Text.Line line : block.getLines()) {
                lines.add(line(line, toTarget));
                confidence += line.getConfidence();
            }
            // A block gives no angle of its own; its lines run the way it does.
            float angle = block.getLines().isEmpty() ? Float.NaN
                    : block.getLines().get(0).getAngle();
            blocks.add(new RecognizedText.Block(block.getText(),
                    corners(block.getCornerPoints(), block.getBoundingBox(), angle, toTarget),
                    lines.isEmpty() ? 0 : confidence / lines.size(),
                    language(block.getRecognizedLanguage()), lines));
        }
        return new RecognizedText(blocks);
    }

    /**
     * The way most of the text runs, in degrees clockwise from across in the pixels read, or NaN
     * for no text: the lines' angles, each counted by its length.
     */
    @AnyThread
    static float angle(@NonNull Text text) {
        double across = 0;
        double down = 0;
        for (Text.TextBlock block : text.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                double radians = Math.toRadians(line.getAngle());
                int length = line.getText().length();
                across += length * Math.cos(radians);
                down += length * Math.sin(radians);
            }
        }
        if (across == 0 && down == 0) {
            return Float.NaN;
        }
        return (float) Math.toDegrees(Math.atan2(down, across));
    }

    @NonNull
    private static RecognizedText.Line line(@NonNull Text.Line line,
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
                            element.getAngle(), toTarget),
                    element.getConfidence(), language(element.getRecognizedLanguage()),
                    start, end));
        }
        return new RecognizedText.Line(text,
                corners(line.getCornerPoints(), line.getBoundingBox(), line.getAngle(), toTarget),
                line.getConfidence(), language(line.getRecognizedLanguage()), words);
    }

    /**
     * Four corners as eight numbers, mapped: the model's own corners where it gives four, which
     * follow a slant, and the bounding box's otherwise.
     *
     * <p>Which corner ML Kit puts first flips as text turns past a quarter turn from the pixels'
     * up, and text it reads can run that far, so the corners are put in order by the text's
     * angle, which it gives in the same pixels.</p>
     *
     * @param angle the way the text runs in the pixels read, in degrees clockwise from across,
     *     or NaN for none
     */
    @VisibleForTesting
    @NonNull
    static float[] corners(@Nullable Point[] points, @Nullable Rect bounds, float angle,
            @NonNull Matrix toTarget) {
        float[] corners = new float[8];
        if (points != null && points.length == 4) {
            for (int i = 0; i < 4; i++) {
                corners[i * 2] = points[i].x;
                corners[i * 2 + 1] = points[i].y;
            }
            if (!Float.isNaN(angle)) {
                startWhereTheTextStarts(corners, angle);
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

    /** ML Kit says "und" for a language it cannot tell, which this says as null. */
    @Nullable
    private static String language(@Nullable String language) {
        return language == null || language.isEmpty() || "und".equals(language) ? null : language;
    }
}
