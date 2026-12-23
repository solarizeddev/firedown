package com.solarized.firedown.data.models;

import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MediatorLiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.Transformations;
import androidx.lifecycle.ViewModel;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.Preferences;
import com.solarized.firedown.data.capture.CaptureChoice;
import com.solarized.firedown.data.capture.CaptureFacts;
import com.solarized.firedown.data.capture.CaptureItem;
import com.solarized.firedown.data.capture.CaptureMark;
import com.solarized.firedown.data.capture.CaptureSections;
import com.solarized.firedown.data.capture.CaptureSections.BatchSummary;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.CaptureDownloadState;
import com.solarized.firedown.data.entity.OptionEntity;
import com.solarized.firedown.data.repository.BrowserDownloadRepository;
import com.solarized.firedown.data.repository.DownloadDataRepository;
import com.solarized.firedown.data.repository.GeckoStateDataRepository;
import com.solarized.firedown.data.repository.LiveProgressStore;
import com.solarized.firedown.ffmpegutils.FFmpegEntity;
import com.solarized.firedown.ffmpegutils.FFmpegUtils;
import com.solarized.firedown.geckoview.GeckoRuntimeHelper;
import com.solarized.firedown.geckoview.GeckoState;
import com.solarized.firedown.geckoview.PriorityTaskThreadPoolExecutor;
import com.solarized.firedown.manager.DownloadRequest;
import com.solarized.firedown.utils.DebugLog;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.WebUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import javax.inject.Inject;

import dagger.hilt.android.lifecycle.HiltViewModel;

@HiltViewModel
public class BrowserDownloadViewModel extends ViewModel {

    private final BrowserDownloadRepository mBrowserDownloadRepository;
    private final GeckoRuntimeHelper mGeckoRuntimeHelper;
    private final GeckoStateDataRepository mGeckoStateDataRepository;
    private final PriorityTaskThreadPoolExecutor mPriorityExecutor;
    private final MutableLiveData<Integer> mObservableBrowserType = new MutableLiveData<>();

    /** The sheet's items: the capture list built into sections, with each
     *  capture's download mark. Rebuilt when either input moves. */
    private final MediatorLiveData<List<CaptureItem>> mItems = new MediatorLiveData<>();
    /** The status query's input; re-posted only when its value changes, since
     *  every post starts a new Room query. */
    private final MutableLiveData<MarksQuery> mMarksQuery = new MutableLiveData<>();
    private final MutableLiveData<BatchSummary> mBatchSummary = new MutableLiveData<>();

    @Nullable private Snapshot mSnapshot;
    /** Whether the fold is open: the user's last tap, or the sheet's own
     *  choice. Null until either, which is closed. While the page shown now
     *  lists nothing (no page, or nothing caught yet) the fold is open
     *  whatever this says, and can't be closed: the
     *  earlier captures are all there is (CaptureSections.earlierOpen). That
     *  opening LATCHES here (rebuild), so a capture landing on the page a
     *  moment later doesn't snap the list shut under the user. The view model
     *  is the sheet's own, so every opening of the sheet starts over, and a
     *  rotation keeps the state. */
    @Nullable private Boolean mEarlierOpen;
    @NonNull private Map<String, CaptureMark> mMarksByUrl = Collections.emptyMap();

    /** The captures of the batch this sheet dispatched, by uid, in dispatch
     *  order. Held as entities, not uids: the list limit or a closed fold
     *  can take a batch member out of the shown list, and its mark must
     *  still count. */
    private final LinkedHashMap<Integer, BrowserDownloadEntity> mBatch = new LinkedHashMap<>();
    /** Batch members whose download row has been seen. One that was seen and
     *  is gone was deleted from Downloads, and leaves the batch — otherwise
     *  the card would count it as pending forever. */
    private final Set<Integer> mBatchSeen = new HashSet<>();

    private final SharedPreferences mPreferences;
    private final LiveProgressStore mLiveProgress;

    private final MutableLiveData<Started> mStarted = new MutableLiveData<>();
    /** The download the last tap started. */
    @Nullable private Tap mTap;
    /** The rows behind the marks, and the pages they were asked for; null
     *  until the current query has answered. */
    @Nullable private List<CaptureDownloadState> mRows;

