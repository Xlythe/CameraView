package com.xlythe.view.camera.ui;

import static com.xlythe.view.camera.ui.LightLine.EDGE_DP;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_ALPHA;
import static com.xlythe.view.camera.ui.LightLine.EDGE_GLOW_DP;
import static com.xlythe.view.camera.ui.Motion.ENDED;
import static com.xlythe.view.camera.ui.Motion.MORPH_MILLIS;
import static com.xlythe.view.camera.ui.Motion.RIPPLE_MILLIS;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.Menu;
import android.view.MenuItem;
import android.view.SoundEffectConstants;
import android.view.View;
import android.widget.Button;
import android.widget.PopupMenu;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;
import androidx.annotation.UiThread;
import androidx.annotation.VisibleForTesting;
import androidx.core.graphics.Insets;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The round buttons drawn beside a subject for the app's actions on it, such as a chosen
 * barcode's: each one of the app's menu items, drawn as a pool of the scrim's dark under the
 * item's icon, ringed with the settled edge's light. They grow out of the subject's nearest edge
 * one after another as it lands, and go back into it as it clears. {@link ActionLayout} places
 * them, as a text selection's toolbar is placed.
 *
 * <p>The view that owns them says where the subject is and how far it has landed or cleared;
 * this lays the buttons out, draws them, finds the one a tap lands on, and describes each for
 * accessibility services.</p>
 *
 * @hide
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
@UiThread
public final class ActionButtons {
    /** The most actions offered beside a subject. */
    public static final int MAX_ACTIONS = 6;
    /** How wide a button is, in dp. */
    public static final float SIZE_DP = 40f;
    /** The space between two buttons, in dp. */
    public static final float GAP_DP = 12f;
    /** The space between the subject and its buttons, in dp. */
    public static final float MARGIN_DP = 16f;
    /** The space kept between the buttons and the edges of the view and the screen, in dp. */
    public static final float INSET_DP = 16f;
    /** How long after one button starts growing out of the subject the next one does, in ms. */
    public static final long STAGGER_MILLIS = 50;
    /** How wide a button's icon is, in dp. */
    public static final float ICON_DP = 24f;
    /** How far from a button's middle a tap still presses it, in dp: a 48 dp target. */
    public static final float TOUCH_DP = 24f;
    /** How opaque a disabled action's icon and light are, as a disabled control's are. */
    public static final float DISABLED_ALPHA = 0.38f;
    /** How grown and opaque a button must be before a tap presses it. */
    public static final float PRESSABLE = 0.5f;
    /** How many pieces each button's ring of light is drawn in. */
    public static final int RING_POINTS = 32;
    /** How much brighter a ring's glow is as its button lands. */
    private static final float LANDING_GLOW = 0.6f;
    /** The share of the pull over which a button fades in. */
    private static final float FADE_IN = 0.12f;
    /** An icon's state while its action can be pressed. */
    private static final int[] ENABLED_STATE = {android.R.attr.state_enabled};
    /** An icon's state while its action cannot. */
    private static final int[] DISABLED_STATE = {};

    /** An action offered beside the subject: one of the app's menu items. */
    public static final class Action {
        /** The app's item. */
        @NonNull
        public final MenuItem item;
        /** Its icon, tinted for the button. */
        @NonNull
        public final Drawable icon;

        Action(@NonNull MenuItem item, @NonNull Drawable icon) {
            this.item = item;
            this.icon = icon;
        }
    }

    /** The view the buttons are drawn in. */
    private final View mView;
    /** The display's density, for dp. */
    private final float mDensity;
    /** The actions offered, in order; empty unless the app offers some. */
    private final List<Action> mActions = new ArrayList<>();
    /** Where each button is, x then y, as last laid out. */
    private final float[] mAt = new float[MAX_ACTIONS * 2];
    /** How far each button has grown out of the subject, as last laid out. */
    private final float[] mGrowth = new float[MAX_ACTIONS];
    /** How opaque each button is, as last laid out. */
    private final float[] mOpacity = new float[MAX_ACTIONS];
    /** Where each button goes once it is out, x then y, as last laid out. */
    private final float[] mTargets = new float[MAX_ACTIONS * 2];
    /** Where the buttons may go: the view, less the system's bars over it and a margin. */
    private final RectF mSafe = new RectF();
    /** Where the view is in its window; reused. */
    private final int[] mInWindow = new int[2];
    /** Fills each button with a pool of the scrim's dark, so its icon reads. */
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** A button's round shape, for the light through it; reused. */
    private final Path mPath = new Path();
    /** Where each ring's run of points ends; reused. */
    private final int[] mRunEnds = new int[MAX_ACTIONS];
    /** Where a button is, for its accessibility node; reused. */
    private final Rect mNodeBounds = new Rect();

