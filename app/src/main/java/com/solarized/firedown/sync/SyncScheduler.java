package com.solarized.firedown.sync;

import android.content.Context;

import androidx.lifecycle.LiveData;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.inject.Inject;

import dagger.hilt.android.qualifiers.ApplicationContext;

/**
 * WorkManager scheduling for bookmark sync — mirrors {@code UpdateScheduler}.
 * A periodic job keeps devices converged; a one-time job runs an immediate sync
 * (change-triggered). Both carry the backup place's constraints: a connection
 * for a server, none for a folder.
 */
public class SyncScheduler {

    private static final String PERIODIC = "bookmarks_sync_periodic";
    private static final String ONESHOT = "bookmarks_sync_oneshot";
    /** Shared tag on BOTH the periodic and one-shot work, so the UI can observe
     *  "is a sync running right now?" across either via one tag query. */
    private static final String SYNC_TAG = "bookmarks_sync";
    private static final long CHANGE_DELAY_SECONDS = 8;

    private final Context context;

    @Inject
    public SyncScheduler(@ApplicationContext Context context) {
        this.context = context;
    }

    /** Periodic convergence sync (every ~6h). UPDATE keeps the running period
     *  and takes a new place's constraints. */
    public void schedulePeriodic() {
        PeriodicWorkRequest req = new PeriodicWorkRequest.Builder(
                SyncWorker.class, 6, TimeUnit.HOURS)
                .setConstraints(BackupStores.transferConstraints(context))
                .addTag(PERIODIC)
                .addTag(SYNC_TAG)
                .build();
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req);
    }

    /**
     * Runs a sync as soon as the place allows. REPLACE so a newer change
     * supersedes an already-queued one rather than stacking.
     */
    public UUID syncNow() {
        return enqueueOnce(0);
    }

    /**
     * {@link #syncNow} a few seconds from now: each change starts the wait
     * again, so a burst is one pass. The wait is WorkManager's, not a timer of
     * ours, so a change is sent though the app is killed right after it.
     */
    public void syncSoon() {
        enqueueOnce(CHANGE_DELAY_SECONDS);
    }

    private UUID enqueueOnce(long delaySeconds) {
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setConstraints(BackupStores.transferConstraints(context))
                .addTag(ONESHOT)
                .addTag(SYNC_TAG)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                ONESHOT, ExistingWorkPolicy.REPLACE, req);
        return req.getId();
    }

    /** LiveData of all sync work (periodic + one-shot) by the shared tag — used
     *  by the toolbar indicator to detect a running sync. */
    public LiveData<List<WorkInfo>> observeWork() {
        return WorkManager.getInstance(context).getWorkInfosByTagLiveData(SYNC_TAG);
    }

    /** Cancels all sync work (sign-out / disable). */
    public void cancel() {
        WorkManager wm = WorkManager.getInstance(context);
        wm.cancelUniqueWork(PERIODIC);
        wm.cancelUniqueWork(ONESHOT);
    }
}
