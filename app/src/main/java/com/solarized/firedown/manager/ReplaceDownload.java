package com.solarized.firedown.manager;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;

import com.solarized.firedown.data.capture.CaptureMark;
import com.solarized.firedown.data.entity.DownloadEntity;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.data.repository.LiveProgressStore;
import com.solarized.firedown.data.repository.TaskRepository;

import java.util.ArrayList;
import java.util.List;

/**
 * "Change" in the Captured sheet: a download just started gives way to the
 * same video with other options. The page's button says "Replace", so the first
 * one goes also when it finished while the user was choosing (a fast
 * connection: kept, it left two files). It must be that very download, by row
 * and URL, and never a live stream, recorded or recording, or one still finishing
 * ({@link CaptureMark#canBeReplaced}): then it is kept and the new one starts
 * beside it. The new one always starts.
 *
 * <p>It waits for the old one to be gone, a moment, so the new file takes its
 * name instead of "name (1)". On a thread of its own: the wait would hold the
 * disk lane the deletion itself lands on.
 */
public final class ReplaceDownload {

    private static final String TAG = "ReplaceDownload";
    static final long MAX_WAIT_MS = 2_500;
    private static final long POLL_MS = 50;

    private ReplaceDownload() {
    }

    public static void start(@NonNull Context context, @NonNull DownloadDataRepository downloads,
                             @NonNull TaskRepository tasks, @NonNull OptionEntity.Replaced replaced,
                             @NonNull List<DownloadRequest> requests) {
        Context app = context.getApplicationContext();
        List<DownloadRequest> next = new ArrayList<>(requests);
        new Thread(() -> {
            try {
                remove(app, downloads, tasks, replaced);
            } catch (RuntimeException e) {
                Log.w(TAG, "the running download stays", e);
            }
            DownloadIntents.start(app, next);
        }, "replace-download").start();
    }

    /** The most a download that has only just started is waited for, to say
     *  whether it is a live stream (YouTube takes up to ten seconds). */
    static final long MAX_UNDECIDED_MS = 20_000;

    private static void remove(Context app, DownloadDataRepository downloads, TaskRepository tasks, OptionEntity.Replaced replaced) {
        int uid = replaced.row();
        long decideBy = SystemClock.uptimeMillis() + MAX_UNDECIDED_MS;
        DownloadEntity row;
        while (true) {
            row = downloads.findByIdSync(uid);
            // The very download the page was about, not another under its number.
            if (row == null || !replaced.url().equals(row.getFileUrl())) return;
            DownloadEntity now = LiveProgressStore.effective(row, downloads.liveProgress().get(uid));
            CaptureMark mark = CaptureMark.fromRow(now.getFileStatus(), now.getFileProgress(),
                    now.getFileIsLive(), 0);
            // A finished live recording can't be had again: the row keeps the flag.
            boolean saved = mark != null && mark.state == CaptureMark.SAVED && !row.getFileIsLive();
            if (saved || CaptureMark.canBeReplaced(mark)) break;
            // It can't say yet what it is; a live stream, one finishing or a
            // failed one never will be replaceable.
            if (!CaptureMark.mayBeReplaced(mark) || SystemClock.uptimeMillis() > decideBy) return;
            SystemClock.sleep(POLL_MS);
        }
        ArrayList<DownloadEntity> gone = new ArrayList<>();
        gone.add(row);
        if (!tasks.requestDelete(app, gone, true)) return;
        long until = SystemClock.uptimeMillis() + MAX_WAIT_MS;
        while (SystemClock.uptimeMillis() < until && downloads.findByIdSync(uid) != null) {
            SystemClock.sleep(POLL_MS);
        }
    }
}
