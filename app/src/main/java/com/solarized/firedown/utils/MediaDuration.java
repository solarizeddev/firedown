package com.solarized.firedown.utils;

import android.media.MediaMetadataRetriever;

import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

/**
 * A local file's length, from the platform's reader: what a recording
 * sealed outside its task (a Retry, a restart after a kill) gets in place of
 * the duration its task would have probed at the end.
 */
public final class MediaDuration {

    private MediaDuration() {
    }

    /** Microseconds, or 0 when the platform cannot read the file. */
    @WorkerThread
    public static long ofFileUs(@Nullable String path) {
        if (path == null) {
            return 0;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(path);
            String ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (ms == null) {
                return 0;
            }
            long value = Long.parseLong(ms.trim());
            return value > 0 ? value * 1000 : 0;
        } catch (RuntimeException e) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // nothing to free
            }
        }
    }
}
