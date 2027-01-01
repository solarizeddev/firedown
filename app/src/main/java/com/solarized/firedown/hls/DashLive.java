package com.solarized.firedown.hls;

import android.util.Log;

import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.CookieJar;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

/**
 * A live DASH manifest as the playlists a live recording reloads
 * ({@link HlsDownloader#recordLive}): lane 0 the video, lane 1 the audio.
 *
 * <p>One manifest load feeds both lanes: it is fetched again once its
 * minimumUpdatePeriod has passed (at most every {@link #MAX_REFRESH_MS}; at a
 * lane's segment length when it is 0), from its Location, else from the URL
 * that answered. Between loads the lanes are rebuilt from the clock, which is
 * what adds a {@code @duration} template's new segments. A load identical to
 * the last is not parsed again.
 *
 * <p>The clock is the server's: the manifest's UTCTiming (direct, an ISO or
 * xs:dateTime body, or a HEAD's Date; asked with no cookies and none of the
 * capture's headers), else the manifest answer's Date plus its Age, else the
 * phone's. Measured once, then run on {@link System#nanoTime}: a phone clock
 * hours off, or moved during the recording, changes nothing.
 *
 * <p>The recording ends when the manifest turns static (the rest is read
 * from it), when it answers 404/410 twice, or when no new segment comes for
 * a while, as an HLS recording does. Periods keep their number for good
 * ({@link DashLoader.Live}); segments are named by Period and start, so a
 * server that signs its URLs anew on every load is read once each.
 */
public final class DashLive implements HlsDownloader.LivePlaylists {

    private static final String TAG = "JavaHls";

    /** The longest wait between two manifest loads, whatever it states. */
    static final long MAX_REFRESH_MS = 30_000;
    static final long MIN_REFRESH_MS = 500;
    /** Two lanes asking within this are one reload: one manifest load. */
    static final long SAME_RELOAD_MS = 250;
    /** A clock request's longest wait. */
    static final long CLOCK_TIMEOUT_MS = 5_000;
    /** The clock is measured again when a manifest's Date + Age says it is this far off. */
    static final long RESYNC_DRIFT_MS = 2_000;
    /** Loads older than the one held, in a row, before they are believed (a stream that started over). */
    static final int MAX_OLDER_LOADS = 3;
    /** How long manifest loads may fail before the recording gives up (the held copy is read meanwhile). */
    static long manifestOutageMs = 180_000;

    private final HlsDownloader downloader;
    private final DashLoader loader;
    @Nullable private final String resolution;
    @Nullable private final String language;
    private final DashLoader.Live live = new DashLoader.Live();

    private DashManifest manifest;
    private byte[] bytes;
    private String reloadUrl;
    private long fetchedNanos;
    private DashResolver.Choice choice;
    private final HlsMediaPlaylist[] built = new HlsMediaPlaylist[2];
    private long builtNanos = Long.MIN_VALUE;

    private long baseServerMs;
    private long baseNanos;
    /** Where the clock came from, for the log. */
    String clockSource = "phone";
    private boolean clockSynced;
    private final HlsDownloader.Document firstDoc;
    /** Loads in a row older than the manifest held. */
    private int olderLoads;
    /** nanoTime of the first manifest load that failed in a row, or 0. */
    private long failingSinceNs;

    public DashLive(HlsDownloader downloader, HlsDownloader.Document first, DashManifest manifest,
                    @Nullable String resolution, @Nullable String language) {
        this.downloader = downloader;
        this.loader = new DashLoader(downloader);
        this.resolution = resolution;
        this.language = language;
        this.manifest = manifest;
        this.bytes = first.bytes;
        this.fetchedNanos = first.atNanos != 0 ? first.atNanos : System.nanoTime();
        this.reloadUrl = manifest.location != null ? manifest.location : first.url.toString();
        this.firstDoc = first;
    }

