package com.solarized.firedown.geckoview;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import com.caverock.androidsvg.SVG;
import com.solarized.firedown.App;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.data.entity.AudioTrackEntity;
import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.MediaTagEntity;
import com.solarized.firedown.data.entity.GeckoInspectEntity;
import com.solarized.firedown.data.repository.BrowserDownloadRepository;
import androidx.annotation.Nullable;

import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.media.MediaInfo;
import com.solarized.firedown.media.JavaMetadataReader;
import com.solarized.firedown.media.MetadataReader;
import com.solarized.firedown.media.MetadataReaders;
import com.solarized.firedown.glide.ClipFrame;
import com.solarized.firedown.glide.FlatFrame;
import com.solarized.firedown.hls.Keyframe;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.PageClearKeys;
import com.solarized.firedown.manager.MegaCrypto;
import com.solarized.firedown.manager.UrlType;
import com.solarized.firedown.utils.CredentialHeaders;
import com.solarized.firedown.utils.BrowserHeaders;
import com.solarized.firedown.utils.DebugLog;
import com.solarized.firedown.utils.FileUriHelper;
import com.solarized.firedown.utils.HlsPlaylistFacts;
import com.solarized.firedown.utils.HlsSubtitlePlaylist;
import com.solarized.firedown.utils.JsonHelper;
import com.solarized.firedown.utils.M3U8Parser;
import com.solarized.firedown.utils.UrlStringUtils;
import com.solarized.firedown.utils.WebUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Processes intercepted media URLs from WebExtensions.
 * Handles three paths:
 * - Variants (progressive, YouTube adaptive): pre-parsed streams, probed individually
 * - FFmpeg (HLS, DASH, direct media): single URL probed by FFmpegMetaDataReader
 * - Special types (SVG, timed text): custom handling
 */
public class GeckoInspectTask implements Runnable, ProbeRegistry {

    private static final String TAG = GeckoInspectTask.class.getSimpleName();

    /**
     * Filename-provenance logs share one tag so the whole chain — extension
     * emit → entity name → display-name rewrite → the name handed to the
     * download — can be read as a single stream. See {@code RunnableManager},
     * which continues it on the download side.
     */
    private static final String NAME_TAG = "FileNameTrace";

    private static final Set<String> BLOCKED_HEADERS = Set.of(
            BrowserHeaders.HOST, BrowserHeaders.CONNECTION,
            BrowserHeaders.ACCEPT_ENCODING, BrowserHeaders.ACCEPT,
            // The intercepted request from a <video> element is typically a
            // partial-range chunk request from the player (e.g.
            // bytes=4068494-4358829). If we forwarded that into a download
            // we'd only get the slice the player was streaming, hit EOF at
            // the slice boundary, and report success. Strip it here so
            // every downstream consumer (HTTP/Gecko strategies, FFmpeg
            // probes) starts from a clean header set.
            BrowserHeaders.RANGES
    );

    // Hop-by-hop / context-bound headers we always strip, regardless of
    // origin. Range is in here for the reason above; the rest would either
    // confuse okhttp (Host is set per URL) or break the connection (a stale
    // Connection: keep-alive value from an intercepted request).
    private static final Set<String> ALWAYS_BLOCKED_HEADERS = Set.of(
            BrowserHeaders.HOST, BrowserHeaders.CONNECTION, BrowserHeaders.RANGES
    );

    private final BrowserDownloadRepository mBrowserDownloadRepository;
    private final UrlType mUrlType;
    private final String mUrl;
    private final String mOrigin;
    private final String mDescription;
    private final String mName;
    private final String mImg;
    /**
     * A capture the page gave no poster: the stream a frame is read from for
     * its tile (a media playlist, a generic master's smallest rendition, a
     * file), and the headers for it. Set only where that costs no key and
     * starts no session: the probe's path and the generic master's, never a
     * parser's master (Twitch's usher starts a session with an ad per GET).
     */
    @Nullable private String mFrameUrl;
    /** The frame is read later, with the page's other clips ({@link DeferredFrames}). */
    private boolean mDeferredFrame;
    /** The frame is never read at capture, only when the tile asks (a parser's master). */
    private boolean mFrameForTile;
    /** The master's video renditions, the smallest first ({@link DeferredFrames#withKey}). */
    private List<StreamEntity> mFrameRenditions = Collections.emptyList();
    @Nullable private Map<String, String> mFrameHeaders;
    /** The capture's own Java probe already read the keyframe (or found none): no second read. */
    @Nullable private Keyframe mProbeKeyframe;
    private boolean mFrameRead;
    /** Why the capture's own probe brought no keyframe. */
    @Nullable private String mFrameMiss;
    private final String mRequestId;
    private final int mTabId;
    private final int mVisitId;
    private final int mPendingLoadSeq;
    private final Map<String, String> mRequestHeaders;
    private final ArrayList<StreamEntity> mVariants;
    // Selectable audio tracks (multi-audio-track YouTube video) — null/empty
    // for everything else. Copied onto the BrowserDownloadEntity so the
    // variant picker can offer track selection.
    private final ArrayList<AudioTrackEntity> mAudioTracks;
    private final String mSabrUrl;
    private final String mSabrConfig;
    /** When the capture arrived, not when this task ran: tasks run on a pool
     *  and a slow one can finish after a newer capture of the same video
     *  (BrowserDownloadRepository.refreshSabr compares these). */
    private final long mArrivedAt = System.currentTimeMillis();
    private final String mSabrClientVersion;
    private final String mSabrPoToken;
    private final String mSabrVideoId;
    private final String mSabrVisitorData;
    private final long mDuration;
    private final String mLanguage;
    private final boolean mIncognito;
    private final boolean mSkipProbe;
    // Parser-declared: the variants are HLS/DASH manifests (ffmpeg must mux).
    private final boolean mManifest;
    // One clip of several on the page (see prepareEntity's uid).
    private final String mClipId;
    // The emit's name is the page's title, not the clip's own.
    private final boolean mPageTitled;
    private final boolean mMeasure;
    private final boolean mWholeFile;
    // Files of the same clip the emit folded beside its URL.
    private final ArrayList<String> mSiblingUrls;
    // Mega.nz folder link — share handle + 128-bit master key (base64url).
    private final String mMegaFolderHandle;
    private final String mMegaMasterKey;
    // Mega.nz single file / embed — public handle + 256-bit file key (base64url).
    private final String mMegaFileHandle;
    private final String mMegaFileKey;

    private final String mCookieHeader;
    private final long mFileLength;
    private MetadataReader mFFmpegMetaDataReader;
    /** At most this many languages of one video are offered. */
    private static final int MAX_SUBTITLES = 24;
    /** The subtitles the capture's master lists: captures of their own, once it is listed. */
    private List<M3U8Parser.Subtitle> mSubtitles = Collections.emptyList();

    /**
     * Cooperative cancellation for a *running* probe (the executor calls
     * {@link #cancel()} when this task's tab is closed). Both guarded by
     * {@link #mReaderLock}:
     *   - {@code mCancelled}    — once set, the run won't emit a (partial) entity.
     *   - {@code mActiveReader} — the reader currently inside a blocking native
     *     probe ({@code avformat_open_input}/{@code find_stream_info}), or null.
     *     {@link FFmpegMetaDataReader#stop()} flips the native interrupt flag the
     *     AVIO interrupt callback honors, so calling it mid-probe unwinds a wedged
     *     HLS/DASH reload loop at once — the same mechanism a user Stop uses,
     *     here driven by tab-close rather than waiting out the hls.c
     *     consecutive-failure bail.
     */
    private final Object mReaderLock = new Object();
    private boolean mCancelled = false;
    private MetadataReader mActiveReader;

    public GeckoInspectTask(
            BrowserDownloadRepository repository,
            UrlType type,
            GeckoInspectEntity geckoInspectEntity) {

        mBrowserDownloadRepository = repository;
        mUrlType = type;
        mUrl = WebUtils.deParameterize(geckoInspectEntity.getUrl());
        mOrigin = geckoInspectEntity.getOrigin();
        mDescription = geckoInspectEntity.getDescription();
        mRequestId = geckoInspectEntity.getRequestId();
        mRequestHeaders = safeHeaders(geckoInspectEntity.getRequestHeaders());
        mTabId = geckoInspectEntity.getTabId();
        mVisitId = geckoInspectEntity.getVisitId();
        mPendingLoadSeq = geckoInspectEntity.getPendingLoadSeq();
        mName = geckoInspectEntity.getName();
        mImg = geckoInspectEntity.getImg();
        mVariants = geckoInspectEntity.getVariants();
        mAudioTracks = geckoInspectEntity.getAudioTracks();
        mSabrUrl = geckoInspectEntity.getSabrUrl();
        mSabrConfig = geckoInspectEntity.getSabrConfig();
        mSabrClientVersion = geckoInspectEntity.getSabrClientVersion();
        mSabrPoToken = geckoInspectEntity.getSabrPoToken();
        mSabrVideoId = geckoInspectEntity.getSabrVideoId();
        mSabrVisitorData = geckoInspectEntity.getSabrVisitorData();
        mDuration = geckoInspectEntity.getDuration();
        mLanguage = geckoInspectEntity.getLanguage();
        mIncognito = geckoInspectEntity.isIncognito();
        mSkipProbe = geckoInspectEntity.isSkipProbe();
        mManifest = geckoInspectEntity.isManifest();
        mClipId = geckoInspectEntity.getClipId();
        mPageTitled = geckoInspectEntity.isPageTitled();
        mMeasure = geckoInspectEntity.isMeasure();
        mWholeFile = geckoInspectEntity.isWholeFile();
        mSiblingUrls = geckoInspectEntity.getSiblingUrls();
        mMegaFolderHandle = geckoInspectEntity.getMegaFolderHandle();
        mMegaMasterKey = geckoInspectEntity.getMegaMasterKey();
        mMegaFileHandle = geckoInspectEntity.getMegaFileHandle();
        mMegaFileKey = geckoInspectEntity.getMegaFileKey();
        mCookieHeader = geckoInspectEntity.getCookieHeader();
        mFileLength = geckoInspectEntity.getFileLength();

        Log.d(TAG, "Task Created for URL: " + mUrl + " img: " + mImg
                + " variants: " + (mVariants != null ? mVariants.size() : 0)
                + " sabr: " + (mSabrUrl != null));

        // First link of the filename provenance chain: what the extension
        // actually emitted. Every later hop logs under NAME_TAG too, so
        // `adb logcat -s FileNameTrace:*` shows where a wrong download name
        // came from without guessing.
        DebugLog.d(NAME_TAG, "emit: name=" + DebugLog.preview(mName)
                + " description=" + DebugLog.preview(mDescription)
                + " type=" + mUrlType + " origin=" + DebugLog.preview(mOrigin));
    }

