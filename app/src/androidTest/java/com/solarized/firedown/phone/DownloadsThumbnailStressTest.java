package com.solarized.firedown.phone;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;

import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.bumptech.glide.Glide;
import com.solarized.firedown.R;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.RepositoryEntryPoint;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.ui.LCEERecyclerView;
import com.solarized.firedown.ui.adapters.DownloadItemAdapter;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import dagger.hilt.android.EntryPointAccessors;

/**
 * The Downloads list's thumbnails under a fling: ~95 finished downloads of
 * many codecs and containers (the generated corpus pushed to
 * {@code /data/local/tmp/thumbcorpus}: H.264 faststart / moov-at-end, HEVC
 * 8/10-bit, VP9, AV1 mp4/webm, MPEG-4 AVI, MKV, MPEG-TS, fragmented MP4 with
 * and without sidx (the SABR / DASH shape), a sparse GOP, 4K, 1080p60,
 * vertical, rotated, a black opening, a 0.6 s clip, a one-hour file with a big
 * moov, audio with and without cover, a truncated file), dated OLDEST so they
 * sit at the bottom of the list, under the device's own rows.
 *
 * <p>Cold Glide caches, fling to the bottom like a user, then time every
 * visible thumbnail until it is a picture, the mime glyph or still empty, and
 * whether the picture is black. Then a second (warm) pass, and "Regenerate
 * thumbnail" timed idle and right after a fling. Results are logged under
 * {@code ThumbStress}; the test fails on a still-empty slot after the wait or
 * a black picture other than the black-opening clip.
 *
 * <p>Needs the corpus: {@code adb push thumbcorpus/. /data/local/tmp/thumbcorpus/}
 * (skipped without it). Removes its rows and files afterwards.
 */
@RunWith(AndroidJUnit4.class)
public class DownloadsThumbnailStressTest {

    private static final String TAG = "ThumbStress";
    private static final String CORPUS = "/data/local/tmp/thumbcorpus";
    private static final String URL_BASE = "https://thumbstress.test/";
    private static final long SETTLE_MS = 30_000;

    private Context mApp;
    private DownloadDataRepository mRepo;
    /** The phone's own downloads seen on screen: id → "real <mime>". */
    private final Map<Integer, String> mRealKind = new HashMap<>();
    /** Regenerate runs that were judged (a picture on the row at the tap). */
    private int mRegenerateJudged;
    private ActivityScenario<DownloadsActivity> mScenario;
    private final List<DownloadEntity> mRows = new ArrayList<>();
    private final Map<Integer, String> mKind = new HashMap<>();

    @Before
    public void setUp() throws Exception {
        mApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        mRepo = EntryPointAccessors.fromApplication(mApp, RepositoryEntryPoint.class).getDownloadDataRepository();
        assertNotNull(mRepo);
    }

    /** {@code -e mode full} (default: seed, measure, remove), {@code seed}
     *  (seed and keep — for an uninstall / reinstall / restore run),
     *  {@code measure} (measure the corpus rows already in the list, e.g. a
     *  restored one), {@code cleanup} (remove them). */
    private static String mode() {
        String m = InstrumentationRegistry.getArguments().getString("mode");
        return m == null ? "full" : m;
    }

    @After
    public void tearDown() throws Exception {
        if (mScenario != null) mScenario.close();
        if (mode().equals("cleanup")) mRows.addAll(ours());
        if (!mRows.isEmpty() && (mode().equals("full") || mode().equals("cleanup"))) {
            List<DownloadEntity> rows = new ArrayList<>(mRows);
            mRepo.deleteDownloads(rows, needGrant -> { });
            long until = SystemClock.uptimeMillis() + 30_000;
            while (SystemClock.uptimeMillis() < until && !ours().isEmpty()) SystemClock.sleep(200);
            for (DownloadEntity e : rows) new File(e.getFilePath()).delete();
        }
    }