    /** Sites the fold row lists at most; the line ellipsizes long before. */
    private static final int MAX_FOLD_DOMAINS = 8;

    @Inject
    public BrowserDownloadViewModel(
            BrowserDownloadRepository repository,
            DownloadDataRepository downloadDataRepository,
            GeckoRuntimeHelper geckoRuntimeHelper,
            GeckoStateDataRepository geckoStateDataRepository,
            PriorityTaskThreadPoolExecutor priorityExecutor,
            SharedPreferences preferences) {

        this.mBrowserDownloadRepository = repository;
        this.mGeckoRuntimeHelper = geckoRuntimeHelper;
        this.mGeckoStateDataRepository = geckoStateDataRepository;
        this.mPriorityExecutor = priorityExecutor;
        this.mPreferences = preferences;
        this.mLiveProgress = downloadDataRepository.liveProgress();

        // Use Transformations.switchMap to react to limit changes
        LiveData<Snapshot> snapshots = Transformations.switchMap(mObservableBrowserType, limit ->
                Transformations.map(mBrowserDownloadRepository.getData(), entities ->
                        snapshot(entities, limit)
                )
        );
        LiveData<Map<String, CaptureMark>> marks = Transformations.switchMap(mMarksQuery, query -> {
            mRows = null;
            if (query.origins.isEmpty()) {
                return new MutableLiveData<>(Collections.emptyMap());
            }
            // The rows, and the running downloads' live progress (a tick is
            // not a row write any more — LiveProgressStore): either moving
            // rebuilds the marks.
            com.solarized.firedown.data.repository.LiveProgressStore store = downloadDataRepository.liveProgress();
            LiveData<List<com.solarized.firedown.data.entity.CaptureDownloadState>> rows =
                    downloadDataRepository.getCaptureStatesLive(query.safe, query.origins);
            androidx.lifecycle.MediatorLiveData<Map<String, CaptureMark>> byUrl = new androidx.lifecycle.MediatorLiveData<>();
            java.util.concurrent.atomic.AtomicReference<List<com.solarized.firedown.data.entity.CaptureDownloadState>> last =
                    new java.util.concurrent.atomic.AtomicReference<>();
            byUrl.addSource(rows, r -> {
                last.set(r);
                mRows = r;
                byUrl.setValue(CaptureSections.marksByUrl(r, store));
            });
            byUrl.addSource(store.changes(), v -> {
                if (last.get() != null) byUrl.setValue(CaptureSections.marksByUrl(last.get(), store));
            });
            return byUrl;
        });
        mItems.addSource(snapshots, snapshot -> {
            mSnapshot = snapshot;
            updateMarksQuery();
            rebuild();
        });
        mItems.addSource(marks, byUrl -> {
            mMarksByUrl = byUrl != null ? byUrl : Collections.emptyMap();
            rebuild();
        });
    }

    public LiveData<List<CaptureItem>> getCaptureItems(int limit) {
        mObservableBrowserType.postValue(limit);
        return mItems;
    }

    /** The batch card's counts, or null while no batch is in flight. */
    public LiveData<BatchSummary> getBatchSummary() {
        return mBatchSummary;
    }

    /**
     * Remember the captures the sheet just sent to Downloads as one batch, so
     * the card above the list can count them down. A single download needs no
     * card (its row says it), so fewer than two captures clear the batch.
     */
    public void startBatch(@NonNull Collection<BrowserDownloadEntity> captures) {
        mBatch.clear();
        mBatchSeen.clear();
        if (captures.size() >= 2) {
            for (BrowserDownloadEntity e : captures) {
                if (e != null) {
                    mBatch.put(e.getUid(), e);
                }
            }
        }
        if (!mBatch.isEmpty()) {
            mTap = null;   // the batch's card takes the place
        }
        updateMarksQuery();
        rebuild();
    }

    // ── The standing choice ──────────────────────────────────────────────

    /** "Quality: 1080p · Captions: My language", remembered. */
    @NonNull
    public CaptureChoice.Setting getSetting() {
        Locale locale = Locale.getDefault();
        return new CaptureChoice.Setting(
                mPreferences.getInt(Preferences.CAPTURE_MAX_QUALITY, CaptureChoice.BEST),
                mPreferences.getBoolean(Preferences.CAPTURE_CAPTIONS, false),
                List.of(locale.toLanguageTag(), locale.getLanguage()));
    }

