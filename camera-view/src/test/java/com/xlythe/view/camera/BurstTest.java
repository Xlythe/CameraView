package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import androidx.annotation.NonNull;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * What a burst hands out and when it is over, apart from any camera.
 *
 * <p>Every backend keeps a different number of pictures in flight, so the property that matters
 * is the accounting: every file handed out is reported once, the end waits for the last of them,
 * and the app hears it exactly once whatever the camera does.</p>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class BurstTest {
    private File directory;
    private final Heard heard = new Heard();

    /** Everything the callback heard, in order. */
    private static final class Heard implements Burst.Callback {
        final List<File> pictures = new ArrayList<>();
        int finishes;

        @Override
        public void onPictureTaken(@NonNull File file) {
            pictures.add(file);
        }

        @Override
        public void onBurstFinished() {
            finishes++;
        }
    }

    @Before
    public void setUp() {
        directory = new File(RuntimeEnvironment.getApplication().getCacheDir(), "burst-test");
        assertTrue(directory.isDirectory() || directory.mkdirs());
    }

    @Test
    public void filesAreNamedForTheBurstAndTheirPlaceInIt() {
        Burst burst = new Burst(directory, "2026-11-26-10-00-00-000", 3, heard);

        assertEquals(new File(directory, "2026-11-26-10-00-00-000_001.jpg"), burst.nextFile());
        assertEquals(new File(directory, "2026-11-26-10-00-00-000_002.jpg"), burst.nextFile());
    }

    @Test
    public void noMoreFilesAreHandedOutPastTheCount() {
        Burst burst = new Burst(directory, "count", 2, heard);

        assertNotNull(burst.nextFile());
        assertFalse(burst.isEnded());
        assertNotNull(burst.nextFile());

        assertTrue("the last file ends the burst", burst.isEnded());
        assertNull(burst.nextFile());
    }

    @Test
    public void picturesAskedForBeforeTheEndStillLand() throws IOException {
        Burst burst = new Burst(directory, "end", 10, heard);
        File first = write(burst.nextFile());
        File second = write(burst.nextFile());

        burst.end();
        assertNull("an ended burst hands out nothing more", burst.nextFile());
        assertFalse("but it is not over while two pictures are owed", burst.isFinished());

        burst.onPictureTaken(first);
        assertFalse(burst.isFinished());
        burst.onPictureTaken(second);

        assertTrue(burst.isFinished());
        assertEquals(List.of(first, second), heard.pictures);
        assertEquals("the end is reported once", 1, heard.finishes);
    }

    @Test
    public void endingWithNothingOwedFinishesAtOnce() {
        Burst burst = new Burst(directory, "idle", 3, heard);

        burst.end();

        assertTrue(burst.isFinished());
        assertEquals(1, heard.finishes);
        burst.end();
        assertEquals("ending twice reports once", 1, heard.finishes);
    }

    @Test
    public void aFailureEndsTheBurstAndLeavesNoFile() throws IOException {
        Burst burst = new Burst(directory, "fail", 10, heard);
        File failed = write(burst.nextFile());
        File landing = write(burst.nextFile());

        burst.onPictureFailed(failed);

        assertFalse("a failed picture leaves nothing behind", failed.exists());
        assertTrue("and ends the burst", burst.isEnded());
        assertNull(burst.nextFile());
        assertFalse("the picture still in flight is waited for", burst.isFinished());

        burst.onPictureTaken(landing);
        assertTrue(burst.isFinished());
        assertEquals(List.of(landing), heard.pictures);
    }

    @Test
    public void whatTheBackendUndoesRunsOnceTheBurstFinishes() throws IOException {
        Burst burst = new Burst(directory, "cleanup", 1, heard);
        int[] runs = {0};
        burst.whenFinished(() -> runs[0]++);
        File only = write(burst.nextFile());

        assertEquals("not while a picture is owed", 0, runs[0]);
        burst.onPictureTaken(only);
        assertEquals(1, runs[0]);

        burst.whenFinished(() -> runs[0]++);
        assertEquals("and at once if it already has", 2, runs[0]);
    }

    @Test
    public void aCameraThatStopsAnsweringFinishesTheBurst() throws IOException {
        Burst burst = new Burst(directory, "stall", 10, heard);
        File late = burst.nextFile();
        assertNotNull(late);

        ShadowLooper.idleMainLooper(Burst.STALL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);

        assertTrue("a burst does not wait forever", burst.isFinished());
        assertEquals(1, heard.finishes);

        write(late);
        burst.onPictureTaken(late);
        assertTrue("a picture landing after the app heard the count is not kept",
                heard.pictures.isEmpty());
        assertFalse(late.exists());
    }

    @Test
    public void eachPictureRestartsTheWait() throws IOException {
        Burst burst = new Burst(directory, "slow", 10, heard);
        File first = write(burst.nextFile());
        burst.nextFile();

        ShadowLooper.idleMainLooper(Burst.STALL_TIMEOUT_MILLIS - 1, TimeUnit.MILLISECONDS);
        burst.onPictureTaken(first);
        ShadowLooper.idleMainLooper(Burst.STALL_TIMEOUT_MILLIS - 1, TimeUnit.MILLISECONDS);

        assertFalse("a slow camera that is still answering is waited for", burst.isFinished());
    }

    @Test
    public void aBurstTakesAtLeastOnePicture() {
        try {
            new Burst(directory, "none", 0, heard);
            fail("expected a count of zero to be refused");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    @Test
    public void picturesAreSavedInTheOrderTheyWereTaken() throws Exception {
        Burst burst = new Burst(directory, "order", 3, heard);
        List<Integer> order = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
            int index = i;
            burst.getExecutor().execute(() -> {
                synchronized (order) {
                    order.add(index);
                }
                done.countDown();
            });
        }

        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(0, 1, 2), order);
    }

    @Test
    public void eachPictureIsFinishedBeforeItIsReportedInTheOrderTaken() throws Exception {
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        Burst burst = new Burst(directory, "finish", 2, new Burst.Callback() {
            @Override
            public void onPictureTaken(@NonNull File file) {
                events.add("reported " + file.getName());
            }

            @Override
            public void onBurstFinished() {
                events.add("finished");
            }
        });
        burst.setFinisher(file -> () -> events.add("finished " + file.getName()));
        File first = write(burst.nextFile());
        File second = write(burst.nextFile());

        burst.onPictureTaken(first);
        burst.onPictureTaken(second);
        assertFalse("not over while its pictures are being finished", burst.isFinished());
        awaitSaves(burst);
        ShadowLooper.idleMainLooper();

        assertEquals(List.of("finished " + first.getName(), "finished " + second.getName(),
                "reported " + first.getName(), "reported " + second.getName(), "finished"),
                events);
        assertTrue(burst.isFinished());
    }

    @Test
    public void aFinisherThatFailsStillHasThePictureReported() throws Exception {
        Burst burst = new Burst(directory, "throws", 1, heard);
        burst.setFinisher(file -> () -> {
            throw new IllegalStateException("A finisher that fails");
        });
        File file = write(burst.nextFile());

        burst.onPictureTaken(file);
        awaitSaves(burst);
        ShadowLooper.idleMainLooper();

        assertEquals(List.of(file), heard.pictures);
        assertEquals(1, heard.finishes);
    }

    @Test
    public void aPictureFinishedAfterTheBurstGaveUpIsNotReported() throws Exception {
        Burst burst = new Burst(directory, "late", 1, heard);
        CountDownLatch release = new CountDownLatch(1);
        burst.setFinisher(file -> () -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        File file = write(burst.nextFile());
        burst.onPictureTaken(file);

        ShadowLooper.idleMainLooper(Burst.STALL_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        assertTrue("the burst gave up on it", burst.isFinished());
        release.countDown();
        awaitSaves(burst);
        ShadowLooper.idleMainLooper();

        assertTrue(heard.pictures.isEmpty());
        assertFalse("its file is cleaned up", file.exists());
        assertEquals(1, heard.finishes);
    }

    @Test
    public void aPictureWithNothingToFinishIsReportedAtOnce() throws IOException {
        Burst burst = new Burst(directory, "nothing", 1, heard);
        burst.setFinisher(file -> null);
        File file = write(burst.nextFile());

        burst.onPictureTaken(file);

        assertEquals(List.of(file), heard.pictures);
        assertTrue(burst.isFinished());
    }

    /** Waits for everything queued on the burst's thread for saves so far to have run. */
    private static void awaitSaves(Burst burst) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        burst.getExecutor().execute(done::countDown);
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    private static File write(File file) throws IOException {
        assertNotNull(file);
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(new byte[] {1, 2, 3});
        }
        return file;
    }

    /**
     * In HEIF, each picture is named as one and encoded from the camera's JPEG before it is
     * reported, and the burst finishes only after the last is.
     */
    @Test
    public void aHeifBurstEncodesEachPictureBeforeReportingIt() throws Exception {
        HeifPictures.Encoder own = HeifPictures.sEncoder;
        List<Integer> qualities = new ArrayList<>();
        HeifPictures.sEncoder = (jpeg, quality, heif) -> {
            qualities.add(quality);
            HeifCaptureTest.copySampleHeif(heif);
        };
        try {
            Burst burst = new Burst(directory, "heif", 1, true /* heif */, 80, heard);
            File file = burst.nextFile();
            assertEquals(new File(directory, "heif_001.heic"), file);
            Files.write(file.toPath(), ExifFixtures.exifJpeg(false));

            burst.onPictureTaken(file);
            assertTrue("not reported until it is encoded", heard.pictures.isEmpty());
            assertFalse(burst.isFinished());
            long deadline = System.currentTimeMillis() + 5_000;
            while (heard.pictures.isEmpty() && System.currentTimeMillis() < deadline) {
                ShadowLooper.shadowMainLooper().idle();
                Thread.sleep(5);
            }

            assertEquals(Collections.singletonList(file), heard.pictures);
            assertEquals(Collections.singletonList(80), qualities);
            assertEquals(MediaTags.FORMAT_HEIF, MediaTags.open(file).getFormat());
            assertEquals(1, heard.finishes);
        } finally {
            HeifPictures.sEncoder = own;
        }
    }
}