    @Test
    public void flingToTheBottom() throws Exception {
        List<String> corpus = shell("ls " + CORPUS);
        if (corpus.isEmpty()) {
            Log.w(TAG, "no corpus in " + CORPUS + ": skipped");
            return;
        }
        String mode = mode();
        if (mode.equals("cleanup")) return;   // tearDown removes them
        if (mode.equals("measure")) {
            for (DownloadEntity e : ours()) {
                String url = e.getFileUrl();
                int q = url.indexOf('?');
                mKind.put(e.getId(), url.substring(URL_BASE.length(), q < 0 ? url.length() : q));
            }
            Log.i(TAG, "measure: " + mKind.size() + " corpus rows in the list");
            assertTrue("no corpus rows in the list", !mKind.isEmpty());
        } else {
            seed(corpus);
            if (mode.equals("seed")) return;
        }
        runPasses();
    }

    private void seed(List<String> corpus) throws Exception {
        StoragePaths.ensureDownloadPath(mApp);
        File dir = new File(StoragePaths.getDownloadPath(mApp));
        long base = 1_600_000_000_000L;   // 2020: oldest, so the bottom of the list
        int index = 0;
        Random rnd = new Random(7);
        for (String name : corpus) {
            // ff_*: formats the platform cannot read (FLV, WMV, MPEG-PS,
            // ProRes, MJPEG AVI, Theora), so every one goes through the
            // FFmpeg fallback — six of each, to run several native decodes
            // at once.
            int copies = name.startsWith("h264_4k") || name.startsWith("long_") ? 1
                    : name.startsWith("ff_") ? 6 : name.startsWith("img_") ? 12 : 4;
            for (int k = 0; k < copies; k++) {
                File f = new File(dir, "ts" + k + "-" + name);
                copyFromShell(CORPUS + "/" + name, f);
                DownloadEntity e = new DownloadEntity();
                e.setId(Math.abs(rnd.nextInt()) + 1);
                e.setFileName(f.getName());
                e.setFilePath(f.getAbsolutePath());
                e.setFileUrl(URL_BASE + name + "?k=" + k);
                e.setFileOriginUrl(URL_BASE);
                e.setFileMimeType(mimeOf(name));
                e.setFileType(0);
                e.setFileStatus(Download.FINISHED);
                e.setFileProgress(100);
                e.setFileSize(f.length());
                e.setFileDate(base + (index++) * 1000L);
                e.setFileDuration(durationUsOf(name));
                mRepo.addSync(e);
                mRows.add(e);
                mKind.put(e.getId(), name);
            }
        }
        long until = SystemClock.uptimeMillis() + 30_000;
        while (SystemClock.uptimeMillis() < until && ours().size() < mRows.size()) SystemClock.sleep(200);
        Log.i(TAG, "rows: " + mRows.size() + " in " + dir);
    }

    private void runPasses() {
        // Cold caches: what a user sees after the process restarted.
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Glide.get(mApp).clearMemory());
        Glide.get(mApp).clearDiskCache();

        mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
        SystemClock.sleep(2500);

        List<String> problems = new ArrayList<>();
        Log.i(TAG, "=== pass 0: cold, page by page through the whole list ===");
        problems.addAll(pageByPage("page"));

