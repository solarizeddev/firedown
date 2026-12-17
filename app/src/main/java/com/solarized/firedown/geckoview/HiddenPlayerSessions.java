package com.solarized.firedown.geckoview;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.sabr.HiddenPlayerPool;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.MediaSession;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The GeckoView side of {@link HiddenPlayerPool}: hidden YouTube watch pages
 * whose own player hands a download its stream session.
 *
 * <p>Each page is a {@link GeckoSession} built like the token session
 * ({@link PoTokenGenerator}): the extension delegates attached, a window of
 * the screen's size ({@link HiddenSessionDisplay}), active, media not
 * suspended. A page knows it is one by asking ({@code pool-hello}, a native
 * message from the YouTube extension's content script): Java recognises the
 * SESSION the message came from, so a redirect (consent, www → m.) cannot
 * lose the mark. The {@code fdh} parameter the URL also carries lets the
 * background map the tab before its first request.</p>
 *
 * <p>Everything here runs on the main thread, which is the pool's thread.
 * The pool is the only one that opens and closes; this class only does what
 * it is told and reports deaths ({@code onKill}/{@code onCrash}).</p>
 */
public final class HiddenPlayerSessions implements HiddenPlayerPool.Opener {

    private static final String TAG = "HiddenPlayers";
    private static final long SWEEP_MS = 5_000;
    /** The watch page the pool loads; a parameter YouTube ignores names the
     *  lease (a fragment would not do: the mobile site keeps its own overlay
     *  state in the fragment, and its player did not start with one). */
    static final String WATCH_URL = "https://m.youtube.com/watch?v=%s&fdh=%s";

    private final GeckoRuntime runtime;
    private final Consumer<GeckoSession> sessionRegistrar;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HiddenPlayerPool pool;

    // Main-thread state.
    private final Map<GeckoSession, String> leaseBySession = new HashMap<>();
    private final Map<String, GeckoSession> sessionByLease = new HashMap<>();
    private final Map<String, String> videoByLease = new HashMap<>();
    /** Extension tab ids of the pages, so their captures stay out of the user's list. */
    private final Map<String, Integer> tabByLease = new HashMap<>();
    private final Set<Integer> hiddenTabs = new HashSet<>();
    /** Tabs of pages already closed: a capture still on its way is dropped too
     *  (tab ids are not reused). Bounded, oldest out. */
    private final java.util.LinkedHashSet<Integer> closedTabs = new java.util.LinkedHashSet<>();
    private static final int CLOSED_TABS_MAX = 64;
    private boolean sweeping;

    HiddenPlayerSessions(@NonNull GeckoRuntime runtime, @NonNull Consumer<GeckoSession> sessionRegistrar) {
        this.runtime = runtime;
        this.sessionRegistrar = sessionRegistrar;
        this.pool = new HiddenPlayerPool(this, main::post, SystemClock::elapsedRealtime);
        com.solarized.firedown.data.repository.IncognitoStateRepository.sOnAllPrivateClosed =
                () -> pool.closePrivate("private tabs closed");
        if (BuildConfig.DEBUG) {
            try {
                Class.forName("com.solarized.firedown.leakcheck.HiddenPlayersLeakCheck")
                        .getField("sPlayers").set(null, this);
            } catch (ReflectiveOperationException ignored) {
                // release build: no leak-check receiver
            }
        }
    }

    @NonNull
    public HiddenPlayerPool pool() {
        return pool;
    }

    // ---- HiddenPlayerPool.Opener (main thread) ----

    @UiThread
    @Override
    public Object open(String leaseId, String videoId, boolean privateMode) throws Exception {
        GeckoSessionSettings settings = new GeckoSessionSettings.Builder()
                .usePrivateMode(privateMode)
                .suspendMediaWhenInactive(false)
                .allowJavascript(true)
                .build();
        GeckoSession session = new GeckoSession(settings);
        // Known before anything can report on it (a kill during open()).
        leaseBySession.put(session, leaseId);
        sessionByLease.put(leaseId, session);
        videoByLease.put(leaseId, videoId);
        boolean opened = false;
        try {
            session.setContentDelegate(new GeckoSession.ContentDelegate() {
                @Override
                public void onKill(@NonNull GeckoSession s) {
                    died(s, "killed");
                }

                @Override
                public void onCrash(@NonNull GeckoSession s) {
                    died(s, "crashed");
                }
            });
            // The player must start by itself. A session with no delegate
            // refuses autoplay, and its player then buffers and never plays.
            // Autoplay is answered exactly as the user's tabs answer it
            // (GeckoComponents: ALLOW): Gecko stores answers per site, so a
            // different answer here would change the user's own YouTube tabs.
            // Silence is the page's media muted (content.js) and the media
            // session muted (below), never a refused permission. Everything
            // else a page can ask for is refused, as the user never sees it.
            session.setPermissionDelegate(new GeckoSession.PermissionDelegate() {
                @Override
                public GeckoResult<Integer> onContentPermissionRequest(
                        @NonNull GeckoSession s, @NonNull ContentPermission perm) {
                    boolean autoplay = perm.permission == PERMISSION_AUTOPLAY_INAUDIBLE
                            || perm.permission == PERMISSION_AUTOPLAY_AUDIBLE;
                    return GeckoResult.fromValue(autoplay
                            ? ContentPermission.VALUE_ALLOW
                            : ContentPermission.VALUE_PROMPT);
                }
            });
            session.setMediaSessionDelegate(new MediaSession.Delegate() {
                @Override
                public void onActivated(@NonNull GeckoSession s, @NonNull MediaSession mediaSession) {
                    mediaSession.muteAudio(true);
                }
            });
            sessionRegistrar.accept(session);
            session.open(runtime);
            opened = true;
            // With no window the page reads 0x0 and its player may never
            // start: a page that could not get one is not opened at all.
            if (!HiddenSessionDisplay.attach(session)) {
                throw new IllegalStateException("no display for the hidden page");
            }
            session.setActive(true);
            session.loadUri(String.format(WATCH_URL, videoId, leaseId));
            if (BuildConfig.DEBUG) Log.d(TAG, "opened " + leaseId + " for " + videoId + (privateMode ? " (private)" : ""));
            scheduleSweep();
            return session;
        } catch (Exception e) {
            forget(session);
            if (opened) {
                closeQuietly(session);
            }
            throw e;
        }
    }

    @UiThread
    @Override
    public void close(Object handle) {
        if (!(handle instanceof GeckoSession)) return;
        GeckoSession session = (GeckoSession) handle;
        String lease = forget(session);
        closeQuietly(session);
        if (BuildConfig.DEBUG) Log.d(TAG, "closed " + lease);
    }

    // ---- extension messages (main thread) ----

    /**
     * {@code pool-hello} from a content script: the lease and video when the
     * sender is a pool page, else null (the page is an ordinary tab).
     */
    @Nullable
    public String onHello(@Nullable GeckoSession sender) {
        String lease = sender == null ? null : leaseBySession.get(sender);
        if (lease == null) return null;
        pool.onHello(lease);
        return lease + "|" + videoByLease.get(lease);
    }

    /** The background mapped a pool page to its extension tab id. */
    public void onHiddenTab(@NonNull String leaseId, int tabId) {
        if (!sessionByLease.containsKey(leaseId) || tabId < 0) return;
        Integer old = tabByLease.put(leaseId, tabId);
        if (old != null) hiddenTabs.remove(old);
        hiddenTabs.add(tabId);
    }

    /** True for a capture from a pool page: it never reaches the user's list. */
    public boolean isHiddenTab(int tabId) {
        return hiddenTabs.contains(tabId) || closedTabs.contains(tabId);
    }

    /** The page's player handed over its session. */
    public void onPlayerSession(@NonNull JSONObject json) {
        String lease = json.optString("leaseId", "");
        Map<Integer, String[]> formats = new HashMap<>();
        JSONArray arr = json.optJSONArray("formats");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject f = arr.optJSONObject(i);
                if (f == null || !f.has("itag")) continue;
                formats.put(f.optInt("itag"), new String[]{
                        f.optString("lastModified", ""), f.optString("xtags", "")});
            }
        }
        pool.onSession(lease, new HiddenPlayerPool.PlayerSession(
                json.optString("videoId", ""),
                json.optString("url", ""),
                json.optString("ustreamerConfig", ""),
                json.optString("clientVersion", ""),
                json.optString("visitorData", ""),
                json.optString("token", ""),
                formats,
                json.optBoolean("live", false)));
    }

    /** The page reported that no session will come (and why). */
    public void onPlayerSessionFailed(@NonNull String leaseId, @NonNull String reason) {
        pool.onFailed(leaseId, reason);
    }

    // ---- internals (main thread) ----

    private void died(GeckoSession s, String how) {
        String lease = leaseBySession.get(s);
        if (lease != null) {
            if (BuildConfig.DEBUG) Log.w(TAG, "page " + how + ": " + lease);
            pool.onPageDied(lease);
        }
    }

    /** Drops every record of the session; returns its lease. */
    private String forget(GeckoSession session) {
        String lease = leaseBySession.remove(session);
        if (lease != null) {
            sessionByLease.remove(lease);
            videoByLease.remove(lease);
            Integer tab = tabByLease.remove(lease);
            if (tab != null) {
                hiddenTabs.remove(tab);
                closedTabs.add(tab);
                while (closedTabs.size() > CLOSED_TABS_MAX) closedTabs.remove(closedTabs.iterator().next());
            }
        }
        return lease;
    }

    private static void closeQuietly(GeckoSession session) {
        try {
            HiddenSessionDisplay.release(session);
        } catch (RuntimeException ignored) {
            // the session is closed below either way
        }
        try {
            session.close();
        } catch (RuntimeException e) {
            Log.w(TAG, "close failed", e);
        }
    }

    /** While any page is open, the pool is swept every few seconds. */
    private void scheduleSweep() {
        if (sweeping) return;
        sweeping = true;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                pool.sweep();
                main.post(() -> {
                    if (sessionByLease.isEmpty()) {
                        sweeping = false;
                    } else {
                        main.postDelayed(this, SWEEP_MS);
                    }
                });
            }
        }, SWEEP_MS);
    }

    /** Debug: the pages open now (the leak check reads this). */
    public int openCount() {
        return sessionByLease.size();
    }
}
