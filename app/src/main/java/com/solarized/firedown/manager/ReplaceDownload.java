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
 * same video with other options. The running one is deleted only if it still
 * may be when the user has chosen ({@link CaptureMark#canBeReplaced}): one
 * that finished meanwhile, or turned out to be a live stream, is kept and the
 * new one starts beside it. The new one always starts.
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

    private static void remove(Context app, DownloadDataRepository downloads, TaskRepository tasks, OptionEntity.Replaced replaced) {
        int uid = replaced.row();
        DownloadEntity row = downloads.findByIdSync(uid);
        // The very download the card was about, not another under its number.
        if (row == null || !replaced.url().equals(row.getFileUrl())) return;
        LiveProgressStore.Live live = downloads.liveProgress().get(uid);
        DownloadEntity now = LiveProgressStore.effective(row, live);
        CaptureMark mark = CaptureMark.fromRow(now.getFileStatus(), now.getFileProgress(),
                now.getFileIsLive(), 0);
        if (!CaptureMark.canBeReplaced(mark)) return;
        ArrayList<DownloadEntity> gone = new ArrayList<>();
        gone.add(row);
        if (!tasks.requestDelete(app, gone, true)) return;
        long until = SystemClock.uptimeMillis() + MAX_WAIT_MS;
        while (SystemClock.uptimeMillis() < until && downloads.findByIdSync(uid) != null) {
            SystemClock.sleep(POLL_MS);
        }
    }
}