        // Cold again for the fling.
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Glide.get(mApp).clearMemory());
        Glide.get(mApp).clearDiskCache();
        flingToTop();
        SystemClock.sleep(1500);
        Log.i(TAG, "=== pass 1: cold, fling to the bottom ===");
        flingToBottom();
        problems.addAll(measure("cold"));

        Log.i(TAG, "=== pass 2: warm, back to the top and down again ===");
        flingToTop();
        flingToBottom();
        problems.addAll(measure("warm"));

        Log.i(TAG, "=== pass 3: memory cache cleared, disk cache kept ===");
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Glide.get(mApp).clearMemory());
        flingToTop();
        flingToBottom();
        problems.addAll(measure("disk"));

        Log.i(TAG, "=== pass 4: thrash — ten fast flings up and down, cold ===");
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Glide.get(mApp).clearMemory());
        Glide.get(mApp).clearDiskCache();
        RecyclerView rv = recycler();
        for (int i = 0; i < 10; i++) {
            int dir = i % 2 == 0 ? 1 : -1;
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> rv.fling(0, dir * 22_000));
            SystemClock.sleep(250);
        }
        flingToBottom();
        problems.addAll(measure("thrash"));

        // The chip filters run AFTER the rows load (PagingDataTransforms
        // .filter) while placeholders count every row: a jump under a chip
        // can land on rows the chip removes. Each chip: fling to the bottom,
        // and nothing may stay a placeholder.
        for (int chip : new int[]{R.id.chip_video, R.id.chip_audio, R.id.chip_image}) {
            String name = mApp.getResources().getResourceEntryName(chip);
            Log.i(TAG, "=== chip " + name + " (cold) ===");
            // Cold: with warm caches every tile is a cache hit and the pass
            // measures nothing about loading.
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Glide.get(mApp).clearMemory());
            Glide.get(mApp).clearDiskCache();
            clickChip(chip);
            SystemClock.sleep(1500);
            flingToBottom();
            problems.addAll(measure(name + "-bottom"));
            flingToTop();
            problems.addAll(measure(name + "-top"));
            clickChip(chip);   // off again
            SystemClock.sleep(1500);
        }

        Log.i(TAG, "=== regenerate ===");
        problems.addAll(regenerate("idle", false));
        problems.addAll(regenerate("after a fling", true));
        // Each run judges only a row that showed a picture at the tap; a run
        // with no such row says nothing — both silent is a test that measured
        // nothing, not a pass.
        if (mRegenerateJudged == 0) problems.add("regenerate: neither run had a picture to judge");

        Log.i(TAG, "problems: " + problems);
        assertTrue("thumbnail problems:\n" + String.join("\n", problems), problems.isEmpty());
    }

    // ------------------------------------------------------------------ scroll

    private void clickChip(int id) {
        mScenario.onActivity(a -> {
            View chip = a.findViewById(id);
            if (chip != null) chip.performClick();
        });
    }

    private RecyclerView recycler() {
        AtomicReference<RecyclerView> rv = new AtomicReference<>();
        mScenario.onActivity(a -> {
            LCEERecyclerView l = a.findViewById(R.id.list_recycler_lcee);
            rv.set(l.getRecyclerView());
        });
        return rv.get();
    }

    private void flingToBottom() {
        RecyclerView rv = recycler();
        for (int i = 0; i < 60; i++) {
            AtomicReference<Boolean> more = new AtomicReference<>(true);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                more.set(rv.canScrollVertically(1));
                if (more.get()) rv.fling(0, 18_000);
            });
            if (!more.get()) return;
            SystemClock.sleep(350);
        }
    }

    private void flingToTop() {
        RecyclerView rv = recycler();
        for (int i = 0; i < 60; i++) {
            AtomicReference<Boolean> more = new AtomicReference<>(true);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                more.set(rv.canScrollVertically(-1));
                if (more.get()) rv.fling(0, -18_000);
            });
            if (!more.get()) return;
            SystemClock.sleep(350);
        }
    }

    /** Scrolls down one screen at a time (a user reading the list), timing
     *  every screen's thumbnails of ours. */
    private List<String> pageByPage(String pass) {
        RecyclerView rv = recycler();
        List<String> problems = new ArrayList<>();
        for (int page = 0; page < 80; page++) {
            problems.addAll(measure(pass + page));
            AtomicReference<Boolean> more = new AtomicReference<>(true);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                more.set(rv.canScrollVertically(1));
                if (more.get()) rv.scrollBy(0, (int) (rv.getHeight() * 0.9f));
            });
            if (!more.get()) break;
        }
        return problems;
    }

    // ------------------------------------------------------------------ measure

    /** Polls the visible rows of ours until each is a picture or the glyph. */
    private List<String> measure(String pass) {
        RecyclerView rv = recycler();
        long t0 = SystemClock.uptimeMillis();
        Map<Integer, String> state = new LinkedHashMap<>();
        Map<Integer, Long> resolvedAt = new HashMap<>();
        Map<Integer, Long> placeholderSince = new HashMap<>();
        long worstPlaceholder = 0;
        while (SystemClock.uptimeMillis() - t0 < SETTLE_MS) {
            Map<Integer, String> now = snapshot(rv);
            long t = SystemClock.uptimeMillis() - t0;
            for (Map.Entry<Integer, String> s2 : now.entrySet()) {
                if (s2.getKey() < 0) placeholderSince.putIfAbsent(s2.getKey(), t);
            }
            // A placeholder no longer one: its row loaded.
            for (Integer k : new ArrayList<>(placeholderSince.keySet())) {
                if (!now.containsKey(k)) {
                    worstPlaceholder = Math.max(worstPlaceholder, t - placeholderSince.remove(k));
                    state.remove(k);
                }
            }
            state.putAll(now);
            for (Map.Entry<Integer, String> s : now.entrySet()) {
                if (!s.getValue().equals("empty") && !s.getValue().equals("placeholder") && !resolvedAt.containsKey(s.getKey())) {
                    resolvedAt.put(s.getKey(), SystemClock.uptimeMillis() - t0);
                }
            }
            if (!now.containsValue("empty") && !now.containsValue("placeholder")) break;
            SystemClock.sleep(100);
        }
        List<String> problems = new ArrayList<>();
        for (Map.Entry<Integer, String> s : state.entrySet()) {
            boolean real = s.getKey() >= 0 && !mKind.containsKey(s.getKey());
            String kind = s.getKey() < 0 ? "row " + (-1 - s.getKey())
                    : real ? mRealKind.get(s.getKey()) : mKind.get(s.getKey());
            Long at = resolvedAt.get(s.getKey());
            Log.i(TAG, String.format(Locale.US, "%s %-22s %-9s %s", pass, kind, s.getValue(),
                    at == null ? "never" : at + " ms"));
            if (s.getValue().equals("placeholder")) problems.add(pass + ": " + kind + " still a paging placeholder after " + SETTLE_MS + " ms");
            if (s.getValue().equals("empty")) problems.add(pass + ": " + kind + " still empty after " + SETTLE_MS + " ms");
            // A real video may open on black: only the test clips are judged.
            if (!real && s.getValue().equals("black") && !kind.startsWith("black_open")) problems.add(pass + ": " + kind + " black");
        }
        long worst = 0;
        long worstReal = 0;
        int real = 0;
        for (Map.Entry<Integer, Long> v : resolvedAt.entrySet()) {
            if (v.getKey() >= 0 && !mKind.containsKey(v.getKey())) {
                worstReal = Math.max(worstReal, v.getValue());
                real++;
            } else {
                worst = Math.max(worst, v.getValue());
            }
        }
        if (!state.isEmpty() || worstPlaceholder > 0) {
            Log.i(TAG, pass + ": visible=" + (state.size() - real) + " slowest=" + worst + " ms"
                    + (real > 0 ? " | real=" + real + " slowest=" + worstReal + " ms" : "")
                    + (worstPlaceholder > 0 ? " | placeholders loaded within " + worstPlaceholder + " ms" : ""));
        }
        return problems;
    }

    /** Our visible rows: id → picture | black | glyph | empty. */
    private Map<Integer, String> snapshot(RecyclerView rv) {
        Map<Integer, String> out = new LinkedHashMap<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            for (int i = 0; i < rv.getChildCount(); i++) {
                View child = rv.getChildAt(i);
                Object item = itemOf(rv, child);
                if (item == null && isDownloadRow(rv, child)) {
                    // A paging PLACEHOLDER on screen: the row's data is not
                    // loaded, so the adapter binds nothing and the tile shows
                    // whatever the recycled view held.
                    out.put(-1 - rv.getChildViewHolder(child).getBindingAdapterPosition(), "placeholder");
                    continue;
                }
                if (!(item instanceof DownloadEntity e)) continue;
                // The phone's own downloads are measured too (reported apart:
                // the test clips are small, alike and freshly written, so they
                // are easier than real files).
                if (!mKind.containsKey(e.getId())) mRealKind.put(e.getId(), "real " + e.getFileMimeType());
                ImageView img = child.findViewById(R.id.image);
                if (img == null) continue;
                out.put(e.getId(), classify(img.getDrawable()));
            }
        });
        return out;
    }

    private static String classify(Drawable d) {
        if (d instanceof LayerDrawable layers && layers.getNumberOfLayers() > 0) {
            d = layers.getDrawable(layers.getNumberOfLayers() - 1);   // a cross-fade's target
        }
        if (d == null || d instanceof android.graphics.drawable.ColorDrawable) return "empty";
        if (d.getClass().getName().contains("MimeTypeFallback")) return "glyph";
        Bitmap b = null;
        if (d instanceof BitmapDrawable bd) b = bd.getBitmap();
        // A ColorDrawable (GlideHelper's loading ground included) is the slot
        // waiting for its picture.
        if (b == null) return d instanceof android.graphics.drawable.ColorDrawable ? "empty" : "picture";
        return isBlack(b) ? "black" : "picture";
    }

    private static boolean isBlack(Bitmap b) {
        Bitmap s = b.getConfig() == Bitmap.Config.HARDWARE ? b.copy(Bitmap.Config.ARGB_8888, false) : b;
        if (s == null) return false;
        long sum = 0;
        int n = 0;
        for (int y = 0; y < 12; y++) {
            for (int x = 0; x < 12; x++) {
                int c = s.getPixel(x * (s.getWidth() - 1) / 11, y * (s.getHeight() - 1) / 11);
                sum += (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
                n++;
            }
        }
        return sum / n < 20;
    }

    // ------------------------------------------------------------------ regenerate

    /** The Downloads option "Regenerate thumbnail" on a visible row of ours,
     *  timed until its picture changes. */
    private List<String> regenerate(String label, boolean afterFling) {
        RecyclerView rv = recycler();
        if (!afterFling) flingToBottom();   // the corpus is at the bottom
        if (afterFling) {
            flingToTop();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Glide.get(mApp).clearMemory());
            flingToBottom();
        }
        AtomicReference<DownloadEntity> pick = new AtomicReference<>();
        AtomicReference<Object> before = new AtomicReference<>();
        // The bottom screen can hold only images / audio of ours: walk up a
        // screen at a time until a video of ours is on screen (it used to
        // give up, and the run judged nothing).
        for (int step = 0; step < 40 && pick.get() == null; step++) {
            if (step > 0) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync(
                        () -> rv.scrollBy(0, -(int) (rv.getHeight() * 0.9f)));
                SystemClock.sleep(600);
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (int i = 0; i < rv.getChildCount() && pick.get() == null; i++) {
                    View child = rv.getChildAt(i);
                    Object item = itemOf(rv, child);
                    if (item instanceof DownloadEntity e && mKind.containsKey(e.getId())
                            && e.getFileMimeType().startsWith("video/")) {
                        pick.set(e);
                        before.set(bitmapOf(((ImageView) child.findViewById(R.id.image)).getDrawable()));
                    }
                }
            });
        }
        if (pick.get() == null) {
            Log.w(TAG, "regenerate " + label + ": no video of ours on screen");
            return java.util.Collections.emptyList();
        }
        int id = pick.get().getId();
        // Tap only once the row SHOWS its picture: the question is whether
        // the picture it has survives until the new one (no grey between).
        long waitFrom = SystemClock.uptimeMillis();
        while (before.get() == null && SystemClock.uptimeMillis() - waitFrom < SETTLE_MS) {
            SystemClock.sleep(50);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (int i = 0; i < rv.getChildCount(); i++) {
                    View child = rv.getChildAt(i);
                    if (itemOf(rv, child) instanceof DownloadEntity e && e.getId() == id) {
                        before.set(bitmapOf(((ImageView) child.findViewById(R.id.image)).getDrawable()));
                    }
                }
            });
        }
        // Every drawn frame until the new picture: was the row ever grey /
        // empty (the Regenerate flash), and how many views showed it (a
        // crossfade into a second holder)?
        java.util.concurrent.atomic.AtomicInteger frames = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger greyFrames = new java.util.concurrent.atomic.AtomicInteger();
        java.util.Set<Integer> views = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
        // Run-length sequence of what the row showed: O = the picture it had
        // at the tap, G = grey/empty, N = another picture (the new frame),
        // X = a drawable that is no picture.
        StringBuilder seq = new StringBuilder();
        Object beforeBitmap = before.get();
        android.view.ViewTreeObserver.OnPreDrawListener frameWatch = () -> {
            frames.incrementAndGet();
            boolean grey = false;
            char state = 0;
            for (int i = 0; i < rv.getChildCount(); i++) {
                View c = rv.getChildAt(i);
                if (itemOf(rv, c) instanceof DownloadEntity e && e.getId() == id) {
                    ImageView iv = c.findViewById(R.id.image);
                    views.add(System.identityHashCode(iv));
                    android.graphics.drawable.Drawable d = iv.getDrawable();
                    if (d == null || d instanceof android.graphics.drawable.ColorDrawable) grey = true;
                    else {
                        // X = a drawable that is no picture at all (never a
                        // valid end of a Regenerate).
                        Object bm = bitmapOf(d);
                        state = bm == null ? 'X' : bm == beforeBitmap ? 'O' : 'N';
                    }
                }
            }
            if (grey) { greyFrames.incrementAndGet(); state = 'G'; }
            if (state != 0 && (seq.length() == 0 || seq.charAt(seq.length() - 1) != state)) seq.append(state);
            return true;
        };
        InstrumentationRegistry.getInstrumentation().runOnMainSync(
                () -> rv.getViewTreeObserver().addOnPreDrawListener(frameWatch));
        try {
            regenerateWatched(label, rv, pick.get(), before);
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(
                    () -> rv.getViewTreeObserver().removeOnPreDrawListener(frameWatch));
            Log.i(TAG, "regenerate " + label + ": grey frames=" + greyFrames.get() + " of " + frames.get()
                    + " drawn, views showing the row=" + views.size() + ", sequence " + seq
                    + (beforeBitmap == null ? " (the row had NO picture at the tap)" : ""));
        }
        // The picture on screen must stay until the new one (O then N, never
        // grey between: the Regenerate flash). Only judged when the row had a
        // picture at the tap.
        List<String> out = new ArrayList<>();
        if (beforeBitmap != null) mRegenerateJudged++;
        if (beforeBitmap != null && seq.indexOf("X") >= 0) {
            out.add("regenerate " + label + ": the row showed a non-picture drawable (" + seq + ")");
        }
        // The mime glyph is a generated BITMAP, so the sequence cannot tell it
        // from a frame: the row's negative-cache flag says the decode failed.
        DownloadEntity after = mRepo.findByIdSync(id);
        if (beforeBitmap != null && after != null && after.isFileThumbnailUnavailable()) {
            out.add("regenerate " + label + ": ended on the mime glyph (the new frame did not decode)");
        }
        if (beforeBitmap != null && seq.indexOf("G") >= 0) {
            out.add("regenerate " + label + ": the row went grey between pictures (" + seq + ")");
        }
        if (beforeBitmap != null && seq.indexOf("N") < 0) {
            out.add("regenerate " + label + ": no new picture (" + seq + ")");
        }
        return out;
    }

    private void regenerateWatched(String label, RecyclerView rv, DownloadEntity picked,
                                   AtomicReference<Object> before) {
        long t0 = SystemClock.uptimeMillis();
        mRepo.updateDownloadThumb(picked);
        int id = picked.getId();
        while (SystemClock.uptimeMillis() - t0 < SETTLE_MS) {
            AtomicReference<Object> now = new AtomicReference<>();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (int i = 0; i < rv.getChildCount(); i++) {
                    View child = rv.getChildAt(i);
                    Object item = itemOf(rv, child);
                    if (item instanceof DownloadEntity e && e.getId() == id) {
                        now.set(bitmapOf(((ImageView) child.findViewById(R.id.image)).getDrawable()));
                    }
                }
            });
            AtomicReference<Integer> placeholders = new AtomicReference<>(0);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                int n = 0;
                for (int i = 0; i < rv.getChildCount(); i++) {
                    View c = rv.getChildAt(i);
                    if (itemOf(rv, c) == null && isDownloadRow(rv, c)) n++;
                }
                placeholders.set(n);
            });
            if ((SystemClock.uptimeMillis() - t0) % 2000 < 100) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < rv.getChildCount(); i++) {
                        View c = rv.getChildAt(i);
                        RecyclerView.ViewHolder h = rv.getChildViewHolder(c);
                        if (!(h.getBindingAdapter() instanceof DownloadItemAdapter d)) continue;
                        int pos = h.getBindingAdapterPosition();
                        Object it = pos == RecyclerView.NO_POSITION ? "nopos" : d.peek(pos);
                        if (it instanceof DownloadEntity e && e.getId() == id) {
                            sb.append(" row@").append(pos).append(" loaded pos=").append(e.getThumbnailDuration())
                                    .append(" holderType=").append(h.getItemViewType());
                        }
                        if (i == 0) sb.append(" firstVisible=").append(pos);
                        if (i == rv.getChildCount() - 1) sb.append(" lastVisible=").append(pos)
                                .append(" count=").append(d.getItemCount());
                    }
                    Log.i(TAG, "regenerate " + label + " t=" + (SystemClock.uptimeMillis() - t0) + "ms" + sb);
                });
            }
            if (placeholders.get() > 0 && (SystemClock.uptimeMillis() - t0) % 1000 < 100) {
                Log.i(TAG, "regenerate " + label + ": " + placeholders.get() + " placeholder rows on screen at "
                        + (SystemClock.uptimeMillis() - t0) + " ms");
            }
            if (now.get() != null && now.get() != before.get()) {
                Log.i(TAG, "regenerate " + label + " (" + mKind.get(id) + "): new picture after "
                        + (SystemClock.uptimeMillis() - t0) + " ms");
                return;
            }
            SystemClock.sleep(100);
        }
        Log.i(TAG, "regenerate " + label + ": NO new picture after " + SETTLE_MS + " ms");
    }

    /** The download a visible child shows (the list is a ConcatAdapter:
     *  banners + the downloads adapter), or null. */
    /** A child of the downloads adapter (not a banner), loaded or not. */
    private static boolean isDownloadRow(RecyclerView rv, View child) {
        RecyclerView.ViewHolder h = rv.getChildViewHolder(child);
        return h.getBindingAdapter() instanceof DownloadItemAdapter
                && h.getBindingAdapterPosition() != RecyclerView.NO_POSITION;
    }

    private static Object itemOf(RecyclerView rv, View child) {
        RecyclerView.ViewHolder h = rv.getChildViewHolder(child);
        int pos = h.getBindingAdapterPosition();
        if (pos == RecyclerView.NO_POSITION) return null;
        return h.getBindingAdapter() instanceof DownloadItemAdapter d ? d.peek(pos) : null;
    }

    private static Object bitmapOf(Drawable d) {
        if (d instanceof LayerDrawable layers && layers.getNumberOfLayers() > 0) {
            d = layers.getDrawable(layers.getNumberOfLayers() - 1);
        }
        return d instanceof BitmapDrawable bd ? bd.getBitmap() : null;
    }

    // ------------------------------------------------------------------ helpers

    private List<DownloadEntity> ours() {
        List<DownloadEntity> out = new ArrayList<>();
        for (DownloadEntity e : mRepo.getAllRawList()) {
            String url = e.getFileUrl();
            if (url != null && url.startsWith(URL_BASE)) out.add(e);
        }
        return out;
    }

    private static String mimeOf(String name) {
        if (name.endsWith(".jpg")) return "image/jpeg";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".flv")) return "video/x-flv";
        if (name.endsWith(".wmv")) return "video/x-ms-wmv";
        if (name.endsWith(".mpg")) return "video/mpeg";
        if (name.endsWith(".mov")) return "video/quicktime";
        if (name.endsWith(".ogv")) return "video/ogg";
        if (name.endsWith(".webm")) return name.startsWith("opus") ? "audio/webm" : "video/webm";
        if (name.endsWith(".mkv")) return "video/x-matroska";
        if (name.endsWith(".ts")) return "video/mp2t";
        if (name.endsWith(".avi")) return "video/x-msvideo";
        if (name.endsWith(".mp3")) return "audio/mpeg";
        if (name.endsWith(".m4a")) return "audio/mp4";
        return "video/mp4";
    }

    private static long durationUsOf(String name) {
        if (name.startsWith("long_moov") || name.startsWith("long_ts")) return 3_600_000_000L;
        if (name.startsWith("long_frag")) return 7_200_000_000L;
        if (name.startsWith("sparse_gop")) return 120_000_000L;
        if (name.startsWith("short")) return 600_000L;
        if (name.startsWith("h264_4k")) return 8_000_000L;
        if (name.startsWith("h264_1080p60") || name.startsWith("ff_mjpeg")) return 10_000_000L;
        if (name.startsWith("ff_prores")) return 6_000_000L;
        if (name.startsWith("vertical") || name.startsWith("rotated")) return 15_000_000L;
        return 20_000_000L;
    }

    private static List<String> shell(String cmd) throws Exception {
        UiAutomation ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        List<String> out = new ArrayList<>();
        try (ParcelFileDescriptor pfd = ui.executeShellCommand(cmd);
             InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            String all = new String(in.readAllBytes());
            for (String line : all.split("\n")) if (!line.trim().isEmpty() && !line.contains("No such")) out.add(line.trim());
        }
        return out;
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
