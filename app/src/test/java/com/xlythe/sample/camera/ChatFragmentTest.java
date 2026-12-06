package com.xlythe.sample.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/**
 * The chat's camera opens in place of the keyboard, at its height, and closes for the keyboard or
 * on back; what it sends becomes a bubble that opens the viewer.
 */
@RunWith(RobolectricTestRunner.class)
@Config(minSdk = 33)
public class ChatFragmentTest {
    /** The bubbles the conversation starts with. */
    private static final int SEEDED = 3;

    /** The sample, on the chat. */
    private ActivityController<MainActivity> mController;

    @Before
    public void openTheChat() {
        mController = Robolectric.buildActivity(MainActivity.class).setup();
        navController().navigate(R.id.chat_fragment);
        ShadowLooper.idleMainLooper();
    }

    @After
    public void closeTheSample() {
        mController.pause().stop().destroy();
    }

    @Test
    public void theCameraOpensInThePanelAndBackClosesIt() {
        view(R.id.open_camera).performClick();
        ShadowLooper.idleMainLooper();
        assertCameraOpen(true);

        mController.get().getOnBackPressedDispatcher().onBackPressed();
        ShadowLooper.idleMainLooper();
        assertCameraOpen(false);
        assertEquals(R.id.chat_fragment, currentDestination());
    }

    @Test
    public void theKeyboardTakesTheCamerasPlace() {
        view(R.id.open_camera).performClick();
        ShadowLooper.idleMainLooper();
        View chat = chat().requireView();
        ViewCompat.dispatchApplyWindowInsets(chat, insets(900, 60));
        ShadowLooper.idleMainLooper();
        assertCameraOpen(false);
        assertEquals(900, chat.getPaddingBottom());
    }

    @Test
    public void theChatMakesRoomForTheKeyboardAndTheCameraTakesItsPlace() {
        View chat = chat().requireView();
        ViewCompat.dispatchApplyWindowInsets(chat, insets(0, 60));
        assertEquals(60, chat.getPaddingBottom());
        ViewCompat.dispatchApplyWindowInsets(chat, insets(900, 60));
        assertEquals(900, chat.getPaddingBottom());

        // The camera takes the keyboard's room at once, under the navigation bar as the keyboard
        // was, and stays as the keyboard goes; its camera and controls stay above the bar.
        view(R.id.open_camera).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(0, chat.getPaddingBottom());
        ViewCompat.dispatchApplyWindowInsets(chat, insets(0, 60));
        ShadowLooper.idleMainLooper();
        assertCameraOpen(true);
        assertEquals(0, chat.getPaddingBottom());
        assertEquals(840 + 60, view(R.id.panel).getLayoutParams().height);
        Fragment camera = chat().getChildFragmentManager().findFragmentById(R.id.panel);
        assertEquals(60, camera.requireView().getPaddingBottom());

        // Closed, the box sits on the navigation bar again.
        mController.get().getOnBackPressedDispatcher().onBackPressed();
        ShadowLooper.idleMainLooper();
        assertEquals(60, chat.getPaddingBottom());
    }

    @Test
    public void aSentPhotoAndVideoBecomeBubblesThatOpenTheViewerAndStay() {
        view(R.id.open_camera).performClick();
        ShadowLooper.idleMainLooper();
        send("content://media/external/images/media/1", false);
        send("content://media/external/video/media/2", true);

        ViewGroup messages = (ViewGroup) view(R.id.messages);
        assertEquals(SEEDED + 2, messages.getChildCount());
        View photo = messages.getChildAt(SEEDED);
        View video = messages.getChildAt(SEEDED + 1);
        assertTrue(photo instanceof ImageView);
        assertNotNull(video.findViewById(R.id.thumbnail));

        video.performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(R.id.viewer_fragment, currentDestination());

        // Back from the viewer, the conversation and the open camera are as they were.
        navController().popBackStack();
        ShadowLooper.idleMainLooper();
        assertEquals(SEEDED + 2, ((ViewGroup) view(R.id.messages)).getChildCount());
        assertCameraOpen(true);
    }

    @Test
    public void whatWasSentAndTheOpenCameraSurviveARotation() {
        view(R.id.open_camera).performClick();
        ShadowLooper.idleMainLooper();
        send("content://media/external/images/media/1", false);

        mController.recreate();
        ShadowLooper.idleMainLooper();
        assertCameraOpen(true);
        assertEquals(SEEDED + 1, ((ViewGroup) view(R.id.messages)).getChildCount());
    }

    /** Hands the chat a capture, as its camera does once one is sent. */
    private void send(String uri, boolean video) {
        Bundle capture = new Bundle();
        capture.putString(ChatCameraFragment.EXTRA_URI, uri);
        capture.putBoolean(ChatCameraFragment.EXTRA_VIDEO, video);
        chat().getChildFragmentManager()
                .setFragmentResult(ChatCameraFragment.RESULT_CAPTURE, capture);
        ShadowLooper.idleMainLooper();
    }

    private void assertCameraOpen(boolean open) {
        Fragment camera = chat().getChildFragmentManager().findFragmentById(R.id.panel);
        if (open) {
            assertTrue(camera instanceof ChatCameraFragment);
        } else {
            assertNull(camera);
        }
        assertEquals(open ? View.VISIBLE : View.GONE, view(R.id.panel).getVisibility());
        assertEquals(open, view(R.id.open_camera).isActivated());
    }

    /** A keyboard this tall over a navigation bar this tall, in pixels. */
    private static WindowInsetsCompat insets(int keyboard, int navigationBar) {
        return new WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, keyboard))
                .setInsets(WindowInsetsCompat.Type.navigationBars(),
                        Insets.of(0, 0, 0, navigationBar))
                .build();
    }

    private View view(int id) {
        return chat().requireView().findViewById(id);
    }

    private ChatFragment chat() {
        Fragment fragment = host().getChildFragmentManager().getPrimaryNavigationFragment();
        assertTrue(String.valueOf(fragment), fragment instanceof ChatFragment);
        return (ChatFragment) fragment;
    }

    private NavHostFragment host() {
        NavHostFragment host = (NavHostFragment) mController.get().getSupportFragmentManager()
                .findFragmentById(R.id.nav_host_fragment);
        assertNotNull(host);
        return host;
    }

    private NavController navController() {
        return host().getNavController();
    }

    private int currentDestination() {
        assertNotNull(navController().getCurrentDestination());
        return navController().getCurrentDestination().getId();
    }
}
