package com.solarized.firedown.data;

import android.database.Cursor;

import androidx.annotation.NonNull;
import androidx.room.Database;
import androidx.room.DeleteColumn;
import androidx.room.RoomDatabase;
import androidx.room.migration.AutoMigrationSpec;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import com.solarized.firedown.data.dao.DownloadDao;
import com.solarized.firedown.data.entity.DownloadEntity;

@Database(entities = {DownloadEntity.class}, version = 17, exportSchema = true)
public abstract class DownloadDatabase extends RoomDatabase {

    public static final String DATABASE_NAME = "download-db";

    @DeleteColumn.Entries({
            @DeleteColumn(tableName = "download", columnName = "file_filtered"),
            @DeleteColumn(tableName = "download", columnName = "file_storage_path"),
            @DeleteColumn(tableName = "download", columnName = "file_referer_url"),
            @DeleteColumn(tableName = "download", columnName = "file_paused")
    })
    public static class DownloadMigration implements AutoMigrationSpec {}

    public abstract DownloadDao downloadDao();

    // Migrations are defined as static constants to be referenced by the Hilt Module
    public static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_referer_url' TEXT DEFAULT NULL");
        }
    };

    public static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_filtered' INTEGER NOT NULL DEFAULT 0");
        }
    };

    public static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_encrypted' INTEGER NOT NULL DEFAULT 0");
        }
    };

    public static final Migration MIGRATION_4_5 = new Migration(4, 5) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_thumbnail_duration' INTEGER NOT NULL DEFAULT 0");
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_duration' INTEGER NOT NULL DEFAULT 0");
        }
    };

    public static final Migration MIGRATION_5_6 = new Migration(5, 6) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_duration_formatted' TEXT DEFAULT NULL");
        }
    };

    public static final Migration MIGRATION_6_7 = new Migration(6, 7) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_parent_id' INTEGER NOT NULL DEFAULT 0");
        }
    };

    public static final Migration MIGRATION_7_8 = new Migration(7, 8) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_safe' INTEGER NOT NULL DEFAULT 0");
        }
    };

    /**
     * {@code file_safe} has TWO histories. Builds in the wild created
     * version 8 WITHOUT it and added it in 8→9; the migrations were later
     * rewritten so 7→8 adds it and 8→9 is a no-op. An install whose
     * version-8 database came from the old lineage therefore reaches 9, 10
     * and then 10→11 — whose index is ON {@code file_safe} — still without
     * the column, and crashes at open with {@code no such column:
     * file_safe} (reported from a device, 2026-10). So 8→9 adds the column
     * when it is missing (a no-op for the current lineage, which already
     * has it from 7→8), and 10→11 guards the same way before indexing.
     */
    public static final Migration MIGRATION_8_9 = new Migration(8, 9) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            ensureFileSafeColumn(database);
        }
    };

    /** Adds {@code file_safe} unless the table already has it. */
    static void ensureFileSafeColumn(@NonNull SupportSQLiteDatabase database) {
        if (!hasColumn(database, "download", "file_safe")) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_safe' INTEGER NOT NULL DEFAULT 0");
        }
    }

    static boolean hasColumn(@NonNull SupportSQLiteDatabase database, @NonNull String table,
                             @NonNull String column) {
        try (Cursor cursor = database.query("PRAGMA table_info(`" + table + "`)")) {
            int nameIndex = cursor.getColumnIndex("name");
            while (cursor.moveToNext()) {
                if (column.equals(cursor.getString(nameIndex))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Adds the {@code file_thumbnail_unavailable} negative-cache column.
     * Default 0 = unknown / behave as before — the column only flips to 1
     * after every decoder in the Glide chain has failed for a completed
     * file, at which point subsequent paging accesses short-circuit to
     * the static mime icon instead of re-running the failing chain.
     */
    public static final Migration MIGRATION_9_10 = new Migration(9, 10) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_thumbnail_unavailable' INTEGER NOT NULL DEFAULT 0");
        }
    };

    /**
     * Indices for the paging queries. Pre-migration the downloads list
     * fell back to a full table scan on every page request because every
     * paging query filters on file_safe and sorts on file_date /
     * file_status — and the table had no index covering either.
     *
     * Index names follow Room's generated convention
     * ({@code index_<table>_<col>[_<col>...]}) so the schema validator
     * matches the @Entity declaration on first load after the bump.
     *
     * The column guard is load-bearing — see {@link #MIGRATION_8_9}: a
     * database from the old lineage can arrive here without
     * {@code file_safe}, and CREATE INDEX on a missing column is an
     * SQLiteException at open, i.e. a crash loop until app data is cleared.
     */
    public static final Migration MIGRATION_10_11 = new Migration(10, 11) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            ensureFileSafeColumn(database);
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_download_file_safe_file_date` "
                            + "ON `download` (`file_safe`, `file_date`)");
            database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_download_file_safe_file_status` "
                            + "ON `download` (`file_safe`, `file_status`)");
        }
    };

    public static final Migration MIGRATION_11_12 = new Migration(11, 12) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_language' TEXT DEFAULT NULL");
        }
    };

    public static final Migration MIGRATION_12_13 = new Migration(12, 13) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_resolution' TEXT DEFAULT NULL");
        }
    };

    /**
     * A data: URL's payload left in a row from before DataUris kept it out
     * (an inline image saved from the long-press menu, its URL the image):
     * every Intent and Bundle that carries the entity parcels the column, so
     * such a row's own tap and delete crossed Binder's 1 MB buffer and
     * crashed. The URL columns keep the header through the comma, the
     * picture column goes back to the file, which is the picture. A header
     * already there is unchanged.
     */
    /**
     * The first migration to UPDATE download rows since persistent tracking
     * mode: a database that took the documented one-way door backwards (a
     * pre-fix binary opened it, dropping room_table_modification_log but not
     * the persistent triggers that reference it) throws "no such table" on
     * any write — and a migration runs BEFORE Room's onOpen recreates the
     * table, so without this the open fails on every launch where it used to
     * heal. Dropping the orphaned triggers is what a reverting build must do
     * too; Room recreates them at open.
     */
    static void dropOrphanedTrackingTriggers(@NonNull SupportSQLiteDatabase database) {
        try (Cursor cursor = database.query(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'room_table_modification_log'")) {
            if (cursor.moveToFirst()) {
                return;
            }
        }
        for (String event : new String[]{"INSERT", "UPDATE", "DELETE"}) {
            database.execSQL("DROP TRIGGER IF EXISTS `room_table_modification_trigger_download_" + event + "`");
        }
    }

    public static final Migration MIGRATION_13_14 = new Migration(13, 14) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            dropOrphanedTrackingTriggers(database);
            database.execSQL("UPDATE 'download' SET file_url = substr(file_url, 1, instr(file_url, ','))"
                    + " WHERE file_url LIKE 'data:%' AND instr(file_url, ',') > 0");
            database.execSQL("UPDATE 'download' SET file_origin_url = substr(file_origin_url, 1, instr(file_origin_url, ','))"
                    + " WHERE file_origin_url LIKE 'data:%' AND instr(file_origin_url, ',') > 0");
            database.execSQL("UPDATE 'download' SET file_img = file_path WHERE file_img LIKE 'data:%'");
        }
    };

    /** The capture's full title (file_title): the file name is cut to fit,
     *  this column keeps the whole text for search and the Info sheet. */
    public static final Migration MIGRATION_14_15 = new Migration(14, 15) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_title' TEXT DEFAULT NULL");
        }
    };

    /** A live recording (file_recording): only a strategy's onLiveStream sets
     *  it, so a Retry can tell a recording from a file of unknown length. */
    public static final Migration MIGRATION_15_16 = new Migration(15, 16) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_recording' INTEGER NOT NULL DEFAULT 0");
        }
    };

    /** The sound of a download made of two tracks (file_audio_url): a Retry
     *  that knew the video's address only came out silent. */
    public static final Migration MIGRATION_16_17 = new Migration(16, 17) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase database) {
            database.execSQL("ALTER TABLE 'download' ADD COLUMN 'file_audio_url' TEXT DEFAULT NULL");
        }
    };
}
