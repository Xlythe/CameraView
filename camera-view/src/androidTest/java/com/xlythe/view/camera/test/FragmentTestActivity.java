package com.xlythe.view.camera.test;

import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;

import androidx.annotation.Nullable;
import androidx.fragment.app.FragmentActivity;

/** Hosts a {@link TestCameraFragment}, as an app's activity hosts its CameraFragment. */
public final class FragmentTestActivity extends FragmentActivity {
    /** The tag the fragment is added under. */
    static final String FRAGMENT_TAG = "camera";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .add(android.R.id.content, new TestCameraFragment(), FRAGMENT_TAG)
                    .commitNow();
        }
    }

    /** The fragment it hosts. */
    TestCameraFragment getFragment() {
        return (TestCameraFragment) getSupportFragmentManager().findFragmentByTag(FRAGMENT_TAG);
    }
}
