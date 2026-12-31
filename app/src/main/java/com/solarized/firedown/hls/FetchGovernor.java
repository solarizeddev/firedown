package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.io.InterruptedIOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * How many segments one download fetches ahead at once: a hill climb on
 * measured throughput, bounded by bytes in flight and by a cap per host
 * shared by every download. Small segments are bound by the round trip, so
 * more at once is faster; large ones by bandwidth, where more at once only
 * shares it.
 *
 * <ul>
 * <li>Starts at {@link #START}; the download fetches nothing ahead before its
 * first sample (the caller's rule).</li>
 * <li>Throughput is measured over windows ({@link #windowMs}, and at least
 * two fetches per slot). A climb by one is kept when the window after it
 * beat the window before by about half what one more slot gives a
 * round-trip-bound download ({@link #GAIN_SHARE}); else the limit steps back
 * and holds for {@link #holdMs}.</li>
 * <li>A climb kept by luck is taken back: after a climb that bought
 * nothing, the next trial goes DOWN by one, and the lower limit is kept when
 * it costs less than what that slot should have given. So the limit walks to
 * the smallest number that gives the throughput, not the highest that once
 * looked faster. (Judging over several windows, or against the noise they
 * showed, changed nothing in the harness once the trial down existed, and
 * slowed the climb a short download needs.)</li>
 * <li>No climb while the writer is the slow side (it waited for the network
 * less than {@link #WRITER_IDLE} of the phase); a trial down is still made.</li>
 * <li>The most at once is the bytes-in-flight target over the mean segment
 * size ({@link #BYTES_IN_FLIGHT}), never under {@link #START} and never over
 * {@link #maxPerHost}.</li>
 * <li>A 429 or a 503 tells the engine to slow down: the host gets no request
 * at all, from any download, for its Retry-After ({@link #DEFAULT_PAUSE_MS}
 * without one), and the limit halves, below {@link #START} if need be. A
 * transport failure halves it too, never below {@link #START}: a dropped
 * connection says nothing about how many at once the server takes, and from
 * 1 a climb back needs +50 % a step. After {@link #crowdedHoldMs} the limit
 * returns to {@link #START} at least, then climbs.</li>
 * <li>A live recording does not climb (its writer waits for the playlist,
 * not the network), and a host pause lasts one target duration at most: a
 * longer one would cost segments the server drops meanwhile.</li>
 * <li>The cap per host counts every download's fetches: a pair's two lanes,
 * two downloads from one CDN.</li>
 * </ul>
 *
 * <p>Waiting fetches are let through in their own order (the order of their
 * tickets, which is the file's), so a later segment never overtakes an
 * earlier one for a slot.
 *
 * <p>Pure Java with an injectable clock: the JDK harness runs it as is.
 */
public final class FetchGovernor {

    /** A source of monotonic time, in nanoseconds. */
    public interface Clock {
        long nanos();
    }

    static final int START = 3;
    /** Bytes in flight the limit aims at: small segments may climb, large ones stay near {@link #START}. */
    static final long BYTES_IN_FLIGHT = 8L << 20;
    /**
     * A climb from n is kept when it raised throughput by at least this share
     * of 1/n, what one more slot gives when the round trip is all that binds:
     * from 3, +17 %; from 11, +4.5 %.
     */
    static final double GAIN_SHARE = 0.5;
    /** Below this share of a phase spent waiting for the network, the writer is the slow side. */
    static final double WRITER_IDLE = 0.15;
    /** Windows a phase (the measure before a trial, the trial) is judged over. */
    static final int PHASE_WINDOWS = 1;
    /** A line per decision (limit, throughput before and after, reason), or null. */
    @Nullable
    public static volatile Consumer<String> trace;
    /** Fetches at once from one host, over every download. Mutable for the harness. */
    static int maxPerHost = 12;
    /** A measurement window. Mutable for the harness. */
    static long windowMs = 2_000;
    /** After a climb that bought nothing, the wait before the next try. Mutable for the harness. */
    static long holdMs = 15_000;
    /** After a 429 / 503 / failure, the wait before climbing again. Mutable for the harness. */
    static long crowdedHoldMs = 30_000;

    /** A 429 or 503 with no Retry-After: the host is left alone this long. */
    static final long DEFAULT_PAUSE_MS = 1_000;
    /** The longest a Retry-After is waited out. */
    static final long MAX_PAUSE_MS = 30_000;

    private static final Object LOCK = new Object();
    private static final Map<String, Integer> HOST_IN_FLIGHT = new HashMap<>();
    /** A host that asked to slow down: no request to it before this time ({@link #pauseClock} nanos). */
    private static final Map<String, Long> HOST_PAUSED_UNTIL = new HashMap<>();
    /** The clock of host pauses, shared by every download. Mutable for the harness. */
    static Clock pauseClock = System::nanoTime;

    private final Clock clock;
    /** A fixed number at once (the harness's reference runs), or 0 to climb. */
    private final int fixed;
    private final TreeSet<Long> waiting = new TreeSet<>();
    private long nextTicket;

    // Guarded by LOCK.
    private int limit;
    private int inFlight;
    private int highest;
    private long segments;
    private long segmentBytes;
    private long windowStart;
    private long windowBytes;
    private int windowFetches;
    private long windowWaitNs;
    /** The limit before the trial being measured, or -1 when measuring at the limit. */
    private int trialFrom = -1;
    /** The phase's window rates so far. */
    private final double[] phaseRates = new double[PHASE_WINDOWS];
    private int phaseCount;
    private long phaseNs;
    private long phaseWaitNs;
    /** The mean of the phase measured at the current limit; 0 when unknown. */
    private double baseline;
    /** A live recording: no climb, pauses of {@link #livePauseMs} at most. */
    private boolean live;
    private long livePauseMs;
    /** The next trial goes up (true) or down. */
    private boolean nextUp = true;
    private long holdUntil;
    private boolean troubleInWindow;
    private String reason = "start";
    // Time-weighted mean of the limit.
    private long weightedSince;
    private double weightedSum;
    private long weightedNs;

    /** @param fixed that many at once, never more or fewer; 0 to climb from {@link #START} */
    public FetchGovernor(Clock clock, int fixed) {
        this.clock = clock;
        this.fixed = Math.max(0, fixed);
        limit = fixed > 0 ? fixed : Math.min(START, maxPerHost);
        highest = limit;
        reason = fixed > 0 ? "fixed" : "start";
        long now = clock.nanos();
        windowStart = now;
        weightedSince = now;
    }

    /** A ticket in the file's order, taken when the fetch is planned. */
    public long ticket() {
        synchronized (LOCK) {
            return nextTicket++;
        }
    }

    /**
     * Waits until this ticket is the earliest waiting one and a slot is free
     * (this download's limit, the host's cap over every download).
     *
     * @return false when {@code halted} turned true first
     */
    public boolean acquire(long ticket, String host, BooleanSupplier halted) throws InterruptedIOException {
        synchronized (LOCK) {
            waiting.add(ticket);
            try {
                while (true) {
                    if (halted.getAsBoolean()) {
                        return false;
                    }
                    int onHost = HOST_IN_FLIGHT.getOrDefault(host, 0);
                    if (!pausedLocked(host) && waiting.first() == ticket && inFlight < limit && onHost < Math.max(maxPerHost, fixed)) {
                        inFlight++;
                        HOST_IN_FLIGHT.put(host, onHost + 1);
                        return true;
                    }
                    try {
                        LOCK.wait(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("interrupted");
                    }
                }
            } finally {
                waiting.remove(ticket);
                LOCK.notifyAll();
            }
        }
    }

    /**
     * Waits while the host has asked to slow down (a 429 or 503): every
     * request to it from any download, fetched ahead or in turn, playlists
     * too, a download that is only loading its first playlist included.
     */
    public static void awaitHost(String host, BooleanSupplier halted) throws InterruptedIOException {
        synchronized (LOCK) {
            while (pausedLocked(host) && !halted.getAsBoolean()) {
                try {
                    LOCK.wait(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("interrupted");
                }
            }
        }
    }

    private static boolean pausedLocked(String host) {
        Long until = HOST_PAUSED_UNTIL.get(host);
        if (until == null) {
            return false;
        }
        if (pauseClock.nanos() - until >= 0) {
            HOST_PAUSED_UNTIL.remove(host);
            return false;
        }
        return true;
    }

    /** A fetch that held a slot ended: {@code bytes} came (0 for a failure). */
    public void release(String host, long bytes) {
        synchronized (LOCK) {
            inFlight--;
            int onHost = HOST_IN_FLIGHT.getOrDefault(host, 1) - 1;
            if (onHost <= 0) {
                HOST_IN_FLIGHT.remove(host);
            } else {
                HOST_IN_FLIGHT.put(host, onHost);
            }
            if (bytes > 0) {
                segments++;
                segmentBytes += bytes;
                windowBytes += bytes;
                windowFetches++;
            }
            evaluate();
            LOCK.notifyAll();
        }
    }

    /** The writer waited this long for a segment to arrive. */
    public void writerWaited(long ns) {
        synchronized (LOCK) {
            windowWaitNs += ns;
        }
    }

    /** A fetch failed: halve, not below {@link #START}. */
    public void trouble(String why) {
        trouble(why, null, 0, START);
    }

    /**
     * A live recording: the limit stays where it is and a host pause lasts
     * at most {@code maxPauseMs} (one target duration; 0 for no cap).
     */
    public void setLive(long maxPauseMs) {
        synchronized (LOCK) {
            live = true;
            livePauseMs = maxPauseMs;
            reason = "live";
        }
    }

    /**
     * The server asked to slow down (429, 503): the host gets no request at
     * all for {@code pauseMs} (its Retry-After, else {@link #DEFAULT_PAUSE_MS};
     * at most {@link #MAX_PAUSE_MS}), from this download or any other, and
     * this download halves.
     */
    public void slowDown(String why, String host, long pauseMs) {
        trouble(why, host, pauseMs > 0 ? pauseMs : DEFAULT_PAUSE_MS, 1);
    }

    private void trouble(String why, @Nullable String host, long pauseMs, int floor) {
        synchronized (LOCK) {
            if (host != null && pauseMs > 0) {
                long cap = live && livePauseMs > 0 ? Math.min(MAX_PAUSE_MS, livePauseMs) : MAX_PAUSE_MS;
                long until = pauseClock.nanos() + Math.min(cap, pauseMs) * 1_000_000;
                Long was = HOST_PAUSED_UNTIL.get(host);
                if (was == null || until - was > 0) {
                    HOST_PAUSED_UNTIL.put(host, until);
                }
            }
            if (fixed > 0) {
                reason = why;
                LOCK.notifyAll();
                return;
            }
            troubleInWindow = true;
            int halved = Math.max(Math.min(floor, limit), limit / 2);
            if (halved < limit) {
                setLimit(halved);
            }
            resetPhase();
            baseline = 0;
            nextUp = true;
            holdUntil = clock.nanos() + crowdedHoldMs * 1_000_000;
            reason = why;
            say(why, limit, limit, 0, 0);
            LOCK.notifyAll();
        }
    }

    /** The most at once: bytes in flight over the mean segment, START at least, the host cap at most. */
    int ceiling() {
        if (fixed > 0) {
            return fixed;
        }
        if (segments == 0) {
            return Math.min(START, maxPerHost);
        }
        long mean = Math.max(1, segmentBytes / segments);
        long bySize = (BYTES_IN_FLIGHT + mean - 1) / mean;
        return (int) Math.max(Math.min(START, maxPerHost), Math.min(maxPerHost, bySize));
    }

    private void evaluate() {
        if (fixed > 0) {
            return;
        }
        long now = clock.nanos();
        long elapsed = now - windowStart;
        if (elapsed < windowMs * 1_000_000 || windowFetches < 2 * limit) {
            return;
        }
        double rate = windowBytes * 1e9 / elapsed;
        boolean trouble = troubleInWindow;
        long waitNs = windowWaitNs;
        windowStart = now;
        windowBytes = 0;
        windowFetches = 0;
        windowWaitNs = 0;
        troubleInWindow = false;
        window(rate, elapsed, waitNs, trouble);
        if (trouble || live) {
            return;
        }
        if (limit < START && now >= holdUntil) {
            // Back from a 429's halving: START needs no proof.
            say("back to start", limit, START, 0, rate);
            setLimit(START);
            resetPhase();
            baseline = 0;
            return;
        }
        int ceiling = ceiling();
        if (limit > ceiling) {
            say("size", limit, ceiling, baseline, rate);
            setLimit(ceiling);
            resetPhase();
            baseline = 0;
            reason = "size";
            return;
        }
        phaseRates[phaseCount++] = rate;
        phaseNs += elapsed;
        phaseWaitNs += waitNs;
        if (phaseCount < PHASE_WINDOWS) {
            return;
        }
        double mean = 0;
        for (double r : phaseRates) {
            mean += r;
        }
        mean /= PHASE_WINDOWS;
        boolean writerBound = (double) phaseWaitNs / Math.max(1, phaseNs) < WRITER_IDLE;
        int from = trialFrom;
        resetPhase();
        if (from >= 0 && limit > from) {
            double need = GAIN_SHARE / from;
            if (mean >= baseline * (1 + need)) {
                say("gain", from, limit, baseline, mean);
                reason = "gain";
                nextUp = true;
            } else {
                say("no gain", limit, from, baseline, mean);
                setLimit(from);
                reason = "no gain at " + (from + 1);
                holdUntil = now + holdMs * 1_000_000;
                nextUp = false;
                // The measure at the lower limit starts again.
                baseline = 0;
                return;
            }
        } else if (from >= 0) {
            // A trial down: kept when the slot it took gave less than its share.
            if (mean >= baseline * (1 - GAIN_SHARE / limit)) {
                say("down", from, limit, baseline, mean);
                reason = "down";
                nextUp = false;
            } else {
                say("down cost", limit, from, baseline, mean);
                setLimit(from);
                reason = "needs " + from;
                holdUntil = now + holdMs * 1_000_000;
                nextUp = true;
                baseline = 0;
                return;
            }
        }
        baseline = mean;
        if (now < holdUntil) {
            return;
        }
        boolean up = nextUp && !writerBound && limit < ceiling;
        if (!up && writerBound) {
            reason = "writer";
        } else if (!up && limit >= ceiling) {
            reason = ceiling >= maxPerHost ? "host cap" : "size";
        }
        if (up) {
            trialFrom = limit;
            setLimit(limit + 1);
        } else if (limit > START) {
            // Down: a climb that bought nothing, a writer that is the slow
            // side, or the top reached: is the last slot still worth it?
            trialFrom = limit;
            setLimit(limit - 1);
        } else {
            nextUp = true;
        }
    }

    private void resetPhase() {
        phaseCount = 0;
        phaseNs = 0;
        phaseWaitNs = 0;
        trialFrom = -1;
    }

    /** One line per window: limit, throughput, the writer's wait share. */
    private void window(double rate, long elapsedNs, long waitNs, boolean trouble) {
        Consumer<String> t = trace;
        if (t != null) {
            t.accept(String.format(Locale.ROOT, "fetch window: limit %d, %.0f KB/s, writer waited %.0f%%%s (%s)",
                    limit, rate / 1024, 100.0 * waitNs / Math.max(1, elapsedNs),
                    trouble ? ", trouble" : "", reason));
        }
    }

    private static void say(String what, int from, int to, double before, double after) {
        Consumer<String> t = trace;
        if (t != null) {
            t.accept(String.format(Locale.ROOT, "fetch %s: %d -> %d, %.0f -> %.0f KB/s",
                    what, from, to, before / 1024, after / 1024));
        }
    }

    private void setLimit(int next) {
        long now = clock.nanos();
        weightedSum += (double) limit * (now - weightedSince);
        weightedNs += now - weightedSince;
        weightedSince = now;
        limit = next;
        highest = Math.max(highest, next);
    }

    public int limit() {
        synchronized (LOCK) {
            return limit;
        }
    }

    /** The queue of planned segments behind the fetches: room for two rounds. */
    public int queueSize(int floor) {
        synchronized (LOCK) {
            return Math.max(floor, 2 * limit + 2);
        }
    }

    /** For the done line: fetch=max/mean and why it stopped climbing. */
    public String summary() {
        synchronized (LOCK) {
            long now = clock.nanos();
            double sum = weightedSum + (double) limit * (now - weightedSince);
            long ns = weightedNs + (now - weightedSince);
            double mean = ns > 0 ? sum / ns : limit;
            return String.format(Locale.ROOT, "fetch=%d/%.1f (%s)", highest, mean, reason);
        }
    }

    int highest() {
        synchronized (LOCK) {
            return highest;
        }
    }
}
