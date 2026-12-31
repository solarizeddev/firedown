package com.solarized.firedown.data.dao;

import androidx.lifecycle.LiveData;
import androidx.paging.PagingSource;
import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Transaction;

import com.solarized.firedown.data.entity.CaptureDownloadState;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.MimeUsageEntity;
import java.util.List;

@Dao
public interface DownloadDao {

    // --- Paging Source Queries (Standard) ---
    //
    // (file_status IN (0, 2)) returns 1 for active (PROGRESS/QUEUED)
    // rows, 0 otherwise; sorting that DESC hoists every active download
    // to the top of the list regardless of the secondary sort field, so
    // a user opening the downloads screen on any sort sees their
    // in-flight downloads without scrolling. The secondary clause then
    // orders both blocks (active + finished) by the user's chosen field.

// --- The Downloads list's index (DownloadListPagingSource) ---
    //
    // The same order as the paging queries below, light columns only (the
    // URLs — possibly long signed ones — only for the domain sort, the one
    // whose header reads them). The
    // list's section headers and chip filter are applied to it in memory,
    // so every row's POSITION (headers included) is known up front and
    // never moves on a refresh. @Transaction: unbounded list reads (the
    // 1.1.93 CursorWindow class, see the note below).

    @Transaction
    @Query("SELECT uid, file_status, file_size, file_name, '' AS file_origin_url, '' AS file_url, file_date, file_mime_type FROM download WHERE file_safe = :safe ORDER BY (file_status IN (0, 2)) DESC, file_date DESC")
    List<com.solarized.firedown.data.entity.DownloadIndexRow> indexByDate(boolean safe);

    @Transaction
    @Query("SELECT uid, file_status, file_size, file_name, '' AS file_origin_url, '' AS file_url, file_date, file_mime_type FROM download WHERE file_safe = :safe ORDER BY (file_status IN (0, 2)) DESC, file_size DESC")
    List<com.solarized.firedown.data.entity.DownloadIndexRow> indexBySize(boolean safe);

    @Transaction
    @Query("SELECT uid, file_status, file_size, file_name, '' AS file_origin_url, '' AS file_url, file_date, file_mime_type FROM download WHERE file_safe = :safe ORDER BY (file_status IN (0, 2)) DESC, file_name COLLATE NOCASE ASC")
    List<com.solarized.firedown.data.entity.DownloadIndexRow> indexByName(boolean safe);

    @Transaction
    @Query("SELECT uid, file_status, file_size, file_name, file_origin_url, file_url, file_date, file_mime_type FROM download WHERE file_safe = :safe ORDER BY (file_status IN (0, 2)) DESC, file_origin_url ASC, file_date DESC")
    List<com.solarized.firedown.data.entity.DownloadIndexRow> indexByDomain(boolean safe);

    /** The rows of one page of the index, any order (the caller orders them).
     *  @Transaction: up to a page of full rows (the 1.1.93 CursorWindow note). */
    @Transaction
    @Query("SELECT * FROM download WHERE uid IN (:ids)")
    List<DownloadEntity> findByIds(List<Integer> ids);

        @Query("SELECT * FROM download WHERE file_safe = 0 ORDER BY (file_status IN (0, 2)) DESC, file_date DESC")
    PagingSource<Integer, DownloadEntity> getDownloads();

    @Query("SELECT * FROM download WHERE file_safe = 0 ORDER BY (file_status IN (0, 2)) DESC, file_size DESC")
    PagingSource<Integer, DownloadEntity> getDownloadsSize();

    @Query("SELECT * FROM download WHERE file_safe = 0 ORDER BY (file_status IN (0, 2)) DESC, file_name COLLATE NOCASE ASC")
    PagingSource<Integer, DownloadEntity> getDownloadsName();

    @Query("SELECT * FROM download WHERE file_safe = 0 ORDER BY (file_status IN (0, 2)) DESC, file_origin_url ASC, file_date DESC")
    PagingSource<Integer, DownloadEntity> getDownloadsDomain();

    // --- Paging Source Queries (Safe/Encrypted) ---
    //
    // Vault items are typically finished+moved so the hoist is a no-op
    // in practice — kept here for symmetry so any future code path that
    // lands an in-flight vault download still gets the pin-to-top
    // behavior without a second migration.

    @Query("SELECT * FROM download WHERE file_safe = 1 ORDER BY (file_status IN (0, 2)) DESC, file_date DESC")
    PagingSource<Integer, DownloadEntity> getSafe();

    @Query("SELECT * FROM download WHERE file_safe = 1 ORDER BY (file_status IN (0, 2)) DESC, file_size DESC")
    PagingSource<Integer, DownloadEntity> getSafeSize();

