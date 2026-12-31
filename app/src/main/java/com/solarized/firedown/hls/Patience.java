package com.solarized.firedown.hls;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * How long a failing request is tried again. Before the first sample is
 * written a few quick attempts: FFmpeg is waiting behind them. After it the
 * file so far is lost if the download ends, so an outage (a tunnel, Wi-Fi
 * handing over to mobile data, a server restarting) is waited out: retries
 * go on, at most {@link #maxBackoffMs} apart, until it has lasted
 * {@link #outageMs}.
 *
 * <p>One object per run of failures: anything received starts a new one.
 */
final class Patience {

    static final int MAX_ATTEMPTS = 4;
    /** Mutable for the harness. */
    static long outageMs = 3 * 60_000;
    static long maxBackoffMs = 8_000;

    private final boolean waitOutages;
    private final long outage;
    private final BooleanSupplier stopped;
    private int failures;
    private long firstFailureNs;

    Patience(boolean waitOutages, BooleanSupplier stopped) {
        this(waitOutages, outageMs, stopped);
    }

    /** An outage waited out for {@code outage} ms at most (a live segment the server drops soon). */
    Patience(boolean waitOutages, long outage, BooleanSupplier stopped) {
        this.waitOutages = waitOutages;
        this.outage = outage;
        this.stopped = stopped;
    }

    /** Waits before the next attempt, or throws {@code error} when it is time to give up. */
    void failed(IOException error) throws IOException {
        failed(error, 0);
    }

    /** As {@link #failed(IOException)}, waiting at least {@code minWaitMs} (a Retry-After). */
    void failed(IOException error, long minWaitMs) throws IOException {
        long now = System.nanoTime();
        if (failures++ == 0) {
            firstFailureNs = now;
        }
        boolean over = waitOutages
                ? failures >= MAX_ATTEMPTS && (now - firstFailureNs) / 1_000_000 >= outage
                : failures >= MAX_ATTEMPTS;
        if (over) {
            throw error;
        }
        HlsDownloader.backoff(failures, stopped, minWaitMs);
    }
}
