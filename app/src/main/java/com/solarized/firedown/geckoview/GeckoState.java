package com.solarized.firedown.geckoview;

import android.graphics.Bitmap;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.webkit.URLUtil;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.applinks.AppLinkMemory;
import com.solarized.firedown.data.SessionStateStore;
import com.solarized.firedown.utils.DebugLog;
import com.solarized.firedown.data.entity.CertificateInfoEntity;
import com.solarized.firedown.data.entity.ContextElementEntity;
import com.solarized.firedown.data.entity.GeckoStateEntity;
import com.solarized.firedown.utils.UrlStringUtils;

import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoSessionSettings;
import org.mozilla.geckoview.TranslationsController;
import org.mozilla.geckoview.WebResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

public class GeckoState {

    private static final String TAG = GeckoState.class.getSimpleName();

    private static final int THUMB_SCALE_DIVISOR = 2;

    public static final int NULL_SESSION_ID = 0;

    private String mCookieHeader = "";

    private GeckoSession mGeckoSession;

    private GeckoSession.PromptDelegate.AutocompleteRequest<?> mAutoCompleteRequest;

    private GeckoSession.PromptDelegate.FilePrompt mFilePrompt;

    private WebResponse mWebResponse;
    /** A crash this soon after the last one is a loop: the tab waits for the user. */
    private static final long CRASH_LOOP_WINDOW_MS = 60_000L;
    /** elapsedRealtime of the last content crash, 0 for none. */
    private long mLastCrashAt;
    private boolean mCrashLooping;
    /** The dialog for {@link #mWebResponse} was shown. */
    private boolean mDownloadPromptShown;

    private ContextElementEntity mContextElementEntity;

    /**
     * Wall-clock time of the last NavigationDelegate.onLocationChange
     * for this session. Used by the Play Store redirect blocker to
     * tell apart a "redirector" page (one that fires a Play Store
     * navigation within a few seconds of loading, without user input)
     * from a legitimate page where the user clicked a Play Store
     * link after spending time on it. 0 until the first onLocationChange.
     */
    private long mLastNavigationTime;

    /** Stay, a block and the last ask, per app; see {@link AppLinkMemory}. */
    private final AppLinkMemory mAppLinkMemory = new AppLinkMemory();

    /**
     * Visit id of the page currently shown in this tab. Captures are stamped
     * with this value at capture time, so "the page you're on now" is the set
     * of captures whose visit id equals this. It is NOT a raw onLocationChange
     * counter — see {@link #updateVisit}: it only moves when the page
     * <em>identity</em> ({@link #pageKeyTail}) actually changes, and it is
     * <em>restored</em> (not re-allocated) when you navigate back to a page you
     * already visited in this tab, so that page's earlier captures float again
     * without needing to be re-captured. Starts at 0 (no page / home).
     */
    private int mVisitId;

    /**
     * High-water mark for visit-id allocation in this tab. A genuinely new page
     * gets {@code ++mMaxVisitId}; a revisit reuses the id stored in
     * {@link #mVisitIdByKey}. Never decreases.
     */
    private int mMaxVisitId;

    /**
     * Load sequence — the pre-commit stamp for the Captured pin. Bumped on
     * every {@code ProgressDelegate.onPageStart} ({@link #markLoadStart}),
     * copied into {@link #mCommittedLoadSeq} on {@code onLocationChange}.
     * While the two differ a load is in flight that Gecko has not committed
     * yet, and {@link #pendingLoadSeq} is non-zero.
     *
     * <p>Why it exists: a parser that reads the media out of the main
     * DOCUMENT response (a document filter) emits its capture
     * ~20 ms BEFORE the navigation commits — the response body streams before
     * the docshell fires onLocationChange — so {@link #mVisitId} still holds
     * the PREVIOUS page's id (0 on a fresh tab) when the capture is stamped.
     * Every later thumbnail then carries the new id, the sheet anchors on it,
     * and the video the page is about sorts LAST. The fix: a capture stamped
     * while a load is pending also carries that load's sequence number, and
     * when the commit moves the visit id GeckoComponents asks the capture
     * repository to re-stamp everything tagged with that sequence
     * ({@code BrowserDownloadRepository.resolvePendingVisit}) — including
     * captures still being probed, which land in the repository seconds
     * later. Known residual: a load that never commits (a download link, a
     * cancelled navigation) leaves its sequence pending until the next
     * onPageStart, so a same-document visit move in that window (an SPA
     * hop) would also claim captures stamped during the dead load —
     * rare, and only mis-groups thumbnails.
     */
    private int mLoadSeq;
    private int mCommittedLoadSeq;

    /**
     * Page identity of the page {@link #mVisitId} currently points at — the
     * value last written to {@link #mCurrentPageKey}. Used to recognise that a
     * stream of onLocationChange callbacks (SPA pushState, tracking-param
     * mutations like YouTube's {@code &pp=…}) are all the same logical page so
     * they don't each allocate a new id. null until the first navigation.
     */
    private String mCurrentPageKey;

    /**
     * Normalized host of {@link #mCurrentPageKey}'s page. Tracked separately so
     * {@link #updateVisit} can decide whether a page-identity change is also a
     * HOST change (which additionally drops the favicon, Firefox's isHostEquals
     * icon rule). null until the first navigation.
     */
    private String mCurrentPageHost;

    /**
     * Per-tab memo of pageKey → the visit id that page was first given, so
     * navigating back/forward (or re-clicking a link) to a previously seen page
     * re-anchors to its original id instead of stranding its captures under a
     * stale id. Lives for the life of the tab.
     */
    private final Map<String, Integer> mVisitIdByKey = new HashMap<>();

    /**
     * Query parameters that carry no page identity — pure tracking / UI / SPA
     * noise. Dropped from {@link #pageKeyTail} so adding them (e.g. YouTube
     * appending {@code &pp=…} after load) doesn't read as a new page. Matched
     * case-insensitively; {@code utm_*} is handled by prefix.
     */
    private static final Set<String> NOISE_PARAMS = new HashSet<>(Arrays.asList(
            "pp", "feature", "si", "t", "ab_channel", "fbclid", "gclid",
            "ref", "ref_src", "ref_url", "ref_source", "spm", "cmpid",
            "igshid", "gi", "context", "app", "embeds_referring_euri"));

    /**
     * Query parameters that carry a POSITION in a list the page belongs to,
     * not the page itself: {@code index=} in a playlist,
     * {@code img_index=} as a carousel post is swiped. Unlike
     * {@link #NOISE_PARAMS} they stay in the identity key (two tabs at
     * different playlist positions are not duplicates); they are only
     * ignored by {@link #isQueryRefinement}, and only while something else
     * still names the item. See {@link #withoutPosition}.
     */
    private static final Set<String> POSITION_PARAMS = new HashSet<>(
            Arrays.asList("index", "img_index"));

    /**
     * A map's CAMERA in a path segment: a map site writes the view as
     * {@code /@48.8583701,2.2944813,17z} and the panel state as
     * {@code /data=!3m1!4b1!…}, and rewrites both on every pan, zoom and
     * photo while the place ({@code /maps/place/<name>}) stays put. Left in
     * the key, each of those moved the visit, so the place's photos fell
     * behind "Earlier in this tab" one by one. Shape, not host: a segment
     * that starts with {@code @<lat>,<lng>} or {@code data=!}. Handles like
     * {@code /@user} do not match (no coordinate pair).
     */
    private static final Pattern MAP_CAMERA_SEGMENT = Pattern.compile(
            "^(@-?\\d+(\\.\\d+)?,-?\\d+(\\.\\d+)?(,.*)?|data=!.*)$");

