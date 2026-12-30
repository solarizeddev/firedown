package com.solarized.firedown.glide;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Whether a frame MediaMetadataRetriever returned is one flat colour, and so
 * not to be trusted as a video's thumbnail.
 *
 * <p>It may be a black frame, or no frame at all: in a file spliced from two
 * encodes (an ad or a rating card before the film: two sets of H.264
 * parameters) an Exynos phone returned solid green for EVERY keyframe past the
 * splice, whatever it shows, while playback and FFmpeg were right. So FFmpeg
 * reads the position again; it also skips frames that really are flat, by the
 * same test (thumbnailer.c, frame_is_flat).
 */
public final class FlatFrame {

    /** How far a sample may be from the frame's mean and still be "the same
     *  colour", per channel: compression noise, a faint vignette. */
    private static final int TOLERANCE = 12;
    /** A frame is flat when fewer than one sample in this many differs. */
    private static final int ONE_IN = 50;
    private static final int COLUMNS = 48, ROWS = 27;

    private FlatFrame() {
    }

    /**
     * FFmpeg's frame in place of a flat platform one, or the platform's when
     * there is none, or when it lies the other way: the native side ignores a
     * phone video's rotation, and black upright beats a picture on its side.
     */
    @NonNull
    public static Bitmap better(@NonNull Bitmap platform, @Nullable Bitmap ffmpeg) {
        return ffmpeg != null && sameWay(platform.getWidth(), platform.getHeight(),
                ffmpeg.getWidth(), ffmpeg.getHeight()) ? ffmpeg : platform;
    }

    static boolean sameWay(int w1, int h1, int w2, int h2) {
        return Integer.signum(w1 - h1) * Integer.signum(w2 - h2) >= 0;
    }

    /** Whether a frame is one flat colour, whatever the colour. */
    public static boolean is(@NonNull Bitmap frame) {
        int w = frame.getWidth(), h = frame.getHeight();
        if (w < 2 || h < 2 || frame.getConfig() == Bitmap.Config.HARDWARE) return false;
        int columns = Math.min(COLUMNS, w), rows = Math.min(ROWS, h);
        int[] line = new int[w];
        int[] samples = new int[columns * rows];
        for (int r = 0; r < rows; r++) {
            frame.getPixels(line, 0, w, 0, (int) ((r + 0.5) * h / rows), w, 1);
            for (int c = 0; c < columns; c++) {
                samples[r * columns + c] = line[(int) ((c + 0.5) * w / columns)];
            }
        }
        return isFlat(samples);
    }

    /** @param colors ARGB samples spread over the frame */
    static boolean isFlat(@NonNull int[] colors) {
        long red = 0, green = 0, blue = 0;
        for (int c : colors) {
            red += (c >> 16) & 0xff;
            green += (c >> 8) & 0xff;
            blue += c & 0xff;
        }
        int n = colors.length;
        int r = (int) (red / n), g = (int) (green / n), b = (int) (blue / n);
        int different = 0;
        for (int c : colors) {
            if (Math.abs(((c >> 16) & 0xff) - r) > TOLERANCE
                    || Math.abs(((c >> 8) & 0xff) - g) > TOLERANCE
                    || Math.abs((c & 0xff) - b) > TOLERANCE) {
                different++;
            }
        }
        return different * ONE_IN < n;
    }
}
