package com.xlythe.view.camera.edit;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;

/** Object selectors for tests outside this package, with no segmentation model behind them. */
public final class ObjectSelectorForTests {
    private ObjectSelectorForTests() {}

    /** A selector whose model finds nothing, so a loop selects what it encloses. */
    @NonNull
    public static ObjectSelector blank(@NonNull Bitmap picture) {
        return new ObjectSelector(picture, new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap ignored) {
                return new ObjectSelector.Grid(new float[] {0f}, 1, 1);
            }

            @Override
            public void close() {}
        });
    }
}
