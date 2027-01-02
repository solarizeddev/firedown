package com.solarized.firedown.data.repository;

import android.text.TextUtils;

import androidx.lifecycle.LiveData;
import androidx.paging.PagingSource;

import com.solarized.firedown.data.DataCallback;
import com.solarized.firedown.data.dao.WebBookmarkDao;
import com.solarized.firedown.data.di.Qualifiers;
import com.solarized.firedown.data.entity.WebBookmarkEntity;
import com.solarized.firedown.geckoview.GeckoState;
import com.solarized.firedown.sync.SyncEngine;
import com.solarized.firedown.sync.model.SyncItem;
import com.solarized.firedown.utils.BookmarkHtml;
import com.solarized.firedown.utils.UrlStringUtils;
import com.solarized.firedown.utils.Utils;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.inject.Inject;
import javax.inject.Singleton;

@Singleton
public class WebBookmarkDataRepository {

    private final WebBookmarkDao mWebBookmarkDao;
    // Read on the caller thread (getCount, contains) and written on a
    // mix of caller thread (add/delete/deleteAll) and disk executor
    // (initial population from DAO). HashSet is not thread-safe, and
    // an unsynchronized add() racing with the init addAll() leaks
    // bookmarks into "saved but absent from sync set" state. Wrap in
    // a synchronized view — every operation we use is single-call
    // (add/remove/contains/clear/size), so no need for compound
    // synchronized blocks at call sites.
    private final Set<Integer> mSyncEntities =
            Collections.synchronizedSet(new HashSet<>());

    private final Executor mDiskExecutor;

    private final Executor mMainExecutor;

    /**
     * Live PagingSources of the Bookmarks list — the direct-invalidation belt
     * the Downloads list carries ({@code DownloadDataRepository}), ported
     * after the same bug shipped here: delete a bookmark, nothing happens,
     * leave the screen and come back and it is gone. The row WAS deleted;
     * Room's InvalidationTracker dropped the write's notification, so the
     * Pager never produced a new generation (see CLAUDE.md, "Room
     * invalidation" — the tracker is observed dropping writes on-device even
     * in persistent tracking mode, and only a direct
     * {@link PagingSource#invalidate} guarantees the refresh).
     *
     * <p>The belt: {@link #get()}/{@link #getAlphabetical()}/{@link #getSearch}
     * register every source they hand the Pager, and every write lambda on
     * the DiskIO lane ends with {@link #invalidateActivePagingSources()} —
     * public, thread-safe, idempotent (a no-op when Room's tracker already
     * invalidated first). Weak, and cleared on each poke: an invalidated
     * source is dead and its replacement re-registers on creation.
     */
    private final Set<PagingSource<?, ?>> mActivePagingSources =
            Collections.newSetFromMap(new WeakHashMap<>());

    // ---- bookmarks sync (webbookmark v3) ----
    // When sync is enabled, user deletes become tombstones (so the deletion
    // propagates) and local changes notify the sync trigger (debounced push,
    // wired by SyncManager). When OFF, behaviour is unchanged: hard delete, no
    // tombstone growth. Both volatile — set on the main thread, read on the disk
    // executor.
    private volatile boolean mSyncEnabled = false;
    private volatile Runnable mSyncChangeTrigger;

    /** Enables/disables sync-aware delete semantics (called by SyncManager). */
    public void setSyncEnabled(boolean enabled) {
        mSyncEnabled = enabled;
    }

    /** Registers the debounced "local bookmarks changed, schedule a push"
     *  callback (called by SyncManager); cleared with null on sign-out. */
    public void setSyncChangeTrigger(Runnable trigger) {
        mSyncChangeTrigger = trigger;
    }

    private void onLocalChange() {
        Runnable trigger = mSyncChangeTrigger;
        if (mSyncEnabled && trigger != null) {
            trigger.run();
        }
    }

