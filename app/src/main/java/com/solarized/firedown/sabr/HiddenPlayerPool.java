package com.solarized.firedown.sabr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Hidden YouTube watch pages, at most {@link #MAX_OPEN} open at once, each
 * lent to the downloads of one video for as long as it takes its player to
 * hand over a stream session (its own stream URL with its own n, its
 * ustreamer config, client version, visitor and PO token). Every YouTube
 * download takes its session from here: the download needs nothing from the
 * page afterwards, so a lease ends as soon as the session arrives.
 *
 * <p>Ownership. Every page opened is closed exactly once, by
 * {@link #closeLease}, the only closer. It runs on the pool's single thread
 * ({@code main}), as do opening and every state change, so there are no
 * races between an open and a close. A lease is closed when: its session
 * arrives; it fails (the page reports a reason, the page's process dies);
 * its deadline passes ({@link #sweep}); or every download waiting on it
 * gives up. A page whose opening was abandoned before it ran is never
 * opened.</p>
 *
 * <p>Downloads of the same video in the same mode (normal or private) share
 * one lease. Private and normal never share. Leases waiting for a free slot
 * are served first come, first served.</p>
 *
 * <p>Pure Java (the GeckoView side is behind {@link Opener}), so the leak
 * and early-end cases are unit-tested with a fake opener and clock.</p>
 */
public final class HiddenPlayerPool {

    /** Hidden pages open at once, normal and private together. */
    public static final int MAX_OPEN = 2;
    /** From the page's opening to its player's first stream request. */
    public static final long LEASE_DEADLINE_MS = 60_000;
    /** From the page's opening to its content script saying it is there. */
    public static final long HELLO_DEADLINE_MS = 10_000;
    /** A page that died (its process killed, no hello) is opened again this many times. */
    public static final int REOPENS = 1;
    /** After a page's process dies (on a phone short of memory, Android's
     *  low-memory killer takes tab processes: seen on an A42 with ten
     *  downloads queued), one page at a time for this long, so the queue
     *  drains slower instead of losing pages again. */
    public static final long SINGLE_AFTER_DEATH_MS = 2 * 60_000;
    /** However long the queue, a download gives up after this. Ten queued
     *  downloads one page at a time (after a death), each page up to its
     *  60 s deadline, need up to ten minutes. */
    public static final long MAX_TOTAL_WAIT_MS = 10 * 60_000;

    /** A stream session as a real player holds it. */
    public static final class PlayerSession {
        public final String videoId;
        public final String streamingUrl;
        public final String ustreamerConfig;
        public final String clientVersion;
        public final String visitorData;
        public final String poToken;
        /** itag -> {lastModified, xtags} of the formats this session serves. */
        public final Map<Integer, String[]> formats;
        /** The player says the video is live now (videoDetails.isLive). */
        public final boolean live;

        public PlayerSession(String videoId, String streamingUrl, String ustreamerConfig,
                             String clientVersion, String visitorData, String poToken,
                             Map<Integer, String[]> formats) {
            this(videoId, streamingUrl, ustreamerConfig, clientVersion, visitorData, poToken, formats, false);
        }

        public PlayerSession(String videoId, String streamingUrl, String ustreamerConfig,
                             String clientVersion, String visitorData, String poToken,
                             Map<Integer, String[]> formats, boolean live) {
            this.live = live;
            this.videoId = videoId;
            this.streamingUrl = streamingUrl;
            this.ustreamerConfig = ustreamerConfig;
            this.clientVersion = clientVersion;
            this.visitorData = visitorData;
            this.poToken = poToken;
            this.formats = formats == null ? Collections.emptyMap() : formats;
        }
    }

    /** Why no session came. */
    public static final class SessionFailure extends Exception {
        public SessionFailure(String reason) { super(reason); }
    }

    /** Opens and closes the hidden pages (GeckoView in the app, a fake in tests). */
    public interface Opener {
        /** Opens a hidden page for the lease; returns its handle. Called on the pool thread. */
        Object open(String leaseId, String videoId, boolean privateMode) throws Exception;
        /** Closes it. Called exactly once per handle, on the pool thread. */
        void close(Object handle);
    }

    private final class Lease {
        final String id;
        final String videoId;
        final boolean privateMode;
        final CompletableFuture<PlayerSession> result = new CompletableFuture<>();
        Object handle;            // the open page, null while queued
        volatile long openedAt;   // read by the waiting download (queue time is not its wait)
        boolean helloSeen;
        int reopens;
        int waiters;
        boolean closed;

        Lease(String id, String videoId, boolean privateMode) {
            this.id = id;
            this.videoId = videoId;
            this.privateMode = privateMode;
        }

        String key() { return (privateMode ? "p:" : "n:") + videoId; }
    }

    private final Opener opener;
    private final Executor main;
    private final LongSupplier clock;
    private final AtomicLong ids = new AtomicLong();

    // Pool-thread state.
    private final Map<String, Lease> byId = new HashMap<>();
    private final Map<String, Lease> byKey = new HashMap<>();
    private final Deque<Lease> queued = new ArrayDeque<>();
    private int open;
    private long opened;      // pages opened, for the leak check
    private long closed;      // pages closed

    public HiddenPlayerPool(Opener opener, Executor main, LongSupplier clock) {
        this.opener = opener;
        this.main = main;
        this.clock = clock;
    }

    /**
     * The stream session for {@code videoId}, from a hidden page's player.
     * Blocks the calling (download) thread up to {@code timeoutMs}; gives up
     * early when {@code stop} says the download was stopped. The lease is
     * closed when the last download waiting on it is done with it.
     */
    public PlayerSession acquire(String videoId, boolean privateMode, long timeoutMs, BooleanSupplier stop)
            throws SessionFailure, InterruptedException {
        return acquire(videoId, privateMode, timeoutMs, stop, false);
    }

    /**
     * As above; {@code urgent} puts a lease that must be opened ahead of the
     * queue (a running download whose session the server asked to renew:
     * behind a batch of new downloads its stream would age out).
     */
    public PlayerSession acquire(String videoId, boolean privateMode, long timeoutMs, BooleanSupplier stop,
                                 boolean urgent) throws SessionFailure, InterruptedException {
        CompletableFuture<Lease> joined = new CompletableFuture<>();
        main.execute(() -> joined.complete(join(videoId, privateMode, urgent)));
        Lease lease;
        try {
            lease = joined.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException | InterruptedException e) {
            // The join may still run later: whatever it joins is left again,
            // or it would hold its page (and a slot) with no one waiting.
            joined.thenAccept(l -> main.execute(() -> leave(l)));
            if (e instanceof InterruptedException) throw (InterruptedException) e;
            throw new SessionFailure("pool unavailable");
        }
        // The wait counts from the page's opening: time spent queued behind
        // other downloads is not this download's to lose (capped overall).
        long start = clock.getAsLong();
        long hardEnd = start + MAX_TOTAL_WAIT_MS;
        try {
            while (true) {
                if (stop.getAsBoolean()) throw new SessionFailure("stopped");
                long now = clock.getAsLong();
                long opened = lease.openedAt;
                long end = Math.min(hardEnd, (opened > 0 ? opened : now) + timeoutMs);
                long left = end - now;
                if (left <= 0) throw new SessionFailure("no session in time");
                try {
                    return lease.result.get(Math.min(left, 250), TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignored) {
                    // Poll stop, and sweep from here too: a waiting download
                    // must not depend on a timer the system may defer.
                    sweep();
                } catch (ExecutionException e) {
                    Throwable c = e.getCause();
                    throw c instanceof SessionFailure ? (SessionFailure) c : new SessionFailure(String.valueOf(c));
                }
            }
        } finally {
            main.execute(() -> leave(lease));
        }
    }

    /** A hidden page's player handed over its session. */
    public void onSession(String leaseId, PlayerSession session) {
        main.execute(() -> {
            Lease lease = byId.get(leaseId);
            if (lease == null || lease.closed) return;          // late or unknown: ignored
            if (session == null || !lease.videoId.equals(session.videoId)) {
                closeLease(lease, "session for another video");
                return;
            }
            lease.result.complete(session);
            closeLease(lease, "session received");
        });
    }

    /** The hidden page's content script is there (the page loaded). */
    public void onHello(String leaseId) {
        main.execute(() -> {
            Lease lease = byId.get(leaseId);
            if (lease != null && !lease.closed) lease.helloSeen = true;
        });
    }

    /**
     * The page's process died (killed, crashed): it is opened again once,
     * ahead of the queue; the download waiting on it carries on.
     */
    public void onPageDied(String leaseId) {
        main.execute(() -> {
            singleUntil = clock.getAsLong() + SINGLE_AFTER_DEATH_MS;
            Lease lease = byId.get(leaseId);
            if (lease != null) reopenOrClose(lease, "page process died");
        });
    }

    /** Every private lease closes (the private tabs are being closed). */
    public void closePrivate(String reason) {
        main.execute(() -> {
            for (Lease lease : new ArrayList<>(byId.values())) {
                if (lease.privateMode) closeLease(lease, reason);
            }
        });
    }

    /** A hidden page reported that no session will come, or its process died. */
    public void onFailed(String leaseId, String reason) {
        main.execute(() -> {
            Lease lease = byId.get(leaseId);
            if (lease != null) closeLease(lease, reason);
        });
    }

    /** Closes every lease past its deadline. Run periodically. */
    public void sweep() {
        main.execute(() -> {
            long now = clock.getAsLong();
            for (Lease lease : new ArrayList<>(byId.values())) {
                if (lease.handle == null || lease.closed) continue;
                long age = now - lease.openedAt;
                if (age > LEASE_DEADLINE_MS) {
                    closeLease(lease, "deadline");
                } else if (!lease.helloSeen && lease.reopens < REOPENS && age > HELLO_DEADLINE_MS) {
                    // Once: a reopened page that is slow to load (a weak
                    // connection) gets the lease's whole deadline.
                    reopenOrClose(lease, "page never loaded");
                }
            }
            pump(); // the one-at-a-time window may have ended
        });
    }

    /** Closes everything (shutdown). */
    public void closeAll(String reason) {
        main.execute(() -> {
            for (Lease lease : new ArrayList<>(byId.values())) closeLease(lease, reason);
        });
    }

    /** {open, opened, closed, leases, queued}, on the pool thread (tests, the debug leak check). */
    public long[] counts() {
        return new long[]{open, opened, closed, byId.size(), queued.size()};
    }

    /** The lease ids open now (the extension is told these on reconnect). */
    public List<String> openLeaseIds() {
        List<String> out = new ArrayList<>();
        for (Lease l : byId.values()) if (l.handle != null && !l.closed) out.add(l.id);
        return out;
    }

    // ---- pool thread ----

    private Lease join(String videoId, boolean privateMode, boolean urgent) {
        String key = (privateMode ? "p:" : "n:") + videoId;
        Lease lease = byKey.get(key);
        if (lease == null || lease.closed) {
            lease = new Lease("L" + ids.incrementAndGet(), videoId, privateMode);
            byId.put(lease.id, lease);
            byKey.put(key, lease);
            if (urgent) queued.addFirst(lease); else queued.addLast(lease);
            pump();
        }
        lease.waiters++;
        return lease;
    }

    private void leave(Lease lease) {
        lease.waiters--;
        if (lease.waiters <= 0 && !lease.closed) closeLease(lease, "no one waiting");
    }

    /** Pool time until which one page at a time is open (a page died). */
    private long singleUntil = Long.MIN_VALUE;

    private void pump() {
        int cap = clock.getAsLong() < singleUntil ? 1 : MAX_OPEN;
        while (open < cap && !queued.isEmpty()) {
            Lease lease = queued.pollFirst();
            if (lease.closed) continue;                         // abandoned while queued: never opened
            try {
                lease.handle = opener.open(lease.id, lease.videoId, lease.privateMode);
            } catch (Exception e) {
                lease.handle = null;
                closeLease(lease, "open failed: " + e.getMessage());
                continue;
            }
            if (lease.handle == null) {
                closeLease(lease, "open failed");
                continue;
            }
            open++;
            opened++;
            lease.openedAt = clock.getAsLong();
        }
    }

    /** Closes the dead page and queues the lease to be opened again, once. */
    private void reopenOrClose(Lease lease, String reason) {
        if (lease.closed) return;
        if (lease.reopens >= REOPENS || lease.handle == null) {
            closeLease(lease, reason);
            return;
        }
        lease.reopens++;
        Object h = lease.handle;
        lease.handle = null;
        lease.helloSeen = false;
        // Not open until it is reopened: with one page at a time (a death)
        // it may wait behind another, and that wait is not its waiter's.
        lease.openedAt = 0;
        open--;
        closed++;
        try {
            opener.close(h);
        } catch (Exception ignored) {
            // the slot is free either way
        }
        queued.addFirst(lease);
        pump();
    }

    // ---- test hooks (run on the pool thread, wait for the answer) ----

    List<String> openLeaseIdsForTest() throws Exception {
        CompletableFuture<List<String>> f = new CompletableFuture<>();
        main.execute(() -> f.complete(openLeaseIds()));
        return f.get(2, TimeUnit.SECONDS);
    }

    String videoOfForTest(String leaseId) throws Exception {
        CompletableFuture<String> f = new CompletableFuture<>();
        main.execute(() -> {
            Lease l = byId.get(leaseId);
            f.complete(l == null ? null : l.videoId);
        });
        return f.get(2, TimeUnit.SECONDS);
    }

    /** The only closer. Idempotent. */
    private void closeLease(Lease lease, String reason) {
        if (lease.closed) return;
        lease.closed = true;
        queued.remove(lease);
        byId.remove(lease.id);
        if (byKey.get(lease.key()) == lease) byKey.remove(lease.key());
        if (lease.handle != null) {
            Object h = lease.handle;
            lease.handle = null;
            open--;
            closed++;
            try {
                opener.close(h);
            } catch (Exception ignored) {
                // closing is best effort; the slot is free either way
            }
        }
        lease.result.completeExceptionally(new SessionFailure(reason));   // no-op once completed
        pump();
    }
}
