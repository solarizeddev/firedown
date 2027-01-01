package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.hls.Keyframe;
import com.solarized.firedown.hls.KeyframeClip;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.ProbeResult;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.util.HashMap;

/**
 * The picture of one {@link Keyframe}: a one-frame MP4 ({@link KeyframeClip})
 * read by the platform's MediaMetadataRetriever. The retriever only ever
 * parses boxes we wrote, whatever the source's container was (a TS segment,
 * FLV, AVI, Matroska), and the frame's bytes are the source's.
 *
 * <p>The writer writes a file: the clip exists on disk only while it is
 * written (it is read back and deleted at once, and the retriever reads the
 * bytes), and {@link #sweep} removes what a killed process left.
 */
public final class ClipFrame {

    private static final String TAG = "ClipFrame";
    private static final String DIR = "clip-frames";
    /** Bytes of a local file's keyframe search (four of it are read; a local read is cheap). */
    private static final int LOCAL_KEYFRAME_BYTES = 4 << 20;

    private ClipFrame() {}

    /**
     * The frame, at most {@code maxWidth} wide (0: its own size), turned as
     * the source says; null when none decodes or it is one flat colour.
     */
    @Nullable
    public static Bitmap decode(Keyframe k, File cacheDir, int maxWidth) {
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
            frame = rotated(frame, k.format.rotationDegrees);
            if (FlatFrame.is(frame)) {
                // One colour (a fade from black, a slate): the glyph says more.
                log("flat frame from " + k);
                frame.recycle();
                return null;
            }
            return frame;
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
     * @param positionUs where the frame is wanted (a Regenerate), 0 for the default
     */
    @Nullable
    public static Bitmap fromFile(FileChannel channel, File cacheDir, int maxWidth, long positionUs) {
        MediaProbe probe = new MediaProbe(NetworkModule.requireClient(), new HashMap<>());
        probe.setWantKeyframe(LOCAL_KEYFRAME_BYTES);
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
