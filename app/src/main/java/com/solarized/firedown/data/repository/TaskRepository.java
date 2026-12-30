package com.solarized.firedown.data.repository;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.solarized.firedown.data.DownloadProgress;
import com.solarized.firedown.data.SingleLiveEvent;
import com.solarized.firedown.data.TaskEvent;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.manager.RunnableManager;
import com.solarized.firedown.manager.ItemLists;
import com.solarized.firedown.manager.ServiceActions;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.IntentActions;
import com.solarized.firedown.Keys;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import javax.inject.Inject;
import javax.inject.Singleton;

@Singleton
public class TaskRepository {

    private static final String TAG = TaskRepository.class.getSimpleName();

    /**
     * Active+queued count of regular (non-vault) downloads. Surfaced as
     * the bottom-bar badge for {@code HomeFragment} and the regular-mode
     * {@code BrowserFragment} — keeping vault downloads out of this
     * count so an incognito-tab download doesn't advertise itself in
     * the regular browsing chrome (privacy + matches what the user
     * expects when they're on a regular page).
     */
    private final MutableLiveData<Integer> mRegularCount = new MutableLiveData<>(0);

    /** Active+queued count of vault (incognito-tab / save-to-vault)
     *  downloads. Surfaced as the bottom-bar badge for the
     *  incognito-mode {@code BrowserFragment}. */
    private final MutableLiveData<Integer> mSafeCount = new MutableLiveData<>(0);

    /**
     * The bottom bar's Downloads line, per browsing mode (the same split as
     * the counts): the whole group's progress, "running, total unknown", or
     * nothing. Posted by the download engine only when it changes.
     */
    private final MutableLiveData<DownloadProgress> mRegularProgress =
            new MutableLiveData<>(DownloadProgress.NONE);
    private final MutableLiveData<DownloadProgress> mSafeProgress =
            new MutableLiveData<>(DownloadProgress.NONE);
    /**
     * Last values posted. Written by the engine's thread and, to end a
     * finished mark, by the main thread: under {@link #mProgressLock}.
     */
    private final Object mProgressLock = new Object();
    private DownloadProgress mLastRegularProgress = DownloadProgress.NONE;
    private DownloadProgress mLastSafeProgress = DownloadProgress.NONE;
    /** How long the Downloads button stays coral after a group finishes (Chrome's minute). */
    private static final long FINISHED_SHOWN_MS = 60_000L;
    private final Runnable mEndRegularFinished = () -> endFinished(false);
    private final Runnable mEndSafeFinished = () -> endFinished(true);

    /**
     * One-shot task events (Started / Progress / Finished / Deleted / Error
     * / Cancelled). A {@link SingleLiveEvent} rather than a plain
     * MutableLiveData so the value is consumed once and NOT replayed to a
     * re-subscribing observer — otherwise navigating away from the downloads
     * list and back (e.g. opening the frame grabber / GIF maker, or a
     * rotation) would re-deliver the last event and, say, re-show the
     * "files deleted" snackbar.
     */
    private final SingleLiveEvent<TaskEvent> mObservableEvent = new SingleLiveEvent<>();

    @Inject
    public TaskRepository() {}

    // --- Count ---

    public LiveData<Integer> getRegularCount() {
        return mRegularCount;
    }

    public LiveData<Integer> getSafeCount() {
        return mSafeCount;
    }

    /**
     * Update both regular and vault counts in a single call so observers
     * downstream see a consistent snapshot. {@link RunnableManager}
     * walks its active+queue task lists and bucket-counts by
     * {@link com.solarized.firedown.manager.DownloadTask#isFileSafe()}.
     */
    public void updateCount(int regular, int safe) {
        mRegularCount.postValue(regular);
        mSafeCount.postValue(safe);
    }

    public LiveData<DownloadProgress> getRegularProgress() {
        return mRegularProgress;
    }

    public LiveData<DownloadProgress> getSafeProgress() {
        return mSafeProgress;
    }

    /**
     * Both modes' lines at once, from the download engine's thread. A value
     * equal to the last one posted is dropped, and idle does not replace a
     * finished mark ({@link DownloadProgress#next}). postValue keeps only the
     * newest of quick changes, which is right for a progress line (a stale
     * percent is never worth showing).
     */
    public void updateProgress(DownloadProgress regular, DownloadProgress safe) {
        synchronized (mProgressLock) {
            regular = DownloadProgress.next(mLastRegularProgress, regular);
            if (!regular.equals(mLastRegularProgress)) {
                mLastRegularProgress = regular;
                mRegularProgress.postValue(regular);
                timeFinished(mEndRegularFinished, regular);
            }
            safe = DownloadProgress.next(mLastSafeProgress, safe);
            if (!safe.equals(mLastSafeProgress)) {
                mLastSafeProgress = safe;
                mSafeProgress.postValue(safe);
                timeFinished(mEndSafeFinished, safe);
            }
        }
    }

    /**
     * Downloads (or the Safe Folder, {@code safe}) is on screen: a finished
     * mark has said what it had to say. Main thread.
     */
    public void markDownloadsSeen(boolean safe) {
        endFinished(safe);
    }