    @Override
    public void run() {
        if (!UrlStringUtils.isURLLike(mUrl)) {
            Log.w(TAG, "Aborting: Incorrect URL format: " + mUrl);
            return;
        }

        BrowserDownloadEntity entity = prepareEntity();

        if (mBrowserDownloadRepository.contains(entity, mVariants != null ? mVariants.size() : 0)) {
            // The content script's report of an <img> carries the name the
            // page gives it, and usually lands after the wire's copy of the
            // same request, which carries none: the listed capture takes the
            // name. Nothing is probed again.
            if (entity.isNamedByPage()) {
                applyDisplayName(entity);
                mBrowserDownloadRepository.adoptPageName(entity);
            }
            // A SABR video captured again (a reload, a new page load) carries
            // the page's current streaming URL: the listed entry takes it.
            if (!TextUtils.isEmpty(entity.getSabrUrl())) {
                mBrowserDownloadRepository.refreshSabr(entity);
            }
            mBrowserDownloadRepository.seenAgain(entity);
            Log.w(TAG, "URL already intercepted, skipping: " + mUrl);
            return;
        }

        try {
            boolean processed = processTask(entity);
            // Don't emit a (possibly partial) entity for a tab that was closed
            // mid-probe — the cancel interrupted the probe precisely so this
            // capture is abandoned, and trimTabs already drops the tab's entries.
            if (processed && !isCancelled()) {
                applyDisplayName(entity);
                mBrowserDownloadRepository.addValue(entity);
                addSubtitles(entity);
                captureFrame(entity);
            }
        } catch (Exception e) {
            Log.e(TAG, "Processing failed for: " + mUrl, e);
        } finally {
            cleanupFFmpeg();
        }
    }

    // ========================================================================
    // Entity preparation
    // ========================================================================

    private BrowserDownloadEntity prepareEntity() {
        BrowserDownloadEntity entity = new BrowserDownloadEntity();
        String mimeType = FileUriHelper.getMimeTypeFromFile(mUrl);

        // De-dup identity. Normally the media URL is the stable identity of a
        // capture, so uid = url.hashCode() and the repository collapses repeats.
        // But an HLS-master capture can carry a FRESH session-signed
        // master+rendition URL on every page load, so the same
        // video refreshed 3× yields 3 different URLs → 3 duplicate entries. For
        // these, the stable identity is the watch/channel page (the origin), so
        // key the uid on it: a refresh re-resolves to the same uid and the
        // contains()/addValue fast-path (uid match) drops it — before we even
        // re-fetch the master. (The 30s JS-side origin dedup only covers rapid
        // refreshes; this covers the rest and is per-tab via isPresent's tabId
        // guard.) Falls back to the URL when origin is missing. A page holding
        // SEVERAL streams (a news front page's ten Brightcove players) names
        // each with a clip id, and the uid is the page's plus that id: keyed on
        // the page alone, the first player's capture made every other one a
        // duplicate of it.
        boolean originKeyed = mUrlType == UrlType.HLS_MASTER && !TextUtils.isEmpty(mOrigin);
        String identity = TextUtils.isEmpty(mClipId) ? mOrigin : mOrigin + "#" + mClipId;
        entity.setUid(originKeyed ? identity.hashCode() : mUrl.hashCode());
        String initialName = TextUtils.isEmpty(mName) ? WebUtils.getFileNameFromURL(mUrl) : mName;
        DebugLog.d(NAME_TAG, "prepareEntity: name=" + DebugLog.preview(initialName)
                + " source=" + (TextUtils.isEmpty(mName) ? "url" : "emit"));
        entity.setFileName(initialName);
        entity.setNamedByPage(!TextUtils.isEmpty(mName));
        entity.setPageTitled(mPageTitled && !TextUtils.isEmpty(mName));
        entity.setSiblingUrls(mSiblingUrls);
        entity.setFileUrl(mUrl);
        entity.setFileOrigin(mOrigin);
        entity.setFileThumbnail(mImg);
        entity.setMimeType(mimeType);
        entity.setHeaders(mRequestHeaders);
        entity.setUpdateTime(mArrivedAt);
        entity.setTabId(mTabId);
        entity.setVisitId(mVisitId);
        entity.setPendingLoadSeq(mPendingLoadSeq);
        entity.setRequestId(mRequestId);
        entity.setFileDescription(mDescription);
        entity.setIncognito(mIncognito);

        // Deezer: the session cookie the strategy re-mints tokens with, and the
        // capture-time encrypted file size (null/0 elsewhere — harmless).
        if (!TextUtils.isEmpty(mCookieHeader)) {
            entity.setCookieHeader(mCookieHeader);
        }
        if (mFileLength > 0) {
            entity.setFileLength(mFileLength);
        }

        // videoId + visitorData identify the video for PoToken minting and
        // are needed by BOTH the SABR stream path and the timedtext caption
        // path. They must be copied unconditionally — gating them behind the
        // sabrUrl/sabrConfig presence (as before) dropped them for timedtext
        // entities, which carry videoId/visitorData but no SABR stream URL.
        // Symptom was TimedTextStrategy logging
        // "mintPoToken: skipping (videoId=false visitorData=false)".
        if (!TextUtils.isEmpty(mSabrVideoId)) {
            entity.setSabrVideoId(mSabrVideoId);
        }
        if (!TextUtils.isEmpty(mSabrVisitorData)) {
            entity.setSabrVisitorData(mSabrVisitorData);
        }

        // Selectable audio tracks (multi-track video) — shared across variants
        if (mAudioTracks != null && !mAudioTracks.isEmpty()) {
            entity.setAudioTracks(mAudioTracks);
        }

        // SABR shared data (same for all variants of this video)
        if (!TextUtils.isEmpty(mSabrUrl) && !TextUtils.isEmpty(mSabrConfig)) {
            entity.setSabrUrl(mSabrUrl);
            entity.setSabrConfig(mSabrConfig);
            if (!TextUtils.isEmpty(mSabrClientVersion)) {
                entity.setSabrClientVersion(mSabrClientVersion);
            }
            if (!TextUtils.isEmpty(mSabrPoToken)) {
                entity.setSabrPoToken(mSabrPoToken);
            }
        }

        // Duration from innertube (for SABR-only variants where FFprobe can't run)
        if (mDuration > 0) {
            entity.setFileDuration(mDuration * 1000); // ms → µs to match FFprobe
        }

        return entity;
    }

    // ========================================================================
    // Task routing — each branch populates the entity, returns true if valid
    // ========================================================================

    /**
     * Routes to the correct processing strategy.
     * Returns true if the entity was successfully populated and should be committed.
     */
    private boolean processTask(BrowserDownloadEntity entity) throws Exception {
        if (mUrlType == UrlType.TIMEDTEXT) {
            entity.setMimeType(FileUriHelper.MIMETYPE_SRT);
            entity.setType(UrlType.TIMEDTEXT.getValue());
            appendLanguageTag(entity);
            return true;

        } else if (mUrlType == UrlType.SUBTITLE) {
            processSubtitle(entity);
            return true;

        } else if (mUrlType == UrlType.SVG) {
            processSvg(entity);
            return true;

        } else if (mUrlType == UrlType.HLS_MASTER) {
            return processHlsMaster(entity);

        } else if (mUrlType == UrlType.MEGA) {
            // Folder share vs. single file / embed — distinguished by which
            // page-world fields the bridge supplied.
            if (!TextUtils.isEmpty(mMegaFolderHandle)) {
                return processMegaFolder(entity);
            }
            return processMegaFile(entity);

        } else if (mUrlType == UrlType.DEEZER) {
            return processDeezer(entity);

        } else if (mVariants != null && !mVariants.isEmpty()) {
            new VariantProcessor(mRequestHeaders, mSkipProbe, mManifest)
                    .setProbeRegistry(this)
                    .process(entity, mVariants);
            if (!mManifest) {
                // A progressive clip the page described: its smallest video
                // file is read for a frame when the page gave no picture (a
                // page of many), later and in the sheet's order
                // (DeferredFrames), or when the picture does not load.
                // Probed or not: the variant probe reads no keyframe.
                StreamEntity smallest = null;
                for (StreamEntity v : mVariants) {
                    String u = v.getStreamUrl();
                    if (v.isAudioOnly() || TextUtils.isEmpty(u)) {
                        continue;
                    }
                    if (smallest == null || (v.getHeight() > 0 && v.getHeight() < smallest.getHeight())) {
                        smallest = v;
                    }
                }
                if (smallest != null) {
                    mFrameUrl = smallest.getStreamUrl();
                    mFrameHeaders = mRequestHeaders;
                    mDeferredFrame = true;
                }
            }
            return true;

        } else if (mSkipProbe && processMediaSkipProbe(entity)) {
            return true;

        } else {
            Boolean master = processMaster(entity);
            return master != null ? master : processFFmpeg(entity, mUrl);
        }
    }

    // ========================================================================
    // FFmpeg probe — single URL (HLS, DASH, direct media)
    // ========================================================================

