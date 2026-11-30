package com.xlythe.view.camera.text;

import android.content.Context;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Draws {@link TranslatedText} over whatever its text was recognised in: the camera preview, or a
 * picture. Each block is filled with the colour around it and the app's text is drawn in it, so
 * the picture reads in another language, Google Lens style.
 *
 * <p>Give it text in its own coordinates. Text from
 * {@link com.xlythe.view.camera.CameraView#enterTextRecognizer} is in the camera view's, so lay
 * this over the camera view at the same size; text from a picture is in the picture's pixels, so
 * map it with {@link TranslatedText#transform} to where the picture is shown. It draws only the
 * app's text and takes no touches, so a {@link TextSelectionView} or the preview beneath still
 * gets them. Accessibility services read the app's text.</p>
 */
public class TranslatedTextView extends View {
    /** The text drawn, or null for none. */
    @Nullable private TranslatedText mText;

    public TranslatedTextView(@NonNull Context context) {
        this(context, null);
    }

    public TranslatedTextView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TranslatedTextView(@NonNull Context context, @Nullable AttributeSet attrs,
            int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    /** The text to draw, in this view's coordinates, or null for none. */
    @MainThread
    public void setText(@Nullable TranslatedText text) {
        mText = text;
        invalidate();
    }

    /** The text being drawn, or null. */
    @MainThread
    @Nullable
    public TranslatedText getText() {
        return mText;
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        TranslatedText text = mText;
        if (text != null) {
            text.draw(canvas);
        }
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(@NonNull AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        TranslatedText text = mText;
        if (text != null && !text.isEmpty()) {
            // The app's own text, which reads as the picture now does.
            info.setText(text.getText());
        }
    }
}
