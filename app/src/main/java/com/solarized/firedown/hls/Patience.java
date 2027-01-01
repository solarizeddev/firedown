package com.solarized.firedown.hls;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.function.BooleanSupplier;

/**
 * How long a failing request is tried again. Before the first sample is
 * written a few quick attempts: nothing is lost yet. After it the
 * file so far is lost if the download ends, so an outage (a tunnel, Wi-Fi
 * handing over to mobile data, a server restarting) is waited out: retries
 * go on, at most {@link #maxBackoffMs} apart, until it has lasted
 * {@link #outageMs}.
 *
 * <p>One object per run of failures: anything received starts a new one.
 *
 * <p>A live segment ({@link #live}) is waited for only as long as the server
 * keeps it, counted from when it was first asked for: a server that lets every
 * attempt time out would otherwise hold the recording for minutes.
 */
final class Patience {

    static final int MAX_ATTEMPTS = 4;
    /** Mutable for the harness. */
    static long outageMs = 3 * 60_000;
    static long maxBackoffMs = 8_000;

    private final boolean waitOutages;
    private final long outage;
    private final BooleanSupplier stopped;
    /** Attempts made at least, however long each took. */
    private int attempts = MAX_ATTEMPTS;
    private int failures;
    /** When the outage began: the first failure, or the request for a live segment. */
    private long clockNs;

    Patience(boolean waitOutages, BooleanSupplier stopped) {
        this(waitOutages, outageMs, stopped);
    }

    /** For a live segment asked for now, dropped by its server in about {@code outage} ms. */
    static Patience live(boolean waitOutages, long outage, BooleanSupplier stopped) {
        Patience p = new Patience(waitOutages, outage, stopped);
        if (waitOutages) {
            p.attempts = 2;
            p.clockNs = System.nanoTime();
        }
        return p;
    }

    private Patience(boolean waitOutages, long outage, BooleanSupplier stopped) {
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
        if (failures++ == 0 && attempts == MAX_ATTEMPTS) {
            clockNs = now;
        }
        boolean over = waitOutages
                ? failures >= attempts && (now - clockNs) / 1_000_000 >= outage
                : failures >= MAX_ATTEMPTS;
        if (over) {
            // A timeout is an InterruptedIOException to OkHttp and a stop to
            // everyone here.
            throw error instanceof InterruptedIOException
                    ? new IOException("no answer in time: " + error.getMessage(), error) : error;
        }
        HlsDownloader.backoff(failures, stopped, minWaitMs);
    }
}
