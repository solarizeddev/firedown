package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import com.bumptech.glide.request.target.Target;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.hls.IntraPicture;
import com.solarized.firedown.hls.Keyframe;
import com.solarized.firedown.hls.KeyframeClip;
import com.solarized.firedown.hls.KeyframeStill;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.ProbeResult;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.HashMap;

/**
 * The picture of one {@link Keyframe}, whatever the phone's own decoders:
 * <ol>
 * <li>VP8 and Motion JPEG are pictures already, a WebP and a JPEG
 *     ({@link KeyframeStill});</li>
 * <li>MPEG-1, MPEG-2 and MPEG-4 Part 2 are decoded in Java
 *     ({@link IntraPicture}): phones drop their decoders;</li>
 * <li>the rest as a one-frame MP4 ({@link KeyframeClip}) read by the
 *     platform's MediaMetadataRetriever, which then only ever parses boxes we
 *     wrote, whatever the source's container was;</li>
 * <li>AV1 the retriever gives nothing for, as an AVIF, by Gecko;</li>
 * <li>the phone's video decoders asked directly ({@link CodecFrame}): the
 *     retriever makes no bitmap of 10-bit frames (HDR) on many phones.</li>
 * </ol>
 * H.264 and HEVC of a profile no decoder of the phone has (4:2:2, 10-bit
 * H.264) stay without a picture, as they do without playback.
 *
 * <p>The writer writes a file: the clip exists on disk only while it is
 * written (it is read back and deleted at once, and the retriever reads the
 * bytes), and {@link #sweep} removes what a killed process left.
 */
@OptIn(markerClass = UnstableApi.class)
public final class ClipFrame {

    private static final String TAG = "ClipFrame";
    private static final String DIR = "clip-frames";
    private static final long AVIF_MS = 3_000;
    /** Bytes of a local file's keyframe search (four of it are read; a local read is cheap). */
    private static final int LOCAL_KEYFRAME_BYTES = 4 << 20;

    private ClipFrame() {}

