package com.xlythe.view.camera;

import android.app.Application;

/**
 * The application every Robolectric test here runs in, named in robolectric.properties.
 *
 * <p>Robolectric starts each test with a fresh camera service, but a view an earlier test left
 * open still has its camera by every measure the library can take: nothing ever told it the
 * camera went. So the process-wide record of open cameras starts afresh with each test, as it
 * does with each process.</p>
 */
public class CameraTestApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        OpenCameras.resetForTesting();
    }
}
