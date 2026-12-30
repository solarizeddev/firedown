package com.solarized.firedown.phone;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.FrameMetrics;
import android.view.Window;

import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.RecyclerView;
import androidx.paging.PagingSource;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.solarized.firedown.R;
import com.solarized.firedown.Sorting;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.RepositoryEntryPoint;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.ui.LCEERecyclerView;
import com.solarized.firedown.ui.adapters.DownloadItemAdapter;
import com.solarized.firedown.utils.DownloadAggregator;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import dagger.hilt.android.EntryPointAccessors;

/**
 * The Downloads list with a LARGE library while downloads run.
 *
 * <p>Every database write starts a new list generation: the paging source
 * re-reads its index (every row's light columns) and the header aggregates
 * re-read every regular row whole. A running download writes its row every
 * 1.5 s (DownloadTask.onProgress → repository.add), so K downloads over N rows
 * are ~K/1.5 full-table reads a second. This measures what that costs and
 * checks the list stays right while it happens.
 *
 * <p>Seeds {@code -e rows} (default 2000) finished rows pointing at a handful
 * of small files (copied from {@code /data/local/tmp/thumbcorpus}), plus
 * {@code -e downloads} (default 5) rows in PROGRESS whose progress a churn
 * thread rewrites exactly as a running download does. Phases:
 * <ol>
 *   <li>no UI: one generation's refresh per sort, and the aggregates' read;</li>
 *   <li>UI, no churn: frame times over twelve flings;</li>
 *   <li>UI, churn: the same flings, then 15 s idle — frame times, the app's
 *       CPU, list updates, and the checks: the count never changes, a
 *       finished row keeps its position, the progress reaches the screen,
 *       "Select all" counts every row;</li>
 *   <li>a download finishing mid-churn.</li>
 * </ol>
 * Rows are removed at the end ({@code -e mode keep} leaves them). Logcat tag
 * {@code ScaleStress}.
 */
@RunWith(AndroidJUnit4.class)
public class DownloadsScaleStressTest {

    private static final String TAG = "ScaleStress";
    private static final String CORPUS = "/data/local/tmp/thumbcorpus";
    private static final String URL_BASE = "https://scalestress.test/";
    private static final String[] FILES = {
            "h264_faststart.mp4", "av1.mp4", "vp9.webm", "hevc.mp4",
            "audio_cover.mp3", "img_photo.jpg", "img_square.png"};
    private static final long WRITE_EVERY_MS = 1500;   // DownloadTask's UPDATE_RATE
    /** {@code -e churn db}: every tick writes the row (the shape before
     *  LiveProgressStore), for comparison; default: the live store. */
    private static final boolean DB_CHURN = "db".equals(arg("churn", "store"));

    private Context mApp;
    private DownloadDataRepository mRepo;
    private ActivityScenario<DownloadsActivity> mScenario;
    private File mDir;
    private final List<DownloadEntity> mRows = new ArrayList<>();
    private final List<DownloadEntity> mActive = new ArrayList<>();
    private final List<String> mProblems = new ArrayList<>();

    @Before
    public void setUp() {
        mApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        mRepo = EntryPointAccessors.fromApplication(mApp, RepositoryEntryPoint.class).getDownloadDataRepository();
        assertNotNull(mRepo);
    }

    @After
    public void tearDown() {
        if (mScenario != null) mScenario.close();
        if ("keep".equals(arg("mode", "full"))) return;
        List<DownloadEntity> ours = ours();
        if (!ours.isEmpty()) {
            mRepo.deleteDownloads(ours, needGrant -> { });
            long until = SystemClock.uptimeMillis() + 60_000;
            while (SystemClock.uptimeMillis() < until && !ours().isEmpty()) SystemClock.sleep(300);
        }
        if (mDir != null) {
            File[] files = mDir.listFiles();
            if (files != null) for (File f : files) f.delete();
            mDir.delete();
        }
        Log.i(TAG, "cleanup: rows left " + ours().size());
    }

    private static String arg(String key, String def) {
        String v = InstrumentationRegistry.getArguments().getString(key);
        return v == null ? def : v;
    }

