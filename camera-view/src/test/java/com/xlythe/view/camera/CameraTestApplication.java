package com.xlythe.view.camera;

import android.app.Application;

import com.xlythe.view.camera.legacy.LegacyCameraCloser;
import com.xlythe.view.camera.shadow.TestShadows;
import com.xlythe.view.camera.x.CameraXModule;

/**
 * The application every Robolectric test here runs in, named in robolectric.properties.
 *
 * <p>Robolectric starts each test with a fresh camera service, but a view an earlier test left
 * open still has its camera by every measure the library can take: nothing ever told it the
 * camera went. So the process-wide record of open cameras starts afresh with each test, as it
 * does with each process.</p>
 *
 * <p>Sounds load, text clients are built, and old-API cameras are released on a thread of their
 * own in an app. Here they run on the test's thread, as they ran before they moved, so that a
 * test hears each sound as it plays, finds each camera released as it closes, and nothing lands
 * in the next test. Their own tests hold them back to show they wait.</p>
 */
public class CameraTestApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        // Robolectric makes an application for each test and calls none of our shadows'
        // resetters: without this, a test starts with whatever the last test on its SDK left in
        // them, whichever class that was.
        TestShadows.resetAll();
        OpenCameras.resetForTesting();
        // What CameraX was found to share lives for the process, which is the sandbox here.
        CameraXModule.resetSharedStreamsForTesting();
        CameraSounds.setLoader(Runnable::run);
        TextClient.setBuilder(Runnable::run);
        LegacyCameraCloser.setReleaser(Runnable::run);
    }
}
