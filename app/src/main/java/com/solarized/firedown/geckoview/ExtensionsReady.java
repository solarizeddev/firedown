package com.solarized.firedown.geckoview;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.solarized.firedown.BuildConfig;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Opens the first browser window of a process only once the extensions have
 * started.
 *
 * <p>Gecko holds a request for an extension that has started and is not running
 * yet, but not one sent before it started (Mozilla bug 1653237, open). Opening a
 * window takes Gecko's main thread for more than a second, and extensions whose
 * start was not done by then came after it, together with the page: the capture
 * extension never saw the document of a link that started the app, and a post on
 * X was "X video". With the window second they are up within 0.2 to 0.7 s, and
 * the page loads when it did before (A53: 3.7 s either way). Waiting with the
 * load instead, the window already open, costs a second and more.
 *
 * <p>An extension's start is reported by {@code AddonManagerDelegate.onReady}.
 * Opens when every enabled extension reported, or after {@link #CAP_MS}, and
 * stays open for the life of the process. Main thread only.
 */
public final class ExtensionsReady {

    private static final String TAG = "ExtensionsReady";

    /** An extension that never starts must not cost more than this, once. */
    static final long CAP_MS = 1_500;

    @VisibleForTesting
    interface Clock {
        void after(long ms, @NonNull Runnable r);
    }

    public static final ExtensionsReady SHARED =
            new ExtensionsReady((ms, r) -> new Handler(Looper.getMainLooper()).postDelayed(r, ms));

    private final Clock mClock;
    private final Set<String> mReady = new HashSet<>();
    private final List<Runnable> mHeld = new ArrayList<>();
    /** The enabled extensions; null until Gecko listed them. */
    @Nullable private Set<String> mExpected;
    private boolean mOpen;
    private long mHeldAt;

    @VisibleForTesting
    ExtensionsReady(@NonNull Clock clock) {
        mClock = clock;
    }

    /** Whether {@link #run} would run at once. */
    public boolean isOpen() {
        return mOpen;
    }

    /** Runs {@code open} now, or as soon as the extensions are up, in the order asked. */
    public void run(@NonNull Runnable open) {
        if (mOpen) {
            open.run();
            return;
        }
        if (mHeld.isEmpty()) {
            mHeldAt = uptime();
            mClock.after(CAP_MS, () -> open("cap"));
        }
        mHeld.add(open);
    }

    /** The enabled extensions of this profile. */
    public void expect(@NonNull Collection<String> ids) {
        mExpected = new HashSet<>(ids);
        check();
    }

    /** {@code onReady} of one extension. */
    public void ready(@NonNull String id) {
        mReady.add(id);
        check();
    }

    private void check() {
        if (mExpected != null && mReady.containsAll(mExpected)) {
            open("ready");
        }
    }

    private void open(@NonNull String why) {
        if (mOpen) {
            return;
        }
        mOpen = true;
        if (BuildConfig.DEBUG) {
            Log.d(TAG, why + ", first window held " + (mHeld.isEmpty() ? 0 : uptime() - mHeldAt) + " ms, ready="
                    + mReady + " expected=" + mExpected);
        }
        List<Runnable> held = new ArrayList<>(mHeld);
        mHeld.clear();
        for (Runnable r : held) {
            r.run();
        }
    }

    private static long uptime() {
        return SystemClock.uptimeMillis();
    }
}
