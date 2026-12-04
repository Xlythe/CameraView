package com.xlythe.view.camera;

import static com.xlythe.view.camera.ui.LightLine.EDGE_DP;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_DP;
import static com.xlythe.view.camera.ui.Motion.ARRIVAL;
import static com.xlythe.view.camera.ui.Motion.CLEAR_MILLIS;
import static com.xlythe.view.camera.ui.Motion.ENDED;
import static com.xlythe.view.camera.ui.Motion.FLOW_PER_SECOND;
import static com.xlythe.view.camera.ui.Motion.MORPH_MILLIS;
import static com.xlythe.view.camera.ui.Motion.SETTLE_MILLIS;

import android.app.PendingIntent;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.animation.AnimationUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.customview.widget.ExploreByTouchHelper;

import com.xlythe.view.camera.text.SystemTextActions;
import com.xlythe.view.camera.ui.ActionButtons;
import com.xlythe.view.camera.ui.Haptics;
import com.xlythe.view.camera.ui.LightLine;
import com.xlythe.view.camera.ui.LightWash;
import com.xlythe.view.camera.ui.Motion;
import com.xlythe.view.camera.ui.Palette;
import com.xlythe.view.camera.ui.Scrim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Draws the actions the app offers for what detections notice, in the barcode highlight's
 * language: brackets of light on the thing's corners, and the app's actions beside it as round
 * buttons that grow out of its edge.
 *
 * <p>One thing has its actions out at a time: a code before text, and text before a document,
 * since the more specific action is the likelier one. Anything it lies on, or that lies on it,
 * joins it, so a page's text offers its actions beside the page's own. While the camera moves
 * they follow it, subtle; once it holds still they settle, with one tick the first time. When it
 * leaves view they go back into it.</p>
 *
 * <p>Text offers the system's own actions on what it holds first, from API 28: a call for a phone
 * number, a map for an address, an email for an address, as the system's text classifier finds
 * them, with the system's titles and icons. The app sees them in the menu it fills.</p>
 */
@UiThread
final class SuggestionHighlight extends View {
    /** How long what's offered must hold still before its actions settle, in milliseconds. */
    static final long STEADY_MILLIS = 400;
    /** How opaque the actions are, against settled, while the camera moves. */
    static final float SUBTLE = 0.45f;
    /** How far a suggestion may move between two analyses, against its size, and be still. */
    private static final float STILL = 0.04f;
    /**
     * How far a suggestion may move between two analyses, against the view's shorter side, and
     * be still however small it is: a small code's corners, read afresh each time, waver a few
     * pixels with the camera held still, and a hand moving it moves it further.
     */
    private static final float STILL_IN_VIEW = 0.03f;
    /** How quickly the drawing catches up with where a suggestion was last seen, in ms. */
    private static final float FOLLOW_MILLIS = 90f;
    /** How far along its side each bracket's arm reaches. */
    private static final float ARM = 0.22f;
    /** The shortest a bracket's arm is, in dp. */
    private static final float MIN_ARM_DP = 12f;
    /** The longest a bracket's arm is, in dp. */
    private static final float MAX_ARM_DP = 32f;
    /** The radius of a bracket's bend, in dp. */
    private static final float BEND_DP = 4f;
    /** How wide the seed that brackets grow from is, in dp. */
    private static final float SEED_DP = 10f;
    /** How wide the shade under a bracket's light is, in dp. */
    private static final float SHADE_DP = 3.5f;
    /** How wide the shade's soft edge is, in dp. */
    private static final float SHADE_EDGE_DP = 7f;
    /** How dark the shade under a bracket is, out of 1. */
    private static final float SHADE_ALPHA = 0.3f;
    /** How much brighter the brackets' glow is as they land or settle. */
    private static final float LANDING_GLOW = 0.6f;
    /** The most suggestions whose brackets are drawn together. */
    private static final int MAX_SUBJECTS = 4;

    /** What the highlight needs from the CameraView it's in. */
    interface Host {
        /** Fills a menu with the actions to offer for a suggestion. */
        void onCreateSuggestionActions(@NonNull Suggestion suggestion, @NonNull Menu menu);

        /** Called as one of the actions beside a suggestion is pressed. */
        void onSuggestionActionClicked(@NonNull Suggestion suggestion, @NonNull MenuItem item);
    }

