package com.solarized.firedown.sync;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.hilt.work.HiltWorker;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.data.repository.WebBookmarkDataRepository;
import com.solarized.firedown.sync.crypto.SyncIdentity;

import java.io.IOException;
import java.util.concurrent.locks.ReentrantLock;

import dagger.assisted.Assisted;
import dagger.assisted.AssistedInject;

/**
 * Runs one bookmark sync pass (mirrors {@code UpdateWorker}). Loads the recovery
 * code from {@link SyncSecrets}, derives the identity, and runs {@link SyncEngine}
 * against the backup place. No bookmark/key/credential data is ever logged.
 */
@HiltWorker
public class SyncWorker extends Worker {

    private static final String TAG = "SyncWorker";
    /** Tries of one run before the failure is shown. */
    private static final int MAX_RETRIES = 5;
    /** Held for one pass, and while {@link SyncManager} deletes the files. */
    static final ReentrantLock RUNNING = new ReentrantLock();

    private final Context mContext;
    private final WebBookmarkDataRepository mRepo;
    private final SharedPreferences mPrefs;

    @AssistedInject
    public SyncWorker(
            @Assisted @NonNull Context context,
            @Assisted @NonNull WorkerParameters params,
            WebBookmarkDataRepository repo,
            SharedPreferences prefs) {
        super(context, params);
        this.mContext = context;
        this.mRepo = repo;
        this.mPrefs = prefs;
    }

    @NonNull
    @Override
    public Result doWork() {
        if (!mPrefs.getBoolean(Preferences.SYNC_ENABLED, false)) {
            return Result.success();
        }
        SyncSecrets secrets = new SyncSecrets(mContext);
        byte[] code = secrets.load();
        if (code == null) {
            // Enabled but no code — nothing to do (e.g. mid sign-out).
            return Result.success();
        }

        SyncIdentity identity;
        try {
            identity = SyncIdentity.fromCode(code);
        } finally {
            SyncSecrets.wipe(code);
        }

        BackupStore store = BackupStores.open(mContext, mPrefs);
        if (!store.isConfigured()) {
            return failed(new IOException("the backup place cannot be read"));
        }
        // A change and the periodic run can meet; two first passes at once
        // would each create our file.
        if (!RUNNING.tryLock()) {
            return Result.retry();
        }
        try {
            new SyncEngine(mRepo::update, store, identity, SyncManager.deviceId(mContext))
                    .run(System.currentTimeMillis(), this::isStopped);
        } catch (BackupStore.UnreachableException | BackupStore.FullException e) {
            // The user must act first; the next change or the periodic run
            // tries again.
            return failed(e);
        } catch (IOException | RuntimeException e) {
            if (isStopped() || getRunAttemptCount() < MAX_RETRIES) {
                return Result.retry();
            }
            return failed(e);
        } finally {
            RUNNING.unlock();
        }
        mPrefs.edit()
                .putLong(Preferences.SYNC_LAST_SYNCED_AT, System.currentTimeMillis())
                .putBoolean(Preferences.SYNC_LAST_ERROR, false)
                .apply();
        return Result.success();
    }

    /** Succeeded as work, so the periodic run goes on; the error is what the
     *  Bookmarks screen shows. */
    private Result failed(Exception e) {
        if (BuildConfig.DEBUG) {
            Log.w(TAG, "bookmarks not synced", e);
        }
        mPrefs.edit().putBoolean(Preferences.SYNC_LAST_ERROR, true).apply();
        return Result.success();
    }
}
