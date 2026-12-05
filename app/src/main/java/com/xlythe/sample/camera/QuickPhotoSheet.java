package com.xlythe.sample.camera;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.xlythe.view.camera.CameraView;
import com.xlythe.view.camera.CaptureResult;

import java.io.File;

/**
 * A messaging app's quick photo: a sheet with the camera, which hands one picture back to the
 * chat that opened it, as {@link #RESULT_PICTURE} with the file's path under {@link #EXTRA_FILE}.
 *
 * <p>This is CameraView on its own, without CameraFragment: it opens with the sheet and closes
 * with it, and the chat asks for the camera before opening it. After the shutter the picture
 * shows in the preview, to send or take again; it goes to a file in the app's cache, not the
 * gallery, since it's the chat's to keep.</p>
 */
public class QuickPhotoSheet extends BottomSheetDialogFragment {
    /** The fragment result a sent picture comes back as. */
    static final String RESULT_PICTURE = "quick_photo";

    /** The sent picture's path, in {@link #RESULT_PICTURE}. */
    static final String EXTRA_FILE = "file";

    /** The camera, held while the view exists. */
    private CameraView mCameraView;

    /** Takes the picture. */
    private View mShutter;

    /** Sends the picture; shown while a picture waits. */
    private View mSend;

    /** Throws the picture away to take another; shown while a picture waits. */
    private View mRetake;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.sheet_quick_photo, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        mCameraView = view.findViewById(R.id.camera);
        mShutter = view.findViewById(R.id.shutter);
        mSend = view.findViewById(R.id.send);
        mRetake = view.findViewById(R.id.retake);

        // The picture shows in the preview until it's sent or taken again.
        mCameraView.setImageConfirmationEnabled(true);
        mCameraView.setOnImageCapturedListener(new CameraView.OnImageCapturedListener() {
            @Override
            public void onImageConfirmation() {
                showWaiting(true);
            }
        });
        mShutter.setOnClickListener(v -> takePicture());
        mSend.setOnClickListener(v -> mCameraView.confirmPicture());
        mRetake.setOnClickListener(v -> {
            mCameraView.rejectPicture();
            showWaiting(false);
        });
        view.findViewById(R.id.close).setOnClickListener(v -> dismiss());
        view.findViewById(R.id.flip).setOnClickListener(v -> mCameraView.toggleCamera());
        showWaiting(false);
    }

    @Override
    public void onStart() {
        super.onStart();
        // The chat asked for the camera before opening the sheet, but it can be revoked while the
        // app is in the background.
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            mCameraView.open();
        } else {
            dismiss();
        }
    }

    @Override
    public void onStop() {
        mCameraView.close();
        super.onStop();
    }

    /** Takes the picture into the cache, and hands it to the chat once it's sent. */
    @MainThread
    private void takePicture() {
        File file = new File(requireContext().getCacheDir(),
                "quick-photo-" + System.currentTimeMillis() + ".jpg");
        mCameraView.takePicture(file, result -> {
            if (result instanceof CaptureResult.Success) {
                Bundle picture = new Bundle();
                picture.putString(EXTRA_FILE, file.getAbsolutePath());
                getParentFragmentManager().setFragmentResult(RESULT_PICTURE, picture);
                dismiss();
            } else if (getView() != null) {
                // Taken again, or failed: back to the shutter.
                showWaiting(false);
            }
        });
    }

    /** Shows send and retake while a picture waits, and the shutter otherwise. */
    @MainThread
    private void showWaiting(boolean waiting) {
        mShutter.setVisibility(waiting ? View.INVISIBLE : View.VISIBLE);
        mSend.setVisibility(waiting ? View.VISIBLE : View.GONE);
        mRetake.setVisibility(waiting ? View.VISIBLE : View.GONE);
    }
}
