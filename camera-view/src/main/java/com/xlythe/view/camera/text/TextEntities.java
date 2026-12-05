package com.xlythe.view.camera.text;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Finds phone numbers, email and postal addresses, web addresses, and dates and times in text,
 * on the device, with ML Kit's entity extraction: the text of a business card, a letter or a
 * poster that {@link TextRecognizer} read. {@link TextIntents} turns what it finds into intents.
 *
 * <p>ML Kit's entity extraction is the app's to add, {@code com.google.mlkit:entity-extraction};
 * {@link #isAvailable} says whether it is there. Its models are not bundled: the first extraction
 * in a language downloads that language's model, a few megabytes. Until it has, an extraction
 * without a network, or one whose model takes more than a minute to arrive, fails, and the next
 * one tries again.</p>
 *
 * <p>Without it, {@link #extract(Context, String, Callback)} asks the system's own text
 * classifier instead, from API 28, which needs nothing added and downloads nothing.</p>
 */
public final class TextEntities {
    /** The tag this logs under. */
    private static final String TAG = "TextEntities";

    /** A class the dependency has, by which it is known to be there. */
    private static final String MODEL_CLASS =
            "com.google.mlkit.nl.entityextraction.EntityExtraction";

    /** Told what the text holds. Called on the main thread. */
    public interface Callback {
        /** The entities found, in the order they appear. Empty for none. */
        @MainThread
        void onEntitiesFound(@NonNull List<TextEntity> entities);

        /** The text could not be read: the dependency or the model is missing, or failed. */
        @MainThread
        void onFailure();
    }

    /** Finds entities, for {@link #extract}; a test puts a fake in its place. */
    @VisibleForTesting
    interface Engine {
        /** Reads the text, answering the callback on the main thread. */
        void extract(@NonNull String text, @NonNull Locale locale, @NonNull Callback callback);
    }

    /** The engine in use, ML Kit's unless a test has put another in its place. */
    @Nullable private static volatile Engine sEngine;

    private TextEntities() {}

    /** Whether the app includes ML Kit's entity extraction. False below API 21, which it needs. */
    @AnyThread
    public static boolean isAvailable() {
        if (Build.VERSION.SDK_INT < 21) {
            return false;
        }
        try {
            Class.forName(MODEL_CLASS, false, TextEntities.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError error) {
            return false;
        }
    }

    /** Finds the entities in text written in the device's language. */
    @AnyThread
    public static void extract(@NonNull String text, @NonNull Callback callback) {
        extract(text, Locale.getDefault(), callback);
    }

    /**
     * Finds the entities in text written in the device's language: with ML Kit's entity
     * extraction where the app includes it, as {@link #extract(String, Callback)} does, and
     * otherwise, from API 28, with the system's own text classifier. The system finds phone
     * numbers, email and postal addresses and web addresses; dates and times, whose time it
     * doesn't give, are left out.
     */
    @AnyThread
    public static void extract(@NonNull Context context, @NonNull String text,
            @NonNull Callback callback) {
        if (sEngine != null || isAvailable()) {
            extract(text, callback);
            return;
        }
        if (Build.VERSION.SDK_INT < 28) {
            extract(text, callback);
            return;
        }
        SystemTextActions.findAsync(context, text, false /* withActions */, links -> {
            List<TextEntity> entities = new ArrayList<>(links.size());
            for (SystemTextActions.Link link : links) {
                if (link.type != TextEntity.TYPE_DATE_TIME) {
                    entities.add(link.toEntity(text));
                }
            }
            callback.onEntitiesFound(entities);
        });
    }

    /**
     * Finds the entities in text.
     *
     * @param locale the language the text is written in, which picks the model and how dates
     *     and numbers are read; one ML Kit has no model for fails
     */
    @AnyThread
    public static void extract(@NonNull String text, @NonNull Locale locale,
            @NonNull Callback callback) {
        Engine engine = sEngine;
        if (engine != null) {
            engine.extract(text, locale, callback);
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        if (Build.VERSION.SDK_INT < 21 || !isAvailable()) {
            Log.w(TAG, "Entity extraction needs API 21 and com.google.mlkit:entity-extraction");
            main.post(callback::onFailure);
            return;
        }
        // Kept to its own class, which only loads where ML Kit is there to load.
        MlKitEntities.extract(text, locale, callback, main);
    }

    /** Puts an engine in place of ML Kit's, or ML Kit's back for null. */
    @VisibleForTesting
    static void setEngineForTesting(@Nullable Engine engine) {
        sEngine = engine;
    }
}