    /** A suggestion in view, as drawn. */
    @VisibleForTesting
    static final class Shown {
        /** The suggestion as last heard. */
        @NonNull
        Suggestion suggestion;
        /** Its corners in the view as last heard. */
        final float[] target = new float[8];
        /** Its corners as drawn, easing after the target. */
        final float[] shown = new float[8];
        /**
         * The actions offered for it, asked for once, as it came into view: for text, once the
         * system has read it too.
         */
        @NonNull
        List<MenuItem> items;
        /** When it last moved more than a little, in uptime milliseconds. */
        long movedAt;

        Shown(@NonNull Suggestion suggestion, @NonNull List<MenuItem> items, long now) {
            this.suggestion = suggestion;
            this.items = items;
            System.arraycopy(suggestion.corners(), 0, target, 0, 8);
            System.arraycopy(target, 0, shown, 0, 8);
            movedAt = now;
        }
    }

    /** The display's density, for dp. */
    private final float mDensity;
    /** Draws the brackets and the buttons' rings. */
    private final LightLine mLine;
    /** The scrim's dark, which the buttons' pools take. */
    private final Scrim mScrim;
    /** Light through a pressed button. */
    private final LightWash mWash;
    /** The buttons beside what's offered. */
    private final ActionButtons mButtons;
    /** Reads the buttons out to accessibility services, and presses them for them. */
    private final ActionAccessibility mAccessibility;
    /** Every suggestion in view, by id, in the order first seen. */
    private final Map<Long, Shown> mInView = new HashMap<>();
    /** The order suggestions were first seen in. */
    private final List<Shown> mOrder = new ArrayList<>();
    /** What the buttons are out for: one suggestion and anything it lies on or that lies on it. */
    private final List<Shown> mSubject = new ArrayList<>();
    /** Which suggestion each button is for, in the buttons' order. */
    private final List<Suggestion> mOwners = new ArrayList<>();
    /** Every item the subject offers, in order, whether or not there's room for it. */
    private final List<MenuItem> mItems = new ArrayList<>();
    /** Whether what the buttons are out for needs working out again, as what's in view changed. */
    private boolean mSubjectStale;
    /** Which suggestion each of {@link #mItems} is for. */
    private final List<Suggestion> mItemOwners = new ArrayList<>();
    /** The system's pending intent for each of its items, for a press the app leaves. */
    private final Map<MenuItem, PendingIntent> mSystemIntents = new HashMap<>();
    /** The ids {@link #mSubject} holds, to tell when it changes. */
    private final List<Long> mSubjectIds = new ArrayList<>();
    /** The subject's corners as drawn, for each part of it; reused. */
    private final float[] mCorners = new float[8];
    /** The subject's bounds as drawn; reused. */
    private final RectF mBounds = new RectF();
    /** Where each run of bracket points ends. */
    private final int[] mRunEnds = new int[MAX_SUBJECTS * 4];
    /** Darkens under brackets, so their light reads on white paper. */
    private final Paint mShadePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The brackets the shade goes under; reused. */
    private final Path mShadePath = new Path();
    /** Looks again once what's offered would have held still long enough to settle. */
    private final Runnable mRedraw = this::invalidate;

    /** The CameraView this is in. */
    @Nullable
    private Host mHost;
    /** When the subject's brackets started growing, or -1 for no subject. */
    private long mLandedAt = -1;
    /** When the subject started clearing, or -1 while it stays. */
    private long mClearedAt = -1;
    /** The subject's bounds as last drawn, which a clearing subject goes back into. */
    private final RectF mLastBounds = new RectF();
    /** Whether the subject has ticked as it first settled. */
    private boolean mTicked;
    /** How opaque the actions were as their target last changed, against settled. */
    private float mPresenceFrom = SUBTLE;
    /** The opacity they ease to: 1 once steady, {@link #SUBTLE} while moving. */
    private float mPresenceTo = SUBTLE;
    /** When their target last changed. */
    private long mPresenceAt;
    /** The system's animator duration scale, as of the last thing that happened. */
    private float mScale = 1f;
    /** When the last frame was drawn, for easing after a moving suggestion. */
    private long mLastDrawAt;
    /** How far colours had flowed as the last change started, in cycles. */
    private float mFlowFrom;
    /** When the last change started the colours flowing. */
    private long mFlowStart;

