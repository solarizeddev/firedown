package com.solarized.firedown.glide;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.engine.bitmap_recycle.LruBitmapPool;
import com.bumptech.glide.load.model.GlideUrl;
import com.solarized.firedown.GlideRequestOptions;
import com.solarized.firedown.ffmpegutils.FFmpegThumbnailer;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The FFmpeg Glide decoders with NO position set decode a few seconds in
 * (the native auto offset), not the black head frame.
 *
 * <p>GlideRequestOptions.LENGTH and FRAME default to 0, never null, so the
 * decoders' old {@code length == null → -1} test never ran and every request
 * without LENGTH (the Captured sheet's frame grabs, the list's Uri fallback)
 * decoded position 0. The clip ({@code /data/local/tmp/poscorpus/black_1s.mp4},
 * pushed by hand: 1 s of black, then a test pattern, a keyframe every second)
 * is black at 0 and bright at the 3 s auto offset.
 */
@RunWith(AndroidJUnit4.class)
public class FFmpegDecoderPositionTest {

    private static final String CLIP = "/data/local/tmp/poscorpus/black_1s.mp4";
    private static File sFile;

    @BeforeClass
    public static void copyClip() throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        sFile = new File(app.getCacheDir(), "pos_black_1s.mp4");
        UiAutomation ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try (ParcelFileDescriptor pfd = ui.executeShellCommand("cat " + CLIP);
             InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
             OutputStream out = new FileOutputStream(sFile)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        assertTrue("push " + CLIP + " first", sFile.length() > 100_000);
    }

    @AfterClass
    public static void deleteClip() {
        if (sFile != null) sFile.delete();
    }

    /** Mean luma of a 12×12 sample grid, 0–255. */
    private static int luma(Bitmap b) {
        Bitmap s = b.getConfig() == Bitmap.Config.HARDWARE ? b.copy(Bitmap.Config.ARGB_8888, false) : b;
        long sum = 0;
        for (int y = 0; y < 12; y++) {
            for (int x = 0; x < 12; x++) {
                int c = s.getPixel(x * (s.getWidth() - 1) / 11, y * (s.getHeight() - 1) / 11);
                sum += (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
            }
        }
        return (int) (sum / 144);
    }

    @Test
    public void control_positionZero_isTheBlackHead() {
        // FFmpegThumbnailer itself keeps 0 = the head (its direct callers
        // need it), and this clip's head IS black — the test can tell.
        FFmpegThumbnailer t = new FFmpegThumbnailer();
        try {
            assertTrue(t.setDataSource(sFile.getAbsolutePath(), null) >= 0);
            Bitmap head = t.getBitmap(0);
            assertNotNull(head);
            assertTrue("head luma " + luma(head), luma(head) < 20);
        } finally {
            t.release();
        }
    }

    @Test
    public void glideUrlDecoder_noPosition_isNotTheBlackHead() throws Exception {
        // The Captured sheet's frame grab: a GlideUrl, no LENGTH, no FRAME.
        Resource<Bitmap> r = new FFmpegGlideUrlDecoder(new LruBitmapPool(8 << 20))
                .decode(new GlideUrl("file://" + sFile.getAbsolutePath()), 320, 180, new Options());
        assertNotNull("no bitmap", r);
        assertFalse("decoded the black head frame (luma " + luma(r.get()) + ")", luma(r.get()) < 20);
    }

    @Test
    public void uriDecoder_noPosition_isNotTheBlackHead() throws Exception {
        // The Downloads list's Uri fallback: FILEPATH set, no LENGTH, no FRAME.
        Options o = new Options().set(GlideRequestOptions.FILEPATH, sFile.getAbsolutePath());
        Resource<Bitmap> r = new FFmpegUriDecoder(new LruBitmapPool(8 << 20))
                .decode(Uri.fromFile(sFile), 320, 180, o);
        assertNotNull("no bitmap", r);
        assertFalse("decoded the black head frame (luma " + luma(r.get()) + ")", luma(r.get()) < 20);
    }
}
