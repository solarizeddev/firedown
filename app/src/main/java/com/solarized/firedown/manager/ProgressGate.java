package com.solarized.firedown.manager;

import android.os.SystemClock;

import com.solarized.firedown.data.repository.LiveProgressStore;

import java.util.function.LongSupplier;

/**
 * What ONE raw progress report of a download does — the whole cadence policy
 * of {@link DownloadTask#onProgress}, pure (clock injected) so every rule is
 * a JVM test:
 * <ul>
 *   <li>paced to one publish per {@link ProgressThrottle#INTERVAL_MS}, on a
 *       monotonic clock; the run's first report publishes at once;</li>
 *   <li>the first report of 100 % publishes at once, once a run;</li>
 *   <li>the first report with no total ({@code total < 0}) on a row not yet
 *       live publishes at once AND marks the row live (a state);</li>
 *   <li>a publish {@link LiveProgressStore#CHECKPOINT_MS} after the task's
 *       last row write also checkpoints the row (progress + size); any row
 *       write ({@link #noteWrite}) restarts that wait; a dropped report never
 *       checkpoints;</li>
 *   <li>{@link #reset} starts a new run (initialize / resume).</li>
 * </ul>
 * Strategies report raw; native downloader.c already limits its own calls to
 * one per 50 ms (transport, stall detection).
 */
final class ProgressGate {

    enum Decision {
        /** Paced out: nothing happens. */
        DROP,
        /** Update the live progress (store, bottom bar). */
        PUBLISH,
        /** PUBLISH, and checkpoint the row's progress and size. */
        PUBLISH_AND_CHECKPOINT,
        /** PUBLISH, and mark the row live (a state, written at once). */
        PUBLISH_AND_MARK_LIVE
    }

    /**
     * A report's percentage as the row and the store may hold it: 0..100.
     * A BACKSTOP: 101 is {@code Download.PROCESSING_PROGRESS}, the
     * "Finishing…" sentinel, and a checkpoint writing it would freeze the row
     * there (the checkpoint and the live overlay both stand down on 101). No
     * strategy is known to report over 100 today: native downloader.c clamps
     * its TIME progress to the total since b2e1e0de (ad-stitched VODs probe
     * short and reached 165 % before it — measured on a device again in
     * LiveProgressDeviceTest#anHlsDownloadNeverReportsOver100), and the byte
     * strategies divide by a server-stated length a misreporting server
     * could exceed. Clamped once, here, for every strategy — an overshoot to 99, not
     * 100: the download is still running, "100 %" would read as finished and
     * stuck, and would spend the forced first-100 % pass early. A real 100
     * (Mega, Deezer report it at the end) stays 100.
     */
    static int sanePercent(int percent) {
        return percent > 100 ? 99 : Math.max(0, percent);
    }

    private final LongSupplier mClock;
    private final ProgressThrottle mThrottle;
    private final long mCheckpointMs;
    private boolean mReported100;
    private long mLastWriteAt;

    ProgressGate() {
        this(SystemClock::elapsedRealtime, ProgressThrottle.INTERVAL_MS, LiveProgressStore.CHECKPOINT_MS);
    }

    ProgressGate(LongSupplier clock, long intervalMs, long checkpointMs) {
        mClock = clock;
        mThrottle = new ProgressThrottle(intervalMs, clock);
        mCheckpointMs = checkpointMs;
        mLastWriteAt = clock.getAsLong();
    }

    /** A new run (initialize / resume): its first report publishes, 100 %
     *  passes once again, and the checkpoint waits from now (the run's own
     *  state write). */
    synchronized void reset() {
        mThrottle.reset();
        mReported100 = false;
        mLastWriteAt = mClock.getAsLong();
    }

    /** The task wrote its row (any state write): the checkpoint waits from now. */
    synchronized void noteWrite() {
        mLastWriteAt = mClock.getAsLong();
    }

    /**
     * @param percent      the report's percentage
     * @param total        its total, negative when unknown (a live stream)
     * @param alreadyLive  whether the row is already marked live
     */
    synchronized Decision onReport(int percent, long total, boolean alreadyLive) {
        boolean becameLive = total < 0 && !alreadyLive;
        boolean first100 = percent >= 100 && !mReported100;
        if (!mThrottle.pass(becameLive || first100)) return Decision.DROP;
        if (first100) mReported100 = true;
        long now = mClock.getAsLong();
        if (becameLive) {
            mLastWriteAt = now;
            return Decision.PUBLISH_AND_MARK_LIVE;
        }
        if (now - mLastWriteAt >= mCheckpointMs) {
            mLastWriteAt = now;
            return Decision.PUBLISH_AND_CHECKPOINT;
        }
        return Decision.PUBLISH;
    }
}
