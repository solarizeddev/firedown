package com.solarized.firedown.glide;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A frame of a video that is not one flat colour, read with the platform's
 * MediaMetadataRetriever when the keyframe at a position was flat
 * ({@link FlatFrame}).
 *
 * <p>Every read is the exact frame ({@code OPTION_CLOSEST}): in a file spliced
 * from two encodes (an ad or a rating card before the film) a phone's keyframe
 * read returned solid green for every keyframe past the splice while the exact
 * frame was right. First at the position, then, for a film that really is
 * black there, 3, 10, 30 and 60 s later. Bounded by {@link #BUDGET_MS}: no step
 * starts after it.
 */
public final class FrameSearch {

    static final long[] LATER_US = {3_000_000L, 10_000_000L, 30_000_000L, 60_000_000L};
    static final long BUDGET_MS = 2_000;

    private FrameSearch() {
    }

    /**
     * The first frame that is not flat, scaled to fit {@code width} x
     * {@code height} (no limit when either is not positive), or null when
     * every frame tried was flat or none could be read.
     */
    @Nullable
    public static Bitmap unflat(@NonNull MediaMetadataRetriever mmr, long frameUs,
                                int width, int height) {
        long start = SystemClock.elapsedRealtime();
        long position = Math.max(0, frameUs);
        Bitmap frame = grab(mmr, position, MediaMetadataRetriever.OPTION_CLOSEST, width, height);
        if (usable(frame)) {
            return frame;
        }
        recycle(frame);
        long durationUs = durationUs(mmr);
        for (long later : LATER_US) {
            if (SystemClock.elapsedRealtime() - start > BUDGET_MS) {
                break;
            }
            long at = position + later;
            if (durationUs > 0 && at >= durationUs) {
                break;
            }
            frame = grab(mmr, at, MediaMetadataRetriever.OPTION_CLOSEST, width, height);
            if (usable(frame)) {
                return frame;
            }
            recycle(frame);
        }
        return null;
    }

    @Nullable
    static Bitmap grab(@NonNull MediaMetadataRetriever mmr, long us, int option,
                       int width, int height) {
        try {
            if (width > 0 && height > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                return mmr.getScaledFrameAtTime(us, option, width, height);
            }
            return mmr.getFrameAtTime(us, option);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean usable(@Nullable Bitmap frame) {
        return frame != null && !FlatFrame.is(frame);
    }

    private static void recycle(@Nullable Bitmap frame) {
        if (frame != null) {
            frame.recycle();
        }
    }

    private static long durationUs(@NonNull MediaMetadataRetriever mmr) {
        try {
            String ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return ms != null ? Long.parseLong(ms) * 1000L : 0L;
        } catch (RuntimeException e) {
            return 0L;
        }
    }
}
