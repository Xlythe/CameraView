package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.xlythe.view.camera.text.TextRecognizer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A text client is built off the caller's thread, which may be the main one, and declines at once
 * only where ML Kit was never initialised.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class TextClientTest {
    /** The builds asked for, held back until a test runs them. */
    private final List<Runnable> builds = new ArrayList<>();

    @Before
    public void setUp() {
        MlKitForTests.bringUp();
        TextClient.setBuilder(builds::add);
    }

    @After
    public void tearDown() {
        TextClient.setBuilder(Runnable::run);
        MlKitForTests.takeDown();
    }

    /** Where nothing initialised ML Kit the caller hears at once, and nothing is built. */
    @Test
    public void declinesAtOnceWithoutMlKit() {
        MlKitForTests.takeDown();

        assertThrows(IllegalStateException.class,
                () -> new TextClient(TextRecognizer.SCRIPT_LATIN));
        assertTrue(builds.isEmpty());
    }

    @Test
    public void builtOffTheCallersThread() {
        TextClient client = new TextClient(TextRecognizer.SCRIPT_LATIN);

        assertNull("nothing is built on the caller's thread", client.reader());
        assertEquals(1, builds.size());
        runBuilds();
        assertNotNull(client.reader());

        client.close();
        assertNull(client.reader());
    }

    /** What waits on the build runs after it, as a picture's read does. */
    @Test
    public void whatWaitsOnTheBuildRunsAfterIt() {
        TextClient client = new TextClient(TextRecognizer.SCRIPT_LATIN);
        AtomicReference<TextReader> seen = new AtomicReference<>();

        client.whenBuilt(() -> seen.set(client.reader()));
        runBuilds();

        assertNotNull(seen.get());
        client.close();
    }

    /** A client closed while it is built is closed as it is, and never handed out. */
    @Test
    public void closedWhileBuilding() {
        TextClient client = new TextClient(TextRecognizer.SCRIPT_LATIN);

        client.close();
        runBuilds();

        assertNull(client.reader());
        assertNull(client.awaitReader());
    }

    /** A client that cannot be built hands out no reader, and nothing waits on it forever. */
    @Test
    public void aClientThatCannotBeBuilt() {
        // The app left this script's model out, so its options cannot be loaded.
        TextClient client = new TextClient(TextRecognizer.SCRIPT_KOREAN);

        runBuilds();

        assertNull(client.awaitReader());
    }

    /** A frame's thread waits for the build, and reads once it ends. */
    @Test
    public void aWorkerWaitsForTheBuild() throws Exception {
        TextClient client = new TextClient(TextRecognizer.SCRIPT_LATIN);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<TextReader> waited = worker.submit(client::awaitReader);

            assertThrows("waits while the client is built", TimeoutException.class,
                    () -> waited.get(100, TimeUnit.MILLISECONDS));
            runBuilds();
            assertNotNull(waited.get(5, TimeUnit.SECONDS));
        } finally {
            worker.shutdown();
            client.close();
        }
    }

    /** A wait that is interrupted gives up, and keeps the interrupt for its thread. */
    @Test
    public void anInterruptedWaitGivesUp() {
        TextClient client = new TextClient(TextRecognizer.SCRIPT_LATIN);

        Thread.currentThread().interrupt();

        assertNull(client.awaitReader());
        assertTrue(Thread.interrupted());
        runBuilds();
        client.close();
    }

    /** Runs the builds asked for, and what they queue in turn, in order. */
    private void runBuilds() {
        while (!builds.isEmpty()) {
            builds.remove(0).run();
        }
    }
}