    /**
     * Original index in {@link GeckoStateDataRepository#mGeckoStates}
     * captured at the moment {@code closeGeckoState} removes this state,
     * so an undo-on-close (the snackbar action in {@code TabsFragment})
     * can re-insert the tab at its prior position instead of appending
     * to the end of the list. -1 means "no pending restore"; setting
     * any non-negative value here is a transient hint consumed once by
     * the next {@code setGeckoState} call that re-adds this state.
     */
    private int mPendingRestoreIndex = -1;

    /**
     * Action to invoke once when this state next becomes inactive via
     * {@link #setActive(boolean) setActive(false)}. {@code null} when
     * no action is registered. Used by {@code GeckoPromptManager} to
     * dismiss any open prompt dialog on tab switch.
     */
    @Nullable
    private Runnable mOnDeactivateAction;

    /**
     * URI of a user-committed load ({@code BrowserFragment.openUri} → {@code loadUri})
     * that Gecko has not yet STARTED (no {@code onPageStart} observed since it was
     * issued). While this is set, an {@code onLocationChange} whose url differs is by
     * definition a STALE commit of the <em>previous</em> load racing the user's new
     * navigation — Gecko's docshell cancels the in-flight load the moment the new one
     * reaches {@code InternalLoad}, so once the new load has started (onPageStart) the
     * old one can never commit again. Fenix needs no such flag only because its toolbar
     * never writes optimistically; ours does ({@code applyOpenUriUi}), so the stale
     * commit window (loadUri issued → docshell processes it) must be guarded or the
     * old page's commit overwrites the entity URI + toolbar with the abandoned URL.
     *
     * <p><b>ONE-SHOT by design — over-suppression is worse than a transient repaint.</b>
     * The guard consumes itself on the FIRST location change it sees (match → process
     * normally, the user's load committed same-document with no onPageStart; mismatch
     * → suppress that single stale event), and is also cleared by onPageStart,
     * onPageStop, and an onLoadRequest deny. A persistent flag wedged shut when the
     * committed load produced NO progress events at all (same-document {@code #fragment}
     * navigation, or a typed deeplink denied by onLoadRequest on a quiescent page) and
     * then silently swallowed every later SPA/pushState location change on the tab —
     * frozen toolbar, stale entity URI/history/capture attribution. The worst case of
     * one-shot is one stale repaint that the new load's own commit corrects.
     *
     * <p><b>Scope:</b> armed only by the user-load entry points that write the toolbar
     * optimistically ({@code openUri} / {@code setGeckoViewSession}'s fresh-session
     * load). History navigation ({@code goBack}/{@code goForward}) and {@code reload()}
     * deliberately do NOT arm it — they paint nothing optimistically, so a late commit
     * from a load they cancelled is at worst a transient correct-at-the-time repaint,
     * not a clobbered user intent.
     */
    @Nullable
    private String mPendingUserLoadUri;

    /**
     * Whether this tab currently has a page load in flight, tracked UNGATED from
     * {@code ProgressDelegate.onPageStart}/{@code onPageStop} (and cleared on
     * crash/kill) — i.e. per-tab truth, unlike the foreground-gated START/STOP
     * observer notifications. Read by {@code BrowserFragment.openSession} so a
     * tab switch onto a tab that started loading while backgrounded (its START
     * was gated out and will never re-fire) still pins the bars for the rest of
     * the load.
     */
    private boolean mLoading;

    /**
     * Whether the document this tab is showing is the app's OWN error page
     * rather than the site. See {@link #setShowingErrorPage(boolean)} for why
     * history must not take a title while this is set.
     */
    private boolean mShowingErrorPage;

    /**
     * The "DRM is off" notice was raised for the document loading now. Gecko
     * sends one notice per window, so a page whose player sits in an iframe
     * sends two; the user hears it once per load. Reset on every page start.
     */
    private boolean mDrmNoticeShown;

    /**
     * "Firedown doesn't share your camera or microphone" was shown for the
     * document loading now (Gecko asks twice per getUserMedia: the Android
     * permission, then the site's). Reset on every page start.
     */
    private boolean mMediaNoticeShown;

    /**
     * The notice arrived while this tab was not on screen (a background tab,
     * or Settings over the browser). Gecko sends it once per document, so it
     * waits here and shows when the tab is opened. Cleared on page start.
     */
    private boolean mDrmNoticePending;

    /**
     * This document was granted DRM (the switch was on). Turning the switch
     * off in Settings reloads such a page so it stops playing under the old
     * answer. Cleared on page start. Not persisted.
     */
    private boolean mDrmGranted;

    /**
     * The visit (see {@link #getVisitId()}) on which the media extension found
     * a DRM-protected stream it does not offer; 0 when none. The capture
     * sheet says so instead of leaving the user with no video and no reason.
     * A mark that lands while a load is still pending (a document read before
     * its commit) waits in {@link #mProtectedMediaLoad} and takes the visit
     * id that load commits. Cleared on page start. Not persisted.
     */
    private volatile int mProtectedMediaVisit;
    private volatile int mProtectedMediaLoad;

    /** The visit on which the user closed the capture sheet's DRM card; 0
     *  when none. Cleared on page start. Not persisted. */
    private volatile int mProtectedMediaDismissedVisit;

    /**
     * The latest state Gecko's built-in translator reported for this tab's
     * CURRENT document (detected languages on load; requested pair, engine
     * readiness and any error after a translate request). Stored ungated on
     * every {@code onTranslationStateChange} — the observer notification is
     * foreground-only, so a tab switched onto later reads its state from here
     * (the popup's "Translate page" / "Show original" label, the sheet's
     * from-language preselect). Cleared on {@code onPageStart}: a new document
     * starts with no state until Gecko reports on it.
     */
    @Nullable
    private TranslationsController.SessionTranslation.TranslationState mTranslationState;

    private final GeckoStateEntity mGeckoStateEntity;

    public GeckoState(GeckoStateEntity geckoStateEntity){
        mGeckoStateEntity = geckoStateEntity;
    }

    public void closeGeckoSession() {
        // A download the page started and nobody answered goes with the tab.
        setWebResponse(null);
        if(mGeckoSession != null)
            mGeckoSession.close();
    }

    /**
     * Closes the current GeckoSession AND nulls out the cached reference.
     * The next {@link #getOrCreateGeckoSession()} will construct a brand-new
     * {@link GeckoSession} and re-call {@code restoreState()} (which queues
     * auto-navigation to the last history entry).
     *
     * <p>Use after the underlying content process is gone but the tab
     * itself should come back — onKill (OS reclaim), onCrash (renderer
     * crash). The plain {@link #closeGeckoSession()} only calls
     * {@code close()}; it leaves {@code mGeckoSession} non-null so a
     * subsequent reopen via {@code mGeckoSession.open()} does NOT replay
     * the queued restoreState (that only fires on a fresh construction),
     * which is why kills/crashes used to leave tabs blank on return.</p>
     */
    public void discardGeckoSession() {
        if (mGeckoSession != null) {
            mGeckoSession.close();
            mGeckoSession = null;
        }
    }