    public void setMaxQuality(int maxQuality) {
        mPreferences.edit().putInt(Preferences.CAPTURE_MAX_QUALITY, maxQuality).apply();
        rebuild();
    }

    public void setCaptions(boolean captions) {
        mPreferences.edit().putBoolean(Preferences.CAPTURE_CAPTIONS, captions).apply();
        rebuild();
    }

    // ── The download a tap just started ──────────────────────────────────

    /** The card "Downloading in 1080p · Change", or null for none. */
    public LiveData<Started> getStarted() {
        return mStarted;
    }

    /**
     * A tap is about to start {@code request} for this capture: its card.
     * Call BEFORE the start, so the row it adds can be told from the rows of
     * earlier downloads of the same video.
     *
     * @return false when it gets no card: nothing about it can be changed, or
     *         a batch is still counting down there
     */
    public boolean trackStarted(@NonNull BrowserDownloadEntity capture, @NonNull DownloadRequest request,
                                @NonNull List<DownloadRequest> captions) {
        Snapshot snapshot = mSnapshot;
        if (snapshot == null || !choiceOf(snapshot).apply(capture).options) {
            return false;
        }
        BatchSummary batch = mBatchSummary.getValue();
        if (batch != null && !batch.isDone()) {
            return false;
        }
        mBatch.clear();
        mBatchSeen.clear();
        // Rows nobody is watching (the options page covers the list) or not
        // answered yet can't tell the new one apart: no Change then.
        Set<Integer> known = null;
        MarksQuery query = mMarksQuery.getValue();
        if (mRows != null && query != null && query.origins.contains(capture.getFileOrigin())
                && mItems.hasActiveObservers()) {
            known = new HashSet<>();
            for (CaptureDownloadState row : mRows) {
                if (request.getUrl().equals(row.url)) known.add(row.uid);
            }
        }
        mTap = new Tap(capture, request.getUrl(), qualityOf(capture, request), known, captions);
        updateBatchSummary();
        updateStarted();
        return true;
    }

    /** The captions the last tap already saved with this capture: Change
     *  must not save them a second time. */
    public boolean alreadySaved(@NonNull BrowserDownloadEntity capture, @NonNull DownloadRequest caption) {
        return mTap != null && mTap.capture.getUid() == capture.getUid()
                && mTap.captions.contains(caption.getUrl());
    }

    /** The quality a request fetches: its frame size, else the label of the
     *  rendition it names. Null for sound alone, and when nothing says. */
    @Nullable
    private static String qualityOf(@NonNull BrowserDownloadEntity capture, @NonNull DownloadRequest request) {
        String quality = CaptureFacts.qualityOfResolution(request.getResolution());
        if (quality != null || !CaptureSections.isVideo(capture)) return quality;
        List<FFmpegEntity> streams = capture.getStreams();
        if (streams == null || streams.size() < 2) {
            return CaptureFacts.quality(capture, FFmpegUtils.FFmpegEntityComparator);
        }
        for (FFmpegEntity stream : streams) {
            if (stream != null && request.getUrl().equals(stream.getStreamUrl())) {
                return CaptureFacts.quality(capture, stream);
            }
        }
        return null;
    }

    private void updateStarted() {
        Tap tap = mTap;
        if (tap == null) {
            if (mStarted.getValue() != null) mStarted.setValue(null);
            return;
        }
        List<CaptureDownloadState> rows = new ArrayList<>();
        if (mRows != null) {
            for (CaptureDownloadState r : mRows) {
                if (tap.url.equals(r.url) && (tap.known == null || !tap.known.contains(r.uid))) {
                    rows.add(r);
                }
            }
        }
        CaptureMark mark = CaptureSections.marksByUrl(rows, mLiveProgress).get(tap.url);
        // Only a row known to be this tap's may be replaced: not with two new
        // ones (two quick taps on one video), nor when the earlier rows of
        // this video weren't known.
        boolean own = tap.known != null && rows.size() == 1;
        if (rows.isEmpty() && tap.seen) {
            // Deleted from Downloads: nothing left to say about it.
            mTap = null;
            mStarted.setValue(null);
            return;
        }
        tap.seen |= !rows.isEmpty();
        Started started = new Started(tap.capture, tap.quality, mark,
                own && CaptureMark.canBeReplaced(mark)
                        ? new OptionEntity.Replaced(rows.get(0).uid, tap.url) : null);
        if (!started.equals(mStarted.getValue())) {
            mStarted.setValue(started);
        }
    }

