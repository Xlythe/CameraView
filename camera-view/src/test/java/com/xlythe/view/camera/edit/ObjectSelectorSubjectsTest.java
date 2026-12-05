package com.xlythe.view.camera.edit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.graphics.Bitmap;
import android.graphics.Color;

import androidx.annotation.NonNull;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.subject.Subject;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentationResult;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter;
import com.xlythe.view.camera.MlKitForTests;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Finding subjects with no tap or loop, and subjects that touch kept apart, as ML Kit's subject
 * segmentation finds them; stood in for by fixed grids over a 100 by 50 picture, each cell 10 by
 * 10 of its pixels.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class ObjectSelectorSubjectsTest {
    private static final int WIDTH = 100;
    private static final int HEIGHT = 50;

    /** Two people standing apart, as the selfie segmenter sees them: no labels of its own. */
    private static final String[] PEOPLE = {
            "..........",
            ".##...###.",
            ".##...###.",
            ".##...###.",
            "..........",
    };

    /** How many times the picture was segmented. */
    private final AtomicInteger segmentations = new AtomicInteger();

    @Before
    public void setUp() {
        // InputImage reads ML Kit's context, which an app's manifest provider makes.
        MlKitForTests.bringUp();
    }

    @After
    public void tearDown() {
        MlKitForTests.takeDown();
    }

    @Test
    public void subjectsThatTouchStayApart() {
        // A cat (1) curled against a cup (2): one blob to the selfie segmenter.
        int[] labels = {
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                0, 1, 1, 1, 2, 2, 0, 0, 0, 0,
                0, 1, 1, 1, 2, 2, 0, 0, 0, 0,
                0, 1, 1, 1, 2, 2, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        };
        ObjectSelector selector = selector(labelled(labels));

        Selection cat = selector.selectAt(25, 25);
        assertNotNull(cat);
        assertEquals("the cat", 255, cat.alphaAt(25, 25));
        assertEquals("and not the cup beside it", 0, cat.alphaAt(52, 25));

        Selection cup = selector.selectAt(52, 25);
        assertNotNull(cup);
        assertEquals(255, cup.alphaAt(52, 25));
        assertEquals(0, cup.alphaAt(25, 25));
    }

    @Test
    public void everySubjectIsTakenAtOnce() {
        Selection subjects = selector(unlabelled(PEOPLE)).selectSubjects();

        assertNotNull(subjects);
        assertTrue(subjects.isFound());
        assertEquals("the first", 255, subjects.alphaAt(15, 25));
        assertEquals("the second", 255, subjects.alphaAt(75, 25));
        assertEquals("not the background", 0, subjects.alphaAt(45, 5));
    }

    @Test
    public void aPictureWithNoSubjectHasNoneToTake() {
        assertNull(selector(unlabelled(new String[] {"..........", ".........."}))
                .selectSubjects());
    }

    @Test
    public void subjectsAndTapsShareOneSegmentation() {
        ObjectSelector selector = selector(unlabelled(PEOPLE));
        assertNotNull(selector.selectSubjects());
        assertNotNull(selector.selectAt(15, 25));
        assertNotNull(selector.selectSubjects());
        assertEquals(1, segmentations.get());
    }

    @Test
    public void withMediaPipeTapsGoToItAndSubjectsToTheSegmenter() {
        AtomicInteger asked = new AtomicInteger();
        ObjectSelector.PointSource points = new ObjectSelector.PointSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segmentAt(@NonNull Bitmap picture, float x, float y) {
                asked.incrementAndGet();
                // Whatever is tapped, it finds the background block at the top left.
                return new ObjectSelector.Grid(SelectionMathTest.grid(new String[] {
                        "###.......",
                        "###.......",
                        "..........",
                        "..........",
                        "..........",
                }), 10, 5);
            }

            @Override
            public void close() {}
        };
        ObjectSelector selector = new ObjectSelector(picture(), points, source(unlabelled(PEOPLE)));

        Selection tapped = selector.selectAt(15, 5);
        assertNotNull(tapped);
        assertEquals(1, asked.get());
        assertEquals(0, segmentations.get());

        Selection subjects = selector.selectSubjects();
        assertNotNull(subjects);
        assertEquals("the subjects come from the segmenter", 1, segmentations.get());
        assertEquals(255, subjects.alphaAt(75, 25));
        assertEquals(1, asked.get());
    }

    @Test
    public void theSelfieSegmenterStandsInUntilTheSubjectModelIsThere() throws IOException {
        AtomicInteger made = new AtomicInteger();
        FallbackSource source = new FallbackSource(failing(), () -> {
            made.incrementAndGet();
            return source(unlabelled(PEOPLE));
        });

        assertEquals(10, source.segment(picture()).width);
        source.segment(picture());
        assertEquals("made once", 1, made.get());
    }

    @Test
    public void withNothingToStandInTheFailureIsReported() {
        FallbackSource source = new FallbackSource(failing(), () -> {
            throw new IllegalStateException("no selfie segmenter");
        });
        try {
            source.segment(picture());
            fail("Expected the subject segmenter's failure");
        } catch (IOException expected) {
            assertEquals("not ready", expected.getMessage());
        }
        assertNull(new ObjectSelector(picture(), source).selectSubjects());
    }

    @Test
    public void closingReleasesBoth() throws IOException {
        AtomicInteger closed = new AtomicInteger();
        ObjectSelector.MaskSource primary = new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) throws IOException {
                throw new IOException("not ready");
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        };
        FallbackSource source = new FallbackSource(primary, () -> new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) {
                return unlabelled(PEOPLE);
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        });
        source.segment(picture());
        source.close();
        assertEquals(2, closed.get());
    }

    @Test
    public void eachSubjectsMaskIsLaidAtItsPlace() {
        // A 2x2 subject at (1, 1), and a 3x1 one at (2, 2) overlapping it.
        List<MlKitSubjectSource.SubjectMask> subjects = Arrays.asList(
                new MlKitSubjectSource.SubjectMask(new float[] {0.9f, 0.9f, 0.9f, 0.4f}, 1, 1, 2,
                        2),
                new MlKitSubjectSource.SubjectMask(new float[] {0.8f, 0.8f, 0.2f}, 2, 2, 3, 1));

        ObjectSelector.Grid grid = MlKitSubjectSource.grid(subjects, 5, 4);

        assertNotNull(grid.labels);
        assertEquals(1, grid.labels[1 * 5 + 1]);
        assertEquals(0.9f, grid.confidence[1 * 5 + 1], 0f);
        assertEquals("the more confident subject takes an overlap", 2, grid.labels[2 * 5 + 2]);
        assertEquals(0.8f, grid.confidence[2 * 5 + 2], 0f);
        assertEquals(2, grid.labels[2 * 5 + 3]);
        assertEquals("below a half, background, its confidence kept for the edge", 0,
                grid.labels[2 * 5 + 4]);
        assertEquals(0.2f, grid.confidence[2 * 5 + 4], 0f);
        assertEquals(0, grid.labels[0]);
        assertEquals(0f, grid.confidence[0], 0f);
    }

    @Test
    public void mlKitsSubjectsBecomeTheGridOfAShrunkPicture() throws Exception {
        SubjectSegmenter segmenter = mock(SubjectSegmenter.class);
        AtomicReference<InputImage> given = new AtomicReference<>();
        Subject subject = mock(Subject.class);
        when(subject.getConfidenceMask()).thenReturn(FloatBuffer.wrap(new float[] {1, 1, 1, 1}));
        when(subject.getStartX()).thenReturn(10);
        when(subject.getStartY()).thenReturn(20);
        when(subject.getWidth()).thenReturn(2);
        when(subject.getHeight()).thenReturn(2);
        SubjectSegmentationResult result = mock(SubjectSegmentationResult.class);
        when(result.getSubjects()).thenReturn(Collections.singletonList(subject));
        when(segmenter.process(any(InputImage.class))).thenAnswer(invocation -> {
            given.set(invocation.getArgument(0));
            return Tasks.forResult(result);
        });
        MlKitSubjectSource source = new MlKitSubjectSource(segmenter);
        Bitmap large = Bitmap.createBitmap(2048, 1536, Bitmap.Config.ARGB_8888);

        ObjectSelector.Grid grid = offTheMainThread(() -> source.segment(large));

        assertEquals(MlKitSubjectSource.MAX_SIDE, given.get().getWidth());
        assertEquals(768, given.get().getHeight());
        assertEquals(1024, grid.width);
        assertEquals(768, grid.height);
        assertEquals(1, grid.labels[20 * 1024 + 10]);
        assertEquals(1, grid.labels[21 * 1024 + 11]);
        assertEquals(0, grid.labels[22 * 1024 + 12]);
        assertTrue("the caller's picture is left alone", !large.isRecycled());
    }

    @Test
    public void aSubjectSegmenterFailureIsAnIoException() throws Exception {
        SubjectSegmenter segmenter = mock(SubjectSegmenter.class);
        when(segmenter.process(any(InputImage.class))).thenReturn(
                Tasks.forException(new IllegalStateException("model downloading")));
        MlKitSubjectSource source = new MlKitSubjectSource(segmenter);
        try {
            offTheMainThread(() -> source.segment(picture()));
            fail("Expected a failure");
        } catch (ExecutionException expected) {
            assertTrue(expected.getCause() instanceof IOException);
        }
    }

    @Test
    public void subjectSegmentationIsOnThisClasspath() {
        assertTrue(ObjectSelector.isSubjectSegmentationAvailable());
        assertTrue(ObjectSelector.isAvailable());
    }

    private ObjectSelector selector(ObjectSelector.Grid grid) {
        return new ObjectSelector(picture(), source(grid));
    }

    private ObjectSelector.MaskSource source(ObjectSelector.Grid grid) {
        return new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) {
                segmentations.incrementAndGet();
                return grid;
            }

            @Override
            public void close() {}
        };
    }

    private static ObjectSelector.MaskSource failing() {
        return new ObjectSelector.MaskSource() {
            @NonNull
            @Override
            public ObjectSelector.Grid segment(@NonNull Bitmap picture) throws IOException {
                throw new IOException("not ready");
            }

            @Override
            public void close() {}
        };
    }

    private static ObjectSelector.Grid unlabelled(String[] rows) {
        return new ObjectSelector.Grid(SelectionMathTest.grid(rows), rows[0].length(),
                rows.length);
    }

    private static ObjectSelector.Grid labelled(int[] labels) {
        float[] confidence = new float[labels.length];
        for (int i = 0; i < labels.length; i++) {
            confidence[i] = labels[i] == 0 ? 0f : 1f;
        }
        return new ObjectSelector.Grid(confidence, labels, 10, 5);
    }

    /** Runs a call on another thread, as Tasks.await insists, and waits for it. */
    private static <T> T offTheMainThread(Callable<T> call) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(call).get();
        } finally {
            executor.shutdown();
        }
    }

    /** A picture whose every pixel says where it is: red is x, green is y. */
    private static Bitmap picture() {
        int[] pixels = new int[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                pixels[y * WIDTH + x] = Color.rgb(x, y, 0);
            }
        }
        return Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    }
}
