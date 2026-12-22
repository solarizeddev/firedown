package com.solarized.firedown.phone;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;

import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.solarized.firedown.Preferences;
import com.solarized.firedown.R;
import com.solarized.firedown.Sorting;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.di.RepositoryEntryPoint;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.DownloadSeparatorEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.ui.LCEERecyclerView;
import com.solarized.firedown.ui.adapters.DownloadItemAdapter;
import com.solarized.firedown.utils.DownloadSortOrganizer;
import com.solarized.firedown.utils.Utils;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import dagger.hilt.android.EntryPointAccessors;

/**
 * The sizes the Downloads screen shows, read off the real views, in grid and
 * list, under every sort and every filter chip: each seeded file's size is
 * there exactly when it should be, an unknown size never reads "0", and every
 * section header on screen states the count and size of its own rows.
 *
 * <p>Seeds 16 small rows, removes them, and puts the user's sort and layout
 * back. Needs the screen on and unlocked. Logcat tag {@code DownloadFacts}.
 */
@RunWith(AndroidJUnit4.class)
public class DownloadsFactsDeviceTest {

    private static final String TAG = "DownloadFacts";
    private static final String URL_BASE = "https://factstest.test/";
    private static final long KB = 1024, MB = KB * 1024;

    private static final String[][] TYPES = {
            {"video/mp4", "mp4"}, {"audio/mpeg", "mp3"}, {"image/jpeg", "jpg"}, {"image/gif", "gif"},
            {"application/pdf", "pdf"}, {"application/zip", "zip"}, {"text/vtt", "vtt"},
            {"application/vnd.android.package-archive", "apk"}};
    private static final int[] CHIPS = {View.NO_ID, R.id.chip_video, R.id.chip_audio, R.id.chip_image,
            R.id.chip_gif, R.id.chip_doc, R.id.chip_zip, R.id.chip_subtitle, R.id.chip_apk};
    private static final int[] SORTS = {Sorting.SORT_DATE, Sorting.SORT_SIZE, Sorting.SORT_ALPHABET, Sorting.SORT_DOMAIN};
    private static final String[] SORT_NAMES = {"date", "size", "name", "domain"};

    private Context mApp;
    private SharedPreferences mPrefs;
    private DownloadDataRepository mRepo;
    private ActivityScenario<DownloadsActivity> mScenario;
    private File mDir;
    private int mSortBefore;
    private boolean mGridBefore;
    private final List<String> mProblems = new ArrayList<>();
    private int mChecked, mHeaders;

    @Before
    public void setUp() throws Exception {
        mApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        mRepo = EntryPointAccessors.fromApplication(mApp, RepositoryEntryPoint.class).getDownloadDataRepository();
        assertNotNull(mRepo);
        mPrefs = PreferenceManager.getDefaultSharedPreferences(mApp);
        mSortBefore = mPrefs.getInt(Preferences.SORT_LOCAL, Sorting.SORT_DATE);
        mGridBefore = mPrefs.getBoolean(Preferences.SORT_DOWNLOADS_LIST, true);
        seed();
    }

    @After
    public void tearDown() {
        if (mScenario != null) mScenario.close();
        prefs(mSortBefore, mGridBefore);
        List<DownloadEntity> ours = ours();
        if (!ours.isEmpty()) mRepo.deleteDownloads(ours, needGrant -> { });
        long until = SystemClock.uptimeMillis() + 30_000;
        while (SystemClock.uptimeMillis() < until && !ours().isEmpty()) SystemClock.sleep(200);
        File[] files = mDir == null ? null : mDir.listFiles();
        if (files != null) for (File f : files) f.delete();
        if (mDir != null) mDir.delete();
        Log.i(TAG, "cleanup: rows left " + ours().size());
    }

    private void prefs(int sort, boolean grid) {
        mPrefs.edit().putInt(Preferences.SORT_LOCAL, sort).putBoolean(Preferences.SORT_DOWNLOADS_LIST, grid).commit();
    }

