package com.solarized.firedown.manager;

import java.io.IOException;

/**
 * Waits a live stream's stitched preroll out before a recording starts: while
 * the segments FFmpeg would start on are an ad ({@link StitchedAds}), re-read
 * the same media playlist every target duration until they are the stream.
 * The playlist is the session's own URL, which FFmpeg then opens: the same
 * session, its preroll already played (a master would open a new session
 * with a new preroll, so a master is never waited on).
 *
 * <p>Fails OPEN: no marker, a playlist that cannot be read, a Stop, or the
 * bound reached — the recording starts at once, as served. The bound is the
 * ad's stated remainder plus the edge's own segments and a margin, never
 * more than {@link #MAX_WAIT_MS}; an ad with no stated length gets the cap.
 *
 * <p>Pure Java (fetch, clock and stop injected): {@code PrerollWaitTest}
 * drives it with real Twitch playlists on a fake clock.
 */
public final class PrerollWait {

    /** The longest a recording waits for an ad to end. */
    public static final long MAX_WAIT_MS = 90_000;
    /** Added to the ad's stated remainder: the playlist lags the clock. */
    static final long MARGIN_MS = 10_000;
    /** Re-read interval when the playlist states no target duration. */
    static final long DEFAULT_POLL_MS = 2_000;
    /** A Stop is noticed within this. */
    static final long SLICE_MS = 100;

    /** How the wait ended. */
    public enum Outcome {
        /** The edge was the stream from the start: no wait. */
        NO_AD,
        /** An ad was waited out; the edge is the stream now. */
        CLEARED,
        /** The bound was reached with the ad still at the edge. */
        TIMED_OUT,
        /** A Stop / Delete arrived while waiting. */
        STOPPED,
        /** A re-read failed; the recording starts as served. */
        FAILED
    }

    public interface Fetch {
        String playlist() throws IOException;
    }

    public interface Clock {
        long now();

        void sleep(long ms) throws InterruptedException;
    }

    public interface Stop {
        boolean stopped();
    }

    public static final class Result {
        public final Outcome outcome;
        public final long waitedMs;
        public final int reads;

        Result(Outcome outcome, long waitedMs, int reads) {
            this.outcome = outcome;
            this.waitedMs = waitedMs;
            this.reads = reads;
        }

        @Override
        public String toString() {
            return outcome + " after " + waitedMs + " ms, " + reads + " re-read(s)";
        }
    }

    private PrerollWait() {
    }

    /**
     * @param first the playlist text already read (the download's probe)
     */
    public static Result await(String first, Fetch fetch, Clock clock, Stop stop) {
        StitchedAds.Edge edge = StitchedAds.atLiveEdge(first);
        if (!edge.ad) {
            return new Result(Outcome.NO_AD, 0, 0);
        }
        long start = clock.now();
        long poll = edge.targetDurationMs > 0 ? edge.targetDurationMs : DEFAULT_POLL_MS;
        long bound = MAX_WAIT_MS;
        if (edge.remainingMs >= 0) {
            long needed = edge.remainingMs + StitchedAds.LIVE_EDGE_SEGMENTS * poll + MARGIN_MS;
            bound = Math.min(MAX_WAIT_MS, needed);
        }
        int reads = 0;
        while (true) {
            long next = clock.now() + poll;
            while (clock.now() < next) {
                if (stop.stopped()) {
                    return new Result(Outcome.STOPPED, clock.now() - start, reads);
                }
                try {
                    clock.sleep(Math.min(SLICE_MS, next - clock.now()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return new Result(Outcome.STOPPED, clock.now() - start, reads);
                }
            }
            if (stop.stopped()) {
                return new Result(Outcome.STOPPED, clock.now() - start, reads);
            }
            String text;
            try {
                text = fetch.playlist();
            } catch (IOException | RuntimeException e) {
                return new Result(Outcome.FAILED, clock.now() - start, reads);
            }
            reads++;
            if (text == null) {
                return new Result(Outcome.FAILED, clock.now() - start, reads);
            }
            if (!StitchedAds.atLiveEdge(text).ad) {
                return new Result(Outcome.CLEARED, clock.now() - start, reads);
            }
            if (clock.now() - start >= bound) {
                return new Result(Outcome.TIMED_OUT, clock.now() - start, reads);
            }
        }
    }
}