    /** Which side of the subject the buttons are on, as last laid out. */
    @ActionLayout.Side
    private int mSide = ActionLayout.ABOVE;
    /** How long since the subject landed as of the last layout, in scaled ms. */
    private float mSince = -ENDED;
    /** The button last pressed, or -1. */
    private int mPressed = -1;
    /** When it was pressed. */
    private long mPressedAt;
    /** Where it was pressed, across. */
    private float mPressedX;
    /** Where it was pressed, down. */
    private float mPressedY;

    public ActionButtons(@NonNull View view) {
        mView = view;
        mDensity = view.getResources().getDisplayMetrics().density;
        mPaint.setColor(Color.BLACK);
    }

    /**
     * A menu for the app to fill: the platform's own, so an app fills it as it fills any other,
     * in code or from a menu resource through a MenuInflater, with each item's icon, title and
     * intent.
     */
    @NonNull
    public Menu newMenu() {
        return new PopupMenu(mView.getContext(), mView).getMenu();
    }

    /** Offers a menu's items, as {@link #set(List)} does. */
    public void set(@NonNull Menu menu) {
        List<MenuItem> items = new ArrayList<>(menu.size());
        for (int i = 0; i < menu.size(); i++) {
            items.add(menu.getItem(i));
        }
        set(items);
    }

    /**
     * Offers these items, in order: those with an icon that are visible, as many as fit in a row
     * across the safe area, and no more than {@link #MAX_ACTIONS}. The library draws no text, so
     * an item without an icon has nothing to show.
     */
    public void set(@NonNull List<MenuItem> items) {
        mActions.clear();
        mPressed = -1;
        updateSafeArea();
        int room = Math.min(MAX_ACTIONS, ActionLayout.fit(mSafe.width(), SIZE_DP * mDensity,
                GAP_DP * mDensity));
        for (int i = 0; i < items.size() && mActions.size() < room; i++) {
            MenuItem item = items.get(i);
            Drawable icon = item.getIcon();
            if (!item.isVisible() || icon == null) {
                continue;
            }
            icon = DrawableCompat.wrap(icon.mutate());
            ColorStateList tint = Build.VERSION.SDK_INT >= 26 ? item.getIconTintList() : null;
            // White on the button's dark pool unless the item names its own tint, and how it
            // tints: an app's own icon keeps its colours with a mode that leaves them.
            DrawableCompat.setTintList(icon,
                    tint != null ? tint : ColorStateList.valueOf(Color.WHITE));
            if (Build.VERSION.SDK_INT >= 26 && item.getIconTintMode() != null) {
                DrawableCompat.setTintMode(icon, item.getIconTintMode());
            }
            icon.setState(item.isEnabled() ? ENABLED_STATE : DISABLED_STATE);
            mActions.add(new Action(item, icon));
        }
    }

    /** Lets go of every action. */
    public void clear() {
        mActions.clear();
        mPressed = -1;
    }

    /** The actions offered, in order. */
    @NonNull
    public List<Action> getActions() {
        return Collections.unmodifiableList(mActions);
    }

    /** How many actions are offered. */
    public int size() {
        return mActions.size();
    }

    /** Whether no action is offered. */
    public boolean isEmpty() {
        return mActions.isEmpty();
    }

    /**
     * Where buttons may go: the view, less the system's bars and cutouts where they lie over it,
     * and a margin inside that.
     */
    public void updateSafeArea() {
        mSafe.set(0, 0, mView.getWidth(), mView.getHeight());
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(mView);
        View root = mView.getRootView();
        if (insets != null && root != null) {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            mView.getLocationInWindow(mInWindow);
            mSafe.left = Math.max(mSafe.left, bars.left - mInWindow[0]);
            mSafe.top = Math.max(mSafe.top, bars.top - mInWindow[1]);
            mSafe.right = Math.min(mSafe.right, root.getWidth() - bars.right - mInWindow[0]);
            mSafe.bottom = Math.min(mSafe.bottom, root.getHeight() - bars.bottom - mInWindow[1]);
        }
        float inset = INSET_DP * mDensity;
        mSafe.inset(inset, inset);
    }

    /** Where buttons may go, as {@link #updateSafeArea} last found. */
    @NonNull
    public RectF getSafeArea() {
        return mSafe;
    }

