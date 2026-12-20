package com.solarized.firedown.phone;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import androidx.media3.common.Player;
import androidx.media3.ui.PlayerView;
import androidx.recyclerview.widget.ConcatAdapter;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.bumptech.glide.Glide;
import com.solarized.firedown.GlideHelper;
import com.solarized.firedown.IntentActions;
import com.solarized.firedown.R;
import com.solarized.firedown.StoragePaths;
import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.RestoredFileAccess;
import com.solarized.firedown.data.di.RepositoryEntryPoint;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.manager.ItemLists;
import com.solarized.firedown.manager.tasks.TaskManager;
import com.solarized.firedown.ui.LCEERecyclerView;
import com.solarized.firedown.ui.adapters.DownloadItemAdapter;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dagger.hilt.android.EntryPointAccessors;

/**
 * Every action on a RESTORED download: a file in {@code Download/Firedown}
 * that this install does not own (after a reinstall-with-restore), so it can
 * not be opened by path and is reached only through the persisted restore
 * grant ({@link RestoredFileAccess}).
 *
 * <p>The situation is rebuilt with the test's OWN files: the adb shell copies
 * them into {@code Download/Firedown}, so the app does not own them — exactly
 * like a previous install's files — and rows point at them. Then: access,
 * metadata, thumbnail, Regenerate, rename, compress, playback, delete. The
 * phone's real restored downloads are only READ (access, metadata,
 * thumbnail). Moving to the vault needs the vault unlock and is not covered.
 * Logcat tag {@code RestoredTest}; each check logs PASS / FAIL.
 */
@RunWith(AndroidJUnit4.class)
public class RestoredFilesDeviceTest {

    private static final String TAG = "RestoredTest";
    private static final String CORPUS = "/data/local/tmp/thumbcorpus";
    private static final String URL_BASE = "https://restoredtest.test/";

    private Context mApp;
    private DownloadDataRepository mRepo;
    private ActivityScenario<DownloadsActivity> mScenario;
    private File mDir;
    private final List<DownloadEntity> mRows = new ArrayList<>();
    private final List<String> mFailures = new ArrayList<>();
    private final List<String> mExtraPaths = new ArrayList<>();

    @Before
    public void setUp() {
        mApp = InstrumentationRegistry.getInstrumentation().getTargetContext().getApplicationContext();
        mRepo = EntryPointAccessors.fromApplication(mApp, RepositoryEntryPoint.class).getDownloadDataRepository();
        assertNotNull(mRepo);
    }

    @After
    public void tearDown() throws Exception {
        if (mScenario != null) mScenario.close();
        List<DownloadEntity> ours = new ArrayList<>();
        for (DownloadEntity e : mRepo.getAllRawList()) {
            if (e.getFileUrl() != null && e.getFileUrl().startsWith(URL_BASE)) ours.add(e);
            else if (e.getFilePath() != null && mExtraPaths.contains(e.getFilePath())) ours.add(e);
        }
        if (!ours.isEmpty()) {
            mRepo.deleteDownloads(ours, g -> { });
            SystemClock.sleep(2000);
        }
        // Whatever the app could not delete, the shell can.
        for (String line : shell("ls " + mDir.getAbsolutePath()).split("\n")) {
            if (line.trim().startsWith("rtest_")) shell("rm -f " + mDir.getAbsolutePath() + "/" + line.trim());
        }
        for (String p : mExtraPaths) shell("rm -f " + p);
    }