    /** Two of each type: one with a size of its own, one of unknown size. */
    private void seed() throws Exception {
        StoragePaths.ensureDownloadPath(mApp);
        mDir = new File(StoragePaths.getDownloadPath(mApp), "factstest");
        assertTrue(mDir.isDirectory() || mDir.mkdirs());
        long now = System.currentTimeMillis();
        for (int i = 0; i < TYPES.length * 2; i++) {
            String[] type = TYPES[i / 2];
            boolean known = i % 2 == 0;
            File f = new File(mDir, "facts" + i + "." + type[1]);
            try (FileOutputStream out = new FileOutputStream(f)) { out.write(new byte[]{1, 2, 3}); }
            DownloadEntity e = new DownloadEntity();
            e.setId(1_800_000_000 + i);
            e.setFileName("facts test " + i + "." + type[1]);
            e.setFilePath(f.getAbsolutePath());
            e.setFileUrl(URL_BASE + i);
            e.setFileOriginUrl(URL_BASE + "page/" + i);
            e.setFileMimeType(type[0]);
            e.setFileStatus(Download.FINISHED);
            e.setFileProgress(100);
            e.setFileSize(known ? (7 + 3L * i) * MB + 300 * KB : 0);
            e.setFileDate(now - i);
            if (i / 2 < 2) e.setFileDurationFormatted("00:03:" + (10 + i));
            mRepo.addSync(e);
        }
        long until = SystemClock.uptimeMillis() + 20_000;
        while (SystemClock.uptimeMillis() < until && ours().size() < TYPES.length * 2) SystemClock.sleep(100);
        assertTrue("seeded", ours().size() == TYPES.length * 2);
    }

    @Test
    public void sizesUnderEverySortAndFilter() {
        for (boolean grid : new boolean[]{true, false}) {
            for (int s = 0; s < SORTS.length; s++) {
                prefs(SORTS[s], grid);
                mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
                SystemClock.sleep(2500);
                for (int chip : CHIPS) {
                    if (chip != View.NO_ID) click(chip);
                    SystemClock.sleep(900);
                    String at = (grid ? "grid" : "list") + ", sort " + SORT_NAMES[s] + ", "
                            + (chip == View.NO_ID ? "no chip" : mApp.getResources().getResourceEntryName(chip));
                    check(at, grid, SORTS[s], chip);
                    if (chip != View.NO_ID) click(chip);   // off again
                    SystemClock.sleep(500);
                }
                mScenario.close();
                mScenario = null;
            }
        }
        Log.i(TAG, "checked " + mChecked + " rows and " + mHeaders + " headers; problems: " + mProblems.size());
        for (String p : mProblems) Log.w(TAG, p);
        assertTrue("no rows were checked", mChecked > 100 && mHeaders > 50);
        assertTrue(String.join("\n", mProblems), mProblems.isEmpty());
    }

    /** A recording has no percentage: its size, growing in memory with no row
     *  write, is what says it is alive, in grid and in list. */
    @Test
    public void aLiveRecordingShowsItsSizeGrowing() {
        DownloadEntity e = new DownloadEntity();
        e.setId(1_800_000_900);
        e.setFileName("facts live.mp4");
        e.setFilePath(new File(mDir, "live.mp4").getAbsolutePath());
        e.setFileUrl(URL_BASE + "live");
        e.setFileOriginUrl(URL_BASE + "page/live");
        e.setFileMimeType("video/mp4");
        e.setFileStatus(Download.PROGRESS);
        e.setFilelive(true);
        e.setFileDate(System.currentTimeMillis());
        mRepo.addSync(e);
        com.solarized.firedown.data.repository.LiveProgressStore store = mRepo.liveProgress();
        for (boolean grid : new boolean[]{true, false}) {
            String at = grid ? "grid" : "list";
            int id = grid ? R.id.image_progress : R.id.progress_text;
            store.remove(e.getId());
            prefs(Sorting.SORT_DATE, grid);
            mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
            SystemClock.sleep(2500);
            String before = liveText(e.getId(), id);
            Log.i(TAG, at + ", nothing written yet: \"" + before + "\"");
            if (grid && !"".equals(before)) mProblems.add(at + ": a caption with nothing recorded: " + before);
            for (long mb : new long[]{1, 2, 7, 1500}) {
                store.put(e.getId(), new com.solarized.firedown.data.repository.LiveProgressStore.Live(0, mb * MB, true));
                SystemClock.sleep(500);
                String shown = liveText(e.getId(), id);
                Log.i(TAG, at + ", recording at " + mb + " MB: \"" + shown + "\"");
                if (!Utils.getFileSize(mb * MB).equals(shown)) {
                    mProblems.add(at + ": " + mb + " MB recorded, the row shows \"" + shown + "\"");
                }
                String header = runningHeader();
                String want = runningHeaderWanted(e.getId(), mb * MB);
                Log.i(TAG, at + ", its header: \"" + header + "\"");
                if (!want.equals(header)) mProblems.add(at + ": the Downloading header reads \"" + header + "\", want \"" + want + "\"");
            }
            store.put(e.getId(), new com.solarized.firedown.data.repository.LiveProgressStore.Live(40, 9 * MB, false));
            SystemClock.sleep(500);
            String percent = liveText(e.getId(), id);
            Log.i(TAG, at + ", an ordinary download at 40 %: \"" + percent + "\"");
            if (grid && !"".equals(percent)) mProblems.add(at + ": a download with a percentage also states " + percent);
            mScenario.close();
            mScenario = null;
        }
        store.remove(e.getId());
        assertTrue(String.join("\n", mProblems), mProblems.isEmpty());
    }