    /** The renditions chosen, for the log and the strategy (audio only, a pair). */
    public DashResolver.Choice choice() throws HlsUnsupportedException {
        if (choice == null) {
            choice = DashResolver.resolve(manifest, resolution, language, true);
        }
        return choice;
    }

    /** The first copies of both lanes: {video, audio}, either null when the stream has no such track. */
    public HlsMediaPlaylist[] start() throws IOException, HlsUnsupportedException {
        // DRM is refused before anything else is asked for (a UTCTiming host included).
        DashResolver.Choice c = choice();
        if (!clockSynced) {
            syncClock(firstDoc);
            clockSynced = true;
        }
        rebuild();
        if (live.endUs >= 0 && live.nowUs != DashManifest.NOT_LIVE && live.nowUs >= live.endUs) {
            // Started inside the Period that cannot be read: refused, as a download would be.
            DashResolver.resolve(manifest, resolution, language, false);
        }
        return new HlsMediaPlaylist[] {c.video != null ? built[0] : null, c.audio != null ? built[1] : null};
    }

    @Override
    @Nullable
    public synchronized HlsMediaPlaylist playlist(int lane) throws IOException, HlsUnsupportedException {
        if (!clockSynced) {
            syncClock(firstDoc);
            clockSynced = true;
        }
        long now = System.nanoTime();
        if ((now - fetchedNanos) / 1_000_000 >= refreshMs() - SAME_RELOAD_MS) {
            fetch();
        }
        if (builtNanos == Long.MIN_VALUE || (System.nanoTime() - builtNanos) / 1_000_000 >= SAME_RELOAD_MS) {
            rebuild();
        }
        return built[lane];
    }

    /** The server's time now, epoch ms. */
    long nowMs() {
        return baseServerMs + (System.nanoTime() - baseNanos) / 1_000_000;
    }

    @Override
    public long changeIntervalMs() {
        return refreshMs();
    }

    /** How often the manifest is loaded again. */
    long refreshMs() {
        long mup = manifest.minimumUpdatePeriodUs;
        if (mup > 0) {
            return Math.max(MIN_REFRESH_MS, Math.min(MAX_REFRESH_MS, mup / 1000));
        }
        long nominal = Math.max(live.nominalUs[0], live.nominalUs[1]);
        if (mup == 0 && nominal > 0) {
            // Updated by in-band events, which this does not read: a segment's length.
            return Math.max(MIN_REFRESH_MS, Math.min(MAX_REFRESH_MS, nominal / 1000));
        }
        return MAX_REFRESH_MS;
    }