    @Inject
    public WebBookmarkDataRepository(WebBookmarkDao webBookmarkDao, @Qualifiers.DiskIO Executor diskExecutor, @Qualifiers.MainThread Executor mainExecutor) {
        this.mWebBookmarkDao = webBookmarkDao;
        this.mDiskExecutor = diskExecutor;
        this.mMainExecutor = mainExecutor;
        // Initialize the sync set on a background thread
        mDiskExecutor.execute(() -> {
            // One-shot migration: rows persisted before URL normalization
            // landed have uids hashed from the raw user-typed string
            // (case-sensitive, trailing slash sensitive), which mismatch
            // the post-redirect URIs GeckoSession reports. Re-key any
            // row whose stored URL doesn't already match the normalized
            // hash so contains() / getId() resolve consistently.
            List<WebBookmarkEntity> all = mWebBookmarkDao.getAllRaw();
            if (all != null) {
                for (WebBookmarkEntity entity : all) {
                    int normalizedId = bookmarkIdFor(entity.getUrl());
                    if (entity.getId() != normalizedId) {
                        mWebBookmarkDao.deleteById(entity.getId());
                        entity.setId(normalizedId);
                        mWebBookmarkDao.insert(entity);
                    }
                }
            }
            List<Integer> ids = mWebBookmarkDao.getAllIds();
            if (ids != null) {
                mSyncEntities.addAll(ids);
            }
            invalidateActivePagingSources();
        });
    }

    private void registerActivePagingSource(PagingSource<?, ?> source) {
        if (source == null) {
            return;
        }
        synchronized (mActivePagingSources) {
            mActivePagingSources.add(source);
        }
    }

    /** Invalidates (and forgets) every registered PagingSource — the end of
     *  every write, so a new paging generation is guaranteed whether or not
     *  Room's tracker delivered. See {@link #mActivePagingSources}. */
    private void invalidateActivePagingSources() {
        List<PagingSource<?, ?>> sources;
        synchronized (mActivePagingSources) {
            if (mActivePagingSources.isEmpty()) {
                return;
            }
            sources = new ArrayList<>(mActivePagingSources);
            mActivePagingSources.clear();
        }
        for (PagingSource<?, ?> source : sources) {
            source.invalidate();
        }
    }

    /**
     * Canonical bookmark id for a URL.
     *
     * <p>Identity is the hash of a normalized form so that user-typed
     * variants ("Https://Example.com", "https://example.com/") and the
     * post-redirect URL the GeckoSession ends up reporting all resolve
     * to the same bookmark. Normalization:</p>
     * <ul>
     *   <li>strip a single trailing "/" so root-path URLs don't double-up
     *   <li>lowercase the scheme + host portion (everything before the
     *       first "/" after "://"), leaving the path / query case-sensitive
     *       since servers can — and some do — treat path segments as
     *       case-sensitive
     * </ul>
     *
     * <p>Null/empty input maps to 0 so the call site doesn't have to
     * branch.</p>
     */
    public static int bookmarkIdFor(String url) {
        return normalize(url).hashCode();
    }

    /**
     * The normalized URL used as the cross-device sync identity (same basis as
     * {@link #bookmarkIdFor}). Two devices that bookmarked the same page resolve
     * to an identical string here, so the merge collapses them to one item.
     */
    public static String canonicalUrl(String url) {
        return normalize(url);
    }

    private static String normalize(String url) {
        if (TextUtils.isEmpty(url)) return "";
        String trimmed = url.endsWith("/") && url.length() > 1
                ? url.substring(0, url.length() - 1)
                : url;
        int schemeEnd = trimmed.indexOf("://");
        if (schemeEnd == -1) {
            return trimmed.toLowerCase(Locale.ROOT);
        }
        int pathStart = trimmed.indexOf('/', schemeEnd + 3);
        if (pathStart == -1) {
            return trimmed.toLowerCase(Locale.ROOT);
        }
        return trimmed.substring(0, pathStart).toLowerCase(Locale.ROOT)
                + trimmed.substring(pathStart);
    }

    public int getCount() { return mSyncEntities.size(); }

    public LiveData<List<WebBookmarkEntity>> getWebBookmark(int limit) {
        return mWebBookmarkDao.getBookmark(limit);
    }

    public PagingSource<Integer, WebBookmarkEntity> get() {
        PagingSource<Integer, WebBookmarkEntity> source = mWebBookmarkDao.getBookmarks();
        registerActivePagingSource(source);
        return source;
    }