    /**
     * A content crash of this tab (GeckoComponents.onCrash). The browser
     * reloads a crashed tab on screen by itself, and a page that crashes on
     * every load did so forever, each time in a new content process.
     */
    public void recordCrash() {
        long now = SystemClock.elapsedRealtime();
        mCrashLooping = mLastCrashAt != 0 && now - mLastCrashAt < CRASH_LOOP_WINDOW_MS;
        mLastCrashAt = now;
    }

    /** It crashed again within a minute: reload only when the user asks. */
    public boolean isCrashLooping() {
        return mCrashLooping;
    }

    public void setEntityIncognito(boolean value){
        mGeckoStateEntity.setIncognito(value);
    }
    public void goBack(){
        if(mGeckoSession != null) mGeckoSession.goBack();
    }

    public void goForward(){
        if(mGeckoSession != null) mGeckoSession.goForward();
    }

    public void exitFullScreen(){
        if(mGeckoSession != null) mGeckoSession.exitFullScreen();
    }

    public void setEntityExternal(boolean value){
        mGeckoStateEntity.setExternal(value);
    }

    public boolean isExternal(){
        return mGeckoStateEntity.isExternal();
    }

    public void setContextElementEntity(ContextElementEntity mContextElementEntity) {
        this.mContextElementEntity = mContextElementEntity;
    }

    public ContextElementEntity getContextElementEntity() {
        return mContextElementEntity;
    }

    public void reload(){
        // isOpen guard: a killed-but-not-discarded session (ref non-null,
        // !isOpen — e.g. after onKill before discardGeckoSession runs) would
        // otherwise silently swallow reload. Reopen via the normal attach
        // path instead of no-opping on a dead session.
        if(mGeckoSession == null || !mGeckoSession.isOpen()){
            return;
        }
        if(isInitialLoad()){
            mGeckoSession.loadUri(getEntityUri());
        }else{
            mGeckoSession.reload();
        }
    }


    public void stop(){
        // Same isOpen guard as reload(): stop() on a dead session is a no-op
        // in the engine, so don't pretend it did anything.
        if(mGeckoSession == null || !mGeckoSession.isOpen()){
            return;
        }
        mGeckoSession.stop();
    }

    public String getCookieHeader() {
        return mCookieHeader;
    }

    public void setCookieHeader(String value) {
        mCookieHeader = value;
    }

    public void setTabId(int tabId){
        mGeckoStateEntity.setTabId(tabId);
    }

    /** See {@link GeckoStateEntity#ownsTab}. */
    public boolean ownsTab(int tabId) {
        return mGeckoStateEntity.ownsTab(tabId);
    }

    public int getTabId(){
        return mGeckoStateEntity.getTabId();
    }

    public void setPendingRestoreIndex(int index) {
        mPendingRestoreIndex = index;
    }

    public int consumePendingRestoreIndex() {
        int index = mPendingRestoreIndex;
        mPendingRestoreIndex = -1;
        return index;
    }

    public GeckoSession getGeckoSession(){
        return mGeckoSession;
    }