    private String runningHeaderWanted(int id, long bytes) {
        int count = 0;
        for (DownloadEntity e : mRepo.getAllRawList()) {
            if (e.isFileSafe() || e.getFileStatus() != Download.PROGRESS && e.getFileStatus() != Download.QUEUED) continue;
            count++;
            if (e.getId() != id && e.getFileStatus() == Download.PROGRESS) bytes += e.getFileSize();
        }
        return mApp.getResources().getQuantityString(R.plurals.downloads_group_files, count, count) + " · " + Utils.getFileSize(bytes);
    }

    /** The "Downloading" header's second line, or null when it is off screen. */
    private String runningHeader() {
        RecyclerView rv = recycler();
        DownloadItemAdapter adapter = adapter(rv);
        AtomicReference<String> out = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            for (int i = 0; i < rv.getChildCount(); i++) {
                RecyclerView.ViewHolder h = rv.getChildViewHolder(rv.getChildAt(i));
                if (h.getBindingAdapter() == adapter && h.getBindingAdapterPosition() >= 0
                        && adapter.peek(h.getBindingAdapterPosition()) instanceof DownloadSeparatorEntity sep
                        && sep.getCategory() == DownloadSortOrganizer.ACTIVE_CATEGORY) {
                    out.set(text(rv.getChildAt(i), R.id.item_header_subtitle));
                }
            }
        });
        return out.get();
    }

    /** The text of view {@code id} on the row of a download on screen, or null. */
    private String liveText(int downloadId, int id) {
        RecyclerView rv = recycler();
        DownloadItemAdapter adapter = adapter(rv);
        AtomicReference<String> out = new AtomicReference<>();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            for (int i = 0; i < rv.getChildCount(); i++) {
                View c = rv.getChildAt(i);
                RecyclerView.ViewHolder h = rv.getChildViewHolder(c);
                if (h.getBindingAdapter() == adapter && h.getBindingAdapterPosition() >= 0
                        && adapter.peek(h.getBindingAdapterPosition()) instanceof DownloadEntity d && d.getId() == downloadId) {
                    out.set(id == R.id.image_progress
                            ? ((com.solarized.firedown.ui.ProgressOverlayView) c.findViewById(id)).getIndeterminateLabel()
                            : text(c, id));
                }
            }
        });
        return out.get();
    }

    /** A sort picked in the dialog: does a header go without its size on the way? */
    @Test
    public void headersKeepTheirSizeWhileTheSortChanges() {
        prefs(Sorting.SORT_DATE, true);
        mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
        SystemClock.sleep(3000);
        RecyclerView rv = recycler();
        AtomicInteger draws = new AtomicInteger(), bare = new AtomicInteger();
        List<String> log = new ArrayList<>();
        ViewTreeObserver.OnDrawListener listener = () -> {
            draws.incrementAndGet();
            int without = 0;
            for (int i = 0; i < rv.getChildCount(); i++) {
                TextView title = rv.getChildAt(i).findViewById(R.id.item_header);
                TextView sub = rv.getChildAt(i).findViewById(R.id.item_header_subtitle);
                if (title != null && sub != null && sub.getVisibility() != View.VISIBLE) {
                    without++;
                    log.add(SystemClock.uptimeMillis() + " \"" + title.getText() + "\"");
                }
            }
            if (without > 0) bare.incrementAndGet();
        };
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> rv.getViewTreeObserver().addOnDrawListener(listener));
        for (int button : new int[]{R.id.button_sort_filesize_card, R.id.button_sort_alphabet_card,
                R.id.button_sort_origin_card, R.id.button_sort_filedate_card}) {
            String name = mApp.getResources().getResourceEntryName(button);
            int bareBefore = bare.get();
            log.clear();
            openSort();
            boolean tapped = false;
            for (int i = 0; i < 20 && !tapped; i++) {
                SystemClock.sleep(300);
                tapped = tapById(name);
            }
            SystemClock.sleep(2000);
            Log.i(TAG, "sort → " + name + ": tapped=" + tapped + ", frames with a header without its size: "
                    + (bare.get() - bareBefore) + " " + log);
            if (!tapped) mProblems.add("could not tap " + name);
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> rv.getViewTreeObserver().removeOnDrawListener(listener));
        Log.i(TAG, "sort changes: " + draws.get() + " frames, " + bare.get() + " with a header without its size");
        assertTrue(String.join("\n", mProblems), mProblems.isEmpty());
        assertTrue(bare.get() + " frames drew a header without its size", bare.get() == 0);
    }

    // ------------------------------------------------------------------ checks

    private void check(String at, boolean grid, int sort, int chip) {
        Sorting sorting = new Sorting(mPrefs);
        RecyclerView rv = recycler();
        DownloadItemAdapter adapter = adapter(rv);
        boolean dense = grid && (chip == R.id.chip_image || chip == R.id.chip_gif);
        int found = 0, expected = 0;
        for (DownloadEntity e : ours()) {
            boolean shown = chip == View.NO_ID || sorting.getPredicateDownloads(e, chip);
            if (shown) expected++;
            AtomicInteger pos = new AtomicInteger(-1);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (int i = 0; i < adapter.getItemCount(); i++) {
                    if (adapter.peek(i) instanceof DownloadEntity d && d.getId() == e.getId()) pos.set(i);
                }
                int lead = rv.getAdapter() == adapter ? 0 : ((ConcatAdapter) rv.getAdapter()).getItemCount() - adapter.getItemCount();
                if (pos.get() >= 0) rv.scrollToPosition(pos.get() + lead);
            });
            if (pos.get() < 0) {
                if (shown) mProblems.add(at + ": " + e.getFileName() + " is missing");
                continue;
            }
            if (!shown) {
                mProblems.add(at + ": " + e.getFileName() + " should not be here");
                continue;
            }
            found++;
            SystemClock.sleep(60);
            AtomicReference<String> facts = new AtomicReference<>();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (int i = 0; i < rv.getChildCount(); i++) {
                    View c = rv.getChildAt(i);
                    RecyclerView.ViewHolder h = rv.getChildViewHolder(c);
                    if (h.getBindingAdapter() != adapter || h.getBindingAdapterPosition() < 0) continue;
                    Object item = adapter.peek(h.getBindingAdapterPosition());
                    if (item instanceof DownloadSeparatorEntity sep) checkHeader(at, c, sep, sorting, sort, chip);
                    if (item instanceof DownloadEntity d && d.getId() == e.getId()) {
                        facts.set(text(c, R.id.mime_text) + "|" + text(c, grid ? R.id.mime_duration : R.id.status_text));
                    }
                }
            });
            if (facts.get() == null) {
                mProblems.add(at + ": " + e.getFileName() + " not on screen");
                continue;
            }
            mChecked++;
            if (dense) continue;   // the picture mosaic states nothing
            String size = Utils.getFileSize(e.getFileSize());
            boolean want = e.getFileSize() > 0 && (sort != Sorting.SORT_SIZE || (grid && chip != View.NO_ID));
            String line = facts.get().substring(facts.get().indexOf('|') + 1);
            int times = 0;
            for (String fact : line.split(" · ")) {
                if (fact.trim().equals(size)) times++;
                if (fact.trim().equals("0")) mProblems.add(at + ": " + e.getFileName() + " reads a bare 0: " + facts.get());
            }
            if (e.getFileSize() > 0 && times != (want ? 1 : 0)) {
                mProblems.add(at + ": " + e.getFileName() + " (" + size + ") reads \"" + facts.get() + "\"");
            }
            if (e.getId() % 2 == 0) Log.i(TAG, at + ": " + e.getFileMimeType() + " → " + facts.get());
        }
        if (found != expected) mProblems.add(at + ": " + found + " of " + expected + " rows");
    }

    /** The header's text is the count and size of the rows of its category. */
    private void checkHeader(String at, View view, DownloadSeparatorEntity sep, Sorting sorting, int sort, int chip) {
        DownloadSortOrganizer organizer = new DownloadSortOrganizer(sort);
        int count = 0;
        long bytes = 0;
        for (DownloadEntity e : mAll) {
            if (e.isFileSafe() || (chip != View.NO_ID && !sorting.getPredicateDownloads(e, chip))) continue;
            if (organizer.getCategory(e) != sep.getCategory()) continue;
            count++;
            bytes += e.getFileSize();
        }
        String want = mApp.getResources().getQuantityString(R.plurals.downloads_group_files, count, count)
                + (bytes > 0 && sep.getCategory() != DownloadSortOrganizer.ACTIVE_CATEGORY ? " · " + Utils.getFileSize(bytes) : "");
        String got = text(view, R.id.item_header_subtitle);
        mHeaders++;
        if (!want.equals(got)) mProblems.add(at + ": header " + text(view, R.id.item_header) + " reads \"" + got + "\", want \"" + want + "\"");
    }

    // ------------------------------------------------------------------ helpers

    private List<DownloadEntity> mAll = new ArrayList<>();

    private List<DownloadEntity> ours() {
        mAll = mRepo.getAllRawList();
        List<DownloadEntity> out = new ArrayList<>();
        for (DownloadEntity e : mAll) {
            if (e.getFileUrl() != null && e.getFileUrl().startsWith(URL_BASE)) out.add(e);
        }
        return out;
    }

    private static String text(View root, int id) {
        TextView v = root.findViewById(id);
        return v == null || v.getVisibility() != View.VISIBLE ? "" : v.getText().toString();
    }

    private void click(int id) {
        mScenario.onActivity(a -> {
            View v = a.findViewById(id);
            if (v == null) mProblems.add("no view " + mApp.getResources().getResourceEntryName(id));
            else v.performClick();
        });
    }

    /** The ⋮ menu's "Sort", through the toolbar that holds it. */
    private void openSort() {
        mScenario.onActivity(a -> {
            java.util.ArrayDeque<View> views = new java.util.ArrayDeque<>();
            views.add(a.getWindow().getDecorView());
            while (!views.isEmpty()) {
                View v = views.poll();
                if (v instanceof androidx.appcompat.widget.Toolbar t && t.getMenu().findItem(R.id.action_sort) != null) {
                    t.getMenu().performIdentifierAction(R.id.action_sort, 0);
                    return;
                }
                if (v instanceof android.view.ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) views.add(g.getChildAt(i));
            }
            mProblems.add("no toolbar with Sort");
        });
    }

    private boolean tapById(String entry) {
        AccessibilityNodeInfo root = InstrumentationRegistry.getInstrumentation().getUiAutomation().getRootInActiveWindow();
        if (root == null) return false;
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(mApp.getPackageName() + ":id/" + entry)) {
            if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return false;
    }

    private RecyclerView recycler() {
        AtomicReference<RecyclerView> rv = new AtomicReference<>();
        mScenario.onActivity(a -> rv.set(((LCEERecyclerView) a.findViewById(R.id.list_recycler_lcee)).getRecyclerView()));
        return rv.get();
    }

    private static DownloadItemAdapter adapter(RecyclerView rv) {
        if (rv.getAdapter() instanceof DownloadItemAdapter d) return d;
        for (RecyclerView.Adapter<?> part : ((ConcatAdapter) rv.getAdapter()).getAdapters()) {
            if (part instanceof DownloadItemAdapter d) return d;
        }
        throw new IllegalStateException("no DownloadItemAdapter");
    }
}