    /** One tap's download, as the card tells it. */
    public static final class Started {
        @NonNull public final BrowserDownloadEntity capture;
        /** "1080p", or null when nothing says. */
        @Nullable public final String quality;
        /** What its row says; null before there is one. */
        @Nullable public final CaptureMark mark;
        /** What Change replaces; null when it may not (CaptureMark#canBeReplaced). */
        @Nullable public final OptionEntity.Replaced replaceable;

        Started(@NonNull BrowserDownloadEntity capture, @Nullable String quality,
                @Nullable CaptureMark mark, @Nullable OptionEntity.Replaced replaceable) {
            this.capture = capture;
            this.quality = quality;
            this.mark = mark;
            this.replaceable = replaceable;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Started s && s.capture.getUid() == capture.getUid()
                    && Objects.equals(s.replaceable, replaceable) && Objects.equals(s.quality, quality)
                    && Objects.equals(s.mark, mark);
        }

        @Override
        public int hashCode() {
            return Objects.hash(capture.getUid(), quality, mark, replaceable);
        }
    }

    private static final class Tap {
        final BrowserDownloadEntity capture;
        final String url;
        final String quality;
        /** The rows this URL had before the tap; null when unknown. */
        final Set<Integer> known;
        final Set<String> captions = new HashSet<>();
        boolean seen;

        Tap(BrowserDownloadEntity capture, String url, String quality, Set<Integer> known,
            List<DownloadRequest> captions) {
            for (DownloadRequest caption : captions) this.captions.add(caption.getUrl());
            this.capture = capture;
            this.url = url;
            this.quality = quality;
            this.known = known;
        }
    }

    /** Open the fold if it's closed, close it if it's open. */
    public void toggleEarlier() {
        Snapshot snapshot = mSnapshot;
        // Nothing of the page above the fold: it is a heading, not a toggle.
        if (snapshot == null || snapshot.currentTotal == 0) {
            return;
        }
        mEarlierOpen = !isEarlierOpen(snapshot);
        rebuild();
    }

    private boolean isEarlierOpen(@NonNull Snapshot snapshot) {
        return CaptureSections.earlierOpen(mEarlierOpen, snapshot.currentTotal);
    }

    private void updateMarksQuery() {
        List<BrowserDownloadEntity> watched = new ArrayList<>();
        boolean safe = false;
        if (mSnapshot != null) {
            watched.addAll(mSnapshot.shown);
            safe = mSnapshot.incognito;
        }
        watched.addAll(mBatch.values());
        MarksQuery query = new MarksQuery(safe, CaptureSections.origins(watched));
        if (!query.equals(mMarksQuery.getValue())) {
            mMarksQuery.setValue(query);
        }
    }

    private void rebuild() {
        Snapshot snapshot = mSnapshot;
        if (snapshot == null) {
            return;
        }
        // Latched, not only computed: once open because the page listed
        // nothing, the page's first capture must not close the earlier ones
        // the user is looking at.
        if (snapshot.currentTotal == 0 && snapshot.earlierTotal > 0) {
            mEarlierOpen = true;
        }
        Map<Integer, CaptureMark> marks = CaptureSections.marksByUid(snapshot.shown, mMarksByUrl);
        final Set<BrowserDownloadEntity> current = snapshot.current;
        CaptureSections.Earlier earlier = snapshot.earlierTotal == 0
                ? CaptureSections.Earlier.NONE
                : new CaptureSections.Earlier(snapshot.earlierTotal, isEarlierOpen(snapshot),
                        snapshot.currentTotal > 0, snapshot.earlierDomains,
                        snapshot.earlierPreview);
        mItems.setValue(CaptureSections.build(snapshot.shown,
                current::contains,
                snapshot.currentImages, snapshot.earlierImages,
                earlier, marks, choiceOf(snapshot)));
        updateBatchSummary();
        updateStarted();
    }

