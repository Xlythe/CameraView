package com.xlythe.view.camera.jxl;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.xlythe.view.camera.viewer.MediaView;

/** Hosts a MediaView, as an app's gallery would, for the device tests to show pictures in. */
public class JxlTestActivity extends Activity {
    /** The view the tests show pictures in. */
    private MediaView mMediaView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        mMediaView = new MediaView(this);
        root.addView(mMediaView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    /** The view the tests show pictures in. */
    MediaView getMediaView() {
        return mMediaView;
    }
}
