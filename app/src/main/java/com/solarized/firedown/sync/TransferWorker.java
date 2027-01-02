package com.solarized.firedown.sync;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.ListenableWorker;
import androidx.work.WorkerParameters;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;

import java.util.concurrent.Executor;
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

    /** One thread, in the order the work came in. */
    static Executor newLane(String name) {
        ThreadPoolExecutor lane = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), r -> new Thread(r, name));
        lane.allowCoreThreadTimeOut(true);
        return lane;
    }

    TransferWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    abstract Executor lane();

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
        SettableFuture<Result> result = SettableFuture.create();
        lane().execute(() -> {
            // Stopped while it waited: WorkManager has its answer already.
            if (isStopped()) {
                result.set(Result.failure());
                return;
            }
            try {
                result.set(doWork());
            } catch (Throwable t) {
                result.setException(t);
            }
        });
        return result;
    }
}
