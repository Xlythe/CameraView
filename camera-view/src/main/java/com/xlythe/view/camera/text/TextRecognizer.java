package com.xlythe.view.camera.text;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.IntDef;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RestrictTo;
import androidx.annotation.VisibleForTesting;

import com.xlythe.view.camera.MlKitText;
import com.xlythe.view.camera.TransformMath;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Recognises text in a picture, on the device, with ML Kit's text recognition: a capture, a
 * picture from the gallery, anything that decodes to a bitmap. For text the camera can see, use
 * {@link com.xlythe.view.camera.CameraView#enterTextRecognizer} instead.
 *
 * <p>Each script is its own model and its own optional dependency, so an app ships only the ones
 * it wants: {@code com.google.mlkit:text-recognition} for Latin script, and
 * {@code text-recognition-chinese}, {@code -devanagari}, {@code -japanese} or {@code -korean}
 * for the others, each of which reads Latin script as well. {@link #isAvailable} says which
 * the app included.</p>
 */
public final class TextRecognizer {
    /** The tag this logs under. */
    private static final String TAG = "TextRecognizer";

    /** Latin script: English, French, German, Spanish, and every other language written in it. */
    public static final int SCRIPT_LATIN = 0;
    /** Chinese, and Latin script beside it. */
    public static final int SCRIPT_CHINESE = 1;
    /** Devanagari, such as Hindi, Marathi and Nepali, and Latin script beside it. */
    public static final int SCRIPT_DEVANAGARI = 2;
    /** Japanese, and Latin script beside it. */
    public static final int SCRIPT_JAPANESE = 3;
    /** Korean, and Latin script beside it. */
    public static final int SCRIPT_KOREAN = 4;

    /** The scripts there are models for. */
    @IntDef({SCRIPT_LATIN, SCRIPT_CHINESE, SCRIPT_DEVANAGARI, SCRIPT_JAPANESE, SCRIPT_KOREAN})
    @Retention(RetentionPolicy.SOURCE)
    public @interface Script {}

    /** A class each script's dependency has, by which it is known to be there. */
    private static final String[] MODEL_CLASSES = {
            "com.google.mlkit.vision.text.latin.TextRecognizerOptions",
            "com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions",
            "com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions",
            "com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions",
            "com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions",
    };

    /** Told what a picture says. Called on the main thread. */
    public interface Callback {
        /** The text found, with its corners in the picture's own pixels. Empty for none. */
        @MainThread
        void onTextRecognized(@NonNull RecognizedText text);

        /** The picture could not be read: the model is missing, or failed. */
        @MainThread
        void onFailure();
    }

    /** Reads text from a picture, for {@link #recognize}; a test puts a fake in its place. */
    @VisibleForTesting
    interface Engine {
        /** Reads the picture, answering the callback on the main thread. */
        void recognize(@NonNull Bitmap picture, @Script int script, @NonNull Callback callback);
    }

    /** The engine in use, ML Kit's unless a test has put another in its place. */
    @Nullable private static volatile Engine sEngine;

    private TextRecognizer() {}

    /**
     * Whether the app includes the model for a script, so text in it can be recognised. False
     * below API 21, which ML Kit needs.
     */
    @AnyThread
    public static boolean isAvailable(@Script int script) {
        if (Build.VERSION.SDK_INT < 21 || script < 0 || script >= MODEL_CLASSES.length) {
            return false;
        }
        try {
            Class.forName(MODEL_CLASSES[script], false, TextRecognizer.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError error) {
            return false;
        }
    }

    /**
     * Reads the text in a picture. Give it the picture the right way up; the corners come back
     * in its pixels. Keep the bitmap unchanged until the callback is called.
     */
    @AnyThread
    public static void recognize(@NonNull Bitmap picture, @Script int script,
            @NonNull Callback callback) {
        Engine engine = sEngine;
        if (engine != null) {
            engine.recognize(picture, script, callback);
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        if (Build.VERSION.SDK_INT < 21 || !isAvailable(script)) {
            Log.w(TAG, "Text recognition needs API 21 and the model for script " + script);
            main.post(callback::onFailure);
            return;
        }
        // Kept to its own class, which only loads where ML Kit is there to load.
        MlKitText.recognize(picture, script, callback, main);
    }

    /**
     * Maps the frame a model read onto the view showing the preview, as the preview itself fills
     * the view: turned back, scaled to cover it, centred, and mirrored where the preview is.
     *
     * @param displayRotation how far, clockwise, the frame read is turned from the way the view
     *     shows it: the display's rotation for a frame stood upright for the device's natural
     *     orientation, and 0 for one stood upright for the display already, plus any turn the
     *     frame was given past upright for the model
     * @hide
     */
    @RestrictTo(RestrictTo.Scope.LIBRARY)
    @AnyThread
    @NonNull
    public static Matrix uprightToView(int uprightWidth, int uprightHeight, int displayRotation,
            boolean mirrored, int viewWidth, int viewHeight) {
        return TransformMath.centerCrop(new RectF(0, 0, uprightWidth, uprightHeight),
                TransformMath.within360(-displayRotation), mirrored, viewWidth, viewHeight);
    }

    /** Puts an engine in place of ML Kit's, or ML Kit's back for null. */
    @VisibleForTesting
    static void setEngineForTesting(@Nullable Engine engine) {
        sEngine = engine;
    }
}