    /**
     * The tab's session, created on first use. {@code blockTrackingContent}
     * is {@link GeckoRuntimeHelper#blocksTrackingContent}: it only matters
     * when the session is created here; a live session follows a change
     * through {@code GeckoStateDataRepository.setTrackingContentBlocking}.
     */
    public GeckoSession getOrCreateGeckoSession(boolean blockTrackingContent) {
        if (mGeckoSession == null) {
            boolean deskTop = mGeckoStateEntity.isDesktop();
            boolean incognito = mGeckoStateEntity.isIncognito();

            GeckoSessionSettings.Builder settingsBuilder = new GeckoSessionSettings.Builder();
            settingsBuilder
                    .usePrivateMode(incognito)                    // ← was hardcoded false
                    .suspendMediaWhenInactive(false)
                    // Tracker LOADS blocked only in Strict and in private
                    // tabs (GeckoRuntimeHelper.blocksTrackingContent).
                    .useTrackingProtection(blockTrackingContent)
                    .viewportMode(
                            deskTop
                                    ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                                    : GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
                    .userAgentMode(
                            deskTop
                                    ? GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                                    : GeckoSessionSettings.USER_AGENT_MODE_MOBILE);
            mGeckoSession = new GeckoSession(settingsBuilder.build());

            // Don't restore session state for incognito tabs
            if (!incognito) {
                ensureSessionStateLoaded();
                GeckoSession.SessionState sessionState =
                        GeckoSession.SessionState.fromString(mGeckoStateEntity.getSessionState());
                if (sessionState != null) mGeckoSession.restoreState(sessionState);
            }
        }
        return mGeckoSession;
    }

    /**
     * Lazy load of the externalized session state (v3 sessions file): a
     * restored, never-opened tab carries only a {@code SessionStateStore} file
     * ref — the string enters the heap HERE, on first activation, which is
     * what keeps boot memory O(opened tabs). On success the string is stored
     * on the entity (so the state survives in memory and the next persist
     * re-hashes it to the same immutable file). On ANY failure the dangling
     * ref is CLEARED — Chromium's per-file containment contract
     * ({@code restoreTabState} → null → the tab loads its URL instead): with
     * both string and ref empty, {@code setGeckoViewSession}'s
     * hasRestoredState check (which runs after this, via
     * getOrCreateGeckoSession) routes to its plain loadUri branch. One corrupt
     * or pruned file loses one tab's history, never the tab and never the
     * boot. The read is synchronous on the caller (UI) thread by design —
     * session states are small (Gecko caps per-tab history ~50 entries) and
     * Chromium makes the same trade for its critical-path tab restore
     * ({@code StrictMode.allowThreadDiskReads} in {@code restoreTab}).
     */
    private void ensureSessionStateLoaded() {
        if (!TextUtils.isEmpty(mGeckoStateEntity.getSessionState())) {
            return;
        }
        String ref = mGeckoStateEntity.getSessionStateRef();
        if (TextUtils.isEmpty(ref)) {
            return;
        }
        String state = SessionStateStore.read(ref);
        if (TextUtils.isEmpty(state)) {
            mGeckoStateEntity.setSessionStateRef(null);
            return;
        }
        mGeckoStateEntity.setSessionState(state);
    }

    public void setSearchMode(boolean value){
        mGeckoStateEntity.setSearchMode(value);
    }

    public boolean isSearchMode(){
        return mGeckoStateEntity.isSearchMode();
    }

    public GeckoStateEntity getGeckoStateEntity() {
        return mGeckoStateEntity;
    }


    public boolean isIncognito(){
        return mGeckoStateEntity.isIncognito();
    }
    public void setInitialLoad(boolean value){
        mGeckoStateEntity.setInitialLoad(value);
    }

    public boolean isInitialLoad(){
        return mGeckoStateEntity.isInitialLoad();
    }

    public void setPromptDisplaying(boolean value){
        mGeckoStateEntity.setPromptDisplaying(value);
    }

    public boolean isPromptDisplaying(){
        return mGeckoStateEntity.isPromptDisplaying();
    }

    public void setCertificateState(CertificateInfoEntity certificateInfoEntity){
        mGeckoStateEntity.setCertificateState(certificateInfoEntity);
    }

    public void setFirstContentFulPaint(boolean value){
        mGeckoStateEntity.setFirstContentFulPaint(value);
    }

    public boolean isFirstContentFulPaint(){
        return mGeckoStateEntity.isFirstContentFulPaint();
    }

    public void setHome(boolean home){
        mGeckoStateEntity.setHome(home);
        if(home){
            setActive(true);
            setEntityTitle(null);
            setEntityUri(null);
            setEntityIcon(null);
        }
    }

    public String getPreview(){
        return mGeckoStateEntity.getPreview();
    }

    public void setPreview(String preview){
        mGeckoStateEntity.setPreview(preview);
    }

    public String getEntityTitle() {
        String mTitle = mGeckoStateEntity.getTitle();
        return mTitle == null || mTitle.isEmpty() ? "about:blank" : mTitle;
    }

    public boolean hasPreviousSession() {
        int previousId = mGeckoStateEntity.getParentId();
        return previousId != NULL_SESSION_ID;
    }

    public int getEntityParentId() {
        return mGeckoStateEntity.getParentId();
    }

    public void setActive(boolean active){
        if (!active && mOnDeactivateAction != null) {
            // A prompt dialog is open for this tab. The dialog is a
            // global UI overlay (AlertDialog.show()) — not tied to the
            // GeckoView surface — so without this dismiss it would
            // remain on top after a tab switch, appearing to belong to
            // whatever tab the user switched to. The action stored by
            // GeckoPromptManager invokes dialog.dismiss(), and the
            // dialog's OnDismissListener in PromptViewFactory then
            // routes prompt.dismiss() back to Gecko (so the page
            // resolves rather than hanging on a pending PromptResponse)
            // and clears setPromptDisplaying(false).
            //
            // Clear the field before running the action so a recursive
            // call (e.g. the dismiss listener triggering another
            // setActive(false)) is a no-op rather than re-entering.
            Runnable action = mOnDeactivateAction;
            mOnDeactivateAction = null;
            action.run();
        }
        if(mGeckoSession != null) mGeckoSession.setActive(active);
        mGeckoStateEntity.setActive(active);
    }

    /**
     * Hook invoked once when this state next transitions to inactive
     * via {@link #setActive(boolean) setActive(false)}. Used by
     * {@code GeckoPromptManager} to dismiss any open prompt dialog when
     * the user switches away from the tab that opened it. Setting the
     * action does not retain it across multiple deactivations — it
     * fires once and resets. Pass {@code null} to clear without firing.
     */
    public void setOnDeactivateAction(@Nullable Runnable action) {
        mOnDeactivateAction = action;
    }

    /**
     * Invoke and clear the deactivate action without flipping the
     * {@code isActive} flag. Used by {@code closeGeckoState} on the
     * tab-close path — where the state is being removed entirely and
     * we still need to dismiss any open prompt dialog, but the close
     * logic downstream reads {@link #isActive()} to decide whether to
     * promote a parent tab. Tab-switch paths use {@link #setActive}
     * which both flips the flag and fires the action.
     */
    public void dismissActivePrompt() {
        if (mOnDeactivateAction == null) return;
        Runnable action = mOnDeactivateAction;
        mOnDeactivateAction = null;
        action.run();
    }

    public boolean isActive(){
        return mGeckoStateEntity.isActive();
    }

    public CertificateInfoEntity getCertificateState(){
        return mGeckoStateEntity.getCertificateState();
    }

    public void setEntityTitle(String title) {
        mGeckoStateEntity.setTitle(title);
    }

    public String getEntityUri() {
        return mGeckoStateEntity.getUri();
    }


    public long getCreationDate(){
        return mGeckoStateEntity.getCreationDate();
    }

    // ── Pending user load (see mPendingUserLoadUri) ──────────────────────────

    public void setPendingUserLoadUri(@Nullable String uri) {
        mPendingUserLoadUri = uri;
    }

    @Nullable
    public String getPendingUserLoadUri() {
        return mPendingUserLoadUri;
    }

    public void clearPendingUserLoad() {
        mPendingUserLoadUri = null;
    }

    // ── Per-tab load state (see mLoading) ────────────────────────────────────

    public void setLoading(boolean loading) {
        mLoading = loading;
    }

    /** A new document load started (ProgressDelegate.onPageStart). See
     *  {@link #mLoadSeq}. */
    public void markLoadStart() {
        mLoadSeq++;
    }

    /** The in-flight, not-yet-committed load's sequence number, or 0 when
     *  nothing is pending. Stamped onto captures alongside the visit id. */
    public int pendingLoadSeq() {
        return mLoadSeq != mCommittedLoadSeq ? mLoadSeq : 0;
    }

    public boolean isLoading() {
        return mLoading;
    }

    // ── Media fullscreen (MediaSession.Delegate.onFullscreen) ───────────────

    /**
     * Size of the video the page put in fullscreen, from the media
     * session's element metadata; 0 when none is (or the size is unknown).
     * The browser's picture-in-picture window takes its aspect from it.
     * Not persisted: a restored tab is never fullscreen.
     */
    private int mMediaFullScreenWidth;
    private int mMediaFullScreenHeight;

    public void setMediaFullScreenSize(int width, int height) {
        mMediaFullScreenWidth = Math.max(width, 0);
        mMediaFullScreenHeight = Math.max(height, 0);
    }

    public int getMediaFullScreenWidth() {
        return mMediaFullScreenWidth;
    }

    public int getMediaFullScreenHeight() {
        return mMediaFullScreenHeight;
    }

    // ── Error page (see mShowingErrorPage) ───────────────────────────────────

    /**
     * Marks that this tab's next title/document belongs to the app's OWN error
     * page, not to the site. Set from {@code onLoadError} (which hands Gecko the
     * {@code resource://android/assets/error/…} page) and cleared on the next
     * {@code onPageStart}.
     *
     * <p>Load-bearing for history: the error page keeps the FAILED url as the
     * document url, and {@code errorPageScripts.js} sets
     * {@code document.title} to the generic "The Fire is Gone" headline, so
     * GeckoView fires {@code onTitleChange} with that string against the real
     * site's url. Without this flag the url-keyed history repair stamps it onto
     * that site's row — permanently, and for every site that ever failed to
     * load once, which is how a history list fills up with identical
     * "The Fire is Gone" entries. The attempted visit still belongs in history
     * (Firefox records failed loads too); only its TITLE must not come from our
     * error page.
     */
    public void setShowingErrorPage(boolean showingErrorPage) {
        mShowingErrorPage = showingErrorPage;
    }

    public boolean isShowingErrorPage() {
        return mShowingErrorPage;
    }

    /**
     * Claims the "DRM is off" notice for the document loading now: true the
     * first time, false for a second window (an iframe) of the same load.
     */
    public boolean claimDrmNotice() {
        if (mDrmNoticeShown) {
            return false;
        }
        mDrmNoticeShown = true;
        return true;
    }

    /** The page's viewport-fit ("cover", "contain", "auto"), null until it sends one. Not persisted. */
    @Nullable
    private String mViewportFit;

    @Nullable
    public String getViewportFit() {
        return mViewportFit;
    }

    public void setViewportFit(@Nullable String viewportFit) {
        mViewportFit = viewportFit;
    }

    /** Claims the camera/microphone notice for this page load: true once. */
    public boolean claimMediaNotice() {
        if (mMediaNoticeShown) {
            return false;
        }
        mMediaNoticeShown = true;
        return true;
    }

    /** A new document: its own camera/microphone notice. */
    public void resetMediaNotice() {
        mMediaNoticeShown = false;
    }

    /** A new document (top-level page start): its DRM request gets its own notice. */
    public void resetDrmNotice() {
        mDrmNoticeShown = false;
        mDrmNoticePending = false;
        mDrmGranted = false;
        mProtectedMediaVisit = 0;
        mProtectedMediaLoad = 0;
        mProtectedMediaDismissedVisit = 0;
    }

    /** The media extension found a DRM-protected stream on this page. */
    public void markProtectedMedia() {
        int pending = pendingLoadSeq();
        if (pending > 0) {
            mProtectedMediaLoad = pending;
        } else {
            mProtectedMediaVisit = getVisitId();
        }
    }

    /**
     * True when the page on screen holds a DRM-protected stream (see
     * {@link #mProtectedMediaVisit}). A mark from an earlier visit of the
     * same document (an in-page navigation) no longer counts.
     */
    public boolean hasProtectedMediaHere() {
        int mark = mProtectedMediaVisit;
        return mark > 0 && mark == getVisitId();
    }

    /**
     * The user closed the capture sheet's DRM card on this visit: it stays
     * closed until the page changes, whatever the extension reports again.
     */
    public void dismissProtectedMediaNotice() {
        mProtectedMediaDismissedVisit = getVisitId();
    }

    /** True while the DRM card closed on this visit should stay closed. */
    public boolean isProtectedMediaNoticeDismissed() {
        int visit = mProtectedMediaDismissedVisit;
        return visit > 0 && visit == getVisitId();
    }

    public void markDrmGranted() {
        mDrmGranted = true;
    }

    /** True when this document was granted DRM; see {@link #mDrmGranted}. */
    public boolean isDrmGrantedHere() {
        return mDrmGranted;
    }

    /**
     * True while the page on screen asked for DRM and was refused (the notice
     * arrived for this document). Drives the dot on the address bar's shield
     * and the "DRM is off" row of the security sheet; a page start clears it.
     */
    public boolean isDrmRefusedHere() {
        return mDrmNoticeShown;
    }

    public void setDrmNoticePending(boolean pending) {
        mDrmNoticePending = pending;
    }

    /** True once if a notice waited for this tab; clears it. */
    public boolean takeDrmNoticePending() {
        boolean pending = mDrmNoticePending;
        mDrmNoticePending = false;
        return pending;
    }

    // ── Translation (see mTranslationState) ─────────────────────────────────

    public void setTranslationState(
            @Nullable TranslationsController.SessionTranslation.TranslationState state) {
        mTranslationState = state;
    }

    @Nullable
    public TranslationsController.SessionTranslation.TranslationState getTranslationState() {
        return mTranslationState;
    }

    /**
     * Whether the current document is showing (or is switching to) a
     * translation: Gecko has a requested language pair on the state and no
     * error. Drives the popup row label (Translate page ↔ Show original) and
     * the row's action (open the sheet ↔ restore the original).
     */
    public boolean isPageTranslated() {
        TranslationsController.SessionTranslation.TranslationState state = mTranslationState;
        if (state == null || state.error != null) return false;
        TranslationsController.SessionTranslation.TranslationPair pair = state.requestedTranslationPair;
        return pair != null && pair.toLanguage != null;
    }

    /** BCP 47 tag of the document language Gecko detected, or null when unknown. */
    @Nullable
    public String getDetectedDocLanguage() {
        TranslationsController.SessionTranslation.TranslationState state = mTranslationState;
        if (state == null || state.detectedLanguages == null) return null;
        return state.detectedLanguages.docLangTag;
    }

    /**
     * Whether Gecko has FINISHED detecting the document's language — true
     * once the state carries a {@code detectedLanguages} block at all, even
     * one whose {@code docLangTag} is null (detection ran and found nothing
     * it was confident about). Distinct from {@link #getDetectedDocLanguage()}
     * being non-null: the sheet's "Detecting language…" hint must end on
     * either outcome, not only on a hit.
     */
    public boolean hasLanguageDetectionResult() {
        TranslationsController.SessionTranslation.TranslationState state = mTranslationState;
        return state != null && state.detectedLanguages != null;
    }

    /** BCP 47 tag of the user's preferred language as Gecko sees it, or null. */
    @Nullable
    public String getDetectedUserLanguage() {
        TranslationsController.SessionTranslation.TranslationState state = mTranslationState;
        if (state == null || state.detectedLanguages == null) return null;
        return state.detectedLanguages.userLangTag;
    }

    /**
     * @return the load sequence whose pre-commit captures must be re-stamped
     *         with {@link #getVisitId()} — non-zero only when this commit both
     *         MOVED the visit id and closed a pending load (see
     *         {@link #mLoadSeq}); 0 otherwise.
     */
    public int onLocationChange(@NonNull String uri) {
        if(URLUtil.isValidUrl(uri) && !URLUtil.isAboutUrl(uri))
            mGeckoStateEntity.setUri(uri);
        mLastNavigationTime = System.currentTimeMillis();
        // updateVisit() owns the Firefox-parity title/icon reset (it is the one
        // place that detects a page-identity change). It must NOT be derived from
        // the entity URI here: the caller (GeckoComponents.onLocationChange)
        // already wrote the new URI into the entity before invoking us, so the
        // "previous" URL is no longer readable from it — updateVisit gates on its
        // own tracked previous-page key (mCurrentPageKey) instead.
        boolean moved = updateVisit(uri);
        int pending = pendingLoadSeq();
        // A DRM mark made before this commit belongs to the visit it commits.
        if (pending > 0 && mProtectedMediaLoad == pending) {
            mProtectedMediaVisit = getVisitId();
            mProtectedMediaLoad = 0;
        }
        mCommittedLoadSeq = mLoadSeq;
        return moved ? pending : 0;
    }

    /**
     * Move {@link #mVisitId} to track the page now loading, but only when the
     * page <em>identity</em> ({@link #pageKeyTail}) changed — not on every
     * onLocationChange. SPA churn (pushState, {@code &pp=…} tracking-param
     * mutations) keeps the same pageKey and is ignored, so one logical page
     * keeps one id no matter how many location callbacks it fires.
     *
     * <p>The pageKey change is the only signal we gate on. We deliberately do
     * NOT also require a user gesture: a gesture filters the churn no better
     * than the pageKey check already does, and it would skip back/forward
     * history navigations (the back button fires onLocationChange with
     * gesture=false), which is exactly the "watch A → watch B → back to A"
     * case we need to re-anchor.
     *
     * <p>Re-anchoring: a page seen before in this tab restores its original id
     * (via {@link #mVisitIdByKey}) instead of allocating a new one — this is
     * what makes back-to-A float A's earlier captures again without
     * re-capturing them.
     */
    /** @return true when the visit id MOVED (new page or re-anchored revisit). */
    private boolean updateVisit(String uri) {
        String key = pageIdentityKey(uri);
        if (key == null) return false;                  // unparseable / opaque → keep anchor

        if (key.equals(mCurrentPageKey)) return false;  // same logical page → churn, ignore

        // Query REFINEMENT of the page we are on — same host + path, and one
        // identity query is a subset of the other (params only added, or only
        // removed; no value changed) — is page STATE, not a new page: keep the
        // visit, register the new spelling as an alias, no title/icon reset.
        // Examples: a post pushStating `/p/<code>` → `/p/<code>/?l=1`, a
        // playlist appending `&list=…&index=…`, a gallery opening a lightbox
        // `?photo=…`, and a playlist moving `index=1` → `index=2` on the SAME
        // video (a list position, see POSITION_PARAMS). A CHANGED value of
        // anything else (`watch?v=A` → `watch?v=B`) is a different page and
        // still moves the id. Registering the alias keeps a later revisit of
        // either spelling re-anchoring to this same id.
        if (mCurrentPageKey != null && isQueryRefinement(mCurrentPageKey, key)) {
            mCurrentPageKey = key;
            mVisitIdByKey.put(key, mVisitId);
            DebugLog.d("VisitTrace", "tab " + getTabId() + " visit alias id=" + mVisitId
                    + " key=" + DebugLog.preview(key));
            return false;
        }

        // Page identity changed → Firefox-parity reset (android-components
        // ContentStateReducer, UpdateUrlAction: `title = if (!isUrlSame) ""` /
        // `icon = if (!isHostEquals) null`). Drop the now-stale title — and the
        // favicon on a HOST change — so the new url is never paired with the
        // previous page's title/icon. GeckoView fires onTitleChange separately
        // and LATER, so without this the
        // tab holds (newUrl, oldTitle) and onHistoryStateChange snapshots that
        // pair into history. The same-document early-return above keeps the title
        // for #fragment / pushState / noise-param churn, matching isUrlSame. The
        // url-keyed onTitleChange repair (GeckoComponents) re-fills the row once
        // the real title arrives. mCurrentPageKey (not the entity URI) is the
        // gate on purpose — the caller already overwrote the entity URI with the
        // new value before we run, so "previous" is only knowable from here.
        String newHost = normalizedHost(uri);
        if (mCurrentPageKey != null) {
            setEntityTitle(null);
            if (mCurrentPageHost == null || !mCurrentPageHost.equals(newHost)) {
                setEntityIcon(null);
            }
        }
        mCurrentPageHost = newHost;
        mCurrentPageKey = key;

        Integer known = mVisitIdByKey.get(key);
        if (known != null) {
            mVisitId = known;                           // revisit → re-anchor to original id
        } else {
            mVisitId = ++mMaxVisitId;                   // genuinely new page
            mVisitIdByKey.put(key, mVisitId);
        }
        // VisitTrace: every id MOVE with the page key that caused it — the
        // "why did the Captured pin break" diagnostic (a captured video whose
        // stamped id trails the tab's current one unpins; this line shows
        // whether a URL respelling — e.g. a YouTube Mix's list=/index= params
        // — allocated a new id for what the user sees as the same page).
        // adb logcat -s VisitTrace:*
        DebugLog.d("VisitTrace", "tab " + getTabId() + " visit "
                + (known != null ? "re-anchor" : "new") + " id=" + mVisitId
                + " pendingLoad=" + pendingLoadSeq()
                + " key=" + DebugLog.preview(key));
        return true;
    }

    /** Lower-cased host with a leading {@code www.} or {@code m.} stripped, so
     *  the mobile and desktop spellings of the same site compare equal. null
     *  for opaque/relative/non-hierarchical URIs. */
    private static String normalizedHost(String url) {
        try {
            String h = Uri.parse(url).getHost();
            if (h == null) return null;
            h = h.toLowerCase(Locale.ROOT);
            if (h.startsWith("www.")) return h.substring(4);
            if (h.startsWith("m.")) return h.substring(2);
            return h;
        } catch (Exception e) {
            return null;
        }
    }

    /** Path + identity-bearing query (noise params dropped, remainder sorted
     *  for stability) — everything after the host that distinguishes one page
     *  from another. The fragment is ignored entirely. */
    private static String pageKeyTail(String url) {
        try {
            Uri u = Uri.parse(url);
            StringBuilder sb = new StringBuilder();
            String path = withoutMapCamera(u.getPath());
            if (path != null) {
                // `/p/X/` and `/p/X` are one page (a site can spell a
                // permalink both ways across its own navigations).
                if (path.length() > 1 && path.endsWith("/")) {
                    path = path.substring(0, path.length() - 1);
                }
                sb.append(path);
            }

            TreeMap<String, String> keep = new TreeMap<>();
            for (String name : u.getQueryParameterNames()) {
                if (name == null || name.isEmpty()) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.startsWith("utm_") || NOISE_PARAMS.contains(lower)) continue;
                keep.put(name, u.getQueryParameter(name));
            }
            if (!keep.isEmpty()) {
                char sep = '?';
                for (Map.Entry<String, String> e : keep.entrySet()) {
                    sb.append(sep).append(e.getKey()).append('=').append(e.getValue());
                    sep = '&';
                }
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * True when {@code a} and {@code b} (two {@link #pageIdentityKey}s) name
     * the same host + path and one's identity query is a subset of the
     * other's — every parameter of the smaller set is present in the larger
     * with the same value. Keys are built by {@link #pageKeyTail} (sorted,
     * noise dropped), so a plain split is exact. Equal keys are trivially a
     * refinement; callers short-circuit that case first.
     *
     * <p>The empty→non-empty case is the one this must NOT over-accept: a
     * "controller" path whose query IS the item — {@code /watch/}
     * → {@code /watch/?v=123}, {@code /photo/?fbid=}, {@code index.php?id=} —
     * is a hub-to-item navigation, not a refinement, and keeping the visit
     * there pinned the hub's captures over the item's and kept the hub's
     * title on the item until Gecko re-sent one. The subset test alone
     * accepts it (the empty set is a subset of everything). The two cases the
     * rule exists for both have a path that already NAMES the item:
     * a post {@code /p/<code>} → {@code /p/<code>/?l=1} (two segments),
     * and a playlist {@code watch?v=A} → {@code watch?v=A&list=} (params
     * on both sides). So an empty smaller set is a refinement only when the
     * path has at least two segments; a one-segment path gaining its first
     * query moves the visit. A heuristic, deliberately narrow on the
     * over-accept side: a wrongly moved visit costs a title reset Gecko
     * repairs on the next title event, a wrongly kept one mis-pins captures.
     *
     * <p>One relaxation on top: a {@link #POSITION_PARAMS} value may change
     * while everything else refines: a page that rewrites
     * {@code watch?v=X&list=L&index=1} to {@code …&index=2} on the same video
     * is still that video. Narrow on purpose: the relaxation applies only while
     * something else still names the item — another identity parameter on both
     * sides ({@code v=} here), or a path of at least two segments (a post's
     * {@code /p/<code>?img_index=1} → {@code ?img_index=2}, the carousel
     * swiped). Where the position is the only parameter of a one-segment path
     * ({@code viewer?index=1} → {@code ?index=2}) it IS the item, and the visit
     * moves as before.
     */
    static boolean isQueryRefinement(String a, String b) {
        int qa = a.indexOf('?');
        int qb = b.indexOf('?');
        String baseA = qa < 0 ? a : a.substring(0, qa);
        String baseB = qb < 0 ? b : b.substring(0, qb);
        if (!baseA.equals(baseB)) return false;
        Map<String, String> pa = keyParams(qa < 0 ? "" : a.substring(qa + 1));
        Map<String, String> pb = keyParams(qb < 0 ? "" : b.substring(qb + 1));
        if (refines(baseA, pa, pb)) return true;
        Map<String, String> ia = withoutPosition(pa);
        Map<String, String> ib = withoutPosition(pb);
        if (ia.size() == pa.size() && ib.size() == pb.size()) return false;
        if ((ia.isEmpty() || ib.isEmpty()) && pathSegments(baseA) < 2) return false;
        return refines(baseA, ia, ib);
    }

    /** The subset test of {@link #isQueryRefinement} over parsed params of
     *  two keys that share {@code base}, with its one-segment guard. */
    private static boolean refines(String base, Map<String, String> pa,
                                   Map<String, String> pb) {
        Map<String, String> small = pa.size() <= pb.size() ? pa : pb;
        Map<String, String> large = small == pa ? pb : pa;
        if (small.isEmpty() && !large.isEmpty() && pathSegments(base) < 2) {
            return false;
        }
        for (Map.Entry<String, String> e : small.entrySet()) {
            String v = large.get(e.getKey());
            if (v == null || !v.equals(e.getValue())) return false;
        }
        return true;
    }

    /** {@code params} minus {@link #POSITION_PARAMS} (matched
     *  case-insensitively, like the noise list); the same map when it holds
     *  none of them. */
    private static Map<String, String> withoutPosition(Map<String, String> params) {
        Map<String, String> out = null;
        for (String name : params.keySet()) {
            if (POSITION_PARAMS.contains(name.toLowerCase(Locale.ROOT))) {
                if (out == null) out = new HashMap<>(params);
                out.remove(name);
            }
        }
        return out == null ? params : out;
    }

    /** Non-empty {@code /}-separated segments after the host of a base key
     *  ({@code host/a/b/} → 2, {@code host/watch/} → 1, {@code host} → 0). */
    private static int pathSegments(String base) {
        int slash = base.indexOf('/');
        if (slash < 0) return 0;
        int n = 0;
        for (String seg : base.substring(slash + 1).split("/")) {
            if (!seg.isEmpty()) n++;
        }
        return n;
    }

    /** {@code path} minus its {@link #MAP_CAMERA_SEGMENT}s; the same string
     *  when it holds none (or is null). */
    private static String withoutMapCamera(String path) {
        if (path == null || (path.indexOf('@') < 0 && !path.contains("data=!"))) {
            return path;
        }
        List<String> kept = new ArrayList<>();
        for (String seg : path.split("/", -1)) {
            if (!MAP_CAMERA_SEGMENT.matcher(seg).matches()) kept.add(seg);
        }
        return String.join("/", kept);
    }

    /** Parses the {@code k=v&k=v} tail {@link #pageKeyTail} emits. */
    private static Map<String, String> keyParams(String query) {
        Map<String, String> out = new HashMap<>();
        if (query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) out.put(pair, "");
            else out.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
        return out;
    }

    /** Page-identity key: normalized host + path/identity-query, with the
     *  {@code #fragment}, tracking/noise params and {@code www.}/{@code m.} host
     *  spelling all ignored. Two URLs with the same key are the SAME document.
     *  null for an opaque/relative host. {@link #updateVisit} uses it for both
     *  visit-id re-anchoring and the Firefox-parity title/icon reset — it is the
     *  local equivalent of android-components' {@code isUrlSame}. */
    private static String pageIdentityKey(String uri) {
        String host = normalizedHost(uri);
        if (host == null) return null;
        return host + pageKeyTail(uri);
    }

    /**
     * Page-identity key for this tab's CURRENT url — the duplicate-tab
     * grouping key for the archive sweep. Reuses {@link #pageIdentityKey}
     * (the proven "same document" normalization: fragment + tracking-param
     * noise ignored), so two tabs opened from share links differing only in
     * {@code ?utm_*} count as duplicates. Null for an opaque/relative host —
     * such tabs never dupe-match.
     */
    @Nullable
    public String getPageIdentityKey() {
        return pageIdentityKey(getEntityUri());
    }

    /**
     * True when a capture made FOR the page {@code origin} belongs to the
     * page whose identity key is {@code pageKey} (a tab's
     * {@link #getPageIdentityKey}): the same key, one a query refinement
     * of the other, or two spellings of one item ({@link #sameItem}). The Captured sheet's second test for "this page", beside
     * the visit id: a parser stamps each item with the URL of the item's own
     * page ({@code /p/<code>}, {@code /@user/video/<id>},
     * {@code /<user>/status/<id>}), and a feed or profile captures its
     * items BEFORE the user opens one. Opening it moved the visit, the item
     * kept the feed's, and the page's own video sat behind "Earlier in this
     * tab" — or hidden under the fold, when the new page had captured an
     * avatar. A re-capture can't re-stamp it (the parser's sent-origin dedup
     * and the repository's first-capture-wins both drop it), so the sheet
     * asks the origin instead. Additive: it only adds captures to the page.
     */
    public static boolean originNamesPage(@Nullable String origin, @Nullable String pageKey) {
        if (origin == null || origin.isEmpty() || pageKey == null) return false;
        String key = pageIdentityKey(origin);
        if (key == null) return false;
        return key.equals(pageKey) || isQueryRefinement(key, pageKey) || sameItem(key, pageKey);
    }

    /**
     * True when a capture made for the page {@code origin} is ANOTHER item of
     * the site shown under {@code pageKey}: same host, and both addresses
     * carry an item id of the same form, and the ids differ. A swipe feed
     * loads the next clip while this one plays, so the next one carries this
     * page's visit: YouTube Shorts showed it as the page's one big video and
     * the clip on screen behind "Earlier in this tab". Ids of different forms
     * say nothing (a Facebook post's {@code pfbid…} against its video's
     * number).
     */
    public static boolean originNamesOtherItem(@Nullable String origin, @Nullable String pageKey) {
        if (origin == null || origin.isEmpty() || pageKey == null) return false;
        String key = pageIdentityKey(origin);
        if (key == null || !keyHost(key).equals(keyHost(pageKey))) return false;
        String a = itemId(key);
        String b = itemId(pageKey);
        if (a == null || b == null || a.equals(b)) return false;
        boolean digitsA = isDigits(a);
        return digitsA == isDigits(b) && (digitsA || a.length() == b.length());
    }

    /** Two spellings of one item on one host: {@code /p/<code>} and
     *  {@code /reels/<code>}, {@code /watch?v=<id>} and {@code /shorts/<id>}. */
    private static boolean sameItem(String keyA, String keyB) {
        String id = itemId(keyA);
        return id != null && id.equals(itemId(keyB)) && keyHost(keyA).equals(keyHost(keyB));
    }

    /**
     * The id of the item a page key names, or null: its {@code v} parameter,
     * else its last path segment, when shaped like an id. That is 12 digits or
     * more (a shorter number is a small site's database row, and a channel and
     * a video can share one), or 8 characters or more that mix letters with
     * digits or upper with lower case. Only the LAST segment: in
     * {@code /user2024/reels} the id-like part is the user.
     */
    @Nullable
    private static String itemId(String key) {
        int q = key.indexOf('?');
        if (q >= 0) {
            String v = keyParams(key.substring(q + 1)).get("v");
            if (isItemId(v)) return v;
        }
        String base = q < 0 ? key : key.substring(0, q);
        int slash = base.lastIndexOf('/');
        String last = slash < 0 ? null : base.substring(slash + 1);
        return isItemId(last) ? last : null;
    }

    private static boolean isItemId(@Nullable String s) {
        if (s == null || s.length() < 8) return false;
        boolean digit = false;
        boolean lower = false;
        boolean upper = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') digit = true;
            else if (c >= 'a' && c <= 'z') lower = true;
            else if (c >= 'A' && c <= 'Z') upper = true;
            else if (c != '-' && c != '_') return false;
        }
        if (!lower && !upper) return s.length() >= 12 && isDigits(s);
        return digit || lower && upper;
    }

    private static boolean isDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        }
        return true;
    }

    /** The host part of a page key. */
    private static String keyHost(String key) {
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) == '/' || key.charAt(i) == '?') return key.substring(0, i);
        }
        return key;
    }