    @Test
    public void restoredFiles() throws Exception {
        StoragePaths.ensureDownloadPath(mApp);
        mDir = new File(StoragePaths.getDownloadPath(mApp));

        List<UriPermission> grants = mApp.getContentResolver().getPersistedUriPermissions();
        for (UriPermission g : grants) Log.i(TAG, "persisted grant: " + g.getUri() + " read=" + g.isReadPermission() + " write=" + g.isWritePermission());
        if (grants.isEmpty()) Log.w(TAG, "NO persisted restore grant: restored files are expected to fail");

        realRestoredRowsReadOnly();

        // ── The test's own foreign files ─────────────────────────────────
        String[] names = {"rtest_a.mp4", "rtest_b.mp4", "rtest_c.mp4", "rtest_d.mp3"};
        String[] sources = {"h264_faststart.mp4", "av1.mp4", "hevc.mp4", "audio_cover.mp3"};
        long now = System.currentTimeMillis();
        for (int i = 0; i < names.length; i++) {
            File f = new File(mDir, names[i]);
            shell("cp " + CORPUS + "/" + sources[i] + " " + f.getAbsolutePath());
            DownloadEntity e = new DownloadEntity();
            e.setId(1_800_000_000 + i);
            e.setFileName(names[i]);
            e.setFilePath(f.getAbsolutePath());
            e.setFileUrl(URL_BASE + names[i]);
            e.setFileOriginUrl(URL_BASE);
            e.setFileMimeType(names[i].endsWith(".mp3") ? "audio/mpeg" : "video/mp4");
            e.setFileType(0);
            e.setFileStatus(Download.FINISHED);
            e.setFileProgress(100);
            e.setFileSize(Long.parseLong(shell("stat -c %s " + f.getAbsolutePath()).trim()));
            e.setFileDate(now + i);   // newest: the top of the list
            e.setFileDuration(names[i].endsWith(".mp3") ? 0 : 20_000_000L);
            mRepo.addSync(e);
            mRows.add(e);
        }
        File probe = new File(mRows.get(0).getFilePath());
        Log.i(TAG, "foreign file: exists=" + probe.exists() + " canRead=" + probe.canRead()
                + " (canRead must be false for this to model a restored file)");
        if (probe.canRead()) {
            Log.w(TAG, "the app CAN read shell-owned files here: the checks below take the direct path");
        }

        for (DownloadEntity e : mRows) {
            check("access " + e.getFileName(), () -> access(e));
            // MediaMetadataRetriever through the grant is what the GIF maker
            // and Save frame use — video only; the audio row is a control.
            if (e.getFileMimeType().startsWith("video/")) check("metadata " + e.getFileName(), () -> metadata(e));
        }
        audioControl(mRows.get(3));
        Glide.get(mApp).clearDiskCache();
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> Glide.get(mApp).clearMemory());
        for (DownloadEntity e : mRows.subList(0, 3)) check("thumbnail " + e.getFileName(), () -> thumbnail(e));
        check("regenerate rtest_a", () -> regenerate(mRows.get(0)));
        check("rename rtest_b", () -> rename(mRows.get(1)));

        mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
        SystemClock.sleep(3000);
        check("play rtest_c", () -> play(mRows.get(2)));
        mScenario.close();
        mScenario = ActivityScenario.launch(new Intent(mApp, DownloadsActivity.class));
        SystemClock.sleep(2000);
        check("compress rtest_a + rtest_d", () -> compress(List.of(fresh(mRows.get(0)), fresh(mRows.get(3)))));
        check("delete all four", this::deleteAll);

