package android.os;
/** ProgressThrottle's monotonic clock. */
public final class SystemClock {
    private SystemClock() {}
    public static long elapsedRealtime() { return System.nanoTime() / 1_000_000L; }
}