    private boolean processFFmpeg(BrowserDownloadEntity entity, String url) throws IOException {
        Log.d(TAG, "processFFmpeg: " + url);
        mFFmpegMetaDataReader = MetadataReaders.create("capture");
        setActiveReader(mFFmpegMetaDataReader);
        boolean frameClaimed = false;
        if (TextUtils.isEmpty(mImg)) {
            // No poster: the Java probe brings a keyframe from the bytes it
            // reads anyway (a TS playlist's segment: free). Bytes read for the
            // frame alone (an fMP4 segment head, an MP4's sample tables) take
            // one of the page's shares, claimed now (parallel probes keep the
            // bound exact) and given back when none was spent. A share held by a
            // probe that turns out free can refuse another capture meanwhile:
            // accepted.
            frameClaimed = claimFrame(mTabId, mVisitId);
            mFFmpegMetaDataReader.wantKeyframe(FRAME_BYTES, frameClaimed);
        }
        MediaInfo metadata;
        try {
            metadata = mFFmpegMetaDataReader.getStreamInfo(url, mRequestHeaders, false);
        } finally {
            if (frameClaimed && !mFFmpegMetaDataReader.keyframeCostExtra()) {
                releaseFrame(mTabId, mVisitId);
            }
        }

        // isValidMedia refuses every MPEG-TS, whatever its name says it is: a
        // stream's pieces. The one exception is a whole file.
        boolean wholeTs = metadata != null && mWholeFile && TransportStreams.isWholeVideo(
                metadata.getFormatName(), metadata.getDuration(), metadata.getWidth(), metadata.getHeight());
        if (metadata == null || !(wholeTs || metadata.isValidMedia())) {
            Log.w(TAG, "processFFmpeg error");
            return false;
        }

        parseMetadata(entity, metadata);
        // Muxed into the MP4 its name says, not copied: raw TS plays in few players.
        if (wholeTs) entity.setType(UrlType.MEDIA.getValue());
        if (!metadata.isImage()) {
            if (mFFmpegMetaDataReader.readKeyframe()) {
                // Read already (or none there): no second probe.
                mProbeKeyframe = mFFmpegMetaDataReader.keyframe();
                mFrameMiss = mFFmpegMetaDataReader.keyframeMiss();
                // Without a share the probe did not look: the tile's to ask for.
                mFrameRead = mProbeKeyframe != null || frameClaimed;
            }
            mFrameUrl = url;
            mFrameHeaders = mRequestHeaders;
        }
        return true;
    }

    /** A Captured tile's keyframe costs at most this much of a segment. */
    private static final int FRAME_BYTES = 1 << 20;
    /** And this much once the first read did not hold a whole one (a 4K intra frame). */
    private static final int LARGE_FRAME_BYTES = 4 << 20;
    /** A Captured tile's picture is this wide at most. */
    private static final int FRAME_WIDTH = 320;
    /**
     * Frame reads of their own per page of a tab (a feed of bare clips costs
     * no more than this). A frame from bytes the capture's probe read anyway
     * (a TS playlist's segment) is not counted: the newest captures are listed
     * first, and counting those left the tiles on screen without a picture.
     */
    private static final int FRAMES_PER_PAGE = 8;
    /** Per tab: the page (visit id) the count is for, and how many frames it took. */
    private static final Map<Integer, int[]> sFramesTaken = new LinkedHashMap<>();

    /** A share given back: the frame cost no read of its own. */
    private static void releaseFrame(int tabId, int visitId) {
        synchronized (sFramesTaken) {
            int[] taken = sFramesTaken.get(tabId);
            if (taken != null && taken[0] == visitId && taken[1] > 0) {
                taken[1]--;
            }
        }
    }

    /** One more frame for this tab's page, if its share is not spent. */
    private static boolean claimFrame(int tabId, int visitId) {
        synchronized (sFramesTaken) {
            int[] taken = sFramesTaken.get(tabId);
            if (taken == null || taken[0] != visitId) {
                if (taken == null && sFramesTaken.size() >= 64) {
                    // The tab counted longest ago.
                    Iterator<Integer> oldest = sFramesTaken.keySet().iterator();
                    oldest.next();
                    oldest.remove();
                }
                taken = new int[]{visitId, 0};
                sFramesTaken.put(tabId, taken);
            }
            if (taken[1] >= FRAMES_PER_PAGE) {
                return false;
            }
            taken[1]++;
            return true;
        }
    }

    /**
     * A video capture the page gave no poster gets one frame of its stream,
     * read once here rather than at every bind of its tile: a keyframe from
     * the segment the probe reads (no key fetched, nothing for SAMPLE-AES or
     * DRM), decoded as a one-frame MP4, kept in memory (CaptureFrameStore).
     * The tile shows its glyph until it lands, and keeps it when nothing does.
     * When the capture's own Java probe read it, nothing is fetched again; a
     * page's reads of their own are at most {@link #FRAMES_PER_PAGE}, and what
     * they do not cover waits for its tile ({@link #onTileBare}), as does the
     * frame of a capture whose poster may yet fail. A debug build logs why a tile got no picture (tag CaptureFrame).
     */
    private void captureFrame(BrowserDownloadEntity entity) {
        String url = mFrameUrl;
        if (url == null || isCancelled() || !FileUriHelper.isVideo(entity.getMimeType())) {
            return;
        }
        DeferredFrames.Job job = new DeferredFrames.Job(entity, url,
                mFrameHeaders != null ? mFrameHeaders : mRequestHeaders, mTabId, mVisitId,
                mBrowserDownloadRepository);
        job.renditions = mFrameRenditions;
        if (!TextUtils.isEmpty(mImg) || mFrameForTile) {
            // The page's poster; the frame is for when it does not load.
            DeferredFrames.park(job);
            return;
        }
        Context context = App.getAppContext();
        if (context == null) {
            return;
        }
        if (mDeferredFrame) {
            DeferredFrames.add(job);
            return;
        }
        Keyframe k = mProbeKeyframe;
        if (mFrameRead) {
            // The capture's own probe read it (its share, if it cost one, is counted).
            if (k == null) {
                logFrame("none: " + mFrameMiss + " " + url);
                DeferredFrames.park(job);
                return;
            }
        } else {
            if (!claimFrame(mTabId, mVisitId)) {
                DeferredFrames.park(job);
                return;
            }
            JavaMetadataReader reader = new JavaMetadataReader(NetworkModule.requireClient());
            setActiveReader(reader);
            try {
                k = reader.keyframe(url, job.headers, FRAME_BYTES, PageClearKeys.forTab(mTabId), false);
            } finally {
                setActiveReader(null);
                reader.release();
            }
            if (k == null) {
                logFrame("none: " + reader.keyframeMiss() + " " + url);
                DeferredFrames.park(job);
                return;
            }
        }
        if (isCancelled()) {
            return;
        }
        Bitmap frame = ClipFrame.decode(k, context.getCacheDir(), FRAME_WIDTH);
        if (frame == null || FlatFrame.is(frame)) {
            logFrame("none: " + (frame == null ? "it did not decode" : "one colour") + " (" + k + ") " + url);
            if (frame != null) {
                job.step = 1;
                job.flatAtUs = k.timeUs;
                job.flatBytes = k.data.length;
                frame.recycle();
            }
            DeferredFrames.park(job);
            return;
        }
        if (isCancelled()) {
            frame.recycle();
            return;
        }
        byte[] jpeg = ClipFrame.jpeg(frame);
        frame.recycle();
        mBrowserDownloadRepository.setCaptureFrame(entity, null, jpeg);
        // For when it is gone from memory.
        DeferredFrames.keep(job);
        logFrame(k + " -> " + jpeg.length + " bytes " + url);
    }

    /** The tab closed: the frame reads waiting for it go. */
    static void dropDeferredFrames(int tabId) {
        DeferredFrames.dropTab(tabId);
    }

    /**
     * A Captured tile on screen ended on its glyph: no poster, one that did not
     * load, or a frame gone from memory. A frame of the video itself is read
     * for it now. Any thread; a capture with nothing parked is a map lookup.
     */
    public static void onTileBare(BrowserDownloadEntity entity) {
        if (FileUriHelper.isVideo(entity.getMimeType())) {
            DeferredFrames.bare(entity);
        }
    }

    /**
     * Frames for the progressive clips of a page that posted many at once
     * with no pictures (page state, skipProbe). The page's shares go to the
     * tiles on top: the sheet lists the newest first, so the reads wait
     * until the tab has posted none for {@link #QUIET_MS} and take the
     * newest first, one at a time on a low-priority thread, each only while
     * its capture is still listed with no picture. What the shares do not cover
     * is parked until its tile is on screen ({@link #onTileBare}): a page of
     * sixty clips costs what the user scrolls to, and no tile seen stays bare.
     */
    static final class DeferredFrames {
        static final long QUIET_MS = 1_000;
        /** Waiting per tab at most (the oldest go first). */
        static final int MAX_WAITING = 64;
        /** Parked at most, over all tabs (the oldest go first). */
        static final int MAX_PARKED = 512;
        /** Reads per capture at most: a frame that is read but never shows must not loop. */
        static final int MAX_READS = 3;

        static final class Job {
            final BrowserDownloadEntity entity;
            /** Where the frame is read from; the rendition whose key was found, once one was. */
            String url;
            Map<String, String> headers;
            final int tabId;
            final int visitId;
            final BrowserDownloadRepository repository;
            /** Its renditions were searched for a key ({@link #withKey}): once per capture. */
            boolean keyTried;
            /** How many of its frames were one flat colour: each next read takes one further in. */
            int step;
            /** The last such frame: the same one again means there is none further in. */
            long flatAtUs = -1;
            int flatBytes;
            /** A master's video renditions, the smallest first, for a frame that wants a key. */
            List<StreamEntity> renditions = Collections.emptyList();
            /** The picture its tile failed to show (null: it had none). */
            @Nullable String failed;
            int reads;

            Job(BrowserDownloadEntity entity, String url, Map<String, String> headers, int tabId, int visitId,
                BrowserDownloadRepository repository) {
                this.entity = entity;
                this.url = url;
                this.headers = headers;
                this.tabId = tabId;
                this.visitId = visitId;
                this.repository = repository;
            }
        }

