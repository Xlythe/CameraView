package com.xlythe.sample.camera;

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

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.widget.NestedScrollView;
import androidx.fragment.app.Fragment;
import androidx.navigation.fragment.NavHostFragment;

import java.util.ArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * A messaging app's conversation. The camera button opens the camera in place of the keyboard,
 * at its height, as messaging apps do ({@link ChatCameraFragment}); a photo or video sent from it
 * goes into the conversation. Tapping the message box brings the keyboard back, and back closes
 * the camera. The rest is scenery: a few messages, and a box to type more.
 */
public class ChatFragment extends Fragment {
    /** Saved-state key for the messages sent, each text or a capture's uri. */
    private static final String EXTRA_SENT = "sent";

    /** Marks a sent message that's a photo's uri rather than text. */
    private static final String PHOTO = "photo:";

    /** Marks a sent message that's a video's uri rather than text. */
    private static final String VIDEO = "video:";

    /** Makes a sent capture's thumbnail off the main thread. */
    private static final Executor THUMBNAILS = Executors.newSingleThreadExecutor();

    /** Brings a thumbnail back to the main thread. */
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** Closes the camera on back, while it's open. */
    private final OnBackPressedCallback mCloseCamera = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            closeCamera();
        }
    };

    /** What's been sent, in order, kept while the viewer is on top and saved for a rotation. */
    private final ArrayList<String> mSent = new ArrayList<>();

    /** The keyboard's height above the navigation bar, as it last opened, or 0 until it has. */
    private int mKeyboardHeight;

    /** How far the keyboard reaches up the window, navigation bar included, or 0 while it's shut. */
    private int mKeyboardInset;

    /** The navigation bar's height, which the chat keeps clear of itself. */
    private int mNavigationBar;

    /** Whether the keyboard was open at the last insets, so only its opening closes the camera. */
    private boolean mKeyboardOpen;

    /** The conversation's bubbles. */
    private LinearLayout mMessages;

    /** Scrolls the conversation to its latest message. */
    private NestedScrollView mScroll;

    /** The message box. */
    private EditText mMessage;

    /** Opens the camera; lit while it's open. */
    private View mOpenCamera;

    /** Where the camera opens, in place of the keyboard. */
    private View mPanel;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            ArrayList<String> sent = savedInstanceState.getStringArrayList(EXTRA_SENT);
            if (sent != null) {
                mSent.addAll(sent);
            }
        }
    }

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
        mMessage = view.findViewById(R.id.message);
        mOpenCamera = view.findViewById(R.id.open_camera);
        mPanel = view.findViewById(R.id.panel);

        view.findViewById(R.id.send_message).setOnClickListener(v -> {
            if (!TextUtils.isEmpty(mMessage.getText())) {
                send(mMessage.getText().toString());
                mMessage.setText(null);
            }
        });
        mOpenCamera.setVisibility(requireContext().getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ? View.VISIBLE : View.GONE);
        mOpenCamera.setOnClickListener(v -> openCamera());
        requireActivity().getOnBackPressedDispatcher()
                .addCallback(getViewLifecycleOwner(), mCloseCamera);
        // The camera hands back each capture once it's sent.
        getChildFragmentManager().setFragmentResultListener(ChatCameraFragment.RESULT_CAPTURE,
                getViewLifecycleOwner(), (key, result) -> send(
                        (result.getBoolean(ChatCameraFragment.EXTRA_VIDEO) ? VIDEO : PHOTO)
                                + result.getString(ChatCameraFragment.EXTRA_URI)));

        // The keyboard draws over the window, so the chat makes room for it and learns its
        // height for the camera. A tap on the box brings the keyboard back, which takes the
        // camera's place.
        ViewCompat.setOnApplyWindowInsetsListener(view, (v, insets) -> {
            mKeyboardInset = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            mNavigationBar = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            int keyboard = mKeyboardInset - mNavigationBar;
            if (keyboard > 0) {
                mKeyboardHeight = keyboard;
                if (!mKeyboardOpen) {
                    closeCamera();
                }
            }
            mKeyboardOpen = keyboard > 0;
            fitToInsets();
            return insets;
        });

        // The camera comes back by itself, after a rotation or the viewer; the panel shows it.
        showPanel(getChildFragmentManager().findFragmentById(R.id.panel) != null);
        for (String message : mSent) {
            addBubble(message);
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putStringArrayList(EXTRA_SENT, mSent);
    }

    /** Puts the camera where the keyboard was, at the keyboard's height. */
    @MainThread
    private void openCamera() {
        mMessage.clearFocus();
        WindowCompat.getInsetsController(requireActivity().getWindow(), mMessage)
                .hide(WindowInsetsCompat.Type.ime());
        showPanel(true);
        if (getChildFragmentManager().findFragmentById(R.id.panel) == null) {
            getChildFragmentManager().beginTransaction()
                    .replace(R.id.panel, new ChatCameraFragment())
                    .commit();
        }
    }

    /** Closes the camera, if it's open. */
    @MainThread
    private void closeCamera() {
        Fragment camera = getChildFragmentManager().findFragmentById(R.id.panel);
        if (camera != null) {
            getChildFragmentManager().beginTransaction().remove(camera).commit();
        }
        showPanel(false);
    }

    /** Shows the camera's panel or hides it, with the button and back to match. */
    @MainThread
    private void showPanel(boolean shown) {
        mPanel.setVisibility(shown ? View.VISIBLE : View.GONE);
        mOpenCamera.setActivated(shown);
        mCloseCamera.setEnabled(shown);
        fitToInsets();
    }

    /**
     * Keeps the box clear of the keyboard, or of the navigation bar while it's shut. The camera
     * takes the keyboard's room at once, rather than after the keyboard has gone, and reaches
     * under the navigation bar as the keyboard does.
     */
    @MainThread
    private void fitToInsets() {
        boolean cameraOpen = mPanel.getVisibility() == View.VISIBLE;
        requireView().setPadding(0, 0, 0,
                cameraOpen ? 0 : Math.max(mKeyboardInset, mNavigationBar));
        int keyboard = mKeyboardHeight > 0 ? mKeyboardHeight
                : getResources().getDimensionPixelSize(R.dimen.chat_panel_height);
        mPanel.getLayoutParams().height = keyboard + mNavigationBar;
        mPanel.requestLayout();
    }

    /** Sends a message: text, or a capture's uri marked {@link #PHOTO} or {@link #VIDEO}. */
    @MainThread
    private void send(@NonNull String message) {
        mSent.add(message);
        addBubble(message);
    }

    /** Adds a sent message's bubble to the conversation; a capture's opens in the viewer. */
    @MainThread
    private void addBubble(@NonNull String message) {
        LayoutInflater inflater = getLayoutInflater();
        if (message.startsWith(PHOTO) || message.startsWith(VIDEO)) {
            boolean video = message.startsWith(VIDEO);
            Uri uri = Uri.parse(message.substring((video ? VIDEO : PHOTO).length()));
            View bubble = inflater.inflate(video ? R.layout.chat_video : R.layout.chat_picture,
                    mMessages, false);
            ImageView thumbnail = video ? bubble.findViewById(R.id.thumbnail) : (ImageView) bubble;
            bubble.setOnClickListener(v -> NavHostFragment.findNavController(this)
                    .navigate(R.id.viewer_fragment, ViewerFragment.arguments(uri)));
            mMessages.addView(bubble);
            Context context = requireContext().getApplicationContext();
            // The longer side, so the thumbnail fills the bubble without being stretched.
            int size = getResources().getDimensionPixelSize(R.dimen.chat_picture_height);
            THUMBNAILS.execute(() -> {
                Bitmap picture = Thumbnails.load(context, uri, size);
                mHandler.post(() -> thumbnail.setImageBitmap(picture));
            });
        } else {
            TextView bubble = (TextView) inflater.inflate(R.layout.chat_sent, mMessages, false);
            bubble.setText(message);
            mMessages.addView(bubble);
        }
        mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
    }
}
