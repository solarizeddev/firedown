package com.solarized.firedown.data.repository;


import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.lifecycle.MutableLiveData;
import com.solarized.firedown.data.capture.CaptureRenditions;
import com.solarized.firedown.data.CaptureFrameStore;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.MediaTagEntity;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.utils.BuildUtils;
import com.solarized.firedown.utils.DebugLog;
import com.solarized.firedown.utils.FileUriHelper;

import org.apache.commons.collections4.QueueUtils;
import org.apache.commons.collections4.queue.CircularFifoQueue;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.inject.Inject;
import javax.inject.Singleton;

@Singleton
public class BrowserDownloadRepository {

    private static final String TAG = BrowserDownloadRepository.class.getSimpleName();
    private static final int INTERCEPT_SIZE = 1024;

    /** Max Hamming distance (out of 64 bits) between two image perceptual
     *  hashes for them to count as the same picture. Small enough to avoid
     *  folding distinct images, loose enough to absorb scaling artefacts
     *  between sizes of the same image. */
    private static final int PHASH_MAX_DISTANCE = 8;

    private final Queue<BrowserDownloadEntity> mInterceptedList;
    private final MutableLiveData<List<BrowserDownloadEntity>> mMediatorData;

    /**
     * Coalesces list emissions. A media-heavy page (twitch/kick) can capture
     * 200+ items in a burst, and each {@code addValue} would otherwise re-sort
     * the whole list and dispatch a DiffUtil pass. We emit on the leading edge
     * (the first capture shows instantly) then throttle the rest to one
     * emission per {@link #EMIT_THROTTLE_MS} window (a single trailing flush),
     * collapsing the burst into a handful of updates. The capture sheet's
     * "scanning" spinner already signals ongoing work, so the small batching
     * latency is invisible.
     */
    private static final long EMIT_THROTTLE_MS = 175L;
    /**
     * Per tab, the last committed pre-commit resolution: {loadSeq, visitId}.
     * Captures stamped with that load sequence take that visit id — applied
     * to entries already in the list by {@link #resolvePendingVisit} and to
     * LATE arrivals in {@link #addValue} (a capture is probed for seconds
     * before it lands here, so at commit time the very capture that needed
     * re-stamping is usually still in flight). Guarded by mInterceptedList.
     */
    private final Map<Integer, int[]> mResolvedLoads = new HashMap<>();

    /** Per tab, {visitId, loadSeq} at the moment the browser named it ({@link #tabNamed}). Guarded by mInterceptedList. */
    private final Map<Integer, int[]> mFirstStamps = new HashMap<>();

    private static final Pattern MANIFEST_URL = Pattern.compile("\\.(?:mpd|m3u8)(?:[?#]|$)", Pattern.CASE_INSENSITIVE);
    private static final int SEEN_ON_VISIT_MAX = 64;
    /** uid of a listed manifest to the visit it was last asked for on ({@link #seenAgain}). Guarded by mInterceptedList. */
    private final Map<Integer, Integer> mSeenOnVisit = new HashMap<>();

    private final Object mEmitLock = new Object();
    private final Handler mEmitHandler = new Handler(Looper.getMainLooper());
    private long mLastEmit;
    private boolean mEmitScheduled;
    private final Runnable mEmitRunnable = () -> {
        synchronized (mEmitLock) {
            mEmitScheduled = false;
            mLastEmit = SystemClock.uptimeMillis();
        }
        doEmit();
    };

    @Inject
    public BrowserDownloadRepository() {
        mInterceptedList = QueueUtils.synchronizedQueue(new CircularFifoQueue<>(INTERCEPT_SIZE));
        mMediatorData = new MutableLiveData<>();
    }

    public MutableLiveData<List<BrowserDownloadEntity>> getData() {
        return mMediatorData;
    }

