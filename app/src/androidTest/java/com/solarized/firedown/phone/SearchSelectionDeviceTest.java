package com.solarized.firedown.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import dagger.hilt.android.EntryPointAccessors;

/**
 * Selecting among a search's results in Downloads: the field gives way to the
 * selection and comes back with its text, and "Select all", then Delete, take
 * every result (more than are loaded) and nothing else. Seeds 130 files that
 * match and 20 that don't, in the user's own library, which must not change.
 * Needs the screen on and unlocked. Logcat tag {@code SearchSelection}.
 */
@RunWith(AndroidJUnit4.class)
public class SearchSelectionDeviceTest {

    private static final String TAG = "SearchSelection";
    private static final String URL_BASE = "https://searchsel.test/";
    private static final String QUERY = "zqresult";
    private static final int MATCHES = 130, OTHERS = 20;

    private Context mApp;
    private DownloadDataRepository mRepo;
    private ActivityScenario<DownloadsActivity> mScenario;
    private File mDir;

    @Before
    public void seed() throws Exception {
        mApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        mRepo = EntryPointAccessors.fromApplication(mApp, RepositoryEntryPoint.class).getDownloadDataRepository();
        assertNotNull(mRepo);
        StoragePaths.ensureDownloadPath(mApp);
        mDir = new File(StoragePaths.getDownloadPath(mApp), "searchsel");
        assertTrue(mDir.isDirectory() || mDir.mkdirs());
        long now = System.currentTimeMillis();
        for (int i = 0; i < MATCHES + OTHERS; i++) {
            boolean match = i < MATCHES;
            String name = (match ? "zqresult " : "zqother ") + i + ".pdf";
            File f = new File(mDir, name);
            try (FileOutputStream out = new FileOutputStream(f)) { out.write(new byte[]{1}); }
            DownloadEntity e = new DownloadEntity();
            e.setId(1_810_000_000 + i);
            e.setFileName(name);
            e.setFilePath(f.getAbsolutePath());
            e.setFileUrl(URL_BASE + (match ? "m/" : "o/") + i);
            e.setFileOriginUrl(URL_BASE + "page/" + i);
            e.setFileMimeType("application/pdf");
            e.setFileStatus(Download.FINISHED);
            e.setFileProgress(100);
            e.setFileSize(1000 + i);
            // The others first: the rows loaded before a search are not results.
            e.setFileDate(match ? now - (i + OTHERS) * 1000L : now - (i - MATCHES) * 1000L);
            mRepo.addSync(e);
        }
        waitFor("seeded", () -> ours("").size() == MATCHES + OTHERS);
    }

    @After
    public void cleanUp() {
        if (mScenario != null) mScenario.close();
        List<DownloadEntity> left = ours("");
        if (!left.isEmpty()) mRepo.deleteDownloads(left, needGrant -> { });
        long until = SystemClock.uptimeMillis() + 60_000;
        while (SystemClock.uptimeMillis() < until && !ours("").isEmpty()) SystemClock.sleep(200);
        File[] files = mDir.listFiles();
        if (files != null) for (File f : files) f.delete();
        mDir.delete();
        Log.i(TAG, "cleanup: rows left " + ours("").size());
    }

    @Test
    public void selectAmongResults_backReturnsToTheSearch() {
        open();
        search(QUERY);
        longPressFirst();
        assertEquals("one selected", 1, adapter().getSelectedSize());
        assertEquals("the field gives way", View.GONE, searchBar().getVisibility());
        assertEquals(mApp.getString(R.string.action_mode_selected, 1), title());
        assertTrue("the list is still the results", onlyResultsLoaded());
        assertTrue("the actions show", menuShows(R.id.action_delete));

        menu(R.id.action_select_all);
        waitFor("every result selected", () -> adapter().getSelectedSize() == MATCHES);
        assertTrue("and nothing else", selectedAreResults());
        Log.i(TAG, "select all: " + adapter().getSelectedSize() + " of " + MATCHES);

        menu(R.id.action_deselect_all);
        assertEquals(0, adapter().getSelectedSize());

        back();
        assertEquals("back in the search", View.VISIBLE, searchBar().getVisibility());
        assertEquals("with its text", QUERY, field().getText().toString());
        assertEquals("", title());
        assertFalse("no actions left", menuShows(R.id.action_delete));
        assertTrue(onlyResultsLoaded());
        back();
        assertEquals("the second Back closes the search", View.GONE, searchBar().getVisibility());
        assertEquals("", field().getText().toString());
        waitFor("the whole list again", () -> !onlyResultsLoaded());
    }