    /**
     * Lays the buttons out for now: each grows out of the subject's edge nearest where it goes,
     * one after another from the moment the subject lands, and goes back into it as it clears.
     *
     * @param subject the subject's bounds as drawn
     * @param since how long since the subject landed, in milliseconds scaled by the animator
     *     duration scale; negative before it has
     * @param letGo how far the subject has cleared, from 0 while it stays to 1 once it has gone
     * @return whether any button is still moving
     */
    public boolean layout(@NonNull RectF subject, float since, float letGo) {
        int count = mActions.size();
        mSince = since;
        if (count == 0) {
            return false;
        }
        mSide = ActionLayout.place(subject, mSafe, count, SIZE_DP * mDensity, GAP_DP * mDensity,
                MARGIN_DP * mDensity,
                ViewCompat.getLayoutDirection(mView) == ViewCompat.LAYOUT_DIRECTION_RTL,
                mTargets);
        boolean moving = letGo > 0f && letGo < 1f;
        for (int i = 0; i < count; i++) {
            float t = since - i * STAGGER_MILLIS;
            float growth = t <= 0f ? 0f : Motion.pull(t, letGo);
            float opacity = Motion.smoothstep(0f, FADE_IN * MORPH_MILLIS, t)
                    * (1f - letGo * letGo * letGo);
            moving |= t < MORPH_MILLIS;
            float x = mTargets[i * 2];
            float y = mTargets[i * 2 + 1];
            float fromX = Math.max(subject.left, Math.min(subject.right, x));
            float fromY = Math.max(subject.top, Math.min(subject.bottom, y));
            mAt[i * 2] = Motion.lerp(fromX, x, growth);
            mAt[i * 2 + 1] = Motion.lerp(fromY, y, growth);
            mGrowth[i] = growth;
            mOpacity[i] = opacity;
        }
        return moving;
    }

    /** Which side of the subject the buttons are on, as last laid out. */
    @ActionLayout.Side
    public int getSide() {
        return mSide;
    }

    /**
     * Where each button is, x then y, and how far each has grown out of the subject, as last laid
     * out.
     */
    @VisibleForTesting
    public void getLayout(@NonNull float[] centres, @NonNull float[] growth) {
        System.arraycopy(mAt, 0, centres, 0, mActions.size() * 2);
        System.arraycopy(mGrowth, 0, growth, 0, mActions.size());
    }

