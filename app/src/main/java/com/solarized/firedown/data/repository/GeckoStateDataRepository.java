package com.solarized.firedown.data.repository;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.solarized.firedown.Preferences;
import com.solarized.firedown.data.di.Qualifiers;
import com.solarized.firedown.data.SessionStateStore;
import com.solarized.firedown.data.TabThumbnailStore;
import com.solarized.firedown.data.entity.CertificateInfoEntity;
import com.solarized.firedown.data.entity.GeckoStateEntity;
import com.solarized.firedown.geckoview.GeckoState;
import com.solarized.firedown.geckoview.media.GeckoMediaController;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.mozilla.geckoview.GeckoSession;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

import javax.inject.Inject;

import dagger.hilt.android.qualifiers.ApplicationContext;


public class GeckoStateDataRepository {

    private static final String TAG = GeckoStateDataRepository.class.getSimpleName();
    public static final String FILE = "com_solarized_firedown_sessions.json";

    // ── Boot-read hardening (issue #292: OutOfMemoryError on startup) ─────────
    // The sessions file is read on every cold start. It could grow without
    // bound: an inline data:-URL preview or favicon (an unbounded base64 blob)
    // was persisted verbatim per tab, and the number of tabs is uncapped, so
    // the file reached tens of MB. The old load slurped the WHOLE file into one
    // String and then built a full JSONArray from it — ~2–3× the file size
    // resident at once — and then kept the parsed preview/icon blobs resident in
    // mGeckoStates for the whole app lifetime. On a 128 MB heap that either
    // threw OutOfMemoryError during init or left the heap so full that any later
    // allocation — including a tiny main-thread one, as in issue #292's reported
    // stack — became the OOM victim. Because the file was re-read (and never
    // shrunk) on every launch, the crash repeated: a boot loop.
    //
    // The read is now STREAMED (android.util.JsonReader — one field resident at
    // a time, no whole-file String, no full JSONArray tree), the inline blob
    // fields are dropped (see sanitizeInlineField / the PREVIEW skip below), and
    // a size + OutOfMemoryError backstop moves a pathological file aside so the
    // app still boots. The write side (GeckoStateObserver) STREAMS a versioned
    // v2 document (JsonWriter, atomic tmp→fsync→rename with failed-write
    // cleanup), externalizes any data: favicon to a sidecar file (TabIconStore)
    // and writes NO preview at all, so the file can't re-grow. This mirrors
    // Firefox for Android (android-components SessionStorage /
    // BrowserStateWriter+Reader): streamed JsonWriter/JsonReader over an atomic
    // file, and NO image data inlined in the session file at all — Fenix keeps
    // favicons (BrowserIcons) and tab thumbnails (ThumbnailStorage) in separate
    // disk caches keyed by url/tab-id, which is why its session file is bounded
    // text and ours wasn't. Like Fenix, the v2 shape is read STRICTLY
    // (readDocumentStrict — the writer owns the shape); the lenient readers
    // below exist only for the legacy bare-array files older builds wrote,
    // which migrate to v2 on the next persist.
    //
    // MAX_SESSION_FILE_BYTES is NOT a memory bound anymore — the streamed read's
    // peak is one field regardless of file size (verified: a 122 MB blob file
    // streams fine on a 128 MB heap). It only bounds worst-case boot PARSE TIME
    // for a truly pathological file, so it is deliberately far above anything a
    // sanitized writer produces: a legacy blob-laden file under it still gets
    // every tab recovered by the streamed read instead of being thrown away.
    private static final long MAX_SESSION_FILE_BYTES = 256L * 1024 * 1024;
    /** Versioned session document shape (Fenix parity — a versioned top-level
     *  object, like android-components' {@code Keys.VERSION_KEY}): {@code
     *  {"version":N,"tabs":[…]}}. v2 carried each tab's session state INLINE
     *  ({@code session}); v3 externalizes it to a {@code SessionStateStore}
     *  file and writes only the reference ({@code session_ref}) — the
     *  Chromium per-tab-state-file model, adopted for O(opened tabs) boot
     *  heap; v4 retired two per-tab keys, {@code icon_resolution} (the
     *  history row's higher-res gate, its only reader, is gone) and
     *  {@code tracking_protection} (the per-site ETP switch is gone); v5
     *  (current) retired {@code thumb} — a tab's screenshot lives in the
     *  {@code TabThumbnailStore} under the tab's ID, so no path travels in
     *  the file. A current tab is therefore exactly what
     *  {@code GeckoStateObserver.writeEntity} emits, nothing tolerated on
     *  top. The strict reader accepts
     *  [{@link #MIN_SUPPORTED_SESSION_FILE_VERSION}, this] — a v2 file reads
     *  fully (inline strings) and the next persist externalizes it; a file
     *  from before a key's retirement still carries that key and it is
     *  skipped there ({@link #RETIRED_KEYS}), while from the retiring
     *  version on it is an unknown key like any other. The bare top-level
     *  ARRAY older builds wrote is the legacy shape, detected by the first
     *  token and read leniently as a one-time migration. Bump the version
     *  (writer + strict reader together) for any non-backward-readable
     *  change — and, as v4 and v5 did, to retire a key: the bump is what
     *  lets the strict reader stop tolerating it without moving every older
     *  file aside as corrupt. */
    public static final int SESSION_FILE_VERSION = 5;
    public static final int MIN_SUPPORTED_SESSION_FILE_VERSION = 2;
    /** The per-tab keys this format RETIRED, each with the version that
     *  retired it. A file BELOW that version was written by a build that
     *  emitted the key, so {@link #readEntityStrict} skips it there; from
     *  that version on it is an unknown key. The names live HERE, not in
     *  {@code GeckoStateEntity.KEYS} — that class is the list of what the
     *  writer emits, and these are read only to be skipped. Don't reuse any
     *  of them for a new key: files in the wild still carry them, and the
     *  strict reader would skip the new key's value there. */
    static final Map<String, Integer> RETIRED_KEYS = Map.of(
            "icon_resolution", 4,
            "tracking_protection", 4,
            "thumb", 5);
    public static final String KEY_VERSION = "version";
    public static final String KEY_TABS = "tabs";
    /** Above this length an icon/preview string is an inline blob we neither
     *  persist nor restore (it re-derives when the tab loads). Generous enough
     *  to keep real favicon/preview URLs. */
    public static final int MAX_INLINE_FIELD_CHARS = 256 * 1024;
    /** data: icons above this are dropped; small ones are kept — some sites ship
     *  their favicon only as a small data: URI, and dropping those left restored
     *  tabs iconless until reload. Bounded: even 1000 tabs × 8 KB is ~8 MB of
     *  file, nowhere near the blob previews that caused the OOM. */
    public static final int MAX_INLINE_DATA_URI_CHARS = 8 * 1024;
    /** How long a moved-aside {@code .corrupt} file is kept for post-mortem
     *  before {@link #pruneStaleCorruptFiles} deletes it on a later boot. */
    private static final long CORRUPT_RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    private final Context mContext;
    private final List<GeckoState> mGeckoStates;
    private final MutableLiveData<Boolean> mInitialized;
    private final MutableLiveData<List<GeckoStateEntity>> mGeckoStatesLiveData;
    private final MutableLiveData<Integer> mCountLiveData;
    private final MutableLiveData<CertificateInfoEntity> mCertLiveData;
    // The tab whose TranslationState just changed (see notifyTranslationState).
    private final MutableLiveData<GeckoState> mTranslationStateLiveData;
    private final Executor mDiskExecutor;
    private final GeckoMediaController mGeckoMediaController;
    private final TabStateArchivedRepository mArchivedRepository;
    private final TabThumbnailStore mThumbnails;

