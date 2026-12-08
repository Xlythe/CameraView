package com.xlythe.view.camera.test;

import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.xlythe.fragment.camera.CameraFragment;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.R;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A CameraFragment with the layout an app gives it, built in code: the camera and its capture
 * button, and the permission prompt with its button. It counts what it is told.
 */
public final class TestCameraFragment extends CameraFragment {
    /** Counted down once the camera opens. */
    final CountDownLatch opened = new CountDownLatch(1);
    /** How many times the camera closed. */
    final AtomicInteger closes = new AtomicInteger();
    /** How many recordings a hold started. */
    final AtomicInteger recordStarts = new AtomicInteger();
    /** How many permission results came back, and the last one's permissions. */
    final AtomicInteger permissionResults = new AtomicInteger();
    final AtomicReference<String[]> lastResultPermissions = new AtomicReference<>();
    /** Counted down once a video is filed in the gallery, and where. */
    final CountDownLatch videoSaved = new CountDownLatch(1);
    final AtomicReference<Uri> savedVideo = new AtomicReference<>();
    /** How many captures failed. */
    final AtomicInteger failures = new AtomicInteger();
    /** How many pictures the capture button took. */
    final AtomicInteger pictures = new AtomicInteger();
    /** Counted down once a picture is filed in the gallery, and where. */
    final CountDownLatch imageSaved = new CountDownLatch(1);
    final AtomicReference<Uri> savedImage = new AtomicReference<>();

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        FrameLayout root = new FrameLayout(inflater.getContext());
        FrameLayout holder = new FrameLayout(inflater.getContext());
        holder.setId(R.id.layout_camera);
        CameraView camera = new CameraView(inflater.getContext());
        camera.setId(R.id.camera);
        holder.addView(camera, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Button capture = new Button(inflater.getContext());
        capture.setId(R.id.capture);
        holder.addView(capture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL));
        root.addView(holder);
        FrameLayout prompt = new FrameLayout(inflater.getContext());
        prompt.setId(R.id.layout_permissions);
        Button request = new Button(inflater.getContext());
        request.setId(R.id.request_permissions);
        prompt.addView(request);
        root.addView(prompt);
        return root;
    }

    @Override
    public void onCameraOpened() {
        opened.countDown();
    }

    @Override
    public void onCameraClosed() {
        closes.incrementAndGet();
    }

    @Override
    protected void onRecordStart() {
        recordStarts.incrementAndGet();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
            @NonNull int[] grantResults) {
        lastResultPermissions.set(permissions);
        permissionResults.incrementAndGet();
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    }

    @Override
    protected void onTakePicture() {
        pictures.incrementAndGet();
    }

    @Override
    public void onImageSaved(@NonNull Uri uri) {
        savedImage.set(uri);
        imageSaved.countDown();
    }

    @Override
    public void onVideoSaved(@NonNull Uri uri) {
        savedVideo.set(uri);
        videoSaved.countDown();
    }

    @Override
    public void onFailure() {
        failures.incrementAndGet();
    }
}