    /** The results have not arrived when "Select all" is tapped: the rows
     *  loaded are the whole library's. */
    @Test
    public void selectAllRightAfterTyping_takesNoOtherFile() {
        open();
        menu(R.id.action_search);
        mScenario.onActivity(a -> {
            field().setText(QUERY);
            RecyclerView rv = recycler();
            for (int i = 0; i < rv.getChildCount(); i++) {
                RecyclerView.ViewHolder h = rv.getChildViewHolder(rv.getChildAt(i));
                if (h.getBindingAdapter() == adapter() && adapter().peek(h.getBindingAdapterPosition()) instanceof DownloadEntity) {
                    rv.getChildAt(i).findViewById(R.id.item).performLongClick();
                    break;
                }
            }
            toolbar().getMenu().performIdentifierAction(R.id.action_select_all, 0);
        });
        waitFor("every result selected", () -> adapter().getSelectedSize() == MATCHES);
        assertTrue("and nothing else", selectedAreResults());
    }

    /** A file pressed just before the results replace the list it was in: not
     *  a result, so it does not stay selected out of sight. */
    @Test
    public void aFileThatIsNoResult_doesNotStaySelected() {
        open();
        menu(R.id.action_search);
        AtomicReference<Integer> pressed = new AtomicReference<>();
        mScenario.onActivity(a -> {
            field().setText(QUERY);
            pressed.set(pressFirst(false));
        });
        assertNotNull("a file that is no result was on screen", pressed.get());
        waitFor("it is unselected", () -> !adapter().isSelected(pressed.get()));
        waitFor("the search is back", () -> searchBar().getVisibility() == View.VISIBLE);
        waitFor("the results", this::onlyResultsLoaded);
        assertEquals(0, adapter().getSelectedSize());
        longPressFirst();
        SystemClock.sleep(1000);
        assertEquals("a result stays selected", 1, adapter().getSelectedSize());
        assertTrue(selectedAreResults());
    }

    /** However one got in, the next tick drops what is no result. */
    @Test
    public void everyTickDropsWhatIsNoResult() {
        open();
        search(QUERY);
        longPressFirst();
        List<DownloadEntity> two = new ArrayList<>(ours("o/").subList(0, 1));
        onMain(() -> two.addAll(adapter().getSelectedEntities()));
        onMain(() -> adapter().selectOnly(two));
        assertFalse(selectedAreResults());
        onMain(() -> {
            RecyclerView rv = recycler();
            for (int i = 0; i < rv.getChildCount(); i++) {
                RecyclerView.ViewHolder h = rv.getChildViewHolder(rv.getChildAt(i));
                if (h.getBindingAdapter() == adapter() && adapter().peek(h.getBindingAdapterPosition()) instanceof DownloadEntity e
                        && !adapter().isSelected(e.getId())) {
                    rv.getChildAt(i).findViewById(R.id.item).performClick();
                    return;
                }
            }
        });
        waitFor("the file that is no result is dropped", this::selectedAreResults);
        assertEquals("the two results stay", 2, adapter().getSelectedSize());
        assertEquals(mApp.getString(R.string.action_mode_selected, 2), title());
    }

    /** The backup card and the Safe Folder row are no answer to a search. */
    @Test
    public void aSearchShowsOnlyFiles() {
        open();
        menu(R.id.action_search);
        SystemClock.sleep(500);
        AtomicReference<String> extra = new AtomicReference<>();
        onMain(() -> {
            for (RecyclerView.Adapter<?> part : ((ConcatAdapter) recycler().getAdapter()).getAdapters()) {
                if (!(part instanceof DownloadItemAdapter) && part.getItemCount() > 0) extra.set(part.getClass().getSimpleName());
            }
        });
        assertEquals("shown above the results", null, extra.get());
    }

    /** Long-presses the first file on screen that is (not) a result. */
    private Integer pressFirst(boolean result) {
        RecyclerView rv = recycler();
        for (int i = 0; i < rv.getChildCount(); i++) {
            RecyclerView.ViewHolder h = rv.getChildViewHolder(rv.getChildAt(i));
            if (h.getBindingAdapter() == adapter() && adapter().peek(h.getBindingAdapterPosition()) instanceof DownloadEntity e
                    && isMatch(e) == result) {
                rv.getChildAt(i).findViewById(R.id.item).performLongClick();
                return e.getId();
            }
        }
        return null;
    }

    @Test
    public void deleteAllResults_leavesEveryOtherFile() {
        Set<Integer> others = new HashSet<>();
        for (DownloadEntity e : mRepo.getAllRawList()) if (!isMatch(e)) others.add(e.getId());
        open();
        search(QUERY);
        longPressFirst();
        menu(R.id.action_select_all);
        waitFor("every result selected", () -> adapter().getSelectedSize() == MATCHES);
        assertTrue("only results may be deleted", selectedAreResults());
        menu(R.id.action_delete);
        SystemClock.sleep(1200);
        AtomicReference<String> label = new AtomicReference<>();
        mScenario.onActivity(a -> label.set(a.getString(R.string.delete)));
        waitFor("the confirmation's button (" + label.get() + ")", () -> tapText(label.get()));
        waitFor("the results deleted", () -> ours("m/").isEmpty());
        Set<Integer> after = new HashSet<>();
        for (DownloadEntity e : mRepo.getAllRawList()) after.add(e.getId());
        assertEquals("every other file is still there", others, after);
        waitFor("back in the search", () -> searchBar().getVisibility() == View.VISIBLE);
        assertEquals(QUERY, field().getText().toString());
        Log.i(TAG, "deleted " + MATCHES + ", kept " + after.size());
    }

