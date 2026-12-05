package com.xlythe.sample.camera;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.widget.NestedScrollView;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * A messaging app's conversation, with a camera button that takes a quick photo in a sheet
 * ({@link QuickPhotoSheet}) and sends it into the conversation. The rest is scenery: a few
 * messages, and a box to type more.
 */
public class ChatFragment extends Fragment {
    /** Saved-state key for the messages sent, each text or a picture's path. */
    private static final String EXTRA_SENT = "sent";

    /** Marks a sent message that's a picture's path rather than text. */
    private static final String PICTURE = "picture:";

    /** The quick photo sheet's tag. */
    private static final String TAG_QUICK_PHOTO = "quick_photo";

    /** Makes a sent picture's thumbnail off the main thread. */
    private static final Executor THUMBNAILS = Executors.newSingleThreadExecutor();

    /** Brings a thumbnail back to the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** Asks for the camera, then opens the sheet. A photo needs no microphone. */
    private final ActivityResultLauncher<String> mCameraPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) {
                    openQuickPhoto();
                }
            });

    /** What's been sent, in order, so it survives a rotation. */
    private final ArrayList<String> mSent = new ArrayList<>();

    /** The conversation's bubbles. */
    private LinearLayout mMessages;

    /** Scrolls the conversation to its latest message. */
    private NestedScrollView mScroll;

    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_chat, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        mMessages = view.findViewById(R.id.messages);
        mScroll = view.findViewById(R.id.chat_scroll);
        EditText message = view.findViewById(R.id.message);
        view.findViewById(R.id.send_message).setOnClickListener(v -> {
            if (!TextUtils.isEmpty(message.getText())) {
                send(message.getText().toString());
                message.setText(null);
            }
        });
        view.findViewById(R.id.quick_photo).setOnClickListener(v -> {
            if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) {
                openQuickPhoto();
            } else {
                mCameraPermission.launch(Manifest.permission.CAMERA);
            }
        });
        // The sheet hands back the picture it took, once it's sent.
        getChildFragmentManager().setFragmentResultListener(QuickPhotoSheet.RESULT_PICTURE,
                getViewLifecycleOwner(), (key, result) -> send(PICTURE
                        + result.getString(QuickPhotoSheet.EXTRA_FILE)));

        if (savedInstanceState != null) {
            ArrayList<String> sent = savedInstanceState.getStringArrayList(EXTRA_SENT);
            if (sent != null) {
                for (String each : sent) {
                    send(each);
                }
            }
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putStringArrayList(EXTRA_SENT, mSent);
    }

    @MainThread
    private void openQuickPhoto() {
        if (getChildFragmentManager().findFragmentByTag(TAG_QUICK_PHOTO) == null) {
            new QuickPhotoSheet().show(getChildFragmentManager(), TAG_QUICK_PHOTO);
        }
    }

    /** Adds a sent message to the conversation: text, or a picture to open in the viewer. */
    @MainThread
    private void send(@NonNull String message) {
        mSent.add(message);
        LayoutInflater inflater = getLayoutInflater();
        if (message.startsWith(PICTURE)) {
            File file = new File(message.substring(PICTURE.length()));
            ImageView bubble = (ImageView) inflater.inflate(
                    R.layout.chat_picture, mMessages, false);
            Uri uri = Uri.fromFile(file);
            bubble.setOnClickListener(v -> NavHostFragment.findNavController(this)
                    .navigate(R.id.viewer_fragment, ViewerFragment.arguments(uri)));
            mMessages.addView(bubble);
            Context context = requireContext().getApplicationContext();
            int size = getResources().getDimensionPixelSize(R.dimen.chat_picture_width);
            THUMBNAILS.execute(() -> {
                Bitmap picture = Thumbnails.load(context, uri, size);
                mHandler.post(() -> bubble.setImageBitmap(picture));
            });
        } else {
            TextView bubble = (TextView) inflater.inflate(R.layout.chat_sent, mMessages, false);
            bubble.setText(message);
            mMessages.addView(bubble);
        }
        mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
    }
}
