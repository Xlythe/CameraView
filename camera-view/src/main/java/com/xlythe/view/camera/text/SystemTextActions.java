package com.xlythe.view.camera.text;

import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.app.RemoteAction;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.textclassifier.TextClassification;
import android.view.textclassifier.TextClassificationManager;
import android.view.textclassifier.TextClassifier;
import android.view.textclassifier.TextLinks;

import androidx.annotation.AnyThread;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.RestrictTo;
import androidx.annotation.WorkerThread;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The system's own reading of text: the phone numbers, addresses, email addresses, links and
 * dates in it, found by the platform's {@link TextClassifier}, and for each the actions the
 * system offers, with their localized titles and icons, as a text view's selection toolbar
 * offers them. Nothing here is drawn as text by the library: an action's title is the system's,
 * read out by accessibility services.
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@RequiresApi(28)
public final class SystemTextActions {
    /** The tag this logs under. */
    private static final String TAG = "TextEntities";

    /** What the system is asked to find. */
    private static final List<String> ENTITIES = Arrays.asList(TextClassifier.TYPE_PHONE,
            TextClassifier.TYPE_EMAIL, TextClassifier.TYPE_ADDRESS, TextClassifier.TYPE_URL,
            TextClassifier.TYPE_DATE, TextClassifier.TYPE_DATE_TIME);

    /** Something the system found in the text, and its actions on it. */
    public static final class Link {
        /** What it is, as one of {@link TextEntity}'s types. */
        @TextEntity.Type
        public final int type;
        /** Where it starts in the text. */
        public final int start;
        /** Where it ends in the text, exclusive. */
        public final int end;
        /** The system's actions on it, the likeliest first; empty where it offers none. */
        @NonNull
        public final List<RemoteAction> actions;
        /** Each action's icon, loaded, in the same order. */
        @NonNull
        public final List<Drawable> icons;

        public Link(@TextEntity.Type int type, int start, int end,
                @NonNull List<RemoteAction> actions, @NonNull List<Drawable> icons) {
            this.type = type;
            this.start = start;
            this.end = end;
            this.actions = actions;
            this.icons = icons;
        }

        /** It as an entity of the text it was found in. */
        @NonNull
        public TextEntity toEntity(@NonNull String text) {
            return new TextEntity(type, text.substring(start, end), start, end, 0);
        }
    }

    /** Hears what {@link #findAsync} found. */
    public interface Callback {
        /** What was found, in the order it appears; empty for nothing. */
        @MainThread
        void onFound(@NonNull List<Link> links);
    }

    /** Reads text with the classifier, one text at a time, off the main thread. */
    @Nullable
    private static ExecutorService sReader;

    private SystemTextActions() {}

    /**
     * Finds what the text holds, as {@link #find} does, on a thread of its own, and answers on
     * the main thread.
     */
    @AnyThread
    public static void findAsync(@NonNull Context context, @NonNull String text,
            boolean withActions, @NonNull Callback callback) {
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        reader().execute(() -> {
            List<Link> links = find(app != null ? app : context, text, withActions);
            main.post(() -> callback.onFound(links));
        });
    }

