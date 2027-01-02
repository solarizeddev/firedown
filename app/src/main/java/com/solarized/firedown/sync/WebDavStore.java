package com.solarized.firedown.sync;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.sync.model.VaultEntry;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/**
 * Backups on a WebDAV server the user signed in to (Nextcloud, ownCloud, a
 * NAS, any WebDAV address): the same {@link BackupLayout} as a picked folder,
 * one object and one sidecar per backup under
 * {@code <collection>/Firedown Backup/<account>/objects/}, so a folder synced
 * from that server by another app reads the same. Encrypted on the phone like
 * every backup; the server stores ciphertext under random names.
 *
 * <p><b>Network, not a provider.</b> Unlike a {@link FolderStore}, nothing
 * here is cached by a sync app, so every operation is a request and the
 * failure classes matter: a refused sign-in, a missing permission, a changed
 * certificate or a collection that is gone throw
 * {@link BackupStore.UnreachableException} (the user must act); a timeout or
 * a 5xx throws a plain {@link IOException} (a retry may fix it). The backup
 * workers carry a network constraint when this store is active.
 *
 * <p><b>An object is ONE PUT</b> of its exact length, streamed as the engine
 * encrypts (no temporary copy on the phone). A server that writes uploads to
 * a temporary name and renames on completion (Nextcloud, Apache mod_dav) never
 * shows half an object; a cancelled or short upload stores nothing. The cost:
 * a dropped connection restarts that file from zero, and a proxy that caps
 * request bodies (Cloudflare's 100 MB on its free plan) caps backups too.
 *
 * <p><b>Listings are one PROPFIND</b> (Depth 1) of the objects collection,
 * then one GET per sidecar the store has not seen at that version yet
 * ({@link SidecarCache}, keyed by the server's ETag, else size and date). A
 * first listing fetches four at a time.
 */
public final class WebDavStore implements BackupStore {

    private final WebDavClient dav;
    private final HttpUrl base;
    private final SidecarCache cache = new SidecarCache(SidecarCache.CACHE_BYTES, "webdav-read");

    public WebDavStore(@NonNull WebDavConfig config, @Nullable OkHttpClient baseClient) {
        HttpUrl parsed = HttpUrl.parse(config.url);
        if (parsed == null) {
            throw new IllegalArgumentException("not an http(s) URL: " + config.url);
        }
        this.base = withTrailingSlash(parsed);
        this.dav = new WebDavClient(baseClient, base, config.user, config.password,
                config.pinSha256);
    }

    // ---- where ----

    @Override
    public boolean isConfigured() {
        return true;
    }

