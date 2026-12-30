package com.solarized.firedown.manager;

import android.os.SystemClock;

import java.util.function.LongSupplier;

/**
 * A progress-report gate: at most one report per {@link #INTERVAL_MS}, the
 * first always. A download's cadence has ONE owner, {@code DownloadTask.
 * onProgress} (the strategies report raw); the media tasks (TaskRunnable, a
 * separate service) keep their own.
 *
 * <p>MONOTONIC ({@link SystemClock#elapsedRealtime()}). Every copy it
 * replaces read the wall clock ({@code System.currentTimeMillis()}) with
 * {@code now - lastUpdated > 1500}: a wall-clock jump BACKWARDS (a network
 * time correction, a time-zone fix, the user setting the time) froze every
 * report for as long as the jump while the download went on — the row, now
 * the live progress (LiveProgressStore) and its checkpoint. downloader.c's
 * own 50 ms tick already uses a monotonic clock (av_gettime_relative).
 */
public final class ProgressThrottle {

    /** What the strategies report at: DownloadTask's row checkpoint and the
     *  list's live progress are paced by it. */
    public static final long INTERVAL_MS = 1500;

    private final long mInterval;
    private final LongSupplier mClock;
    private boolean mStarted;
    private long mLast;

    public ProgressThrottle() {
        this(INTERVAL_MS, SystemClock::elapsedRealtime);
    }

    /** For tests: any interval, any clock. */
    ProgressThrottle(long intervalMs, LongSupplier clock) {
        mInterval = intervalMs;
        mClock = clock;
    }

    /** Whether to report now; {@code force} passes regardless (a caller's
     *  first-report and 100 % special cases). */
    public synchronized boolean pass(boolean force) {
        long now = mClock.getAsLong();
        if (force || !mStarted || now - mLast > mInterval) {
            mStarted = true;
            mLast = now;
            return true;
        }
        return false;
    }

    public boolean pass() {
        return pass(false);
    }

    /** Back to "the next report is the first" (a task reused for a new run). */
    public synchronized void reset() {
        mStarted = false;
    }
}