    /** A–Z (title, case-insensitive) variant of {@link #get()}. */
    public PagingSource<Integer, WebBookmarkEntity> getAlphabetical() {
        PagingSource<Integer, WebBookmarkEntity> source = mWebBookmarkDao.getBookmarksAlphabetical();
        registerActivePagingSource(source);
        return source;
    }

    public PagingSource<Integer, WebBookmarkEntity> getSearch(String search) {
        PagingSource<Integer, WebBookmarkEntity> source = mWebBookmarkDao.search(search);
        registerActivePagingSource(source);
        return source;
    }

    public List<WebBookmarkEntity> getAutoCompleteSearch(String input) {
        return mWebBookmarkDao.getAutoCompleteSearch("%" + input + "%");
    }

    public void add(GeckoState geckoState) {
        if (geckoState == null) return;
        String uri = geckoState.getEntityUri();
        WebBookmarkEntity entity = new WebBookmarkEntity();
        entity.setFileDate(System.currentTimeMillis());
        // Don't store the "about:blank" sentinel getEntityTitle() returns when the
        // page title hasn't arrived (bookmarking mid-load) as a real title — keep
        // it null so the display falls back to the URL (fenix#2163) and
        // updateTitleIfPlaceholder can fill it in once onTitleChange fires.
        String rawTitle = geckoState.getEntityTitle();
        entity.setFileTitle(UrlStringUtils.isAboutBlank(rawTitle) ? null : Utils.capitalize(rawTitle));
        entity.setFileUrl(uri);
        entity.setId(bookmarkIdFor(uri));
        entity.setFileIcon(geckoState.getEntityIcon());
        add(entity);
    }

    public boolean contains(GeckoState geckoState) {
        if (geckoState == null)
            return false;
        return containsUrl(geckoState.getEntityUri());
    }

    /** Whether this URL is bookmarked — the same normalised-id test as {@link #contains(GeckoState)}. */
    public boolean containsUrl(String url) {
        if (url == null)
            return false;
        return mSyncEntities.contains(bookmarkIdFor(url));
    }

    public void add(WebBookmarkEntity web) {
        if (web != null) {
            // Every save is a change made now, an edit too: with the old time
            // the other phones keep what they have. Re-adding a deleted URL
            // revives it (the REPLACE insert overwrites the tombstone by uid).
            web.setDeleted(false);
            web.setDeletedAt(0);
            mSyncEntities.add(web.getId());
            mDiskExecutor.execute(() -> {
                web.setUpdatedAt(changedNow(mWebBookmarkDao.getChangedAt(web.getId())));
                mWebBookmarkDao.insert(web);
                invalidateActivePagingSources();
            });
            onLocalChange();
        }
    }

    /** Now, or just after {@code before} when that is later: it can come from
     *  a phone whose clock is ahead, and the later change is the one kept. */
    private static long changedNow(long before) {
        return Math.max(System.currentTimeMillis(), before + 1);
    }

    public void delete(WebBookmarkEntity web) {
        if (web != null) {
            delete(web.getId());
        }
    }

    public void delete(int id) {
        mSyncEntities.remove(id);
        final boolean tombstone = mSyncEnabled;
        mDiskExecutor.execute(() -> {
            if (tombstone) {
                // Sync on: tombstone in place so the deletion propagates.
                mWebBookmarkDao.softDelete(id, System.currentTimeMillis());
            } else {
                mWebBookmarkDao.deleteById(id);
            }
            invalidateActivePagingSources();
        });
        onLocalChange();
    }

    public void deleteAll() {
        mSyncEntities.clear();
        final boolean tombstone = mSyncEnabled;
        mDiskExecutor.execute(() -> {
            if (tombstone) {
                mWebBookmarkDao.softDeleteAll(System.currentTimeMillis());
            } else {
                mWebBookmarkDao.deleteAll();
            }
            invalidateActivePagingSources();
        });
        onLocalChange();
    }

    // ---- sync engine support ----