    // ------------------------------------------------------------------ helpers

    private static boolean isMatch(DownloadEntity e) {
        return e.getFileUrl() != null && e.getFileUrl().startsWith(URL_BASE + "m/");
    }

    private List<DownloadEntity> ours(String kind) {
        List<DownloadEntity> out = new ArrayList<>();
        for (DownloadEntity e : mRepo.getAllRawList()) {
            if (e.getFileUrl() != null && e.getFileUrl().startsWith(URL_BASE + kind)) out.add(e);
        }
        return out;
    }

    private void open() {
        mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
        SystemClock.sleep(3000);
    }

    private void search(String query) {
        menu(R.id.action_search);
        assertFalse("the list before is not the results", onlyResultsLoaded());
        onMain(() -> field().setText(query));
        waitFor("the results", this::onlyResultsLoaded);
    }

    private void longPressFirst() {
        SystemClock.sleep(500);
        onMain(() -> {
            RecyclerView rv = recycler();
            for (int i = 0; i < rv.getChildCount(); i++) {
                RecyclerView.ViewHolder h = rv.getChildViewHolder(rv.getChildAt(i));
                if (h.getBindingAdapter() == adapter() && adapter().peek(h.getBindingAdapterPosition()) instanceof DownloadEntity) {
                    rv.getChildAt(i).findViewById(R.id.item).performLongClick();
                    return;
                }
            }
        });
        SystemClock.sleep(500);
    }

    private boolean onlyResultsLoaded() {
        AtomicReference<Boolean> out = new AtomicReference<>();
        onMain(() -> {
            int results = 0;
            boolean other = false;
            for (int i = 0; i < adapter().getItemCount(); i++) {
                if (adapter().peek(i) instanceof DownloadEntity e) {
                    if (isMatch(e)) results++; else other = true;
                }
            }
            out.set(results > 0 && !other);
        });
        return out.get();
    }

    private boolean selectedAreResults() {
        AtomicReference<Boolean> out = new AtomicReference<>(true);
        onMain(() -> {
            for (DownloadEntity e : adapter().getSelectedEntities()) if (!isMatch(e)) out.set(false);
        });
        return out.get();
    }

    private void menu(int id) {
        onMain(() -> toolbar().getMenu().performIdentifierAction(id, 0));
        SystemClock.sleep(400);
    }

    private boolean menuShows(int id) {
        AtomicReference<Boolean> out = new AtomicReference<>(false);
        onMain(() -> out.set(toolbar().getMenu().findItem(id) != null && toolbar().getMenu().findItem(id).isVisible()));
        return out.get();
    }

    private void back() {
        mScenario.onActivity(a -> a.getOnBackPressedDispatcher().onBackPressed());
        SystemClock.sleep(600);
    }

    private String title() {
        AtomicReference<String> out = new AtomicReference<>();
        onMain(() -> out.set(String.valueOf(toolbar().getTitle())));
        return out.get();
    }

    private View mRoot;

    private View root() {
        if (mRoot == null) mScenario.onActivity(a -> mRoot = a.getWindow().getDecorView());
        return mRoot;
    }

    private View searchBar() { return root().findViewById(R.id.search_bar); }
    private EditText field() { return root().findViewById(R.id.search_edit); }
    private Toolbar toolbar() { return root().findViewById(R.id.toolbar); }
    private RecyclerView recycler() { return ((LCEERecyclerView) root().findViewById(R.id.list_recycler_lcee)).getRecyclerView(); }

    private DownloadItemAdapter adapter() {
        RecyclerView.Adapter<?> a = recycler().getAdapter();
        if (a instanceof DownloadItemAdapter d) return d;
        for (RecyclerView.Adapter<?> part : ((ConcatAdapter) a).getAdapters()) if (part instanceof DownloadItemAdapter d) return d;
        throw new IllegalStateException("no DownloadItemAdapter");
    }

    /** The LAST clickable view with this text: the dialog's button. */
    private boolean tapText(String text) {
        AccessibilityNodeInfo root = InstrumentationRegistry.getInstrumentation().getUiAutomation().getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo last = null;
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(text)) {
            if (n.isClickable() && n.getText() != null && text.equalsIgnoreCase(n.getText().toString())) last = n;
        }
        return last != null && last.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static void onMain(Runnable r) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) r.run();
        else InstrumentationRegistry.getInstrumentation().runOnMainSync(r);
    }

    private interface Condition { boolean holds(); }

    private static void waitFor(String what, Condition condition) {
        long until = SystemClock.uptimeMillis() + 20_000;
        while (SystemClock.uptimeMillis() < until) {
            if (condition.holds()) return;
            SystemClock.sleep(150);
        }
        assertTrue(what, condition.holds());
    }
}