    private void fetch() throws IOException, HlsUnsupportedException {
        HlsDownloader.Document doc;
        try {
            // A short wait: while the manifest cannot be had, the held copy is
            // read by the clock (a template's segments keep coming).
            doc = downloader.fetchDocument(reloadUrl, Math.max(1_000, refreshMs()));
        } catch (HlsDownloader.HttpStatusException e) {
            if (e.code == 404 || e.code == 410) {
                throw e;
            }
            failedLoad(e);
            return;
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException e) {
            if (downloader.isStopped()) {
                throw new InterruptedIOException("stopped");
            }
            failedLoad(e);
            return;
        }
        failingSinceNs = 0;
        fetchedNanos = doc.atNanos != 0 ? doc.atNanos : System.nanoTime();
        resyncIfDrifted(doc);
        if (Arrays.equals(doc.bytes, bytes)) {
            return;
        }
        DashManifest m;
        try {
            m = DashManifest.parse(doc.bytes, doc.url, downloader.remotePeriodLoader(doc.url))
                    .withPageKeys(downloader.pageKids());
        } catch (IOException e) {
            // An HTML or empty 200 from an edge, or an xlink Period's server
            // not answering: the last manifest, read by the clock (the link is
            // asked again at the next reload).
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "DASH live: reload is not a manifest: " + e.getMessage());
            }
            return;
        }
        if (m.availabilityStartMs == DashManifest.NOT_LIVE) {
            // A static copy that left its availabilityStartTime out: the same stream.
            m.availabilityStartMs = manifest.availabilityStartMs;
        }
        if (olderThanHeld(m) && ++olderLoads < MAX_OLDER_LOADS) {
            // Another CDN edge's older copy: the one held is newer.
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "DASH live: an older manifest kept out (" + m.publishTime + ")");
            }
            return;
        }
        olderLoads = 0;
        DashManifest held = manifest;
        byte[] heldBytes = bytes;
        DashResolver.Choice heldChoice = choice;
        HlsMediaPlaylist[] heldBuilt = {built[0], built[1]};
        bytes = doc.bytes;
        manifest = m;
        choice = null;
        try {
            rebuild();
        } catch (IOException | HlsUnsupportedException e) {
            manifest = held;
            bytes = heldBytes;
            choice = heldChoice;
            built[0] = heldBuilt[0];
            built[1] = heldBuilt[1];
            throw e;
        }
        reloadUrl = m.location != null ? m.location : doc.url.toString();
    }

    /** A load that failed: the held manifest is read on, for {@link #manifestOutageMs}. */
    private void failedLoad(IOException e) throws IOException {
        long now = System.nanoTime();
        if (failingSinceNs == 0) {
            failingSinceNs = now;
        }
        // Tried again at the next reload, not at once.
        fetchedNanos = now;
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "DASH live: manifest load failed, the held copy read: " + e.getMessage());
        }
        if ((now - failingSinceNs) / 1_000_000 >= manifestOutageMs) {
            throw e;
        }
    }

    /**
     * A manifest older than the one held: an earlier publishTime, or (a
     * dynamic one) its newest segment earlier than the held one's newest.
     */
    private boolean olderThanHeld(DashManifest m) {
        long was = DashManifest.parseDateTimeMs(manifest.publishTime);
        long now = DashManifest.parseDateTimeMs(m.publishTime);
        if (was != DashManifest.NOT_LIVE && now != DashManifest.NOT_LIVE && now < was) {
            return true;
        }
        if (!m.dynamic) {
            return false;
        }
        try {
            DashResolver.Choice c = DashResolver.resolve(m, resolution, language, true);
            DashLoader.Live probe = live.copy();
            for (int lane = 0; lane < 2; lane++) {
                List<DashManifest.Representation> reps = lane == 0 ? c.video : c.audio;
                HlsMediaPlaylist held = built[lane];
                if (reps == null || held == null || held.segments.isEmpty()) {
                    continue;
                }
                HlsMediaPlaylist next = loader.livePlaylist(m, reps, probe, lane);
                if (!next.segments.isEmpty() && newest(next) < newest(held)) {
                    return true;
                }
            }
        } catch (IOException | HlsUnsupportedException e) {
            return false;
        }
        return false;
    }

    private static long newest(HlsMediaPlaylist p) {
        return p.segments.get(p.segments.size() - 1).mediaSequence;
    }

    /** A clock from the manifests' Date, measured again when a load says it drifted (sleep stops nanoTime). */
    private void resyncIfDrifted(HlsDownloader.Document doc) {
        if (!"Date".equals(clockSource) && !"phone".equals(clockSource)) {
            return;
        }
        if (doc.serverMs <= 0 || doc.atNanos == 0) {
            return;
        }
        long predicted = baseServerMs + (doc.atNanos - baseNanos) / 1_000_000;
        if (Math.abs(doc.serverMs - predicted) > RESYNC_DRIFT_MS) {
            baseServerMs = doc.serverMs;
            baseNanos = doc.atNanos;
            clockSource = "Date";
        }
    }

    private void rebuild() throws IOException, HlsUnsupportedException {
        DashManifest m = manifest;
        DashResolver.Choice c = choice();
        live.nowUs = m.availabilityStartMs != DashManifest.NOT_LIVE
                ? (nowMs() - m.availabilityStartMs) * 1000 : DashManifest.NOT_LIVE;
        live.timeShiftUs = m.timeShiftBufferDepthUs;
        live.endUs = c.endPeriod >= 0 ? m.periods.get(c.endPeriod).startUs : -1;
        live.numberPeriods(m);
        built[0] = loader.livePlaylist(m, c.video, live, 0);
        built[1] = loader.livePlaylist(m, c.audio, live, 1);
        builtNanos = System.nanoTime();
    }

    // ------------------------------------------------------------------ clock

    private void syncClock(HlsDownloader.Document first) {
        for (String[] timing : manifest.utcTimings) {
            if (downloader.isStopped()) {
                break;
            }
            try {
                if (clockFrom(timing[0], timing[1], first)) {
                    clockSource = timing[0];
                    return;
                }
            } catch (IOException | RuntimeException e) {
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "DASH live: clock " + timing[0] + ": " + e.getMessage());
                }
            }
        }
        if (first.serverMs > 0) {
            baseServerMs = first.serverMs;
            baseNanos = first.atNanos != 0 ? first.atNanos : System.nanoTime();
            clockSource = "Date";
            return;
        }
        baseServerMs = System.currentTimeMillis();
        baseNanos = System.nanoTime();
    }

    /** One UTCTiming element; true when it set the clock. */
    private boolean clockFrom(String scheme, String value, HlsDownloader.Document first) throws IOException {
        String s = scheme.toLowerCase(Locale.ROOT);
        if (s.startsWith("urn:mpeg:dash:utc:direct:")) {
            long ms = DashManifest.parseDateTimeMs(value);
            if (ms == DashManifest.NOT_LIVE) {
                return false;
            }
            baseServerMs = ms;
            baseNanos = first.atNanos != 0 ? first.atNanos : System.nanoTime();
            return true;
        }
        boolean head = s.startsWith("urn:mpeg:dash:utc:http-head:");
        boolean body = s.startsWith("urn:mpeg:dash:utc:http-iso:") || s.startsWith("urn:mpeg:dash:utc:http-xsdate:");
        if (!head && !body) {
            return false;
        }
        String url = value.trim().split("\\s+")[0];
        if (url.isEmpty()) {
            url = first.url.toString();
        }
        OkHttpClient plain = downloader.client().newBuilder()
                .cookieJar(CookieJar.NO_COOKIES)
                .callTimeout(CLOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build();
        Request.Builder rb = new Request.Builder().url(url).tag(EngineRequest.class, EngineRequest.INSTANCE);
        if (head) {
            rb.head();
        }
        try (Response r = plain.newCall(rb.build()).execute()) {
            long at = HlsDownloader.answeredAtNanos(r, System.nanoTime());
            if (!r.isSuccessful()) {
                return false;
            }
            long ms;
            if (head) {
                ms = HlsDownloader.serverTimeMs(r.header("Date"), null);
            } else {
                ResponseBody b = r.body();
                String text = b != null ? new String(readUpTo(b, 256), StandardCharsets.UTF_8).trim() : "";
                ms = DashManifest.parseDateTimeMs(text);
            }
            if (ms <= 0 || ms == DashManifest.NOT_LIVE) {
                return false;
            }
            baseServerMs = ms;
            baseNanos = at;
            return true;
        }
    }

    private static byte[] readUpTo(ResponseBody body, int max) throws IOException {
        BufferedSource src = body.source();
        src.request(max);
        long n = Math.min(max, src.getBuffer().size());
        return src.getBuffer().readByteArray(n);
    }

    /** What the log says about the recording's start. */
    public String describe() {
        List<DashManifest.Period> p = manifest.periods;
        return "clock=" + clockSource + " periods=" + p.size() + " refreshMs=" + refreshMs()
                + " reload=" + reloadUrl;
    }
}