    SuggestionHighlight(@NonNull Context context) {
        super(context);
        mDensity = context.getResources().getDisplayMetrics().density;
        Palette palette = new Palette(context);
        mLine = new LightLine(context, palette);
        mScrim = new Scrim(context);
        mWash = new LightWash(palette);
        mButtons = new ActionButtons(this);
        mShadePaint.setStyle(Paint.Style.STROKE);
        mShadePaint.setStrokeCap(Paint.Cap.ROUND);
        mShadePaint.setStrokeJoin(Paint.Join.ROUND);
        mShadePaint.setColor(Color.BLACK);
        mAccessibility = new ActionAccessibility();
        ViewCompat.setAccessibilityDelegate(this, mAccessibility);
    }

    /** Connects the highlight to the CameraView it is in. */
    void setHost(@Nullable Host host) {
        mHost = host;
    }

    /** Lets go of everything at once, as when the app stops offering actions. */
    void clear() {
        mSystemIntents.clear();
        mInView.clear();
        mOrder.clear();
        mSubject.clear();
        mSubjectIds.clear();
        mOwners.clear();
        mItems.clear();
        mItemOwners.clear();
        mButtons.clear();
        mLandedAt = -1;
        mClearedAt = -1;
        removeCallbacks(mRedraw);
        mAccessibility.invalidateRoot();
        invalidate();
    }

    /** Takes in what's in view now. */
    void onSuggestionsChanged(@NonNull List<Suggestion> suggestions) {
        long now = now();
        mScale = Motion.durationScale(getContext());
        List<Long> seen = new ArrayList<>(suggestions.size());
        for (Suggestion suggestion : suggestions) {
            seen.add(suggestion.getId());
            Shown shown = mInView.get(suggestion.getId());
            if (shown == null) {
                boolean readFirst = readsText(suggestion);
                shown = new Shown(suggestion, readFirst ? Collections.<MenuItem>emptyList()
                        : itemsFor(suggestion, null), now);
                mInView.put(suggestion.getId(), shown);
                mOrder.add(shown);
                if (readFirst && Build.VERSION.SDK_INT >= 28) {
                    readText(suggestion);
                }
                continue;
            }
            float[] corners = suggestion.corners();
            float size = Math.max(1f, Math.max(BarcodeGeometry.width(corners),
                    BarcodeGeometry.height(corners)));
            float still = Math.max(STILL * size,
                    STILL_IN_VIEW * Math.min(getWidth(), getHeight()));
            if (Math.hypot(centreX(corners) - centreX(shown.target),
                    centreY(corners) - centreY(shown.target)) > still) {
                shown.movedAt = now;
            }
            shown.suggestion = suggestion;
            System.arraycopy(corners, 0, shown.target, 0, 8);
        }
        for (Iterator<Shown> it = mOrder.iterator(); it.hasNext(); ) {
            Shown shown = it.next();
            if (!seen.contains(shown.suggestion.getId())) {
                it.remove();
                mInView.remove(shown.suggestion.getId());
                // A subject on its way back keeps its buttons' items until it has gone.
                if (!mSubject.contains(shown)) {
                    for (MenuItem item : shown.items) {
                        mSystemIntents.remove(item);
                    }
                }
            }
        }
        mSubjectStale = true;
        update(now);
        invalidate();
    }

    /**
     * A tap on the preview.
     *
     * @return whether it pressed one of the actions, so the preview should not focus there
     */
    boolean onTap(float x, float y) {
        if (mButtons.isEmpty() || mClearedAt >= 0) {
            return false;
        }
        long now = now();
        layoutButtons(now);
        int index = mButtons.actionAt(x, y);
        if (index < 0) {
            return false;
        }
        if (mButtons.getActions().get(index).item.isEnabled()) {
            press(index, x, y, now);
        }
        return true;
    }

    /** The system's pending intent for one of its items, or null for one of the app's. */
    @Nullable
    PendingIntent systemIntentFor(@NonNull MenuItem item) {
        return mSystemIntents.get(item);
    }

