package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;

import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.solarized.firedown.IntentActions;
import com.solarized.firedown.R;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.RepositoryEntryPoint;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.data.repository.LiveProgressStore;
import com.solarized.firedown.phone.DownloadsActivity;
import com.solarized.firedown.ui.LCEERecyclerView;
import com.solarized.firedown.ui.ProgressOverlayView;
import com.solarized.firedown.ui.adapters.DownloadItemAdapter;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import dagger.hilt.android.EntryPointAccessors;

/**
 * A running download's progress lives in memory (LiveProgressStore), not in
 * a row write per tick — checked with REAL downloads through the service,
 * the bytes from {@link DownloadEngineStressTest.ByteServer} on 127.0.0.1,
 * the Downloads list open:
 * <ul>
 *   <li>the row on screen advances while the stored row's progress barely
 *       moves (state writes only), and every drawn frame shows a percentage
 *       no lower than the one before (no flash back to a stored value);</li>
 *   <li>at the end the row is FINISHED, the file whole, the live entry gone;</li>
 *   <li>a user Finish mid-download: no backward frame, then FINISHED with
 *       the partial file, the entry gone.</li>
 * </ul>
 * Logcat tag {@code LiveProgressTest}.
 */
@RunWith(AndroidJUnit4.class)
public class LiveProgressDeviceTest {

    private static final String TAG = "LiveProgressTest";
    private static final long SIZE = 24L * 1024 * 1024;   // 1536 chunks of 16 KB