    /** Current navigation-visit id for this tab. See {@link #mVisitId}. */
    public int getVisitId() {
        return mVisitId;
    }

    /** Wall-clock time of the most recent onLocationChange. See
     *  {@link #mLastNavigationTime} for the use case. */
    public long getLastNavigationTime() {
        return mLastNavigationTime;
    }

    /** What this tab remembers about app links: Stay, a block, the last ask. */
    public AppLinkMemory getAppLinkMemory() {
        return mAppLinkMemory;
    }

    public void setEntityState(GeckoSession.SessionState sessionState){
        mGeckoStateEntity.setSessionState(sessionState.toString());
    }

    public void setEntityState(String sessionState){
        mGeckoStateEntity.setSessionState(sessionState);
    }

    public void setEntityParentId(int id){
        mGeckoStateEntity.setParentId(id);
    }

    public void setEntityFullScreen(boolean fullScreen){
        mGeckoStateEntity.setFullScreen(fullScreen);
    }

    public void setEntityCanGoForward(boolean canGoForward){
        mGeckoStateEntity.setCanGoForward(canGoForward);
    }

    public void setEntityCanGoBackward(boolean canGoBackward){
        mGeckoStateEntity.setCanGoBackward(canGoBackward);
    }

    public void setEntityDesktop(boolean desktop){
        if(mGeckoSession != null){
            mGeckoSession.getSettings().setViewportMode(
                    desktop
                            ? GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                            : GeckoSessionSettings.VIEWPORT_MODE_MOBILE);
        }
        mGeckoStateEntity.setDesktop(desktop);
    }