        private static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "capture-frames");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        private static final Map<Integer, ArrayDeque<Job>> WAITING = new HashMap<>();
        private static final Map<Integer, ScheduledFuture<?>> TIMERS = new HashMap<>();
        /** Every capture's frame source, by capture, until its tile asks for it. */
        private static final Map<String, Job> PARKED = new LinkedHashMap<>();
        /** Parked reads whose tile asked; the last one to ask is read first. */
        private static final ArrayDeque<Job> SHOWN = new ArrayDeque<>();
        /** Tiles that asked before their read was parked (the sheet was open). */
        private static final Map<String, Asked> BARE = new LinkedHashMap<>();
        /** How long such a tile counts as on screen: a capture's probe takes seconds. */
        private static final long ASKED_MS = 30_000;

        private static final class Asked {
            /** The picture that failed. */
            final @Nullable String failed;
            final long atMs = SystemClock.elapsedRealtime();

            Asked(@Nullable String failed) {
                this.failed = failed;
            }
        }

        private DeferredFrames() {}

        static synchronized void add(Job job) {
            ArrayDeque<Job> q = WAITING.computeIfAbsent(job.tabId, k -> new ArrayDeque<>());
            Job first = q.peekFirst();
            if (first != null && first.visitId != job.visitId) {
                // The tab moved to another page: its tiles are behind the fold.
                q.clear();
            }
            q.addLast(job);
            while (q.size() > MAX_WAITING) {
                park(q.pollFirst());
            }
            ScheduledFuture<?> old = TIMERS.remove(job.tabId);
            if (old != null) {
                old.cancel(false);
            }
            final int tab = job.tabId;
            TIMERS.put(tab, EXEC.schedule(() -> run(tab), QUIET_MS, TimeUnit.MILLISECONDS));
        }

        /** The tab closed: its waiting reads go. */
        static synchronized void dropTab(int tabId) {
            WAITING.remove(tabId);
            PARKED.values().removeIf(job -> job.tabId == tabId);
            SHOWN.removeIf(job -> job.tabId == tabId);
            BARE.keySet().removeIf(key -> key.startsWith(tabId + ":"));
            ScheduledFuture<?> t = TIMERS.remove(tabId);
            if (t != null) {
                t.cancel(false);
            }
        }

        private static String key(BrowserDownloadEntity e) {
            return e.getTabId() + ":" + e.getUid();
        }

        static synchronized void park(Job job) {
            String key = key(job.entity);
            Asked asked = BARE.remove(key);
            if (asked != null && SystemClock.elapsedRealtime() - asked.atMs < ASKED_MS) {
                job.failed = asked.failed;
                readShown(job);
                return;
            }
            PARKED.put(key, job);
            trim(PARKED.keySet());
        }

        /** Parked for the next time its tile asks; a tile that asked meanwhile is being served. */
        static synchronized void keep(Job job) {
            String key = key(job.entity);
            BARE.remove(key);
            PARKED.put(key, job);
            trim(PARKED.keySet());
        }

        static synchronized void bare(BrowserDownloadEntity entity) {
            String key = key(entity);
            Job job = PARKED.remove(key);
            if (job != null) {
                job.failed = entity.getFileThumbnail();
                readShown(job);
            } else {
                BARE.put(key, new Asked(entity.getFileThumbnail()));
                trim(BARE.keySet());
            }
        }

        private static void trim(Set<String> keys) {
            if (keys.size() > MAX_PARKED) {
                Iterator<String> oldest = keys.iterator();
                oldest.next();
                oldest.remove();
            }
        }

        /** Under the class lock. */
        private static void readShown(Job job) {
            SHOWN.addLast(job);
            EXEC.execute(() -> {
                Job next;
                synchronized (DeferredFrames.class) {
                    next = SHOWN.pollLast();
                }
                if (next != null && next.repository.needsCaptureFrame(next.entity, next.failed)) {
                    read(next, true);
                }
            });
        }

        private static void run(int tabId) {
            ArrayDeque<Job> q;
            synchronized (DeferredFrames.class) {
                TIMERS.remove(tabId);
                q = WAITING.remove(tabId);
            }
            if (q == null) {
                return;
            }
            Job job;
            while ((job = q.pollLast()) != null) {
                if (!job.repository.needsCaptureFrame(job.entity, job.failed)) {
                    continue;
                }
                if (claimFrame(job.tabId, job.visitId)) {
                    read(job, false);
                } else {
                    park(job);
                }
            }
        }

        /** Renditions whose playlist is read to find one whose key is known. */
        private static final int MAX_KEY_LOOKS = 5;
        /** Renditions a key is fetched for, one after the other. */
        private static final int MAX_KEY_FETCHES = 2;
        /** A larger rendition's keyframe may not fit the bytes read. */
        private static final int KEY_FETCH_MAX_SIDE = 1088;

        /**
         * The frame of an encrypted stream whose key no one has read for its
         * smallest rendition: another rendition's, whose key the page's player
         * fetched, else with a key of our own, from the largest down: a key that
         * answers once is then the one the page's player needs least, and the
         * download finds it in KeyCache. Once per capture; the rendition that gave a frame is
         * the one read from then on.
         */
        @Nullable
        private static Keyframe withKey(JavaMetadataReader reader, Job job, Map<String, String> pageKeys) {
            job.keyTried = true;
            int looks = 0;
            for (StreamEntity v : job.renditions) {
                if (v.getStreamUrl().equals(job.url)) {
                    continue;
                }
                if (++looks > MAX_KEY_LOOKS) {
                    break;
                }
                Keyframe k = reader.keyframe(v.getStreamUrl(), headersFor(job, v), FRAME_BYTES, pageKeys, false, job.step);
                if (k != null) {
                    readFrom(job, v);
                    return k;
                }
            }
            int fetches = 0;
            for (int i = job.renditions.size() - 1; i >= 0 && fetches < MAX_KEY_FETCHES; i--) {
                StreamEntity v = job.renditions.get(i);
                if (Math.min(v.getWidth() > 0 ? v.getWidth() : v.getHeight(), v.getHeight()) > KEY_FETCH_MAX_SIDE) {
                    continue;
                }
                fetches++;
                Keyframe k = reader.keyframe(v.getStreamUrl(), headersFor(job, v), FRAME_BYTES, pageKeys, true, job.step);
                if (k != null) {
                    readFrom(job, v);
                    return k;
                }
            }
            return fetches > 0 ? null : reader.keyframe(job.url, job.headers, FRAME_BYTES,
                    pageKeys, true, job.step);
        }

        private static void readFrom(Job job, StreamEntity v) {
            job.headers = headersFor(job, v);
            job.url = v.getStreamUrl();
        }

        private static Map<String, String> headersFor(Job job, StreamEntity v) {
            if (CredentialHeaders.sameHost(job.url, v.getStreamUrl())) {
                return job.headers;
            }
            Map<String, String> h = new HashMap<>(job.headers);
            CredentialHeaders.dropAuthorization(h);
            return h;
        }

