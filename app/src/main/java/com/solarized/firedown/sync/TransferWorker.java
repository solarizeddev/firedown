package com.solarized.firedown.sync;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.ListenableWorker;
import androidx.work.WorkerParameters;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;

import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * A backup or a restore: one of each at a time. WorkManager runs four workers
 * side by side, and each holds two or three 8 MiB chunks, so a few selected
 * files could take most of a small phone's heap; a backup that has its turn
 * also finds what the one before it stored, so the same file is never stored
 * twice. The ones waiting hold the foreground service too: without it Android
 * ends a job after ten minutes.
 */
abstract class TransferWorker extends ListenableWorker {

    /** What a stopped transfer gets to end by itself. */
    private static final long STOP_GRACE_MS = 30_000;

    /**
     * One thread, in the order the work came in. A cloud app that never answers
     * can hold it for good, stopped or not; {@link #leave} then goes on with the
     * waiting ones on a new thread.
     */
    static final class Lane {

        private final String name;
        private ThreadPoolExecutor pool;

        Lane(String name) {
            this.name = name;
            this.pool = newPool();
        }

        private ThreadPoolExecutor newPool() {
            ThreadPoolExecutor lane = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(), r -> new Thread(r, name));
            lane.allowCoreThreadTimeOut(true);
            return lane;
        }

        synchronized void execute(Runnable work) {
            pool.execute(work);
        }

        synchronized Object current() {
            return pool;
        }

        /** {@code stuck} is the {@link #current} its work ran on. */
        synchronized void leave(Object stuck) {
            if (pool != stuck) {
                return; // left already
            }
            List<Runnable> waiting = pool.shutdownNow();
            pool = newPool();
            waiting.forEach(pool::execute);
        }
    }

    /** The lane's pool this transfer runs on; null until its turn. */
    private volatile Object mRunningOn;
    private final SettableFuture<Result> mResult = SettableFuture.create();
    private final Handler mMain = new Handler(Looper.getMainLooper());

    TransferWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    abstract Lane lane();

    /** The notification shown while this transfer runs or waits. */
    @NonNull
    abstract ForegroundInfo waitingInfo();

    /** The transfer, on {@link #lane()}. */
    @NonNull
    abstract Result doWork();

    @NonNull
    @Override
    public final ListenableFuture<Result> startWork() {
        try {
            setForegroundAsync(waitingInfo());
        } catch (RuntimeException ignored) {
            // Refused: it runs in the background.
        }
        lane().execute(() -> {
            // Stopped while it waited: WorkManager has its answer already.
            if (isStopped()) {
                mResult.set(Result.failure());
                return;
            }
            mRunningOn = lane().current();
            try {
                mResult.set(doWork());
            } catch (Throwable t) {
                mResult.setException(t);
            }
        });
        return mResult;
    }

    @Override
    public void onStopped() {
        super.onStopped();
        mMain.postDelayed(() -> {
            Object on = mRunningOn;
            if (on != null && !mResult.isDone()) {
                lane().leave(on);
            }
        }, STOP_GRACE_MS);
    }
}