    public String getEntityState(){
        return mGeckoStateEntity.getSessionState();
    }

    public GeckoSession.SessionState getState(){
        return GeckoSession.SessionState.fromString(mGeckoStateEntity.getSessionState());
    }

    public void setEntityPreview(String preview){
        mGeckoStateEntity.setPreview(preview);
    }

    public void setEntityUri(String uri) {
        if(!UrlStringUtils.isAboutBlank(uri))
            mGeckoStateEntity.setUri(uri);
    }

    public void setEntityIcon(String icon){
        mGeckoStateEntity.setIcon(icon);
    }

    public String getEntityIcon() {
        return mGeckoStateEntity.getIcon();
    }

    public void setEntityId(int id){
        mGeckoStateEntity.setId(id);
    }

    public int getEntityId() {
        return mGeckoStateEntity.getId();
    }

    public boolean isHome(){
        return mGeckoStateEntity.isHome();
    }

    public boolean canGoForward() {
        return mGeckoStateEntity.canGoForward();
    }

    public boolean canGoBackward() {
        return mGeckoStateEntity.canGoBackward();
    }

    public boolean isDesktop() {
        return mGeckoStateEntity.isDesktop();
    }

    public boolean isFullScreen() {
        return mGeckoStateEntity.isFullScreen();
    }

