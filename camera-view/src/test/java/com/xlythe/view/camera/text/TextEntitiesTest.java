package com.xlythe.view.camera.text;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;

import com.google.mlkit.nl.entityextraction.DateTimeEntity;
import com.google.mlkit.nl.entityextraction.Entity;
import com.google.mlkit.nl.entityextraction.EntityAnnotation;
import com.google.mlkit.nl.entityextraction.EntityExtractorOptions;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Entity extraction: ML Kit's annotations as the library's own entities, and the way into it.
 *
 * <p>ML Kit's model downloads at run time and cannot run here, so its answers are built as ML Kit
 * builds them, from mocks of its annotation types.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class TextEntitiesTest {
    @After
    public void tearDown() {
        TextEntities.setEngineForTesting(null);
    }

    @Test
    public void eachAnnotationBecomesTheLibrarysOwnEntity() {
        List<EntityAnnotation> annotations = Arrays.asList(
                annotation("+1 650 555 0100", 5, 20, entity(Entity.TYPE_PHONE)),
                annotation("jane@acme.example", 21, 38, entity(Entity.TYPE_EMAIL)),
                annotation("1600 Amphitheatre Pkwy", 39, 61, entity(Entity.TYPE_ADDRESS)),
                annotation("acme.example", 62, 74, entity(Entity.TYPE_URL)),
                annotation("May 4 at 3pm", 75, 87, dateTime(1_777_906_800_000L)));

        List<TextEntity> entities = MlKitEntities.map(annotations);

        assertEquals(Arrays.asList(
                new TextEntity(TextEntity.TYPE_PHONE, "+1 650 555 0100", 5, 20, 0),
                new TextEntity(TextEntity.TYPE_EMAIL, "jane@acme.example", 21, 38, 0),
                new TextEntity(TextEntity.TYPE_ADDRESS, "1600 Amphitheatre Pkwy", 39, 61, 0),
                new TextEntity(TextEntity.TYPE_URL, "acme.example", 62, 74, 0),
                new TextEntity(TextEntity.TYPE_DATE_TIME, "May 4 at 3pm", 75, 87,
                        1_777_906_800_000L)),
                entities);
    }

    /**
     * A postcode inside an address, which ML Kit annotated as a phone number of its own on a
     * device, is part of the address and is left out.
     */
    @Test
    public void anEntityInsideAnotherIsLeftOut() {
        List<EntityAnnotation> annotations = Arrays.asList(
                annotation("(650) 555-0142", 0, 14, entity(Entity.TYPE_PHONE)),
                annotation("1600 Harbor Road, Portland, OR 97209", 15, 51,
                        entity(Entity.TYPE_ADDRESS)),
                annotation("97209", 46, 51, entity(Entity.TYPE_PHONE)));

        List<TextEntity> entities = MlKitEntities.map(annotations);

        assertEquals(Arrays.asList(
                new TextEntity(TextEntity.TYPE_PHONE, "(650) 555-0142", 0, 14, 0),
                new TextEntity(TextEntity.TYPE_ADDRESS, "1600 Harbor Road, Portland, OR 97209",
                        15, 51, 0)),
                entities);
    }

    /** Without an answer from the model in time, the callback hears a failure, once. */
    @Test
    public void noAnswerInTimeIsAFailure() {
        RecordingCallback callback = new RecordingCallback();
        int[] closed = new int[1];
        MlKitEntities.Answer answer = new MlKitEntities.Answer(callback, () -> closed[0]++,
                new Handler(Looper.getMainLooper()), 1000);

        ShadowLooper.idleMainLooper(999, TimeUnit.MILLISECONDS);
        assertEquals("", callback.heard.toString());
        ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS);
        answer.found(Collections.emptyList());
        answer.failed();

        assertEquals("failure ", callback.heard.toString());
        assertEquals(1, closed[0]);
    }

    /** An answer in time is the only one: the time limit passes without a word. */
    @Test
    public void anAnswerInTimeIsTheOnlyOne() {
        RecordingCallback callback = new RecordingCallback();
        int[] closed = new int[1];
        MlKitEntities.Answer answer = new MlKitEntities.Answer(callback, () -> closed[0]++,
                new Handler(Looper.getMainLooper()), 1000);

        answer.found(Collections.emptyList());
        ShadowLooper.idleMainLooper(2000, TimeUnit.MILLISECONDS);
        answer.failed();

        assertEquals("found 0 ", callback.heard.toString());
        assertEquals(1, closed[0]);
    }

    @Test
    public void kindsNoIntentOpensAreLeftOut() {
        List<EntityAnnotation> annotations = Arrays.asList(
                annotation("UA 123", 0, 6, entity(Entity.TYPE_FLIGHT_NUMBER)),
                annotation("$40", 7, 10, entity(Entity.TYPE_MONEY)));

        assertTrue(MlKitEntities.map(annotations).isEmpty());
    }

    @Test
    public void anAnnotationTakesItsFirstKindTheLibraryNames() {
        List<EntityAnnotation> annotations = Collections.singletonList(
                annotation("4111 1111 1111 1111", 0, 19, entity(Entity.TYPE_PAYMENT_CARD),
                        entity(Entity.TYPE_PHONE)));

        List<TextEntity> entities = MlKitEntities.map(annotations);

        assertEquals(1, entities.size());
        assertEquals(TextEntity.TYPE_PHONE, entities.get(0).getType());
    }

    @Test
    public void textIsReadInTheDevicesLanguageUnlessToldOtherwise() {
        List<Locale> asked = new ArrayList<>();
        List<String> read = new ArrayList<>();
        TextEntities.setEngineForTesting((text, locale, callback) -> {
            read.add(text);
            asked.add(locale);
            callback.onEntitiesFound(Collections.emptyList());
        });

        TextEntities.extract("Call me", new Callbacks());
        TextEntities.extract("Rufen Sie an", Locale.GERMANY, new Callbacks());

        assertEquals(Arrays.asList("Call me", "Rufen Sie an"), read);
        assertEquals(Arrays.asList(Locale.getDefault(), Locale.GERMANY), asked);
    }

    /**
     * ML Kit names its models by language alone, as its own lookup does here: a locale with a
     * region falls back to its language, and one ML Kit names in full keeps its own model.
     */
    @Test
    public void aLocaleWithARegionReadsWithItsLanguagesModel() {
        Map<String, String> models = new HashMap<>();
        models.put("en", EntityExtractorOptions.ENGLISH);
        models.put("fr", EntityExtractorOptions.FRENCH);
        models.put("ja", EntityExtractorOptions.JAPANESE);
        models.put("pt-BR", "brazilian");
        MlKitEntities.ModelLookup lookup = models::get;

        assertEquals(EntityExtractorOptions.ENGLISH, MlKitEntities.model(Locale.US, lookup));
        assertEquals(EntityExtractorOptions.ENGLISH, MlKitEntities.model(Locale.ENGLISH, lookup));
        assertEquals(EntityExtractorOptions.FRENCH,
                MlKitEntities.model(Locale.CANADA_FRENCH, lookup));
        assertEquals(EntityExtractorOptions.JAPANESE, MlKitEntities.model(Locale.JAPAN, lookup));
        assertEquals("brazilian", MlKitEntities.model(new Locale("pt", "BR"), lookup));
        assertNull(MlKitEntities.model(new Locale("xx", "YY"), lookup));
    }

    @Test
    public void mlKitIsOnThisClasspath() {
        assertTrue(TextEntities.isAvailable());
    }

    /** A callback that hears nothing worth checking. */
    /** Writes down what it hears. */
    private static final class RecordingCallback implements TextEntities.Callback {
        /** What it heard, in order. */
        final StringBuilder heard = new StringBuilder();

        @Override
        public void onEntitiesFound(@NonNull List<TextEntity> entities) {
            heard.append("found ").append(entities.size()).append(' ');
        }

        @Override
        public void onFailure() {
            heard.append("failure ");
        }
    }

    private static final class Callbacks implements TextEntities.Callback {
        @Override
        public void onEntitiesFound(@NonNull List<TextEntity> entities) {}

        @Override
        public void onFailure() {}
    }

    private static EntityAnnotation annotation(String text, int start, int end,
            Entity... entities) {
        EntityAnnotation annotation = mock(EntityAnnotation.class);
        when(annotation.getAnnotatedText()).thenReturn(text);
        when(annotation.getStart()).thenReturn(start);
        when(annotation.getEnd()).thenReturn(end);
        when(annotation.getEntities()).thenReturn(Arrays.asList(entities));
        return annotation;
    }

    private static Entity entity(int type) {
        Entity entity = mock(Entity.class);
        when(entity.getType()).thenReturn(type);
        return entity;
    }

    private static Entity dateTime(long timestampMillis) {
        DateTimeEntity dateTime = mock(DateTimeEntity.class);
        when(dateTime.getTimestampMillis()).thenReturn(timestampMillis);
        Entity entity = mock(Entity.class);
        when(entity.getType()).thenReturn(Entity.TYPE_DATE_TIME);
        when(entity.asDateTimeEntity()).thenReturn(dateTime);
        return entity;
    }
}