        Log.i(TAG, "failures: " + mFailures);
        assertTrue("restored-file failures:\n" + String.join("\n", mFailures), mFailures.isEmpty());
    }

    // ------------------------------------------------------------------ real rows

    /** The phone's own restored downloads, read only. */
    private void realRestoredRowsReadOnly() {
        int restored = 0, opened = 0, withMeta = 0, withThumb = 0, judged = 0;
        for (DownloadEntity e : mRepo.getAllRawList()) {
            if (e.isFileSafe() || e.getFileStatus() != Download.FINISHED || e.getFilePath() == null) continue;
            File f = new File(e.getFilePath());
            if (f.canRead() || !RestoredFileAccess.isSharedStoragePath(e.getFilePath())) continue;
            restored++;
            if (judged >= 12) continue;
            judged++;
            try (ParcelFileDescriptor pfd = RestoredFileAccess.openReadOnly(mApp, e.getFilePath())) {
                if (pfd != null && pfd.getStatSize() > 0) opened++;
            } catch (Exception ignored) { }
            String mime = e.getFileMimeType() == null ? "" : e.getFileMimeType();
            if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                try { if (metadataDuration(e) > 0) withMeta++; } catch (Exception ignored) { }
            } else withMeta++;
            if (GlideHelper.downloadThumbSync(mApp, e, 256) != null) withThumb++;
        }
        Log.i(TAG, "phone's restored rows: " + restored + " (judged " + judged + "): opened " + opened
                + ", metadata " + withMeta + ", thumbnail " + withThumb);
        if (opened < judged) mFailures.add("real restored rows: " + (judged - opened) + " of " + judged + " could not be opened");
        if (withMeta < judged) mFailures.add("real restored rows: " + (judged - withMeta) + " of " + judged + " gave no duration");
        if (withThumb < judged) Log.w(TAG, "real restored rows: " + (judged - withThumb) + " of " + judged + " gave no thumbnail bitmap (audio without art or a GIF counts here)");
    }

    // ------------------------------------------------------------------ checks

    private String access(DownloadEntity e) throws Exception {
        Uri uri = RestoredFileAccess.openableUri(mApp, e.getFilePath());
        if (uri == null) throw new AssertionError("no openable uri");
        long len = RestoredFileAccess.length(mApp, e.getFilePath());
        try (ParcelFileDescriptor pfd = RestoredFileAccess.openReadOnly(mApp, e.getFilePath())) {
            if (pfd == null) throw new AssertionError("openReadOnly null (" + uri.getScheme() + ")");
            if (pfd.getStatSize() != e.getFileSize()) throw new AssertionError("size " + pfd.getStatSize() + " != " + e.getFileSize());
        }
        try (InputStream in = mApp.getContentResolver().openInputStream(uri)) {
            if (in == null || in.read() < 0) throw new AssertionError("uri not readable in-process");
        }
        return uri.getScheme() + ", length " + len;
    }

    private long metadataDuration(DownloadEntity e) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            RestoredFileAccess.setDataSource(mApp, r, e.getFilePath());
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : Long.parseLong(d);
        } finally {
            r.release();
        }
    }

    private String metadata(DownloadEntity e) throws Exception {
        long d = metadataDuration(e);
        if (d <= 0) throw new AssertionError("no duration");
        return d + " ms";
    }

    /** Is an MP3's MMR failure the grant's or the file's? The same file,
     *  owned (a copy in the cache), by path and by descriptor. Logged only. */
    private void audioControl(DownloadEntity e) {
        File copy = new File(mApp.getCacheDir(), "rtest_control.mp3");
        try {
            try (InputStream in = mApp.getContentResolver().openInputStream(
                    RestoredFileAccess.openableUri(mApp, e.getFilePath()));
                 java.io.OutputStream out = new java.io.FileOutputStream(copy)) {
                in.transferTo(out);
            }
            String byPath, byFd, byGrant;
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try { r.setDataSource(copy.getAbsolutePath()); byPath = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION); }
            catch (Exception ex) { byPath = "FAILED " + ex.getMessage(); } finally { r.release(); }
            r = new MediaMetadataRetriever();
            try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)) {
                r.setDataSource(pfd.getFileDescriptor()); byFd = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            } catch (Exception ex) { byFd = "FAILED " + ex.getMessage(); } finally { r.release(); }
            try { byGrant = metadataDuration(e) + ""; } catch (Exception ex) { byGrant = "FAILED " + ex.getMessage(); }
            Log.i(TAG, "audio control (MMR duration): owned copy by path " + byPath + ", owned copy by fd " + byFd
                    + ", foreign file through the grant " + byGrant);
        } catch (Exception ex) {
            Log.w(TAG, "audio control: " + ex);
        } finally {
            copy.delete();
        }
    }

    private String thumbnail(DownloadEntity e) {
        Bitmap b = GlideHelper.downloadThumbSync(mApp, e, 256);
        if (b == null) throw new AssertionError("no bitmap");
        return b.getWidth() + "x" + b.getHeight();
    }

    private String regenerate(DownloadEntity e) {
        long before = mRepo.findByIdSync(e.getId()).getThumbnailDuration();
        mRepo.updateDownloadThumb(mRepo.findByIdSync(e.getId()));
        long until = SystemClock.uptimeMillis() + 15_000;
        DownloadEntity now = null;
        while (SystemClock.uptimeMillis() < until) {
            now = mRepo.findByIdSync(e.getId());
            if (now != null && now.getThumbnailDuration() != before) break;
            SystemClock.sleep(200);
        }
        if (now == null || now.getThumbnailDuration() == before) throw new AssertionError("position did not change");
        Bitmap b = GlideHelper.downloadThumbSync(mApp, now, 256);
        if (b == null) throw new AssertionError("no bitmap at the new position " + now.getThumbnailDuration());
        if (now.isFileThumbnailUnavailable()) throw new AssertionError("marked unavailable");
        return before + " → " + now.getThumbnailDuration() + " µs";
    }

    /** As RenameFileDialog does: by path, else through the grant; then the row. */
    private String rename(DownloadEntity e) throws Exception {
        File file = new File(e.getFilePath());
        File dest = new File(file.getParentFile(), "rtest_b_renamed.mp4");
        String newPath;
        boolean direct = file.renameTo(dest);
        if (direct) newPath = dest.getAbsolutePath();
        else newPath = RestoredFileAccess.renameViaGrant(mApp, e.getFilePath(), dest.getName());
        if (newPath == null) throw new AssertionError("rename failed (direct " + direct + ")");
        mExtraPaths.add(newPath);
        if (exists(e.getFilePath())) throw new AssertionError("old file still there");
        if (!exists(newPath)) throw new AssertionError("new file missing: " + newPath);
        DownloadEntity row = fresh(e);
        row.setFilePath(newPath);
        row.setFileName(new File(newPath).getName());
        mRepo.addSync(row);
        mRows.set(1, row);
        try (ParcelFileDescriptor pfd = RestoredFileAccess.openReadOnly(mApp, newPath)) {
            if (pfd == null) throw new AssertionError("renamed file not readable");
        }
        return (direct ? "direct" : "through the grant") + " → " + new File(newPath).getName();
    }

    /** Taps the row; the viewer must reach READY with no error. Pauses at once. */
    private String play(DownloadEntity e) {
        RecyclerView rv = recycler();
        AtomicReference<View> row = new AtomicReference<>();
        for (int attempt = 0; attempt < 20 && row.get() == null; attempt++) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                for (int i = 0; i < rv.getChildCount(); i++) {
                    View c = rv.getChildAt(i);
                    RecyclerView.ViewHolder h = rv.getChildViewHolder(c);
                    if (h.getBindingAdapter() instanceof DownloadItemAdapter a) {
                        int pos = h.getBindingAdapterPosition();
                        if (pos != RecyclerView.NO_POSITION && a.peek(pos) instanceof DownloadEntity d && d.getId() == e.getId()) {
                            View card = c.findViewById(R.id.item);
                            row.set(card != null ? card : c);
                        }
                    }
                }
            });
            if (row.get() == null) SystemClock.sleep(300);
        }
        if (row.get() == null) throw new AssertionError("row not on screen");
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> row.get().performClick());
        long until = SystemClock.uptimeMillis() + 15_000;
        AtomicReference<String> state = new AtomicReference<>("no player view");
        AtomicReference<Boolean> ready = new AtomicReference<>(false);
        while (SystemClock.uptimeMillis() < until && !ready.get()) {
            SystemClock.sleep(250);
            // A video opens PlayerActivity, not a screen of DownloadsActivity.
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                PlayerView pv = null;
                for (android.app.Activity a : androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
                        .getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)) {
                    pv = findPlayerView(a.getWindow().getDecorView());
                    if (pv != null) break;
                }
                if (pv == null || pv.getPlayer() == null) return;
                Player p = pv.getPlayer();
                if (p.getPlayerError() != null) {
                    state.set("error: " + p.getPlayerError().getErrorCodeName());
                    ready.set(true);
                } else if (p.getPlaybackState() == Player.STATE_READY) {
                    p.pause();
                    state.set("READY, duration " + p.getDuration() + " ms");
                    ready.set(true);
                } else {
                    state.set("state " + p.getPlaybackState());
                }
            });
        }
        if (!state.get().startsWith("READY")) throw new AssertionError(state.get());
        return state.get();
    }

    /** The compress task, started as the list's action does; the zip holds both files whole. */
    private String compress(List<DownloadEntity> rows) throws Exception {
        long t0 = System.currentTimeMillis();
        List<Integer> before = new ArrayList<>();
        for (DownloadEntity e : mRepo.getAllRawList()) before.add(e.getId());
        Intent intent = new Intent(mApp, TaskManager.class);
        ItemLists.put(intent, new ArrayList<>(rows));
        intent.setAction(IntentActions.DOWNLOAD_START_COMPRESS);
        mScenario.onActivity(a -> a.startService(intent));
        long until = SystemClock.uptimeMillis() + 90_000;
        DownloadEntity zip = null;
        while (SystemClock.uptimeMillis() < until && zip == null) {
            SystemClock.sleep(500);
            for (DownloadEntity e : mRepo.getAllRawList()) {
                if (!before.contains(e.getId()) && e.getFileStatus() == Download.FINISHED
                        && e.getFilePath() != null && e.getFilePath().endsWith(".zip")) zip = e;
            }
        }
        if (zip == null) throw new AssertionError("no finished zip within 90 s");
        mExtraPaths.add(zip.getFilePath());
        int entries = 0;
        long bytes = 0;
        try (ZipFile z = new ZipFile(new File(zip.getFilePath()))) {
            for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry ze = en.nextElement();
                entries++;
                bytes += ze.getSize();
            }
        }
        long expected = 0;
        for (DownloadEntity e : rows) expected += e.getFileSize();
        if (entries != rows.size()) throw new AssertionError(entries + " entries, expected " + rows.size());
        if (bytes != expected) throw new AssertionError(bytes + " bytes inside, expected " + expected);
        return entries + " entries, " + bytes + " bytes, in " + (System.currentTimeMillis() - t0) + " ms";
    }

    private String deleteAll() throws Exception {
        List<DownloadEntity> rows = new ArrayList<>();
        for (DownloadEntity e : mRows) rows.add(fresh(e));
        AtomicReference<List<DownloadEntity>> needGrant = new AtomicReference<>();
        mRepo.deleteDownloads(rows, g -> needGrant.set(g));
        long until = SystemClock.uptimeMillis() + 15_000;
        while (SystemClock.uptimeMillis() < until && needGrant.get() == null) SystemClock.sleep(100);
        if (needGrant.get() == null) throw new AssertionError("delete never completed");
        if (!needGrant.get().isEmpty()) throw new AssertionError(needGrant.get().size() + " rows need a delete grant");
        StringBuilder left = new StringBuilder();
        for (DownloadEntity e : rows) {
            if (mRepo.findByIdSync(e.getId()) != null) left.append(" row:").append(e.getFileName());
            if (exists(e.getFilePath())) left.append(" file:").append(e.getFileName());
        }
        if (left.length() > 0) throw new AssertionError("left behind:" + left);
        return rows.size() + " rows and files removed";
    }

    // ------------------------------------------------------------------ helpers

    private void check(String name, Callable<String> body) {
        try {
            String detail = body.call();
            Log.i(TAG, "PASS " + name + ": " + detail);
        } catch (Throwable t) {
            Log.w(TAG, "FAIL " + name + ": " + t);
            mFailures.add(name + ": " + t.getMessage());
        }
    }

    private DownloadEntity fresh(DownloadEntity e) {
        DownloadEntity now = mRepo.findByIdSync(e.getId());
        return now != null ? now : e;
    }

    private RecyclerView recycler() {
        AtomicReference<RecyclerView> rv = new AtomicReference<>();
        mScenario.onActivity(a -> {
            LCEERecyclerView l = a.findViewById(R.id.list_recycler_lcee);
            rv.set(l.getRecyclerView());
        });
        return rv.get();
    }

    private static PlayerView findPlayerView(View v) {
        if (v instanceof PlayerView pv) return pv;
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                PlayerView found = findPlayerView(g.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Runs a command as the shell user. No shell parsing: arguments are
     *  split on spaces (no quotes, redirects or globs) — the paths used
     *  here have no spaces. stdout only. */
    private static String shell(String cmd) throws Exception {
        UiAutomation ui = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try (ParcelFileDescriptor pfd = ui.executeShellCommand(cmd);
             InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
            return new String(in.readAllBytes());
        }
    }

    /** Whether the file exists, seen by the shell (not by the app). */
    private static boolean exists(String path) throws Exception {
        return shell("ls " + path).contains(new File(path).getName());
    }
}
