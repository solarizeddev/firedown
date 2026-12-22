package com.solarized.firedown.glide;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.UiAutomation;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.engine.bitmap_recycle.LruBitmapPool;
import com.bumptech.glide.load.resource.bitmap.VideoDecoder;
import com.bumptech.glide.request.RequestOptions;
import com.solarized.firedown.GlideHelper;
import com.solarized.firedown.GlideRequestOptions;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadEntity;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * A finished video whose keyframes after the opening are black: its thumbnail
 * is the first later one with a picture. The clip
 * ({@code /data/local/tmp/poscorpus/card_black_25s.mp4}, pushed by hand) is a
 * card for 5 s, black for 20 s, then a test pattern, a keyframe every 5 s.
 * {@code spliced.mp4} is two encodes joined, with other H.264 parameters after
 * 5 s, as a film after a rating card: an Exynos phone's MediaMetadataRetriever
 * returns solid green for every keyframe past the join.
 */
@RunWith(AndroidJUnit4.class)
public class BlankFrameDeviceTest {

    private static final String CORPUS = "/data/local/tmp/poscorpus/";
    private static final long AT = 2_000_000L;
    private static Context sApp;
    private static File sFile, sSpliced;

    @BeforeClass
    public static void copyClip() throws Exception {
        sApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        sFile = copy("card_black_25s.mp4");
        sSpliced = copy("spliced.mp4");
    }

    private static File copy(String name) throws Exception {
        File file = new File(sApp.getCacheDir(), name);
        UiAutomation ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try (ParcelFileDescriptor pfd = ui.executeShellCommand("cat " + CORPUS + name);
             InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
             OutputStream out = new FileOutputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        assertTrue("push " + CORPUS + name + " first", file.length() > 20_000);
        return file;
    }

    @AfterClass
    public static void deleteClips() {
        if (sFile != null) sFile.delete();
        if (sSpliced != null) sSpliced.delete();
    }

    /** Past the join: the test pattern's many colours, not one flat one. */
    @Test
    public void aSplicedFile_showsItsPicture() throws Exception {
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(sSpliced, ParcelFileDescriptor.MODE_READ_ONLY)) {
            Options o = options().set(GlideRequestOptions.FILEPATH, sSpliced.getAbsolutePath());
            Bitmap own = VideoDecoder.parcel(new LruBitmapPool(8 << 20)).decode(pfd, 512, 320, o).get();
            Log.i("BlankFrame", "spliced, the platform's frame: blank=" + FlatFrame.is(own) + " "
                    + Integer.toHexString(own.getPixel(own.getWidth() / 2, own.getHeight() / 2)));
            assertFalse(FlatFrame.is(new VideoFrameDecoder(new LruBitmapPool(8 << 20)).decode(pfd, 512, 320, o).get()));
        }
        Bitmap backup = com.solarized.firedown.sync.VaultThumbnail.generateBitmap(
                sApp, sSpliced.getAbsolutePath(), "video/mp4", AT);
        assertNotNull(backup);
        assertFalse("the backup preview is blank", FlatFrame.is(backup));
    }

    private static Options options() {
        return new Options().set(GlideRequestOptions.FRAME, AT).set(VideoDecoder.TARGET_FRAME, AT)
                .set(VideoDecoder.FRAME_OPTION, MediaMetadataRetriever.OPTION_NEXT_SYNC)
                .set(GlideRequestOptions.MIMETYPE, "video/mp4")
                .set(GlideRequestOptions.FILEPATH, sFile.getAbsolutePath());
    }