    private boolean isPresent(BrowserDownloadEntity oldEntity, BrowserDownloadEntity newEntity) {
        // Different tab → never the same entry
        if (oldEntity.getTabId() != newEntity.getTabId()) return false;

        // Same uid → exact dup, fast path
        if (oldEntity.getUid() == newEntity.getUid()) return true;

        // A subtitle track of a listed video: its address is one of the parts
        // that video folded, and it is a capture all the same.
        if (oldEntity.getCaptionOf() != 0 || newEntity.getCaptionOf() != 0) return false;

        String oldUrl = oldEntity.getFileUrl();
        String newUrl = newEntity.getFileUrl();
        if (oldUrl == null || newUrl == null) return false;

        // Identical URLs (uid hash collision possible but rare; still a dup)
        if (oldUrl.equals(newUrl)) return true;

        // URLs that differ only in fragment, trailing slash or "www."
        if (CaptureRenditions.trivial(oldUrl).equals(CaptureRenditions.trivial(newUrl))) return true;

        // One of the renditions the old capture already offers in its quality
        // picker (a fold, the bridge's source list, a parser's variants): the
        // wire fetching it on play, or the scrape reporting it, is that
        // capture again.
        if (CaptureRenditions.listsUrl(oldEntity, newUrl)) return true;

        // The same renditions, or one of them, under another scheme or token.
        if (CaptureRenditions.sameRenditions(oldEntity, newEntity)) return true;
        if (CaptureRenditions.isPart(oldEntity, newEntity)) return true;

        String oldMimeType = oldEntity.getMimeType();
        String newMimeType = newEntity.getMimeType();

        if (FileUriHelper.isImage(oldMimeType) && FileUriHelper.isImage(newMimeType)) {
            // Content-based de-dup. The native metadata reader stamps each image
            // with a perceptual hash (dHash) of its pixels; two URLs are the
            // same picture when those hashes are within a small Hamming distance
            // — independent of size, host or CDN, and with no URL-pattern rules.
            // 0 means "not hashed" (flat image / decode skipped), in which case
            // we rely on the exact-URL checks already done above.
            long a = oldEntity.getPHash();
            long b = newEntity.getPHash();
            if (a != 0 && b != 0 && Long.bitCount(a ^ b) <= PHASH_MAX_DISTANCE) {
                return true;
            }
        }

        return false;
    }

    public boolean isEmpty() {
        return mInterceptedList.isEmpty();
    }

    /**
     * The pre-probe duplicate test. {@code renditions} is how many qualities
     * the capture is about to offer: a capture with several is let through
     * past a listed SINGLE capture of the same URL, so it can take that
     * capture's place in {@link #addValue} — the scrape reporting one
     * &lt;source&gt; must not stop the bridge's whole source list.
     */
    public boolean contains(BrowserDownloadEntity browserDownloadEntity, int renditions) {
        synchronized (mInterceptedList) {
            for (BrowserDownloadEntity entity : mInterceptedList) {
                if (!isPresent(entity, browserDownloadEntity)) {
                    continue;
                }
                if (renditions > 1 && !entity.getHasVariants()) {
                    continue;
                }
                return true;
            }
            return false;
        }
    }

