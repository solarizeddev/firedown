package com.solarized.firedown.sync;

import com.solarized.firedown.sync.model.VaultEntry;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Set;

/**
 * Where backups live: the operations {@link VaultEngine} and
 * {@link VaultObjectReader} need, with the layout and the commit rules of
 * {@link BackupLayout} behind every implementation. Three today:
 * {@link FolderStore} (a folder the user picked through the system picker),
 * {@link WebDavStore} (a WebDAV server the user signed in to) and
 * {@link S3Store} (an S3-compatible bucket the user brought keys for). All
 * hold the same files under the same names, so a backup made through one can
 * be read through another once both point at the same place.
 *
 * <p>Every method that touches the place can throw
 * {@link UnreachableException}: the place cannot be used until the user does
 * something (the grant was revoked, the server refused the sign-in, its
 * certificate changed, the folder is gone). {@link FullException} is the
 * place out of space. A plain {@link IOException} is a failure a retry can
 * fix (a timeout, a write the server rejected for now). The backup worker
 * names the first two and retries the third.
 */
public interface BackupStore {

    /** The place cannot be used right now and a retry will not change that:
     *  grant gone, sign-in refused, certificate changed, folder gone. Not
     *  final: a store may say WHICH refusal it was ({@code S3Client.RefusedException}),
     *  for the sign-in page; every consumer that only needs "the user must
     *  act" catches this. */
    class UnreachableException extends IOException {
        public UnreachableException(String message) {
            super(message);
        }

        public UnreachableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The place answered and is out of space: a full disk on a WebDAV
     *  server (507), a storage cap or quota on an S3 account. Not a refusal
     *  of the place, and not something a retry fixes either: the user frees
     *  space there (or raises the cap). The backup worker fails the file
     *  with its own words instead of retrying it. */
    final class FullException extends IOException {
        public FullException(String message) {
            super(message);
        }
    }

    /** Positional reads of one object, for streaming a backup without
     *  restoring it. Not thread-safe; {@link VaultObjectReader} serialises. */
    interface RangeReader extends Closeable {
        /** Reads {@code length} bytes at {@code offset}; fewer at the end of
         *  the object, none past it. */
        byte[] read(long offset, int length) throws IOException;

        @Override
        void close();
    }

    /** One phone's bookmarks file as it lies in the place: its name there
     *  (a provider's conflict copy has its own) and its encrypted bytes,
     *  none when it is larger than any of ours. */
    final class BookmarkFile {
        static final byte[] TOO_LARGE = new byte[0];

        public final String name;
        public final byte[] blob;

        public BookmarkFile(String name, byte[] blob) {
            this.name = name;
            this.blob = blob;
        }
    }

    /** Whether a place has been chosen (not whether it answers now). */
    boolean isConfigured();

    /** Whether the place answers right now. Off the main thread only. */
    boolean isReachable();

    /** Who holds the place, in the user's words ("Google Drive",
     *  "cloud.example.com"); "" when none is chosen. Cheap. */
    String providerLabel();

    /** Where exactly ("Google Drive › Backups"); the provider alone when
     *  nothing more is known. Cheap. */
    String locationLabel();

    /**
     * The accounts that have something in the place: the directory names under
     * {@code Firedown Backup} with at least one sidecar or bookmarks file, an
     * erased account left out. A name says nothing but "somebody's backup is
     * here": it comes from the recovery code. Never short: a place that
     * cannot be read to the end fails the call, since "no backup here" makes
     * the app start a new one.
     */
    Set<String> accounts() throws IOException;

    /** Every committed entry of {@code account}; sweeps orphans
     *  ({@link BackupLayout#collectEntries}). Empty when nothing was
     *  backed up yet. */
    List<VaultEntry> listEntries(String account, byte[] storageKey) throws IOException;

    /** Writes (or rewrites) the sidecar of {@code entry}: the commit marker. */
    void writeEntry(String account, VaultEntry entry, byte[] storageKey)
            throws IOException, GeneralSecurityException;

    /**
     * Opens a new object for writing. {@code length} is the exact number of
     * bytes the caller will write; a store that sends the object over the
     * network declares it up front. {@link OutputStream#close()} completes
     * the write: when it throws, the object was not stored. A stream closed
     * before {@code length} bytes were written stores nothing either.
     */
    OutputStream openNewObject(String account, String objectId, long length) throws IOException;

    /** Opens an object for one sequential read (restore).
     *  {@link java.io.FileNotFoundException} when it is not there. */
    InputStream openObject(String account, String objectId) throws IOException;

    /** Opens an object for positional reads (streaming).
     *  {@link java.io.FileNotFoundException} when it is not there. */
    RangeReader openObjectRanges(String account, String objectId) throws IOException;

    /** Deletes one backup: the sidecar first, then the object, best-effort. */
    void deleteObject(String account, String objectId) throws IOException;

    /** Deletes every backed-up file of {@code account}. Its bookmarks stay. */
    void deleteBackups(String account) throws IOException;

    /** Every phone's bookmarks file of {@code account}, empty when there is
     *  none yet. Never short: a file that is listed and cannot be read fails
     *  the call, because a merge without it could forget a deletion. */
    List<BookmarkFile> readBookmarkFiles(String account) throws IOException;

    /** Writes the file called {@code name}, replacing it when it exists. */
    void writeBookmarkFile(String account, String name, byte[] blob) throws IOException;

    /** Deletes one bookmarks file; one that is not there is fine. */
    void deleteBookmarkFile(String account, String name) throws IOException;

    /** Deletes every phone's bookmarks file of {@code account}. Its
     *  backed-up files stay. */
    void deleteBookmarks(String account) throws IOException;
}
