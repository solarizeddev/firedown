package com.solarized.firedown.geckoview;

import androidx.annotation.Nullable;

/**
 * Which MPEG-TS is a video of its own. A stream's pieces are MPEG-TS too, a few
 * seconds each and often under another name (.bin, .txt, an image's), so the
 * probe refuses the format; this is asked only for a file a video element
 * loaded itself (requests.js isWholeFileLoad).
 */
final class TransportStreams {

    /** Pieces are 2 to 10 seconds long, rarely 30. */
    static final long MIN_US = 60_000_000L;

    private TransportStreams() {
    }

    /** An unknown length (0 or less: an endless stream) is no whole video. */
    static boolean isWholeVideo(@Nullable String format, long durationUs, int width, int height) {
        return "mpegts".equals(format) && durationUs >= MIN_US && width > 0 && height > 0;
    }
}