    /** What the buttons are out for, in order: the first is the one the others lie with. */
    @VisibleForTesting
    @NonNull
    List<Suggestion> getSubject() {
        List<Suggestion> subject = new ArrayList<>(mSubject.size());
        for (Shown shown : mSubject) {
            subject.add(shown.suggestion);
        }
        return subject;
    }

    /** The actions out now, in order. */
    @VisibleForTesting
    @NonNull
    List<ActionButtons.Action> getActions() {
        return mButtons.getActions();
    }

    /**
     * Lays the buttons out for now, and says where each is, x then y, and how far each has grown
     * out of the subject.
     */
    @VisibleForTesting
    void actionsAt(long now, @NonNull float[] centres, @NonNull float[] growth) {
        layoutButtons(now);
        mButtons.getLayout(centres, growth);
    }

    /** How opaque the actions are now, against settled. */
    @VisibleForTesting
    float presence(long now) {
        float t = Motion.elapsed(now, mPresenceAt, mScale);
        if (t >= ENDED) {
            return mPresenceTo;
        }
        return Motion.lerp(mPresenceFrom, mPresenceTo, 1f - (float) Math.exp(-t / SETTLE_MILLIS));
    }

    /** Whether the subject is clearing. */
    @VisibleForTesting
    boolean isClearing() {
        return mClearedAt >= 0;
    }