    private static ParcelFileDescriptor open() throws Exception {
        return ParcelFileDescriptor.open(sFile, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Test
    public void control_glidesOwnFrame_isBlank() throws Exception {
        try (ParcelFileDescriptor pfd = open()) {
            Bitmap b = VideoDecoder.parcel(new LruBitmapPool(8 << 20)).decode(pfd, 512, 320, options()).get();
            Log.i("BlankFrame", "Glide's own frame: " + Integer.toHexString(b.getPixel(b.getWidth() / 2, b.getHeight() / 2)));
            assertTrue(FlatFrame.is(b));
        }
    }

    @Test
    public void theDecoder_findsThePicture() throws Exception {
        VideoFrameDecoder decoder = new VideoFrameDecoder(new LruBitmapPool(8 << 20));
        try (ParcelFileDescriptor pfd = open()) {
            assertTrue(decoder.handles(pfd, options()));
            assertFalse("a request with no position is Glide's own",
                    decoder.handles(pfd, new Options().set(GlideRequestOptions.MIMETYPE, "video/mp4")));
            long t0 = SystemClock.elapsedRealtime();
            Bitmap b = decoder.decode(pfd, 512, 320, options()).get();
            Log.i("BlankFrame", "found in " + (SystemClock.elapsedRealtime() - t0) + " ms");
            assertFalse(FlatFrame.is(b));
        }
    }

    @Test
    public void theFfmpegFallback_findsItToo() throws Exception {
        try (ParcelFileDescriptor pfd = open()) {
            Bitmap b = new FFmpegPfdDecoder(new LruBitmapPool(8 << 20)).decode(pfd, 512, 320, options()).get();
            assertFalse(FlatFrame.is(b));
        }
    }

    /** A restored file: only its descriptor opens, left anywhere by a reader. */
    @Test
    public void aFileOnlyItsDescriptorOpens_isReadFromTheStart() throws Exception {
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(sSpliced, ParcelFileDescriptor.MODE_READ_ONLY)) {
            android.system.Os.lseek(pfd.getFileDescriptor(), 1_000_000, android.system.OsConstants.SEEK_SET);
            Options o = options().set(GlideRequestOptions.FILEPATH, "/nowhere/spliced.mp4");
            assertFalse(FlatFrame.is(new VideoFrameDecoder(new LruBitmapPool(8 << 20)).decode(pfd, 512, 320, o).get()));
        }
    }

    /** thumbnailer.c by itself, as the Captured sheet uses it. */
    @Test
    public void theNativeSide_skipsFlatFrames_unlessAskedForThatMoment() {
        assertFalse("past the black", FlatFrame.is(nativeFrame(sFile, 6_000_000L, false)));
        assertTrue("that very moment", FlatFrame.is(nativeFrame(sFile, 6_000_000L, true)));
        assertFalse("its own position, 3 s", FlatFrame.is(nativeFrame(sFile, -1L, false)));
        assertFalse("the head is the card", FlatFrame.is(nativeFrame(sFile, 0L, false)));
    }

    private static Bitmap nativeFrame(File file, long positionUs, boolean exact) {
        com.solarized.firedown.ffmpegutils.FFmpegThumbnailer t = new com.solarized.firedown.ffmpegutils.FFmpegThumbnailer();
        try {
            assertTrue(t.setDataSource(file.getAbsolutePath(), null) >= 0);
            t.setTargetSizeHint(512, 320);
            t.setExactPosition(exact);
            Bitmap b = t.getBitmap(positionUs);
            assertNotNull(b);
            return b;
        } finally {
            t.release();
        }
    }

    /** The request the Downloads list makes, through the app's own registry. */
    @Test
    public void theListsRequest_showsAPicture() throws Exception {
        DownloadEntity e = new DownloadEntity();
        e.setId(1_700_000_001);
        e.setFileName("card.mp4");
        e.setFilePath(sFile.getAbsolutePath());
        e.setFileUrl("https://blankframe.test/card.mp4");
        e.setFileMimeType("video/mp4");
        e.setFileStatus(Download.FINISHED);
        e.setFileSize(sFile.length());
        e.setFileDuration(40_000_000L);
        RequestBuilder<?> request = GlideHelper.preloadDownload(Glide.with(sApp), e,
                new RequestOptions().diskCacheStrategy(DiskCacheStrategy.NONE).skipMemoryCache(true));
        assertNotNull(request);
        Object got = request.submit(512, 320).get();
        Bitmap b = got instanceof Bitmap bitmap ? bitmap
                : ((android.graphics.drawable.BitmapDrawable) got).getBitmap();
        assertFalse("the list's thumbnail is blank", FlatFrame.is(b.copy(Bitmap.Config.ARGB_8888, false)));
    }
}
