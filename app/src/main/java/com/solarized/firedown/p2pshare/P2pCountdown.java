package com.solarized.firedown.p2pshare;

/** The minutes an offer stays open, as the Send screen counts them down. */
public final class P2pCountdown {

    private static final long MINUTE_MS = 60_000;

    private P2pCountdown() {
    }

    /**
     * Whole minutes left, rounded up and never below 1: "open for 0 more
     * minutes" would be false while the offer still is.
     */
    public static int minutesLeft(long expiresAt, long now) {
        return (int) Math.max(1, (expiresAt - now + MINUTE_MS - 1) / MINUTE_MS);
    }

    /** How long until {@link #minutesLeft} says something else. */
    public static long nextTickMs(long expiresAt, long now) {
        long left = expiresAt - now;
        if (left <= 0) {
            return MINUTE_MS;
        }
        long rest = left % MINUTE_MS;
        return rest == 0 ? 1 : rest;
    }
}
