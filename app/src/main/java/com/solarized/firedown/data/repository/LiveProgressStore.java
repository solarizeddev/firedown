package com.solarized.firedown.data.repository;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.solarized.firedown.data.Download;
import com.solarized.firedown.data.entity.DownloadEntity;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A running download's progress, in memory.
 *
 * <p>A download used to write its whole row on every progress tick (every
 * 1.5 s each, {@code DownloadTask.onProgress} → {@code repository.add}), and
 * every write rebuilt the Downloads list's index and its header totals: with
 * five downloads over a 2,000-row library the app sat at ~35–73 % of a core
 * while the list was open (DownloadsScaleStressTest, Galaxy A42). Now a tick
 * only updates this store; the row is still written on every STATE change
 * (start, path resolved, live flag, "Finishing…", finish, error, stop) and
 * as a checkpoint every {@link #CHECKPOINT_MS}, so a process death leaves a
 * sane row (startup seals it, and Retry resumes from the file, not from the
 * row). Readers overlay it on PROGRESS rows ({@link #effective}).
 *
 * <p>An entry is removed a moment after the download's terminal write
 * ({@link #removeLater}), so a row never shows an older, stored percentage
 * in between.
 */
public final class LiveProgressStore {

    /** A download quiet for this long still gets its row written. */
    public static final long CHECKPOINT_MS = 30_000L;

    /** What a running download has reached. */
    public static final class Live {
        public final int percent;
        public final long bytes;
        public final boolean live;

        public Live(int percent, long bytes, boolean live) {
            this.percent = percent;
            this.bytes = bytes;
            this.live = live;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Live l && l.percent == percent && l.bytes == bytes && l.live == live;
        }

        @Override
        public int hashCode() {
            return Objects.hash(percent, bytes, live);
        }
    }

    private final ConcurrentHashMap<Integer, Live> mLive = new ConcurrentHashMap<>();
    private final AtomicLong mVersion = new AtomicLong();
    /** Bumped on every change; observers re-read the entries they show
     *  (postValue coalesces a burst into one delivery). */
    private final MutableLiveData<Long> mChanges = new MutableLiveData<>(0L);

    public void put(int uid, @NonNull Live value) {
        Live old = mLive.put(uid, value);
        if (!value.equals(old)) mChanges.postValue(mVersion.incrementAndGet());
    }

    public void remove(int uid) {
        if (mLive.remove(uid) != null) mChanges.postValue(mVersion.incrementAndGet());
    }

    /** How long a finished download's entry outlives its terminal write. */
    static final long REMOVE_AFTER_MS = 2_000L;
    private static final java.util.concurrent.ScheduledExecutorService LATER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "live-progress");
                t.setDaemon(true);
                return t;
            });

    /**
     * Removes the entry {@link #REMOVE_AFTER_MS} from now, and only if it is
     * still the very object the task left — compared by IDENTITY: a retry
     * whose first report equals the failed run's last one (same percent,
     * bytes, flag) puts an EQUAL value, and {@code remove(key, value)} (which
     * uses equals) removed the retry's entry.  A retry that already put a new
     * one keeps it. Not at once: when the terminal row lands, a reader can still hold
     * the previous PROGRESS row (Room delivers it a moment later; the list
     * may also defer a generation), and with no entry that row would show its
     * older stored percentage — the Captured sheet's ring dropped to it.
     * Readers ignore an entry once the row is no longer PROGRESS, so a
     * lingering one is harmless.
     */
    public void removeLater(int uid) {
        Live left = mLive.get(uid);
        if (left == null) return;
        LATER.schedule(() -> {
            boolean[] removed = {false};
            mLive.computeIfPresent(uid, (k, v) -> {
                if (v != left) return v;
                removed[0] = true;
                return null;
            });
            if (removed[0]) mChanges.postValue(mVersion.incrementAndGet());
        }, REMOVE_AFTER_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Nullable
    public Live get(int uid) {
        return mLive.get(uid);
    }

    public boolean isEmpty() {
        return mLive.isEmpty();
    }

    @NonNull
    public LiveData<Long> changes() {
        return mChanges;
    }

    /**
     * The row as a reader should show it: a PROGRESS row with a live entry
     * takes the entry's percentage, size and live flag — unless the row says
     * "Finishing…" ({@link Download#PROCESSING_PROGRESS}, a state write, which
     * wins over the last tick). Any other row, or no entry: the row itself.
     * Returns {@code row} unchanged, or a copy.
     */
    @NonNull
    public static DownloadEntity effective(@NonNull DownloadEntity row, @Nullable Live live) {
        if (live == null || row.getFileStatus() != Download.PROGRESS
                || row.getFileProgress() == Download.PROCESSING_PROGRESS) {
            return row;
        }
        if (row.getFileProgress() == live.percent && row.getFileSize() == live.bytes
                && row.getFileIsLive() == live.live) {
            return row;
        }
        DownloadEntity shown = new DownloadEntity(row);
        shown.setFileProgress(live.percent);
        if (live.bytes > 0) shown.setFileSize(live.bytes);
        shown.setFilelive(live.live);
        return shown;
    }
}
