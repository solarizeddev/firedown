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
import com.solarized.firedown.data.repository.IncognitoStateRepository;
import com.solarized.firedown.data.repository.LiveProgressStore;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.media.MediaUtils;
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
    private final IncognitoStateRepository mIncognitoStateRepository;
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
    /** Whether every earlier capture is listed: the user's last tap, or the
     *  sheet's own choice. Null until either, which is the short list. While
     *  the page shown now lists nothing (no page, or nothing caught yet) they
     *  all are, whatever this says: they are all there is
     *  (CaptureSections.earlierOpen). That
     *  opening LATCHES here (rebuild), so a capture landing on the page a
     *  moment later doesn't snap the list shut under the user. The view model
     *  is the sheet's own, so every opening of the sheet starts over, and a
     *  rotation keeps the state. */
    @Nullable private Boolean mEarlierOpen;
    @NonNull private Map<String, CaptureMark> mMarksByUrl = Collections.emptyMap();

    /** The pictures on one line of this screen (setPictureLine). */
    private int mPictureLine = 3;

    /** The captures of the batch this sheet dispatched, by uid, in dispatch
     *  order. Held as entities, not uids: the list limit or the short earlier
     *  list can take a batch member out of the shown list, and its mark must
     *  still count. */
    private final LinkedHashMap<Integer, BrowserDownloadEntity> mBatch = new LinkedHashMap<>();
    /** Batch members whose download row has been seen. One that was seen and
     *  is gone was deleted from Downloads, and leaves the batch — otherwise
     *  the card would count it as pending forever. */
    private final Set<Integer> mBatchSeen = new HashSet<>();

    private final SharedPreferences mPreferences;
    private final LiveProgressStore mLiveProgress;

    /** The rows behind the marks; null until the current query has answered. */
    @Nullable private List<CaptureDownloadState> mRows;

    /** Sites the earlier heading lists at most; the line ellipsizes long before. */
    private static final int MAX_EARLIER_DOMAINS = 8;

    @Inject
    public BrowserDownloadViewModel(
            BrowserDownloadRepository repository,
            DownloadDataRepository downloadDataRepository,
            GeckoRuntimeHelper geckoRuntimeHelper,
            GeckoStateDataRepository geckoStateDataRepository,
            IncognitoStateRepository incognitoStateRepository,
            PriorityTaskThreadPoolExecutor priorityExecutor,
            SharedPreferences preferences) {

        this.mBrowserDownloadRepository = repository;
        this.mGeckoRuntimeHelper = geckoRuntimeHelper;
        this.mGeckoStateDataRepository = geckoStateDataRepository;
        this.mIncognitoStateRepository = incognitoStateRepository;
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
        updateMarksQuery();
        rebuild();
    }

    // ── The standing choice ──────────────────────────────────────────────

    /** "Tap downloads: up to 1080p + CC English", remembered. */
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

    // ── A capture's running download ─────────────────────────────────────

    /**
     * The one download of this capture that may give way to other options, or
     * null: none runs, it may not be stopped (CaptureMark#mayBeReplaced), two
     * run and nothing tells which one is meant, or the rows aren't known (the
     * list isn't on screen). Ask when the user asks: the page then says
     * "Replace", and names this very row.
     */
    @Nullable
    public OptionEntity.Replaced runningDownload(@NonNull BrowserDownloadEntity capture) {
        if (mRows == null || !mItems.hasActiveObservers()) return null;
        Set<String> urls = new HashSet<>();
        urls.add(capture.getFileUrl());
        if (capture.getStreams() != null) {
            for (StreamEntity stream : capture.getStreams()) {
                if (stream != null && stream.getStreamUrl() != null) urls.add(stream.getStreamUrl());
            }
        }
        CaptureDownloadState running = null;
        for (CaptureDownloadState row : mRows) {
            if (row == null || !urls.contains(row.url)) continue;
            CaptureMark mark = CaptureSections.marksByUrl(List.of(row), mLiveProgress).get(row.url);
            if (mark == null || !mark.isActive()) continue;
            if (running != null || !CaptureMark.mayBeReplaced(mark)) return null;
            running = row;
        }
        return running != null ? new OptionEntity.Replaced(running.uid, running.url) : null;
    }

    /** This track is saved or on its way: a replacement must not save it again. */
    public boolean alreadySaved(@NonNull DownloadRequest caption) {
        if (mRows == null) return false;
        for (CaptureDownloadState row : mRows) {
            if (row != null && caption.getUrl().equals(row.url)
                    && row.status != com.solarized.firedown.data.Download.ERROR) return true;
        }
        return false;
    }

    /** The quality a request fetches: its frame size, else the label of the
     *  rendition it names. Null for sound alone, and when nothing says. */
    @Nullable
    public static String qualityOf(@NonNull BrowserDownloadEntity capture, @NonNull DownloadRequest request) {
        String quality = CaptureFacts.qualityOfResolution(request.getResolution());
        if (quality != null || !CaptureSections.isVideo(capture)) return quality;
        List<StreamEntity> streams = capture.getStreams();
        if (streams == null || streams.size() < 2) {
            return CaptureFacts.quality(capture, MediaUtils.StreamComparator);
        }
        for (StreamEntity stream : streams) {
            if (stream != null && request.getUrl().equals(stream.getStreamUrl())) {
                return CaptureFacts.quality(capture, stream);
            }
        }
        return null;
    }

    /** How many pictures a line of this screen holds: a short earlier list
     *  shows one line of them. */
    public void setPictureLine(int pictures) {
        if (mPictureLine == pictures) return;
        mPictureLine = pictures;
        rebuild();
    }

    /** List every earlier capture, or the first few again. */
    public void toggleEarlier() {
        Snapshot snapshot = mSnapshot;
        // Nothing of the page above them: they are all shown, always.
        if (snapshot == null || snapshot.current.isEmpty()) {
            return;
        }
        mEarlierOpen = !isEarlierOpen(snapshot);
        rebuild();
    }

    private boolean isEarlierOpen(@NonNull Snapshot snapshot) {
        return CaptureSections.earlierOpen(mEarlierOpen, snapshot.current.size());
    }

    private void updateMarksQuery() {
        List<BrowserDownloadEntity> watched = new ArrayList<>();
        boolean safe = false;
        if (mSnapshot != null) {
            watched.addAll(mSnapshot.shown(false, mPictureLine));
            watched.addAll(mSnapshot.shown(true, mPictureLine));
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
        if (snapshot.current.isEmpty() && !snapshot.earlier.isEmpty()) {
            mEarlierOpen = true;
        }
        boolean open = isEarlierOpen(snapshot);
        List<BrowserDownloadEntity> shown = snapshot.shown(open, mPictureLine);
        Map<Integer, CaptureMark> marks = CaptureSections.marksByUid(shown, mMarksByUrl);
        final PageMatch page = snapshot.page;
        CaptureSections.Earlier earlier = new CaptureSections.Earlier(
                snapshot.earlier.size(), snapshot.earlierImages, open,
                !snapshot.current.isEmpty(), mPictureLine, snapshot.earlierDomains);
        mItems.setValue(CaptureSections.build(shown,
                page.current::contains, page::isOtherItem,
                snapshot.currentImages, earlier, marks, choiceOf(snapshot)));
        updateBatchSummary();
    }

    @NonNull
    private java.util.function.Function<BrowserDownloadEntity, CaptureChoice> choiceOf(@NonNull Snapshot snapshot) {
        CaptureChoice.Setting setting = getSetting();
        return e -> CaptureChoice.of(e, setting, snapshot.captions, MediaUtils.StreamComparator);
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
        GeckoState privateTab = mIncognitoStateRepository.geckoStateForTab(currentTabId);
        GeckoState state = privateTab != null ? privateTab : mGeckoStateDataRepository.peekCurrentGeckoState();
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
        // the page on screen counts too (matchPage, the feed-then-open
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
        final PageMatch page = matchPage(tab, currentVisitId, currentPageKey);
        final Set<BrowserDownloadEntity> current = page.current;
        Comparator<BrowserDownloadEntity> order = Comparator
                .comparingInt((BrowserDownloadEntity e) -> current.contains(e) ? 0 : 1)
                .thenComparingInt(CaptureSections::typeRank)
                // After the type: the section builder needs each type in one
                // run. The clip on screen leads the one a feed loaded ahead.
                .thenComparingInt(page::rankOf)
                .thenComparing(Comparator.reverseOrder());
        // A subtitle its page's one video already offers is not an item
        // (CaptureChoice.Captions.ridesWithVideo). Dropped before anything is
        // counted, so the earlier "Show all 30" and the empty-page rule count
        // what is shown.
        CaptureChoice.Captions captions = CaptureChoice.Captions.of(tab);
        List<BrowserDownloadEntity> all = tab.stream()
                .filter(e -> !captions.ridesWithVideo(e))
                .sorted(order)
                .collect(Collectors.toList());

        // Header counts come from the whole group, before the limit cuts it,
        // so "40 files" doesn't read 15, then 25, as the user scrolls more in.
        // The same for the earlier pages' heading.
        int currentImages = 0;
        int earlierImages = 0;
        List<BrowserDownloadEntity> onPageNow = new ArrayList<>();
        List<BrowserDownloadEntity> earlier = new ArrayList<>();
        Set<String> earlierOrigins = new LinkedHashSet<>();
        for (BrowserDownloadEntity e : all) {
            boolean onCurrent = current.contains(e);
            if (onCurrent) {
                onPageNow.add(e);
            } else {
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
            if (earlierDomains.size() >= MAX_EARLIER_DOMAINS) break;
            String domain = origin != null ? WebUtils.getDomainName(origin) : null;
            if (domain != null && !domain.isEmpty()) {
                earlierDomains.add(domain);
            }
        }

        boolean incognito = !all.isEmpty() && all.get(0).isIncognito();
        Snapshot snapshot = new Snapshot(onPageNow, earlier, limit, page,
                currentImages, earlierImages, new ArrayList<>(earlierDomains), incognito, captions);
        logVisitTrace(currentTabId, currentVisitId, current, snapshot.shown(true, mPictureLine));
        return snapshot;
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
     * recency. An identity set, so the sections, the counts and the earlier list all
     * read the same answer for the same snapshot.
     */
    private static PageMatch matchPage(List<BrowserDownloadEntity> tab, int visitId,
                                       @Nullable String pageKey) {
        PageMatch match = new PageMatch();
        if (visitId <= 0) {
            return match;
        }
        // Parsed once per distinct origin: a page's captures share it, and
        // this runs on every emission.
        Map<String, Integer> ranks = new HashMap<>();
        for (BrowserDownloadEntity e : tab) {
            String origin = e.getFileOrigin();
            int rank = PageMatch.UNKNOWN;
            if (pageKey != null && origin != null && !origin.isEmpty()) {
                Integer known = ranks.get(origin);
                if (known == null) {
                    known = GeckoState.originNamesPage(origin, pageKey) ? PageMatch.NAMED
                            : GeckoState.originNamesOtherItem(origin, pageKey) ? PageMatch.OTHER
                            : PageMatch.UNKNOWN;
                    ranks.put(origin, known);
                }
                rank = known;
            }
            if (e.getVisitId() == visitId || rank == PageMatch.NAMED) {
                match.current.add(e);
                match.rank.put(e, rank);
            }
        }
        return match;
    }

    /** Which captures are "this page", and how sure their origin is of it. */
    private static final class PageMatch {
        /** The capture's own page is the one on screen. */
        static final int NAMED = 0;
        /** Captured here, and its origin says nothing either way. */
        static final int UNKNOWN = 1;
        /** Captured here, but it is another item: a feed's next clip, loaded
         *  ahead. Behind the page's own, and never its one big video. */
        static final int OTHER = 2;

        final Set<BrowserDownloadEntity> current = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<BrowserDownloadEntity, Integer> rank = new IdentityHashMap<>();

        int rankOf(BrowserDownloadEntity e) {
            Integer r = rank.get(e);
            return r == null ? UNKNOWN : r;
        }

        boolean isOtherItem(BrowserDownloadEntity e) {
            return rankOf(e) == OTHER;
        }
    }

    /**
     * The subtitle tracks the given video offers (its playlist's, its page's),
     * current tab only. Used by the variant picker to render its captions
     * multi-select section.
     */
    public List<BrowserDownloadEntity> subtitlesFor(@NonNull BrowserDownloadEntity video) {
        List<BrowserDownloadEntity> entities = mBrowserDownloadRepository.getData().getValue();
        if (entities == null) return Collections.emptyList();
        int currentTabId = mGeckoRuntimeHelper.getTabId();
        return CaptureChoice.Captions.of(entities.stream()
                .filter(e -> e != null && e.getTabId() == currentTabId)
                .collect(Collectors.toList())).tracksOf(video);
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
                MediaUtils.StreamComparator).caption;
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

    /** The tab's captures, sorted, plus what the section
     *  builder needs to know about them, taken together so they can't disagree. */
    private static final class Snapshot {
        /** The page's captures and the earlier pages', all of them. */
        final List<BrowserDownloadEntity> current;
        final List<BrowserDownloadEntity> earlier;
        /** How many of each are listed at most, for now. */
        final int limit;
        /** The captures that are "this page" (see matchPage). */
        final PageMatch page;
        final int currentImages;
        final int earlierImages;
        final List<String> earlierDomains;
        final boolean incognito;
        final CaptureChoice.Captions captions;

        Snapshot(List<BrowserDownloadEntity> current, List<BrowserDownloadEntity> earlier,
                 int limit, PageMatch page,
                 int currentImages, int earlierImages, List<String> earlierDomains,
                 boolean incognito, CaptureChoice.Captions captions) {
            this.current = current;
            this.earlier = earlier;
            this.limit = limit;
            this.page = page;
            this.currentImages = currentImages;
            this.earlierImages = earlierImages;
            this.earlierDomains = earlierDomains;
            this.incognito = incognito;
            this.captions = captions;
        }

        List<BrowserDownloadEntity> shown(boolean open, int pictureLine) {
            return CaptureSections.shown(current, earlier, open, pictureLine, limit);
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