    /** One PROPFIND (Depth 0) of the collection. Off the main thread only. */
    @Override
    public boolean isReachable() {
        try {
            WebDavClient.Propfind p = dav.propfind(base, 0);
            return p.code == 207 && (p.self == null || p.self.collection);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The server's name, with its port when it is not the scheme's own. */
    @NonNull
    @Override
    public String providerLabel() {
        return labelOf(base);
    }

    /** {@link #providerLabel()} of a saved address, without a store (the
     *  Backup screen asks on the main thread). "" when it does not parse. */
    @NonNull
    public static String labelOf(@Nullable String url) {
        HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
        return parsed == null ? "" : labelOf(parsed);
    }

    private static String labelOf(HttpUrl url) {
        int defaultPort = HttpUrl.defaultPort(url.scheme());
        return url.port() == defaultPort ? url.host() : url.host() + ":" + url.port();
    }

    @NonNull
    @Override
    public String locationLabel() {
        return providerLabel();
    }

    // ---- layout ----

    private HttpUrl rootDir() {
        return base.newBuilder().addPathSegment(BackupLayout.ROOT_DIR).addPathSegment("").build();
    }

    private HttpUrl accountDir(String account) {
        return base.newBuilder().addPathSegment(BackupLayout.ROOT_DIR)
                .addPathSegment(account).addPathSegment("").build();
    }

    private HttpUrl objectsDir(String account) {
        return path(account, BackupLayout.OBJECTS_DIR, "");
    }

    private HttpUrl file(String account, String name) {
        return path(account, BackupLayout.OBJECTS_DIR, name);
    }

    /** {@code name} in one of the account's collections; "" = the collection. */
    private HttpUrl path(String account, String dir, String name) {
        return accountDir(account).newBuilder()
                .setPathSegment(accountDir(account).pathSize() - 1, dir)
                .addPathSegment(name).build();
    }

    /** The collection is still there: a 404 on it means the place is gone,
     *  not that nothing was backed up. */
    private void requireBase() throws IOException {
        WebDavClient.Propfind p = dav.propfind(base, 0);
        if (p.code == 404) {
            throw new UnreachableException("the backup collection is gone from the server");
        }
        if (p.code != 207) {
            throw WebDavClient.statusError(p.code, "check the collection");
        }
    }

    /**
     * Makes {@code Firedown Backup/<account>/<dir>/} when it is missing.
     * One PROPFIND when it exists (every call, so a collection deleted on the
     * server is noticed before an upload goes into the void); three MKCOLs
     * the first time.
     */
    private void ensureDir(String account, String dir) throws IOException {
        WebDavClient.Propfind p = dav.propfind(path(account, dir, ""), 0);
        if (p.code == 207) {
            return;
        }
        if (p.code != 404) {
            throw WebDavClient.statusError(p.code, "check the backup collection");
        }
        requireBase();
        mkcol(rootDir());
        mkcol(accountDir(account));
        mkcol(path(account, dir, ""));
    }

    private void mkcol(HttpUrl url) throws IOException {
        int code = dav.mkcol(url);
        // 405: it exists already (another phone made it, or a race).
        if (code != 201 && code != 405 && !WebDavClient.isSuccess(code)) {
            throw WebDavClient.statusError(code, "create a collection");
        }
    }

    @Override
    public Set<String> accounts() throws IOException {
        Set<String> out = new HashSet<>();
        for (WebDavClient.Resource account : childrenOf(rootDir(), true, "look for a backup")) {
            if (!BackupLayout.isAccountName(account.name)) {
                continue;
            }
            for (String dir : new String[] {BackupLayout.OBJECTS_DIR, BackupLayout.BOOKMARKS_DIR}) {
                for (WebDavClient.Resource r : filesIn(path(account.name, dir, ""),
                        "look for a backup")) {
                    if (BackupLayout.isBackupFile(dir, r.name)) {
                        out.add(account.name);
                        break;
                    }
                }
            }
        }
        return out;
    }

    private BackupLayout.Listing<WebDavClient.Resource> list(String account) throws IOException {
        BackupLayout.Listing<WebDavClient.Resource> listing = new BackupLayout.Listing<>();
        for (WebDavClient.Resource r : filesIn(objectsDir(account), "list backups")) {
            listing.add(new BackupLayout.Item<>(r, r.name, r.size, r.modified));
        }
        return listing;
    }

    /** The files of a collection; none when it is not there yet. */
    private List<WebDavClient.Resource> filesIn(HttpUrl dir, String what) throws IOException {
        return childrenOf(dir, false, what);
    }

    private List<WebDavClient.Resource> childrenOf(HttpUrl dir, boolean collections, String what)
            throws IOException {
        List<WebDavClient.Resource> files = new ArrayList<>();
        WebDavClient.Propfind p = dav.propfind(dir, 1);
        if (p.code == 404) {
            requireBase();
            return files;
        }
        if (p.code != 207) {
            throw WebDavClient.statusError(p.code, what);
        }
        for (WebDavClient.Resource r : p.children) {
            if (r.collection == collections) {
                files.add(r);
            }
        }
        return files;
    }

    // ---- entries ----

    @Override
    public List<VaultEntry> listEntries(String account, byte[] storageKey) throws IOException {
        return BackupLayout.collectEntries(list(account),
                sidecars -> loadEntries(account, sidecars, storageKey),
                object -> deleteQuietly(object.handle.url),
                System.currentTimeMillis());
    }

    /** Decodes the sidecars through the shared cache ({@link SidecarCache}):
     *  an unchanged one is not read again, a miss is a GET. */
    private Map<String, VaultEntry> loadEntries(String account,
                                                List<BackupLayout.Item<WebDavClient.Resource>> sidecars,
                                                byte[] storageKey) throws IOException {
        return cache.load(account, sidecars, item -> validator(item.handle),
                item -> dav.getBytes(item.handle.url, BackupLayout.MAX_ENTRY_BYTES, "read a sidecar"),
                storageKey);
    }

    /** What says a sidecar is unchanged: the ETag, else size and date. */
    private static String validator(WebDavClient.Resource r) {
        return r.etag != null ? "e:" + r.etag : "s:" + r.size + ":" + r.modified;
    }

    @Override
    public void writeEntry(String account, VaultEntry entry, byte[] storageKey)
            throws IOException, GeneralSecurityException {
        ensureDir(account, BackupLayout.OBJECTS_DIR);
        byte[] blob = BackupLayout.encodeEntry(entry, storageKey);
        cache.remove(account, entry.objectId);
        int code = dav.put(file(account, entry.objectId + BackupLayout.ENTRY_EXT), blob);
        if (!WebDavClient.isSuccess(code)) {
            throw WebDavClient.statusError(code, "write a sidecar");
        }
    }

    // ---- objects ----

    @Override
    public OutputStream openNewObject(String account, String objectId, long length)
            throws IOException {
        ensureDir(account, BackupLayout.OBJECTS_DIR);
        return dav.putStream(file(account, objectId + BackupLayout.OBJECT_EXT), length,
                "upload the backup");
    }

    @Override
    public InputStream openObject(String account, String objectId) throws IOException {
        return dav.openStream(file(account, objectId + BackupLayout.OBJECT_EXT), "read the backup");
    }

    /** Checks the object is there (HEAD), then reads it range by range. */
    @Override
    public RangeReader openObjectRanges(String account, String objectId) throws IOException {
        HttpUrl url = file(account, objectId + BackupLayout.OBJECT_EXT);
        int code = dav.head(url);
        if (code == 404) {
            throw new FileNotFoundException("object " + objectId + " is not on the server");
        }
        // 405: a server that does not do HEAD; the first read will tell.
        if (!WebDavClient.isSuccess(code) && code != 405) {
            throw WebDavClient.statusError(code, "open the backup");
        }
        return new RangeReader() {
            @Override
            public byte[] read(long offset, int length) throws IOException {
                return dav.getRange(url, offset, length, "read the backup");
            }

            @Override
            public void close() {
                // Nothing held between reads: every read is its own request.
            }
        };
    }

    /** The sidecar first (unreference), then the object, best-effort. */
    @Override
    public void deleteObject(String account, String objectId) throws IOException {
        cache.remove(account, objectId);
        int code = dav.delete(file(account, objectId + BackupLayout.ENTRY_EXT));
        if (!WebDavClient.isSuccess(code) && code != 404) {
            throw WebDavClient.statusError(code, "delete a sidecar");
        }
        if (deleteQuietly(file(account, objectId + BackupLayout.OBJECT_EXT))) {
            return;
        }
        // The object stayed: a sync client's conflict copy of the sidecar
        // would list the backup again.
        List<BackupLayout.Item<WebDavClient.Resource>> copies =
                list(account).entryCopies.get(objectId);
        if (copies != null) {
            for (BackupLayout.Item<WebDavClient.Resource> copy : copies) {
                deleteQuietly(copy.handle.url);
            }
        }
    }

    /**
     * Every sidecar first, so a listing racing this sees the entries leave
     * before their objects, then the objects collection in one DELETE (a
     * collection DELETE is recursive in WebDAV). Nextcloud moves deleted
     * files to its trash bin, where they count against the quota until it is
     * emptied; that is the server's policy, not something a client can skip.
     */
    @Override
    public void deleteBackups(String account) throws IOException {
        BackupLayout.Listing<WebDavClient.Resource> listing = list(account);
        for (BackupLayout.Item<WebDavClient.Resource> item : listing.entries.values()) {
            int code = dav.delete(item.handle.url);
            if (!WebDavClient.isSuccess(code) && code != 404) {
                throw WebDavClient.statusError(code, "delete a sidecar");
            }
        }
        deleteDir(account, BackupLayout.OBJECTS_DIR, "delete the backups");
        cache.clearAccount(account);
    }

    /** One of the account's collections, then the account's own when nothing
     *  else is in it. */
    private void deleteDir(String account, String dir, String what) throws IOException {
        int code = dav.delete(path(account, dir, ""));
        if (!WebDavClient.isSuccess(code) && code != 404) {
            throw WebDavClient.statusError(code, what);
        }
        try {
            WebDavClient.Propfind p = dav.propfind(accountDir(account), 1);
            if (p.code == 207 && p.children.isEmpty()) {
                deleteQuietly(accountDir(account));
            }
        } catch (IOException | RuntimeException ignored) {
            // an empty collection left behind harms nothing
        }
    }

    // ---- bookmarks ----

    @Override
    public List<BookmarkFile> readBookmarkFiles(String account) throws IOException {
        List<BookmarkFile> out = new ArrayList<>();
        HttpUrl dir = path(account, BackupLayout.BOOKMARKS_DIR, "");
        for (WebDavClient.Resource r : filesIn(dir, "list the bookmarks")) {
            if (BackupLayout.objectIdOf(r.name, BackupLayout.BOOKMARKS_EXT) == null) {
                continue;
            }
            byte[] blob;
            try {
                blob = dav.getBytes(r.url, BackupLayout.MAX_BOOKMARKS_BYTES,
                        "read the bookmarks");
            } catch (BackupLayout.TooLargeException e) {
                blob = BookmarkFile.TOO_LARGE;
            }
            if (blob != null) { // null: deleted since the listing
                out.add(new BookmarkFile(r.name, blob));
            }
        }
        return out;
    }

    @Override
    public void writeBookmarkFile(String account, String name, byte[] blob) throws IOException {
        ensureDir(account, BackupLayout.BOOKMARKS_DIR);
        int code = dav.put(path(account, BackupLayout.BOOKMARKS_DIR, name), blob);
        if (!WebDavClient.isSuccess(code)) {
            throw WebDavClient.statusError(code, "write the bookmarks");
        }
    }

    @Override
    public void deleteBookmarkFile(String account, String name) throws IOException {
        int code = dav.delete(path(account, BackupLayout.BOOKMARKS_DIR, name));
        if (!WebDavClient.isSuccess(code) && code != 404) {
            throw WebDavClient.statusError(code, "delete a bookmarks file");
        }
    }

    @Override
    public void deleteBookmarks(String account) throws IOException {
        deleteDir(account, BackupLayout.BOOKMARKS_DIR, "delete the bookmarks");
    }

    /** Best-effort: the orphan sweep is the backstop. */
    private boolean deleteQuietly(HttpUrl url) {
        try {
            int code = dav.delete(url);
            return WebDavClient.isSuccess(code) || code == 404;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    static HttpUrl withTrailingSlash(HttpUrl url) {
        List<String> segments = url.pathSegments();
        boolean slash = !segments.isEmpty() && segments.get(segments.size() - 1).isEmpty();
        HttpUrl.Builder b = url.newBuilder().query(null).fragment(null);
        if (!slash) {
            b.addPathSegment("");
        }
        return b.build();
    }
}
