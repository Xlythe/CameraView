package com.xlythe.view.camera.test;

/**
 * Holds the back camera from a process of its own, as {@link CameraHolderActivity} does, in a
 * window that can be seen through.
 *
 * <p>The activity behind it is paused but stays started, as one beside another app in split
 * screen does, so CameraX, which asks only for a started host, asks while the camera is held. The
 * camera service ranks this process, in front, above that one, as long as that one isn't the
 * process running the test, which it ranks as high as the one in front.</p>
 */
public final class SeeThroughCameraHolderActivity extends CameraHolderActivity {
}