    @Query("SELECT * FROM download WHERE file_safe = 1 ORDER BY (file_status IN (0, 2)) DESC, file_name COLLATE NOCASE ASC")
    PagingSource<Integer, DownloadEntity> getSafeName();

    @Query("SELECT * FROM download WHERE file_safe = 1 ORDER BY (file_status IN (0, 2)) DESC, file_origin_url ASC, file_date DESC")
    PagingSource<Integer, DownloadEntity> getSafeDomain();

    /**
     * Optimized Search Query.
     * Order: 0 = Date, 1 = Size, 2 = Name, 3 = Domain.
     */
    // The full title too: the file name of a long one is cut (file_title).
    @Query("SELECT * FROM download WHERE file_safe = :safe AND (file_name LIKE :search OR file_title LIKE :search) " +
            "ORDER BY " +
            "CASE WHEN :order = 0 THEN file_date END DESC, " +
            "CASE WHEN :order = 1 THEN file_size END DESC, " +
            "CASE WHEN :order = 2 THEN file_name END COLLATE NOCASE ASC, " +
            "CASE WHEN :order = 3 THEN file_origin_url END ASC")
    PagingSource<Integer, DownloadEntity> search(int order, boolean safe, String search);

    /** Every row of {@link #search}: keep the two conditions the same, "Select
     *  all" in a search selects these and Delete deletes them. */
    @Query("SELECT uid FROM download WHERE file_safe = :safe AND (file_name LIKE :search OR file_title LIKE :search)")
    List<Integer> searchIds(boolean safe, String search);

    // --- One-shot Queries ---
    //
    // EVERY unbounded list read in this DAO is @Transaction — the 1.1.93
    // crash class. A `SELECT *` over the whole download table no longer
    // fits one ~2 MB CursorWindow on a long-running install (~290 rows of
    // signed URLs + header JSON + descriptions), so the Cursor pages: the
    // FIRST fill counts every row and keeps rows 0..N-1, and moving past N
    // RE-EXECUTES the statement to fill the next window. Outside a
    // transaction those two executions see different snapshots — the batch
    // delete USED TO remove rows one autocommit statement at a time on the
    // DiskIO lane while each delete's invalidation re-ran the aggregates
    // LiveData on Room's query thread (it is one list @Delete transaction
    // now, but single deletes, vault moves and the missing-file sweep still
    // write concurrently) — so the refill sees FEWER rows than the
    // cached count, the cursor walks to a row the window no longer holds,
    // and reading it throws
    //   IllegalStateException: Couldn't read row 292, col 0 from CursorWindow
    // inside RoomTrackingLiveData ("Exception while computing database live
    // data"), which is fatal. Row 292 = the first row past the initial
    // window, col 0 = the first column read; no oversized blob involved.
    // Room's own @Transaction javadoc names exactly this ("if the query
    // result does not fit into a single CursorWindow, the query result may
    // be corrupted due to changes in the database in between cursor window
    // swaps"), and the Paging sources never hit it because
    // LimitOffsetPagingSource already loads each page inside a transaction.
    // The transaction pins one snapshot across the count and every refill;
    // cost is a deferred read transaction per query. Small literal LIMITs
    // (autocomplete) need none — they fit one window.

    @Transaction
    @Query("SELECT * FROM download ORDER BY file_date DESC")
    List<DownloadEntity> getAllRaw();

    @Transaction
    @Query("SELECT * FROM download ORDER BY file_date DESC")
    List<DownloadEntity> getAllRawList();

    @Transaction
    @Query("SELECT * FROM download WHERE file_encrypted = 1 ORDER BY file_date DESC")
    List<DownloadEntity> getAllRawEnc();

    // --- Finder Queries ---

    @Query("SELECT * FROM download WHERE uid = :id LIMIT 1")
    DownloadEntity findByIdSync(int id);

    @Query("SELECT * FROM download WHERE file_path = :path LIMIT 1")
    DownloadEntity findByFilePath(String path);

    /**
     * First download whose name and byte-size both match — the "is this file
     * already in Downloads?" probe used by Backup (skip a restore that
     * would duplicate an existing file, and locate a local copy to backfill a
     * missing preview thumbnail from).
     */
    @Query("SELECT * FROM download WHERE file_name = :name AND file_size = :size LIMIT 1")
    DownloadEntity findByNameSize(String name, long size);

    @Query("SELECT * FROM download WHERE uid = :id LIMIT 1")
    DownloadEntity findById(int id);

