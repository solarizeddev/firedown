package com.solarized.firedown.data.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.Sorting;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.DownloadIndexRow;

import org.junit.Test;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

/** Live progress in memory (LiveProgressStore) and the list's minimum
 *  generation lifetime (DownloadListPagingSource.requestInvalidate). */
public class LiveProgressStoreTest {

    private static DownloadEntity row(int status, int progress, long size) {
        DownloadEntity e = new DownloadEntity();
        e.setId(7);
        e.setFileStatus(status);
        e.setFileProgress(progress);
        e.setFileSize(size);
        return e;
    }

    @Test
    public void aRunningRow_showsItsLiveProgress() {
        DownloadEntity stored = row(Download.PROGRESS, 10, 1_000);
        DownloadEntity shown = LiveProgressStore.effective(stored, new LiveProgressStore.Live(64, 9_000, false));
        assertEquals(64, shown.getFileProgress());
        assertEquals(9_000, shown.getFileSize());
        assertEquals(10, stored.getFileProgress());   // the row itself is not touched
    }

    @Test
    public void finishing_winsOverTheLastTick() {
        DownloadEntity stored = row(Download.PROGRESS, Download.PROCESSING_PROGRESS, 1_000);
        assertSame(stored, LiveProgressStore.effective(stored, new LiveProgressStore.Live(97, 9_000, false)));
    }

    @Test
    public void aFinishedOrFailedRow_ignoresALeftoverEntry() {
        for (int status : new int[]{Download.FINISHED, Download.ERROR, Download.QUEUED}) {
            DownloadEntity stored = row(status, 100, 1_000);
            assertSame(stored, LiveProgressStore.effective(stored, new LiveProgressStore.Live(40, 500, false)));
        }
    }

    @Test
    public void noEntry_orTheSameValues_isTheRowItself() {
        DownloadEntity stored = row(Download.PROGRESS, 10, 1_000);
        assertSame(stored, LiveProgressStore.effective(stored, null));
        assertSame(stored, LiveProgressStore.effective(stored, new LiveProgressStore.Live(10, 1_000, false)));
    }

    @Test
    public void aLiveRecording_takesTheGrowingSize_andTheLiveFlag() {
        DownloadEntity shown = LiveProgressStore.effective(row(Download.PROGRESS, 0, 0),
                new LiveProgressStore.Live(0, 52_000_000, true));
        assertTrue(shown.getFileIsLive());
        assertEquals(52_000_000, shown.getFileSize());
    }

    @Test
    public void putGetRemove() {
        LiveProgressStore s = new LiveProgressStore();
        assertTrue(s.isEmpty());
        s.put(3, new LiveProgressStore.Live(5, 50, false));
        assertEquals(5, s.get(3).percent);
        s.remove(3);
        assertNull(s.get(3));
        assertTrue(s.isEmpty());
    }

    // ------------------------------------------------------ minimum lifetime

    private static DownloadListPagingSource source(AtomicInteger invalidations) {
        DownloadListPagingSource s = new DownloadListPagingSource(
                (com.solarized.firedown.data.dao.DownloadDao) java.lang.reflect.Proxy.newProxyInstance(
                        LiveProgressStoreTest.class.getClassLoader(),
                        new Class<?>[]{com.solarized.firedown.data.dao.DownloadDao.class},
                        (p, m, a) -> Collections.<DownloadIndexRow>emptyList()),
                null, Runnable::run, Sorting.SORT_DATE, false, e -> true);
        s.registerInvalidatedCallback(() -> {
            invalidations.incrementAndGet();
            return kotlin.Unit.INSTANCE;
        });
        return s;
    }

    private static void layOut(DownloadListPagingSource s) throws Exception {
        s.loadFuture(new androidx.paging.PagingSource.LoadParams.Refresh<>(null, 10, false)).get();
    }

    @Test
    public void aYoungGeneration_defersABurst_toOneTrailingInvalidation() throws Exception {
        AtomicInteger n = new AtomicInteger();
        DownloadListPagingSource s = source(n);
        layOut(s);
        for (int i = 0; i < 10; i++) s.requestInvalidate();   // a burst at age ~0
        assertFalse("deferred, not immediate", s.getInvalid());
        Thread.sleep(DownloadListPagingSource.MIN_LIFETIME_MS + 200);
        assertTrue("the trailing invalidation came", s.getInvalid());
        assertEquals(1, n.get());
    }

    @Test
    public void anOldGeneration_invalidatesAtOnce() throws Exception {
        AtomicInteger n = new AtomicInteger();
        DownloadListPagingSource s = source(n);
        layOut(s);
        Thread.sleep(DownloadListPagingSource.MIN_LIFETIME_MS + 20);
        s.requestInvalidate();
        assertTrue(s.getInvalid());
        assertEquals(1, n.get());
    }

    @Test
    public void aRequestBeforeTheLayout_waitsForIt_thenItsWindow() throws Exception {
        AtomicInteger n = new AtomicInteger();
        DownloadListPagingSource s = source(n);
        s.requestInvalidate();                 // still building: held
        Thread.sleep(DownloadListPagingSource.MIN_LIFETIME_MS + 100);
        assertFalse("invalidated before it was ever laid out", s.getInvalid());
        layOut(s);                             // laid out: the held request is scheduled
        assertFalse(s.getInvalid());
        Thread.sleep(DownloadListPagingSource.MIN_LIFETIME_MS + 200);
        assertTrue("the held request was lost", s.getInvalid());
        assertEquals(1, n.get());
    }

    @Test
    public void removeLater_removesTheEntryTheTaskLeft_afterADelay() throws Exception {
        LiveProgressStore s = new LiveProgressStore();
        s.put(3, new LiveProgressStore.Live(100, 50, false));
        s.removeLater(3);
        assertEquals(100, s.get(3).percent);   // still there right after the terminal write
        Thread.sleep(LiveProgressStore.REMOVE_AFTER_MS + 300);
        assertNull(s.get(3));
    }

    @Test
    public void removeLater_keepsANewerValue_aRetryPut() throws Exception {
        LiveProgressStore s = new LiveProgressStore();
        s.put(3, new LiveProgressStore.Live(100, 50, false));
        s.removeLater(3);
        s.put(3, new LiveProgressStore.Live(2, 10, false));   // the same download, retried
        Thread.sleep(LiveProgressStore.REMOVE_AFTER_MS + 300);
        assertEquals(2, s.get(3).percent);
    }

    @Test
    public void removeLater_keepsARetrysEqualValue() throws Exception {
        // A retry resuming from the file can report exactly what the failed run
        // last reported: an EQUAL value, a different object — still the retry's.
        LiveProgressStore s = new LiveProgressStore();
        s.put(3, new LiveProgressStore.Live(40, 4000, false));
        s.removeLater(3);
        s.put(3, new LiveProgressStore.Live(40, 4000, false));
        Thread.sleep(LiveProgressStore.REMOVE_AFTER_MS + 300);
        assertEquals(40, s.get(3).percent);
    }
}
