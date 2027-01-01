package com.solarized.firedown.geckoview;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TransportStreamsTest {

    private static final long MINUTE = 60_000_000L;

    @Test
    public void aMinuteOfVideoIsAFile() {
        assertTrue(TransportStreams.isWholeVideo("mpegts", MINUTE, 640, 360));
        assertTrue(TransportStreams.isWholeVideo("mpegts", 90 * MINUTE, 1920, 1080));
    }

    @Test
    public void aPieceIsNot() {
        for (long s : new long[] {2, 6, 10, 30, 59}) {
            assertFalse(TransportStreams.isWholeVideo("mpegts", s * 1_000_000L, 640, 360));
        }
    }

    @Test
    public void anUnknownLengthIsNot() {
        assertFalse(TransportStreams.isWholeVideo("mpegts", 0, 640, 360));
        assertFalse(TransportStreams.isWholeVideo("mpegts", Long.MIN_VALUE, 640, 360));
    }

    @Test
    public void soundOrDataAloneIsNot() {
        assertFalse(TransportStreams.isWholeVideo("mpegts", 5 * MINUTE, 0, 0));
    }

    @Test
    public void onlyMpegTsIsAsked() {
        assertFalse(TransportStreams.isWholeVideo("iso5", 5 * MINUTE, 640, 360));
        assertFalse(TransportStreams.isWholeVideo("timed_id3", 5 * MINUTE, 640, 360));
        assertFalse(TransportStreams.isWholeVideo(null, 5 * MINUTE, 640, 360));
    }
}
