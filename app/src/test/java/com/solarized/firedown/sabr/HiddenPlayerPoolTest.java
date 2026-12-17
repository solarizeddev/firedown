package com.solarized.firedown.sabr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The pool's ownership rules: every page opened is closed exactly once, at
 * most MAX_OPEN are open, nothing is left behind by a cancel, a failure, a
 * deadline or a queue, and a download waiting on its session never loses it
 * early.
 */
public class HiddenPlayerPoolTest {

    /** Opens fake pages and records every open and close. */
    static final class FakeOpener implements HiddenPlayerPool.Opener {
        final List<String> opened = Collections.synchronizedList(new ArrayList<>());
        final Map<Object, Integer> closes = Collections.synchronizedMap(new HashMap<>());
        volatile boolean failOpen;
        int maxOpenSeen;
        int openNow;

        @Override
        public synchronized Object open(String leaseId, String videoId, boolean privateMode) throws Exception {
            if (failOpen) throw new Exception("boom");
            String handle = "page-" + leaseId + "#" + opened.size();
            opened.add(handle);
            openNow++;
            maxOpenSeen = Math.max(maxOpenSeen, openNow);
            return handle;
        }

        @Override
        public synchronized void close(Object handle) {
            closes.merge(handle, 1, Integer::sum);
            openNow--;
        }

        synchronized void assertEachClosedOnce() {
            for (String handle : opened) {
                Integer n = closes.get(handle);
                assertEquals(handle + " closed exactly once", Integer.valueOf(1), n);
            }
            assertEquals(opened.size(), closes.size());
        }
    }

    /** The pool's thread: one serial executor, like the main thread. */
    private ExecutorService poolThread;
    private FakeOpener opener;
    private AtomicLong now;
    private HiddenPlayerPool pool;
    private ExecutorService downloads;

    @Before
    public void setUp() {
        poolThread = Executors.newSingleThreadExecutor();
        opener = new FakeOpener();
        now = new AtomicLong(1_000_000);
        pool = new HiddenPlayerPool(opener, poolThread, now::get);
        downloads = Executors.newCachedThreadPool();
    }

    private static HiddenPlayerPool.PlayerSession session(String videoId) {
        return new HiddenPlayerPool.PlayerSession(videoId, "https://rr1.googlevideo.com/videoplayback?ei=E&n=N",
                "cfg", "2.2026", "visitor", "token", Collections.emptyMap());
    }

    /** Runs a task on the pool thread and waits, so tests read settled state. */
    private void settle() throws Exception {
        poolThread.submit(() -> { }).get(2, TimeUnit.SECONDS);
    }

    private long[] counts() throws Exception {
        CompletableFuture<long[]> f = new CompletableFuture<>();
        poolThread.execute(() -> f.complete(pool.counts()));
        return f.get(2, TimeUnit.SECONDS);
    }