    /** The thread texts are read on, started the first time one is. */
    @NonNull
    private static synchronized ExecutorService reader() {
        if (sReader == null) {
            sReader = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "CameraView-TextClassifier");
                thread.setDaemon(true);
                return thread;
            });
        }
        return sReader;
    }

    /**
     * Finds what the text holds, and the system's actions on each. Slow, since the classifier
     * may run a model: call it off the main thread.
     *
     * @param withActions whether to ask for each one's actions too, which takes a call each
     * @return what was found, in the order it appears; empty for nothing, or where the system has
     *     no classifier
     */
    @WorkerThread
    @NonNull
    public static List<Link> find(@NonNull Context context, @NonNull String text,
            boolean withActions) {
        TextClassifier classifier = classifier(context);
        if (classifier == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        List<Link> found = new ArrayList<>();
        try {
            int max = classifier.getMaxGenerateLinksTextLength();
            String within = text.length() > max ? text.substring(0, max) : text;
            TextLinks links = classifier.generateLinks(new TextLinks.Request.Builder(within)
                    .setEntityConfig(TextClassifier.EntityConfig.createWithExplicitEntityList(
                            ENTITIES))
                    .build());
            for (TextLinks.TextLink link : links.getLinks()) {
                if (link.getEntityCount() == 0) {
                    continue;
                }
                int type = typeOf(link.getEntity(0));
                if (type < 0) {
                    continue;
                }
                List<RemoteAction> actions = new ArrayList<>();
                List<Drawable> icons = new ArrayList<>();
                if (withActions) {
                    TextClassification classification = classifier.classifyText(
                            new TextClassification.Request.Builder(within, link.getStart(),
                                    link.getEnd()).build());
                    for (RemoteAction action : classification.getActions()) {
                        Drawable icon = action.getIcon().loadDrawable(context);
                        if (icon != null) {
                            actions.add(action);
                            icons.add(icon);
                        }
                    }
                }
                found.add(new Link(type, link.getStart(), link.getEnd(), actions, icons));
            }
        } catch (RuntimeException e) {
            // The classifier runs in another process, which may be gone or refuse.
            Log.w(TAG, "The system could not read the text", e);
            return Collections.emptyList();
        }
        return found;
    }

    /**
     * Adds an action to a menu as an item with the system's title and icon, its icon in its own
     * colours, as an {@link android.R.id#textAssist} item, the id a text view gives the system's
     * actions. It is in {@link Menu#CATEGORY_SECONDARY}, so the app's own items, added without a
     * category, come first. The item's pending intent is kept in {@code intents}, to be sent
     * with {@link #send} when the item is pressed and the app doesn't handle it.
     */
    @MainThread
    public static void add(@NonNull Menu menu, @NonNull RemoteAction action,
            @NonNull Drawable icon, @NonNull Map<MenuItem, PendingIntent> intents) {
        MenuItem item = menu.add(Menu.NONE, android.R.id.textAssist,
                Menu.CATEGORY_SECONDARY | menu.size(), action.getTitle());
        item.setIcon(icon);
        item.setContentDescription(action.getContentDescription());
        item.setEnabled(action.isEnabled());
        // The system's icon is an app's own, which keeps its colours.
        item.setIconTintMode(PorterDuff.Mode.DST);
        intents.put(item, action.getActionIntent());
    }

    /**
     * Sends a system action's pending intent, from the activity the user pressed it in, as a
     * text view sends one.
     *
     * @return whether it was sent
     */
    @AnyThread
    public static boolean send(@NonNull Context context, @NonNull PendingIntent intent) {
        try {
            Bundle options = null;
            if (Build.VERSION.SDK_INT >= 34) {
                // The intent is the classifier's, which isn't in the foreground: the press is the
                // user's, in this app's window, so the app lends it the right to start an activity.
                options = ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(
                        Build.VERSION.SDK_INT >= 36
                                ? ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                                : allowedStartMode())
                        .toBundle();
            }
            intent.send(context, 0, null, null, null, null, options);
            return true;
        } catch (PendingIntent.CanceledException e) {
            Log.w(TAG, "The system's action has gone", e);
            return false;
        }
    }

    /** The mode that lets a pending intent start an activity, as API 34 and 35 name it. */
    @RequiresApi(34)
    @SuppressWarnings("deprecation")
    private static int allowedStartMode() {
        return ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED;
    }

    /** The system's classifier, or null where there is none. */
    @Nullable
    private static TextClassifier classifier(@NonNull Context context) {
        TextClassificationManager manager =
                context.getSystemService(TextClassificationManager.class);
        if (manager == null) {
            return null;
        }
        TextClassifier classifier = manager.getTextClassifier();
        return classifier == TextClassifier.NO_OP ? null : classifier;
    }

    /** One of the classifier's entity types as {@link TextEntity}'s, or -1 for another. */
    private static int typeOf(@NonNull String entity) {
        switch (entity) {
            case TextClassifier.TYPE_PHONE:
                return TextEntity.TYPE_PHONE;
            case TextClassifier.TYPE_EMAIL:
                return TextEntity.TYPE_EMAIL;
            case TextClassifier.TYPE_ADDRESS:
                return TextEntity.TYPE_ADDRESS;
            case TextClassifier.TYPE_URL:
                return TextEntity.TYPE_URL;
            case TextClassifier.TYPE_DATE:
            case TextClassifier.TYPE_DATE_TIME:
                return TextEntity.TYPE_DATE_TIME;
            default:
                return -1;
        }
    }
}