    /** Reads the buttons out to accessibility services. */
    @VisibleForTesting
    @NonNull
    ExploreByTouchHelper getAccessibility() {
        return mAccessibility;
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        mButtons.updateSafeArea();
        if (!mItems.isEmpty()) {
            // The room across the view changed, as when it is first laid out.
            setButtons();
            mAccessibility.invalidateRoot();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mLine.attach(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(mRedraw);
        super.onDetachedFromWindow();
    }

    @Override
    protected boolean dispatchHoverEvent(@NonNull MotionEvent event) {
        return mAccessibility.dispatchHoverEvent(event) || super.dispatchHoverEvent(event);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        long now = now();
        update(now);
        float sinceLast = mLastDrawAt == 0 ? ENDED : Motion.elapsed(now, mLastDrawAt, mScale);
        mLastDrawAt = now;
        if (mSubject.isEmpty() || mLandedAt < 0) {
            return;
        }
        mLine.beginFrame();
        float follow = sinceLast >= ENDED ? 1f : 1f - (float) Math.exp(-sinceLast / FOLLOW_MILLIS);
        boolean animating = false;
        for (Shown shown : mSubject) {
            animating |= follow(shown, follow);
        }
        float t = Motion.elapsed(now, mLandedAt, mScale);
        float letGo = letGo(now);
        float presence = presence(now);
        float opacity = (1f - letGo * letGo * letGo) * presence;
        boolean steady = isSteady(now);
        animating |= t < MORPH_MILLIS + MORPH_MILLIS || mClearedAt >= 0
                || Math.abs(presence - mPresenceTo) > 0.004f || !steady || isFlowing(now);
        float flow = flow(now);

        // Brackets on each part of the subject, light added to the picture, a shade under them.
        float pull = Motion.pull(t, letGo);
        float heat = mClearedAt >= 0 ? 0f : Math.max(Motion.bloom(t), settleBloom(now));
        float[] points = mLine.points();
        int count = 0;
        int runs = 0;
        if (opacity > 0.004f) {
            for (int s = 0; s < mSubject.size() && s < MAX_SUBJECTS; s++) {
                float[] quad = mSubject.get(s).shown;
                float size = Math.max(1f, Math.max(BarcodeGeometry.width(quad),
                        BarcodeGeometry.height(quad)));
                float seed = Math.min(1f, SEED_DP * mDensity / size);
                grow(quad, Motion.lerp(seed, 1f, pull), mCorners);
                int added = BarcodeGeometry.brackets(mCorners, ARM, MIN_ARM_DP * mDensity,
                        MAX_ARM_DP * mDensity, 1f, BEND_DP * mDensity, points, count);
                shade(canvas, count, opacity);
                look(count, added, opacity, heat, flow);
                for (int corner = 0; corner < 4; corner++) {
                    mRunEnds[runs++] = count + (corner + 1) * BarcodeGeometry.BRACKET_POINTS;
                }
                count += added;
            }
            if (runs > 0) {
                mLine.drawRuns(canvas, mRunEnds, runs, EDGE_DP * mDensity,
                        EDGE_GLOW_DP * mDensity, EDGE_GLOW_ALPHA * (1f + LANDING_GLOW * heat));
            }
        }

        animating |= layoutButtons(now);
        animating |= mButtons.draw(canvas, mLine, mWash, mScrim.dim(), now, mScale, flow,
                presence);
        if (animating && mScale > 0f) {
            ViewCompat.postInvalidateOnAnimation(this);
        }
    }

    /**
     * Whether a suggestion's actions wait for the system to read it: text, whose phone numbers,
     * addresses and the like the system offers its own actions on, from API 28.
     */
    private static boolean readsText(@NonNull Suggestion suggestion) {
        return Build.VERSION.SDK_INT >= 28 && suggestion.getKind() == Suggestion.TEXT
                && suggestion.getText() != null;
    }

    /**
     * Has the system read a text suggestion, then offers its actions on what it found, the app's
     * beside them.
     */
    @RequiresApi(28)
    private void readText(@NonNull Suggestion suggestion) {
        long id = suggestion.getId();
        SystemTextActions.findAsync(getContext(), suggestion.getText().getText(),
                true /* withActions */, links -> onTextRead(id, links));
    }

    /** Offers a text suggestion's actions, now that the system has read it. */
    @VisibleForTesting
    @RequiresApi(28)
    void onTextRead(long id, @NonNull List<SystemTextActions.Link> links) {
        Shown shown = mInView.get(id);
        if (shown == null) {
            // Gone from view before the system had read it.
            return;
        }
        shown.items = itemsFor(shown.suggestion, links);
        mSubjectStale = true;
        update(now());
        invalidate();
    }

    /**
     * Asks the app for a suggestion's actions, with the system's first: its likeliest action on
     * each thing it found in text, where it has read some.
     */
    @NonNull
    private List<MenuItem> itemsFor(@NonNull Suggestion suggestion,
            @Nullable List<SystemTextActions.Link> links) {
        if (mHost == null) {
            return Collections.emptyList();
        }
        Menu menu = mButtons.newMenu();
        if (links != null && Build.VERSION.SDK_INT >= 28) {
            for (SystemTextActions.Link link : links) {
                if (!link.actions.isEmpty()) {
                    SystemTextActions.add(menu, link.actions.get(0), link.icons.get(0),
                            mSystemIntents);
                }
            }
        }
        mHost.onCreateSuggestionActions(suggestion, menu);
        List<MenuItem> items = new ArrayList<>(menu.size());
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (item.isVisible() && item.getIcon() != null) {
                items.add(item);
            }
        }
        return items;
    }

    /**
     * Moves on: picks what the buttons are out for, starts clearing it when it has gone, and
     * notes when it settles.
     */
    private void update(long now) {
        if (mClearedAt >= 0) {
            if (letGo(now) < 1f) {
                return;
            }
            // Gone: whatever is in view now may have its turn.
            mSubject.clear();
            mSubjectIds.clear();
            mOwners.clear();
            mItems.clear();
            mItemOwners.clear();
            mButtons.clear();
            mLandedAt = -1;
            mClearedAt = -1;
            mSubjectStale = true;
            mAccessibility.invalidateRoot();
        }
        Shown lead = lead();
        if (mLandedAt >= 0 && (lead == null || !mSubjectIds.isEmpty()
                && !mInView.containsKey(mSubjectIds.get(0)))) {
            // What the buttons were out for has left view: they go back into it.
            mClearedAt = now;
            mAccessibility.invalidateRoot();
            return;
        }
        if (lead == null) {
            return;
        }
        if (mLandedAt >= 0 && lead.suggestion.getId() != mSubjectIds.get(0)) {
            // Something likelier came: the buttons out now go back first.
            mClearedAt = now;
            mAccessibility.invalidateRoot();
            return;
        }
        if (mSubjectStale) {
            // Worked out again only when what's in view changed, so a frame allocates nothing.
            mSubjectStale = false;
            pickSubject(lead, now);
        }
        float to = isSteady(now) ? 1f : SUBTLE;
        if (to != mPresenceTo) {
            startFlow(now);
            mPresenceFrom = presence(now);
            mPresenceTo = to;
            mPresenceAt = now;
        }
        if (to == 1f && !mTicked) {
            mTicked = true;
            Haptics.found(this);
        }
        if (!isSteady(now)) {
            // Looked at again once it would have settled, even if nothing else changes.
            removeCallbacks(mRedraw);
            postDelayed(mRedraw, STEADY_MILLIS);
        }
    }

    /**
     * Works out what the buttons are out for, the lead and whatever lies with it, and offers its
     * items, if that changed.
     */
    private void pickSubject(@NonNull Shown lead, long now) {
        List<Shown> subject = subjectOf(lead);
        List<Long> ids = new ArrayList<>(subject.size());
        for (Shown shown : subject) {
            ids.add(shown.suggestion.getId());
        }
        if (ids.equals(mSubjectIds)) {
            return;
        }
        boolean first = mLandedAt < 0;
        mSubject.clear();
        mSubject.addAll(subject);
        mSubjectIds.clear();
        mSubjectIds.addAll(ids);
        mItems.clear();
        mItemOwners.clear();
        for (Shown shown : subject) {
            for (MenuItem item : shown.items) {
                mItems.add(item);
                mItemOwners.add(shown.suggestion);
            }
        }
        setButtons();
        if (first) {
            mLandedAt = now;
            mTicked = false;
            mPresenceFrom = isSteady(now) ? 1f : SUBTLE;
            mPresenceTo = mPresenceFrom;
            mPresenceAt = now;
            startFlow(now);
        } else {
            // A part joined or left: the row grows out again from where it is.
            mLandedAt = now - Math.round(ARRIVAL * MORPH_MILLIS * mScale);
        }
        mAccessibility.invalidateRoot();
    }

    /** Offers the subject's items, as many as there's room for across the view. */
    private void setButtons() {
        mButtons.set(mItems);
        // ActionButtons drops the items it has no room for from the end, as the owners are.
        mOwners.clear();
        mOwners.addAll(mItemOwners.subList(0, Math.min(mButtons.size(), mItemOwners.size())));
    }

    /**
     * The suggestion the buttons should be out for: the first code with actions, else the first
     * text, else the first document; null if nothing in view has any.
     */
    @Nullable
    private Shown lead() {
        Shown best = null;
        for (Shown shown : mOrder) {
            if (shown.items.isEmpty()) {
                continue;
            }
            if (best == null || rank(shown.suggestion) < rank(best.suggestion)) {
                best = shown;
            }
        }
        return best;
    }

    /** How likely a suggestion's action is the one wanted: lower first. */
    private static int rank(@NonNull Suggestion suggestion) {
        switch (suggestion.getKind()) {
            case Suggestion.BARCODE:
                return 0;
            case Suggestion.DOCUMENT:
                return 2;
            default:
                return 1;
        }
    }

    /**
     * The lead and whatever lies with it: anything with actions whose middle is on it, or on
     * whose middle it lies, in order of rank.
     */
    @NonNull
    private List<Shown> subjectOf(@NonNull Shown lead) {
        List<Shown> subject = new ArrayList<>();
        subject.add(lead);
        for (Shown shown : mOrder) {
            if (shown == lead || shown.items.isEmpty() || subject.size() >= MAX_SUBJECTS) {
                continue;
            }
            if (BarcodeGeometry.distanceOutside(shown.target, centreX(lead.target),
                    centreY(lead.target)) <= 0f
                    || BarcodeGeometry.distanceOutside(lead.target, centreX(shown.target),
                    centreY(shown.target)) <= 0f) {
                subject.add(shown);
            }
        }
        Collections.sort(subject.subList(1, subject.size()),
                (a, b) -> Integer.compare(rank(a.suggestion), rank(b.suggestion)));
        return subject;
    }

    /** Whether every part of the subject has held still long enough. */
    private boolean isSteady(long now) {
        if (mScale <= 0f) {
            return true;
        }
        long moved = Long.MIN_VALUE;
        for (int i = 0; i < mSubject.size(); i++) {
            moved = Math.max(moved, mSubject.get(i).movedAt);
        }
        return moved == Long.MIN_VALUE || now - moved >= STEADY_MILLIS;
    }

    /** How strong the bloom of the actions settling is: once, as they first settle. */
    private float settleBloom(long now) {
        if (mPresenceTo < 1f || mPresenceFrom >= 1f) {
            return 0f;
        }
        return Motion.bloom(Motion.elapsed(now, mPresenceAt, mScale) + ARRIVAL * MORPH_MILLIS);
    }

    /** How far the subject has cleared, from 0 while it stays to 1 once gone. */
    private float letGo(long now) {
        return mClearedAt < 0 ? 0f
                : Math.min(1f, Motion.elapsed(now, mClearedAt, mScale) / CLEAR_MILLIS);
    }

    /**
     * Lays the buttons out for now, beside the subject's bounds as drawn, growing from when its
     * brackets land.
     *
     * @return whether any is still moving
     */
    private boolean layoutButtons(long now) {
        if (mButtons.isEmpty() || mLandedAt < 0) {
            return false;
        }
        if (mSubject.isEmpty()) {
            mBounds.set(mLastBounds);
        } else {
            quadBounds(mSubject.get(0).shown, mBounds);
            for (int s = 1; s < mSubject.size(); s++) {
                quadBounds(mSubject.get(s).shown, mLastBounds);
                mBounds.union(mLastBounds);
            }
            mLastBounds.set(mBounds);
        }
        float since = Motion.elapsed(now, mLandedAt, mScale) - ARRIVAL * MORPH_MILLIS;
        return mButtons.layout(mBounds, since, letGo(now));
    }

    /** Presses a button: light spreads through it from the tap, and the app hears of it. */
    private void press(int index, float x, float y, long now) {
        if (index >= mOwners.size()) {
            return;
        }
        MenuItem item = mButtons.press(index, x, y, now);
        invalidate();
        mAccessibility.sendEventForVirtualView(index, AccessibilityEvent.TYPE_VIEW_CLICKED);
        if (mHost != null) {
            mHost.onSuggestionActionClicked(mOwners.get(index), item);
        }
    }

    /**
     * Eases a suggestion's drawn corners after where it was last seen.
     *
     * @return whether it is still catching up
     */
    private static boolean follow(@NonNull Shown shown, float amount) {
        boolean moving = false;
        for (int i = 0; i < 8; i++) {
            float gap = shown.target[i] - shown.shown[i];
            shown.shown[i] += gap * amount;
            moving |= Math.abs(gap) > 0.5f;
        }
        return moving;
    }

    /**
     * Darkens softly under brackets laid out from point {@code from}: light added to white paper
     * would not show.
     */
    private void shade(@NonNull Canvas canvas, int from, float opacity) {
        float[] points = mLine.points();
        mShadePath.rewind();
        for (int corner = 0; corner < 4; corner++) {
            int start = from + corner * BarcodeGeometry.BRACKET_POINTS;
            mShadePath.moveTo(points[start * 2], points[start * 2 + 1]);
            for (int i = start + 1; i < start + BarcodeGeometry.BRACKET_POINTS; i++) {
                mShadePath.lineTo(points[i * 2], points[i * 2 + 1]);
            }
        }
        mShadePaint.setStrokeWidth(SHADE_EDGE_DP * mDensity);
        mShadePaint.setAlpha(Math.round(255 * SHADE_ALPHA * 0.4f * opacity));
        canvas.drawPath(mShadePath, mShadePaint);
        mShadePaint.setStrokeWidth(SHADE_DP * mDensity);
        mShadePaint.setAlpha(Math.round(255 * SHADE_ALPHA * opacity));
        canvas.drawPath(mShadePath, mShadePaint);
    }

    /** Sets how a run of bracket points looks: the settled edge, colours flowing along it. */
    private void look(int from, int count, float opacity, float heat, float flow) {
        float[] points = mLine.points();
        float[] widths = mLine.widths();
        float[] alphas = mLine.alphas();
        float[] heats = mLine.heats();
        float[] phases = mLine.phases();
        float cycle = LightLine.COLOR_CYCLE_DP * mDensity;
        float along = 0f;
        for (int i = from; i < from + count; i++) {
            if (i > from) {
                along += (float) Math.hypot(points[i * 2] - points[i * 2 - 2],
                        points[i * 2 + 1] - points[i * 2 - 1]);
            }
            widths[i] = 1f;
            alphas[i] = opacity;
            heats[i] = heat;
            phases[i] = along / cycle + flow;
        }
    }

    /** Starts the colours flowing again from where they are, as something changes. */
    private void startFlow(long now) {
        mFlowFrom = flow(now);
        mFlowStart = now;
    }

    /**
     * How far colours have flowed, in cycles: on at the live pace while the subject lands, and
     * for as long as it moves, then easing to a stop once it settles.
     */
    private float flow(long now) {
        if (mScale <= 0f) {
            return mFlowFrom;
        }
        float t = Motion.elapsed(now, mFlowStart, mScale);
        float live = mPresenceTo < 1f ? ENDED : ARRIVAL * MORPH_MILLIS;
        if (t <= live) {
            return mFlowFrom + FLOW_PER_SECOND * t / 1000f;
        }
        return Motion.settlingFlow(mFlowFrom + FLOW_PER_SECOND * live / 1000f, t - live);
    }

    /** Whether colours are still flowing. */
    private boolean isFlowing(long now) {
        return mScale > 0f && (mPresenceTo < 1f || Motion.elapsed(now, mFlowStart, mScale)
                < ARRIVAL * MORPH_MILLIS + 5 * SETTLE_MILLIS);
    }

    /** Scales a quad about its middle. */
    private static void grow(@NonNull float[] quad, float scale, @NonNull float[] out) {
        float x = centreX(quad);
        float y = centreY(quad);
        for (int i = 0; i < 4; i++) {
            out[i * 2] = x + (quad[i * 2] - x) * scale;
            out[i * 2 + 1] = y + (quad[i * 2 + 1] - y) * scale;
        }
    }

    private static void quadBounds(@NonNull float[] quad, @NonNull RectF out) {
        out.set(Math.min(Math.min(quad[0], quad[2]), Math.min(quad[4], quad[6])),
                Math.min(Math.min(quad[1], quad[3]), Math.min(quad[5], quad[7])),
                Math.max(Math.max(quad[0], quad[2]), Math.max(quad[4], quad[6])),
                Math.max(Math.max(quad[1], quad[3]), Math.max(quad[5], quad[7])));
    }

    private static float centreX(@NonNull float[] quad) {
        return (quad[0] + quad[2] + quad[4] + quad[6]) / 4f;
    }

    private static float centreY(@NonNull float[] quad) {
        return (quad[1] + quad[3] + quad[5] + quad[7]) / 4f;
    }

    private static long now() {
        return AnimationUtils.currentAnimationTimeMillis();
    }

    /**
     * Each action as a button of its own, named by its item, that a screen reader can find by
     * touch and press.
     */
    private final class ActionAccessibility extends ExploreByTouchHelper {
        ActionAccessibility() {
            super(SuggestionHighlight.this);
        }

        @Override
        protected int getVirtualViewAt(float x, float y) {
            if (mButtons.isEmpty() || mClearedAt >= 0) {
                return INVALID_ID;
            }
            layoutButtons(now());
            int index = mButtons.actionAt(x, y);
            return index >= 0 ? index : INVALID_ID;
        }

        @Override
        protected void getVisibleVirtualViews(@NonNull List<Integer> virtualViewIds) {
            if (mClearedAt >= 0) {
                return;
            }
            for (int i = 0; i < mButtons.size(); i++) {
                virtualViewIds.add(i);
            }
        }

        @Override
        protected void onPopulateNodeForVirtualView(int virtualViewId,
                @NonNull AccessibilityNodeInfoCompat node) {
            layoutButtons(now());
            mButtons.populateNode(virtualViewId, node);
        }

        @Override
        protected boolean onPerformActionForVirtualView(int virtualViewId, int action,
                @Nullable Bundle arguments) {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK || mClearedAt >= 0
                    || virtualViewId < 0 || virtualViewId >= mButtons.size()
                    || !mButtons.getActions().get(virtualViewId).item.isEnabled()) {
                return false;
            }
            long now = now();
            layoutButtons(now);
            press(virtualViewId, mButtons.targetX(virtualViewId),
                    mButtons.targetY(virtualViewId), now);
            return true;
        }
    }
}