    @Test
    public void largeLibraryWhileDownloading() throws Exception {
        int n = Integer.parseInt(arg("rows", "2000"));
        int k = Integer.parseInt(arg("downloads", "5"));
        if ("cleanup".equals(arg("mode", "full"))) return;   // tearDown removes them
        if (ours().isEmpty()) seed(n, k);
        else {
            for (DownloadEntity e : ours()) {
                (e.getFileStatus() == Download.PROGRESS ? mActive : mRows).add(e);
            }
            Log.i(TAG, "reusing " + mRows.size() + " finished + " + mActive.size() + " active rows");
        }
        // addSync inserts on the repository's disk executor: wait for them.
        int want = mRows.size() + mActive.size();
        long until = SystemClock.uptimeMillis() + 60_000;
        while (SystemClock.uptimeMillis() < until && ours().size() < want) SystemClock.sleep(200);
        int regular = regularCount();
        Log.i(TAG, "library: " + regular + " regular rows (" + mRows.size() + " seeded, "
                + mActive.size() + " downloading, " + ours().size() + " of ours in the table)");

        phaseNoUi();

        mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
        SystemClock.sleep(4000);
        RecyclerView rv = recycler();
        DownloadItemAdapter adapter = downloadAdapter(rv);

        Log.i(TAG, "=== UI, no churn ===");
        flings(rv);   // warm the pool and caches first
        FrameStats calm = measureFrames(() -> flings(rv));
        Log.i(TAG, "frames, no churn: " + calm);

        Log.i(TAG, String.format(Locale.US, "idle, list open, no churn: app CPU %.0f %% of one core", cpuPercent(10_000)));

        Log.i(TAG, "=== UI, churn: " + mActive.size() + " downloads writing every "
                + WRITE_EVERY_MS + " ms ===");
        Churn churn = new Churn();
        churn.start();
        try {
            SystemClock.sleep(3000);
            FrameStats busy = measureFrames(() -> flings(rv));
            Log.i(TAG, "frames, churn: " + busy);
            flingTop(rv);
            SystemClock.sleep(1500);
            checksWhileChurning(rv, adapter, churn);
            Log.i(TAG, "=== a download finishes mid-list ===");
            finishOne(adapter);
            // The same writes with the Downloads screen closed (the user is
            // browsing while downloads run).
            mScenario.close();
            mScenario = null;
            SystemClock.sleep(2000);
            Log.i(TAG, String.format(Locale.US, "churn, Downloads closed: app CPU %.0f %% of one core", cpuPercent(10_000)));
        } finally {
            churn.stop();
        }

        Log.i(TAG, "problems: " + mProblems);
        assertTrue("scale problems:\n" + String.join("\n", mProblems), mProblems.isEmpty());
    }

    // ------------------------------------------------------------------ phases