    /**
     * The button a tap lands on, as last laid out, if it is out far enough to take it; else -1.
     * A disabled one takes the tap too, so that it doesn't fall through to what is behind it.
     */
    public int actionAt(float x, float y) {
        float reach = TOUCH_DP * mDensity;
        float radius = SIZE_DP * mDensity / 2f;
        for (int i = 0; i < mActions.size(); i++) {
            if (mGrowth[i] < PRESSABLE || mOpacity[i] < PRESSABLE) {
                continue;
            }
            float within = Math.max(reach, radius * mGrowth[i]);
            if (Math.hypot(x - mAt[i * 2], y - mAt[i * 2 + 1]) <= within) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Presses a button: light spreads through it from the tap, with a click. The caller tells the
     * app.
     *
     * @return the item pressed
     */
    @NonNull
    public MenuItem press(int index, float x, float y, long now) {
        mPressed = index;
        mPressedAt = now;
        mPressedX = x;
        mPressedY = y;
        mView.invalidate();
        mView.playSoundEffect(SoundEffectConstants.CLICK);
        return mActions.get(index).item;
    }

    /** Where a button goes once it is out, across, as last laid out. */
    public float targetX(int index) {
        return mTargets[index * 2];
    }

    /** Where a button goes once it is out, down, as last laid out. */
    public float targetY(int index) {
        return mTargets[index * 2 + 1];
    }

    /**
     * Describes a button to accessibility services: named by its item's content description, or
     * else its title, where it is once out, which is where a screen reader's user will find it.
     */
    public void populateNode(int index, @NonNull AccessibilityNodeInfoCompat node) {
        if (index < 0 || index >= mActions.size()) {
            // Gone since the service last looked; a node still needs somewhere to be.
            node.setContentDescription("");
            mNodeBounds.set(0, 0, 1, 1);
            node.setBoundsInParent(mNodeBounds);
            return;
        }
        MenuItem item = mActions.get(index).item;
        CharSequence description = Build.VERSION.SDK_INT >= 26
                ? item.getContentDescription() : null;
        node.setContentDescription(description != null ? description : item.getTitle());
        node.setClassName(Button.class.getName());
        node.setEnabled(item.isEnabled());
        if (item.isEnabled()) {
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
        }
        float radius = Math.max(TOUCH_DP, SIZE_DP / 2f) * mDensity;
        float x = mTargets[index * 2];
        float y = mTargets[index * 2 + 1];
        mNodeBounds.set(Math.round(x - radius), Math.round(y - radius), Math.round(x + radius),
                Math.round(y + radius));
        node.setBoundsInParent(mNodeBounds);
    }

    /**
     * Draws the buttons as last laid out: each a pool of the scrim's dark, its icon, and a ring
     * of the subject's light round it, flaring as it lands and when it is pressed.
     *
     * @param line draws the rings
     * @param wash draws the light through a pressed button
     * @param dim how dark the scrim is at its fullest, which the pools take
     * @param scale the animator duration scale
     * @param flow how far the colours have flowed, in cycles
     * @param opacity how opaque the whole row is, on top of each button's own
     * @return whether any button is still moving
     */
    public boolean draw(@NonNull Canvas canvas, @NonNull LightLine line, @NonNull LightWash wash,
            float dim, long now, float scale, float flow, float opacity) {
        int count = mActions.size();
        if (count == 0 || opacity <= 0.004f) {
            return false;
        }
        boolean moving = false;
        float radius = SIZE_DP * mDensity / 2f;
        float iconRadius = ICON_DP * mDensity / 2f;
        float cycle = LightLine.COLOR_CYCLE_DP * mDensity;
        float pitch = (SIZE_DP + GAP_DP) * mDensity;
        float pressedFor = mPressed >= 0 ? Motion.elapsed(now, mPressedAt, scale) : ENDED;
        line.ensureCapacity(MAX_ACTIONS * (RING_POINTS + 1));
        float[] points = line.points();
        float[] widths = line.widths();
        float[] alphas = line.alphas();
        float[] heats = line.heats();
        float[] phases = line.phases();
        int at = 0;
        int runs = 0;
        float landing = 0f;
        for (int i = 0; i < count; i++) {
            float shown = mOpacity[i] * opacity;
            if (shown <= 0.004f) {
                continue;
            }
            Action action = mActions.get(i);
            float enabled = action.item.isEnabled() ? 1f : DISABLED_ALPHA;
            float growth = Math.max(0f, mGrowth[i]);
            float x = mAt[i * 2];
            float y = mAt[i * 2 + 1];
            float r = radius * growth;
            mPaint.setAlpha(Math.round(255 * dim * shown));
            canvas.drawCircle(x, y, r, mPaint);
            int half = Math.round(iconRadius * growth);
            int cx = Math.round(x);
            int cy = Math.round(y);
            action.icon.setBounds(cx - half, cy - half, cx + half, cy + half);
            action.icon.setAlpha(Math.round(255 * shown * enabled));
            action.icon.draw(canvas);
            float heat = Motion.bloom(mSince - i * STAGGER_MILLIS);
            if (i == mPressed && pressedFor < RIPPLE_MILLIS) {
                // Light spreads through it from the tap, and its ring flares as it does.
                float u = pressedFor / RIPPLE_MILLIS;
                mPath.rewind();
                mPath.addCircle(x, y, r, Path.Direction.CW);
                wash.drawRing(canvas, mPath, mPressedX, mPressedY,
                        Motion.easeOut(u) * 2f * radius, 1f - u);
                heat = Math.max(heat, 1f - u);
                moving = true;
            }
            landing = Math.max(landing, heat);
            for (int k = 0; k <= RING_POINTS; k++) {
                double angle = 2 * Math.PI * k / RING_POINTS - Math.PI / 2;
                points[at * 2] = x + r * (float) Math.cos(angle);
                points[at * 2 + 1] = y + r * (float) Math.sin(angle);
                widths[at] = 1f;
                alphas[at] = shown * enabled;
                heats[at] = heat;
                // Colours run on from one button to the next, as they do round a subject.
                phases[at] = (i * pitch + r * (float) (angle + Math.PI / 2)) / cycle + flow;
                at++;
            }
            mRunEnds[runs++] = at;
        }
        if (runs > 0) {
            line.drawRuns(canvas, mRunEnds, runs, EDGE_DP * mDensity, EDGE_GLOW_DP * mDensity,
                    EDGE_GLOW_ALPHA * (1f + LANDING_GLOW * landing));
        }
        return moving;
    }
}