    @NonNull
    private java.util.function.Function<BrowserDownloadEntity, CaptureChoice> choiceOf(@NonNull Snapshot snapshot) {
        CaptureChoice.Setting setting = getSetting();
        return e -> CaptureChoice.of(e, setting, snapshot.captions, FFmpegUtils.FFmpegEntityComparator);
    }

    private void updateBatchSummary() {
        if (mBatch.isEmpty()) {
            if (mBatchSummary.getValue() != null) {
                mBatchSummary.setValue(null);
            }
            return;
        }
        Map<Integer, CaptureMark> marks = CaptureSections.marksByUid(mBatch.values(), mMarksByUrl);
        // A member with no row yet is pending (the engine inserts it a moment
        // after the dispatch); one whose row was there and is gone was deleted
        // from Downloads and stops counting.
        mBatch.keySet().removeIf(uid -> !marks.containsKey(uid) && mBatchSeen.contains(uid));
        mBatchSeen.addAll(marks.keySet());
        if (mBatch.isEmpty()) {
            mBatchSummary.setValue(null);
            return;
        }
        mBatchSummary.setValue(CaptureSections.summarize(mBatch.keySet(), marks));
    }

    /**
     * In-flight inspect-task count (queued + running). The capture sheet uses
     * this to show a "scanning…" indicator while a capture is still being
     * processed (e.g. an HLS-master fetch that takes a few seconds).
     */
    public LiveData<Integer> getInflight() {
        return mPriorityExecutor.getInFlight();
    }

    @Nullable
    private Snapshot snapshot(List<BrowserDownloadEntity> entities, int limit) {
        if (entities == null) return null;

        // Note: Using the injected mGeckoRuntimeHelper instead of static call
        int currentTabId = mGeckoRuntimeHelper.getTabId();
        GeckoState state = mGeckoStateDataRepository.peekCurrentGeckoState();
        boolean onPage = state != null && !state.isHome();
        final int currentVisitId = onPage ? state.getVisitId() : 0;
        final String currentPageKey = onPage ? state.getPageIdentityKey() : null;

        // Sort BEFORE limiting so the current page's media always floats to
        // the top (and never gets truncated by the limit). Order:
        //   1. captures from the page-visit you're on now, first
        //   2. within each group, by type: video, audio, subtitle, other,
        //      images (CaptureSections.typeRank) — the tiles first, the video
        //      leading them, then the images as one block of squares under
        //      their header
        //   3. then most-recent first (descending creationTime)
        // Step 1 is the session anchor. Within one tab the repo accumulates
        // captures across navigations; each is stamped with the navigation
        // visit id that was active when it was captured (GeckoState#getVisitId),
        // so "this page" is identified by a browser navigation boundary rather
        // than by matching origin URL strings — which different extensions
        // spell inconsistently (m./www., feed vs deep-link). The origin is a
        // SECOND test on top, never the anchor: a capture whose own page is
        // the page on screen counts too (currentPage, the feed-then-open
        // case), compared by page identity key so m./www., a trailing slash
        // and tracking params can't tell them apart.
        // Step 2 surfaces the actual video + captions above the page's
        // thumbnails (which are captured later, so recency alone would bury the
        // video). Since the mixed layout it applies to BOTH groups: the
        // section builder puts each group's images under one header, which
        // needs them contiguous.
        List<BrowserDownloadEntity> tab = entities.stream()
                .filter(entity -> entity != null && entity.getTabId() == currentTabId)
                .collect(Collectors.toList());
        final Set<BrowserDownloadEntity> current = currentPage(tab, currentVisitId, currentPageKey);
        Comparator<BrowserDownloadEntity> order = Comparator
                .comparingInt((BrowserDownloadEntity e) -> current.contains(e) ? 0 : 1)
                .thenComparingInt(CaptureSections::typeRank)
                .thenComparing(Comparator.reverseOrder());
        // A subtitle its page's one video already offers is not an item
        // (CaptureChoice.Captions.ridesWithVideo). Dropped before anything is
        // counted, so the fold's "N files" and the empty-page rule count what
        // is shown.
        CaptureChoice.Captions captions = CaptureChoice.Captions.of(tab);
        List<BrowserDownloadEntity> all = tab.stream()
                .filter(e -> !captions.ridesWithVideo(e))
                .sorted(order)
                .collect(Collectors.toList());

        // Header counts come from the whole group, before the limit cuts it,
        // so "40 files" doesn't read 15, then 25, as the user scrolls more in.
        // The same for the fold: its count, its sites and its thumbnails.
        int currentImages = 0;
        int earlierImages = 0;
        List<BrowserDownloadEntity> earlier = new ArrayList<>();
        Set<String> earlierOrigins = new LinkedHashSet<>();
        for (BrowserDownloadEntity e : all) {
            boolean onCurrent = current.contains(e);
            if (!onCurrent) {
                earlier.add(e);
                String origin = e.getFileOrigin();
                earlierOrigins.add(origin == null || origin.isEmpty() ? e.getFileUrl() : origin);
            }
            if (CaptureSections.isSquare(e)) {
                if (onCurrent) {
                    currentImages++;
                } else {
                    earlierImages++;
                }
            }
        }

        // Parsed per distinct page, not per capture: a page's captures share
        // its origin, and this runs on every emission.
        Set<String> earlierDomains = new LinkedHashSet<>();
        for (String origin : earlierOrigins) {
            if (earlierDomains.size() >= MAX_FOLD_DOMAINS) break;
            String domain = origin != null ? WebUtils.getDomainName(origin) : null;
            if (domain != null && !domain.isEmpty()) {
                earlierDomains.add(domain);
            }
        }

        List<BrowserDownloadEntity> shown = limit > 0 && all.size() > limit
                ? new ArrayList<>(all.subList(0, limit))
                : all;
        boolean incognito = !shown.isEmpty() && shown.get(0).isIncognito();
        logVisitTrace(currentTabId, currentVisitId, current, shown);
        return new Snapshot(shown, current,
                currentImages, earlierImages, all.size() - earlier.size(), earlier.size(),
                new ArrayList<>(earlierDomains), CaptureSections.preview(earlier), incognito,
                captions);
    }