    /**
     * The frame, at most {@code maxWidth} wide (0: its own size), turned as
     * the source says; null when none decodes. It may be one flat colour
     * ({@link FlatFrame}).
     *
     * @param cacheDir where the clip is written for a moment; null: nothing of
     *                 it may touch the disk, so only what needs no clip
     */
    @Nullable
    public static Bitmap decode(Keyframe k, @Nullable File cacheDir, int maxWidth) {
        try {
            Bitmap still = KeyframeStill.isPicture(k) ? picture(KeyframeStill.of(k), maxWidth) : intra(k, maxWidth);
            if (still != null) {
                return shaped(still, k, maxWidth);
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            log("still of " + k + " failed: " + e);
        }
        Bitmap frame = cacheDir != null ? clipFrame(k, cacheDir, maxWidth) : null;
        if (frame == null && MimeTypes.VIDEO_AV1.equals(k.format.sampleMimeType)) {
            frame = avif(k, maxWidth);
        }
        if (frame == null) {
            try {
                Bitmap b = CodecFrame.decode(k, maxWidth);
                frame = b != null ? shaped(b, k, maxWidth) : null;
            } catch (RuntimeException | OutOfMemoryError e) {
                log("decoders for " + k + " failed: " + e);
            }
        }
        return frame;
    }

    /** A WebP or a JPEG, by Android, sampled down to no less than {@code maxWidth}. */
    @Nullable
    private static Bitmap picture(@Nullable byte[] file, int maxWidth) {
        if (file == null) {
            return null;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(file, 0, file.length, o);
        o.inJustDecodeBounds = false;
        o.inSampleSize = 1;
        while (maxWidth > 0 && o.outWidth / (o.inSampleSize * 2) >= maxWidth) {
            o.inSampleSize *= 2;
        }
        return BitmapFactory.decodeByteArray(file, 0, file.length, o);
    }

    /** One at a time: a large picture's planes and pixels together are most of a small heap. */
    @Nullable
    private static synchronized Bitmap intra(Keyframe k, int maxWidth) {
        IntraPicture p = IntraPicture.decode(k);
        if (p == null) {
            return null;
        }
        int step = step(p.width, maxWidth);
        return Bitmap.createBitmap(p.argb(step), IntraPicture.sampled(p.width, step),
                IntraPicture.sampled(p.height, step), Bitmap.Config.ARGB_8888);
    }

    /** One pixel in how many is taken: no less than twice the width wanted, which scaling down then smooths. */
    static int step(int width, int maxWidth) {
        return maxWidth > 0 ? Math.max(1, width / (2 * maxWidth)) : 1;
    }

    @Nullable
    private static Bitmap avif(Keyframe k, int maxWidth) {
        try {
            byte[] file = KeyframeStill.of(k);
            if (file == null) {
                return null;
            }
            int side = maxWidth > 0 ? maxWidth : Target.SIZE_ORIGINAL;
            Bitmap b = GeckoImageFallback.decode(file, file.length, side, maxWidth > 0 ? 1 : side, AVIF_MS, true);
            return b != null ? shaped(b, k, maxWidth) : null;
        } catch (GeckoImageFallback.Busy | RuntimeException | OutOfMemoryError e) {
            log("avif of " + k + " failed: " + e);
            return null;
        }
    }

    /**
     * A still as the player would show the frame: its pixels' shape (a DVD's
     * are not square), its rotation, and no larger than asked. The retriever
     * does the first itself.
     */
    private static Bitmap shaped(Bitmap b, Keyframe k, int maxWidth) {
        float par = k.format.pixelWidthHeightRatio;
        float stretch = par > 0.1f && par < 10f ? par : 1f;
        int width = Math.max(1, Math.round(b.getWidth() * stretch));
        float scale = maxWidth > 0 && width > maxWidth ? maxWidth / (float) width : 1f;
        int w = Math.max(1, Math.round(width * scale));
        int h = Math.max(1, Math.round(b.getHeight() * (isOneField(b, k) ? 2 : 1) * scale));
        Bitmap s = w == b.getWidth() && h == b.getHeight() ? b : Bitmap.createScaledBitmap(b, w, h, true);
        if (s != b) {
            b.recycle();
        }
        return rotated(s, k.format.rotationDegrees);
    }

    /** Interlaced Motion JPEG is two JPEGs of half the lines; the first is what was decoded. */
    private static boolean isOneField(Bitmap b, Keyframe k) {
        return MimeTypes.VIDEO_MJPEG.equals(k.format.sampleMimeType) && k.format.width > 0
                && (long) k.format.height * b.getWidth() * 2 > (long) k.format.width * b.getHeight() * 3;
    }

    @Nullable
    private static Bitmap clipFrame(Keyframe k, File cacheDir, int maxWidth) {
        byte[] clip = clipBytes(k, cacheDir);
        if (clip == null) {
            return null;
        }
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(new BytesSource(clip));
            Bitmap frame = frame(mmr, k, maxWidth);
            if (frame == null) {
                log("no frame from the clip of " + k);
                return null;
            }
            return rotated(frame, k.format.rotationDegrees);
        } catch (RuntimeException | OutOfMemoryError e) {
            log("clip of " + k + " failed: " + e);
            return null;
        } finally {
            try {
                mmr.release();
            } catch (IOException | RuntimeException ignored) {
                // Released either way.
            }
        }
    }

    /**
     * A local video the platform's reader could not open (FLV, AVI, a raw TS
     * it refuses): its keyframe found by the Java probe, decoded as a clip.
     *
     * <p>One flat colour (a fade from black, a slate) is read again further in,
     * and given up when that is one too: the glyph says more.
     *
     * @param positionUs where the frame is wanted (a Regenerate), 0 for the default
     */
    @Nullable
    public static Bitmap fromFile(FileChannel channel, @Nullable File cacheDir, int maxWidth, long positionUs) {
        Bitmap frame = fromFile(channel, cacheDir, maxWidth, positionUs, false);
        if (frame != null && FlatFrame.is(frame)) {
            frame.recycle();
            frame = fromFile(channel, cacheDir, maxWidth, 0, true);
            if (frame != null && FlatFrame.is(frame)) {
                frame.recycle();
                return null;
            }
        }
        return frame;
    }

    @Nullable
    private static Bitmap fromFile(FileChannel channel, @Nullable File cacheDir, int maxWidth, long positionUs,
                                   boolean later) {
        MediaProbe probe = new MediaProbe(NetworkModule.requireClient(), new HashMap<>());
        probe.setWantKeyframe(LOCAL_KEYFRAME_BYTES);
        probe.setKeyframeLater(later);
        if (positionUs > 0) {
            probe.setKeyframeAt(positionUs);
        }
        try {
            channel.position(0);
            ProbeResult r = probe.probeFile(channel);
            if (r == null || r.keyframe == null) {
                log("no keyframe in the local file");
                return null;
            }
            return decode(r.keyframe, cacheDir, maxWidth);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            log("local keyframe failed: " + e);
            return null;
        }
    }

    /** A JPEG of the frame (a Captured tile's picture). */
    public static byte[] jpeg(Bitmap frame) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16 << 10);
        frame.compress(Bitmap.CompressFormat.JPEG, 80, out);
        return out.toByteArray();
    }

    /** Removes clips a process killed mid-write left (at startup). */
    public static void sweep(File cacheDir) {
        File[] left = new File(cacheDir, DIR).listFiles();
        if (left == null) {
            return;
        }
        for (File f : left) {
            if (!f.delete()) {
                log("could not remove " + f.getName());
            }
        }
    }

    @Nullable
    private static byte[] clipBytes(Keyframe k, File cacheDir) {
        File dir = new File(cacheDir, DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return null;
        }
        File clip = null;
        try {
            clip = File.createTempFile("clip", ".mp4", dir);
            KeyframeClip.write(k, clip, dir);
            return Files.readAllBytes(clip.toPath());
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            log("clip of " + k + " not written: " + e);
            return null;
        } finally {
            if (clip != null && !clip.delete()) {
                log("clip not removed: " + clip.getName());
            }
        }
    }

    /** The frame at the size asked for, never the source's full size where the platform can scale. */
    @Nullable
    private static Bitmap frame(MediaMetadataRetriever mmr, Keyframe k, int maxWidth) {
        int w = k.format.width;
        int h = k.format.height;
        if (maxWidth > 0 && w > maxWidth && h > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            int dh = Math.max(1, Math.round(h * (maxWidth / (float) w)));
            return mmr.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxWidth, dh);
        }
        Bitmap frame = mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
        if (frame == null || maxWidth <= 0 || frame.getWidth() <= maxWidth) {
            return frame;
        }
        int dh = Math.max(1, Math.round(frame.getHeight() * (maxWidth / (float) frame.getWidth())));
        Bitmap s = Bitmap.createScaledBitmap(frame, maxWidth, dh, true);
        if (s != frame) {
            frame.recycle();
        }
        return s;
    }

    /** The clip carries no rotation of its own: the source's is applied here. */
    private static Bitmap rotated(Bitmap frame, int degrees) {
        if (degrees % 360 == 0) {
            return frame;
        }
        Matrix m = new Matrix();
        m.postRotate(degrees);
        Bitmap r = Bitmap.createBitmap(frame, 0, 0, frame.getWidth(), frame.getHeight(), m, true);
        if (r != frame) {
            frame.recycle();
        }
        return r;
    }

    /** The clip's bytes as the retriever's source: nothing on disk while it reads. */
    private static final class BytesSource extends MediaDataSource {
        private final byte[] data;

        BytesSource(byte[] data) {
            this.data = data;
        }

        @Override
        public int readAt(long position, byte[] buffer, int offset, int size) {
            if (position >= data.length) {
                return -1;
            }
            int n = (int) Math.min(size, data.length - position);
            System.arraycopy(data, (int) position, buffer, offset, n);
            return n;
        }

        @Override
        public long getSize() {
            return data.length;
        }

        @Override
        public void close() {
            // Nothing held.
        }
    }

    private static void log(String m) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, m);
        }
    }
}
