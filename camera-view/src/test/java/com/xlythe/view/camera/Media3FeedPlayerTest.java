package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.net.Uri;

import androidx.media3.common.MimeTypes;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Which feeds media3 plays: an HLS playlist or a DASH manifest over HTTP, by its extension, when
 * the app includes the module for it, as these tests do; nothing else.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class Media3FeedPlayerTest {
    @Test
    public void anHlsPlaylistOverHttpPlaysThroughMedia3() {
        assertEquals(MimeTypes.APPLICATION_M3U8,
                Media3FeedPlayer.mimeTypeOf(Uri.parse("http://192.0.2.4:8080/live/index.m3u8")));
        assertEquals("a query is not part of the path", MimeTypes.APPLICATION_M3U8,
                Media3FeedPlayer.mimeTypeOf(Uri.parse("https://example.com/a.m3u8?token=1")));
    }

    @Test
    public void aDashManifestOverHttpPlaysThroughMedia3() {
        assertEquals(MimeTypes.APPLICATION_MPD,
                Media3FeedPlayer.mimeTypeOf(Uri.parse("https://example.com/vod/manifest.mpd")));
    }

    @Test
    public void everythingElseIsLeftToThePlatformPlayer() {
        assertNull(Media3FeedPlayer.mimeTypeOf(Uri.parse("https://example.com/clip.mp4")));
        assertNull(Media3FeedPlayer.mimeTypeOf(Uri.parse("rtsp://192.0.2.10:554/stream1")));
        assertNull("not over the network",
                Media3FeedPlayer.mimeTypeOf(Uri.parse("file:///sdcard/live/index.m3u8")));
        assertNull(Media3FeedPlayer.mimeTypeOf(
                Uri.parse("content://media/external/video/media/1")));
    }

    @Test
    public void thePlayerIsMadeForItsType() {
        FeedPlayer player = Media3FeedPlayer.create(RuntimeEnvironment.getApplication(),
                Uri.parse("https://example.com/vod/manifest.mpd"));
        assertTrue(player instanceof Media3FeedPlayer);
        assertEquals(MimeTypes.APPLICATION_MPD, ((Media3FeedPlayer) player).getMimeType());
        assertNull(Media3FeedPlayer.create(RuntimeEnvironment.getApplication(),
                Uri.parse("https://example.com/clip.mp4")));
    }

    /** VideoView reaches it by name, since the core build leaves it out. */
    @Test
    public void videoViewFindsItByName() throws Exception {
        assertTrue(Class.forName("com.xlythe.view.camera.Media3FeedPlayer")
                .getDeclaredMethod("create", android.content.Context.class, Uri.class) != null);
    }
}
