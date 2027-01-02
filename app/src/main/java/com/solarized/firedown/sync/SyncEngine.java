package com.solarized.firedown.sync;

import com.solarized.firedown.sync.crypto.BookmarkBlob;
import com.solarized.firedown.sync.crypto.SyncIdentity;
import com.solarized.firedown.sync.model.BookmarkDoc;
import com.solarized.firedown.sync.model.Merge;
import com.solarized.firedown.sync.model.SyncItem;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * One pass of bookmark sync through the backup place
 * (docs/BOOKMARKS_SYNC.md). Every phone keeps ONE encrypted file there,
 * {@code bookmarks/<device id>.bookmarks}, holding everything it knows, and
 * never writes another phone's: read them all, merge ({@link Merge}), apply
 * what changed here, write our own again when it no longer says the same.
 * With no shared file there is nothing to overwrite and nothing to retry,
 * also in a folder another app syncs late.
 *
 * <p><b>A deletion is forgotten only when nobody can bring it back</b>: past
 * {@link #TOMBSTONE_TTL_MILLIS}, and only when no file in the place still
 * lists that address as a bookmark. The time is long because a phone may know
 * an address and have no file here: one not set up again yet, or one whose
 * file was deleted. A file that does not open (half
 * uploaded, another key's) may list anything, so while there is one nothing
 * is forgotten and no file is deleted.
 *
 * <p><b>Files of phones that are gone</b> (a reinstall is a new device id) are
 * deleted after {@link #DEAD_FILE_MILLIS}, once our own file, which holds
 * all of theirs, was read back from the place in the same pass. A phone in use
 * rewrites its file at least every {@link #REFRESH_MILLIS}, so it never looks
 * gone, and one that was away that long simply writes it again.
 */
public final class SyncEngine {

    static final long TOMBSTONE_TTL_MILLIS = TimeUnit.DAYS.toMillis(730);
    static final long REFRESH_MILLIS = TimeUnit.DAYS.toMillis(60);
    static final long DEAD_FILE_MILLIS = TOMBSTONE_TTL_MILLIS;

    /** What a merge changes on this phone. */
    public static final class Change {
        /** Rows to write: new, edited or deleted elsewhere. */
        public final List<SyncItem> put;
        /** Addresses of forgotten deletions, whose rows go for good. */
        public final List<String> forget;

        Change(List<SyncItem> put, List<String> forget) {
            this.put = put;
            this.forget = forget;
        }
    }

    /** The bookmarks on this phone. */
    public interface Local {
        /** Hands every row, deletions included, to {@code merge} and applies
         *  what it answers, with no other edit in between. */
        void update(Function<List<SyncItem>, Change> merge) throws IOException;
    }

    private final Local local;
    private final BackupStore store;
    private final String account;
    private final byte[] fileKey;
    private final String deviceId;

    public SyncEngine(Local local, BackupStore store, SyncIdentity identity, String deviceId) {
        this.local = local;
        this.store = store;
        this.account = identity.accountBase32();
        this.fileKey = identity.fileKey();
        this.deviceId = deviceId;
    }

    /** One file that opened under this account's key. */
    private static final class Opened {
        final String name;
        final List<SyncItem> items;
        final long writtenAt;

        Opened(String name, List<SyncItem> items, long writtenAt) {
            this.name = name;
            this.items = items;
            this.writtenAt = writtenAt;
        }
    }

    /**
     * Runs one pass; returns how many bookmarks there are now. An
     * {@link BackupStore.UnreachableException} or
     * {@link BackupStore.FullException} needs the user, any other
     * {@link IOException} a later try. What was merged stays applied either
     * way. Nothing is written to the place once {@code stopped} says so.
     */
    public int run(long now, BooleanSupplier stopped) throws IOException {
        String exactName = deviceId + BackupLayout.BOOKMARKS_EXT;
        Opened own = null;
        boolean allOpened = true;
        List<Opened> files = new ArrayList<>();
        for (BackupStore.BookmarkFile file : store.readBookmarkFiles(account)) {
            Opened opened = open(file);
            if (opened == null) {
                allOpened = false;
                continue;
            }
            files.add(opened);
            // A provider may have put an ending of its own on the name.
            if (isOurs(opened.name) && (own == null || opened.name.equals(exactName))) {
                own = opened;
            }
        }

        List<SyncItem> merged = new ArrayList<>();
        boolean mayForget = allOpened;
        local.update(rows -> merge(rows, files, mayForget, now, merged));

        boolean current = own != null && signature(own.items).equals(signature(merged))
                && now - own.writtenAt < REFRESH_MILLIS;
        if (!current && !(own == null && merged.isEmpty())) {
            byte[] blob;
            try {
                blob = BookmarkBlob.encrypt(BookmarkDoc.toJson(merged, now), fileKey);
            } catch (GeneralSecurityException e) {
                throw new IOException("encrypt the bookmarks", e);
            }
            if (stopped.getAsBoolean()) {
                throw new InterruptedIOException("sync stopped");
            }
            store.writeBookmarkFile(account, own == null ? exactName : own.name, blob);
        } else if (current && allOpened) {
            deleteDead(own, files, now);
        }
        return liveCount(merged);
    }

    private boolean isOurs(String name) {
        return deviceId.equals(BackupLayout.objectIdOf(name, BackupLayout.BOOKMARKS_EXT));
    }

    private Opened open(BackupStore.BookmarkFile file) {
        try {
            String json = BookmarkBlob.decrypt(file.blob, fileKey);
            return new Opened(file.name, BookmarkDoc.fromJson(json), BookmarkDoc.writtenAt(json));
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    /** Merges the phone's rows with every file into {@code out}. */
    private static Change merge(List<SyncItem> rows, List<Opened> files, boolean mayForget,
                                long now, List<SyncItem> out) {
        List<SyncItem> all = rows;
        Set<String> listedLive = new HashSet<>();
        for (Opened file : files) {
            all = Merge.merge(all, file.items);
            for (SyncItem item : file.items) {
                if (!item.deleted) {
                    listedLive.add(item.url);
                }
            }
        }
        all = Merge.merge(all, Collections.emptyList());
        Set<SyncItem> unchanged = Collections.newSetFromMap(new IdentityHashMap<>());
        unchanged.addAll(rows);
        List<SyncItem> put = new ArrayList<>();
        List<String> forget = new ArrayList<>();
        out.clear();
        for (SyncItem item : all) {
            boolean expired = mayForget && item.deleted && now - item.deletedAt > TOMBSTONE_TTL_MILLIS
                    && !listedLive.contains(item.url);
            if (expired) {
                forget.add(item.url);
                continue;
            }
            out.add(item);
            if (!unchanged.contains(item)) {
                put.add(item);
            }
        }
        return new Change(put, forget);
    }

    /** Deletes copies of our own file a provider made, and the files of
     *  phones not seen for {@link #DEAD_FILE_MILLIS}: our own file, just read
     *  back, holds all of both. */
    private void deleteDead(Opened own, List<Opened> files, long now) {
        for (Opened file : files) {
            if (file.name.equals(own.name)) {
                continue;
            }
            if (isOurs(file.name) || now - file.writtenAt > DEAD_FILE_MILLIS) {
                try {
                    store.deleteBookmarkFile(account, file.name);
                } catch (IOException ignored) {
                    // the next pass tries again
                }
            }
        }
    }

    private static int liveCount(List<SyncItem> items) {
        int n = 0;
        for (SyncItem s : items) {
            if (!s.deleted) {
                n++;
            }
        }
        return n;
    }

    /** What two files must agree on to say the same: address, deleted or
     *  not, and when. */
    private static Map<String, Long> signature(List<SyncItem> items) {
        Map<String, Long> sig = new HashMap<>();
        for (SyncItem it : items) {
            sig.put(it.url, (it.deleted ? 1L : 0L) | (it.effectiveTs() << 1));
        }
        return sig;
    }
}