    private void timeFinished(Runnable end, DownloadProgress shown) {
        mMainHandler.removeCallbacks(end);
        if (shown.isFinished()) {
            mMainHandler.postDelayed(end, FINISHED_SHOWN_MS);
        }
    }

    private void endFinished(boolean safe) {
        synchronized (mProgressLock) {
            if (safe) {
                if (mLastSafeProgress.isFinished()) {
                    mLastSafeProgress = DownloadProgress.NONE;
                    mSafeProgress.postValue(DownloadProgress.NONE);
                }
                mMainHandler.removeCallbacks(mEndSafeFinished);
            } else {
                if (mLastRegularProgress.isFinished()) {
                    mLastRegularProgress = DownloadProgress.NONE;
                    mRegularProgress.postValue(DownloadProgress.NONE);
                }
                mMainHandler.removeCallbacks(mEndRegularFinished);
            }
        }
    }

    // --- Type-safe events (new) ---

    public LiveData<TaskEvent> getObservableEvent() {
        return mObservableEvent;
    }

    /* Each event is its own message to the main thread. postValue keeps
     * only the newest value until main runs, so a Started followed by a
     * Progress while main was busy reached the UI as the Progress alone
     * (no bottom bar, no Cancel), and a task's Finished followed by the
     * next task's Started lost the first result. */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    public void sendEvent(TaskEvent event) {
        mMainHandler.post(() -> {
            mObservableEvent.setValue(event);
            trackRunningTask(event);
        });
    }

    // --- The task running now (sticky) ---

    /**
     * What TaskManager is running and how far it got. Unlike the events, a
     * screen that comes up mid-task reads it: the events reach one observer
     * once, so a Downloads screen opened after a task started (the app left
     * and reopened, another activity on top) never saw Started, showed no
     * bar, and its next start was refused with "another task is running".
     */
    public static final class RunningTask {
        private final long id;
        private final ServiceActions action;
        private final int percent;

        RunningTask(long id, ServiceActions action, int percent) {
            this.id = id;
            this.action = action;
            this.percent = percent;
        }

        /** Changes per task, never per progress step. */
        public long getId() {
            return id;
        }

        public ServiceActions getAction() {
            return action;
        }

        public int getPercent() {
            return percent;
        }
    }

    private final MutableLiveData<RunningTask> mRunningTask = new MutableLiveData<>(null);
    /* Main thread only, like every write to mRunningTask. */
    private long mRunningTaskSeq;

    public LiveData<RunningTask> getRunningTask() {
        return mRunningTask;
    }

    /* Runs after the event itself, so a screen handles a task's Finished
     * before it sees the task gone. Only the task's own events move it: the
     * Cancelled the browser sends when Downloads closes is not the task's. */
    private void trackRunningTask(TaskEvent event) {
        if (event instanceof TaskEvent.Started started) {
            mRunningTask.setValue(new RunningTask(++mRunningTaskSeq, started.getAction(), 0));
        } else if (event instanceof TaskEvent.Progress progress) {
            RunningTask current = mRunningTask.getValue();
            if (current != null && current.getPercent() != progress.getPercent()) {
                mRunningTask.setValue(new RunningTask(current.getId(), current.getAction(),
                        progress.getPercent()));
            }
        } else if (event instanceof TaskEvent.Finished) {
            mRunningTask.setValue(null);
        }
    }

    // --- Media/vault task in flight (TaskManager) ---

    /**
     * Tasks TaskManager has accepted and not finished. Kept here, not on a
     * fragment, so every screen and a recreated view see the same answer:
     * the fragments' own "operation active" flag dies with the view.
     */
    private final AtomicInteger mTasksInFlight = new AtomicInteger();

    public void onTaskQueued() {
        mTasksInFlight.incrementAndGet();
    }

    public void onTaskEnded() {
        mTasksInFlight.updateAndGet(n -> Math.max(0, n - 1));
        // Behind the task's own events on the main thread. A task that ends
        // without a Finished (an early return, an exception) still clears it.
        mMainHandler.post(() -> mRunningTask.setValue(null));
    }

    /** True while a GIF, audio, frame, archive or vault task runs or waits. */
    public boolean isTaskInFlight() {
        return mTasksInFlight.get() > 0;
    }


    // --- Delete action (moved from DeleteDownloadsDialogFragment) ---

    /**
     * Starts the delete operation via RunnableManager service.
     * This keeps the service-start logic in the repository layer
     * so fragments/dialogs don't need direct access to the Service class.
     *
     * @return false when Android refused the start (the app in the
     *     background, Android 8+); nothing was deleted then
     */
    public boolean requestDelete(Context context, ArrayList<DownloadEntity> entities) {
        return requestDelete(context, entities, false);
    }

    /** @param quiet no "deleted" message: another download takes its place */
    public boolean requestDelete(Context context, ArrayList<DownloadEntity> entities, boolean quiet) {
        if (entities == null || entities.isEmpty())
            return true;
        Intent intent = new Intent(context, RunnableManager.class);
        ItemLists.put(intent, entities);
        intent.setAction(IntentActions.DOWNLOAD_DELETE);
        intent.putExtra(Keys.QUIET, quiet);
        try {
            context.startService(intent);
            return true;
        } catch (IllegalStateException e) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "requestDelete: start refused", e);
            }
            return false;
        }
    }

}