    /** One list generation's refresh per sort, and the aggregates' full read. */
    private void phaseNoUi() throws Exception {
        Log.i(TAG, "=== no UI: one generation ===");
        int[] sorts = {Sorting.SORT_DATE, Sorting.SORT_SIZE, Sorting.SORT_ALPHABET, Sorting.SORT_DOMAIN};
        String[] names = {"date", "size", "name", "domain"};
        for (int s = 0; s < sorts.length; s++) {
            List<Long> ms = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                PagingSource<Integer, Object> source = mRepo.getDownloadList(sorts[s], false, e -> true);
                long t0 = SystemClock.elapsedRealtime();
                ((androidx.paging.ListenableFuturePagingSource<Integer, Object>) source).loadFuture(
                        new PagingSource.LoadParams.Refresh<>(null, 75, true)).get();
                ms.add(SystemClock.elapsedRealtime() - t0);
            }
            Log.i(TAG, "generation refresh, sort " + names[s] + ": " + stats(ms.subList(1, ms.size())));
        }
        List<Long> agg = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            long t0 = SystemClock.elapsedRealtime();
            List<DownloadEntity> all = mRepo.getAllRawList();
            DownloadAggregator.aggregate(all, Sorting.SORT_DATE);
            agg.add(SystemClock.elapsedRealtime() - t0);
        }
        Log.i(TAG, "aggregates (read every row whole + aggregate): " + stats(agg.subList(1, agg.size())));
    }

    /** While the downloads write: the list must stay put and show the progress. */
    private void checksWhileChurning(RecyclerView rv, DownloadItemAdapter adapter, Churn churn) throws Exception {
        // A finished row on screen, and the count, before.
        AtomicInteger count0 = new AtomicInteger();
        AtomicReference<Integer> pickId = new AtomicReference<>();
        AtomicInteger pickPos = new AtomicInteger(-1);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            count0.set(adapter.getItemCount());
            for (int pos = 0; pos < Math.min(adapter.getItemCount(), 60); pos++) {
                if (adapter.peek(pos) instanceof DownloadEntity e && e.getFileStatus() == Download.FINISHED) {
                    pickId.set(e.getId());
                    pickPos.set(pos);
                    break;
                }
            }
        });
        // Structural changes the adapter receives (a progress write must not
        // insert or remove anything), and every change.
        AtomicInteger changed = new AtomicInteger(), structural = new AtomicInteger(), visibleChanged = new AtomicInteger();
        androidx.recyclerview.widget.LinearLayoutManager lm = (androidx.recyclerview.widget.LinearLayoutManager) rv.getLayoutManager();
        int lead = ((ConcatAdapter) rv.getAdapter()).getItemCount() - adapter.getItemCount();
        RecyclerView.AdapterDataObserver observer = new RecyclerView.AdapterDataObserver() {
            private void count(int start, int n) {
                changed.addAndGet(n);
                int first = lm.findFirstVisibleItemPosition() - lead, last = lm.findLastVisibleItemPosition() - lead;
                int a = Math.max(start, first), b = Math.min(start + n - 1, last);
                if (b >= a) visibleChanged.addAndGet(b - a + 1);
            }
            @Override public void onItemRangeChanged(int start, int count) { count(start, count); }
            @Override public void onItemRangeChanged(int start, int count, Object payload) { count(start, count); }
            @Override public void onItemRangeInserted(int start, int count) { structural.incrementAndGet(); }
            @Override public void onItemRangeRemoved(int start, int count) { structural.incrementAndGet(); }
            @Override public void onItemRangeMoved(int from, int to, int count) { structural.incrementAndGet(); }
            @Override public void onChanged() { structural.incrementAndGet(); }
        };
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> adapter.registerAdapterDataObserver(observer));

        // 15 s idle: CPU of this process (the app's), and how quickly each
        // write reaches the row on screen.
        long cpu0 = cpuTicks();
        java.util.Map<String, Long> threads0 = threadTicks();
        long wall0 = SystemClock.elapsedRealtime();
        int writes0 = churn.writes.get();
        List<Long> latency = new ArrayList<>();
        long until = SystemClock.elapsedRealtime() + 15_000;
        while (SystemClock.elapsedRealtime() < until) {
            Churn.Write w = churn.last.get();
            if (w != null && !w.seen) {
                AtomicReference<Boolean> shown = new AtomicReference<>(false);
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                    // What the row SHOWS (the ring in grid, the bar in list):
                    // with the live store the stored row does not change.
                    for (int i = 0; i < rv.getChildCount(); i++) {
                        android.view.View c = rv.getChildAt(i);
                        RecyclerView.ViewHolder h = rv.getChildViewHolder(c);
                        if (h.getBindingAdapter() != adapter) continue;
                        int pos = h.getBindingAdapterPosition();
                        if (pos == RecyclerView.NO_POSITION || !(adapter.peek(pos) instanceof DownloadEntity e) || e.getId() != w.id) continue;
                        com.solarized.firedown.ui.ProgressOverlayView ring = c.findViewById(R.id.image_progress);
                        com.google.android.material.progressindicator.LinearProgressIndicator bar = c.findViewById(R.id.progress_bar);
                        int p = ring != null && ring.getVisibility() == android.view.View.VISIBLE ? ring.getProgress()
                                : bar != null ? bar.getProgress() : -1;
                        if (p >= w.progress) shown.set(true);
                    }
                });
                if (shown.get()) {
                    w.seen = true;
                    latency.add(SystemClock.elapsedRealtime() - w.at);
                }
            }
            SystemClock.sleep(20);
        }
        long cpu = cpuTicks() - cpu0;
        long wall = SystemClock.elapsedRealtime() - wall0;
        logThreads(threads0, threadTicks(), wall);
        int writes = churn.writes.get() - writes0;
        long hz = 100;   // USER_HZ
        Log.i(TAG, String.format(Locale.US, "idle with churn: %d writes in %d ms, app CPU %.0f %% of one core",
                writes, wall, 100.0 * cpu / hz * 1000 / wall));
        Log.i(TAG, "write → row on screen: " + stats(latency) + " (" + latency.size() + " of " + writes + " seen)");
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> adapter.unregisterAdapterDataObserver(observer));
        Log.i(TAG, "adapter updates: " + changed.get() + " rows changed (" + visibleChanged.get()
                + " of them on screen), " + structural.get() + " structural");

        AtomicInteger count1 = new AtomicInteger();
        AtomicInteger pickPos1 = new AtomicInteger(-1);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            count1.set(adapter.getItemCount());
            for (int pos = 0; pos < Math.min(adapter.getItemCount(), 80); pos++) {
                if (adapter.peek(pos) instanceof DownloadEntity e && pickId.get() != null && e.getId() == pickId.get()) {
                    pickPos1.set(pos);
                }
            }
        });
        Log.i(TAG, "count " + count0.get() + " → " + count1.get() + ", finished row " + pickId.get()
                + " at " + pickPos.get() + " → " + pickPos1.get());
        if (count0.get() != count1.get()) mProblems.add("the count changed under progress writes: " + count0 + " → " + count1);
        if (pickPos.get() != pickPos1.get()) mProblems.add("a finished row moved under progress writes: " + pickPos + " → " + pickPos1);
        if (structural.get() > 0) mProblems.add(structural.get() + " structural adapter updates under progress-only writes");
        if (latency.size() < writes / 2) mProblems.add("only " + latency.size() + " of " + writes + " progress writes reached the screen");

        // "Select all" reads every row of the list (DownloadsViewModel.listRows).
        long t0 = SystemClock.elapsedRealtime();
        int all = mRepo.getDownloadListRowsSync(Sorting.SORT_DATE, false, e -> true).size();
        int expected = regularCount();
        Log.i(TAG, "select-all rows " + all + " (expected " + expected + ") in " + (SystemClock.elapsedRealtime() - t0) + " ms");
        if (all != expected) mProblems.add("select-all read " + all + " rows, the table has " + expected);
    }

    /** One download finishes: it leaves the active block; nothing else moves. */
    private void finishOne(DownloadItemAdapter adapter) {
        DownloadEntity original = mActive.get(0);
        DownloadEntity done;
        AtomicInteger before = new AtomicInteger();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> before.set(adapter.getItemCount()));
        synchronized (original) {   // the churn thread writes it under the same lock
            original.setFileStatus(Download.FINISHED);
            original.setFileProgress(100);
            done = new DownloadEntity(original);
            mRepo.add(done);
        }
        long until = SystemClock.elapsedRealtime() + 10_000;
        AtomicReference<Boolean> moved = new AtomicReference<>(false);
        while (SystemClock.elapsedRealtime() < until && !moved.get()) {
            SystemClock.sleep(100);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                boolean stillActive = false;
                for (int pos = 0; pos < Math.min(adapter.getItemCount(), 20); pos++) {
                    if (adapter.peek(pos) instanceof DownloadEntity e && e.getId() == done.getId()
                            && e.getFileStatus() != Download.FINISHED) stillActive = true;
                }
                moved.set(!stillActive);
            });
        }
        AtomicInteger after = new AtomicInteger();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> after.set(adapter.getItemCount()));
        Log.i(TAG, "finished one: count " + before.get() + " → " + after.get() + ", left the active block: " + moved.get());
        if (!moved.get()) mProblems.add("a finished download stayed in the active block");
        // The row moves to its date block, which may need a header there: at
        // most one more position, never fewer.
        if (after.get() < before.get() || after.get() > before.get() + 1) {
            mProblems.add("finishing one download changed the count " + before + " → " + after);
        }
    }

    // ------------------------------------------------------------------ churn

    /** Rewrites the active rows exactly as running downloads do. */
    private final class Churn {
        final class Write { final int id; final int progress; final long at; volatile boolean seen;
            Write(int id, int progress, long at) { this.id = id; this.progress = progress; this.at = at; } }
        final AtomicInteger writes = new AtomicInteger();
        final java.util.Map<Integer, Long> lastPersist = new java.util.concurrent.ConcurrentHashMap<>();
        final AtomicReference<Write> last = new AtomicReference<>();
        private final AtomicBoolean running = new AtomicBoolean();
        private HandlerThread thread;

        void start() {
            running.set(true);
            thread = new HandlerThread("scale-churn");
            thread.start();
            Handler h = new Handler(thread.getLooper());
            long step = WRITE_EVERY_MS / Math.max(1, mActive.size());
            h.post(new Runnable() {
                int i;
                @Override public void run() {
                    if (!running.get()) return;
                    DownloadEntity e = mActive.get(i++ % mActive.size());
                    synchronized (e) {
                        // A download the test finished stops writing (a real
                        // one's last write is its FINISHED row).
                        if (e.getFileStatus() == Download.PROGRESS) {
                            int p = (e.getFileProgress() + 1) % 99;
                            e.setFileProgress(p);
                            e.setFileSize(e.getFileSize() + 1_048_576);
                            last.set(new Write(e.getId(), p, SystemClock.elapsedRealtime()));
                            if (DB_CHURN) {
                                mRepo.add(e);   // the old shape: a row write per tick
                            } else {
                                // DownloadTask.onProgress now: the live store,
                                // and a row write only as a 30 s checkpoint.
                                mRepo.liveProgress().put(e.getId(), new com.solarized.firedown.data.repository.LiveProgressStore.Live(
                                        p, e.getFileSize(), false));
                                Long at = lastPersist.get(e.getId());
                                long now = SystemClock.elapsedRealtime();
                                if (at == null || now - at >= com.solarized.firedown.data.repository.LiveProgressStore.CHECKPOINT_MS) {
                                    lastPersist.put(e.getId(), now);
                                    mRepo.add(e);
                                }
                            }
                            writes.incrementAndGet();
                        }
                    }
                    h.postDelayed(this, step);
                }
            });
        }

        void stop() {
            running.set(false);
            if (thread != null) thread.quitSafely();
        }
    }

    // ------------------------------------------------------------------ seed

    private void seed(int n, int k) throws Exception {
        StoragePaths.ensureDownloadPath(mApp);
        mDir = new File(StoragePaths.getDownloadPath(mApp), "scalestress");
        assertTrue(mDir.isDirectory() || mDir.mkdirs());
        List<File> files = new ArrayList<>();
        for (String name : FILES) {
            File f = new File(mDir, name);
            copyFromShell(CORPUS + "/" + name, f);
            assertTrue("push " + CORPUS + "/" + name, f.length() > 0);
            files.add(f);
        }
        Random rnd = new Random(11);
        String[] words = {"Concert", "tutorial", "Interview", "news", "Trailer", "podcast", "Match",
                "recipe", "Lecture", "vlog", "Review", "clip", "Ünïcode", "_draft", "1080p", "Ñandú", "zoo"};
        long now = System.currentTimeMillis();
        long t0 = SystemClock.elapsedRealtime();
        for (int i = 0; i < n + k; i++) {
            boolean active = i >= n;
            int kind = rnd.nextInt(100);
            File f = kind < 70 ? files.get(rnd.nextInt(4)) : kind < 85 ? files.get(4) : files.get(5 + rnd.nextInt(2));
            DownloadEntity e = new DownloadEntity();
            e.setId(1_900_000_000 + i);
            String name = words[rnd.nextInt(words.length)] + " " + words[rnd.nextInt(words.length)] + " " + i
                    + f.getName().substring(f.getName().lastIndexOf('.'));
            e.setFileName(name);
            e.setFilePath(f.getAbsolutePath());
            StringBuilder sig = new StringBuilder();
            for (int c = 0; c < 240; c++) sig.append((char) ('a' + rnd.nextInt(26)));
            e.setFileUrl(URL_BASE + "cdn" + (i % 40) + "/v/" + i + "?sig=" + sig);
            e.setFileOriginUrl("https://site" + (i % 60) + ".example/watch/" + i);
            e.setFileMimeType(f.getName().endsWith(".mp3") ? "audio/mpeg"
                    : f.getName().endsWith(".jpg") ? "image/jpeg"
                    : f.getName().endsWith(".png") ? "image/png"
                    : f.getName().endsWith(".webm") ? "video/webm" : "video/mp4");
            e.setFileType(0);
            e.setFileStatus(active ? Download.PROGRESS : Download.FINISHED);
            e.setFileProgress(active ? 1 : 100);
            e.setFileSize(active ? 0 : (long) (Math.exp(rnd.nextDouble() * 9.5) * 100_000));
            e.setFileDate(active ? now : now - (long) (rnd.nextDouble() * 3 * 365 * 86_400_000L));
            e.setFileDuration(20_000_000L);
            mRepo.addSync(e);
            (active ? mActive : mRows).add(e);
        }
        Log.i(TAG, "seeded " + n + " + " + k + " rows in " + (SystemClock.elapsedRealtime() - t0) + " ms");
    }

    // ------------------------------------------------------------------ frames

    static final class FrameStats {
        final List<Double> ms = new ArrayList<>();
        int missed;   // frames past their own deadline (gfxinfo's "janky")
        @Override public String toString() {
            if (ms.isEmpty()) return "no frames";
            List<Double> s = new ArrayList<>(ms);
            Collections.sort(s);
            int over16 = 0, over33 = 0;
            for (double v : s) { if (v > 16.7) over16++; if (v > 33.4) over33++; }
            return String.format(Locale.US, "%d frames, missed deadline %d (%.1f %%), >33 ms %d, p50 %.1f p90 %.1f p99 %.1f max %.1f",
                    s.size(), missed, 100.0 * missed / s.size(), over33, s.get(s.size() / 2),
                    s.get((int) (s.size() * 0.9)), s.get(Math.min(s.size() - 1, (int) (s.size() * 0.99))),
                    s.get(s.size() - 1));
        }
    }

    private FrameStats measureFrames(Runnable during) {
        FrameStats stats = new FrameStats();
        HandlerThread t = new HandlerThread("frames");
        t.start();
        Window.OnFrameMetricsAvailableListener l = (w, m, dropped) -> {
            synchronized (stats) {
                stats.ms.add(m.getMetric(FrameMetrics.TOTAL_DURATION) / 1e6);
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    stats.missed += m.getMetric(FrameMetrics.TOTAL_DURATION) > m.getMetric(FrameMetrics.DEADLINE) ? 1 : 0;
                }
            }
        };
        mScenario.onActivity(a -> a.getWindow().addOnFrameMetricsAvailableListener(l, new Handler(t.getLooper())));
        during.run();
        SystemClock.sleep(500);
        mScenario.onActivity(a -> a.getWindow().removeOnFrameMetricsAvailableListener(l));
        t.quitSafely();
        synchronized (stats) { return stats; }
    }

    private void flings(RecyclerView rv) {
        for (int i = 0; i < 6; i++) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> rv.fling(0, 9_000));
            SystemClock.sleep(800);
        }
        for (int i = 0; i < 6; i++) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> rv.fling(0, -9_000));
            SystemClock.sleep(800);
        }
    }

    private void flingTop(RecyclerView rv) {
        for (int i = 0; i < 40; i++) {
            AtomicReference<Boolean> more = new AtomicReference<>(true);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                more.set(rv.canScrollVertically(-1));
                if (more.get()) rv.fling(0, -20_000);
            });
            if (!more.get()) return;
            SystemClock.sleep(400);
        }
    }

    // ------------------------------------------------------------------ helpers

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
        if (a instanceof ConcatAdapter c) {
            for (RecyclerView.Adapter<?> part : c.getAdapters()) {
                if (part instanceof DownloadItemAdapter d) return d;
            }
        }
        throw new IllegalStateException("no DownloadItemAdapter in " + a);
    }

    private int regularCount() {
        int c = 0;
        for (DownloadEntity e : mRepo.getAllRawList()) if (!e.isFileSafe()) c++;
        return c;
    }

    private List<DownloadEntity> ours() {
        List<DownloadEntity> out = new ArrayList<>();
        for (DownloadEntity e : mRepo.getAllRawList()) {
            String url = e.getFileUrl();
            if (url != null && url.startsWith(URL_BASE)) out.add(e);
        }
        return out;
    }

    /** This process's CPU over {@code ms}, as % of one core. */
    private static double cpuPercent(long ms) {
        long c0 = cpuTicks();
        long w0 = SystemClock.elapsedRealtime();
        SystemClock.sleep(ms);
        return 100.0 * (cpuTicks() - c0) / 100 * 1000 / (SystemClock.elapsedRealtime() - w0);
    }

    /** utime + stime per thread name (threads of one name summed), clock ticks. */
    private static java.util.Map<String, Long> threadTicks() {
        java.util.Map<String, Long> out = new java.util.HashMap<>();
        File[] tasks = new File("/proc/self/task").listFiles();
        if (tasks == null) return out;
        for (File t : tasks) {
            try {
                String stat = new String(java.nio.file.Files.readAllBytes(new File(t, "stat").toPath()));
                String name = stat.substring(stat.indexOf('(') + 1, stat.lastIndexOf(')'))
                        .replaceAll("[0-9]+$", "#");   // pool-3-thread-12 → pool-3-thread-#
                String[] f = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
                out.merge(name, Long.parseLong(f[11]) + Long.parseLong(f[12]), Long::sum);
            } catch (Exception ignored) { }
        }
        return out;
    }

    private static void logThreads(java.util.Map<String, Long> a, java.util.Map<String, Long> b, long wallMs) {
        List<java.util.Map.Entry<String, Long>> d = new ArrayList<>();
        for (java.util.Map.Entry<String, Long> e : b.entrySet()) {
            long delta = e.getValue() - a.getOrDefault(e.getKey(), 0L);
            if (delta > 0) d.add(java.util.Map.entry(e.getKey(), delta));
        }
        d.sort((x, y) -> Long.compare(y.getValue(), x.getValue()));
        StringBuilder sb = new StringBuilder("CPU by thread (% of one core):");
        for (int i = 0; i < Math.min(10, d.size()); i++) {
            sb.append(String.format(Locale.US, " %s %.0f%%;", d.get(i).getKey(), 100.0 * d.get(i).getValue() / 100 * 1000 / wallMs));
        }
        Log.i(TAG, sb.toString());
    }

    /** This process's utime + stime, in clock ticks. */
    private static long cpuTicks() {
        try {
            String stat = new String(java.nio.file.Files.readAllBytes(new File("/proc/self/stat").toPath()));
            String[] f = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            return Long.parseLong(f[11]) + Long.parseLong(f[12]);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String stats(List<Long> v) {
        if (v.isEmpty()) return "n=0";
        List<Long> s = new ArrayList<>(v);
        Collections.sort(s);
        return String.format(Locale.US, "n=%d median %d ms p90 %d ms max %d ms", s.size(),
                s.get(s.size() / 2), s.get(Math.min(s.size() - 1, (int) Math.ceil(s.size() * 0.9) - 1)),
                s.get(s.size() - 1));
    }

    private static void copyFromShell(String path, File dest) throws Exception {
        UiAutomation ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try (ParcelFileDescriptor pfd = ui.executeShellCommand("cat " + path);
             InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