    /**
     * The finished downloads that came from the same page as a video, or that
     * were linked to it ({@code file_parent_id}, set when a subtitle is added
     * from the player): the player's subtitle candidates, and the page's other
     * videos it counts before letting one show by itself. Capped — a page is
     * a handful of files, a feed origin is not worth more than this.
     */
    @Query("SELECT * FROM download WHERE file_safe = :safe AND file_status = 1 " +
            "AND uid != :videoId " +
            "AND ((:origin != '' AND file_origin_url = :origin) " +
            "OR (:videoId != 0 AND file_parent_id = :videoId)) " +
            "ORDER BY file_date DESC LIMIT 64")
    List<DownloadEntity> findPlayerCompanions(boolean safe, int videoId, String origin);

    /** A user Finish for a row with no task (DownloadEngine.finishOneDownload):
     *  the STATUS only, only while the row is still PROGRESS (0) / QUEUED (2).
     *  An UPDATE never inserts, so a stale Finish cannot bring a deleted row
     *  back, re-seal an ERROR, or write an old copy over a finished row. */
    @Query("UPDATE download SET file_status = 1 WHERE uid = :id AND file_status IN (0, 2)")
    int finishIfUnfinishedSync(int id);

    /** A Retry of an errored live recording whose file holds media: the row is
     *  FINISHED as it is (its file is what was recorded), with the file's size;
     *  the Retry records into a new row. Only while it is still ERROR (-1), so
     *  a stale or second Retry changes nothing. */
    @Query("UPDATE download SET file_status = 1, file_error_message = 0, file_progress = 100, "
            + "file_size = :size WHERE uid = :id AND file_status = -1")
    int finishRecordingSync(int id, long size);

    /** A sealed recording's length, read from its file after the seal. */
    @Query("UPDATE download SET file_duration = :durationUs, file_duration_formatted = :formatted "
            + "WHERE uid = :id AND file_status = 1")
    void updateDurationSync(int id, long durationUs, String formatted);

    /** Links a subtitle to the video it was added from (see findPlayerCompanions). */
    @Query("UPDATE download SET file_parent_id = :videoId WHERE uid = :id")
    void setParentId(int id, int videoId);

    @Query("SELECT uid FROM download")
    List<Integer> getAllIds();

    // --- Write Operations ---

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    Long insert(DownloadEntity download);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    long[] insertAll(List<DownloadEntity> downloadEntityList);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    long insertSync(DownloadEntity download);

    /**
     * Flip the negative-cache flag for a single row. Called from the
     * Glide load listener after every decoder in the chain has failed
     * for a completed file, so subsequent paging accesses can short-
     * circuit to the static mime icon instead of re-running the
     * MediaMetadataRetriever chain.
     */
    @Query("UPDATE download SET file_thumbnail_unavailable = :unavailable WHERE uid = :id")
    void setThumbnailUnavailableSync(int id, boolean unavailable);

    /** Unmarks every video and audio row: a mark from before marks needed a
     *  second, isolated failure may be a good file that failed beside one
     *  that crashed the media service. Returns the rows changed. */
    @Query("UPDATE download SET file_thumbnail_unavailable = 0 WHERE file_thumbnail_unavailable = 1 "
            + "AND (file_mime_type LIKE 'video/%' OR file_mime_type LIKE 'audio/%')")
    int clearMediaThumbnailMarksSync();

    /**
     * Seals every row still PROGRESS (0) or QUEUED (2) as ERROR (-1) with
     * {@code errorType}. Called once at process start, when no download can
     * be in flight: such a row was left by a process that died mid-download.
     * Returns how many rows it sealed.
     */
    @Query("UPDATE download SET file_status = -1, file_error_message = :errorType WHERE file_status IN (0, 2)")
    int sealInterruptedSync(int errorType);

    /**
     * A row a killed process left running whose file is a finished recording
     * (a live HLS recording with a checkpointed index): FINISHED, with the
     * file's size. Only while it is still PROGRESS or QUEUED.
     */
    @Query("UPDATE download SET file_status = 1, file_error_message = 0, file_progress = 100, "
            + "file_size = :size WHERE uid = :uid AND file_status IN (0, 2)")
    int finishRecoveredSync(int uid, long size);

    /** The rows {@link #sealInterruptedSync} is about to seal (a few at most). */
    @Query("SELECT * FROM download WHERE file_status IN (0, 2)")
    List<DownloadEntity> getInterruptedSync();

    @Query("UPDATE download SET file_size = :size WHERE uid = :uid")
    void updateFileSizeSync(int uid, long size);