    public void addValue(BrowserDownloadEntity browserDownloadEntity) {
        boolean added = false;
        synchronized (mInterceptedList) {
            applyFirstStampLocked(browserDownloadEntity);
            applyResolvedLoadLocked(browserDownloadEntity);
            BrowserDownloadEntity match = null;
            for (BrowserDownloadEntity entity : mInterceptedList) {
                if (isPresent(entity, browserDownloadEntity)) {
                    match = entity;
                    break;
                }
            }
            if (match == null) {
                BrowserDownloadEntity sibling = null;
                for (BrowserDownloadEntity entity : mInterceptedList) {
                    if (CaptureRenditions.otherRendition(entity, browserDownloadEntity)) {
                        sibling = entity;
                        break;
                    }
                }
                if (sibling != null) {
                    // Another resolution of a video already listed: one
                    // capture with both, so its quality ⋮ offers the choice
                    // (see CaptureRenditions). The listed capture keeps its
                    // place, title and thumbnail.
                    Log.d(TAG, "addValue: folding rendition " + browserDownloadEntity.getFileUrl()
                            + " into " + sibling.getFileUrl());
                    mInterceptedList.remove(sibling);
                    mInterceptedList.add(foldRendition(sibling, browserDownloadEntity));
                } else {
                    Log.d(TAG, "addValue: " + browserDownloadEntity.getFileUrl() + " tab: " + browserDownloadEntity.getTabId() + " uid: " + browserDownloadEntity.getUid());
                    mInterceptedList.add(browserDownloadEntity);
                    absorbCoveredLocked(browserDownloadEntity);
                }
                added = true;
            } else if (CaptureRenditions.covers(browserDownloadEntity, match)) {
                // A capture with renditions whose URL a SINGLE capture already
                // took (the content script reported one <source> before the
                // bridge read the player's list): the richer one takes its
                // place, and any other rendition captured on its own goes too
                // (absorbCoveredLocked removes the match with them).
                Log.d(TAG, "addValue: capture with renditions replaces " + match.getFileUrl());
                mInterceptedList.add(browserDownloadEntity);
                absorbCoveredLocked(browserDownloadEntity);
                added = true;
            } else if (imagePixels(browserDownloadEntity) > imagePixels(match)) {
                // Same PICTURE, materially larger rendition — upgrade in place
                // instead of dropping the newcomer. The pHash dedup collapses
                // the same photo across URLs (by design), but first-wins
                // inverted quality on gallery pages that load a photo's
                // THUMBNAIL first and the full-size copy only when the user
                // opens it: the full-size copy would be discarded as a
                // "duplicate" of its own thumb.
                // Pixels come from the probed stream info ("WxH"), so a
                // URL-level dup (same bytes, equal pixels) never churns here,
                // and non-image matches compare 0 > 0 and keep the old
                // behavior. The pre-probe contains() gate only matches by
                // url/uid (pHash is 0 before the probe), so the larger copy is
                // always probed and reaches this comparison.
                Log.d(TAG, "addValue: upgrading same-image capture to larger rendition: "
                        + browserDownloadEntity.getFileUrl());
                mInterceptedList.remove(match);
                mInterceptedList.add(keepPageName(browserDownloadEntity, match));
                added = true;
            } else {
                // The same image again: when the page names this copy and not
                // the listed one, the listed one takes the name.
                added = fillPageNameLocked(match, browserDownloadEntity);
            }
        }
        // Throttled emit, outside the list lock (see scheduleEmit / mEmitRunnable).
        if (added) {
            scheduleEmit();
        }
    }