    public void setPendingAutoCompleteRequest(GeckoSession.PromptDelegate.AutocompleteRequest<?> request){
        mAutoCompleteRequest = request;
    }

    public void setPendingFilePrompt(GeckoSession.PromptDelegate.FilePrompt filePrompt){
        mFilePrompt = filePrompt;
    }

    public GeckoSession.PromptDelegate.AutocompleteRequest<?> getAutoCompleteRequest() {
        return mAutoCompleteRequest;
    }

    public GeckoSession.PromptDelegate.FilePrompt getFilePrompt(){
        return mFilePrompt;
    }

    /** The result awaiting the file prompt's outcome — travels WITH
     *  {@link #setPendingFilePrompt}'s prompt across the picker-activity
     *  round-trip, so the answer completes the prompt that launched the
     *  picker. There is no shared response slot any more; a prompt and its
     *  result move together or not at all. */
    private GeckoResult<GeckoSession.PromptDelegate.PromptResponse> mFilePromptResult;

    public void setPendingFileResult(GeckoResult<GeckoSession.PromptDelegate.PromptResponse> res) {
        mFilePromptResult = res;
    }

    /** Returns and clears the pending file result — consumed exactly once. */
    public GeckoResult<GeckoSession.PromptDelegate.PromptResponse> consumePendingFileResult() {
        GeckoResult<GeckoSession.PromptDelegate.PromptResponse> res = mFilePromptResult;
        mFilePromptResult = null;
        return res;
    }

