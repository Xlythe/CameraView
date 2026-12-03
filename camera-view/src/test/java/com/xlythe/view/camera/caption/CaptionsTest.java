package com.xlythe.view.camera.caption;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/** The two subtitle formats, to the byte, since a player shows nothing from a malformed one. */
public class CaptionsTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void subRipNumbersEachCueAndPutsACommaBeforeTheMilliseconds() throws IOException {
        Captions captions = new Captions.Builder()
                .addCue(0, 2_400, "Happy birthday!")
                .addCue(3_723_004, 3_725_999, "Make a wish.")
                .build();

        assertEquals("1\n"
                        + "00:00:00,000 --> 00:00:02,400\n"
                        + "Happy birthday!\n"
                        + "\n"
                        + "2\n"
                        + "01:02:03,004 --> 01:02:05,999\n"
                        + "Make a wish.\n"
                        + "\n",
                write(captions, CaptionFormat.SUB_RIP));
    }

    @Test
    public void webVttStartsWithItsSignatureAndPutsAFullStopBeforeTheMilliseconds()
            throws IOException {
        Captions captions = new Captions.Builder()
                .addCue(1_500, 4_250, "Hello")
                .addCue(4_250, 6_000, "again")
                .build();

        assertEquals("WEBVTT\n"
                        + "\n"
                        + "00:00:01.500 --> 00:00:04.250\n"
                        + "Hello\n"
                        + "\n"
                        + "00:00:04.250 --> 00:00:06.000\n"
                        + "again\n"
                        + "\n",
                write(captions, CaptionFormat.WEB_VTT));
    }

    @Test
    public void noCuesStillWritesAValidFile() throws IOException {
        Captions captions = new Captions.Builder().build();

        assertEquals("", write(captions, CaptionFormat.SUB_RIP));
        assertEquals("WEBVTT\n\n", write(captions, CaptionFormat.WEB_VTT));
        assertTrue(captions.getCues().isEmpty());
    }

    @Test
    public void blankLinesInsideACueAreDroppedSoTheCueIsNotSplit() throws IOException {
        Captions captions = new Captions.Builder()
                .addCue(0, 1_000, "  first line \r\n\r\n\tsecond line\r\rthird\n \n")
                .build();

        assertEquals("first line\nsecond line\nthird", captions.getCues().get(0).getText());
        assertEquals("1\n00:00:00,000 --> 00:00:01,000\nfirst line\nsecond line\nthird\n\n",
                write(captions, CaptionFormat.SUB_RIP));
    }

    @Test
    public void webVttEscapesWhatItWouldReadAsMarkup() throws IOException {
        Captions captions = new Captions.Builder()
                .addCue(0, 1_000, "rock & roll <loud> --> on")
                .build();

        assertEquals("WEBVTT\n\n00:00:00.000 --> 00:00:01.000\n"
                        + "rock &amp; roll &lt;loud&gt; --&gt; on\n\n",
                write(captions, CaptionFormat.WEB_VTT));
        // SubRip has no escapes, so the text is written as it was said.
        assertTrue(write(captions, CaptionFormat.SUB_RIP).contains("rock & roll <loud> --> on"));
        // And the cue itself keeps the words, not the escapes.
        assertEquals("rock & roll <loud> --> on", captions.getCues().get(0).getText());
    }

    @Test
    public void textIsWrittenAsUtf8() throws IOException {
        Captions captions = new Captions.Builder().addCue(0, 1_000, "café 日本語 🎂").build();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        captions.write(out, CaptionFormat.SUB_RIP);

        assertEquals("1\n00:00:00,000 --> 00:00:01,000\ncafé 日本語 🎂\n\n",
                new String(out.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    public void cuesAreOrderedByStartThenEndAndMayOverlap() {
        Captions captions = new Captions.Builder()
                .addCue(5_000, 6_000, "late")
                .addCue(1_000, 4_000, "long")
                .addCue(1_000, 2_000, "short")
                .addCue(1_500, 3_000, "over")
                .addCue(1_000, 2_000, "tie")
                .build();

        List<Captions.Cue> cues = captions.getCues();
        assertEquals("short", cues.get(0).getText());
        assertEquals("tie", cues.get(1).getText());
        assertEquals("long", cues.get(2).getText());
        assertEquals("over", cues.get(3).getText());
        assertEquals("late", cues.get(4).getText());
        assertEquals(1_500, cues.get(3).getStartMs());
        assertEquals(3_000, cues.get(3).getEndMs());
        assertEquals("1500-3000 over", cues.get(3).toString());
        assertTrue(captions.toString().contains("5000-6000 late"));
    }

    @Test
    public void theCuesCannotBeChangedAfterBuilding() {
        Captions.Builder builder = new Captions.Builder().addCue(0, 1_000, "one");
        Captions captions = builder.build();
        builder.addCue(1_000, 2_000, "two");

        assertEquals(1, captions.getCues().size());
        assertThrows(UnsupportedOperationException.class, () -> captions.getCues().clear());
    }

    @Test
    public void aCueHasToBeOnScreenForSomeTimeAndSaySomething() {
        Captions.Builder builder = new Captions.Builder();

        assertThrows(IllegalArgumentException.class, () -> builder.addCue(-1, 1_000, "early"));
        assertThrows(IllegalArgumentException.class, () -> builder.addCue(1_000, 1_000, "none"));
        assertThrows(IllegalArgumentException.class, () -> builder.addCue(2_000, 1_000, "back"));
        assertThrows(IllegalArgumentException.class, () -> builder.addCue(0, 1_000, " \n\r\t"));
        assertTrue(builder.build().getCues().isEmpty());
    }

    @Test
    public void timestampsCarryEveryUnit() {
        assertEquals("00:00:00,000", Captions.timestamp(0, ','));
        assertEquals("00:00:59.999", Captions.timestamp(59_999, '.'));
        assertEquals("00:01:00,000", Captions.timestamp(60_000, ','));
        assertEquals("10:00:00.001", Captions.timestamp(36_000_001, '.'));
        // Past 99 hours the hours grow a digit rather than wrapping.
        assertEquals("100:00:00,000", Captions.timestamp(360_000_000L, ','));
    }

    @Test
    public void theSidecarReplacesTheRecordingsExtension() {
        File directory = new File("/storage/movies");

        assertEquals(new File(directory, "holiday.srt"), Captions.sidecarFor(
                new File(directory, "holiday.mp4"), CaptionFormat.SUB_RIP));
        assertEquals(new File(directory, "holiday.2026.vtt"), Captions.sidecarFor(
                new File(directory, "holiday.2026.mp4"), CaptionFormat.WEB_VTT));
        // No extension, or only a leading dot, gains one rather than losing its name.
        assertEquals(new File(directory, "clip.srt"), Captions.sidecarFor(
                new File(directory, "clip"), CaptionFormat.SUB_RIP));
        assertEquals(new File(directory, ".hidden.vtt"), Captions.sidecarFor(
                new File(directory, ".hidden"), CaptionFormat.WEB_VTT));
        assertEquals(new File("clip.srt"),
                Captions.sidecarFor(new File("clip.mov"), CaptionFormat.SUB_RIP));
    }

    @Test
    public void formatsNameTheirExtensionAndMimeType() {
        assertEquals("srt", CaptionFormat.SUB_RIP.getExtension());
        assertEquals("application/x-subrip", CaptionFormat.SUB_RIP.getMimeType());
        assertEquals("vtt", CaptionFormat.WEB_VTT.getExtension());
        assertEquals("text/vtt", CaptionFormat.WEB_VTT.getMimeType());
    }

    @Test
    public void writingToAFileReplacesItAndLeavesTheRecordingAlone() throws IOException {
        File recording = folder.newFile("party.mp4");
        byte[] video = {0, 0, 0, 24, 'f', 't', 'y', 'p'};
        Files.write(recording.toPath(), video);
        File sidecar = Captions.sidecarFor(recording, CaptionFormat.WEB_VTT);
        Files.write(sidecar.toPath(), "stale captions that run longer than the new ones"
                .getBytes(StandardCharsets.UTF_8));

        new Captions.Builder().addCue(0, 1_000, "Surprise!").build()
                .write(sidecar, CaptionFormat.WEB_VTT);

        assertEquals("WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nSurprise!\n\n",
                new String(Files.readAllBytes(sidecar.toPath()), StandardCharsets.UTF_8));
        assertEquals(new String(video, StandardCharsets.ISO_8859_1), new String(
                Files.readAllBytes(recording.toPath()), StandardCharsets.ISO_8859_1));
    }

    @Test
    public void aFileThatFailsToWriteIsNotLeftBehind() throws IOException {
        File missingDirectory = new File(folder.getRoot(), "missing");
        File sidecar = new File(missingDirectory, "party.srt");
        Captions captions = new Captions.Builder().addCue(0, 1_000, "Surprise!").build();

        assertThrows(IOException.class, () -> captions.write(sidecar, CaptionFormat.SUB_RIP));
        assertFalse(sidecar.exists());
    }

    @Test
    public void aStreamThatFailsPartWayReportsIt() {
        Captions captions = new Captions.Builder().addCue(0, 1_000, "Surprise!").build();
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("disk full");
            }
        };

        assertThrows(IOException.class, () -> captions.write(broken, CaptionFormat.WEB_VTT));
    }

    private static String write(Captions captions, CaptionFormat format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        captions.write(out, format);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