    /** A running download's progress checkpoint (DownloadTask, every 30 s):
     *  two columns of a row STILL downloading — never a whole-row replace, so
     *  it cannot change a status a seal / Finish / error has written, nor the
     *  "Finishing…" sentinel (101) onProcessing wrote, nor create a row.
     *  Defence in depth: the progress path is not synchronised with a seal.
     *  Returns rows changed. */
    @Query("UPDATE download SET file_progress = :progress, file_size = :size WHERE uid = :uid AND file_status = 0 AND file_progress != 101")
    int checkpointProgressSync(int uid, int progress, long size);

    /** A running download found to be a live stream (its first report with no
     *  total): the flag, with progress and size, on a row STILL downloading —
     *  never a whole-row replace from the progress path (see
     *  {@link #checkpointProgressSync}). Returns rows changed. */
    @Query("UPDATE download SET file_live = 1, file_progress = :progress, file_size = :size WHERE uid = :uid AND file_status = 0 AND file_progress != 101")
    int markLiveSync(int uid, int progress, long size);

    // --- Delete Operations ---

    @Delete
    Integer deleteSyncEntity(DownloadEntity download);

    /**
     * Batch row delete for the multi-select path. Room runs a list
     * {@code @Delete} as ONE transaction, so a 50-row delete is one commit
     * and ONE invalidation instead of 50 autocommit statements each
     * re-running every observer (the aggregates LiveData, the paging
     * generation) mid-batch — the interleaving that surfaced the
     * multi-CursorWindow crash above. Returns the number of rows removed.
     */
    @Delete
    Integer deleteSyncEntities(List<DownloadEntity> downloads);

    @Query("DELETE FROM download WHERE uid = :downloadId")
    Integer deleteSync(int downloadId);

    @Query("DELETE FROM download")
    Integer deleteAll();

    // --- Utility ---

    @Query("SELECT COUNT(*) FROM download")
    Integer getRowCount();

    /** Live count of vault rows — gates the Downloads list's Safe Folder row
     *  (shown only once the vault holds something). Any status counts: a
     *  queued/errored vault download is still "something in the vault". */
    @Query("SELECT COUNT(*) FROM download WHERE file_safe = 1")
    LiveData<Integer> getSafeRowCountLive();

    /** Number of finished regular (non-vault) downloads — one of the
     *  donation sheet's conditions (DonationPromptPolicy). One row, so no
     *  @Transaction is needed. */
    @Query("SELECT COUNT(*) FROM download WHERE file_safe = 0 AND file_status = 1")
    int getRegularFinishedCount();

    /** Live sum of bytes for finished regular (non-vault) downloads — drives the
     *  home subtitle's "N saved" figure. */
    @Query("SELECT IFNULL(SUM(file_size), 0) FROM download WHERE file_safe = 0 AND file_status = 1")
    LiveData<Long> getRegularFinishedSizeLive();

    /** Live per-mime usage of finished regular (non-vault) downloads — drives
     *  the Storage screen's per-type bar. GROUP BY keeps the result to one row
     *  per distinct mime (bounded, fits one CursorWindow), so no @Transaction
     *  is needed; the type folding happens in Java. */
    @Query("SELECT file_mime_type AS mime, IFNULL(SUM(file_size), 0) AS bytes, COUNT(*) AS files " +
            "FROM download WHERE file_safe = 0 AND file_status = 1 GROUP BY file_mime_type")
    LiveData<List<MimeUsageEntity>> getRegularUsageByMimeLive();

    /** Live download state of every download that came from one of the given
     *  pages, in one store (vault or regular) — the Captured sheet's per-item
     *  marks. Matched to captures by URL in Java (CaptureSections). Keyed on
     *  the origin because a capture's variants make its URL set large, while
     *  its page is one value; the caller caps the list under SQLite's bound
     *  variable limit. @Transaction per the 1.1.93 rule (unbounded read). */
    @Transaction
    @Query("SELECT uid, file_url AS url, file_status AS status, file_progress AS progress, " +
            "file_live AS live, file_error_message AS error_type, " +
            "file_resolution AS resolution FROM download " +
            "WHERE file_safe = :safe AND file_origin_url IN (:origins)")
    LiveData<List<CaptureDownloadState>> getCaptureStatesLive(boolean safe, List<String> origins);

    /** Finished regular (non-vault) downloads — the Storage screen's "Free up
     *  space" candidates, intersected in Java with the cloud manifest's
     *  content keys. Unbounded, hence @Transaction (the 1.1.93 rule). */
    @Transaction
    @Query("SELECT * FROM download WHERE file_safe = 0 AND file_status = 1")
    List<DownloadEntity> getRegularFinishedSync();

}