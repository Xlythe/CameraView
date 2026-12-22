package com.xlythe.view.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Check the edited MP index with the platform decoder, independently of CameraView's reader. */
@SdkSuppress(minSdkVersion = 36)
public class JpegExifDeviceTest {
    @Test
    public void gainMapDecodesAfterAddingAndShorteningExif() throws IOException {
        Context context = InstrumentationRegistry.getInstrumentation().getContext();
        File file = File.createTempFile("gain-map", ".jpg", context.getCacheDir());
        try {
            try (InputStream in = context.getAssets().open("media/skia_gainmap_iso21496_1.jpg");
                    FileOutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                }
            }
            assertGainMap(file);
            for (String title : new String[] {"A long title for a new Exif directory", "Short"}) {
                Exif exif = new Exif(file);
                exif.setTitle(title);
                exif.attachThumbnail();
                exif.save();
                Exif saved = new Exif(file);
                assertEquals(title, saved.getTitle());
                assertTrue(saved.hasThumbnail());
                assertGainMap(file);
            }
        } finally {
            file.delete();
        }
    }

    private static void assertGainMap(File file) {
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath());
        assertNotNull(bitmap);
        try {
            assertTrue("The platform decoder lost the gain map", bitmap.hasGainmap());
        } finally {
            bitmap.recycle();
        }
    }
}
