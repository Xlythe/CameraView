package com.xlythe.view.camera.text;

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

import java.util.ArrayList;
import java.util.List;

/**
 * ML Kit's text recognition, turned into the library's own types. Every ML Kit type stays in
 * here and in the analyzers that call it, so nothing outside the library ever names one.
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
    static void recognize(@NonNull Bitmap picture, @TextRecognizer.Script int script,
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
    public static com.google.mlkit.vision.text.TextRecognizer client(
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
     * ML Kit's result as the library's, with every corner mapped through a matrix: from the
     * upright frame or picture the model read, to where it is to be drawn.
     */
    @AnyThread
    @NonNull
    public static RecognizedText map(@NonNull Text text, @NonNull Matrix toTarget) {
        List<RecognizedText.Block> blocks = new ArrayList<>();
        for (Text.TextBlock block : text.getTextBlocks()) {
            List<RecognizedText.Line> lines = new ArrayList<>();
            float confidence = 0;
            for (Text.Line line : block.getLines()) {
                lines.add(line(line, toTarget));
                confidence += line.getConfidence();
            }
            blocks.add(new RecognizedText.Block(block.getText(),
                    corners(block.getCornerPoints(), block.getBoundingBox(), toTarget),
                    lines.isEmpty() ? 0 : confidence / lines.size(),
                    language(block.getRecognizedLanguage()), lines));
        }
        return new RecognizedText(blocks);
    }

    @NonNull
    private static RecognizedText.Line line(@NonNull Text.Line line, @NonNull Matrix toTarget) {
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
                    corners(element.getCornerPoints(), element.getBoundingBox(), toTarget),
                    element.getConfidence(), language(element.getRecognizedLanguage()),
                    start, end));
        }
        return new RecognizedText.Line(text,
                corners(line.getCornerPoints(), line.getBoundingBox(), toTarget),
                line.getConfidence(), language(line.getRecognizedLanguage()), words);
    }

    /**
     * Four corners as eight numbers, mapped: the model's own corners where it gives four, which
     * follow a slant, and the bounding box's otherwise.
     */
    @VisibleForTesting
    @NonNull
    static float[] corners(@Nullable Point[] points, @Nullable Rect bounds,
            @NonNull Matrix toTarget) {
        float[] corners = new float[8];
        if (points != null && points.length == 4) {
            for (int i = 0; i < 4; i++) {
                corners[i * 2] = points[i].x;
                corners[i * 2 + 1] = points[i].y;
            }
        } else if (bounds != null) {
            corners = new float[] {bounds.left, bounds.top, bounds.right, bounds.top,
                    bounds.right, bounds.bottom, bounds.left, bounds.bottom};
        }
        toTarget.mapPoints(corners);
        return corners;
    }

    /** ML Kit says "und" for a language it cannot tell, which this says as null. */
    @Nullable
    private static String language(@Nullable String language) {
        return language == null || language.isEmpty() || "und".equals(language) ? null : language;
    }
}
