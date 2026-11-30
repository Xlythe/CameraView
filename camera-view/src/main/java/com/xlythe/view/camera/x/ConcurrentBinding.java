package com.xlythe.view.camera.x;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ConcurrentCamera;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.lifecycle.LifecycleOwner;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Binds the cameras of two CameraXModules in the one call CameraX streams two cameras through.
 *
 * <p>CameraX binds concurrent cameras together or not at all: once two are bound it refuses to
 * bind or unbind either alone until everything is unbound. So two views streaming side by side
 * each keep what they last asked for here, and whichever binds, both are unbound and bound again
 * as one. The other view is handed its new camera.</p>
 */
@MainThread
final class ConcurrentBinding {
    /** A module binding through here. */
    interface Member {
        /** The lifecycle the member's camera is bound to. */
        @NonNull
        LifecycleOwner lifecycleOwner();

        /** Takes the camera a bind on another member's behalf made for this one. */
        void onRebound(@NonNull Camera camera);

        /**
         * Whether the member still has its camera. One that closed, failed or left the screen
         * without saying so is left out of the next bind.
         */
        boolean holdsCamera();
    }

    /** What a member last asked to have bound. */
    private static final class Request {
        /** Which camera. */
        final CameraSelector mSelector;
        /** What to bind to it. */
        final UseCaseGroup mGroup;

        Request(@NonNull CameraSelector selector, @NonNull UseCaseGroup group) {
            mSelector = selector;
            mGroup = group;
        }
    }

    /** Every member and its request, in the order they joined. */
    private static final Map<Member, Request> sMembers = new LinkedHashMap<>();

    /** Whether CameraX has cameras bound together, which only unbinding everything ends. */
    private static boolean sBoundTogether;

    private ConcurrentBinding() {}

    /** Whether a member's camera is bound through here. */
    static boolean isMember(@NonNull Member member) {
        return sMembers.containsKey(member);
    }

    /**
     * Binds a member's use cases beside every other member's, as one concurrent bind.
     *
     * @return the member's camera
     * @throws IllegalArgumentException or IllegalStateException or UnsupportedOperationException
     *     when CameraX will not bind them together, by which point everything is unbound
     */
    @NonNull
    static Camera bind(@NonNull ProcessCameraProvider provider, @NonNull Member member,
            @NonNull CameraSelector selector, @NonNull UseCaseGroup group) {
        for (Iterator<Member> each = sMembers.keySet().iterator(); each.hasNext(); ) {
            Member other = each.next();
            if (other != member && !other.holdsCamera()) {
                each.remove();
            }
        }
        sMembers.put(member, new Request(selector, group));
        List<Member> members = new ArrayList<>(sMembers.keySet());
        if (members.size() < 2) {
            if (sBoundTogether) {
                // A member that went without a word left its camera bound beside this one.
                provider.unbindAll();
                sBoundTogether = false;
            }
            // The first of two, binding its use cases for company before the second arrives:
            // alone, as CameraX binds one camera, until the second binds both.
            return provider.bindToLifecycle(member.lifecycleOwner(), selector, group);
        }
        List<ConcurrentCamera.SingleCameraConfig> configs = new ArrayList<>();
        for (Member each : members) {
            Request request = sMembers.get(each);
            configs.add(new ConcurrentCamera.SingleCameraConfig(
                    request.mSelector, request.mGroup, each.lifecycleOwner()));
        }
        provider.unbindAll();
        sBoundTogether = false;
        List<Camera> cameras = provider.bindToLifecycle(configs).getCameras();
        sBoundTogether = true;
        Camera mine = null;
        for (int i = 0; i < members.size() && i < cameras.size(); i++) {
            if (members.get(i) == member) {
                mine = cameras.get(i);
            } else {
                members.get(i).onRebound(cameras.get(i));
            }
        }
        if (mine == null) {
            throw new IllegalStateException("CameraX bound no camera for this view");
        }
        return mine;
    }

    /**
     * Lets a member go, unbinding everything, since CameraX unbinds nothing less while two
     * cameras are bound. Each member left has to bind again.
     */
    static void leave(@NonNull ProcessCameraProvider provider, @NonNull Member member) {
        if (sMembers.remove(member) == null) {
            return;
        }
        provider.unbindAll();
        sBoundTogether = false;
    }

    /**
     * Ends binding together, once a member has no company left: unbinds everything if cameras
     * are still bound together, which a member that went without leaving leaves behind, and
     * forgets every member.
     */
    static void dissolve(@Nullable ProcessCameraProvider provider) {
        sMembers.clear();
        if (sBoundTogether && provider != null) {
            provider.unbindAll();
        }
        sBoundTogether = false;
    }

    /** Forgets a member without unbinding anything, once it is the only one left. */
    static void forget(@NonNull Member member) {
        sMembers.remove(member);
    }

    /** Forgets every member, for tests. */
    @VisibleForTesting
    static void resetForTesting() {
        sMembers.clear();
        sBoundTogether = false;
    }
}
