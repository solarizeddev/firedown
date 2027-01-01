package com.solarized.firedown.manager;

import android.os.SystemClock;

import java.io.IOException;

/**
 * Waits a live stream's stitched preroll out before a recording starts: while
 * the segments the recording would start on are an ad ({@link StitchedAds}),
 * re-read the same media playlist every target duration until they are the
 * stream. The playlist is the session's own URL, which the recording then
 * opens: the same session, its preroll already played (a master would open a
 * new session with a new preroll, so a master is never waited on). A stream
 * with its video and audio in two playlists is waited on by both
 * ({@link #awaitPair}).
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

    /** The real clock (monotonic). */
    static final Clock WALL = new Clock() {
        @Override
        public long now() {
            return SystemClock.elapsedRealtime();
        }

        @Override
        public void sleep(long ms) throws InterruptedException {
            Thread.sleep(ms);
        }
    };

    private PrerollWait() {
    }

    /**
     * The wait for a pair: the video's playlist, then the audio's, read again
     * once the video's ad is over (a service stitches both alike, but one can
     * lag). Anything but a cleared video ends it: its outcome is the pair's.
     * {@code CLEARED} when either was waited out: both first copies are old.
     */
    public static Result awaitPair(String video, Fetch videoFetch, String audio, Fetch audioFetch,
                                   Clock clock, Stop stop) {
        Result v = await(video, videoFetch, clock, stop);
        if (v.outcome != Outcome.NO_AD && v.outcome != Outcome.CLEARED) {
            return v;
        }
        int reads = v.reads;
        if (v.outcome == Outcome.CLEARED) {
            String fresh = null;
            try {
                fresh = audioFetch.playlist();
                reads++;
            } catch (IOException | RuntimeException e) {
                // The recording's own load asks again.
            }
            if (fresh == null) {
                return new Result(Outcome.CLEARED, v.waitedMs, reads);
            }
            audio = fresh;
        }
        // One wait for the pair: the audio's gets what the video's left.
        Result a = await(audio, audioFetch, clock, stop, MAX_WAIT_MS - v.waitedMs);
        Outcome outcome = a.outcome == Outcome.NO_AD ? v.outcome : a.outcome;
        return new Result(outcome, v.waitedMs + a.waitedMs, reads + a.reads);
    }

    /**
     * @param first the playlist text already read (the download's probe)
     */
    public static Result await(String first, Fetch fetch, Clock clock, Stop stop) {
        return await(first, fetch, clock, stop, MAX_WAIT_MS);
    }

    private static Result await(String first, Fetch fetch, Clock clock, Stop stop, long maxMs) {
        StitchedAds.Edge edge = StitchedAds.atLiveEdge(first);
        if (!edge.ad) {
            return new Result(Outcome.NO_AD, 0, 0);
        }
        long start = clock.now();
        long poll = edge.targetDurationMs > 0 ? edge.targetDurationMs : DEFAULT_POLL_MS;
        long bound = maxMs;
        if (edge.remainingMs >= 0) {
            long needed = edge.remainingMs + StitchedAds.LIVE_EDGE_SEGMENTS * poll + MARGIN_MS;
            bound = Math.min(maxMs, needed);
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
