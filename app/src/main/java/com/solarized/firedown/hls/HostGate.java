package com.solarized.firedown.hls;

import java.io.Closeable;
import java.io.InterruptedIOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * What one server is asked for, over every HLS download: at most {@link #MOST}
 * segments at once, and nothing at all for as long as it said to wait (429,
 * 503). Such an answer also halves the number at once; every {@link #raiseMs}
 * without another one gives one back. {@link HttpReader}'s single streams (a
 * segment too large to hold, a pair of files) are not counted.
 */
final class HostGate {

    /** RFC 8216 10 asks for "a reasonable number of concurrent downloads (e.g., four)"; browsers use six. */
    static final int MOST = 6;
    /** The wait after a 429 or 503 that names none. */
    static final long DEFAULT_PAUSE_MS = 1_000;
    /** Mutable for the harness. */
    static long raiseMs = 30_000;

    private static final Map<String, HostGate> HOSTS = new ConcurrentHashMap<>();

    private int most = MOST;
    private int inside;
    private long opensNs = System.nanoTime();
    private long raiseNs;

    static HostGate of(String host) {
        return HOSTS.computeIfAbsent(host, h -> new HostGate());
    }

    /**
     * Waits until the server may be asked.
     *
     * @param segment counted against the number at once until the result is
     *                closed; a playlist only waits out a pause, so that a
     *                live reload is never behind segments
     */
    synchronized Closeable enter(boolean segment, BooleanSupplier halted) throws InterruptedIOException {
        while (true) {
            if (halted.getAsBoolean()) {
                throw new InterruptedIOException("stopped");
            }
            long now = System.nanoTime();
            if (most < MOST && now - raiseNs >= 0) {
                most++;
                raiseNs = now + raiseMs * 1_000_000;
            }
            if (now - opensNs >= 0 && (!segment || inside < most)) {
                break;
            }
            try {
                wait(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted");
            }
        }
        if (!segment) {
            return () -> { };
        }
        inside++;
        return this::leave;
    }

    private synchronized void leave() {
        inside--;
        notifyAll();
    }

    /** The server answered 429 or 503: {@code pauseMs} is its Retry-After, 0 when it named none. */
    synchronized void slowDown(long pauseMs) {
        long now = System.nanoTime();
        if (now - opensNs >= 0) {
            // Answers to requests already on their way when it paused are the same refusal.
            most = Math.max(1, most / 2);
        }
        long opens = now + (pauseMs > 0 ? pauseMs : DEFAULT_PAUSE_MS) * 1_000_000;
        if (opens - opensNs > 0) {
            opensNs = opens;
        }
        raiseNs = opensNs + raiseMs * 1_000_000;
    }
}