        /** {@code shown}: its tile is on screen with no picture. */
        private static void read(Job job, boolean shown) {
            Context context = App.getAppContext();
            if (context == null || job.reads++ >= MAX_READS) {
                return;
            }
            // Parked again first, whatever comes of it: a read that failed
            // (offline) or a frame gone from memory is the tile's to ask for.
            keep(job);
            JavaMetadataReader reader = new JavaMetadataReader(NetworkModule.requireClient());
            Keyframe k;
            try {
                Map<String, String> pageKeys = PageClearKeys.forTab(job.tabId);
                k = reader.keyframe(job.url, job.headers, FRAME_BYTES, pageKeys, false, job.step);
                if (k == null && shown && !job.keyTried && reader.keyframeNeedsKey()) {
                    k = withKey(reader, job, pageKeys);
                } else if (k == null && shown && reader.keyframeCut()) {
                    k = reader.keyframe(job.url, job.headers, LARGE_FRAME_BYTES, pageKeys, false, job.step);
                }
            } catch (RuntimeException e) {
                k = null;
            } finally {
                reader.release();
            }
            if (k == null) {
                logFrame("none: " + reader.keyframeMiss() + " " + job.url);
                return;
            }
            Bitmap frame = ClipFrame.decode(k, context.getCacheDir(), FRAME_WIDTH);
            if (frame != null && FlatFrame.is(frame)) {
                logFrame("one colour (" + k + ") " + job.url);
                frame.recycle();
                frame = null;
                boolean again = k.timeUs == job.flatAtUs && k.data.length == job.flatBytes;
                if (job.step < MediaProbe.LAST_KEYFRAME_STEP && !again) {
                    job.step++;
                    job.flatAtUs = k.timeUs;
                    job.flatBytes = k.data.length;
                    // Bounded by the steps: a dark film keeps its reads for
                    // when its frame is gone from memory.
                    job.reads--;
                    if (shown) {
                        read(job, true);
                    }
                    return;
                }
            }
            if (frame == null) {
                logFrame("none: it did not decode (" + k + ") " + job.url);
                return;
            }
            byte[] jpeg = ClipFrame.jpeg(frame);
            frame.recycle();
            job.repository.setCaptureFrame(job.entity, job.failed, jpeg);
            logFrame(k + " -> " + jpeg.length + " bytes (deferred) " + job.url);
        }
    }

    private static void logFrame(String m) {
        if (BuildConfig.DEBUG) {
            Log.d("CaptureFrame", m);
        }
    }

    /**
     * A master playlist the catcher found, read as text: no FFmpeg. FFmpeg
     * opens every rendition a master names and gives the whole master up when
     * one of them fails: ours has no WebVTT demuxer, so a master with a
     * subtitle rendition (Brightcove's, for one) was dropped, and what was left
     * on the sheet were the renditions the player fetched one by one, a video
     * without its sound among them.
     *
     * <p>The renditions are offered as {@link #processHlsMaster} offers a
     * parser's, each video with its audio playlist. The first one's playlist is
     * read as well: it must list segments (a dead link stays off the sheet), its
     * keys must not need DRM, and it says how long the video is. A master that
     * states no sizes gets bitrates as labels.
     *
     * @return whether it is offered; null for anything but a master with video
     *         (a media playlist, a file), which is the probe's to read
     */
    @Nullable
    private Boolean processMaster(BrowserDownloadEntity entity) {
        if (isCancelled() || !mUrl.toLowerCase(Locale.US).contains(".m3u8")) {
            return null;
        }
        String master = readText(mUrl, mRequestHeaders);
        ArrayList<StreamEntity> variants =
                JsonHelper.parseVariants(M3U8Parser.parseMaster(master, mUrl), null);
        if (variants == null || variants.isEmpty()) {
            return null;
        }
        if (HlsPlaylistFacts.of(master).drm || isCancelled()) {
            return false;
        }
        String first = variants.get(0).getStreamUrl();
        // The master's Authorization is for its own host.
        Map<String, String> headers = new HashMap<>(mRequestHeaders);
        if (!CredentialHeaders.sameHost(mUrl, first)) {
            CredentialHeaders.dropAuthorization(headers);
        }
        HlsPlaylistFacts facts = HlsPlaylistFacts.of(readText(first, headers));
        if (!facts.media || facts.drm || isCancelled()) {
            Log.w(TAG, "master not offered: media=" + facts.media + " drm=" + facts.drm);
            return false;
        }
        Log.d(TAG, "master read as text: " + variants.size() + " rendition(s)");
        if (facts.durationUs > 0) {
            entity.setFileDuration(facts.durationUs);
        }
        if (!facts.live) mSubtitles = M3U8Parser.subtitles(master, mUrl);
        // The player's own requests for the parts are this capture again.
        entity.setSiblingUrls(new ArrayList<>(M3U8Parser.playlists(master, mUrl)));
        offerRenditions(entity, variants, false);
        frameFromSmallest(variants);
        return true;
    }

    /** The tile's frame, when one is read, comes from the master's smallest video rendition. */
    private void frameFromSmallest(List<StreamEntity> variants) {
        StreamEntity smallest = smallestVideo(variants);
        if (smallest == null) {
            return;
        }
        mFrameUrl = smallest.getStreamUrl();
        mFrameRenditions = new ArrayList<>();
        for (StreamEntity v : variants) {
            if (v.getHeight() > 0 && !TextUtils.isEmpty(v.getStreamUrl())) {
                mFrameRenditions.add(v);
            }
        }
        mFrameRenditions.sort(Comparator.comparingInt(StreamEntity::getHeight));
        mFrameHeaders = new HashMap<>(mRequestHeaders);
        if (!CredentialHeaders.sameHost(mUrl, mFrameUrl)) {
            CredentialHeaders.dropAuthorization(mFrameHeaders);
        }
    }

    /** The rendition with a picture that costs the least to read a frame of. */
    @Nullable
    private static StreamEntity smallestVideo(List<StreamEntity> variants) {
        StreamEntity best = null;
        for (StreamEntity v : variants) {
            if (v.getHeight() <= 0 || TextUtils.isEmpty(v.getStreamUrl())) {
                continue;
            }
            if (best == null || v.getHeight() < best.getHeight()
                    || (v.getHeight() == best.getHeight() && v.getBitrate() < best.getBitrate())) {
                best = v;
            }
        }
        return best;
    }

    /**
     * Single-URL media capture with skipProbe set (a podcast episode): the
     * metadatareader probe's only output we actually need was the duration, and
     * the parser already supplied it (formatted onto the entity in
     * prepareEntity). So classify from the URL-derived mime instead of opening
     * the file.
     *
     * <p>Audio only: returns {@code false} for anything we can't positively type
     * as audio from the URL (e.g. an extensionless tracking enclosure), so
     * {@link #processTask} falls through to the probe and never misclassifies.
     * type FILE keeps it on the raw {@code HttpDownloadStrategy} — the same
     * strategy the probe yields for a progressive audio file. Rebuilds the one
     * duration tag {@link #parseTags} would have added for the Capture view.</p>
     */
    private boolean processMediaSkipProbe(BrowserDownloadEntity entity) {
        String mime = entity.getMimeType();
        if (!FileUriHelper.isAudio(mime)) {
            return false;
        }
        entity.setType(UrlType.FILE.getValue());
        entity.setAudio(true);
        String duration = entity.getFileDuration();
        if (!TextUtils.isEmpty(duration)) {
            ArrayList<MediaTagEntity> tags = new ArrayList<>();
            tags.add(new MediaTagEntity(entity.getUid(), duration, MediaTagEntity.TYPE_DURATION));
            entity.setTags(tags);
        }
        return true;
    }

    /**
     * Deezer full track — a decrypt-on-download capture (see {@link UrlType#DEEZER}
     * / {@link com.solarized.firedown.manager.DeezerStrategy}). The parser already
     * supplied title/artist/cover/duration and the session cookie, and the stream
     * MUST NOT be probed — the wire serves Blowfish-striped ciphertext, unopenable
     * by ffmpeg — so this only stamps the audio entity from the format declared in
     * the synthetic URL (?fmt=). No network, no probe; the real CDN URL and the
     * decryption happen later in DeezerStrategy.
     */
    private boolean processDeezer(BrowserDownloadEntity entity) {
        boolean flac = mUrl.contains("fmt=FLAC");
        entity.setMimeType(flac ? FileUriHelper.MIMETYPE_AUDIO_FLAC : FileUriHelper.AUDIO_MP3);
        entity.setType(UrlType.DEEZER.getValue());
        entity.setAudio(true);
        // Rebuild the duration display tag the Capture view reads (prepareEntity
        // set the raw value; the probe path would normally add this tag).
        String duration = entity.getFileDuration();
        if (!TextUtils.isEmpty(duration)) {
            ArrayList<MediaTagEntity> tags = new ArrayList<>();
            tags.add(new MediaTagEntity(entity.getUid(), duration, MediaTagEntity.TYPE_DURATION));
            entity.setTags(tags);
        }
        return true;
    }

    private void parseMetadata(BrowserDownloadEntity entity, MediaInfo metadata) {
        entity.setType(metadata.getType());
        if (metadata.getType() == UrlType.MEDIA.getValue()) {
            // An HLS/DASH manifest: the catcher's Content-Length (the emit's
            // `size`) measured the PLAYLIST, not the video the download muxes,
            // and the Captured sheet would show it as the capture's size.
            entity.setFileLength(0);
        }
        ArrayList<StreamEntity> streams = mFFmpegMetaDataReader.getStreams();
        String mime = mFFmpegMetaDataReader.getMimeType(entity.getMimeType());

        entity.setAudio(metadata.isAudio());
        entity.setStreams(streams);
        entity.setHasVariants(streams.size() > 1);
        entity.setMimeType(mime);
        entity.setFileDuration(metadata.getDuration());
        entity.setPHash(metadata.getPHash());

        parseTags(entity, streams, mime);
    }

    // ========================================================================
    // Subtitle
    // ========================================================================

    private void processSubtitle(BrowserDownloadEntity entity) {
        String lower = mUrl.toLowerCase(Locale.US);
        String mime = lower.contains(".srt") ? FileUriHelper.MIMETYPE_SRT : FileUriHelper.MIMETYPE_VTT;
        entity.setMimeType(mime);
        entity.setType(UrlType.SUBTITLE.getValue());
        appendLanguageTag(entity);
    }

    private void appendLanguageTag(BrowserDownloadEntity entity) {
        appendLanguageTag(entity, mLanguage);
    }

    private void appendLanguageTag(BrowserDownloadEntity entity, String language) {
        // A long page title is cut HERE, before the tag (and also when there
        // is no tag): the engine does not shorten a subtitle's name
        // (DownloadRequest.titleFromCapture), so the "[lang]" that tells the
        // tracks apart is never what is cut.
        String existing = entity.getFileName();
        if (!TextUtils.isEmpty(existing) && entity.isNamedByPage()) {
            existing = FileUriHelper.shortenTitle(existing);
            entity.setFileName(existing);
        }
        if (TextUtils.isEmpty(language)) return;
        if (!TextUtils.isEmpty(existing)) {
            entity.setFileName(existing + " [" + language + "]");
        }
        // Also surface the language as a visible chip in the Capture fragment
        // (the filename suffix only shows once the row is expanded). Humanised,
        // e.g. "en" -> "English", "en-auto" -> "English (auto)".
        String display = localizeLanguage(language);
        if (TextUtils.isEmpty(display)) return;
        ArrayList<MediaTagEntity> tags = entity.getTags();
        if (tags == null) tags = new ArrayList<>();
        tags.add(new MediaTagEntity(entity.getUid(), display, MediaTagEntity.TYPE_LANGUAGE));
        entity.setTags(tags);
    }

    /**
     * Humanise a caption language tag: "en" -> "English",
     * "pt-BR" -> "Portuguese (Brazil)", "en-auto" -> "English (auto)" (the
     * "-auto" suffix marks YouTube ASR/auto-generated tracks). Falls back to
     * the raw code if the locale can't be resolved.
     */
    private String localizeLanguage(String code) {
        if (TextUtils.isEmpty(code)) return null;
        boolean auto = code.endsWith("-auto");
        String base = auto ? code.substring(0, code.length() - "-auto".length()) : code;
        String display = base;
        try {
            String name = Locale.forLanguageTag(base).getDisplayName();
            if (!TextUtils.isEmpty(name) && !name.equalsIgnoreCase(base)) {
                display = name;
            }
        } catch (Exception ignored) {
            // keep the raw code
        }
        return auto ? display + " (auto)" : display;
    }

    // ========================================================================
    // HLS master
    // ========================================================================

    /**
     * Fetch the HLS master playlist (same fetch-and-parse-in-the-task shape as
     * {@link #processSvg}) and enumerate its qualities with {@link M3U8Parser} —
     * text only, never opening a segment, so a single-use AES key is never burned
     * at capture. A tile left without a picture reads one segment's head later
     * ({@link #frameFromSmallest}), with a key only as {@link DeferredFrames#withKey} says. The parsed variants run through {@link VariantProcessor} with
     * {@code skipProbe} (no ffmpeg). On any failure (fetch error / not a master)
     * we fall back to the ffmpeg probe of the master URL.
     */
    private boolean processHlsMaster(BrowserDownloadEntity entity) throws Exception {
        String master = null;
        try {
            master = WebUtils.getString(mUrl, mRequestHeaders);
        } catch (Exception e) {
            Log.w(TAG, "HLS master fetch failed, ffmpeg fallback: " + mUrl, e);
        }
        if (TextUtils.isEmpty(master)) {
            return processFFmpeg(entity, mUrl);
        }

        JSONArray arr = M3U8Parser.parseMaster(master, mUrl);
        ArrayList<StreamEntity> variants = JsonHelper.parseVariants(arr, null);
        if (variants == null || variants.isEmpty()) {
            Log.w(TAG, "HLS master had no variants, ffmpeg fallback: " + mUrl);
            return processFFmpeg(entity, mUrl);
        }

        boolean live = false;
        if (mMeasure) {
            HlsPlaylistFacts facts = firstRendition(variants.get(0).getStreamUrl());
            if (HlsPlaylistFacts.of(master).drm || facts.drm) {
                Log.w(TAG, "HLS master of a DRM system's stream: " + mUrl);
                return false;
            }
            live = facts.live;
            if (entity.getDurationTime() <= 0 && facts.durationUs > 0) {
                entity.setFileDuration(facts.durationUs);
            }
        }
        // The player's own requests for the parts are this capture again, beside
        // what the page's player listed with it.
        Set<String> parts = new LinkedHashSet<>();
        if (entity.getSiblingUrls() != null) {
            parts.addAll(entity.getSiblingUrls());
        }
        parts.addAll(M3U8Parser.playlists(master, mUrl));
        entity.setSiblingUrls(new ArrayList<>(parts));

        offerRenditions(entity, variants, mMeasure);
        // No segment is opened at capture: the frame is read only for a tile
        // left without a picture (X gives none for a clip it did not describe).
        frameFromSmallest(variants);
        mFrameForTile = true;
        // A player's master the page-state bridge read. Not a parser's: Kick
        // lists ten languages with nothing in them.
        if (mMeasure && !live && entity.getDurationTime() > 0) mSubtitles = M3U8Parser.subtitles(master, mUrl);
        return true;
    }

    /**
     * The first rendition's playlist of a player's master the page-state bridge
     * read: whether its keys need DRM and how long it is, neither of which the
     * master says. One that cannot be read says nothing: offered, as before.
     */
    private HlsPlaylistFacts firstRendition(String rendition) {
        Map<String, String> headers = new HashMap<>(mRequestHeaders);
        if (!CredentialHeaders.sameHost(mUrl, rendition)) {
            CredentialHeaders.dropAuthorization(headers);
        }
        return HlsPlaylistFacts.of(readText(rendition, headers));
    }

    /**
     * Lists the subtitles of a listed video's master, one capture per language,
     * tied to the video ({@code captionOf}): its options page and the Captions
     * choice offer them, no tile of their own. Nothing for a capture that turned
     * out to be another one's copy: that one brought them.
     */
    private void addSubtitles(BrowserDownloadEntity video) {
        if (mSubtitles.isEmpty() || !mBrowserDownloadRepository.holds(video)) return;
        int asked = 0;
        for (M3U8Parser.Subtitle subtitle : mSubtitles) {
            if (isCancelled() || asked++ >= MAX_SUBTITLES) return;
            // Its playlist says whether HlsSubtitleStrategy can read it (WebVTT, not TTML in MP4).
            Map<String, String> headers = new HashMap<>(mRequestHeaders);
            if (!CredentialHeaders.sameHost(mUrl, subtitle.url)) CredentialHeaders.dropAuthorization(headers);
            HlsSubtitlePlaylist list = HlsSubtitlePlaylist.parse(readText(subtitle.url, headers), subtitle.url);
            if (list.pieces.isEmpty() || list.unsupported) continue;
            BrowserDownloadEntity track = new BrowserDownloadEntity();
            track.setUid(subtitle.url.hashCode());
            track.setCaptionOf(video.getUid());
            track.setFileUrl(subtitle.url);
            track.setType(UrlType.HLS_SUBTITLE.getValue());
            track.setMimeType(FileUriHelper.MIMETYPE_VTT);
            track.setFileOrigin(video.getFileOrigin());
            track.setHeaders(headers);
            track.setTabId(mTabId);
            track.setVisitId(mVisitId);
            track.setPendingLoadSeq(mPendingLoadSeq);
            track.setUpdateTime(mArrivedAt);
            track.setIncognito(mIncognito);
            track.setFileName(video.getFileName());
            track.setNamedByPage(video.isNamedByPage());
            track.setPageTitled(video.isPageTitled());
            appendLanguageTag(track, subtitle.language);
            mBrowserDownloadRepository.addValue(track);
        }
    }

    /** A playlist's text; asked for once more when nothing came (one lost request must not cost the capture). */
    private String readText(String url, Map<String, String> headers) {
        String text = WebUtils.getString(url, headers);
        return TextUtils.isEmpty(text) && !isCancelled() ? WebUtils.getString(url, headers) : text;
    }

    /** Lists a master's renditions, read from its text, as the capture's qualities. */
    private void offerRenditions(BrowserDownloadEntity entity, ArrayList<StreamEntity> variants,
                                 boolean measure) {
        // Represent the capture by its first (best) rendition, matching the
        // variant-message convention (entity url = a playable rendition, not the
        // master). skipProbe = true: trust the parsed metadata, don't decrypt.
        String first = variants.get(0).getStreamUrl();
        if (!TextUtils.isEmpty(first)) {
            entity.setFileUrl(first);
        }
        // Any emitted size measured the master playlist, not a rendition.
        entity.setFileLength(0);
        // Came from M3U8Parser on a fetched master → definitionally HLS manifests.
        VariantProcessor processor = new VariantProcessor(mRequestHeaders, true, true)
                .setProbeRegistry(this);
        // The master's Authorization is for its own host: renditions on
        // another one go without it.
        if (!CredentialHeaders.sameHost(mUrl, first)) {
            CredentialHeaders.dropAuthorization(mRequestHeaders);
        }
        // A master that states no sizes (Pluto TV): open each rendition once
        // for its size, and the clip's length with it. Only for the page-state
        // bridge's generic captures (`measure`): opening a rendition fetches
        // its key, and a site with single-use keys (niconico) has a parser,
        // whose host the bridge never posts.
        if (measure) processor.measureUnsized(entity, variants, this::isCancelled);
        processor.process(entity, variants);
    }

    // ========================================================================
    // Mega.nz folder (zero-knowledge AES)
    // ========================================================================

    private static final String MEGA_API = "https://g.api.mega.co.nz/cs";

    /**
     * Enumerate a Mega.nz folder-link tree and emit one capture per media file.
     *
     * <p>Mega is zero-knowledge: the folder share key is in the URL fragment
     * (read page-world by the bridge and carried here as {@code mMegaMasterKey}),
     * never on the wire. We POST the anonymous cs {@code f} command (scoped by
     * {@code &n=<folder>}) to list every node, then for each <b>file</b> node
     * decrypt its key with the share key (AES-ECB), decrypt its attributes for the
     * filename (AES-CBC), and — for media files — emit a {@link BrowserDownloadEntity}
     * whose URL is a self-describing synthetic link carrying the per-file key. The
     * actual {@code g}-URL resolution + AES-CTR stream decrypt happen later in
     * {@code MegaStrategy}; nothing is fetched or decrypted at capture time.
     *
     * <p>Like the HLS-master path this builds its own entities and adds them
     * directly (one folder yields many downloads), so it returns {@code false}:
     * the prepared folder entity itself is not a download.
     */
    private boolean processMegaFolder(BrowserDownloadEntity folderEntity) {
        if (TextUtils.isEmpty(mMegaFolderHandle) || TextUtils.isEmpty(mMegaMasterKey)) {
            Log.w(TAG, "Mega: missing folder handle / master key");
            return false;
        }
        byte[] masterKey = MegaCrypto.b64(mMegaMasterKey);
        if (masterKey.length != 16) {
            Log.w(TAG, "Mega: master key is " + masterKey.length + " bytes, expected 16 (folder link)");
            return false;
        }

        // Anonymous tree listing — the &n=<folderHandle> scopes the share.
        String body = "[{\"a\":\"f\",\"c\":1,\"r\":1,\"ca\":1}]";
        String url = MEGA_API + "?id=" + Math.abs(new SecureRandom().nextInt()) + "&n=" + mMegaFolderHandle;
        String response;
        try {
            response = WebUtils.postContent(url, body, new HashMap<>());
        } catch (Exception e) {
            Log.w(TAG, "Mega: folder enumeration failed", e);
            return false;
        }

        JSONArray nodes = MegaCrypto.parseFolderNodes(response);
        if (nodes == null || nodes.length() == 0) {
            Log.w(TAG, "Mega: empty / error folder response for " + mMegaFolderHandle);
            return false;
        }

        String folderPage = "https://mega.nz/folder/" + mMegaFolderHandle;
        int emitted = 0;
        for (int i = 0; i < nodes.length(); i++) {
            try {
                JSONObject node = nodes.getJSONObject(i);
                if (node.optInt("t", -1) != 0) continue; // files only (t==0)

                String nodeHandle = node.optString("h", "");
                String encKey = MegaCrypto.shareKeyPart(node.optString("k", ""));
                long size = node.optLong("s", 0);
                if (TextUtils.isEmpty(nodeHandle) || TextUtils.isEmpty(encKey)) continue;

                byte[] nodeKey = MegaCrypto.decryptNodeKey(masterKey, encKey);
                if (nodeKey == null || nodeKey.length != 32) continue; // a file key is 256-bit

                String name = MegaCrypto.decryptName(nodeKey, node.optString("a", ""));
                if (TextUtils.isEmpty(name)) name = nodeHandle;

                // "All media files": keep video / audio / image, drop archives,
                // docs, etc. — the Captured sheet is a media surface.
                String mime = FileUriHelper.getMimeTypeFromFile(name);
                if (!FileUriHelper.isVideo(mime) && !FileUriHelper.isAudio(mime)
                        && !FileUriHelper.isImage(mime)) {
                    continue;
                }

                // Self-describing synthetic URL: a valid https URL (so
                // URLUtil.isValidUrl passes and uid = url.hashCode() dedups per
                // file) carrying the per-file key. MegaStrategy re-derives the AES
                // key + nonce from `fk` and does the g-URL fetch + CTR decrypt. The
                // "/folder/<h>/file/<node>" shape tells MegaStrategy to use the cs
                // `n` (folder-scoped) download call.
                String fileUrl = folderPage + "/file/" + nodeHandle
                        + "?fk=" + MegaCrypto.b64encode(nodeKey);
                String thumb = fetchMegaThumbnail(nodeKey, node.optString("fa", null), mMegaFolderHandle);
                emitMegaEntity(fileUrl, name, mime, size, folderPage, thumb);
                emitted++;
            } catch (Exception ex) {
                Log.w(TAG, "Mega: node parse failed", ex);
            }
        }

        Log.d(TAG, "Mega: emitted " + emitted + " media file(s) from folder " + mMegaFolderHandle);
        return false; // entities added above; the folder itself is not a download
    }

    /**
     * Single Mega.nz file / embed link. The 256-bit key in the URL fragment IS
     * the cleartext node key (no master-key decryption — that's the folder case),
     * so we just fetch the file's attributes ({@code [{"a":"g","p":<handle>}]} —
     * no {@code g:1}, so no temp download URL is minted at capture) for the
     * filename + size, decrypt the name with the file key, and emit one entity.
     * The synthetic URL uses the "/file/<handle>" shape, which tells MegaStrategy
     * to use the cs `p` (public-handle) download call rather than `n`.
     */
    private boolean processMegaFile(BrowserDownloadEntity fileEntity) {
        if (TextUtils.isEmpty(mMegaFileHandle) || TextUtils.isEmpty(mMegaFileKey)) {
            Log.w(TAG, "Mega: missing file handle / key");
            return false;
        }
        byte[] nodeKey = MegaCrypto.b64(mMegaFileKey);
        if (nodeKey.length != 32) {
            Log.w(TAG, "Mega: file key is " + nodeKey.length + " bytes, expected 32");
            return false;
        }

        String filePage = "https://mega.nz/file/" + mMegaFileHandle;
        String fileUrl = filePage + "?fk=" + MegaCrypto.b64encode(nodeKey);

        // Best-effort attributes fetch for the real name + size. A transient
        // failure shouldn't drop the only capture (unlike a folder, there's no
        // other file to fall back to), so on failure we still emit with a
        // page-title / handle name and let MegaStrategy resolve the rest.
        String name = null;
        long size = 0;
        String fa = null;
        String body = "[{\"a\":\"g\",\"p\":\"" + mMegaFileHandle + "\"}]";
        String url = MEGA_API + "?id=" + Math.abs(new SecureRandom().nextInt());
        try {
            String response = WebUtils.postContent(url, body, new HashMap<>());
            JSONArray arr = new JSONArray(response.trim());
            Object first = arr.length() > 0 ? arr.get(0) : null;
            if (first instanceof JSONObject) {
                JSONObject obj = (JSONObject) first;
                size = obj.optLong("s", 0);
                name = MegaCrypto.decryptName(nodeKey, obj.optString("at", ""));
                fa = obj.optString("fa", null);
            }
        } catch (Exception e) {
            Log.w(TAG, "Mega: file attribute fetch failed (emitting anyway)", e);
        }
        if (TextUtils.isEmpty(name)) {
            name = !TextUtils.isEmpty(mName) ? mName : mMegaFileHandle;
        }

        String mime = FileUriHelper.getMimeTypeFromFile(name);
        if (!FileUriHelper.isVideo(mime) && !FileUriHelper.isAudio(mime)
                && !FileUriHelper.isImage(mime)) {
            // A name we couldn't resolve to a media mime (e.g. attr fetch failed
            // and there's no extension) — default to mp4 so an embedded Mega video
            // still captures rather than being silently dropped.
            mime = FileUriHelper.MIMETYPE_MP4;
        }

        // A single-file g call is anonymous (public handle, no folder scope).
        String thumb = fetchMegaThumbnail(nodeKey, fa, null);
        emitMegaEntity(fileUrl, name, mime, size, filePage, thumb);
        Log.d(TAG, "Mega: emitted single file " + mMegaFileHandle + " (" + name + ")");
        return false; // entity added above; this capture row is the download
    }

    /** Build + commit one Mega capture entity (dedups by uid internally). */
    private void emitMegaEntity(String fileUrl, String name, String mime, long size,
                                String origin, String thumbnail) {
        BrowserDownloadEntity e = new BrowserDownloadEntity();
        e.setUid(fileUrl.hashCode());
        e.setFileUrl(fileUrl);
        e.setFileName(name);
        e.setFileNameForced(true); // the decrypted Mega name is authoritative
        e.setFileOrigin(origin);
        e.setMimeType(mime);
        e.setType(UrlType.MEGA.getValue());
        e.setAudio(FileUriHelper.isAudio(mime));
        e.setFileLength(size);
        // The synthetic URL can't be fetched for a frame, so a real thumbnail can
        // only come from Mega's stored file-attribute JPEG (a data: URI here).
        e.setFileThumbnail(!TextUtils.isEmpty(thumbnail) ? thumbnail : mImg);
        // Must be non-null: the Captured adapter feeds getFileHeaders() straight
        // into Glide's RequestOptions.set(HEADERS, …), which NPEs on a null value
        // (every other capture path sets it via prepareEntity). Mega's gfs
        // download URL is self-authorizing, so the content doesn't matter — only
        // that it isn't null; reuse the page's request headers like the rest do.
        e.setHeaders(mRequestHeaders);
        e.setTabId(mTabId);
        e.setVisitId(mVisitId);
        e.setPendingLoadSeq(mPendingLoadSeq);
        e.setRequestId(mRequestId);
        e.setIncognito(mIncognito);
        e.setUpdateTime(mArrivedAt);
        mBrowserDownloadRepository.addValue(e);
    }

    /**
     * Best-effort fetch of a Mega file's stored thumbnail (the type-0
     * file-attribute JPEG, ~120px), returned as a {@code data:image/jpeg;base64,…}
     * URI for the Captured grid — the only real preview available pre-download,
     * since the encrypted media itself can't be frame-decoded over the wire.
     *
     * <p>Two steps against Mega's API, both anonymous: {@code ufa} resolves the
     * file-attribute storage URL for the thumbnail handle, then a binary POST of
     * the 8-byte handle returns {@code handle(8) + len(4 LE) + AES-CBC JPEG},
     * which we decrypt with the file key. Any failure (no thumbnail, network,
     * malformed framing) returns {@code null} and the row falls back to the mime
     * tile — never fatal.
     *
     * @param folderScope the share handle for a folder file (cs {@code &n}), or
     *                    {@code null} for an anonymous single-file link.
     */
    private String fetchMegaThumbnail(byte[] nodeKey, String fa, String folderScope) {
        Log.d(TAG, "Mega thumb: fa=" + fa);
        String handle = MegaCrypto.faHandle(fa, 0); // 0 = thumbnail
        if (handle == null) {
            Log.d(TAG, "Mega thumb: no type-0 (thumbnail) handle in fa — file has no stored thumbnail");
            return null;
        }
        try {
            // 1. Resolve the file-attribute storage URL.
            String reqUrl = MEGA_API + "?id=" + Math.abs(new SecureRandom().nextInt())
                    + (TextUtils.isEmpty(folderScope) ? "" : "&n=" + folderScope);
            String reqBody = "[{\"a\":\"ufa\",\"fah\":\"" + handle + "\",\"ssl\":2,\"r\":1}]";
            String resp = WebUtils.postContent(reqUrl, reqBody, new HashMap<>());
            Log.d(TAG, "Mega thumb: handle=" + handle + " ufa resp=" + resp);
            JSONArray arr = new JSONArray(resp.trim());
            Object first = arr.length() > 0 ? arr.get(0) : null;
            if (!(first instanceof JSONObject)) {
                Log.w(TAG, "Mega thumb: ufa returned no object (error code?) — " + resp);
                return null;
            }
            String faUrl = ((JSONObject) first).optString("p", null);
            if (TextUtils.isEmpty(faUrl)) {
                Log.w(TAG, "Mega thumb: ufa response had no `p` URL — " + resp);
                return null;
            }
            Log.d(TAG, "Mega thumb: faUrl=" + faUrl);

            // 2. POST the 8-byte handle; response is handle(8) + len(4 LE) + blob.
            byte[] handleBytes = MegaCrypto.b64(handle);
            byte[] raw = WebUtils.postBytes(faUrl, handleBytes);
            Log.d(TAG, "Mega thumb: handleBytes=" + handleBytes.length
                    + " raw resp len=" + (raw == null ? -1 : raw.length)
                    + " head=" + hex(raw, 28));
            if (raw == null || raw.length < 12) {
                Log.w(TAG, "Mega thumb: fa-server response too short");
                return null;
            }
            int len = (raw[8] & 0xFF) | ((raw[9] & 0xFF) << 8)
                    | ((raw[10] & 0xFF) << 16) | ((raw[11] & 0xFF) << 24);
            Log.d(TAG, "Mega thumb: framed blob len=" + len + " (raw=" + raw.length + ")");
            if (len <= 0 || 12 + len > raw.length) {
                Log.w(TAG, "Mega thumb: framed length out of range (framing/endianness wrong?)");
                return null;
            }
            byte[] enc = new byte[len];
            System.arraycopy(raw, 12, enc, 0, len);

            byte[] jpeg = MegaCrypto.decryptFileAttr(nodeKey, enc);
            boolean isJpeg = jpeg != null && jpeg.length > 2
                    && (jpeg[0] & 0xFF) == 0xFF && (jpeg[1] & 0xFF) == 0xD8;
            Log.d(TAG, "Mega thumb: decrypted len=" + (jpeg == null ? -1 : jpeg.length)
                    + " head=" + hex(jpeg, 6) + " jpegMagic=" + isJpeg);
            if (jpeg == null || jpeg.length == 0) {
                return null;
            }
            return "data:image/jpeg;base64," + Base64.encodeToString(
                    jpeg, Base64.NO_WRAP);
        } catch (Exception e) {
            Log.w(TAG, "Mega: thumbnail fetch failed", e);
            return null;
        }
    }

    /** Hex of the first {@code max} bytes, for protocol diagnostics. */
    private static String hex(byte[] b, int max) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(max, b.length);
        for (int i = 0; i < n; i++) {
            sb.append(String.format(Locale.US, "%02x", b[i] & 0xFF));
        }
        return sb.toString();
    }

    // ========================================================================
    // SVG
    // ========================================================================

    private void processSvg(BrowserDownloadEntity entity) throws Exception {
        String svgString = WebUtils.getString(mUrl, mRequestHeaders);
        if (svgString == null)
            throw new IllegalStateException("Failed to fetch SVG: " + mUrl);
        SVG svg = SVG.getFromString(svgString);
        int width = (int) svg.getDocumentWidth();
        int height = (int) svg.getDocumentHeight();

        if (width > 0 && height > 0) {
            ArrayList<MediaTagEntity> tags = new ArrayList<>();
            tags.add(new MediaTagEntity(entity.getUid(),
                    String.format(Locale.US, "%dx%d", width, height),
                    MediaTagEntity.TYPE_RESOLUTION));
            entity.setTags(tags);
        }
        entity.setMimeType(FileUriHelper.MIMETYPE_SVG);
        entity.setType(UrlType.SVG.getValue());
    }

    // ========================================================================
    // Tags
    // ========================================================================

    private void parseTags(BrowserDownloadEntity entity, ArrayList<StreamEntity> streams, String mime) {
        ArrayList<MediaTagEntity> tags = new ArrayList<>();
        String duration = entity.getFileDuration();
        int uid = entity.getUid();

        Log.d(TAG, "parseTags mime: " + mime + " url: " + mUrl + " info: " + streams.get(0).getInfo());
        if (FileUriHelper.isVideo(mime) || FileUriHelper.isAudio(mime)) {
            if (!TextUtils.isEmpty(duration)) {
                tags.add(new MediaTagEntity(uid, duration, MediaTagEntity.TYPE_DURATION));
            }
            if (streams.size() == 1) {
                tags.add(new MediaTagEntity(uid, streams.get(0).getInfo(), MediaTagEntity.TYPE_QUALITY));
            }
        } else if (FileUriHelper.isImage(mime) || FileUriHelper.isSVG(mime)) {
            if (!streams.isEmpty()) {
                String resolution = streams.get(0).getInfo();
                if (!TextUtils.isEmpty(resolution)) {
                    tags.add(new MediaTagEntity(uid, resolution, MediaTagEntity.TYPE_RESOLUTION));
                }
            }
        }
        entity.setTags(tags);
    }

    // ========================================================================
    // Display name
    // ========================================================================

    private void applyDisplayName(BrowserDownloadEntity entity) {
        // Subtitles and YouTube timedtext already had their filename built in
        // processSubtitle / the TIMEDTEXT branch (with optional [lang] suffix).
        // Don't let the variant/page-title rename logic overwrite them.
        if (mUrlType == UrlType.SUBTITLE || mUrlType == UrlType.TIMEDTEXT) {
            DebugLog.d(NAME_TAG, "applyDisplayName: kept (subtitle/timedtext) name="
                    + DebugLog.preview(entity.getFileName()));
            return;
        }

        // An image the page names (its alt, its caption, the card it sits
        // in: buildImageMetadata in content-script.js) keeps that name, one word
        // or not. The rules below would turn "Petrolero" with a description
        // into "Petrolero - <description>".
        if (!TextUtils.isEmpty(mName) && (mUrlType == UrlType.IMAGE || mUrlType == UrlType.SVG)) {
            DebugLog.d(NAME_TAG, "applyDisplayName: kept (image named by the page) name="
                    + DebugLog.preview(entity.getFileName()));
            return;
        }

        String current = entity.getFileName();
        if (!TextUtils.isEmpty(current) && !WebUtils.isUrlDerivedName(current)) {
            DebugLog.d(NAME_TAG, "applyDisplayName: kept (already descriptive) name="
                    + DebugLog.preview(current));
            return;
        }
        DebugLog.d(NAME_TAG, "applyDisplayName: rewriting, current=" + DebugLog.preview(current)
                + " urlDerived=" + WebUtils.isUrlDerivedName(current));

        // Variant flow already populates mName + mDescription from the
        // parser extension. For these we keep the
        // existing "author - text" build to preserve the established
        // filename shape downstream code may depend on.
        String name = WebUtils.joinNameAndText(mName, mDescription);
        if (!TextUtils.isEmpty(name)) {
            DebugLog.d(NAME_TAG, "applyDisplayName: buildFileName -> " + DebugLog.preview(name));
            entity.setFileName(name);
            return;
        }

        // Generic captured-media flow: the webrequests content script pushed
        // the live page title into mName (and optional meta description into
        // mDescription). Only apply for audio/video — image filenames take
        // their cue from alt text / URL slug, not the page they appeared on.
        String mime = entity.getMimeType();
        if (!FileUriHelper.isVideo(mime) && !FileUriHelper.isAudio(mime)) {
            DebugLog.d(NAME_TAG, "applyDisplayName: kept (not audio/video) mime=" + mime
                    + " name=" + DebugLog.preview(current));
            return;
        }

        String hostname = null;
        try {
            hostname = Uri.parse(entity.getFileOrigin()).getHost();
        } catch (Exception ignored) {
        }
        String descriptive = WebUtils.sanitizeTitleForFilename(mName, hostname);
        DebugLog.d(NAME_TAG, "applyDisplayName: sanitizeTitleForFilename(title="
                + DebugLog.preview(mName) + ", host=" + hostname + ") -> "
                + DebugLog.preview(descriptive));
        if (descriptive != null) {
            entity.setFileName(descriptive);
        }
    }

    // ========================================================================
    // Cleanup & utilities
    // ========================================================================

    private void cleanupFFmpeg() {
        // Drop the registration (under the lock) before releasing, so an
        // in-flight cancel() can't call stop() on a reader we then free.
        setActiveReader(null);
        if (mFFmpegMetaDataReader != null) {
            mFFmpegMetaDataReader.stop();
            mFFmpegMetaDataReader.release();
            mFFmpegMetaDataReader = null;
        }
        // Cancelled probe (tab closed mid-probe): release() above closed the
        // probe's FFmpegOkhttp responses, but on HTTP/2 that only RSTs the
        // *streams* — the pooled *connection* survives, and a live-stream CDN
        // that keeps pushing segments for the dead stream spins OkHttp's
        // DATA→RST_STREAM discard loop until the pool's 5-minute idle
        // eviction. Evict the now-idle connection so the socket closes at
        // once. Cancel-only: a normal probe completion keeps the pool warm
        // for the download that usually follows.
        if (isCancelled()) {
            NetworkModule.evictIdleConnections();
        }
    }

    /**
     * Interrupt a probe in flight. Called by the executor when this task's tab
     * is closed (see {@code PriorityTaskThreadPoolExecutor.cancelTab}). Safe to
     * call from any thread and at any time — if no probe is running it just sets
     * the no-emit flag; if one is, {@code stop()} flips the native interrupt flag
     * so {@code find_stream_info} returns promptly instead of spinning a dead
     * live HLS/DASH reload loop. Idempotent ({@code stop()} just re-sets a flag).
     */
    public void cancel() {
        synchronized (mReaderLock) {
            mCancelled = true;
            if (mActiveReader != null) {
                mActiveReader.stop();
            }
        }
    }

    private boolean isCancelled() {
        synchronized (mReaderLock) {
            return mCancelled;
        }
    }

    /**
     * Register (or, with null, unregister) the reader about to enter / leaving a
     * blocking probe, so {@link #cancel()} can interrupt it. If cancellation
     * already arrived, stop the just-registered reader immediately so a probe
     * that started racing the close still unwinds. The lock pairs with
     * {@link #cancel()}: a concurrent cancel finishes its {@code stop()} before
     * an unregister (null) can return, so the caller's subsequent
     * {@code release()} never races that {@code stop()}.
     */
    @Override
    public void setActiveReader(MetadataReader reader) {
        synchronized (mReaderLock) {
            mActiveReader = reader;
            if (reader != null && mCancelled) {
                reader.stop();
            }
        }
    }

    private Map<String, String> safeHeaders(Map<String, String> headers) {
        if (headers == null) return new HashMap<>();
        // For TIMEDTEXT and SUBTITLE the YouTube/parser extension sets the
        // exact header set deliberately (mirroring SabrDownloader's
        // proven-working MWEB envelope). Stripping Accept / Accept-Encoding
        // / Accept-Language here breaks the response: YouTube's timedtext
        // endpoint returns HTTP 200 with an empty body when those signals
        // are missing or default. Pass them through verbatim — only the
        // hop-by-hop / context-bound headers (Host, Connection, Range) are
        // always unsafe to forward.
        Set<String> blocked = (mUrlType == UrlType.TIMEDTEXT || mUrlType == UrlType.SUBTITLE)
                ? ALWAYS_BLOCKED_HEADERS
                : BLOCKED_HEADERS;
        return headers.entrySet().stream()
                // Any case: a header the page's script set keeps its spelling.
                .filter(e -> blocked.stream().noneMatch(name -> name.equalsIgnoreCase(e.getKey())))
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        e -> e.getValue().replace("\n", "")
                ));
    }
}