package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;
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

    // ------------------------------------------------------------------ checkpoint

    /** The 30 s checkpoint is a two-column UPDATE of a row still downloading:
     *  it updates a running row, never brings back a deleted one, never
     *  touches a sealed / failed one (a whole-row replace from onProgress,
     *  not synchronised with delete, could re-insert a deleted row). */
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
        String u = mServer.base() + "/" + name + "?size=" + SIZE + "&delay=" + delayMs + "&name=" + name;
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
