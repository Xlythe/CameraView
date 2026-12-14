package com.xlythe.view.camera.x;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;

import androidx.camera.core.CameraInfo;
import androidx.camera.core.PreviewCapabilities;
import androidx.camera.core.ZoomState;
import androidx.lifecycle.MutableLiveData;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** CameraX is asked each question once for each CameraInfo, and again where it couldn't say. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 37})
public class CameraInfoAnswersTest {
    /** Every question asked of the fake CameraX, oldest first. */
    private final List<CameraInfoAnswers.Question> asked =
            Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setUp() {
        CameraInfoAnswers.resetForTesting();
    }

    @After
    public void tearDown() {
        CameraInfoAnswers.resetForTesting();
    }

    @Test
    public void eachQuestionIsAskedOnceForEachCamera() {
        PreviewCapabilities back = () -> true;
        PreviewCapabilities front = () -> false;
        CameraInfo backInfo = mock(CameraInfo.class);
        CameraInfo frontInfo = mock(CameraInfo.class);
        CameraInfoAnswers.setAskerForTesting((info, question) -> {
            asked.add(question);
            return info == backInfo ? back : front;
        });

        assertSame(back, CameraInfoAnswers.previewCapabilities(backInfo));
        assertSame(back, CameraInfoAnswers.previewCapabilities(backInfo));
        assertEquals(1, asked.size());

        assertSame("another camera is asked for itself",
                front, CameraInfoAnswers.previewCapabilities(frontInfo));
        assertSame(front, CameraInfoAnswers.previewCapabilities(frontInfo));
        assertSame(back, CameraInfoAnswers.previewCapabilities(backInfo));
        assertEquals(2, asked.size());
    }

    @Test
    public void theZoomFollowsTheCamera() {
        MutableLiveData<ZoomState> zoom = new MutableLiveData<>();
        CameraInfo info = mock(CameraInfo.class);
        CameraInfoAnswers.setAskerForTesting((cameraInfo, question) -> {
            asked.add(question);
            return zoom;
        });

        assertNull("no range before the camera says", CameraInfoAnswers.zoomRange(info));
        assertEquals(1f, CameraInfoAnswers.zoomRatio(info), 0f);
        zoom.setValue(new Zoom(2f, 1f, 8f));
        assertArrayEquals(new float[] {1f, 8f}, CameraInfoAnswers.zoomRange(info), 0f);
        assertEquals(2f, CameraInfoAnswers.zoomRatio(info), 0f);
        zoom.setValue(new Zoom(4f, 1f, 8f));
        assertEquals(4f, CameraInfoAnswers.zoomRatio(info), 0f);
        assertSame(zoom, CameraInfoAnswers.zoomState(info));

        assertEquals(Collections.singletonList(CameraInfoAnswers.Question.ZOOM_STATE), asked);
    }

    @Test
    public void aQuestionCameraXCouldNotAnswerIsAskedAgain() {
        PreviewCapabilities capabilities = () -> true;
        CameraInfo info = mock(CameraInfo.class);
        CameraInfoAnswers.setAskerForTesting((cameraInfo, question) -> {
            asked.add(question);
            switch (asked.size()) {
                case 1: throw new IllegalStateException("The camera is closing");
                case 2: return null;
                default: return capabilities;
            }
        });

        assertThrows(IllegalStateException.class,
                () -> CameraInfoAnswers.previewCapabilities(info));
        assertNull(CameraInfoAnswers.previewCapabilities(info));
        assertSame(capabilities, CameraInfoAnswers.previewCapabilities(info));
        assertSame(capabilities, CameraInfoAnswers.previewCapabilities(info));
        assertEquals(3, asked.size());
    }

    @Test
    public void questionsAreKeptApart() {
        PreviewCapabilities capabilities = () -> true;
        MutableLiveData<ZoomState> zoom = new MutableLiveData<>(new Zoom(1f, 1f, 2f));
        CameraInfo info = mock(CameraInfo.class);
        CameraInfoAnswers.setAskerForTesting((cameraInfo, question) -> {
            asked.add(question);
            return question == CameraInfoAnswers.Question.ZOOM_STATE ? zoom : capabilities;
        });

        assertSame(capabilities, CameraInfoAnswers.previewCapabilities(info));
        assertSame(zoom, CameraInfoAnswers.zoomState(info));
        assertSame(capabilities, CameraInfoAnswers.previewCapabilities(info));
        assertSame(zoom, CameraInfoAnswers.zoomState(info));
        assertEquals(2, asked.size());
    }

    /** A zoom as CameraX reports one. */
    private static final class Zoom implements ZoomState {
        /** The ratio the camera is zoomed to. */
        private final float mRatio;
        /** The lowest ratio it takes. */
        private final float mMin;
        /** The highest ratio it takes. */
        private final float mMax;

        Zoom(float ratio, float min, float max) {
            mRatio = ratio;
            mMin = min;
            mMax = max;
        }

        @Override public float getZoomRatio() { return mRatio; }
        @Override public float getMaxZoomRatio() { return mMax; }
        @Override public float getMinZoomRatio() { return mMin; }
        @Override public float getLinearZoom() { return 0f; }
    }
}