    /**
     * Hands every row, deletions included, to {@code merge} and applies its
     * answer. Runs on the lane every other bookmark write runs on, so no edit
     * can land between the two and be overwritten. Blocks; worker thread only.
     */
    public void update(Function<List<SyncItem>, SyncEngine.Change> merge) throws IOException {
        FutureTask<Void> task = new FutureTask<>(() -> {
            SyncEngine.Change change = merge.apply(toItems(mWebBookmarkDao.getAllForSync()));
            apply(change);
            return null;
        });
        mDiskExecutor.execute(task);
        try {
            task.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("bookmark merge interrupted");
        } catch (ExecutionException e) {
            throw new IOException("bookmark merge failed", e.getCause());
        }
    }

    private void apply(SyncEngine.Change change) {
        if (change.put.isEmpty() && change.forget.isEmpty()) {
            return;
        }
        List<WebBookmarkEntity> rows = new ArrayList<>(change.put.size());
        for (SyncItem item : change.put) {
            rows.add(toEntity(item));
        }
        mWebBookmarkDao.insertAll(rows);
        for (WebBookmarkEntity row : rows) {
            if (row.isDeleted()) {
                mSyncEntities.remove(row.getId());
            } else {
                mSyncEntities.add(row.getId());
            }
        }
        for (String url : change.forget) {
            mWebBookmarkDao.forgetDeleted(bookmarkIdFor(url));
        }
        invalidateActivePagingSources();
    }

    private static List<SyncItem> toItems(List<WebBookmarkEntity> rows) {
        List<SyncItem> out = new ArrayList<>(rows == null ? 0 : rows.size());
        if (rows == null) {
            return out;
        }
        for (WebBookmarkEntity e : rows) {
            String url = canonicalUrl(e.getUrl());
            if (url == null || url.isEmpty()) {
                continue;
            }
            out.add(new SyncItem(url, e.getTitle(), e.getDate(), e.getIcon(), e.getPreview(),
                    e.getUpdatedAt(), e.isDeleted(), e.getDeletedAt()));
        }
        return out;
    }

    private static WebBookmarkEntity toEntity(SyncItem item) {
        WebBookmarkEntity e = new WebBookmarkEntity();
        e.setFileUrl(item.url);
        e.setId(bookmarkIdFor(item.url));
        e.setFileTitle(item.title);
        e.setFileDate(item.date);
        e.setFileIcon(item.icon);
        e.setFilePreview(item.preview);
        e.setUpdatedAt(item.updatedAt);
        e.setDeleted(item.deleted);
        e.setDeletedAt(item.deletedAt);
        return e;
    }