    /**
     * VisitTrace: the READ side of the Captured pin — the tab's current anchor
     * plus each shown entity's stamped visit id, in render order. Pairs with
     * GeckoState.updateVisit's id-move lines and the capture stamps
     * (GeckoRuntimeHelper), so one repro of "the video isn't pinned first"
     * names the cause in logcat: entities whose {@code v=} trails the anchor
     * were stamped under a page key the tab has since respelled (e.g. a
     * YouTube Mix's list=/index= params). {@code adb logcat -s VisitTrace:*}.
     * Debug builds only (DebugLog no-ops in release); names are previews per
     * the truncate-user-text logging rule.
     */
    private static void logVisitTrace(int currentTabId, int currentVisitId,
                                      Set<BrowserDownloadEntity> current,
                                      List<BrowserDownloadEntity> result) {
        if (!BuildConfig.DEBUG) {
            return; // skip the string-building work entirely in release
        }
        StringBuilder sb = new StringBuilder("sheet tab=").append(currentTabId)
                .append(" anchor=").append(currentVisitId);
        // " *" = this page by visit id, " o" = this page by origin (captured
        // earlier, for this page), "  " = an earlier page.
        for (BrowserDownloadEntity e : result) {
            String mark = e.getVisitId() == currentVisitId && currentVisitId > 0 ? " *"
                    : current.contains(e) ? " o" : "  ";
            sb.append("\n  v=").append(e.getVisitId()).append(mark)
                    .append(' ').append(DebugLog.preview(e.getFileName()));
        }
        DebugLog.d("VisitTrace", sb.toString());
    }

    /**
     * The captures of {@code tab} that belong to the page currently shown in
     * the active tab: stamped with its visit id, or made FOR it — their
     * origin names this page ({@link GeckoState#originNamesPage}). A feed or
     * a profile captures its items before the user opens one; opening it
     * moves the visit, and without the second test the page's own video sat
     * behind "Earlier in this tab". {@code visitId == 0} means no anchor
     * (home / unavailable): nothing is "this page" and the list is pure
     * recency. An identity set, so the sections, the counts and the fold all
     * read the same answer for the same snapshot.
     */
    private static Set<BrowserDownloadEntity> currentPage(List<BrowserDownloadEntity> tab,
                                                          int visitId,
                                                          @Nullable String pageKey) {
        Set<BrowserDownloadEntity> current = Collections.newSetFromMap(new IdentityHashMap<>());
        if (visitId <= 0) {
            return current;
        }
        // Parsed once per distinct origin: a page's captures share it, and
        // this runs on every emission.
        Map<String, Boolean> named = new HashMap<>();
        for (BrowserDownloadEntity e : tab) {
            if (e.getVisitId() == visitId) {
                current.add(e);
                continue;
            }
            String origin = e.getFileOrigin();
            if (pageKey == null || origin == null || origin.isEmpty()) {
                continue;
            }
            Boolean hit = named.get(origin);
            if (hit == null) {
                hit = GeckoState.originNamesPage(origin, pageKey);
                named.put(origin, hit);
            }
            if (hit) {
                current.add(e);
            }
        }
        return current;
    }