    // volatile: written under synchronized(mGeckoStates) — including on the
    // disk-executor thread in initializeGeckoStates — but read without the
    // lock in peekCurrentGeckoState/isCurrentGeckoState. volatile gives those
    // lock-free reads a happens-before edge so the main thread can't see a
    // stale id (e.g. the init value 0) after init set it on another thread.
    private volatile int mCurrentId = GeckoState.NULL_SESSION_ID;

    @Inject
    public GeckoStateDataRepository(
            @ApplicationContext Context context,
            @Qualifiers.DiskIO Executor diskExecutor,
            TabStateArchivedRepository archivedRepository,
            GeckoMediaController geckoMediaController,
            TabThumbnailStore thumbnails) {
        this.mContext = context;
        this.mDiskExecutor = diskExecutor;
        this.mArchivedRepository = archivedRepository;
        this.mThumbnails = thumbnails;
        this.mInitialized = new MutableLiveData<>(false);
        this.mGeckoStates = Collections.synchronizedList(new ArrayList<>());
        this.mGeckoStatesLiveData = new MutableLiveData<>();
        this.mCountLiveData = new MutableLiveData<>();
        this.mCertLiveData = new MutableLiveData<>();
        this.mTranslationStateLiveData = new MutableLiveData<>();
        this.mGeckoMediaController = geckoMediaController;
    }

    public LiveData<Boolean> isInitializedLiveData() {
        return mInitialized;
    }


