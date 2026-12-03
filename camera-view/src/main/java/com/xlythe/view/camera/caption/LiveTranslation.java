package com.xlythe.view.camera.caption;

import android.app.PendingIntent;
import android.content.Context;
import android.icu.util.ULocale;
import android.os.CancellationSignal;
import android.util.Log;
import android.util.SparseArray;
import android.view.translation.TranslationCapability;
import android.view.translation.TranslationContext;
import android.view.translation.TranslationManager;
import android.view.translation.TranslationRequest;
import android.view.translation.TranslationRequestValue;
import android.view.translation.TranslationResponse;
import android.view.translation.TranslationResponseValue;
import android.view.translation.TranslationSpec;
import android.view.translation.Translator;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.WorkerThread;

import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Translates captions with the translator Android 12 added for on-screen text, which runs on
 * the device and needs no library. Whether a pair of languages can be translated is the
 * device's answer: its translation service downloads languages, and won't because an app asked.
 */
@RequiresApi(31)
final class LiveTranslation implements LiveCaptions.Translation {
    /** Tag for logging. */
    private static final String TAG = "LiveTranslation";

    /** Where translations are delivered. */
    @NonNull private final Executor mExecutor;
    /** The platform translator, until closed. */
    @Nullable private Translator mTranslator;
    /** The request in flight for a line still being spoken, which newer words replace. */
    @Nullable private CancellationSignal mPending;
    /** Whether {@link #close} has been called. */
    private boolean mClosed;

    private LiveTranslation(@NonNull Executor executor, @NonNull Translator translator) {
        mExecutor = executor;
        mTranslator = translator;
    }

    /**
     * Asks the platform for a translator, and hands it, or null if the device has none for these
     * languages, to the callback on the executor.
     */
    @MainThread
    static void create(@NonNull Context context, @NonNull Locale from, @NonNull Locale to,
            @NonNull Executor executor, @NonNull LiveCaptions.TranslationCallback callback) {
        TranslationManager manager = context.getSystemService(TranslationManager.class);
        if (manager == null) {
            executor.execute(() -> callback.onTranslation(null));
            return;
        }
        try {
            TranslationContext translationContext = new TranslationContext.Builder(
                    new TranslationSpec(ULocale.forLocale(from), TranslationSpec.DATA_FORMAT_TEXT),
                    new TranslationSpec(ULocale.forLocale(to), TranslationSpec.DATA_FORMAT_TEXT))
                    .setTranslationFlags(TranslationContext.FLAG_LOW_LATENCY)
                    .build();
            manager.createOnDeviceTranslator(translationContext, executor, translator ->
                    callback.onTranslation(translator == null
                            ? null : new LiveTranslation(executor, translator)));
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to ask for a translator from " + from + " to " + to, e);
            executor.execute(() -> callback.onTranslation(null));
        }
    }

    /**
     * Whether the device has both languages and can translate between them now. Blocks while the
     * translation service answers, which can take seconds.
     */
    @WorkerThread
    static boolean isReady(@NonNull Context context, @NonNull Locale from, @NonNull Locale to) {
        TranslationManager manager = context.getSystemService(TranslationManager.class);
        if (manager == null) {
            return false;
        }
        Set<TranslationCapability> capabilities;
        try {
            capabilities = manager.getOnDeviceTranslationCapabilities(
                    TranslationSpec.DATA_FORMAT_TEXT, TranslationSpec.DATA_FORMAT_TEXT);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to ask what the device can translate", e);
            return false;
        }
        for (TranslationCapability capability : capabilities == null
                ? Collections.<TranslationCapability>emptySet() : capabilities) {
            if (capability.getState() == TranslationCapability.STATE_ON_DEVICE
                    && sameLanguage(capability.getSourceSpec(), from)
                    && sameLanguage(capability.getTargetSpec(), to)) {
                return true;
            }
        }
        return false;
    }

    /** Where the user downloads translation languages, or null if the device has nowhere. */
    @Nullable
    static PendingIntent settingsIntent(@NonNull Context context) {
        TranslationManager manager = context.getSystemService(TranslationManager.class);
        if (manager == null) {
            return null;
        }
        try {
            return manager.getOnDeviceTranslationSettingsActivityIntent();
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to ask where translation languages are managed", e);
            return null;
        }
    }

    /**
     * Compares languages alone, since a service that has "en" translates "en-GB" too, and a
     * comparison of whole tags would turn the pair down over a region.
     */
    private static boolean sameLanguage(@Nullable TranslationSpec spec, @NonNull Locale locale) {
        return spec != null
                && spec.getLocale().getLanguage().equalsIgnoreCase(locale.getLanguage());
    }

    @Override
    @MainThread
    public void translate(@NonNull String text, boolean replacesPending,
            @NonNull LiveCaptions.OnTranslated callback) {
        Translator translator = mTranslator;
        if (mClosed || translator == null) {
            return;
        }
        if (replacesPending) {
            cancelPending();
        }
        CancellationSignal signal = new CancellationSignal();
        if (replacesPending) {
            mPending = signal;
        }
        TranslationRequest request = new TranslationRequest.Builder()
                .setTranslationRequestValues(
                        Collections.singletonList(TranslationRequestValue.forText(text)))
                .build();
        try {
            translator.translate(request, signal, mExecutor, response -> {
                if (mPending == signal) {
                    mPending = null;
                }
                String translated = read(response);
                if (translated != null && !mClosed) {
                    callback.onTranslated(translated);
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to translate a caption", e);
        }
    }

    /** The translated text, or null for a line the service declined. */
    @Nullable
    private static String read(@Nullable TranslationResponse response) {
        if (response == null) {
            return null;
        }
        SparseArray<TranslationResponseValue> values = response.getTranslationResponseValues();
        if (values.size() == 0) {
            return null;
        }
        TranslationResponseValue value = values.valueAt(0);
        if (value == null || value.getStatusCode() != TranslationResponseValue.STATUS_SUCCESS
                || value.getText() == null) {
            return null;
        }
        return value.getText().toString();
    }

    private void cancelPending() {
        CancellationSignal pending = mPending;
        mPending = null;
        if (pending != null) {
            pending.cancel();
        }
    }

    @Override
    @MainThread
    public void close() {
        mClosed = true;
        cancelPending();
        Translator translator = mTranslator;
        mTranslator = null;
        if (translator != null) {
            try {
                translator.destroy();
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to release the translator", e);
            }
        }
    }
}