    /** Waits until the pool has opened {@code n} pages in total. */
    private void awaitOpened(int n) throws Exception {
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end) {
            if (opener.opened.size() >= n) { settle(); return; }
            Thread.sleep(10);
        }
        fail("expected " + n + " pages opened, got " + opener.opened.size());
    }

    /** Every open page's content script says hello. */
    private void helloAll() throws Exception {
        for (String id : pool.openLeaseIdsForTest()) pool.onHello(id);
        settle();
    }

    private Future<HiddenPlayerPool.PlayerSession> download(String videoId, boolean priv, AtomicBoolean stop) {
        return downloads.submit(() -> pool.acquire(videoId, priv, 5_000, stop::get));
    }

    private void assertNothingLeft() throws Exception {
        settle();
        long[] c = counts();
        assertEquals("pages open", 0, c[0]);
        assertEquals("opened == closed", c[1], c[2]);
        assertEquals("leases", 0, c[3]);
        assertEquals("queued", 0, c[4]);
        opener.assertEachClosedOnce();
    }

    @Test
    public void session_arrives_pageClosedOnce_downloadGetsIt() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vid00000001", false, new AtomicBoolean());
        awaitOpened(1);
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vid00000001"));
        assertEquals("vid00000001", d.get(3, TimeUnit.SECONDS).videoId);
        assertNothingLeft();
    }

    @Test
    public void atMostMaxOpen_restQueue_firstComeFirstServed() throws Exception {
        List<Future<HiddenPlayerPool.PlayerSession>> ds = new ArrayList<>();
        for (int i = 1; i <= 5; i++) ds.add(download("video0000" + i + "x", false, new AtomicBoolean()));
        awaitOpened(HiddenPlayerPool.MAX_OPEN);
        Thread.sleep(100);
        assertEquals(HiddenPlayerPool.MAX_OPEN, opener.opened.size());
        // Serve every page as it opens: all five complete, never more than two open.
        for (int served = 0; served < 5; ) {
            settle();
            List<String> live = pool.openLeaseIdsForTest();
            for (String id : live) {
                String vid = pool.videoOfForTest(id);
                pool.onSession(id, session(vid));
                served++;
            }
            if (live.isEmpty()) Thread.sleep(10);
        }
        for (Future<HiddenPlayerPool.PlayerSession> d : ds) assertNotNull(d.get(3, TimeUnit.SECONDS));
        assertTrue(opener.maxOpenSeen <= HiddenPlayerPool.MAX_OPEN);
        assertNothingLeft();
    }

    @Test
    public void sameVideo_sameMode_sharesOnePage_privateDoesNot() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = download("vidSHARED01", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> b = download("vidSHARED01", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> p = download("vidSHARED01", true, new AtomicBoolean());
        awaitOpened(2);
        assertEquals("one page per mode", 2, opener.opened.size());
        for (String id : pool.openLeaseIdsForTest()) pool.onSession(id, session("vidSHARED01"));
        assertNotNull(a.get(3, TimeUnit.SECONDS));
        assertNotNull(b.get(3, TimeUnit.SECONDS));
        assertNotNull(p.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void cancelWhileLoading_closesThePage() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        Future<HiddenPlayerPool.PlayerSession> d = download("vidCANCEL01", false, stop);
        awaitOpened(1);
        stop.set(true);
        try {
            d.get(3, TimeUnit.SECONDS);
            fail("a stopped download gets no session");
        } catch (java.util.concurrent.ExecutionException e) {
            assertTrue(e.getCause() instanceof HiddenPlayerPool.SessionFailure);
        }
        assertNothingLeft();
    }

    @Test
    public void cancelWhileQueued_neverOpens() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = download("vidBUSY0001", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> b = download("vidBUSY0002", false, new AtomicBoolean());
        awaitOpened(2);
        AtomicBoolean stop = new AtomicBoolean();
        Future<HiddenPlayerPool.PlayerSession> c = download("vidQUEUED01", false, stop);
        Thread.sleep(100);
        stop.set(true);
        try { c.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        for (String id : pool.openLeaseIdsForTest()) pool.onSession(id, session(pool.videoOfForTest(id)));
        a.get(3, TimeUnit.SECONDS);
        b.get(3, TimeUnit.SECONDS);
        assertEquals("the queued lease was never opened", 2, opener.opened.size());
        assertNothingLeft();
    }

    @Test
    public void oneOfTwoSharers_cancels_theOtherStillGetsTheSession() throws Exception {
        AtomicBoolean stopA = new AtomicBoolean();
        Future<HiddenPlayerPool.PlayerSession> a = download("vidTWOWAIT1", false, stopA);
        Future<HiddenPlayerPool.PlayerSession> b = download("vidTWOWAIT1", false, new AtomicBoolean());
        awaitOpened(1);
        stopA.set(true);
        try { a.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        settle();
        assertEquals("the page stays for the other download", 1, pool.openLeaseIdsForTest().size());
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vidTWOWAIT1"));
        assertNotNull(b.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void pageFails_downloadFailsWithTheReason_pageClosed() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidAGEGATE1", false, new AtomicBoolean());
        awaitOpened(1);
        pool.onFailed(pool.openLeaseIdsForTest().get(0), "age gate");
        try {
            d.get(3, TimeUnit.SECONDS);
            fail();
        } catch (java.util.concurrent.ExecutionException e) {
            assertEquals("age gate", e.getCause().getMessage());
        }
        assertNothingLeft();
    }

    @Test
    public void deadline_closesAStuckPage_andFreesTheSlotForTheNext() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = download("vidSTUCK001", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> b = download("vidSTUCK002", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> c = download("vidNEXT0001", false, new AtomicBoolean());
        awaitOpened(2);
        now.addAndGet(HiddenPlayerPool.LEASE_DEADLINE_MS + 1);
        pool.sweep();
        awaitOpened(3);
        try { a.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        try { b.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vidNEXT0001"));
        assertNotNull(c.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void sweepBeforeTheDeadline_closesNothing() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidSLOW0001", false, new AtomicBoolean());
        awaitOpened(1);
        helloAll();
        now.addAndGet(HiddenPlayerPool.LEASE_DEADLINE_MS - 1);
        pool.sweep();
        settle();
        assertEquals("a page still within its deadline is kept", 1, pool.openLeaseIdsForTest().size());
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vidSLOW0001"));
        assertNotNull(d.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void pageProcessDies_reopenedOnce_downloadStillSucceeds() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidKILLED01", false, new AtomicBoolean());
        awaitOpened(1);
        pool.onPageDied(pool.openLeaseIdsForTest().get(0));
        awaitOpened(2);
        assertEquals("the same lease, on a new page", 1, pool.openLeaseIdsForTest().size());
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vidKILLED01"));
        assertNotNull(d.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void afterAPageDies_onePageAtATime_thenTwoAgain() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = download("vidLOWMEM01", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> b = download("vidLOWMEM02", false, new AtomicBoolean());
        awaitOpened(2);
        pool.onPageDied(pool.openLeaseIdsForTest().get(0));   // short of memory
        settle();
        assertEquals("the dead page's lease waits for the one still open", 1, pool.openLeaseIdsForTest().size());
        String other = pool.openLeaseIdsForTest().get(0);
        pool.onSession(other, session(pool.videoOfForTest(other)));
        awaitOpened(3);
        assertEquals("then reopened, alone", 1, pool.openLeaseIdsForTest().size());
        String reopened = pool.openLeaseIdsForTest().get(0);
        pool.onSession(reopened, session(pool.videoOfForTest(reopened)));
        assertNotNull(a.get(3, TimeUnit.SECONDS));
        assertNotNull(b.get(3, TimeUnit.SECONDS));
        // Still inside the window: two new downloads, one page at a time.
        Future<HiddenPlayerPool.PlayerSession> c = download("vidLOWMEM03", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> d = download("vidLOWMEM04", false, new AtomicBoolean());
        awaitOpened(4);
        assertEquals("one at a time while the window lasts", 1, pool.openLeaseIdsForTest().size());
        String cId = pool.openLeaseIdsForTest().get(0);
        pool.onSession(cId, session(pool.videoOfForTest(cId)));
        awaitOpened(5);
        String dId = pool.openLeaseIdsForTest().get(0);
        pool.onSession(dId, session(pool.videoOfForTest(dId)));
        assertNotNull(c.get(3, TimeUnit.SECONDS));
        assertNotNull(d.get(3, TimeUnit.SECONDS));
        // After it, two at a time again.
        now.addAndGet(HiddenPlayerPool.SINGLE_AFTER_DEATH_MS + 1);
        Future<HiddenPlayerPool.PlayerSession> e = download("vidLOWMEM05", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> f = download("vidLOWMEM06", false, new AtomicBoolean());
        awaitOpened(7);
        assertEquals("two at a time again after the window", 2, pool.openLeaseIdsForTest().size());
        for (String id : new java.util.ArrayList<>(pool.openLeaseIdsForTest())) pool.onSession(id, session(pool.videoOfForTest(id)));
        assertNotNull(e.get(3, TimeUnit.SECONDS));
        assertNotNull(f.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void reopenWaitingBehindAnotherPage_isNotCountedAgainstItsDownload() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = download("vidWAITRE01", false, new AtomicBoolean());
        awaitOpened(1);
        String dead = pool.openLeaseIdsForTest().get(0);
        now.addAndGet(3_000);
        Future<HiddenPlayerPool.PlayerSession> b = download("vidWAITRE02", false, new AtomicBoolean());
        awaitOpened(2);
        pool.onPageDied(dead);                       // queued behind the other page (one at a time)
        settle();
        now.addAndGet(3_000);                        // past a's 5 s from its first opening, inside b's
        pool.sweep();
        settle();
        Thread.sleep(600);                           // the waiters poll every 250 ms
        String other = pool.openLeaseIdsForTest().get(0);
        pool.onSession(other, session(pool.videoOfForTest(other)));
        awaitOpened(3);
        String reopened = pool.openLeaseIdsForTest().get(0);
        pool.onSession(reopened, session(pool.videoOfForTest(reopened)));
        assertNotNull(a.get(3, TimeUnit.SECONDS));
        assertNotNull(b.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void pageDiesTwice_downloadFails_nothingLeft() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidKILLED02", false, new AtomicBoolean());
        awaitOpened(1);
        pool.onPageDied(pool.openLeaseIdsForTest().get(0));
        awaitOpened(2);
        pool.onPageDied(pool.openLeaseIdsForTest().get(0));
        try { d.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        assertNothingLeft();
    }

    @Test
    public void pageNeverSaysHello_reopenedOnce_thenGetsTheWholeDeadline() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidSILENT01", false, new AtomicBoolean());
        awaitOpened(1);
        now.addAndGet(HiddenPlayerPool.HELLO_DEADLINE_MS + 1);
        pool.sweep();
        awaitOpened(2);
        // The reopened page is slow, not dead: no second hello deadline.
        now.addAndGet(HiddenPlayerPool.HELLO_DEADLINE_MS + 1);
        pool.sweep();
        settle();
        assertEquals("still open after a second slow hello", 1, pool.openLeaseIdsForTest().size());
        // A slow page that delivers is served.
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vidSILENT01"));
        assertNotNull(d.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void reopenedPageThatNeverDelivers_closedAtTheLeaseDeadline() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidSILENT02", false, new AtomicBoolean());
        awaitOpened(1);
        now.addAndGet(HiddenPlayerPool.HELLO_DEADLINE_MS + 1);
        pool.sweep();
        awaitOpened(2);
        now.addAndGet(HiddenPlayerPool.LEASE_DEADLINE_MS + 1);
        pool.sweep();
        try { d.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        assertNothingLeft();
    }

    @Test
    public void queueTime_doesNotCountAgainstTheDownloadsWait() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = downloads.submit(
                () -> pool.acquire("vidQBUSY001", false, 60_000, () -> false));
        Future<HiddenPlayerPool.PlayerSession> b = downloads.submit(
                () -> pool.acquire("vidQBUSY002", false, 60_000, () -> false));
        awaitOpened(2);
        helloAll();
        // c waits 5 s in all, queued for longer than that.
        Future<HiddenPlayerPool.PlayerSession> c = downloads.submit(
                () -> pool.acquire("vidQUEUED02", false, 5_000, () -> false));
        Thread.sleep(100);
        now.addAndGet(6_000);
        Thread.sleep(400);
        assertTrue("still waiting while queued", !c.isDone());
        String first = pool.openLeaseIdsForTest().get(0);
        pool.onSession(first, session(pool.videoOfForTest(first)));
        awaitOpened(3);
        String cid = null;
        for (String id : pool.openLeaseIdsForTest()) if ("vidQUEUED02".equals(pool.videoOfForTest(id))) cid = id;
        assertNotNull("c's page opened", cid);
        pool.onSession(cid, session("vidQUEUED02"));
        assertNotNull(c.get(3, TimeUnit.SECONDS));
        for (String id : pool.openLeaseIdsForTest()) pool.onSession(id, session(pool.videoOfForTest(id)));
        a.get(3, TimeUnit.SECONDS);
        b.get(3, TimeUnit.SECONDS);
        assertNothingLeft();
    }

    @Test
    public void urgentReacquire_goesAheadOfTheQueue() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = download("vidHOLD0001", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> b = download("vidHOLD0002", false, new AtomicBoolean());
        awaitOpened(2);
        Future<HiddenPlayerPool.PlayerSession> queuedNew = download("vidNEWBATCH", false, new AtomicBoolean());
        Thread.sleep(50);
        Future<HiddenPlayerPool.PlayerSession> urgent = downloads.submit(
                () -> pool.acquire("vidRUNNING1", false, 5_000, () -> false, true));
        Thread.sleep(50);
        String first = pool.openLeaseIdsForTest().get(0);
        pool.onSession(first, session(pool.videoOfForTest(first)));
        awaitOpened(3);
        List<String> live = pool.openLeaseIdsForTest();
        boolean urgentOpened = false;
        for (String id : live) urgentOpened |= "vidRUNNING1".equals(pool.videoOfForTest(id));
        assertTrue("the running download's renewal opened before the new batch", urgentOpened);
        for (int i = 0; i < 4; i++) {
            for (String id : pool.openLeaseIdsForTest()) pool.onSession(id, session(pool.videoOfForTest(id)));
            settle();
        }
        for (Future<?> f : List.of(a, b, queuedNew, urgent)) f.get(3, TimeUnit.SECONDS);
        assertNothingLeft();
    }

    @Test
    public void closingPrivateTabs_closesPrivateLeasesOnly() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> priv = download("vidPRIVATE1", true, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> norm = download("vidNORMAL01", false, new AtomicBoolean());
        awaitOpened(2);
        pool.closePrivate("private tabs closed");
        try { priv.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        settle();
        assertEquals(1, pool.openLeaseIdsForTest().size());
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vidNORMAL01"));
        assertNotNull(norm.get(3, TimeUnit.SECONDS));
        assertNothingLeft();
    }

    @Test
    public void joinThatTimesOut_isLeftAgain_nothingHeld() throws Exception {
        // The pool's thread is busy past the download's whole wait: the join
        // runs only afterwards, and must not leave a page open for no one.
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        poolThread.execute(() -> {
            try { release.await(); } catch (InterruptedException ignored) { }
        });
        Future<HiddenPlayerPool.PlayerSession> d = downloads.submit(
                () -> pool.acquire("vidBLOCKED1", false, 200, () -> false));
        try { d.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        release.countDown();
        settle();
        settle();
        assertNothingLeft();
    }

    @Test
    public void lateOrUnknownSession_isIgnored_andClosesNothingTwice() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidLATE0001", false, new AtomicBoolean());
        awaitOpened(1);
        String id = pool.openLeaseIdsForTest().get(0);
        pool.onSession(id, session("vidLATE0001"));
        assertNotNull(d.get(3, TimeUnit.SECONDS));
        pool.onSession(id, session("vidLATE0001"));     // late duplicate
        pool.onFailed(id, "late failure");
        pool.onSession("L999", session("vidLATE0001"));  // never issued
        assertNothingLeft();
    }

    @Test
    public void sessionForAnotherVideo_isRefused() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = download("vidRIGHT001", false, new AtomicBoolean());
        awaitOpened(1);
        pool.onSession(pool.openLeaseIdsForTest().get(0), session("vidWRONG001"));
        try { d.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        assertNothingLeft();
    }

    @Test
    public void openThrows_slotFreed_nothingLeft() throws Exception {
        opener.failOpen = true;
        Future<HiddenPlayerPool.PlayerSession> d = download("vidOPENFAIL", false, new AtomicBoolean());
        try { d.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        assertNothingLeft();
    }

    @Test
    public void downloadTimesOut_pageClosed() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> d = downloads.submit(
                () -> pool.acquire("vidTIMEOUT1", false, 300, () -> false));
        awaitOpened(1);
        helloAll();
        now.addAndGet(301);    // the download's own wait runs on the pool's clock
        try { d.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        assertNothingLeft();
    }

    @Test
    public void closeAll_closesEveryPage_andFailsEveryWaiter() throws Exception {
        Future<HiddenPlayerPool.PlayerSession> a = download("vidSHUT0001", false, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> b = download("vidSHUT0002", true, new AtomicBoolean());
        Future<HiddenPlayerPool.PlayerSession> c = download("vidSHUT0003", false, new AtomicBoolean());
        awaitOpened(2);
        pool.closeAll("shutdown");
        for (Future<HiddenPlayerPool.PlayerSession> f : List.of(a, b, c)) {
            try { f.get(3, TimeUnit.SECONDS); fail(); } catch (java.util.concurrent.ExecutionException expected) { }
        }
        assertNothingLeft();
    }

    @Test
    public void manyDownloads_randomOutcomes_neverLeak_neverExceedTwo() throws Exception {
        java.util.Random rnd = new java.util.Random(7);
        List<Future<HiddenPlayerPool.PlayerSession>> ds = new ArrayList<>();
        List<AtomicBoolean> stops = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            AtomicBoolean s = new AtomicBoolean();
            stops.add(s);
            ds.add(download("vidRAND" + (i % 7) + "000", rnd.nextBoolean(), s));
        }
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) {
            settle();
            for (String id : pool.openLeaseIdsForTest()) {
                int r = rnd.nextInt(4);
                if (r == 0) pool.onSession(id, session(pool.videoOfForTest(id)));
                else if (r == 1) pool.onFailed(id, "page error");
            }
            if (rnd.nextInt(5) == 0) stops.get(rnd.nextInt(stops.size())).set(true);
            boolean allDone = true;
            for (Future<?> f : ds) allDone &= f.isDone();
            if (allDone) break;
            Thread.sleep(5);
        }
        for (Future<?> f : ds) {
            try { f.get(6, TimeUnit.SECONDS); } catch (java.util.concurrent.ExecutionException ignored) { }
        }
        assertTrue("never more than MAX_OPEN pages", opener.maxOpenSeen <= HiddenPlayerPool.MAX_OPEN);
        assertNothingLeft();
    }
}