    public void updateIcon(String icon, String originUrl) {
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates) {
                if (StringUtils.compare(state.getEntityUri(), originUrl, false) == 0) {
                    state.setEntityIcon(icon);
                }
            }
        }
        notifyTabs();
    }


    /**
     * Applies a tracking protection level change to the regular tabs whose
     * session is open (the rest pick it up when created): blocking tracker
     * loads on or off, from the next request on. Private tabs live in
     * {@code IncognitoStateRepository} and always block.
     */
    public void setTrackingContentBlocking(boolean block) {
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates) {
                GeckoSession session = state.getGeckoSession();
                if (session != null && !state.isIncognito()) {
                    session.getSettings().setUseTrackingProtection(block);
                }
            }
        }
    }

    public boolean isEmpty(){
        synchronized (mGeckoStates) {
            return mGeckoStates.isEmpty();
        }
    }

    public void notifyTabs() {
        List<GeckoStateEntity> geckoStateEntityList;
        List<GeckoState> snapshot;

        // 1. Create a point-in-time snapshot to avoid ConcurrentModificationException
        synchronized (mGeckoStates) {
            snapshot = new ArrayList<>(mGeckoStates);
        }

        // 2. Process the snapshot outside of the synchronized block to keep the lock duration short
        geckoStateEntityList = snapshot.stream()
                .map(geckoState -> {
                    GeckoStateEntity copy = new GeckoStateEntity(geckoState.getGeckoStateEntity());
                    // The snapshot stamps the screenshot's VERSION, not the
                    // screenshot: the grid reads the bitmap/file from the
                    // store by id, and diffs on this int.
                    copy.setThumbVersion(mThumbnails.version(geckoState.getEntityId()));
                    return copy;
                })
                .collect(Collectors.toList());

        // Use setValue() if on main thread (synchronous — value is available immediately)
        // Use postValue() if on background thread (disk executor callbacks)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mGeckoStatesLiveData.setValue(geckoStateEntityList);
            mCountLiveData.setValue(geckoStateEntityList.size());
        } else {
            mGeckoStatesLiveData.postValue(geckoStateEntityList);
            mCountLiveData.postValue(geckoStateEntityList.size());
        }
    }


    public MutableLiveData<CertificateInfoEntity> getCertMutableLiveData(){
        return mCertLiveData;
    }

    public void notifyCert(CertificateInfoEntity value){
        mCertLiveData.postValue(value);
    }

    /**
     * The tab whose {@code TranslationState} Gecko just reported on — the
     * state itself lives on the {@link GeckoState}; this only says WHICH tab
     * moved, so a surface holding a tab (the translate sheet) can re-read
     * it. Emitted for EVERY tab, not just the current one: the consumer
     * compares identity, and the sheet is the one place that needs it.
     */
    public LiveData<GeckoState> getTranslationStateLiveData() {
        return mTranslationStateLiveData;
    }

    public void notifyTranslationState(GeckoState geckoState) {
        // Delegates arrive on main; setValue keeps the update synchronous so
        // the sheet sees the new state in the same frame the popup would.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mTranslationStateLiveData.setValue(geckoState);
        } else {
            mTranslationStateLiveData.postValue(geckoState);
        }
    }

    /** The tab on screen is the browser's {@code tabId}. Returns that tab when
     *  this is news, null when it had the id or there is no tab. */
    @Nullable
    public GeckoState setCurrentTabId(int tabId) {
        GeckoState state = peekCurrentGeckoState();
        if (state == null || state.ownsTab(tabId)) return null;
        state.setTabId(tabId);
        return state;
    }

    /**
     * Navigation-visit id of the tab that owns a capture, used to stamp
     * captures so the session-aware Captured view can group by page visit.
     * Prefers the active GeckoState (the one receiving onLocationChange) when
     * it owns {@code tabId}; otherwise the first non-home state with that tabId
     * that has actually navigated; otherwise the current tab's id, then 0.
     * tabId is unique per tab, but several GeckoState objects can share one
     * (duplicate/stale states for the same tab from navigation/restore churn),
     * so a naive first-match scan can return a stale state.
     */
    public int visitIdForTab(int tabId) {
        // The active tab is the common case and the one whose visit id we can
        // trust: it's the GeckoState that actually receives onLocationChange.
        // Prefer it directly — several GeckoState objects can carry the same
        // tabId (stale duplicates for one tab), so a plain "first state whose
        // tabId matches" scan can return a stale state (visit id 0) instead of
        // the page you're looking at.
        GeckoState current = peekCurrentGeckoState();
        if (current != null && !current.isHome() && current.getTabId() == tabId) {
            return current.getVisitId();
        }
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates) {
                if (!state.isHome() && state.getTabId() == tabId && state.getVisitId() > 0) {
                    return state.getVisitId();
                }
            }
        }
        // No state owns this tabId — do NOT borrow the active tab's id, or a
        // background-tab capture would be stamped as "current page" and wrongly
        // float. 0 means "no anchor" → the list falls back to recency.
        return 0;
    }

    /**
     * The in-flight (started, not yet committed) load sequence of the
     * GeckoState owning {@code tabId}, resolved with the same active-first /
     * skip-stale-duplicates rule as {@link #visitIdForTab}; 0 when nothing
     * is pending. Stamped onto captures next to the visit id so a capture
     * that arrives BEFORE the commit (a document-filter parser) can be
     * re-stamped when the commit moves the id — see GeckoState.mLoadSeq.
     */
    /**
     * The state owning {@code tabId}, by the {@link #visitIdForTab} rule (the
     * page on screen first, then the first non-home state with a visit id or
     * a pending load); null when none does.
     */
    @Nullable
    public GeckoState geckoStateForTab(int tabId) {
        GeckoState current = peekCurrentGeckoState();
        if (current != null && !current.isHome() && current.getTabId() == tabId) {
            return current;
        }
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates) {
                if (!state.isHome() && state.getTabId() == tabId
                        && (state.getVisitId() > 0 || state.pendingLoadSeq() > 0)) {
                    return state;
                }
            }
        }
        return null;
    }

    public int pendingLoadSeqForTab(int tabId) {
        GeckoState current = peekCurrentGeckoState();
        if (current != null && !current.isHome() && current.getTabId() == tabId) {
            return current.pendingLoadSeq();
        }
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates) {
                if (!state.isHome() && state.getTabId() == tabId && state.pendingLoadSeq() > 0) {
                    return state.pendingLoadSeq();
                }
            }
        }
        return 0;
    }

    public GeckoState getGeckoState(int sessionId) {
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates) {
                if (state.getEntityId() == sessionId) {
                    return state;
                }
            }
        }
        return null;
    }

    public GeckoState getGeckoState(String uri) {
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates)
                if (state.getEntityUri().equals(uri)) {
                    return state;
                }
        }
        return null;
    }

    public GeckoState getGeckoState(GeckoSession geckoSession) {
        synchronized (mGeckoStates) {
            for (GeckoState state : mGeckoStates)
                if (state.getGeckoSession() == geckoSession) {
                    return state;
                }
        }
        return null;
    }

    public boolean isCurrentGeckoState(GeckoState geckoState) {
        return geckoState != null && geckoState.getEntityId() == mCurrentId;
    }

    /**
     * Returns the currently active GeckoState, or {@code null} if the tab
     * list is empty or the active ID doesn't match any tab.
     *
     * <p><b>Does NOT create a new tab.</b>  Use this in read-only / guard
     * contexts where accidentally mutating the tab list would be wrong —
     * for example {@code ensureSessionConnected()}, toolbar UI updates,
     * or any GeckoComponents delegate callback that just needs to look up
     * state.</p>
     *
     * @return the active GeckoState or {@code null}
     * @see #getCurrentGeckoState()
     */
    @Nullable
    public GeckoState peekCurrentGeckoState() {
        GeckoState state = getGeckoState(mCurrentId);
        Log.d(TAG, "peekCurrentGeckoState: mCurrentId=" + mCurrentId
                + " found=" + (state != null)
                + (state != null ? " isHome=" + state.isHome() + " uri=" + state.getEntityUri() : ""));
        return state;
    }

    /**
     * Returns the currently active GeckoState, creating a new home tab if
     * no active tab exists.
     */
    public GeckoState getCurrentGeckoState() {
        GeckoState geckoState = getGeckoState(mCurrentId);
        if (geckoState == null) {
            geckoState = new GeckoState(new GeckoStateEntity(true));
            Log.d(TAG, "getCurrentGeckoState: mCurrentId=" + mCurrentId
                    + " not found → auto-created home tab id=" + geckoState.getEntityId());
            setGeckoState(geckoState, true);
        } else {
            Log.d(TAG, "getCurrentGeckoState: mCurrentId=" + mCurrentId
                    + " found id=" + geckoState.getEntityId()
                    + " isHome=" + geckoState.isHome()
                    + " uri=" + geckoState.getEntityUri());
        }
        return geckoState;
    }


    /**
     * Guarantees the list holds at least the current (home) tab. Closing the
     * last tab leaves the list empty (count 0); when the user then lands on
     * Home, Home is itself a tab, so materialise a home {@link GeckoState} - the
     * count becomes a truthful 1 and the Tabs screen shows it. Gated on
     * initialization so it can't race {@link #initializeGeckoStates} (which
     * already guarantees >=1 at startup), and a no-op when ANY tab already
     * exists, so it never duplicates and never fights the close-undo window
     * (that lives on the Tabs screen, before Home is shown).
     */
    public void ensureHomeTabIfEmpty() {
        if (!Boolean.TRUE.equals(mInitialized.getValue())) {
            return;
        }
        synchronized (mGeckoStates) {
            if (!mGeckoStates.isEmpty()) {
                return;
            }
        }
        setGeckoState(new GeckoState(new GeckoStateEntity(true)), true);
    }


    public void setGeckoState(GeckoState geckoState, boolean active) {
        Log.d(TAG, "setGeckoState: id=" + geckoState.getEntityId()
                + " uri=" + geckoState.getEntityUri()
                + " isHome=" + geckoState.isHome()
                + " active=" + active
                + " prevCurrentId=" + mCurrentId);
        boolean changed = false;
        synchronized (mGeckoStates) {
            if (!mGeckoStates.contains(geckoState)) {
                // Honour a pending restore index from a prior
                // closeGeckoState (undo-on-close path). If the index is
                // out of range — list shrank in the meantime — clamp to
                // the end instead of throwing.
                int restoreIndex = geckoState.consumePendingRestoreIndex();
                if (restoreIndex >= 0 && restoreIndex <= mGeckoStates.size()) {
                    Log.d(TAG, "setGeckoState: restoring tab at index " + restoreIndex
                            + " (size was " + mGeckoStates.size() + ")");
                    mGeckoStates.add(restoreIndex, geckoState);
                } else {
                    Log.d(TAG, "setGeckoState: adding NEW tab to list (size was " + mGeckoStates.size() + ")");
                    mGeckoStates.add(geckoState);
                }
                changed = true;
            }
            if (active && geckoState.getEntityId() != mCurrentId) {
                // Skip the iterate-and-deactivate sweep when the state is
                // already the current one. Every tab switch through
                // TabsFragment fires setGeckoState(_, true) twice (once
                // from BaseTabsFragment.activateGeckoState, once from
                // BrowserFragment.setActiveSession via the OPEN_SESSION
                // observer); the second call previously did a redundant
                // sweep over every tab plus a notifyTabs emission for no
                // state change.
                mCurrentId = geckoState.getEntityId();
                Log.d(TAG, "setGeckoState: mCurrentId → " + mCurrentId);
                long now = System.currentTimeMillis();
                for (GeckoState state : mGeckoStates) {
                    boolean isActive = state.getEntityId() == mCurrentId;
                    state.setActive(isActive);
                    if (isActive) {
                        // Stamp "most recently used" so the Continue-browsing
                        // card and auto-archive can rank by real usage rather
                        // than creation order.
                        state.getGeckoStateEntity().setLastAccess(now);
                    }
                }
                changed = true;
            } else if (active) {
                // Same-tab reactivate: caller is asserting "this tab is
                // current and active", so make sure the GeckoSession side
                // matches even when we skip the iterate sweep. Without
                // this, an out-of-band setActive(false) (URL-bar focus,
                // surface reattach, …) on the current tab would never be
                // undone and the GeckoView would render a blank surface.
                // setActive is idempotent so this is safe when the
                // session is already active.
                geckoState.setActive(true);
            }
        }
        if (changed) notifyTabs();
    }

    /**
     * Moves the tab {@code fromId} to the slot {@code toId} occupies — the
     * drag-and-drop reorder from the tab switcher (long-press a tile, drop
     * it on another). Keyed by ids, not adapter positions: the switcher's
     * list is a diffed snapshot and can lag a concurrent add/close by a
     * frame, and an id can't address the wrong tab. Remove-then-insert at
     * the target's index lands the moved tab just AFTER the target when
     * dragging down and just BEFORE it when dragging up, which is what the
     * tile visibly did under the finger. A no-op (no notify) when either id
     * is gone or they coincide.
     */
    public void moveGeckoState(int fromId, int toId) {
        boolean moved = false;
        synchronized (mGeckoStates) {
            int from = indexOfIdLocked(fromId);
            int to = indexOfIdLocked(toId);
            if (from >= 0 && to >= 0 && from != to) {
                GeckoState state = mGeckoStates.remove(from);
                mGeckoStates.add(to, state);
                moved = true;
            }
        }
        if (moved) notifyTabs();
    }

    /** Index of the tab with this id, or -1. Must be called under {@code synchronized (mGeckoStates)}. */
    private int indexOfIdLocked(int id) {
        for (int i = 0; i < mGeckoStates.size(); i++) {
            if (mGeckoStates.get(i).getEntityId() == id) return i;
        }
        return -1;
    }

    public void deleteAll() {
        //Stop all media before clearing tabs
        mGeckoMediaController.clearMedia();
        // Snapshot the list under the lock and clear it, then close the
        // sessions outside the synchronized block. closeGeckoSession() must
        // run on the main thread; if we're already there, do it inline,
        // otherwise post — the previous implementation silently dropped
        // sessions on the floor when called off main, which would leak
        // them since clearing mGeckoStates was the last reference.
        // Mirrors IncognitoStateRepository.deleteAll().
        List<GeckoState> toClose;
        synchronized (mGeckoStates) {
            toClose = new ArrayList<>(mGeckoStates);
            mGeckoStates.clear();
        }
        mCurrentId = GeckoState.NULL_SESSION_ID;
        // Each tab's screenshot goes with it — per id, never the store's
        // clear(): the memory tier is shared with the incognito tabs, whose
        // screenshots must survive closing the regular ones.
        for (GeckoState state : toClose) {
            mThumbnails.remove(state.getEntityId());
        }

        // dismissActivePrompt invokes AlertDialog.dismiss(), which must
        // run on the main thread — co-locate it with the closeGeckoSession
        // dispatch so both share the same main-thread guarantee.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (GeckoState state : toClose) {
                state.dismissActivePrompt();
                state.closeGeckoSession();
            }
        } else {
            new Handler(Looper.getMainLooper()).post(() -> {
                for (GeckoState state : toClose) {
                    state.dismissActivePrompt();
                    state.closeGeckoSession();
                }
            });
        }

        mGeckoStatesLiveData.postValue(null);
        mCountLiveData.postValue(0);
    }

    public void closeGeckoState(GeckoState geckoState) {
        //Notify the Media Controller to prevent orphaned Notification
        mGeckoMediaController.onTabClosed(geckoState.getEntityId());
        // Dismiss any prompt dialog still open for this tab. Tab-switch
        // already routes through setActive(false) which fires the same
        // hook; here on the close path we use dismissActivePrompt
        // because closeGeckoState reads isActive() below to decide
        // parent-tab promotion, and setActive(false) would flip it.
        geckoState.dismissActivePrompt();
        synchronized (mGeckoStates) {
            int currentPosition = mGeckoStates.indexOf(geckoState);
            if (currentPosition == -1) return;

            // Stash the index for a potential undo-on-close. The
            // TabsFragment snackbar calls setGeckoState(_, true) to
            // reinsert this state if the user taps "Undo"; without
            // this hint the reinsert appended to the end of the list
            // and the tab silently moved to last position. Consumed
            // once by setGeckoState on re-add.
            geckoState.setPendingRestoreIndex(currentPosition);

            mGeckoStates.remove(geckoState);

            if (!mGeckoStates.isEmpty()) {
                // The current tab, whether or not it is active: focusing the
                // address bar deactivates it, and a page that closes itself
                // then left the current id on a removed tab (the browser
                // went home instead of to the next tab).
                if (geckoState.isActive() || geckoState.getEntityId() == mCurrentId) {
                    int parentId = geckoState.getEntityParentId();
                    if (parentId != GeckoState.NULL_SESSION_ID && getGeckoState(parentId) != null) {
                        mCurrentId = parentId;
                    } else {
                        currentPosition = Math.max(0, currentPosition - 1);
                        mCurrentId = mGeckoStates.get(currentPosition).getEntityId();
                    }
                }
                for (GeckoState state : mGeckoStates) {
                    state.setActive(state.getEntityId() == mCurrentId);
                }
            } else {
                mCurrentId = GeckoState.NULL_SESSION_ID;
            }
        }
        notifyTabs();

        // User-closed tabs are NOT archived — closing was an explicit user
        // decision, so we respect it and drop the entity. Only auto-closed
        // tabs (archiveInactiveTabsLocked, fired by the inactivity-threshold
        // job) feed the archive; that's 'recover something the browser took
        // away on your behalf' rather than 'undo your own action'. Incognito
        // has never archived either, so this matches that behaviour for
        // regular tabs. The tab's screenshot goes with it (memory now, the
        // file on the store's executor); an undo-close reopens the tab
        // without one until its next contentful paint, as it always did.
        mThumbnails.remove(geckoState.getEntityId());
    }

    /**
     * A fresh screenshot of {@code geckoState} ({@code GeckoView.capturePixels},
     * taken by BrowserFragment on the current tab's first contentful paint
     * and when the tab grid opens). Scaled to the tile's resolution and put
     * in the {@link TabThumbnailStore}: the memory tier serves the grid at
     * once — the notifyTabs stamps the new version, the tile rebinds and gets
     * a synchronous memory hit, so the just-captured tab never shows a
     * placeholder frame — and the WEBP write lands on the store's executor.
     * The incognito repository's twin never persists.
     */
    public void updateThumb(GeckoState geckoState, Bitmap bitmap) {
        if (bitmap == null || geckoState == null) return;
        mThumbnails.put(geckoState.getEntityId(), GeckoState.scaleThumbnail(bitmap), true);
        notifyTabs();
    }


    /**
     * Drops a persisted icon/preview value that is an oversized inline blob —
     * the exact payload that once inflated the sessions file to the point of an
     * OOM boot loop. A SMALL data: URI is kept: some sites ship their favicon
     * only as one, and dropping it left the restored tab iconless until reload;
     * the cap ({@link #MAX_INLINE_DATA_URI_CHARS}) keeps the total bounded.
     * Kept public so the write-side guard ({@code GeckoStateObserver.toJson})
     * shares one rule.
     */
    public static String sanitizeInlineField(String s) {
        if (s == null) {
            return "";
        }
        if (s.length() > MAX_INLINE_FIELD_CHARS) {
            return "";
        }
        if (s.startsWith("data:") && s.length() > MAX_INLINE_DATA_URI_CHARS) {
            return "";
        }
        return s;
    }

    /**
     * Loads the persisted tabs, streaming the file so the PARSE overhead is one
     * field at a time — never a whole-file String or a full parsed tree —
     * regardless of how large the file has grown. What is RETAINED from a v3
     * file is small metadata + a state-file REFERENCE per tab (the session
     * string itself loads lazily in {@code getOrCreateGeckoSession} — boot
     * heap O(opened tabs), the Chromium per-tab-file model); only a legacy
     * v2/bare-array file still retains inline session strings, once, until the
     * next persist externalizes them. Prefers the live file, falls back to the
     * {@code .tmp} written by the atomic-write path, and returns an empty list
     * if neither can be read. A present-but-unreadable or oversized file is
     * moved aside (not silently deleted) by {@link #tryReadEntities}, so it
     * can never re-crash the next launch.
     */
    private List<GeckoStateEntity> loadEntities() {
        File dir = mContext.getFilesDir();
        File localFile = new File(dir, FILE);
        File tempFile = new File(dir, FILE + ".tmp");

        pruneStaleCorruptFiles(dir);

        List<GeckoStateEntity> fromLocal = tryReadEntities(localFile);
        if (fromLocal != null) {
            return fromLocal;
        }

        List<GeckoStateEntity> fromTemp = tryReadEntities(tempFile);
        if (fromTemp != null) {
            // Temp is valid — promote it so the next write cycle starts clean.
            if (!tempFile.renameTo(localFile)) {
                Log.w(TAG, "Could not promote temp session file");
            }
            return fromTemp;
        }

        return new ArrayList<>();
    }

    /**
     * Streams one session file into entities, or returns {@code null} if the
     * file is absent, oversized, or fails to parse (including
     * {@link OutOfMemoryError}). An unreadable/oversized file is moved aside via
     * {@link #moveAside} rather than parsed — never OOM-crashing the boot, and
     * never re-read on the next launch.
     */
    @Nullable
    private List<GeckoStateEntity> tryReadEntities(File file) {
        if (!file.exists()) {
            return null;
        }
        long len = file.length();
        if (len > MAX_SESSION_FILE_BYTES) {
            Log.e(TAG, "Session file oversized (" + len + " bytes) — moving aside to boot");
            moveAside(file);
            return null;
        }
        try (InputStream in = new FileInputStream(file);
             JsonReader reader = new JsonReader(
                     new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)))) {
            // Shape dispatch (Fenix version model): the v2 writer produces a
            // versioned OBJECT and is read STRICTLY — the writer fully controls
            // that shape, so any deviation is corruption and moves the file
            // aside. A bare ARRAY is the legacy shape from older builds, read
            // through the LENIENT per-field readers exactly once — the next
            // persist rewrites it as v2, after which strictness applies.
            if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                List<GeckoStateEntity> entities = new ArrayList<>();
                reader.beginArray();
                while (reader.hasNext()) {
                    entities.add(readEntity(reader));
                }
                reader.endArray();
                return entities;
            }
            return readDocumentStrict(reader);
        } catch (OutOfMemoryError | IOException | RuntimeException e) {
            // RuntimeException covers JsonReader's IllegalStateException /
            // NumberFormatException on a malformed file; OutOfMemoryError covers
            // a single pathological field. Either way the file is unusable —
            // move it aside so this launch (and the next) can proceed.
            Log.e(TAG, "Session file unreadable — moving aside", e);
            moveAside(file);
            return null;
        }
    }

    /**
     * Renames a bad session file to a fixed {@code .corrupt} sibling (kept for
     * post-mortem, overwritten each time so it can't accumulate); falls back to
     * deleting it if the rename fails. Never throws. A kept {@code .corrupt}
     * can be as large as the pathological file it came from, so it is not kept
     * forever — {@link #pruneStaleCorruptFiles} deletes it on a later boot once
     * it is older than {@link #CORRUPT_RETENTION_MS}.
     */
    private void moveAside(File file) {
        try {
            File aside = new File(file.getParentFile(), file.getName() + ".corrupt");
            FileUtils.deleteQuietly(aside);
            if (!file.renameTo(aside)) {
                FileUtils.deleteQuietly(file);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "moveAside failed", e);
        }
    }

    /**
     * Deletes moved-aside {@code .corrupt} session files once they are older
     * than {@link #CORRUPT_RETENTION_MS} — long enough for a post-mortem, short
     * enough that a one-time 100 MB corpse doesn't occupy app storage forever.
     * A fresh {@code .corrupt} (this boot's, or a recent one) is left alone.
     */
    private void pruneStaleCorruptFiles(File dir) {
        long cutoff = System.currentTimeMillis() - CORRUPT_RETENTION_MS;
        String[] candidates = {FILE + ".corrupt", FILE + ".tmp.corrupt"};
        for (String name : candidates) {
            File corrupt = new File(dir, name);
            if (corrupt.exists() && corrupt.lastModified() < cutoff) {
                FileUtils.deleteQuietly(corrupt);
            }
        }
    }

    private GeckoStateEntity readEntity(JsonReader reader) throws IOException {
        long date = System.currentTimeMillis();
        long update = 0L;
        boolean hasUpdate = false;
        String icon = "";
        String title = "";
        // Same default as the old parseEntity: a random id for a row missing one.
        int id = UUID.randomUUID().hashCode();
        String session = "";
        int parentId = 0;
        String uri = "";
        boolean backward = false;
        boolean forward = false;
        boolean desktop = false;
        boolean fullScreen = false;
        boolean home = false;
        boolean active = false;

        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            switch (name) {
                case GeckoStateEntity.KEYS.DATE:
                    date = nextLongSafe(reader, date);
                    break;
                case GeckoStateEntity.KEYS.UPDATE:
                    update = nextLongSafe(reader, 0L);
                    hasUpdate = true;
                    break;
                case GeckoStateEntity.KEYS.ICON:
                    icon = sanitizeInlineField(nextStringSafe(reader));
                    break;
                case GeckoStateEntity.KEYS.PREVIEW:
                    // Never restored: the tab UI shows THUMB + ICON, not PREVIEW
                    // (an og:image, re-emitted live on load), and it is the field
                    // most prone to being a huge data: blob. Skip without keeping.
                    reader.skipValue();
                    break;
                case GeckoStateEntity.KEYS.TITLE:
                    title = nextStringSafe(reader);
                    break;
                case GeckoStateEntity.KEYS.ID:
                    id = nextIntSafe(reader, id);
                    break;
                case GeckoStateEntity.KEYS.SESSION:
                    session = nextStringSafe(reader);
                    break;
                case GeckoStateEntity.KEYS.PARENT_ID:
                    parentId = nextIntSafe(reader, 0);
                    break;
                case GeckoStateEntity.KEYS.URI:
                    uri = nextStringSafe(reader);
                    break;
                case GeckoStateEntity.KEYS.BACKWARD:
                    backward = nextBooleanSafe(reader, false);
                    break;
                case GeckoStateEntity.KEYS.FORWARD:
                    forward = nextBooleanSafe(reader, false);
                    break;
                case GeckoStateEntity.KEYS.DESKTOP:
                    desktop = nextBooleanSafe(reader, false);
                    break;
                case GeckoStateEntity.KEYS.FULLSCREEN:
                    fullScreen = nextBooleanSafe(reader, false);
                    break;
                case GeckoStateEntity.KEYS.HOME:
                    home = nextBooleanSafe(reader, false);
                    break;
                case GeckoStateEntity.KEYS.ACTIVE:
                    active = nextBooleanSafe(reader, false);
                    break;
                default:
                    // Any key this lenient reader doesn't know — including the
                    // retired icon_resolution / tracking_protection a bare
                    // array from an old build still carries — is skipped.
                    reader.skipValue();
                    break;
            }
        }
        reader.endObject();

        GeckoStateEntity entity = new GeckoStateEntity(false);
        entity.setCreationDate(date);
        // Tabs persisted before lastAccess existed have no UPDATE key —
        // fall back to creation date so they still order sensibly.
        entity.setLastAccess(hasUpdate ? update : date);
        entity.setIcon(icon);
        entity.setTitle(title);
        entity.setId(id);
        entity.setSessionState(session);
        entity.setParentId(parentId);
        entity.setUri(uri);
        entity.setCanGoBackward(backward);
        entity.setCanGoForward(forward);
        entity.setDesktop(desktop);
        entity.setFullScreen(fullScreen);
        entity.setHome(home);
        entity.setActive(active);
        return entity;
    }

    /**
     * Strict read of the versioned document ({@code {"version":N,"tabs":[…]}}).
     * Fenix parity ({@code BrowserStateReader}): the WRITER fully controls this
     * shape ({@code GeckoStateObserver.writeEntity} is the contract), so the
     * reader demands exact types and THROWS on an unknown key or a version it
     * doesn't understand — the caller's catch moves the file aside. Leniency
     * here would only mask writer bugs; the lenient readers exist solely for
     * the legacy bare-array files older builds wrote. Consequence to know:
     * a future version bump followed by an APK downgrade reads as unknown →
     * move-aside → one-time tab reset (Fenix accepts the same).
     *
     * <p>The version must precede the tabs — every writer has led with it —
     * because what counts as a known per-tab key depends on it
     * ({@link #RETIRED_KEYS}); tabs before a version are read as
     * the corruption they would be.
     */
    private List<GeckoStateEntity> readDocumentStrict(JsonReader reader) throws IOException {
        List<GeckoStateEntity> entities = new ArrayList<>();
        int version = -1;
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            switch (name) {
                case KEY_VERSION:
                    version = reader.nextInt();
                    if (version < MIN_SUPPORTED_SESSION_FILE_VERSION
                            || version > SESSION_FILE_VERSION) {
                        throw new IOException("Unsupported session file version: " + version);
                    }
                    break;
                case KEY_TABS:
                    if (version < 0) {
                        throw new IOException("Session file tabs before version");
                    }
                    reader.beginArray();
                    while (reader.hasNext()) {
                        entities.add(readEntityStrict(reader, version));
                    }
                    reader.endArray();
                    break;
                default:
                    throw new IllegalArgumentException("Unknown session document key: " + name);
            }
        }
        reader.endObject();
        if (version < MIN_SUPPORTED_SESSION_FILE_VERSION || version > SESSION_FILE_VERSION) {
            throw new IOException("Session file missing version");
        }
        return entities;
    }

    /**
     * One tab from a versioned document — exact-type reads, unknown key throws
     * (see {@link #readDocumentStrict}). The writer emits {@code ""} for absent
     * strings, so no null handling is needed; {@code sanitizeInlineField} on
     * ICON is defense-in-depth only (the writer already externalized any
     * {@code data:} icon to a {@code TabIconStore} path). {@code version} is
     * the document's: it decides whether a RETIRED key is tolerated (a file
     * from before the key was dropped) or is the unknown key it is in a
     * current file.
     */
    private GeckoStateEntity readEntityStrict(JsonReader reader, int version) throws IOException {
        GeckoStateEntity entity = new GeckoStateEntity(false);
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            switch (name) {
                case GeckoStateEntity.KEYS.DATE:
                    entity.setCreationDate(reader.nextLong());
                    break;
                case GeckoStateEntity.KEYS.UPDATE:
                    entity.setLastAccess(reader.nextLong());
                    break;
                case GeckoStateEntity.KEYS.ICON:
                    entity.setIcon(sanitizeInlineField(reader.nextString()));
                    break;
                case GeckoStateEntity.KEYS.SESSION:
                    // v2 inline form — read fully; the next persist
                    // externalizes it to a SessionStateStore file (v3).
                    entity.setSessionState(reader.nextString());
                    break;
                case GeckoStateEntity.KEYS.SESSION_REF:
                    // v3 form — only the file reference enters the heap here;
                    // the state string loads lazily in
                    // GeckoState.getOrCreateGeckoSession (O(opened tabs)).
                    // resolve() re-anchors the path to THIS install's store
                    // dir by basename, so a profile transfer / phone-clone
                    // (which changes filesDir's prefix) keeps tab histories.
                    entity.setSessionStateRef(
                            SessionStateStore.resolve(mContext, reader.nextString()));
                    break;
                case GeckoStateEntity.KEYS.URI:
                    entity.setUri(reader.nextString());
                    break;
                case GeckoStateEntity.KEYS.ID:
                    entity.setId(reader.nextInt());
                    break;
                case GeckoStateEntity.KEYS.PARENT_ID:
                    entity.setParentId(reader.nextInt());
                    break;
                case GeckoStateEntity.KEYS.TITLE:
                    entity.setTitle(reader.nextString());
                    break;
                case GeckoStateEntity.KEYS.BACKWARD:
                    entity.setCanGoBackward(reader.nextBoolean());
                    break;
                case GeckoStateEntity.KEYS.FORWARD:
                    entity.setCanGoForward(reader.nextBoolean());
                    break;
                case GeckoStateEntity.KEYS.FULLSCREEN:
                    entity.setFullScreen(reader.nextBoolean());
                    break;
                case GeckoStateEntity.KEYS.DESKTOP:
                    entity.setDesktop(reader.nextBoolean());
                    break;
                case GeckoStateEntity.KEYS.ACTIVE:
                    entity.setActive(reader.nextBoolean());
                    break;
                case GeckoStateEntity.KEYS.HOME:
                    entity.setHome(reader.nextBoolean());
                    break;
                default:
                    Integer retiredIn = RETIRED_KEYS.get(name);
                    if (retiredIn != null && version < retiredIn) {
                        // A key this format RETIRED in a later version than
                        // the file's: the file's own writer emitted it, so it
                        // is skipped — a file must not be moved aside as
                        // corrupt over a key it was written with. From the
                        // version that retired it on, it is what any unknown
                        // key is: not something the writer produces.
                        reader.skipValue();
                        break;
                    }
                    throw new IllegalArgumentException("Unknown session key: " + name);
            }
        }
        reader.endObject();
        return entity;
    }

    // LEGACY-ARRAY PATH ONLY — the v2 versioned document is read strictly
    // (readDocumentStrict above, Fenix parity); these lenient readers serve the
    // bare-array files older builds wrote, until the next persist migrates them.
    // Lenient primitive reads mirroring the old opt* semantics: a value stored
    // as the "wrong" JSON type still parses where it sensibly can, and ANY
    // token these helpers can't convert — null, an object/array, a fractional
    // or out-of-range number, a garbage numeric string — is consumed and falls
    // back to the default. Totality matters: a per-field throw would propagate
    // to tryReadEntities' catch-all and move the WHOLE file aside (all tabs
    // lost) over one odd field, which is exactly the wrong trade. Note
    // android.util.JsonReader's nextLong/nextInt/nextDouble accept BOTH NUMBER
    // and STRING tokens (parsing the string), and on a parse failure they throw
    // WITHOUT consuming the token — hence the skipValue() in each catch.
    private static String nextStringSafe(JsonReader reader) throws IOException {
        JsonToken token = reader.peek();
        if (token == JsonToken.STRING || token == JsonToken.NUMBER) {
            return reader.nextString();
        }
        if (token == JsonToken.BOOLEAN) {
            return String.valueOf(reader.nextBoolean());
        }
        reader.skipValue();
        return "";
    }

    private static long nextLongSafe(JsonReader reader, long def) throws IOException {
        JsonToken token = reader.peek();
        if (token != JsonToken.NUMBER && token != JsonToken.STRING) {
            reader.skipValue();
            return def;
        }
        try {
            return reader.nextLong();
        } catch (NumberFormatException e) {
            reader.skipValue();
            return def;
        }
    }

    private static int nextIntSafe(JsonReader reader, int def) throws IOException {
        JsonToken token = reader.peek();
        if (token != JsonToken.NUMBER && token != JsonToken.STRING) {
            reader.skipValue();
            return def;
        }
        try {
            return reader.nextInt();
        } catch (NumberFormatException e) {
            reader.skipValue();
            return def;
        }
    }

    private static boolean nextBooleanSafe(JsonReader reader, boolean def) throws IOException {
        JsonToken token = reader.peek();
        if (token == JsonToken.BOOLEAN) {
            return reader.nextBoolean();
        }
        if (token == JsonToken.STRING) {
            return Boolean.parseBoolean(reader.nextString());
        }
        if (token == JsonToken.NUMBER) {
            try {
                return reader.nextDouble() != 0.0;
            } catch (NumberFormatException e) {
                reader.skipValue();
                return def;
            }
        }
        reader.skipValue();
        return def;
    }

    public LiveData<List<GeckoStateEntity>> getTabsLiveData() {
        return mGeckoStatesLiveData;
    }

    public LiveData<Integer> getTabsLiveCount() {
        return mCountLiveData;
    }

    public void initializeGeckoStates(long autoArchiveThresholdMillis, boolean archiveDuplicates) {
        try {
            List<GeckoStateEntity> entities = loadEntities();
            HashSet<Integer> mIds = new HashSet<>();

            synchronized (mGeckoStates) {
                mGeckoStates.clear();
                for (GeckoStateEntity entity : entities) {
                    GeckoState geckoState = new GeckoState(entity);

                    if (!mIds.contains(geckoState.getEntityId()) && !geckoState.isHome()) {
                        mGeckoStates.add(geckoState);
                        mIds.add(geckoState.getEntityId());
                        // Only entities we actually keep can claim mCurrentId.
                        // The previous unconditional check let a (dropped)
                        // home entity's stale isActive flag set mCurrentId
                        // to an id that wasn't in mGeckoStates, leaving
                        // peekCurrentGeckoState returning null and the user
                        // bounced to home instead of their last non-home tab.
                        if (geckoState.isActive()) {
                            mCurrentId = geckoState.getEntityId();
                        }
                    }
                }

                if (mGeckoStates.isEmpty()) {
                    GeckoState newGeckoState = new GeckoState(new GeckoStateEntity(true));
                    newGeckoState.setActive(true);
                    mGeckoStates.add(newGeckoState);
                    mCurrentId = newGeckoState.getEntityId();
                }
                // No sort here. The sessions file is written in list order
                // (GeckoStateObserver walks the notifyTabs snapshot), so file
                // order IS the tab order — and since the switcher's drag
                // reorder, it can differ from creation order on purpose. A
                // boot-time sort by creation date used to sit here; it was a
                // no-op for every list it ever saw (tabs append in creation
                // order, an undo-close restores at its old index) and would
                // have silently reset a user's arrangement on every cold
                // start. Don't reintroduce it.

                // ── Auto-archive right after loading ────────────────────
                // We're already inside synchronized(mGeckoStates) and on
                // the disk executor, so this is safe and sequential.
                // The sweep runs when EITHER pass has work: threshold > 0
                // (inactivity) or the duplicate pass is enabled — dupes are
                // about redundancy, not staleness, so interval "Never" does
                // not switch them off.
                if (autoArchiveThresholdMillis > 0 || archiveDuplicates) {
                    archiveInactiveTabsLocked(autoArchiveThresholdMillis, archiveDuplicates);
                }
            }
        } catch (OutOfMemoryError | RuntimeException e) {
            // loadEntities() handles its own IO/parse/OOM failures (moving a bad
            // file aside and returning what it could). This is a final safety net
            // so a fault anywhere in init still leaves the app initialized rather
            // than looping — the finally block below always marks it ready.
            // OutOfMemoryError is included deliberately: an uncaught Error on
            // this executor thread reaches Android's default uncaught handler
            // and kills the process, and an OOM while RETAINING a huge (legit)
            // session set would then re-crash every boot — the boot loop this
            // whole path exists to prevent. Catching it boots with whatever
            // subset was built; the next persist rewrites the file from it.
            Log.e(TAG, "initializeGeckoState error", e);
        } finally {
            mInitialized.postValue(true);
            notifyTabs();
        }
    }


    /**
     * Public entry point — acquires the lock itself.
     * Use from ViewModel / TabsFragment / WorkManager.
     *
     * @param maxInactiveMillis inactivity threshold; {@code <= 0} skips the
     *        inactivity pass (interval "Never") — the duplicate pass can
     *        still run, dupes are about redundancy, not staleness.
     * @param archiveDuplicates also archive same-page duplicate tabs,
     *        keeping the most recently used copy (the Brave model).
     */
    public int archiveInactiveTabs(long maxInactiveMillis, boolean archiveDuplicates) {
        synchronized (mGeckoStates) {
            return archiveInactiveTabsLocked(maxInactiveMillis, archiveDuplicates);
        }
    }

    /**
     * Internal — caller MUST already hold synchronized(mGeckoStates).
     * Called from initializeGeckoStates() and archiveInactiveTabs().
     */
    private int archiveInactiveTabsLocked(long maxInactiveMillis, boolean archiveDuplicates) {
        List<GeckoState> toArchive = new ArrayList<>();

        // ── Pass 1: inactivity ──────────────────────────────────────────
        if (maxInactiveMillis > 0) {
            long cutoff = System.currentTimeMillis() - maxInactiveMillis;
            for (GeckoState state : mGeckoStates) {
                if (state.isActive() || state.isHome()) continue;
                if (state.getGeckoStateEntity().isIncognito()) continue; // never archive incognito
                // Inactivity is measured from last use, not creation — a tab
                // the user keeps returning to shouldn't be archived just
                // because it's old.
                if (state.getGeckoStateEntity().getLastAccess() < cutoff) {
                    toArchive.add(state);
                }
            }
        }

        // ── Pass 2: duplicates ──────────────────────────────────────────
        // Same-page copies are archived, keeping the most recently used
        // one. This is what the inactivity timer structurally can't catch:
        // re-opening a duplicate REFRESHES its lastAccess, so share-link
        // and reopened-page copies accumulate forever under pass 1 alone.
        // Grouping is by page identity (GeckoState.getPageIdentityKey —
        // fragment + tracking-noise params ignored), so two tabs on the
        // same article via different ?utm_* share links count as one page.
        // Exclusions mirror pass 1 (home / incognito never participate);
        // the ACTIVE tab joins its group but always wins it — it is in use
        // by definition, and it can't be archived anyway.
        if (archiveDuplicates) {
            Map<String, GeckoState> keepers = new HashMap<>();
            for (GeckoState state : mGeckoStates) {
                if (state.isHome()) continue;
                if (state.getGeckoStateEntity().isIncognito()) continue;
                if (toArchive.contains(state)) continue; // pass 1 already took it
                String key = state.getPageIdentityKey();
                if (key == null) continue;
                GeckoState keeper = keepers.get(key);
                if (keeper == null) {
                    keepers.put(key, state);
                    continue;
                }
                boolean stateWins = state.isActive()
                        || (!keeper.isActive()
                                && state.getGeckoStateEntity().getLastAccess()
                                        > keeper.getGeckoStateEntity().getLastAccess());
                if (stateWins) {
                    // The previous keeper loses — archivable unless active
                    // (an active keeper never reaches here: stateWins is
                    // false against it unless state is itself active, and
                    // there is only one active tab).
                    toArchive.add(keeper);
                    keepers.put(key, state);
                } else {
                    toArchive.add(state);
                }
            }
        }

        mGeckoStates.removeAll(toArchive);

        // Close the archived tabs' GeckoSessions. Dropping the GeckoState
        // from the list is not enough — the underlying GeckoSession stays
        // open() and registered with the runtime, leaking a content process
        // per auto-archived tab (which, accumulated over a long session,
        // is exactly the kind of pressure that triggers content-process
        // kills and dead tabs). The serialized session state lives in the
        // entity handed to mArchivedRepository below, so the tab still
        // restores fully on reopen via getOrCreateGeckoSession →
        // restoreState. closeGeckoSession() must run on the main thread
        // (GeckoSession contract); this method runs on the disk executor
        // during init and on a background thread for the periodic job, so
        // post when off-main — mirror deleteAll().
        if (!toArchive.isEmpty()) {
            final List<GeckoState> toCloseSessions = new ArrayList<>(toArchive);
            if (Looper.myLooper() == Looper.getMainLooper()) {
                for (GeckoState state : toCloseSessions) state.closeGeckoSession();
            } else {
                new Handler(Looper.getMainLooper()).post(() -> {
                    for (GeckoState state : toCloseSessions) state.closeGeckoSession();
                });
            }
        }

        // Persist outside the critical section isn't needed here because
        // we're already on the disk executor thread during initialization
        long nowMs = System.currentTimeMillis();
        for (GeckoState state : toArchive) {
            // Stamp the actual archive time so the tabs page banner can
            // count "X tabs archived in the last [user's interval]"
            // regardless of when the auto-archive job actually ran.
            mArchivedRepository.addSync(state.getGeckoStateEntity(), nowMs);
            // The archive keeps no screenshot (it never did — the old path
            // deleted the PNG here too); a reopened tab recaptures on paint.
            mThumbnails.remove(state.getEntityId());
        }

        // Bound the archive on every sweep (not only when we added rows): each
        // archived row holds a full sessionState blob, so an unbounded archive
        // is real storage growth. Age purge + count cap, both synchronous —
        // we're already off-main here (disk executor at init, background thread
        // for the periodic job), same context as the addSync() above.
        int purged = mArchivedRepository.purgeSync(
                Preferences.TABS_ARCHIVE_MAX_COUNT,
                Preferences.TABS_ARCHIVE_MAX_AGE_INTERVAL);
        if (purged > 0) {
            Log.d(TAG, "archiveInactiveTabsLocked: purged " + purged + " stale archived tabs");
        }

        return toArchive.size();
    }

}