    /** Whether this very capture is listed: not dropped as a copy of another. */
    public boolean holds(BrowserDownloadEntity browserDownloadEntity) {
        synchronized (mInterceptedList) {
            for (BrowserDownloadEntity entity : mInterceptedList) {
                if (entity.getUid() == browserDownloadEntity.getUid()
                        && entity.getTabId() == browserDownloadEntity.getTabId()
                        && java.util.Objects.equals(entity.getFileUrl(), browserDownloadEntity.getFileUrl())) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * A capture of an image the page NAMES (the content script reports each
     * &lt;img&gt; with its alt, caption or card title) that a listed capture
     * of the same image already took without a name: the wire saw the
     * request first, and a wire capture asks the page nothing. The listed
     * capture takes the name and description. For a capture
     * {@link #contains} refused before its probe; {@link #addValue} does the
     * same for one that was probed.
     */
    public void adoptPageName(BrowserDownloadEntity named) {
        boolean changed = false;
        synchronized (mInterceptedList) {
            BrowserDownloadEntity match = null;
            for (BrowserDownloadEntity entity : mInterceptedList) {
                if (isPresent(entity, named)) {
                    match = entity;
                    break;
                }
            }
            if (match != null) {
                changed = fillPageNameLocked(match, named);
            }
        }
        if (changed) {
            scheduleEmit();
        }
    }

    /**
     * A manifest asked for again on another page of the tab: a live stream
     * opened from a list that was already playing it, on a site that changes
     * page without a load. From the second time on, the listed capture belongs
     * to the page where it plays now (the first can be the last request of the
     * page just left). A stream under a master is not seen here: a player asks
     * for the master once, and the extension drops the playlists it lists.
     */
    public void seenAgain(BrowserDownloadEntity again) {
        if (again.getVisitId() <= 0 || again.getPendingLoadSeq() > 0 || !isManifest(again.getFileUrl())) {
            return;
        }
        boolean changed = false;
        synchronized (mInterceptedList) {
            for (BrowserDownloadEntity listed : mInterceptedList) {
                if (!isPresent(listed, again) || CaptureRenditions.isTrackOf(listed, again)) {
                    continue;
                }
                if (listed.getVisitId() == again.getVisitId()) {
                    mSeenOnVisit.remove(listed.getUid());
                } else if (!Objects.equals(mSeenOnVisit.put(listed.getUid(), again.getVisitId()), again.getVisitId())) {
                    if (mSeenOnVisit.size() > SEEN_ON_VISIT_MAX) {
                        mSeenOnVisit.clear();
                    }
                } else {
                    mSeenOnVisit.remove(listed.getUid());
                    BrowserDownloadEntity copy = new BrowserDownloadEntity(listed);
                    copy.setVisitId(again.getVisitId());
                    copy.setPendingLoadSeq(0);
                    copy.setFileOrigin(again.getFileOrigin());
                    mInterceptedList.remove(listed);
                    mInterceptedList.add(copy);
                    changed = true;
                }
                break;
            }
        }
        if (changed) {
            scheduleEmit();
        }
    }

    private static boolean isManifest(String url) {
        return url != null && MANIFEST_URL.matcher(url).find();
    }

    /**
     * Gives {@code named}'s name to {@code listed} when it says more: a
     * capture listed with no name (only its URL's) takes the one a later
     * copy of the same file brings; a MEDIA capture listed with only the
     * page's title ({@code pageTitled}) takes only a name for the clip
     * itself, with its picture when it has one. The scan can report a clip
     * before its card has text, and the wire's copy a moment later is the
     * one that names it. Never the reverse, and a
     * page's title never replaces another page's. A copy takes the listed
     * capture's place: the listed entity may be on screen, and the list's
     * diff compares names. Caller holds mInterceptedList; true if the list
     * changed.
     */
    private boolean fillPageNameLocked(BrowserDownloadEntity listed, BrowserDownloadEntity named) {
        if (listed.isFileNameForced() || !named.isNamedByPage()
                || CaptureRenditions.isTrackOf(listed, named)) {
            return false;
        }
        boolean image = FileUriHelper.isImage(listed.getMimeType());
        if (listed.isNamedByPage() && (image || !listed.isPageTitled() || named.isPageTitled())) {
            return false;
        }
        String name = named.getFileName();
        if (name == null || name.isEmpty()) {
            return false;
        }
        BrowserDownloadEntity copy = new BrowserDownloadEntity(listed);
        copy.setFileName(name);
        copy.setNamedByPage(true);
        copy.setPageTitled(named.isPageTitled());
        String description = named.getFileDescription();
        if (description != null && !description.isEmpty()) {
            copy.setFileDescription(description);
        }
        String thumbnail = named.getFileThumbnail();
        if (!image && thumbnail != null && !thumbnail.isEmpty()) {
            copy.setFileThumbnail(thumbnail);
        }
        Log.d(TAG, "addValue: " + (image ? "page" : "clip") + " name for " + listed.getFileUrl());
        mInterceptedList.remove(listed);
        mInterceptedList.add(copy);
        return true;
    }

    /**
     * A later capture of a listed SABR video brings the streaming data the
     * page holds NOW: a reload, an accepted consent page or a new page load
     * mints a new streaming URL (its own session, its own expiry, its n
     * solved with the player the page runs then), while the listed entry
     * keeps the first one, so a download started after a reload used a URL
     * captured before it. The fresh SABR fields take the listed entry's
     * place; its name, picture and qualities stay. A copy replaces it in the
     * copy, since the listed entity may be on screen.
     */
    public void refreshSabr(BrowserDownloadEntity fresh) {
        String url = fresh.getSabrUrl();
        if (url == null || url.isEmpty() || fresh.getSabrConfig() == null) {
            return;
        }
        boolean changed = false;
        synchronized (mInterceptedList) {
            BrowserDownloadEntity listed = null;
            for (BrowserDownloadEntity entity : mInterceptedList) {
                if (isPresent(entity, fresh)) {
                    listed = entity;
                    break;
                }
            }
            // Only a SABR entry takes SABR data (a live stream's HLS entry has
            // the same identity), and only from a capture no older than it: a
            // slow inspect task of an earlier page load must not undo a newer.
            if (listed != null && listed.getSabrUrl() != null && !url.equals(listed.getSabrUrl())
                    && fresh.getUpdateTime() >= listed.getUpdateTime()) {
                BrowserDownloadEntity copy = new BrowserDownloadEntity(listed);
                copy.setSabrUrl(url);
                copy.setSabrConfig(fresh.getSabrConfig());
                if (fresh.getSabrClientVersion() != null) {
                    copy.setSabrClientVersion(fresh.getSabrClientVersion());
                }
                if (fresh.getSabrPoToken() != null) {
                    copy.setSabrPoToken(fresh.getSabrPoToken());
                }
                if (fresh.getSabrVisitorData() != null) {
                    copy.setSabrVisitorData(fresh.getSabrVisitorData());
                }
                // The queue has no positional replace: the copy goes in as the
                // newest entry, as fillPageNameLocked's does.
                copy.setUpdateTime(fresh.getUpdateTime());
                mInterceptedList.remove(listed);
                mInterceptedList.add(copy);
                DebugLog.d(TAG, "refreshSabr: newer streaming URL for " + listed.getFileUrl());
                changed = true;
            }
        }
        if (changed) {
            scheduleEmit();
        }
    }

    /** {@code larger} taking {@code listed}'s place keeps the name the page
     *  gave the listed copy when it has none of its own. */
    private static BrowserDownloadEntity keepPageName(BrowserDownloadEntity larger,
                                                      BrowserDownloadEntity listed) {
        if (larger.isNamedByPage() || !listed.isNamedByPage()) {
            return larger;
        }
        larger.setFileName(listed.getFileName());
        larger.setNamedByPage(true);
        // ...and whether that name was only the page's title (keepsCapturedName).
        larger.setPageTitled(listed.isPageTitled());
        String description = listed.getFileDescription();
        if (description != null && !description.isEmpty()) {
            larger.setFileDescription(description);
        }
        return larger;
    }

    /**
     * The navigation this tab was loading just COMMITTED and moved the visit
     * id: every capture stamped with that load's sequence (it arrived before
     * the commit — a document-filter parser's emit) is re-stamped with the id
     * it should have carried, so the page's own video pins first instead of
     * sorting under thumbnails captured after the commit. Remembered per tab
     * for captures that are still being probed (see mResolvedLoads).
     */
    public void resolvePendingVisit(int tabId, int loadSeq, int visitId) {
        if (loadSeq <= 0 || visitId <= 0) {
            return;
        }
        int restamped = 0;
        synchronized (mInterceptedList) {
            mResolvedLoads.put(tabId, new int[] {loadSeq, visitId});
            for (BrowserDownloadEntity entity : mInterceptedList) {
                if (applyResolvedLoadLocked(entity)) {
                    restamped++;
                }
            }
        }
        DebugLog.d("VisitTrace", "resolve tab=" + tabId + " load=" + loadSeq
                + " -> visit=" + visitId + " restamped=" + restamped);
        if (restamped > 0) {
            scheduleEmit();
        }
    }

    /**
     * The browser said which tab {@code tabId} is. A new tab's first captures
     * can come before that, belong to no tab yet and carry no visit: they take
     * the tab's own, listed ones now and those still being probed on arrival.
     */
    public void tabNamed(int tabId, int visitId, int loadSeq) {
        boolean changed = false;
        synchronized (mInterceptedList) {
            mFirstStamps.put(tabId, new int[] {visitId, visitId > 0 ? 0 : loadSeq});
            for (BrowserDownloadEntity entity : mInterceptedList) {
                if (applyFirstStampLocked(entity)) {
                    applyResolvedLoadLocked(entity);
                    changed = true;
                }
            }
        }
        if (changed) {
            scheduleEmit();
        }
    }

    /** True if the capture had neither a visit nor a load and took the tab's
     *  first ones. Caller holds mInterceptedList. */
    private boolean applyFirstStampLocked(BrowserDownloadEntity entity) {
        int[] first = mFirstStamps.get(entity.getTabId());
        if (first == null || entity.getVisitId() != 0 || entity.getPendingLoadSeq() != 0) {
            return false;
        }
        entity.setVisitId(first[0]);
        entity.setPendingLoadSeq(first[1]);
        return first[0] != 0 || first[1] != 0;
    }

    /** Applies the tab's remembered resolution to one entity; true if its
     *  visit id changed. Caller holds mInterceptedList. */
    private boolean applyResolvedLoadLocked(BrowserDownloadEntity entity) {
        int seq = entity.getPendingLoadSeq();
        if (seq <= 0) {
            return false;
        }
        int[] resolved = mResolvedLoads.get(entity.getTabId());
        if (resolved == null || resolved[0] != seq || entity.getVisitId() == resolved[1]) {
            return false;
        }
        entity.setVisitId(resolved[1]);
        return true;
    }

    /** Drops the single captures {@code rich} offers as renditions or
     *  folded as files of its clip; when rich has only the page's title and
     *  one of them names the clip, rich takes that name. Caller holds
     *  mInterceptedList. */
    private void absorbCoveredLocked(BrowserDownloadEntity rich) {
        if (!rich.getHasVariants() && !CaptureRenditions.hasSiblings(rich)) {
            return;
        }
        BrowserDownloadEntity named = null;
        Iterator<BrowserDownloadEntity> it = mInterceptedList.iterator();
        while (it.hasNext()) {
            BrowserDownloadEntity entity = it.next();
            if (!CaptureRenditions.covers(rich, entity)) {
                continue;
            }
            if (named == null && entity.isNamedByPage() && !entity.isPageTitled()
                    && !CaptureRenditions.isTrackOf(rich, entity)) {
                named = entity;
            }
            it.remove();
        }
        if (named != null) {
            fillPageNameLocked(rich, named);
        }
    }

    /**
     * {@code listed} with {@code incoming}'s rendition added. A copy: the
     * listed entity and its streams may be on screen. Every rendition names
     * its own file (a probed single file's stream carries no URL — the
     * capture's own URL is the file) and its own size (the capture's length
     * was that file's), and the capture-level length and quality tag, which
     * described one file, go.
     */
    private static BrowserDownloadEntity foldRendition(BrowserDownloadEntity listed,
                                                       BrowserDownloadEntity incoming) {
        BrowserDownloadEntity merged = new BrowserDownloadEntity(listed);
        ArrayList<StreamEntity> streams = new ArrayList<>();
        addRenditions(streams, listed);
        addRenditions(streams, incoming);
        merged.setStreams(streams);
        merged.setHasVariants(streams.size() > 1);
        merged.setFileLength(0);
        ArrayList<MediaTagEntity> tags = new ArrayList<>();
        if (listed.getTags() != null) {
            for (MediaTagEntity tag : listed.getTags()) {
                if (tag != null && tag.getType() != MediaTagEntity.TYPE_QUALITY) {
                    tags.add(tag);
                }
            }
        }
        merged.setTags(tags);
        return merged;
    }

    private static void addRenditions(List<StreamEntity> out, BrowserDownloadEntity capture) {
        List<StreamEntity> streams = capture.getStreams();
        if (streams == null) {
            return;
        }
        boolean oneFile = streams.size() == 1;
        for (StreamEntity stream : streams) {
            if (stream == null) {
                continue;
            }
            StreamEntity copy = new StreamEntity(stream);
            String url = copy.getStreamUrl();
            if (url == null || url.isEmpty()) {
                copy.setStreamUrl(capture.getFileUrl());
            }
            if (oneFile && copy.getByteSize() <= 0 && capture.getFileLength() > 0) {
                copy.setByteSize(capture.getFileLength());
            }
            out.add(copy);
        }
    }

    /** Resolution WxH pattern in a probed image stream's info string
     *  (the probe formats "1024x768"; SVG carries a prefix). */
    private static final Pattern RESOLUTION_RE = Pattern.compile("(\\d{1,5})\\s*x\\s*(\\d{1,5})");

    /**
     * Pixel area of a captured IMAGE entity, parsed from its probed stream
     * info. 0 = unknown/not an image — callers compare with {@code >}, so an
     * unknown never displaces anything and is never displaced by another
     * unknown.
     */
    private static long imagePixels(BrowserDownloadEntity entity) {
        if (!FileUriHelper.isImage(entity.getMimeType())) {
            return 0L;
        }
        List<StreamEntity> streams = entity.getStreams();
        if (streams == null || streams.isEmpty()) {
            return 0L;
        }
        String info = streams.get(0).getInfo();
        if (info == null) {
            return 0L;
        }
        Matcher m = RESOLUTION_RE.matcher(info);
        if (!m.find()) {
            return 0L;
        }
        try {
            return Long.parseLong(m.group(1)) * Long.parseLong(m.group(2));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    public void postComplete() {
        // Force an immediate emit (e.g. a download finished) and reset the
        // throttle window so a following capture burst still gets its leading edge.
        synchronized (mEmitLock) {
            mEmitHandler.removeCallbacks(mEmitRunnable);
            mEmitScheduled = false;
            mLastEmit = SystemClock.uptimeMillis();
        }
        doEmit();
    }

    public void postClear() {
        synchronized (mEmitLock) {
            mEmitHandler.removeCallbacks(mEmitRunnable);
            mEmitScheduled = false;
            mLastEmit = SystemClock.uptimeMillis();
        }
        synchronized (mInterceptedList) {
            mInterceptedList.clear();
        }
        CaptureFrameStore.clear();
        mMediatorData.postValue(null);
    }

    public void trimTabs(int tabId) {
        synchronized (mInterceptedList) {
            mInterceptedList.removeIf(entity -> entity.getTabId() == tabId);
            mResolvedLoads.remove(tabId);
            mFirstStamps.remove(tabId);
        }
        CaptureFrameStore.removeTab(tabId);
    }

    /**
     * A frame decoded for a listed capture the page gave no poster (see
     * {@link CaptureFrameStore}): a copy naming it takes the listed one's
     * place (the listed entity may be on screen). The picture is
     * kept only then, under the list's lock: a capture already gone (its tab
     * closed), folded away or given a picture by a later copy leaves nothing
     * in memory.
     */
    /**
     * Whether {@code captured} is still listed with no picture, or still with the
     * one that {@code failed} to load (a frame read for it is not wasted).
     */
    public boolean needsCaptureFrame(BrowserDownloadEntity captured, @Nullable String failed) {
        synchronized (mInterceptedList) {
            for (BrowserDownloadEntity listed : mInterceptedList) {
                if (listed.getUid() == captured.getUid() && listed.getTabId() == captured.getTabId()) {
                    String thumbnail = listed.getFileThumbnail();
                    return thumbnail == null || thumbnail.isEmpty() || thumbnail.equals(failed);
                }
            }
        }
        return false;
    }

    public void setCaptureFrame(BrowserDownloadEntity captured, @Nullable String failed, byte[] jpeg) {
        boolean changed = false;
        synchronized (mInterceptedList) {
            BrowserDownloadEntity match = null;
            for (BrowserDownloadEntity listed : mInterceptedList) {
                if (listed.getUid() == captured.getUid() && listed.getTabId() == captured.getTabId()) {
                    match = listed;
                    break;
                }
            }
            String thumbnail = match != null ? match.getFileThumbnail() : null;
            if (match != null && (thumbnail == null || thumbnail.isEmpty() || thumbnail.equals(failed))) {
                BrowserDownloadEntity copy = new BrowserDownloadEntity(match);
                copy.setFileThumbnail(CaptureFrameStore.put(match.getTabId(), match.getUid(), jpeg));
                // The queue has no slots: as every copy here, it goes to the
                // newest end (it only delays its own eviction).
                mInterceptedList.remove(match);
                mInterceptedList.add(copy);
                changed = true;
            }
        }
        if (changed) {
            scheduleEmit();
        }
    }

    /**
     * Leading + trailing throttle. The first call after a quiet period emits
     * immediately; calls within the window schedule a single trailing flush so
     * a capture burst collapses into one emission per window.
     */
    private void scheduleEmit() {
        synchronized (mEmitLock) {
            long now = SystemClock.uptimeMillis();
            long sinceLast = now - mLastEmit;
            if (sinceLast < EMIT_THROTTLE_MS) {
                if (!mEmitScheduled) {
                    mEmitScheduled = true;
                    mEmitHandler.postDelayed(mEmitRunnable, EMIT_THROTTLE_MS - sinceLast);
                }
                return;
            }
            mEmitHandler.removeCallbacks(mEmitRunnable);
            mEmitScheduled = false;
            mLastEmit = now;
            // leading edge — emit below, outside the lock
        }
        doEmit();
    }

    private void doEmit() {
        List<BrowserDownloadEntity> sortedList;
        // Snapshot+sort under the list lock — the trailing flush runs on the
        // main thread, so it can't rely on a caller already holding it.
        synchronized (mInterceptedList) {
            if (BuildUtils.hasAndroid14()) {
                sortedList = mInterceptedList.stream()
                        .sorted(Collections.reverseOrder())
                        .toList();
            } else {
                sortedList = mInterceptedList.stream()
                        .sorted(Collections.reverseOrder())
                        .collect(Collectors.toList());
            }
        }
        mMediatorData.postValue(sortedList);
    }

}