    /**
     * Refreshes the stored favicon for whichever bookmark matches the
     * canonical id of this URL. Called by IconsRepository when
     * GeckoRuntimeHelper signals a new icon: the persisted history row
     * always gets updated, the bookmark row only if the URL is
     * actually bookmarked (no-op otherwise). The sync-set check skips
     * the disk hop for the common "icon arrived for a URL we don't
     * track" case.
     */
    public void updateIcon(String url, String iconUrl) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(iconUrl)) return;
        int id = bookmarkIdFor(url);
        if (!mSyncEntities.contains(id)) return;
        mDiskExecutor.execute(() -> {
            mWebBookmarkDao.updateIcon(id, iconUrl);
            invalidateActivePagingSources();
        });
    }

    /**
     * Backfills the title for whichever bookmark matches the canonical id of
     * this URL — but ONLY when the stored title is still a placeholder
     * (empty / "about:blank"). Called from onTitleChange when the page's real
     * title arrives, to repair a bookmark that was created while the page was
     * still loading (its title snapshot was empty). The DAO's WHERE clause does
     * the placeholder check, so a user's renamed bookmark is never overwritten;
     * the sync-set check skips the disk hop for the common "title arrived for a
     * URL we don't track" case. Mirrors {@link #updateIcon}.
     */
    public void updateTitle(String url, String title) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(title)) return;
        int id = bookmarkIdFor(url);
        if (!mSyncEntities.contains(id)) return;
        String capitalized = Utils.capitalize(title);
        mDiskExecutor.execute(() -> {
            if (mWebBookmarkDao.updateTitleIfPlaceholder(id, capitalized, System.currentTimeMillis()) > 0) {
                onLocalChange();
            }
            invalidateActivePagingSources();
        });
    }

    public void getId(int id, DataCallback<WebBookmarkEntity> callback){
        mDiskExecutor.execute(() -> {
            try {
                WebBookmarkEntity result = mWebBookmarkDao.getId(id); // Synchronous DAO call
                // Switch back to Main Thread for the callback
                mMainExecutor.execute(() -> callback.onComplete(result));
            } catch (Exception e) {
                mMainExecutor.execute(() -> callback.onError(e));
            }

        });
    }

    /** Cap on an imported bookmark file (Netscape HTML is tiny; this only
     *  guards against an accidentally-picked giant file OOM'ing the read). */
    private static final int MAX_IMPORT_BYTES = 32 * 1024 * 1024;

    /**
     * Export every bookmark as Netscape bookmark HTML to {@code target}, on the
     * disk executor (parent dirs created). Targets the public
     * {@code Download/Firedown/backup} folder — which survives uninstall like
     * the download mirror, so a manual bookmark backup rides alongside it and
     * can be re-imported after a reinstall (bookmarks are NOT in Android Auto
     * Backup). Direct {@code FileOutputStream}, the same mechanism
     * {@code DownloadBackupMirror} uses to write its {@code .fdbk} there.
     * {@code onDone} is posted to the MAIN thread with the count written, or
     * {@code -1} on failure.
     */
    public void exportBookmarks(File target, Consumer<Integer> onDone) {
        mDiskExecutor.execute(() -> {
            int count = -1;
            try {
                File dir = target.getParentFile();
                if (dir != null && !dir.exists()) {
                    dir.mkdirs();
                }
                try (OutputStream os = new FileOutputStream(target, false)) {
                    List<WebBookmarkEntity> all = mWebBookmarkDao.getAllRaw();
                    os.write(BookmarkHtml.export(all).getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    count = all != null ? all.size() : 0;
                }
            } catch (Exception e) {
                count = -1;
            }
            final int result = count;
            mMainExecutor.execute(() -> onDone.accept(result));
        });
    }

    /**
     * Import bookmarks from a Netscape bookmark HTML {@code in} stream, on the
     * disk executor; the stream is CLOSED here. Each parsed link gets the
     * canonical {@link #bookmarkIdFor} uid (so a re-import MERGES with existing
     * bookmarks by URL rather than duplicating), and the whole set is inserted
     * in ONE transaction ({@link WebBookmarkDao#insertAll}) — a single Room
     * invalidation refreshes the Paging list once. {@code onDone} is posted to
     * the MAIN thread with the number imported, or {@code -1} on failure.
     */
    public void importBookmarks(InputStream in, Consumer<Integer> onDone) {
        mDiskExecutor.execute(() -> {
            int count = -1;
            try (InputStream is = in) {
                String html = readAll(is);
                List<WebBookmarkEntity> parsed = BookmarkHtml.parse(html);
                List<WebBookmarkEntity> toInsert = new ArrayList<>(parsed.size());
                for (WebBookmarkEntity entity : parsed) {
                    int id = bookmarkIdFor(entity.getUrl());
                    if (id == 0) continue; // empty/garbage URL
                    entity.setId(id);
                    // An import is a change made now, not on the day the file
                    // says: an older deletion would win over it.
                    entity.setUpdatedAt(changedNow(mWebBookmarkDao.getChangedAt(id)));
                    entity.setDeleted(false);
                    entity.setDeletedAt(0);
                    mSyncEntities.add(id);
                    toInsert.add(entity);
                }
                if (!toInsert.isEmpty()) {
                    mWebBookmarkDao.insertAll(toInsert);
                    invalidateActivePagingSources();
                    onLocalChange();
                }
                count = toInsert.size();
            } catch (Exception e) {
                count = -1;
            }
            final int result = count;
            mMainExecutor.execute(() -> onDone.accept(result));
        });
    }

    private static String readAll(InputStream is) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(chunk)) != -1) {
            total += n;
            if (total > MAX_IMPORT_BYTES) {
                throw new IOException("bookmark file too large");
            }
            buffer.write(chunk, 0, n);
        }
        return buffer.toString(StandardCharsets.UTF_8.name());
    }
}