    /**
     * Subtitle entities captured for the given video origin, current tab only.
     * Used by the variant picker to render its captions multi-select section.
     * Returns an empty list if the origin is unknown or has no captions.
     */
    public List<BrowserDownloadEntity> subtitlesForOrigin(@Nullable String origin) {
        if (origin == null || origin.isEmpty()) return Collections.emptyList();
        List<BrowserDownloadEntity> entities = mBrowserDownloadRepository.getData().getValue();
        if (entities == null) return Collections.emptyList();
        int currentTabId = mGeckoRuntimeHelper.getTabId();
        return entities.stream()
                .filter(e -> e != null
                        && e.getTabId() == currentTabId
                        && FileUriHelper.isSubtitle(e.getMimeType())
                        && origin.equals(e.getFileOrigin()))
                .collect(Collectors.toList());
    }

    /** The track a tap would save with this video, or null: what the options
     *  page ticks when it opens. */
    @Nullable
    public BrowserDownloadEntity chosenCaption(@NonNull BrowserDownloadEntity video) {
        List<BrowserDownloadEntity> entities = mBrowserDownloadRepository.getData().getValue();
        if (entities == null) return null;
        int currentTabId = mGeckoRuntimeHelper.getTabId();
        List<BrowserDownloadEntity> tab = entities.stream()
                .filter(e -> e != null && e.getTabId() == currentTabId).collect(Collectors.toList());
        return CaptureChoice.of(video, getSetting(), CaptureChoice.Captions.of(tab),
                FFmpegUtils.FFmpegEntityComparator).caption;
    }

    public void clearBrowserDownloads() {
        mBrowserDownloadRepository.postClear();
    }

    public void update() {
        mBrowserDownloadRepository.postComplete();
    }

    public void loadMore(int limit) {
        mObservableBrowserType.postValue(limit);
    }

    /** One sorted, limited capture list plus what the section
     *  builder needs to know about it, taken together so they can't disagree. */
    private static final class Snapshot {
        final List<BrowserDownloadEntity> shown;
        /** The captures that are "this page" (see currentPage). */
        final Set<BrowserDownloadEntity> current;
        final int currentImages;
        final int earlierImages;
        final int currentTotal;
        final int earlierTotal;
        final List<String> earlierDomains;
        final List<BrowserDownloadEntity> earlierPreview;
        final boolean incognito;
        final CaptureChoice.Captions captions;

        Snapshot(List<BrowserDownloadEntity> shown, Set<BrowserDownloadEntity> current,
                 int currentImages, int earlierImages, int currentTotal, int earlierTotal,
                 List<String> earlierDomains, List<BrowserDownloadEntity> earlierPreview,
                 boolean incognito, CaptureChoice.Captions captions) {
            this.shown = shown;
            this.current = current;
            this.currentImages = currentImages;
            this.earlierImages = earlierImages;
            this.currentTotal = currentTotal;
            this.earlierTotal = earlierTotal;
            this.earlierDomains = earlierDomains;
            this.earlierPreview = earlierPreview;
            this.incognito = incognito;
            this.captions = captions;
        }
    }

    /** The status query's arguments. A private tab's downloads go to the Safe
     *  Folder, so its captures are matched against vault rows only. */
    private static final class MarksQuery {
        final boolean safe;
        final List<String> origins;

        MarksQuery(boolean safe, List<String> origins) {
            this.safe = safe;
            this.origins = origins;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof MarksQuery other)) return false;
            return safe == other.safe && origins.equals(other.origins);
        }

        @Override
        public int hashCode() {
            return Objects.hash(safe, origins);
        }
    }
}