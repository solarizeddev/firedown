package com.solarized.firedown.glide;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.IOException;

/**
 * A video thumbnail that shows something: the frame asked for, or, when that
 * one is a single flat colour, one a little later.
 *
 * <p>A thumbnail is the first keyframe a couple of seconds in, to skip a black
 * opening. A film with a rating card and a slow title sequence has black
 * keyframes well past that (Pluto TV: at 5 and at 10 s).
 *
 * <p>A flat frame from MediaMetadataRetriever may also be no frame at all: in a
 * file spliced from two encodes (an ad or a card before the film: two sets of
 * H.264 parameters) an Exynos phone returned solid green for EVERY keyframe
 * past the splice, whatever it shows, while playback and FFmpeg were right. So
 * a flat platform frame is never searched on with the platform: FFmpeg reads
 * that position again, and searches from there.
 */
public final class FrameSearch {

    /** Where native's own choice lands for a negative position (thumbnailer.c
     *  THUMBNAIL_DEFAULT_OFFSET_US): later frames are counted from it. */
    private static final long AUTO_US = 3_000_000L;

    /** Added to the position asked for, in turn. Only a blank frame costs more
     *  than one decode, and never more than this many. */
    static final long[] STEPS_US = {0, 3_000_000L, 10_000_000L, 30_000_000L, 60_000_000L};

    /** How far a sample may be from the frame's mean and still be "the same
     *  colour", per channel: compression noise, a faint vignette. */
    private static final int TOLERANCE = 12;
    /** A frame is blank when fewer than one sample in this many differs. */
    private static final int ONE_IN = 50;
    private static final int COLUMNS = 48, ROWS = 27;

    private FrameSearch() {
    }

    public interface Grabber<T> {
        /** The first keyframe at or after the position; null when there is none. */
        @Nullable
        T at(long positionUs) throws IOException;
    }

    public interface Check<T> {
        boolean blank(T frame);
    }

    /** Given a frame that is not used after all. */
    public interface Discard<T> {
        void discard(T frame);
    }

    /**
     * @return the first frame that is not blank; the frame at {@code positionUs}
     *         when every one is, or the clip ends first; null when there is none
     * @throws IOException only from the first position: a later one failing
     *                     ends the search
     */
    @Nullable
    public static <T> T find(long positionUs, @NonNull Grabber<T> grabber, @NonNull Check<T> check,
                             @NonNull Discard<T> discard) throws IOException {
        T first = grabber.at(positionUs);
        if (first == null || !check.blank(first)) return first;
        long from = positionUs < 0 ? AUTO_US : positionUs;
        for (int i = 1; i < STEPS_US.length; i++) {
            T later;
            try {
                later = grabber.at(from + STEPS_US[i]);
            } catch (IOException | RuntimeException e) {
                return first;
            }
            if (later == null) return first;
            if (!check.blank(later)) {
                discard.discard(first);
                return later;
            }
            discard.discard(later);
        }
        return first;
    }

    /**
     * FFmpeg's frame in place of a blank platform one, or the platform's when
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
    public static boolean isBlank(@NonNull Bitmap frame) {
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
