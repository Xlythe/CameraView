package com.xlythe.view.camera.text;

import android.os.Handler;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.VisibleForTesting;

import com.google.mlkit.nl.entityextraction.Entity;
import com.google.mlkit.nl.entityextraction.EntityAnnotation;
import com.google.mlkit.nl.entityextraction.EntityExtraction;
import com.google.mlkit.nl.entityextraction.EntityExtractionParams;
import com.google.mlkit.nl.entityextraction.EntityExtractor;
import com.google.mlkit.nl.entityextraction.EntityExtractorOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * ML Kit's entity extraction, turned into the library's own {@link TextEntity}. Every ML Kit type
 * stays in here, so nothing outside the library ever names one, and this class only loads where
 * {@link TextEntities#isAvailable} found ML Kit.
 */
@RequiresApi(21)
final class MlKitEntities {
    /** The tag this logs under. */
    private static final String TAG = "TextEntities";

    private MlKitEntities() {}

    /** Reads text for {@link TextEntities#extract}, answering on the main thread. */
    static void extract(@NonNull String text, @NonNull Locale locale,
            @NonNull TextEntities.Callback callback, @NonNull Handler main) {
        String model = model(locale);
        if (model == null) {
            Log.w(TAG, "Entity extraction has no model for " + locale);
            main.post(callback::onFailure);
            return;
        }
        EntityExtractor client;
        try {
            client = EntityExtraction.getClient(new EntityExtractorOptions.Builder(model).build());
        } catch (RuntimeException | LinkageError error) {
            // Building the client throws rather than answering when ML Kit was never initialised.
            Log.w(TAG, "Entity extraction is unavailable on this device", error);
            main.post(callback::onFailure);
            return;
        }
        EntityExtractionParams params = new EntityExtractionParams.Builder(text)
                .setPreferredLocale(locale)
                .setReferenceTimeZone(TimeZone.getDefault())
                .setReferenceTime(System.currentTimeMillis())
                .build();
        try {
            client.downloadModelIfNeeded()
                    .onSuccessTask(ignored -> client.annotate(params))
                    .addOnSuccessListener(main::post,
                            annotations -> callback.onEntitiesFound(map(annotations)))
                    .addOnFailureListener(main::post, error -> {
                        Log.w(TAG, "Entity extraction failed", error);
                        callback.onFailure();
                    })
                    .addOnCompleteListener(main::post, ignored -> client.close());
        } catch (RuntimeException error) {
            Log.w(TAG, "Entity extraction could not start", error);
            client.close();
            main.post(callback::onFailure);
        }
    }

    /**
     * ML Kit's model for a locale, or null where it has none. ML Kit names its models by
     * language alone ("en", not "en-US"), so a tag with a region falls back to its language.
     */
    @Nullable
    static String model(@NonNull Locale locale) {
        return model(locale, EntityExtractorOptions::fromLanguageTag);
    }

    /** {@link #model(Locale)}, with ML Kit's lookup passed in: its own can't load off a device. */
    @VisibleForTesting
    @Nullable
    static String model(@NonNull Locale locale, @NonNull ModelLookup lookup) {
        String model = lookup.fromLanguageTag(locale.toLanguageTag());
        return model != null ? model : lookup.fromLanguageTag(locale.getLanguage());
    }

    /** Names the model for a language tag, as {@link EntityExtractorOptions} does. */
    @VisibleForTesting
    interface ModelLookup {
        /** The model for a tag, or null where there is none. */
        @Nullable
        String fromLanguageTag(@NonNull String tag);
    }

    /**
     * The entities ML Kit annotated, each annotation as its most likely entity of a kind the
     * library names, in the order they appear.
     */
    @VisibleForTesting
    @NonNull
    static List<TextEntity> map(@NonNull List<EntityAnnotation> annotations) {
        List<TextEntity> entities = new ArrayList<>(annotations.size());
        for (EntityAnnotation annotation : annotations) {
            TextEntity entity = map(annotation);
            if (entity != null) {
                entities.add(entity);
            }
        }
        return entities;
    }

    /** One annotation as its first entity of a kind the library names, or null for none. */
    @Nullable
    private static TextEntity map(@NonNull EntityAnnotation annotation) {
        for (Entity entity : annotation.getEntities()) {
            int type;
            long timeMillis = 0;
            switch (entity.getType()) {
                case Entity.TYPE_PHONE:
                    type = TextEntity.TYPE_PHONE;
                    break;
                case Entity.TYPE_EMAIL:
                    type = TextEntity.TYPE_EMAIL;
                    break;
                case Entity.TYPE_ADDRESS:
                    type = TextEntity.TYPE_ADDRESS;
                    break;
                case Entity.TYPE_URL:
                    type = TextEntity.TYPE_URL;
                    break;
                case Entity.TYPE_DATE_TIME:
                    type = TextEntity.TYPE_DATE_TIME;
                    timeMillis = entity.asDateTimeEntity().getTimestampMillis();
                    break;
                default:
                    // Flight, tracking and card numbers, IBANs, ISBNs and money: nothing an
                    // intent opens yet.
                    continue;
            }
            return new TextEntity(type, annotation.getAnnotatedText(), annotation.getStart(),
                    annotation.getEnd(), timeMillis);
        }
        return null;
    }
}
