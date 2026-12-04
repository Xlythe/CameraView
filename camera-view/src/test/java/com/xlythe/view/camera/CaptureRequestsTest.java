package com.xlythe.view.camera;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;

/** Each result a backend reports reaches the request it answers. */
public class CaptureRequestsTest {
    private final CaptureRequests requests = new CaptureRequests();
    private final File first = new File("first.jpg");
    private final File second = new File("second.jpg");

    /** A success names its file, which finds its request whatever order they finish in. */
    @Test
    public void aSuccessFindsItsRequestByFile() {
        CaptureRequests.Request a = begun(first);
        CaptureRequests.Request b = begun(second);

        assertSame(b, requests.remove(second));
        assertSame(a, requests.remove(first));
        assertNull("each is reported once", requests.remove(first));
        assertTrue(requests.isEmpty());
    }

    /**
     * A failure during the call that asked for a picture is that picture's, though an older one
     * is still being taken: it is the camera refusing the new one.
     */
    @Test
    public void aFailureDuringTheCallIsTheNewRequests() {
        CaptureRequests.Request a = begun(first);
        CaptureRequests.Request b = requests.begin(second, null);

        assertSame(b, requests.removeFailed());
        requests.end(b);
        assertSame("the older one is still waiting", a, requests.find(first));
    }

    /** A failure after the calls have returned is the oldest request still under way. */
    @Test
    public void aLaterFailureIsTheOldestRequests() {
        CaptureRequests.Request a = begun(first);
        CaptureRequests.Request b = begun(second);

        assertSame(a, requests.removeFailed());
        assertSame(b, requests.removeFailed());
        assertNull("a failure with nothing waiting belongs to no request",
                requests.removeFailed());
    }

    /** A capture showing for confirmation is done with the camera, so no failure is its. */
    @Test
    public void aCaptureAwaitingConfirmationIsNotFailedByTheCamera() {
        CaptureRequests.Request a = begun(first);
        a.mAwaitingConfirmation = true;
        CaptureRequests.Request b = begun(second);

        assertSame(b, requests.removeFailed());
        assertNull(requests.removeFailed());
        assertSame("it waits for the confirmation", a, requests.remove(first));
    }

    /** Asks for a capture and returns from the call into the backend. */
    private CaptureRequests.Request begun(File file) {
        CaptureRequests.Request request = requests.begin(file, null);
        requests.end(request);
        return request;
    }
}