    // ── Prompt flood breaker ────────────────────────────────────────────
    // The logic lives in PromptFloodGate (its own class so the prompt
    // harness can compile and drive the REAL ring — GeckoState itself drags
    // half the app's imports); these delegates keep the per-tab ownership.

    private final PromptFloodGate mPromptFloodGate = new PromptFloodGate();

    /** Called by the prompt manager each time it actually SHOWS a dialog. */
    public void recordPromptShown() {
        mPromptFloodGate.recordPromptShown();
    }

    /** True when showing one more dialog would exceed the flood budget. */
    public boolean isPromptFlooding() {
        return mPromptFloodGate.isPromptFlooding();
    }

    /**
     * The download this tab's page started (GeckoComponents.onExternalResponse),
     * held until the user answers the download dialog. A new one, or null,
     * closes the one it replaces: an unanswered response keeps its channel
     * open in Gecko.
     */
    public synchronized void setWebResponse(@Nullable WebResponse response) {
        WebResponse previous = mWebResponse;
        mWebResponse = response;
        mDownloadPromptShown = false;
        if (previous != null && previous != response) {
            closeResponse(previous);
        }
    }

    @Nullable
    public synchronized WebResponse getWebResponse() {
        return mWebResponse;
    }

    /**
     * Hands the pending download to the strategy that reads it. The slot is
     * empty after, so a later download on this tab, or the tab closing,
     * never closes a stream being read.
     */
    @Nullable
    public synchronized WebResponse takeWebResponse() {
        WebResponse response = mWebResponse;
        mWebResponse = null;
        mDownloadPromptShown = false;
        return response;
    }

    /**
     * True once per pending download: the caller shows its dialog. A
     * download from a tab that is not on screen waits for the tab to open.
     */
    public synchronized boolean claimDownloadPrompt() {
        if (mWebResponse == null || mDownloadPromptShown) {
            return false;
        }
        mDownloadPromptShown = true;
        return true;
    }

    private static void closeResponse(@NonNull WebResponse response) {
        if (response.body == null) {
            return;
        }
        try {
            response.body.close();
        } catch (IOException e) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "closing an unanswered download failed", e);
            }
        }
    }

    /**
     * Scales a bitmap down for thumbnail use: half width × half height
     * = 1/4 the pixels (~75% memory saved; still ~2.5 MB ARGB_8888 at
     * 1080p — the old "1/16" claim here was wrong, the divisor is 2).
     * Half resolution matches the ~half-screen-width tab-grid tile, so
     * don't shrink further for memory — the TabThumbnailStore's memory tier
     * is bounded in BYTES and evicts least-recently-used, which is where the
     * count is held. Recycles the original.
     */
    public static Bitmap scaleThumbnail(Bitmap source) {
        if (source == null) return null;
        int targetWidth = Math.max(1, source.getWidth() / THUMB_SCALE_DIVISOR);
        int targetHeight = Math.max(1, source.getHeight() / THUMB_SCALE_DIVISOR);
        Bitmap scaled = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true);
        if (scaled != source) {
            source.recycle();
        }
        return scaled;
    }
}