    private Context mApp;
    private DownloadDataRepository mRepo;
    private DownloadEngineStressTest.ByteServer mServer;
    private ActivityScenario<DownloadsActivity> mScenario;
    private final List<String> mUrls = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        mApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        mRepo = EntryPointAccessors.fromApplication(mApp, RepositoryEntryPoint.class).getDownloadDataRepository();
        assertNotNull(mRepo);
        mServer = new DownloadEngineStressTest.ByteServer();
        mServer.start();
        mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
        Thread.sleep(2500);
    }

    @After
    public void tearDown() throws Exception {
        try {
            List<DownloadEntity> ours = new ArrayList<>();
            for (DownloadEntity e : mRepo.getAllRawList()) if (mUrls.contains(e.getFileUrl())) ours.add(e);
            if (!ours.isEmpty()) {
                Intent delete = new Intent(mApp, RunnableManager.class);
                delete.setAction(IntentActions.DOWNLOAD_DELETE);
                ItemLists.put(delete, new ArrayList<>(ours));
                mApp.startService(delete);
                waitUntil(() -> {
                    for (DownloadEntity e : mRepo.getAllRawList()) if (mUrls.contains(e.getFileUrl())) return false;
                    return true;
                }, 30_000);
                for (DownloadEntity e : ours) if (e.getFilePath() != null) new File(e.getFilePath()).delete();
            }
        } finally {
            mServer.stop();
            if (mScenario != null) mScenario.close();
        }
    }

    @Test
    public void aRunningDownloadsProgressLivesInMemory() throws Exception {
        String url = url("live_a.bin", 7);   // ~11 s
        DownloadIntents.start(mApp, request(url));
        DownloadEntity row = awaitRow(url);
        Watch watch = watch(row.getId());
        Set<Integer> storedProgress = new TreeSet<>(), liveProgress = new TreeSet<>();
        assertTrue("never finished", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            if (now == null) return false;
            if (now.getFileStatus() == Download.PROGRESS) storedProgress.add(now.getFileProgress());
            LiveProgressStore.Live l = mRepo.liveProgress().get(now.getId());
            if (l != null) liveProgress.add(l.percent);
            return now.getFileStatus() == Download.FINISHED;
        }, 90_000, 100));
        Thread.sleep(1000);
        watch.stop();
        DownloadEntity done = rowFor(url);
        Log.i(TAG, "stored progress values while running " + storedProgress + ", live " + liveProgress.size()
                + " values, shown " + watch.shown.size() + " distinct, backward frames " + watch.backward);
        assertEquals(Download.FINISHED, done.getFileStatus());
        assertEquals(SIZE, new File(done.getFilePath()).length());
        // Removed a moment after the terminal write (LiveProgressStore.removeLater).
        assertTrue("the live entry was never removed",
                waitUntil(() -> mRepo.liveProgress().get(done.getId()) == null, 6_000, 100));
        assertTrue("live progress barely moved: " + liveProgress, liveProgress.size() >= 4);
        assertTrue("stored progress moved with every tick: " + storedProgress, storedProgress.size() <= 3);
        assertTrue("the row on screen did not advance: " + watch.shown, watch.shown.size() >= 3);
        assertEquals("a frame showed a LOWER percentage than the one before", 0, watch.backward);
    }

    @Test
    public void aUserFinishShowsNoOlderPercentage() throws Exception {
        String url = url("live_b.bin", 15);   // ~23 s
        DownloadIntents.start(mApp, request(url));
        DownloadEntity row = awaitRow(url);
        Watch watch = watch(row.getId());
        assertTrue("never reached 20 %", waitUntil(() -> {
            LiveProgressStore.Live l = mRepo.liveProgress().get(row.getId());
            return l != null && l.percent >= 20;
        }, 60_000, 100));
        Intent finish = new Intent(mApp, RunnableManager.class);
        finish.setAction(IntentActions.DOWNLOAD_FINISH);
        ArrayList<DownloadEntity> one = new ArrayList<>();
        one.add(rowFor(url));
        ItemLists.put(finish, one);
        mApp.startService(finish);
        assertTrue("never finished", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            return now != null && now.getFileStatus() == Download.FINISHED;
        }, 60_000, 100));
        Thread.sleep(1000);
        watch.stop();
        DownloadEntity done = rowFor(url);
        long len = new File(done.getFilePath()).length();
        Log.i(TAG, "finished at " + len + " of " + SIZE + " bytes; shown " + watch.shown + ", backward frames " + watch.backward);
        assertTrue("a partial file", len > 0 && len < SIZE);
        // Removed a moment after the terminal write (LiveProgressStore.removeLater).
        assertTrue("the live entry was never removed",
                waitUntil(() -> mRepo.liveProgress().get(done.getId()) == null, 6_000, 100));
        assertEquals("a frame showed a LOWER percentage than the one before", 0, watch.backward);
    }

    // ------------------------------------------------------------------ edge cases

    /** No Content-Length: the first report has no total, so the gate marks the
     *  row live at once — a COLUMN update (DownloadDao.markLiveSync) while it is
     *  still PROGRESS — and the download still finishes whole. The only device
     *  run of that path (the stress server always sends a length). */
    @Test
    public void anUnknownLengthDownloadIsMarkedLiveAndFinishes() throws Exception {
        String url = mServer.base() + "/live_nolen.bin?size=" + SIZE + "&delay=7&nolen=1&name=live_nolen.bin";
        mUrls.add(url);
        DownloadIntents.start(mApp, request(url));
        DownloadEntity row = awaitRow(url);
        AtomicBoolean liveWhileRunning = new AtomicBoolean(), liveInStore = new AtomicBoolean();
        assertTrue("never finished", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            if (now == null) return false;
            if (now.getFileStatus() == Download.PROGRESS && now.getFileIsLive()) liveWhileRunning.set(true);
            LiveProgressStore.Live l = mRepo.liveProgress().get(now.getId());
            if (l != null && l.live) liveInStore.set(true);
            return now.getFileStatus() != Download.PROGRESS && now.getFileStatus() != Download.QUEUED;
        }, 90_000, 100));
        DownloadEntity done = rowFor(url);
        long len = done.getFilePath() != null ? new File(done.getFilePath()).length() : -1;
        Log.i(TAG, "unknown length: status " + done.getFileStatus() + " error " + done.getFileErrorType()
                + " live row " + liveWhileRunning.get() + " live store " + liveInStore.get() + " file " + len);
        assertTrue("the running row was never marked live (markLive)", liveWhileRunning.get());
        assertTrue("the live entry never said live", liveInStore.get());
        assertEquals(Download.FINISHED, done.getFileStatus());
        assertEquals(SIZE, len);
        assertTrue("the live entry was never removed",
                waitUntil(() -> mRepo.liveProgress().get(done.getId()) == null, 6_000, 100));
    }

    /** Delete while running: the row goes, stays gone (no late write brings it
     *  back), the live entry goes, the file goes. */
    @Test
    public void aDeleteMidDownloadLeavesNothingBehind() throws Exception {
        String url = url("live_del.bin", 15);
        DownloadIntents.start(mApp, request(url));
        DownloadEntity row = awaitRow(url);
        assertTrue("never reached 10 %", waitUntil(() -> {
            LiveProgressStore.Live l = mRepo.liveProgress().get(row.getId());
            return l != null && l.percent >= 10;
        }, 60_000, 100));
        DownloadEntity running = rowFor(url);
        String path = running.getFilePath();
        Intent delete = new Intent(mApp, RunnableManager.class);
        delete.setAction(IntentActions.DOWNLOAD_DELETE);
        ArrayList<DownloadEntity> one = new ArrayList<>();
        one.add(running);
        ItemLists.put(delete, one);
        mApp.startService(delete);
        assertTrue("the row was not deleted", waitUntil(() -> rowFor(url) == null, 20_000, 100));
        Thread.sleep(4_000);   // past removeLater and any write still queued
        Log.i(TAG, "delete mid-download: row " + rowFor(url) + " entry " + mRepo.liveProgress().get(row.getId())
                + " file exists " + (path != null && new File(path).exists()));
        assertNull("a deleted row came back", rowFor(url));
        assertNull("the live entry outlived the delete", mRepo.liveProgress().get(row.getId()));
        assertFalse("the file outlived the delete", path != null && new File(path).exists());
    }

    /** A file that finishes inside one pacing interval (the first report and
     *  the first 100 % both pass at once): FINISHED, whole, stored 100 %, the
     *  entry removed. */
    @Test
    public void aFileFinishingInsideOneIntervalEndsClean() throws Exception {
        long small = 64 * 1024;
        String url = url("live_tiny.bin", 0, small);
        DownloadIntents.start(mApp, request(url));
        assertTrue("never finished", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            return now != null && now.getFileStatus() == Download.FINISHED;
        }, 30_000, 50));
        DownloadEntity done = rowFor(url);
        Log.i(TAG, "tiny: progress " + done.getFileProgress() + " size " + done.getFileSize());
        assertEquals(small, new File(done.getFilePath()).length());
        assertEquals(100, done.getFileProgress());
        assertTrue("the live entry was never removed",
                waitUntil(() -> mRepo.liveProgress().get(done.getId()) == null, 6_000, 100));
    }

    /** Retry within 2 s of a failure: the failed run's delayed removal
     *  (LiveProgressStore.removeLater) must not take the retry's entry, and the
     *  retry's first report publishes at once (the gate is reset). */
    @Test
    public void aRetryRightAfterAFailureKeepsItsLiveProgress() throws Exception {
        String url = url("live_retry.bin", 15) .replace("?size", "?cut=1&size");
        mUrls.set(mUrls.size() - 1, url);
        DownloadIntents.start(mApp, request(url));
        DownloadEntity row = awaitRow(url);
        assertTrue("never reached 10 %", waitUntil(() -> {
            LiveProgressStore.Live l = mRepo.liveProgress().get(row.getId());
            return l != null && l.percent >= 10;
        }, 60_000, 100));
        mServer.refused.add("live_retry.bin");          // the cut at 40 % cannot resume
        assertTrue("never failed", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            return now != null && now.getFileStatus() == Download.ERROR;
        }, 90_000, 50));
        long failedAt = System.currentTimeMillis();
        mServer.refused.remove("live_retry.bin");
        Intent retry = new Intent(mApp, RunnableManager.class);
        retry.setAction(IntentActions.DOWNLOAD_RESTART);
        ArrayList<DownloadEntity> one = new ArrayList<>();
        one.add(rowFor(url));
        ItemLists.put(retry, one);
        mApp.startService(retry);
        long sentAfter = System.currentTimeMillis() - failedAt;
        // Sample: once the retry has an entry, it must not lose it while running.
        AtomicBoolean seen = new AtomicBoolean();
        AtomicInteger gaps = new AtomicInteger();
        AtomicLong firstEntryAfter = new AtomicLong(-1);
        assertTrue("the retry never finished", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            if (now == null) return false;
            LiveProgressStore.Live l = mRepo.liveProgress().get(now.getId());
            if (now.getFileStatus() == Download.PROGRESS) {
                if (l != null && !seen.get()) {
                    seen.set(true);
                    firstEntryAfter.set(System.currentTimeMillis() - failedAt);
                } else if (l == null && seen.get()) {
                    gaps.incrementAndGet();
                }
            }
            return now.getFileStatus() == Download.FINISHED;
        }, 120_000, 50));
        DownloadEntity done = rowFor(url);
        Log.i(TAG, "retry: sent " + sentAfter + " ms after the failure, entry " + firstEntryAfter.get()
                + " ms after, gaps " + gaps.get() + ", file " + new File(done.getFilePath()).length());
        assertTrue("the retry was not sent inside the 2 s window (" + sentAfter + " ms)",
                sentAfter < 2_000);   // LiveProgressStore.REMOVE_AFTER_MS
        assertTrue("the retry never had a live entry", seen.get());
        assertEquals("the retry's live entry vanished while it ran", 0, gaps.get());
        assertEquals(SIZE, new File(done.getFilePath()).length());
    }

    /** Two downloads at once, one finishing: the other's entry stays and its
     *  progress keeps rising. */
    @Test
    public void oneDownloadFinishingLeavesTheOtherAlone() throws Exception {
        String slow = url("live_two_slow.bin", 15);
        String fast = url("live_two_fast.bin", 2, 2L * 1024 * 1024);
        DownloadIntents.start(mApp, request(slow));
        DownloadEntity slowRow = awaitRow(slow);
        assertTrue(waitUntil(() -> mRepo.liveProgress().get(slowRow.getId()) != null, 30_000, 50));
        DownloadIntents.start(mApp, request(fast));
        AtomicInteger slowGaps = new AtomicInteger(), slowBack = new AtomicInteger();
        AtomicInteger last = new AtomicInteger(-1);
        assertTrue("the fast one never finished", waitUntil(() -> {
            LiveProgressStore.Live l = mRepo.liveProgress().get(slowRow.getId());
            if (l == null) slowGaps.incrementAndGet();
            else {
                if (l.percent < last.get()) slowBack.incrementAndGet();
                last.set(l.percent);
            }
            DownloadEntity f = rowFor(fast);
            return f != null && f.getFileStatus() == Download.FINISHED;
        }, 60_000, 50));
        DownloadEntity f = rowFor(fast);
        assertTrue("the fast one's entry was never removed",
                waitUntil(() -> mRepo.liveProgress().get(f.getId()) == null, 6_000, 100));
        LiveProgressStore.Live after = mRepo.liveProgress().get(slowRow.getId());
        DownloadEntity s = rowFor(slow);
        Log.i(TAG, "two: slow gaps " + slowGaps.get() + " back " + slowBack.get() + " slow now "
                + (after != null ? after.percent : -1) + "% status " + s.getFileStatus());
        assertEquals(Download.PROGRESS, s.getFileStatus());
        assertNotNull("the other download lost its entry", after);
        assertEquals(0, slowGaps.get());
        assertEquals(0, slowBack.get());
        assertEquals(2L * 1024 * 1024, new File(f.getFilePath()).length());
    }

    /** An unknown-length download finished by the user: FINISHED with the
     *  partial file, still marked live, the entry removed. */
    @Test
    public void anUnknownLengthDownloadFinishedByTheUser() throws Exception {
        String url = mServer.base() + "/live_nolen_fin.bin?size=" + SIZE + "&delay=15&nolen=1&name=live_nolen_fin.bin";
        mUrls.add(url);
        DownloadIntents.start(mApp, request(url));
        DownloadEntity row = awaitRow(url);
        assertTrue("never marked live with a few MB", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            return now != null && now.getFileIsLive() && now.getFilePath() != null
                    && new File(now.getFilePath()).length() > 3L * 1024 * 1024;
        }, 60_000, 100));
        Intent finish = new Intent(mApp, RunnableManager.class);
        finish.setAction(IntentActions.DOWNLOAD_FINISH);
        ArrayList<DownloadEntity> one = new ArrayList<>();
        one.add(rowFor(url));
        ItemLists.put(finish, one);
        mApp.startService(finish);
        assertTrue("never finished", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            return now != null && now.getFileStatus() == Download.FINISHED;
        }, 60_000, 100));
        DownloadEntity done = rowFor(url);
        long len = new File(done.getFilePath()).length();
        Log.i(TAG, "unknown length, user finish: live " + done.getFileIsLive() + " file " + len);
        assertTrue("a partial file", len > 0 && len < SIZE);
        assertTrue("the live flag was lost", done.getFileIsLive());
        assertTrue("the live entry was never removed",
                waitUntil(() -> mRepo.liveProgress().get(done.getId()) == null, 6_000, 100));
    }

    /**
     * An HLS download (FFmpegMuxStrategy, native downloader.c TIME progress)
     * never reports over 100 %, never shows "Finishing…" early, and records
     * how long it sat at 100 % while still downloading. Needs a reachable
     * playlist: {@code -e hlsUrl http://127.0.0.1:8765/a/short.m3u8} (served
     * from the host through {@code adb reverse}); skipped without one. The
     * shapes worth running: a playlist whose EXTINF understates its segments
     * (duration probed short — the native upper clamp, b2e1e0de) and a
     * discontinuity-stitched one (PTS reset per segment). A live stream:
     * add {@code -e finishAfterSeconds N}.
     */
    @Test
    public void anHlsDownloadNeverReportsOver100() throws Exception {
        String hls = InstrumentationRegistry.getArguments().getString("hlsUrl");
        org.junit.Assume.assumeTrue("no -e hlsUrl", hls != null);
        String url = hls + (hls.contains("?") ? "&" : "?") + "t=" + System.nanoTime();
        mUrls.add(url);
        DownloadIntents.start(mApp, new DownloadRequest.Builder(url).name("hls_progress.mp4")
                .mimeType("video/mp4").fileType(UrlType.MEDIA.getValue()).build());
        DownloadEntity row = awaitRow(url);
        // A live stream never ends by itself: -e finishAfterSeconds N sends
        // the user's Finish after N s (a live Twitch recording, preroll ad
        // and all).
        String finishAfter = InstrumentationRegistry.getArguments().getString("finishAfterSeconds");
        if (finishAfter != null) {
            long at = System.currentTimeMillis() + Long.parseLong(finishAfter) * 1000;
            new Thread(() -> {
                try {
                    while (System.currentTimeMillis() < at) Thread.sleep(200);
                    Intent finish = new Intent(mApp, RunnableManager.class);
                    finish.setAction(IntentActions.DOWNLOAD_FINISH);
                    ArrayList<DownloadEntity> one = new ArrayList<>();
                    one.add(rowFor(url));
                    ItemLists.put(finish, one);
                    mApp.startService(finish);
                } catch (InterruptedException ignored) {
                }
            }).start();
        }
        Set<Integer> live = new TreeSet<>(), stored = new TreeSet<>();
        AtomicInteger max = new AtomicInteger(-1);
        AtomicLong firstAt100 = new AtomicLong(-1), finishingAt = new AtomicLong(-1);
        long t0 = System.currentTimeMillis();
        assertTrue("never ended", waitUntil(() -> {
            DownloadEntity now = rowFor(url);
            if (now == null) return false;
            long t = System.currentTimeMillis() - t0;
            if (now.getFileStatus() == Download.PROGRESS) {
                stored.add(now.getFileProgress());
                if (now.getFileProgress() == Download.PROCESSING_PROGRESS && finishingAt.get() < 0) finishingAt.set(t);
            }
            LiveProgressStore.Live l = mRepo.liveProgress().get(now.getId());
            if (l != null && now.getFileStatus() == Download.PROGRESS) {
                live.add(l.percent);
                if (l.percent > max.get()) max.set(l.percent);
                if (l.percent >= 100 && firstAt100.get() < 0) firstAt100.set(t);
            }
            return now.getFileStatus() != Download.PROGRESS && now.getFileStatus() != Download.QUEUED;
        }, 180_000, 50));
        long total = System.currentTimeMillis() - t0;
        long durationAtFinish = rowFor(url).getDuration();
        Thread.sleep(3_000);   // the post-download probe may land after the terminal write
        DownloadEntity done = rowFor(url);
        Log.i(TAG, "hls duration at FINISHED " + durationAtFinish + ", 3 s later " + done.getDuration()
                + ", path " + done.getFilePath());
        String keep = InstrumentationRegistry.getArguments().getString("keepSeconds");
        if (keep != null) Thread.sleep(Long.parseLong(keep) * 1000);   // time to adb pull the file
        Log.i(TAG, "hls " + hls + ": status " + done.getFileStatus() + " error " + done.getFileErrorType()
                + " live " + done.getFileIsLive() + " live% " + live + " stored% " + stored + " max " + max.get()
                + " first 100% at " + firstAt100.get() + " ms, Finishing… at " + finishingAt.get()
                + " ms, ended at " + total + " ms, file " + new File(done.getFilePath()).length()
                + " duration " + done.getDuration());
        assertEquals(Download.FINISHED, done.getFileStatus());
        assertTrue("a live percentage over 100: " + live, max.get() <= 100);
        for (int p : stored) {
            assertTrue("a stored percentage over 100 that is not the sentinel: " + stored,
                    p <= 100 || p == Download.PROCESSING_PROGRESS);
        }
    }

    // ------------------------------------------------------------------ checkpoint

    /** The 30 s checkpoint is a two-column UPDATE of a row still downloading:
     *  it updates a running row, never brings back a deleted one, never
     *  touches a sealed / failed one (defence in depth: onProgress is not
     *  synchronised with a seal). */
    @Test
    public void theCheckpointOnlyTouchesARowStillDownloading() throws Exception {
        String base = mServer.base() + "/checkpoint_";
        int[] ids = {1_700_000_001, 1_700_000_002, 1_700_000_003};
        int[] statuses = {Download.PROGRESS, Download.PROGRESS, Download.ERROR};
        for (int i = 0; i < 3; i++) {
            DownloadEntity e = new DownloadEntity();
            e.setId(ids[i]);
            e.setFileName("checkpoint_" + i + ".bin");
            e.setFileUrl(base + i);
            mUrls.add(base + i);
            e.setFileStatus(statuses[i]);
            e.setFileProgress(5);
            e.setFileSize(500);
            e.setFileErrorType(statuses[i] == Download.ERROR ? 15 : 0);
            mRepo.addSync(e);
        }
        assertTrue(waitUntil(() -> mRepo.findByIdSync(ids[2]) != null, 5_000, 50));
        // [1] is deleted, then checkpointed.
        mRepo.deleteDownloads(java.util.Collections.singletonList(mRepo.findByIdSync(ids[1])), g -> { });
        assertTrue(waitUntil(() -> mRepo.findByIdSync(ids[1]) == null, 5_000, 50));
        for (int id : ids) mRepo.checkpointProgress(id, 60, 6_000);
        Thread.sleep(1500);
        DownloadEntity running = mRepo.findByIdSync(ids[0]);
        DownloadEntity failed = mRepo.findByIdSync(ids[2]);
        Log.i(TAG, "checkpoint: running " + running.getFileProgress() + "% " + running.getFileSize()
                + ", deleted " + mRepo.findByIdSync(ids[1]) + ", failed status " + failed.getFileStatus()
                + " progress " + failed.getFileProgress());
        assertEquals(60, running.getFileProgress());
        assertEquals(6_000, running.getFileSize());
        assertNull("the checkpoint brought a deleted row back", mRepo.findByIdSync(ids[1]));
        assertEquals(Download.ERROR, failed.getFileStatus());
        assertEquals(15, failed.getFileErrorType());
        assertEquals(5, failed.getFileProgress());
    }

    // ------------------------------------------------------------------ process death

    /** {@code -e hold 1}: starts a slow download and waits — force-stop the
     *  app from adb meanwhile, relaunch it, and check the row (status ERROR,
     *  sealed at startup; the partial file kept). Run {@link #cleanupHeld}
     *  afterwards. Skipped in a normal run. */
    @Test
    public void holdForKill() throws Exception {
        org.junit.Assume.assumeTrue("1".equals(InstrumentationRegistry.getArguments().getString("hold")));
        mUrls.clear();   // the row must survive this test's tearDown (the kill ends it anyway)
        String url = mServer.base() + "/live_hold.bin?size=" + SIZE + "&delay=20&name=live_hold.bin";
        DownloadIntents.start(mApp, request(url));
        Log.i(TAG, "HOLD started " + url);
        Thread.sleep(120_000);
    }

    /** {@code -e hold 1}: removes what {@link #holdForKill} left. */
    @Test
    public void cleanupHeld() throws Exception {
        org.junit.Assume.assumeTrue("1".equals(InstrumentationRegistry.getArguments().getString("hold")));
        for (DownloadEntity e : mRepo.getAllRawList()) {
            if (e.getFileUrl() != null && e.getFileUrl().contains("/live_hold.bin")) mUrls.add(e.getFileUrl());
        }
        Log.i(TAG, "HOLD cleanup: " + mUrls.size() + " rows");
    }

    // ------------------------------------------------------------------ watching the row

    /** Every drawn frame: the percentage the row shows while it is running. */
    private final class Watch {
        final Set<Integer> shown = new TreeSet<>();
        volatile int backward;
        int last = -1;
        ViewTreeObserver.OnPreDrawListener listener;
        RecyclerView rv;

        void stop() {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(
                    () -> rv.getViewTreeObserver().removeOnPreDrawListener(listener));
        }
    }

    private Watch watch(int id) {
        Watch w = new Watch();
        w.rv = recycler();
        DownloadItemAdapter adapter = downloadAdapter(w.rv);
        w.listener = () -> {
            for (int i = 0; i < w.rv.getChildCount(); i++) {
                View c = w.rv.getChildAt(i);
                RecyclerView.ViewHolder h = w.rv.getChildViewHolder(c);
                if (h.getBindingAdapter() != adapter) continue;
                int pos = h.getBindingAdapterPosition();
                if (pos == RecyclerView.NO_POSITION || !(adapter.peek(pos) instanceof DownloadEntity e)
                        || e.getId() != id || e.getFileStatus() != Download.PROGRESS
                        || e.getFileProgress() == Download.PROCESSING_PROGRESS) continue;
                ProgressOverlayView ring = c.findViewById(R.id.image_progress);
                LinearProgressIndicator bar = c.findViewById(R.id.progress_bar);
                int p = ring != null && ring.getVisibility() == View.VISIBLE ? ring.getProgress()
                        : bar != null && bar.getVisibility() == View.VISIBLE ? bar.getProgress() : -1;
                if (p < 0) continue;
                if (w.last >= 0 && p < w.last) {
                    w.backward++;
                    Log.w(TAG, "frame went back " + w.last + " → " + p);
                }
                w.last = p;
                w.shown.add(p);
            }
            return true;
        };
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> w.rv.getViewTreeObserver().addOnPreDrawListener(w.listener));
        return w;
    }

    // ------------------------------------------------------------------ helpers

    private String url(String name, int delayMs) {
        return url(name, delayMs, SIZE);
    }

    private String url(String name, int delayMs, long size) {
        String u = mServer.base() + "/" + name + "?size=" + size + "&delay=" + delayMs + "&name=" + name;
        mUrls.add(u);
        return u;
    }

    private static DownloadRequest request(String url) {
        String name = url.substring(url.indexOf("name=") + 5);
        return new DownloadRequest.Builder(url).name(name).mimeType("application/octet-stream")
                .fileType(UrlType.FILE.getValue()).build();
    }

    private DownloadEntity rowFor(String url) {
        for (DownloadEntity e : mRepo.getAllRawList()) if (url.equals(e.getFileUrl())) return e;
        return null;
    }

    private DownloadEntity awaitRow(String url) throws InterruptedException {
        assertTrue("no row for " + url, waitUntil(() -> rowFor(url) != null, 20_000, 100));
        return rowFor(url);
    }

    private RecyclerView recycler() {
        AtomicReference<RecyclerView> rv = new AtomicReference<>();
        mScenario.onActivity(a -> {
            LCEERecyclerView l = a.findViewById(R.id.list_recycler_lcee);
            rv.set(l.getRecyclerView());
        });
        return rv.get();
    }

    private static DownloadItemAdapter downloadAdapter(RecyclerView rv) {
        RecyclerView.Adapter<?> a = rv.getAdapter();
        if (a instanceof DownloadItemAdapter d) return d;
        for (RecyclerView.Adapter<?> part : ((ConcatAdapter) a).getAdapters()) {
            if (part instanceof DownloadItemAdapter d) return d;
        }
        throw new IllegalStateException("no DownloadItemAdapter");
    }

    private static boolean waitUntil(BooleanSupplier c, long ms) throws InterruptedException {
        return waitUntil(c, ms, 250);
    }

    private static boolean waitUntil(BooleanSupplier c, long ms, long step) throws InterruptedException {
        long deadline = System.currentTimeMillis() + ms;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) return false;
            Thread.sleep(step);
        }
        return true;
    }
}
