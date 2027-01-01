package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.util.UnstableApi;

import com.solarized.firedown.okhttp.SafeHeaders;
import com.solarized.firedown.sync.StallGuard;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.ToLongFunction;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.MediaType;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;

/**
 * Downloads a finished (VOD) HLS media playlist into one MP4 with no FFmpeg,
 * or records a live one ({@link #record}):
 * the playlist and every segment come over the app's OkHttp client with the
 * capture's headers, AES-128 segments are decrypted with javax.crypto, and
 * {@link HlsRemuxer} writes the MP4 through Media3's extractors and muxer.
 *
 * <p>What it refuses, before writing anything, with
 * {@link HlsUnsupportedException}: a master playlist, a live playlist (unless
 * {@link #setRecordLive}), a key
 * method other than NONE or AES-128, a codec the MP4 writer does not take, a
 * segment that is neither MPEG-TS nor fragmented MP4. The caller then hands
 * the stream to FFmpeg. Once the first sample is written the download is
 * committed: a later failure is an {@link IOException}.
 *
 * <p>The AES key of each URI is fetched once and kept for the download (a
 * single-use key, as niconico serves, works because it is never asked for
 * twice). A segment is retried on a network error, a 5xx or a 429, for as
 * long as {@link Patience} says; another 4xx ends the download.
 *
 * <p>Not thread-safe except {@link #stop()}, which any thread may call.
 */
@OptIn(markerClass = UnstableApi.class)
public final class HlsDownloader {

    /** Progress: media time downloaded against the playlist's duration. */
    public interface Listener {
        void onProgress(long doneUs, long totalUs, long bytes);

        /** Every segment is in; the index is being written (seconds on a long VOD). */
        default void onFinishing() {
        }

        /** A file of unknown length turned out to be a live stream ({@link #downloadFile}). */
        default void onLive() {
        }
    }

    /** How the download ended. */
    public static final class Result {
        public final boolean stopped;
        public final long durationUs;
        public final long samples;
        /** Sequences whose audio or video was left out (another codec or sample rate). */
        public final int droppedSequences;
        /** A pair's segments whose clock jumped undeclared (see {@link HlsRemuxer#pairJumps}). */
        public final int pairJumps;

        /** Bytes fetched, how long the writer waited for them, and how long it all took. */
        public final long bytes;
        public final long waitMs;
        public final long tookMs;

        /** A live recording: why it ended ("endlist", "quiet", the error), else null. */
        @Nullable public String liveEnd;
        /** A live recording ended by an error after media was written. */
        @Nullable public IOException liveError;
        /** Live segments skipped (gone from the server, or failing) and missed between reloads. */
        public long liveSkipped;
        public long liveMissed;
        public int liveRestarts;
        /** The sequences a live recording was read as (splices, missed segments, restarts): 1 when none. */
        public int liveSequences;
        /** A pair paired by time, and why (its playlists do not splice alike); null otherwise. */
        @Nullable public String pairByTime;
        /** Times a server said to slow down (429, 503). */
        public int slowed;
        /** The media the last segment read as a stream brought ({@link Pace}). */
        long streamedUs;
        /** Subtitle cues muxed in ({@link #setSubtitle}); -1 when they could not be. */
        public int subtitleCues;
        /** Why the subtitles were left out, or null. */
        @Nullable public String subtitleError;
        /** DASH: audio frames dropped for lying outside their Period. */
        public long periodTrimmedSamples;
        /** Video frames dropped before a sequence's first keyframe. */
        public long leadingFramesDropped;
        /** A live pair: audio frames dropped from before its first picture. */
        public long leadSoundTrimmed;
        /** The file time of each track's first sample, µs (-1: none). */
        public long videoStartUs = -1;
        public long audioStartUs = -1;

        Result(boolean stopped, long durationUs, long samples, int droppedSequences, int pairJumps,
               long bytes, long waitMs, long tookMs) {
            this.bytes = bytes;
            this.waitMs = waitMs;
            this.tookMs = tookMs;
            this.pairJumps = pairJumps;
            this.stopped = stopped;
            this.durationUs = durationUs;
            this.samples = samples;
            this.droppedSequences = droppedSequences;
        }
    }

    static final int MAX_ATTEMPTS = Patience.MAX_ATTEMPTS;
    /** Segments one download fetches at the same time. Mutable for the harness. */
    static int fetches = HostGate.MOST;
    /** Segments planned ahead of the writer, fetched or waiting for a fetch. */
    static final int AHEAD = 8;
    /** What all downloads together may hold ahead of their writers. */
    static long aheadBudget = Math.max(16L << 20, Runtime.getRuntime().maxMemory() / 4);
    private static final AtomicLong AHEAD_BYTES = new AtomicLong();
    /** A pair's playlists may end this far apart (or 2 % of the video's length). */
    static final long MAX_PAIR_APART_US = 10_000_000;
    /**
     * A segment is held in memory whole (and copied once or twice on the way):
     * past this it is not an HLS segment this path should hold. Before the
     * first sample is written such a stream goes to FFmpeg, which streams.
     * Mutable for the harness.
     */
    static long maxSegmentBytes = defaultMaxSegmentBytes();

    /** A tenth of the heap (a segment is held about three times over), 16 to 64 MB. */
    static long defaultMaxSegmentBytes() {
        long tenth = Runtime.getRuntime().maxMemory() / 10;
        return Math.max(16L << 20, Math.min(64L << 20, tenth));
    }
    static final long MAX_PLAYLIST_BYTES = 16L * 1024 * 1024;
    /** A live recording starts this many segments from the end, as FFmpeg's live_start_index -3. */
    static final int LIVE_EDGE_SEGMENTS = 3;
    /**
     * A live recording ends when no new segment has come for this long (or
     * three target durations, when longer): the broadcast stopped without
     * saying so. Mutable for the harness.
     */
    static long liveEndMs = 90_000;
    /** The reload interval of a playlist that states no target duration. */
    static final long DEFAULT_TARGET_MS = 6_000;
    /** Reloads in a row older than what was recorded before it counts as the stream starting over. */
    static final int MAX_BEHIND = 2;
    /** Segment keys remembered against stale reloads. */
    static final int MAX_SEEN = 4096;
    /** AES keys remembered per playlist. */
    static final int MAX_KEYS = 32;
    /** No discontinuity number to compare with. */
    static final int NO_DSN = Integer.MIN_VALUE;
    /** Planned segments a live source keeps before it drops them. */
    static final int DROP_CONSUMED = 256;
    /** The longest a live segment is waited for: past it the server has dropped it. Mutable for the harness. */
    static long liveSegmentOutageMs = 30_000;
    /**
     * How long a live DASH segment that answers 404/410 is asked for again:
     * its time comes from the manifest and the clock, and a server can be a
     * little late to have it. At most 4 of its lane's target durations.
     */
    static long liveNotYetMs = 20_000;
    /** Live segments the server refuses in a row (403, 404, 410) before the session counts as over. */
    static final int MAX_GONE_IN_A_ROW = 3;
    /** Live segments that fail in a row, for any reason, before the recording ends. */
    static final int MAX_FAILED_IN_A_ROW = 10;
    /** A body must bring 16 KB within this much waiting ({@link StallGuard}). Mutable for the harness. */
    static long stallMs = 120_000;
    /** The same while recording live, where a segment is soon gone. */
    static long liveStallMs = 30_000;
    /** A live recording ends while this much space is left. Mutable for the harness. */
    static long spaceFloorBytes = 500L << 20;
    static ToLongFunction<File> freeSpace = File::getUsableSpace;
    /** How long a file of unknown length is timed before it is called live ({@link Pace}). */
    static long paceWindowMs = 60_000;
    /** The longest a Retry-After is waited out. */
    static final long MAX_PAUSE_MS = 30_000;
    /** Backoff before retry n (1-based), ms. Mutable for the harness. */
    static long backoffBaseMs = 1000;
    /** The shortest wait after a 425: what was asked for is not there yet. */
    private static final long TOO_EARLY_MS = 250;

    private final OkHttpClient client;
    private final Map<String, String> headers;
    private final RangeRules ranges = new RangeRules();
    /** A sample has been written: an outage is waited out ({@link Patience}). */
    private volatile boolean committed;
    /** The file being read turned out to be a live stream ({@link Pace}). */
    private boolean fileLive;
    /** The room left for a recording, null when none is being made. */
    @Nullable private Space space;
    /** Times a server said to slow down (429, 503). */
    private final AtomicInteger slowed = new AtomicInteger();

    @Nullable private File scratchDir;
    /** Whether {@link #load} takes a live playlist (for {@link #record}). */
    private boolean recordLive;
    /** The last playlist text {@link #load} read, and the URL that answered it. */
    @Nullable private String lastText;
    @Nullable private HttpUrl lastUrl;
    @Nullable private Map<String, String> tags;
    @Nullable private String subtitleUrl;
    @Nullable private String subtitleLanguage;
    private boolean indexWritten;

    private volatile boolean stopped;
    /** The variables of the master that named the playlists, for their IMPORT. */
    private volatile Map<String, String> importedVariables = Collections.emptyMap();
    /** The segment being read as a stream, for {@link #stop()}. */
    @Nullable private volatile HttpReader streaming;
    /** What is being fetched now, for {@link #stop} to cancel. */
    private final Set<Job> running = ConcurrentHashMap.newKeySet();

    public HlsDownloader(OkHttpClient client, Map<String, String> headers) {
        // A body that drips is as dead as one that stops: OkHttp's read
        // timeout is per read.
        this.client = client.newBuilder()
                .addInterceptor(StallGuard.interceptor(() -> recordLive ? liveStallMs : stallMs))
                .build();
        this.headers = headers;
    }

    /** Where the MP4 writer spills its sample index (an app cache dir); default the output's dir. */
    public void setScratchDir(@Nullable File dir) {
        scratchDir = dir;
    }

    /**
     * A WebVTT subtitle rendition to mux in as a text track (a VOD; a live
     * recording leaves it out), its language a BCP 47 tag or null. Best
     * effort: anything that goes wrong with it leaves the subtitles out, never
     * the video.
     */
    public void setSubtitle(@Nullable String playlistUrl, @Nullable String language) {
        this.subtitleUrl = playlistUrl;
        this.subtitleLanguage = language;
    }

    /** The file's title and author (MediaTags), written into the moov; null for none. */
    public void setTags(@Nullable Map<String, String> tags) {
        this.tags = tags;
    }

    @Nullable private byte[] cover;

    /** An audio file's cover art (a JPEG or PNG), written with the tags; null for none. */
    public void setCover(@Nullable byte[] cover) {
        this.cover = cover;
    }

    /** Lets {@link #load} take a live playlist, which {@link #record} then records. */
    public void setRecordLive(boolean recordLive) {
        this.recordLive = recordLive;
    }

    /** The text of the playlist {@link #load} last read (a live stream's preroll check). */
    @Nullable
    public String lastPlaylistText() {
        return lastText;
    }

    /** The URL that answered the playlist {@link #load} last read (after redirects). */
    @Nullable
    public HttpUrl lastPlaylistUrl() {
        return lastUrl;
    }

    /** A document and the URL that answered it (after redirects). */
    public static final class Document {
        public final byte[] bytes;
        public final HttpUrl url;
        /** The server's time when it answered (Date + Age), epoch ms, or -1. */
        public final long serverMs;
        /** {@link System#nanoTime} halfway between the request and its answer. */
        public final long atNanos;

        Document(byte[] bytes, HttpUrl url, long serverMs, long atNanos) {
            this.bytes = bytes;
            this.url = url;
            this.serverMs = serverMs;
            this.atNanos = atNanos;
        }
    }

    /**
     * Where a live recording's playlists come from when it is not an HLS
     * playlist reloaded from its URL: a live DASH manifest ({@link DashLive}),
     * one call per lane per reload.
     */
    public interface LivePlaylists {
        /**
         * The lane's playlist now, or null when there is none to read this
         * time (the next reload tries again). A 404/410 for the manifest is an
         * {@link HttpStatusException}.
         */
        @Nullable
        HlsMediaPlaylist playlist(int lane) throws IOException, HlsUnsupportedException;

        /** How often the source itself changes (a manifest's refresh), ms; 0 when it does not say. */
        default long changeIntervalMs() {
            return 0;
        }
    }

    /** The client this downloader uses, for requests of the stream's own (a DASH clock). */
    OkHttpClient client() {
        return client;
    }

    /** A DASH manifest, whole (at most 16 MB), with the capture's headers and the usual retries. */
    public Document fetchDocument(String url) throws IOException {
        HttpUrl u = HttpUrl.parse(url);
        if (u == null) {
            throw new IOException("not an http(s) URL");
        }
        Fetched f = fetch(new Job(null), u, -1, -1, MAX_PLAYLIST_BYTES);
        return new Document(f.bytes, f.url, f.serverMs, f.atNanos);
    }

    /** Bytes {@code offset} to {@code offset + length - 1} of {@code url} (a DASH index). */
    public byte[] fetchRange(String url, long offset, long length) throws IOException {
        HttpUrl u = HttpUrl.parse(url);
        if (u == null) {
            throw new IOException("not an http(s) URL");
        }
        return fetch(new Job(null), u, offset, length, Math.max(length, 0)).bytes;
    }

    /** Fetches a playlist's text, with the capture's headers and the usual retries. */
    public String fetchText(String playlistUrl) throws IOException {
        HttpUrl url = HttpUrl.parse(playlistUrl);
        if (url == null) {
            throw new IOException("not an http(s) URL");
        }
        return new String(fetch(new Job(null), url, -1, -1, MAX_PLAYLIST_BYTES).bytes,
                StandardCharsets.UTF_8);
    }

    /** The master's EXT-X-DEFINE variables, for the media playlists' IMPORT (set before {@link #load}). */
    public void setImportedVariables(Map<String, String> variables) {
        importedVariables = variables != null ? variables : Collections.emptyMap();
    }

    /** Whether the last download closed its file with the index written (it plays). */
    public boolean indexWritten() {
        return indexWritten;
    }

    /** Stops the download: the current request is cancelled, and what was written is kept. */
    public void stop() {
        stopped = true;
        for (Job j : running) {
            j.cancelCall();
        }
        HttpReader r = streaming;
        if (r != null) {
            r.stop();
        }
    }

    /**
     * Fetches and checks the playlist. Throws {@link HlsUnsupportedException}
     * for a shape this path does not take.
     */
    public HlsMediaPlaylist load(String playlistUrl) throws IOException, HlsUnsupportedException {
        HttpUrl url = HttpUrl.parse(playlistUrl);
        if (url == null) {
            throw HlsUnsupportedException.notHls("not an http(s) URL");
        }
        Fetched f;
        try {
            f = fetch(new Job(null), url, -1, -1, MAX_PLAYLIST_BYTES, true);
        } catch (HeadOnly h) {
            // A media file (or a DASH manifest): nothing past its head was read.
            throw new NotPlaylistException(h);
        } catch (TooLargeException e) {
            // A media file, not a playlist.
            throw HlsUnsupportedException.notHls("not a playlist: " + e.getMessage());
        }
        String text = new String(f.bytes, StandardCharsets.UTF_8);
        lastText = text;
        lastUrl = f.url;
        HlsMediaPlaylist playlist;
        try {
            playlist = HlsMediaPlaylist.parse(text, f.url, importedVariables);
        } catch (IllegalArgumentException e) {
            throw HlsUnsupportedException.notHls("not an HLS playlist: " + e.getMessage());
        }
        if (!playlist.master && !playlist.isFinished() && !recordLive) {
            throw new HlsUnsupportedException("live playlist");
        }
        checkShape(playlist);
        if (playlist.segments.isEmpty() && playlist.isFinished()) {
            // A live one with none yet is recorded as its segments come.
            throw new IOException("the playlist lists no segment");
        }
        return playlist;
    }

    /** What this path does not take, in a playlist first loaded or reloaded. */
    static void checkShape(HlsMediaPlaylist playlist) throws HlsUnsupportedException {
        if (playlist.master) {
            throw new MasterPlaylistException();
        }
        String method = playlist.unsupportedKeyMethod();
        if (method != null) {
            if (method.startsWith("KEYFORMAT:")) {
                throw HlsUnsupportedException.drm("key system " + method.substring(10));
            }
            throw new HlsUnsupportedException("key method " + method);
        }
    }

    /**
     * Downloads {@code playlist} into {@code output} (created or replaced).
     * On {@link HlsUnsupportedException} the output is deleted.
     */
    public Result download(HlsMediaPlaylist playlist, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        return run(new Source[] {new Source(playlist)}, output, listener);
    }

    /**
     * Remuxes one media file (MPEG-TS or fragmented MP4, not a playlist) into
     * {@code output}, as a one-segment playlist read as a stream: everything
     * the remuxer does for a segment applies. {@code expectedDurationUs} is
     * the capture's length (0 when unknown): it sizes the index's reserve.
     */
    public Result downloadFile(String url, long expectedDurationUs, boolean openEnded, File output,
                               @Nullable Listener listener) throws IOException, HlsUnsupportedException {
        Source s = new Source(HlsMediaPlaylist.singleFile(url, expectedDurationUs));
        s.wholeFile = true;
        s.openEnded = openEnded;
        return run(new Source[] {s}, output, listener);
    }

    /**
     * Records a live media playlist into {@code output}: from its last
     * {@link #LIVE_EDGE_SEGMENTS} segments on, reloading it every target
     * duration, until it ends (ENDLIST), {@link #stop()}, or no new segment
     * for {@link #liveEndMs}. A recording is what was recorded: once a sample
     * is written, a failure closes the file and ends the recording
     * ({@link Result#liveError}) instead of failing it. {@code playlist} is
     * {@link #load}ed from {@code playlistUrl} with {@link #setRecordLive}.
     */
    public Result record(String playlistUrl, HlsMediaPlaylist playlist, File output,
                         @Nullable Listener listener) throws IOException, HlsUnsupportedException {
        HttpUrl url = HttpUrl.parse(playlistUrl);
        if (url == null) {
            throw new HlsUnsupportedException("not an http(s) URL");
        }
        if (playlist.isFinished()) {
            return download(playlist, output, listener);
        }
        return run(new Source[] {new Source(playlist, url)}, output, listener);
    }

    /**
     * Records a live video playlist and its live audio playlist into one MP4,
     * from aligned points near their edges ({@link #pairEdges}). Both are
     * {@link #load}ed with {@link #setRecordLive}. Ends as {@link #record}
     * does; when one lane ends first, the other is written up to where it
     * ended. Lanes that drift apart end the recording (or, before the first
     * sample, go to FFmpeg).
     */
    public Result recordPair(String videoUrl, HlsMediaPlaylist video, String audioUrl,
                             HlsMediaPlaylist audio, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        HttpUrl vu = HttpUrl.parse(videoUrl);
        HttpUrl au = HttpUrl.parse(audioUrl);
        if (vu == null || au == null) {
            throw new HlsUnsupportedException("not an http(s) URL");
        }
        if (video.isFinished() && audio.isFinished()) {
            return downloadPair(video, audio, output, listener);
        }
        if (video.isFinished() || audio.isFinished()) {
            throw new HlsUnsupportedException("one playlist live, the other finished");
        }
        long[] edges = pairEdges(video, audio);
        return run(new Source[] {new Source(video, vu, (int) edges[0], true, 0),
                new Source(audio, au, (int) edges[1], true, edges[2])}, output, listener);
    }

    /**
     * Records a live stream whose playlists come from {@code playlists} (a
     * live DASH manifest, {@link DashLive}): lane 0 the video, lane 1 the
     * audio, either null when the stream has no such track. Ends as
     * {@link #record} and {@link #recordPair} do; a finished first copy (the
     * manifest already static) is downloaded whole.
     */
    public Result recordLive(LivePlaylists playlists, @Nullable HlsMediaPlaylist video,
                             @Nullable HlsMediaPlaylist audio, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        if (video != null && audio != null) {
            if (video.isFinished() && audio.isFinished()) {
                return downloadPair(video, audio, output, listener);
            }
            long[] edges = pairEdges(video, audio);
            return run(new Source[] {new Source(video, null, playlists, 0, (int) edges[0], true, 0),
                    new Source(audio, null, playlists, 1, (int) edges[1], true, edges[2])}, output, listener);
        }
        HlsMediaPlaylist one = video != null ? video : audio;
        if (one == null) {
            throw new HlsUnsupportedException("a live manifest with neither video nor audio");
        }
        if (one.isFinished()) {
            return download(one, output, listener);
        }
        return run(new Source[] {new Source(one, null, playlists, video != null ? 0 : 1,
                Source.edge(one), false, 0)}, output, listener);
    }

    /**
     * Where a live pair starts: the video at its last
     * {@link #LIVE_EDGE_SEGMENTS} segments, the audio at the segment that
     * holds the same moment. By EXT-X-PROGRAM-DATE-TIME when both carry it,
     * else the same media time from the end. Never by media sequence: two
     * renditions need not number alike. Within a segment is enough; the
     * remuxer places samples by their timestamps.
     */
    static long[] pairEdges(HlsMediaPlaylist video, HlsMediaPlaylist audio) {
        List<HlsMediaPlaylist.Segment> v = video.segments;
        List<HlsMediaPlaylist.Segment> a = audio.segments;
        int vs = Math.max(0, v.size() - LIVE_EDGE_SEGMENTS);
        if (a.isEmpty() || v.isEmpty()) {
            return new long[] {vs, 0, 0};
        }
        long date = v.get(vs).dateMs;
        if (date != HlsMediaPlaylist.NO_DATE && a.get(0).dateMs != HlsMediaPlaylist.NO_DATE) {
            int as = 0;
            for (int i = 0; i < a.size(); i++) {
                if (a.get(i).dateMs != HlsMediaPlaylist.NO_DATE && a.get(i).dateMs <= date) {
                    as = i;
                }
            }
            // The audio's start against the video's, on the video's clock.
            long offsetUs = (a.get(as).dateMs - date) * 1000;
            return new long[] {vs, as, offsetUs};
        }
        long fromEnd = 0;
        for (int i = vs; i < v.size(); i++) {
            fromEnd += v.get(i).durationUs;
        }
        long sum = 0;
        int as = a.size() - 1;
        for (int i = a.size() - 1; i >= 0; i--) {
            sum += a.get(i).durationUs;
            as = i;
            if (sum >= fromEnd) {
                break;
            }
        }
        return new long[] {vs, as, fromEnd - sum};
    }

    /**
     * Downloads a video playlist and an audio playlist (a master's
     * EXT-X-MEDIA audio) into one MP4. Both are {@link #load loaded} by the
     * caller. The one that is behind is read next, sequence by sequence, and
     * the sequences are paired by order.
     */
    public Result downloadPair(HlsMediaPlaylist video, HlsMediaPlaylist audio, File output,
                               @Nullable Listener listener) throws IOException, HlsUnsupportedException {
        Source v = new Source(video);
        Source a = new Source(audio);
        try {
            checkPair(video, audio);
        } catch (HlsUnsupportedException e) {
            // They do not splice alike: paired by time instead of sequence by sequence.
            v.byTime = true;
            v.byTimeReason = e.getMessage();
            a.byTime = true;
        }
        return run(new Source[] {v, a}, output, listener);
    }

    /**
     * Whether two playlists splice alike and are equally long: then they are
     * paired sequence by sequence, else by time (see {@link HlsRemuxer#setPairByTime}).
     */
    public static void checkPair(HlsMediaPlaylist video, HlsMediaPlaylist audio)
            throws HlsUnsupportedException {
        Source v = new Source(video);
        Source a = new Source(audio);
        if (v.sequences != a.sequences) {
            throw new HlsUnsupportedException("discontinuities differ: video " + v.sequences
                    + ", audio " + a.sequences + " sequences");
        }
        long apart = Math.abs(video.durationUs - audio.durationUs);
        if (apart > MAX_PAIR_APART_US && apart > video.durationUs / 50) {
            throw new HlsUnsupportedException("durations differ: video " + video.durationUs
                    + ", audio " + audio.durationUs);
        }
    }

    /**
     * One playlist on its way into the file, with what only its own requests
     * share. A live one grows: each reload appends its new segments, placed
     * on the recording's own clock (see {@link #append}).
     */
    private static final class Source {
        final HlsMediaPlaylist playlist;
        /** The segments to download, in order; a live recording appends to it. */
        final List<HlsMediaPlaylist.Segment> segments = new ArrayList<>();
        /** Each segment's sequence by order, 0, 1, 2, whatever number the playlist starts at. */
        final List<Integer> sequence = new ArrayList<>();
        int sequences;
        int next;
        /** The last sequence a segment of was fed. */
        int fed = -1;
        /**
         * Guarded by itself while a key is fetched: a single-use key is asked
         * for once. Bounded: a live stream that rotates keys for hours.
         */
        final Map<String, byte[]> keys = new LinkedHashMap<String, byte[]>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                return size() > MAX_KEYS;
            }
        };
        /** Key URIs whose {@link KeyCache} copy was tried; guarded by {@link #keys}. */
        final Set<String> recordedKeyTried = new HashSet<>();
        final Object initLock = new Object();
        @Nullable String lastInitKey;
        @Nullable byte[] lastInit;
        /** A resource a server answered whole to a ranged request: the next ranges are cut from it. */
        @Nullable String wholeUri;
        @Nullable byte[] wholeBytes;
        /** The stream's TS segments are not whole packets on the server: no refetch for that. */
        volatile boolean oddLengthStream;
        /** One media file, not a playlist ({@link #downloadFile}): its one segment is read as a stream. */
        boolean wholeFile;
        /** {@link #wholeFile} with neither a length nor a duration: perhaps a live stream. */
        boolean openEnded;
        /** The largest segment so far, to reckon with for the next ones. */
        volatile long largest;

        /** A live recording: the URL reloaded (as typed), null for a finished playlist. */
        @Nullable final HttpUrl liveUrl;
        /** A live recording whose playlists come from elsewhere (a DASH manifest), and its lane there. */
        @Nullable final LivePlaylists playlists;
        final int lane;
        /** One lane of a live pair: sequences are numbered by declared discontinuities only. */
        boolean pairLive;
        /** The playlist said it ends (ENDLIST): no more reloads. */
        boolean liveEnded;
        long targetUs;
        /** The last segment appended (URI and byte offset), to find it in the next reload. */
        @Nullable String lastKey;
        long lastMediaSequence = Long.MIN_VALUE;
        /** Segments recently appended, by key: a stale copy of the playlist adds nothing. */
        final Map<String, Boolean> seen = new LinkedHashMap<String, Boolean>(64, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > MAX_SEEN;
            }
        };
        /** Reloads in a row whose newest segment is older than ours. */
        int behind;
        /** The recording's clock: where the next appended segment starts. */
        long liveEndUs;
        /** Segments that slid out of the server's window before a reload listed them. */
        long missed;
        /** Times the stream started over (a new media sequence, new segments). */
        int restarts;

        Source(HlsMediaPlaylist playlist) {
            this.playlist = playlist;
            this.liveUrl = null;
            this.playlists = null;
            this.lane = 0;
            this.pairLive = false;
            this.liveEnded = true;
            int order = -1;
            int last = 0;
            for (int i = 0; i < playlist.segments.size(); i++) {
                HlsMediaPlaylist.Segment seg = playlist.segments.get(i);
                int d = seg.discontinuitySequence;
                if (i == 0 || d != last) {
                    order++;
                    last = d;
                }
                segments.add(seg);
                sequence.add(order);
            }
            sequences = order + 1;
        }

        /** A live recording, started on the last {@link #LIVE_EDGE_SEGMENTS} segments. */
        Source(HlsMediaPlaylist playlist, HttpUrl url) {
            this(playlist, url, edge(playlist), false, 0);
        }

        /**
         * A live recording from segment {@code start}; one lane of a pair
         * when {@code pairLive}, its clock starting at {@code clockUs} (the
         * lanes' clocks share one origin, so they can be compared).
         */
        Source(HlsMediaPlaylist playlist, HttpUrl url, int start, boolean pairLive, long clockUs) {
            this(playlist, url, null, 0, start, pairLive, clockUs);
        }

        Source(HlsMediaPlaylist playlist, @Nullable HttpUrl url, @Nullable LivePlaylists playlists, int lane,
               int start, boolean pairLive, long clockUs) {
            this.playlist = playlist;
            this.liveUrl = url;
            this.playlists = playlists;
            this.lane = lane;
            this.pairLive = pairLive;
            this.liveEndUs = clockUs;
            finish(playlist, appendFrom(playlist, start, false, NO_DSN));
            if (sequences == 0) {
                sequences = 1;
            }
        }

        private static int edge(HlsMediaPlaylist p) {
            return Math.max(0, p.segments.size() - LIVE_EDGE_SEGMENTS);
        }

        static String key(HlsMediaPlaylist.Segment seg) {
            return seg.id != null ? seg.id : seg.uri + "@" + seg.byteOffset;
        }

        /**
         * Appends what a reload lists after the last segment appended, on the
         * recording's own clock (the playlist's startUs counts from its
         * window, which slides). The last segment is found in the reload by
         * its URI and byte offset, so a server whose MEDIA-SEQUENCE never
         * advances is read too. A new sequence starts where the playlist's
         * discontinuity number changes between two segments it lists, where
         * the last segment is no longer listed (segments slid out between two
         * reloads), and where the stream started over; the remuxer then
         * places what follows right after what was written. A stale copy
         * (an older playlist from another CDN edge) appends nothing.
         *
         * @return the segments appended
         */
        int append(HlsMediaPlaylist p) {
            List<HlsMediaPlaylist.Segment> list = p.segments;
            if (list.isEmpty()) {
                return finish(p, 0);
            }
            long newest = list.get(list.size() - 1).mediaSequence;
            if (lastMediaSequence != Long.MIN_VALUE && newest < lastMediaSequence) {
                behind++;
                if (behind > MAX_BEHIND) {
                    // Older for several reloads: not a stale edge, the stream
                    // started over (an encoder restart), maybe on the same URIs.
                    behind = 0;
                    restarts++;
                    seen.clear();
                    if (pairLive) {
                        // Two lanes cannot be re-edged in step: the pair ends.
                        return finish(p, 0);
                    }
                    return finish(p, appendFrom(p, edge(p), true, NO_DSN));
                }
                return finish(p, 0);
            }
            behind = 0;
            int at = -1;
            if (lastKey != null) {
                for (int i = list.size() - 1; i >= 0; i--) {
                    if (lastKey.equals(key(list.get(i)))) {
                        at = i;
                        break;
                    }
                }
            }
            if (at >= 0) {
                // Compared with our last segment as THIS reload lists it: a
                // discontinuity right at the reload's boundary counts too.
                return finish(p, appendFrom(p, at + 1, false, list.get(at).discontinuitySequence));
            }
            int start = 0;
            while (start < list.size() && seen.containsKey(key(list.get(start)))) {
                start++;
            }
            if (playlists != null && lastMediaSequence != Long.MIN_VALUE) {
                // A DASH lane's media sequence is its start in time: a
                // manifest whose Periods were renamed (ids changed, the same
                // times) adds only what comes after what was written.
                while (start < list.size() && list.get(start).mediaSequence <= lastMediaSequence) {
                    start++;
                }
            }
            if (start >= list.size()) {
                return finish(p, 0);
            }
            HlsMediaPlaylist.Segment first = list.get(start);
            if (lastMediaSequence != Long.MIN_VALUE && first.mediaSequence > lastMediaSequence + 1) {
                long lost = first.mediaSequence - lastMediaSequence - 1;
                missed += lost;
                // Keep the lane's clock near real time (a pair compares two).
                liveEndUs += lost * lastDurationUs;
            }
            return finish(p, appendFrom(p, start, lastKey != null, lastDsn));
        }

        private int finish(HlsMediaPlaylist p, int added) {
            if (p.targetDurationUs > 0) {
                targetUs = p.targetDurationUs;
            }
            if (p.isFinished()) {
                liveEnded = true;
            }
            return added;
        }

        /**
         * Appends {@code p}'s segments from {@code start}. A declared
         * discontinuity (the playlist's number rises from the segment before,
         * {@code prevDsn} for the first) starts a new sequence; so does
         * {@code split} for the first, a split of our own (missed segments, a
         * restart). In a live PAIR only declared ones count, and by how much
         * the number rose, so both lanes number their sequences alike; a
         * lane's own splits keep its sequence and leave a gap on that lane.
         */
        private int appendFrom(HlsMediaPlaylist p, int start, boolean split, int prevDsn) {
            List<HlsMediaPlaylist.Segment> list = p.segments;
            int added = 0;
            for (int i = start; i < list.size(); i++) {
                HlsMediaPlaylist.Segment seg = list.get(i);
                String key = key(seg);
                if (seen.containsKey(key)) {
                    continue;
                }
                int before = i == start ? prevDsn : list.get(i - 1).discontinuitySequence;
                // A number that falls: a server not keeping DISCONTINUITY-SEQUENCE.
                int declared = before == NO_DSN || seg.discontinuitySequence <= before
                        ? 0 : seg.discontinuitySequence - before;
                int order;
                if (lastOrder < 0) {
                    order = 0;
                } else if (pairLive) {
                    order = lastOrder + declared;
                } else {
                    order = lastOrder + ((i == start && split) || declared > 0 ? 1 : 0);
                }
                segments.add(seg.rebased(liveEndUs, order));
                sequence.add(order);
                lastOrder = order;
                sequences = order + 1;
                liveEndUs += seg.durationUs;
                lastDurationUs = seg.durationUs;
                lastMediaSequence = seg.mediaSequence;
                lastDsn = seg.discontinuitySequence;
                lastKey = key;
                seen.put(key, Boolean.TRUE);
                added++;
            }
            return added;
        }

        /** The playlist's discontinuity number of the last segment appended. */
        int lastDsn = NO_DSN;
        long lastDurationUs;

        /** The sequence of the last segment appended, kept when consumed ones are dropped. */
        int lastOrder = -1;

        /**
         * Lets go of the segments already planned: a recording of hours would
         * otherwise keep every one. Items keep their own segment.
         */
        void dropConsumed() {
            if (next >= DROP_CONSUMED) {
                segments.subList(0, next).clear();
                sequence.subList(0, next).clear();
                next = 0;
            }
        }

        boolean live() {
            return liveUrl != null || playlists != null;
        }

        synchronized void forgetWhole(String uri) {
            if (uri.equals(wholeUri)) {
                wholeUri = null;
                wholeBytes = null;
            }
        }

        synchronized void keepWhole(String uri, byte[] bytes) {
            wholeUri = uri;
            wholeBytes = bytes;
        }

        /** The kept resource, when it is this one and holds the range. */
        @Nullable
        synchronized byte[] whole(String uri, long offset, long length) {
            return wholeBytes != null && uri.equals(wholeUri)
                    && (length < 0 || offset + length <= wholeBytes.length) ? wholeBytes : null;
        }

        synchronized boolean keepsWhole() {
            return wholeBytes != null;
        }

        /** Moves past gap segments. RFC 8216 4.4.4.7: a gap segment must not be loaded. */
        boolean ended() {
            while (next < segments.size() && segments.get(next).gap) {
                next++;
            }
            return next >= segments.size();
        }

        int nextSequence() {
            return sequence.get(next);
        }

        /** A pair that does not splice alike: ordered by playlist time alone. */
        boolean byTime;
        @Nullable String byTimeReason;

        /**
         * Whether this source's next segment goes before the other's: the
         * earlier sequence first, then the source that has not begun it (the
         * remuxer places a sequence when it has seen both), then by time.
         */
        boolean before(Source o) {
            if (byTime) {
                return segments.get(next).startUs <= o.segments.get(o.next).startUs;
            }
            if (nextSequence() != o.nextSequence()) {
                return nextSequence() < o.nextSequence();
            }
            boolean begun = fed == nextSequence();
            boolean otherBegun = o.fed == o.nextSequence();
            if (begun != otherBegun) {
                return !begun;
            }
            return segments.get(next).startUs <= o.segments.get(o.next).startUs;
        }
    }

    /** One request at a time for a source, that {@link #stop} or the end of the download cuts short. */
    private class Job {
        /** Null while a playlist itself is loaded. */
        @Nullable final Source source;
        volatile boolean cancelled;
        @Nullable volatile Call call;
        /**
         * How long an outage is waited out for this request once committed,
         * or -1 for {@link Patience#outageMs}. A live segment waits about as
         * long as the server keeps it.
         */
        long outageMs = -1;

        Job(@Nullable Source source) {
            this.source = source;
            if (source != null && source.live()) {
                long target = source.targetUs > 0 ? source.targetUs / 1000 : DEFAULT_TARGET_MS;
                outageMs = Math.min(liveSegmentOutageMs, 3 * target);
            }
        }

        boolean halted() {
            return stopped || cancelled;
        }

        void cancelCall() {
            Call c = call;
            if (c != null) {
                c.cancel();
            }
        }
    }

    /** A segment on its way into the file. */
    private final class Item extends Job implements Runnable {
        final int lane;
        final HlsMediaPlaylist.Segment segment;
        /** Its sequence, by order. */
        final int order;
        /** A pair: the other lane has nothing in this sequence. */
        final boolean otherAbsent;
        @Nullable byte[] init;
        @Nullable byte[] data;
        /** A SAMPLE-AES segment's key and IV. */
        @Nullable SampleAes sampleAes;
        /** Too large to hold: read as a stream by the download thread ({@link #streamSegment}). */
        boolean streamed;
        @Nullable private Throwable error;
        /** Null: fetched by the download thread when its turn comes. */
        @Nullable Future<?> task;
        private long reserved;
        private boolean released;

        Item(Source source, int lane, HlsMediaPlaylist.Segment segment, int order, boolean otherAbsent) {
            super(source);
            this.lane = lane;
            this.segment = segment;
            this.order = order;
            this.otherAbsent = otherAbsent;
        }

        /** The same segment, not fetched yet. */
        Item again() {
            return new Item(source, lane, segment, order, otherAbsent);
        }

        void fetch() throws IOException {
            // Live, a failure costs this segment; the next one asks again.
            init = segment.init != null ? initSection(this, segment.init) : null;
            sampleAes = segment.isSampleAes() ? sampleAes(this, segment, init) : null;
            if (sampleAes == null && !pageKeys.isEmpty()
                    && (init != null ? !ClearKeys.inspect(init).schemes.isEmpty() : segment.dash)) {
                // No key named anywhere, but the page gave its player ClearKey
                // keys: a sample's KID picks one; none for it is "no key". A
                // DASH file that carries its own moov (no init) is fMP4 too;
                // an HLS segment with no init is TS or packed audio, which a
                // keyed decryptor must not touch.
                sampleAes = new SampleAes(pageKeys, null);
            }
            if (source.wholeFile || segment.byteLength > maxSegmentBytes) {
                streamed = true;
                return;
            }
            byte[] d;
            try {
                d = notYetAware(this, segment);
            } catch (TooLargeException e) {
                streamed = true;
                return;
            }
            data = d;
            source.largest = Math.max(source.largest, d.length);
        }

        @Override
        public void run() {
            try {
                fetch();
                reserve(data != null ? data.length : 0);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                error = e;
                data = null;
            }
        }

        /** Counts {@code size} bytes as this item's, in place of what it had. */
        synchronized void reserve(long size) {
            if (!released) {
                AHEAD_BYTES.addAndGet(size - reserved);
                reserved = size;
            }
        }

        synchronized void release() {
            reserve(0);
            released = true;
        }

        void rethrow() throws IOException {
            Throwable e = error;
            if (e instanceof IOException) {
                throw (IOException) e;
            } else if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            } else if (e != null) {
                throw (Error) e;
            }
        }
    }

    /**
     * A segment's bytes; a live DASH segment ({@link HlsMediaPlaylist.Segment#id})
     * that answers 404/410 is not there YET, asked again every half second for
     * {@link #liveNotYetMs}, then given up like any segment that is gone.
     */
    private byte[] notYetAware(Item item, HlsMediaPlaylist.Segment seg) throws IOException {
        if (seg.id == null || !item.source.live()) {
            return segment(item, seg);
        }
        long target = item.source.targetUs > 0 ? item.source.targetUs / 1000 : DEFAULT_TARGET_MS;
        long until = System.nanoTime() + Math.min(liveNotYetMs, 4 * target) * 1_000_000L;
        while (true) {
            try {
                return segment(item, seg);
            } catch (HttpStatusException e) {
                boolean notYet = e.code == 404 || e.code == 410 || (seg.computed && e.code == 403);
                if (!notYet) {
                    throw e;
                }
                if (System.nanoTime() >= until) {
                    throw seg.computed ? new ComputedMissingException(e, seg.durationUs, item.lane) : e;
                }
            }
            long wake = System.nanoTime() + NOT_YET_RETRY_MS * 1_000_000L;
            while (System.nanoTime() < wake) {
                if (item.halted()) {
                    throw new InterruptedIOException("stopped");
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException i) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("interrupted");
                }
            }
        }
    }

    private static final long NOT_YET_RETRY_MS = 500;

    /**
     * Hands the download thread the segments in the file's order, and has the
     * next ones fetched while it writes: {@link #fetches} at once and
     * {@link #AHEAD} in all, within {@link #aheadBudget} bytes over all
     * downloads together, each request through its server's {@link HostGate}.
     *
     * <p>Nothing is fetched ahead before the first sample is written, nor
     * from a server that ignores Range (the whole file would come once per
     * request). An error waits for its segment's turn: all before it is
     * written first.
     */
    private final class Ahead {
        private final Source[] sources;
        private final ArrayDeque<Item> queue = new ArrayDeque<>();
        @Nullable private ExecutorService pool;
        private boolean outOfMemory;
        /** A live recording's reloads, one per source, or null. */
        @Nullable final LiveReload[] lives;
        /** A live pair's lane written up to where the other ended. */
        private final boolean[] cut;

        Ahead(Source[] sources) {
            this.sources = sources;
            cut = new boolean[sources.length];
            if (sources[0].live()) {
                lives = new LiveReload[sources.length];
                for (int i = 0; i < sources.length; i++) {
                    lives[i] = new LiveReload(sources[i]);
                }
            } else {
                lives = null;
            }
        }

        /** Why the recording ended: the first lane's reason, or null. */
        @Nullable
        String endReason() {
            if (lives == null) {
                return null;
            }
            for (LiveReload l : lives) {
                if (l.endReason != null) {
                    return l.endReason;
                }
            }
            return null;
        }

        /** A lane that may still list segments. */
        private boolean open(int lane) {
            return lives != null && lives[lane].endReason == null && !cut[lane];
        }

        private boolean anyOpen() {
            if (lives == null) {
                return false;
            }
            for (int i = 0; i < lives.length; i++) {
                if (open(i)) {
                    return true;
                }
            }
            return false;
        }

        /** Reloads the open lanes that are due; a failure is kept for after what is listed. */
        private void reloadDue(boolean deferErrors) throws IOException {
            for (int i = 0; i < lives.length; i++) {
                LiveReload l = lives[i];
                if (!open(i) || !l.due()) {
                    continue;
                }
                try {
                    l.reload();
                } catch (LiveReloadException e) {
                    if (!deferErrors) {
                        throw e;
                    }
                    // What is already listed is written first.
                    l.deferred = e;
                    l.endReason = e.getMessage();
                }
            }
        }

        private void waitForDue() throws IOException {
            long earliest = Long.MAX_VALUE;
            LiveReload first = null;
            for (int i = 0; i < lives.length; i++) {
                if (open(i) && lives[i].dueNs < earliest) {
                    earliest = lives[i].dueNs;
                    first = lives[i];
                }
            }
            if (first != null) {
                first.waitUntilDue();
            }
        }

        /** The next segment with its bytes, or null at the end. */
        @Nullable
        Item next() throws IOException {
            if (lives != null) {
                // On schedule even while the writer is behind: what the
                // reload lists is fetched ahead before it slides out.
                reloadDue(true);
            }
            fill();
            Item item = queue.poll();
            if (item == null) {
                item = plan();
            }
            while (item == null && anyOpen() && !stopped) {
                waitForDue();
                if (stopped) {
                    break;
                }
                // A pair keeps the other lane going while one fails.
                reloadDue(sources.length > 1);
                fill();
                item = queue.poll();
                if (item == null) {
                    item = plan();
                }
            }
            if (item == null) {
                if (lives != null && !stopped) {
                    for (LiveReload l : lives) {
                        if (l.deferred != null) {
                            LiveReloadException e = l.deferred;
                            l.deferred = null;
                            throw e;
                        }
                    }
                }
                return null;
            }
            if (item.task != null) {
                boolean waited = false;
                try {
                    await(item);
                    waited = true;
                } finally {
                    if (!waited) {
                        // A stop ended the wait: it is off the queue already.
                        cancel(item);
                    }
                }
                item.release();
                if (item.error instanceof OutOfMemoryError) {
                    // Too much at once: from here on one at a time.
                    outOfMemory = true;
                    dropFetched();
                    item = item.again();
                }
            }
            if (item.task == null) {
                item.fetch();
            }
            item.rethrow();
            fill();
            return item;
        }

        private void await(Item item) throws IOException {
            try {
                item.task.get();
            } catch (InterruptedException e) {
                InterruptedIOException i = new InterruptedIOException(stopped ? "stopped" : "interrupted");
                i.initCause(e);
                throw i;
            } catch (ExecutionException e) {
                throw new IOException(e.getCause());
            }
        }

        private void fill() {
            while (committed && !stopped && !outOfMemory && queue.size() < AHEAD) {
                for (Source s : sources) {
                    if (s.keepsWhole()) {
                        return;
                    }
                }
                Source from = null;
                for (Source s : sources) {
                    if (!s.ended() && (from == null || s.largest > from.largest)) {
                        from = s;
                    }
                }
                if (from == null) {
                    return;
                }
                long size = from.largest;
                if (AHEAD_BYTES.get() + size > aheadBudget) {
                    // A hard cap: the next one is then fetched in its turn.
                    return;
                }
                Item item = plan();
                if (item == null) {
                    return;
                }
                if (pool == null) {
                    pool = Executors.newFixedThreadPool(fetches, r -> {
                        Thread t = new Thread(r, "hls-ahead");
                        t.setDaemon(true);
                        return t;
                    });
                }
                item.reserve(size);
                try {
                    item.task = pool.submit(item);
                } catch (OutOfMemoryError e) {
                    // No memory for a thread: in turn from here on.
                    outOfMemory = true;
                    item.release();
                    item = item.again();
                }
                queue.add(item);
            }
        }

        /** The next segment in the file's order. It depends on the playlists alone. */
        @Nullable
        private Item plan() {
            if (lives != null && sources.length == 2) {
                return planLivePair();
            }
            boolean pair = sources.length == 2;
            int lane = 0;
            if (sources[0].ended()) {
                lane = pair ? 1 : 0;
            } else if (pair && !sources[1].ended() && sources[1].before(sources[0])) {
                lane = 1;
            }
            Source source = sources[lane];
            if (source.ended()) {
                return null;
            }
            int order = source.nextSequence();
            boolean absent = false;
            if (pair && !source.byTime) {
                Source other = sources[1 - lane];
                absent = other.fed != order && (other.ended() || other.nextSequence() > order);
            }
            Item item = new Item(source, lane, source.segments.get(source.next), order, absent);
            source.next++;
            source.fed = order;
            if (source.live()) {
                source.dropConsumed();
            }
            return item;
        }

        /**
         * A live pair's next segment: the lane behind, never more than one of
         * the other's target durations ahead of it (its next reload may still
         * list what pairs with it), and a lane whose partner has ended is
         * written up to where the partner ended, then cut. The bound is also
         * how far a lane can run past a partner that stops without saying so.
         */
        @Nullable
        private Item planLivePair() {
            for (int i = 0; i < 2; i++) {
                Source s = sources[i];
                Source o = sources[1 - i];
                if (!cut[i] && done(1 - i) && !s.ended() && s.segments.get(s.next).startUs >= o.liveEndUs) {
                    cut[i] = true;
                }
            }
            int lane = -1;
            for (int i = 0; i < 2; i++) {
                if (cut[i] || sources[i].ended()) {
                    continue;
                }
                if (lane < 0 || sources[i].before(sources[lane])) {
                    lane = i;
                }
            }
            if (lane < 0) {
                return null;
            }
            Source source = sources[lane];
            Source other = sources[1 - lane];
            long start = source.segments.get(source.next).startUs;
            if (!done(1 - lane)) {
                long slack = other.targetUs > 0 ? other.targetUs : DEFAULT_TARGET_MS * 1000;
                long frontier = other.ended() ? other.liveEndUs : other.segments.get(other.next).startUs;
                if (start > frontier + slack) {
                    return null;
                }
            }
            int order = source.nextSequence();
            boolean absent = other.fed != order
                    && (done(1 - lane) || (!other.ended() && other.nextSequence() > order));
            Item item = new Item(source, lane, source.segments.get(source.next), order, absent);
            source.next++;
            source.fed = order;
            source.dropConsumed();
            return item;
        }

        /** A lane that will list nothing more and has nothing left. */
        private boolean done(int lane) {
            return cut[lane] || (lives[lane].endReason != null && sources[lane].ended());
        }

        /** Lets go of what was fetched ahead; each is fetched again when its turn comes. */
        private void dropFetched() {
            List<Item> planned = new ArrayList<>(queue);
            queue.clear();
            for (Item i : planned) {
                cancel(i);
                queue.add(i.again());
            }
        }

        private void cancel(Item i) {
            i.cancelled = true;
            i.cancelCall();
            i.release();
            if (i.task != null) {
                i.task.cancel(false);
            }
        }

        void close() {
            for (Item i : queue) {
                cancel(i);
            }
            queue.clear();
            if (pool != null) {
                pool.shutdown();
            }
        }
    }

    /**
     * A live recording's reloads (RFC 8216 6.3.4): a target duration after a
     * reload that added segments, half of one after a reload that did not.
     * It also says when the recording ends: ENDLIST, the playlist gone (404
     * or 410 twice in a row), or no new segment over {@link #endAfterMs}
     * of reloads that answered. Time spent in an outage is not counted: that
     * is {@link Patience}'s, on the playlist's own fetch.
     */
    private final class LiveReload {
        final Source source;
        long dueNs;
        /** The wait before the next reload, counted as quiet when it adds nothing. */
        long intervalMs;
        long quietMs;
        int goneReloads;
        @Nullable String endReason;
        /** A reload that failed while segments were still listed: thrown once they are written. */
        @Nullable LiveReloadException deferred;

        LiveReload(Source source) {
            this.source = source;
            intervalMs = targetMs();
            dueNs = System.nanoTime() + intervalMs * 1_000_000;
            if (source.liveEnded) {
                endReason = "endlist";
            }
        }

        long targetMs() {
            return source.targetUs > 0 ? Math.max(500, source.targetUs / 1000) : DEFAULT_TARGET_MS;
        }

        long endAfterMs() {
            long quiet = Math.max(liveEndMs, 6 * targetMs());
            if (source.playlists != null) {
                // A manifest loaded every 30 s brings a timeline's segments
                // in batches: quiet only after a few loads brought nothing.
                quiet = Math.max(quiet, 3 * source.playlists.changeIntervalMs());
            }
            return quiet;
        }

        boolean due() {
            return System.nanoTime() >= dueNs;
        }

        void waitUntilDue() throws IOException {
            while (!stopped) {
                long left = (dueNs - System.nanoTime()) / 1_000_000;
                if (left <= 0) {
                    return;
                }
                try {
                    Thread.sleep(Math.min(100, left));
                } catch (InterruptedException e) {
                    if (stopped) {
                        return;
                    }
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("interrupted");
                }
            }
        }

        void reload() throws IOException {
            HlsMediaPlaylist p = fetchPlaylist();
            if (p == null) {
                schedule(false);
                return;
            }
            try {
                checkShape(p);
            } catch (HlsUnsupportedException e) {
                throw new LiveReloadException("reloaded playlist: " + e.getMessage(), e);
            }
            int added = source.append(p);
            if (added > 0) {
                quietMs = 0;
            } else {
                quietMs += intervalMs;
            }
            schedule(added > 0);
            if (source.liveEnded) {
                endReason = "endlist";
            } else if (source.pairLive && source.restarts > 0) {
                endReason = "stream restarted";
            } else if (quietMs >= endAfterMs()) {
                endReason = "quiet";
            }
        }

        private void schedule(boolean changed) {
            long target = targetMs();
            intervalMs = changed ? target : Math.max(250, target / 2);
            dueNs = System.nanoTime() + intervalMs * 1_000_000;
        }

        /** The reloaded playlist, or null for a 404/410 that is not yet the end. */
        @Nullable
        private HlsMediaPlaylist fetchPlaylist() throws IOException {
            if (source.playlists != null) {
                return fromPlaylists();
            }
            Patience notAPlaylist = new Patience(committed, () -> stopped);
            while (true) {
                Fetched f;
                try {
                    f = fetch(new Job(null), source.liveUrl, -1, -1, MAX_PLAYLIST_BYTES);
                } catch (HttpStatusException e) {
                    if (e.code == 404 || e.code == 410) {
                        if (++goneReloads >= 2) {
                            endReason = "playlist answered " + e.code;
                        }
                        return null;
                    }
                    throw new LiveReloadException("reload: " + e.getMessage(), e);
                } catch (InterruptedIOException e) {
                    throw e;
                } catch (IOException e) {
                    if (stopped) {
                        throw new InterruptedIOException("stopped");
                    }
                    throw new LiveReloadException("reload: " + e.getMessage(), e);
                }
                goneReloads = 0;
                try {
                    return HlsMediaPlaylist.parse(new String(f.bytes, StandardCharsets.UTF_8), f.url,
                            importedVariables);
                } catch (IllegalArgumentException e) {
                    // An HTML or empty 200 from a CDN edge: try again.
                    try {
                        notAPlaylist.failed(new IOException("reload is not a playlist: " + e.getMessage()));
                    } catch (InterruptedIOException i) {
                        throw i;
                    } catch (IOException over) {
                        throw new LiveReloadException(over.getMessage(), over);
                    }
                }
            }
        }

        /** The lane's playlist from {@link Source#playlists} (a live DASH manifest), as {@link #fetchPlaylist}. */
        @Nullable
        private HlsMediaPlaylist fromPlaylists() throws IOException {
            HlsMediaPlaylist p;
            try {
                p = source.playlists.playlist(source.lane);
            } catch (HttpStatusException e) {
                if (e.code == 404 || e.code == 410) {
                    if (++goneReloads >= 2) {
                        endReason = "manifest answered " + e.code;
                    }
                    return null;
                }
                throw new LiveReloadException("reload: " + e.getMessage(), e);
            } catch (HlsUnsupportedException e) {
                throw new LiveReloadException("reloaded manifest: " + e.getMessage(), e);
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException e) {
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                throw new LiveReloadException("reload: " + e.getMessage(), e);
            }
            if (p != null) {
                goneReloads = 0;
            }
            return p;
        }
    }

    /** Pieces and text of a subtitle rendition read at most: subtitles are small. */
    static final int MAX_SUBTITLE_PIECES = 4000;
    static final long MAX_SUBTITLE_CHARS = 8L << 20;

    /**
     * Reads the subtitle rendition and writes its cues as a tx3g track, each
     * cue placed where the remuxer put its moment of the stream (an ad splice
     * moves everything after it; the subtitles move with it). Pieces are
     * matched to the video's discontinuity sequences by order, as a pair's
     * playlists are. Overlapping cues become one sample each stretch they
     * share; a cue repeated by two pieces is written once.
     *
     * @return the cues written
     */
    private int muxSubtitles(HlsRemuxer remuxer) throws IOException, HlsUnsupportedException {
        HlsMediaPlaylist p = load(subtitleUrl);
        if (p.master) {
            throw new HlsUnsupportedException("the subtitle URL is a master playlist");
        }
        List<long[]> times = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long end = remuxer.writtenEndUs();
        int ordinal = -1;
        int lastDsn = Integer.MIN_VALUE;
        long chars = 0;
        int pieces = 0;
        for (HlsMediaPlaylist.Segment seg : p.segments) {
            if (stopped) {
                break;
            }
            if (seg.discontinuitySequence != lastDsn) {
                ordinal++;
                lastDsn = seg.discontinuitySequence;
            }
            if (seg.gap || seg.isEncrypted() || seg.byteLength >= 0) {
                continue;
            }
            if (++pieces > MAX_SUBTITLE_PIECES) {
                break;
            }
            String text = fetchText(seg.uri);
            chars += text.length();
            if (chars > MAX_SUBTITLE_CHARS) {
                break;
            }
            WebVttCues piece = WebVttCues.parse(text);
            if (piece == null) {
                continue;
            }
            for (WebVttCues.Cue c : piece.cues) {
                long a = remuxer.fileTimeUs(ordinal, piece.pts90k(c.startUs));
                long b = remuxer.fileTimeUs(ordinal, piece.pts90k(c.endUs));
                if (a == C.TIME_UNSET || b == C.TIME_UNSET) {
                    continue;
                }
                a = Math.max(0, a);
                b = Math.min(end, b);
                if (b <= a || !seen.add(a / 1000 + "|" + b / 1000 + "|" + c.text)) {
                    continue;
                }
                times.add(new long[]{a, b});
                texts.add(c.text);
            }
        }
        if (times.isEmpty()) {
            return 0;
        }
        Mp4FileWriter writer = remuxer.muxer();
        int track = writer.addTextTrack(subtitleLanguage);
        // Every edge where the set of cues shown changes; one sample per stretch.
        TreeSet<Long> edges = new TreeSet<>();
        edges.add(0L);
        for (long[] t : times) {
            edges.add(t[0]);
            edges.add(t[1]);
        }
        Long prev = null;
        for (long e : edges) {
            if (prev != null) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < times.size(); i++) {
                    long[] t = times.get(i);
                    if (t[0] <= prev && t[1] > prev) {
                        if (sb.length() > 0) {
                            sb.append('\n');
                        }
                        sb.append(texts.get(i));
                    }
                }
                writeText(writer, track, sb.toString(), prev);
            }
            prev = e;
        }
        // The last cue ends: an empty sample there.
        writeText(writer, track, "", prev);
        return times.size();
    }

    /** One tx3g sample: a 16-bit length, then UTF-8 text. */
    private static void writeText(Mp4FileWriter writer, int track, String text, long timeUs)
            throws IOException {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        int len = Math.min(utf8.length, 0xFFFF);
        byte[] sample = new byte[2 + len];
        sample[0] = (byte) (len >>> 8);
        sample[1] = (byte) len;
        System.arraycopy(utf8, 0, sample, 2, len);
        writer.writeSample(track, sample, 0, sample.length, timeUs, true);
    }

    private Result run(Source[] sources, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        indexWritten = false;
        committed = false;
        boolean pair = sources.length == 2;
        boolean live = sources[0].live();
        long durationUs = 0;
        if (!live) {
            for (Source s : sources) {
                durationUs = Math.max(durationUs, s.playlist.durationUs);
            }
        }
        File scratch = scratchDir != null ? scratchDir : output.getAbsoluteFile().getParentFile();
        Mp4FileWriter writer = new Mp4FileWriter(output, scratch, durationUs);
        writer.setTags(tags, cover);
        if (live || sources[0].openEnded) {
            // A kill loses the last checkpoint interval, not the recording.
            writer.enableCheckpoints();
            if (pair) {
                // A checkpoint of a pair cuts both tracks where the earlier ends.
                writer.endTracksTogether();
            }
        }
        HlsRemuxer remuxer = pair ? HlsRemuxer.pair(writer) : new HlsRemuxer(writer);
        if (pair && sources[0].byTime) {
            remuxer.setPairByTime();
        }
        if (pair && live) {
            remuxer.setTrimLeadSound();
        }
        if (sources[0].openEnded) {
            remuxer.setOpenEnded();
        }
        long bytes = 0;
        long doneUs = 0;
        long waitNs = 0;
        long startNs = System.nanoTime();
        boolean ok = false;
        // A live recording: an error after media ends it (liveError), a
        // segment the server no longer has is skipped and the next one
        // starts a new sequence (liveBump), so the file holds no hole.
        IOException liveError = null;
        int liveBump = 0;
        long skipped = 0;
        int goneInARow = 0;
        int failedInARow = 0;
        File folder = output.getAbsoluteFile().getParentFile();
        fileLive = false;
        space = live || sources[0].openEnded ? new Space(folder) : null;
        boolean storageLow = false;
        // Media missing in a row on the lane that misses the most (the clock
        // runs on while an encoder stalls), not wall time: each miss's own
        // wait would count too.
        long[] computedMissingUs = new long[2];
        // A DASH template's last segment, computed by rounding up: a 404 for
        // it ends the period, not the download.
        Set<String> optional = new HashSet<>();
        for (Source s : sources) {
            for (HlsMediaPlaylist.Segment seg : s.segments) {
                if (seg.optional) {
                    optional.add(seg.uri);
                }
            }
        }
        Ahead ahead = new Ahead(sources);
        try {
            while (!stopped) {
                // From the first sample on, giving up costs the file.
                committed = remuxer.samplesWritten() > 0;
                if (live && committed && space.low(remuxer)) {
                    storageLow = true;
                    break;
                }
                Item item;
                long t0 = System.nanoTime();
                try {
                    item = ahead.next();
                } catch (TooLargeException e) {
                    if (remuxer.samplesWritten() == 0) {
                        throw new HlsUnsupportedException(e.getMessage());
                    }
                    if (live && endsRecording(remuxer, e)) {
                        liveError = e;
                        break;
                    }
                    throw e;
                } catch (DecryptException e) {
                    // A wrong key (a single-use key spent, and no copy in
                    // KeyCache): no reader can do better.
                    if (live && endsRecording(remuxer, e)) {
                        liveError = e;
                        break;
                    }
                    throw e;
                } catch (IOException e) {
                    if (stopped) {
                        break;
                    }
                    if (e instanceof HttpStatusException && optional.contains(((HttpStatusException) e).url)
                            && (((HttpStatusException) e).code == 404 || ((HttpStatusException) e).code == 410)) {
                        continue;
                    }
                    if (live && e instanceof ComputedMissingException) {
                        // The clock runs on while the encoder stalls: as much
                        // missing media as a quiet HLS playlist is waited for.
                        skipped++;
                        if (!pair) {
                            liveBump++;
                        }
                        ComputedMissingException c = (ComputedMissingException) e;
                        computedMissingUs[c.lane == 1 ? 1 : 0] += Math.max(0, c.durationUs);
                        if (Math.max(computedMissingUs[0], computedMissingUs[1]) / 1000 < liveEndMs) {
                            continue;
                        }
                    } else if (live && skippable(e)) {
                        skipped++;
                        if (!pair) {
                            // A pair keeps the sequence: the gap stays on that lane.
                            liveBump++;
                        }
                        failedInARow++;
                        goneInARow = e instanceof HttpStatusException ? goneInARow + 1 : 0;
                        if (goneInARow < MAX_GONE_IN_A_ROW && failedInARow < MAX_FAILED_IN_A_ROW) {
                            continue;
                        }
                    }
                    if (live && endsRecording(remuxer, e)) {
                        liveError = e;
                        break;
                    }
                    throw e;
                } catch (OutOfMemoryError e) {
                    if (remuxer.samplesWritten() == 0) {
                        throw new HlsUnsupportedException("out of memory reading a segment");
                    }
                    throw new IOException("out of memory reading a segment", e);
                }
                waitNs += System.nanoTime() - t0;
                if (item == null) {
                    break;
                }
                HlsMediaPlaylist.Segment seg = item.segment;
                byte[] init = item.init;
                byte[] data = item.data;
                if (item.otherAbsent) {
                    remuxer.absent(1 - item.lane, item.order);
                }
                IOException fed = null;
                remuxer.setSegmentPosition(seg.byteLength >= 0 ? seg.byteOffset : 0);
                if (seg.dash) {
                    remuxer.setSegmentPeriod(seg.periodPtoUs, seg.periodDurationUs);
                }
                try {
                    if (item.streamed) {
                        bytes += streamSegment(item, remuxer, pair,
                                seg.discontinuitySequence + liveBump, listener, live ? -1 : durationUs, bytes);
                    } else if (pair) {
                        bytes += data.length;
                        remuxer.feed(item.lane, data, init, item.order, item.sampleAes, seg.startUs);
                    } else {
                        bytes += data.length;
                        remuxer.feed(data, init, seg.discontinuitySequence + liveBump, item.sampleAes);
                    }
                } catch (HlsUnsupportedException e) {
                    // Encrypted samples with no key: a VOD can never be
                    // completed, so it leaves no partial file; a live recording
                    // keeps what it recorded before them.
                    if (remuxer.samplesWritten() == 0 || (e.encrypted && !live)) {
                        throw e;
                    }
                    // Committed: half a file in Java and the rest in FFmpeg
                    // would be two different files.
                    fed = new IOException("unsupported after start: " + e.getMessage(), e);
                } catch (IOException e) {
                    if (stopped) {
                        // Finish's interrupt surfaced in the extractor or a
                        // write: a stop, and what was written is kept.
                        break;
                    }
                    fed = e;
                } catch (OutOfMemoryError | RuntimeException e) {
                    // A codec box Media3 cannot build, or memory: before the
                    // first sample the stream's format is refused, after it
                    // the download fails.
                    if (remuxer.samplesWritten() == 0) {
                        HlsUnsupportedException u = new HlsUnsupportedException("MP4 writer: " + e);
                        u.initCause(e);
                        throw u;
                    }
                    fed = new IOException("MP4 writer: " + e, e);
                }
                if (fed != null) {
                    if ((live || fileLive) && endsRecording(remuxer, fed)) {
                        liveError = fed;
                        break;
                    }
                    throw fed;
                }
                goneInARow = 0;
                computedMissingUs[item.lane == 1 ? 1 : 0] = 0;
                failedInARow = 0;
                if (live) {
                    doneUs = remuxer.writtenEndUs();
                } else {
                    doneUs = Math.max(doneUs, seg.startUs + seg.durationUs);
                }
                if (listener != null) {
                    listener.onProgress(doneUs, live ? -1 : durationUs, bytes);
                }
            }
            if (stopped) {
                // The interrupt that came with the stop is ours; the index
                // still has to be written.
                Thread.interrupted();
            }
            if (remuxer.samplesWritten() == 0 && !stopped) {
                // A start still waiting for its first keyframe is written now.
                remuxer.endOfInput();
            }
            if (remuxer.samplesWritten() == 0 && !stopped) {
                if (liveError != null) {
                    throw liveError;
                }
                throw new HlsUnsupportedException("no audio or video track");
            }
            if (listener != null) {
                listener.onFinishing();
            }
            if (stopped || live || fileLive) {
                // One lane can be a segment ahead of the other when it stops.
                remuxer.endTogether();
            }
            int subtitleCues = 0;
            String subtitleError = null;
            if (subtitleUrl != null && !live && !stopped) {
                try {
                    subtitleCues = muxSubtitles(remuxer);
                } catch (IOException | HlsUnsupportedException | RuntimeException e) {
                    subtitleCues = -1;
                    subtitleError = e.getMessage() != null ? e.getMessage() : e.toString();
                }
            }
            remuxer.close();
            ok = true;
            Result result = new Result(stopped, remuxer.writtenEndUs(), remuxer.samplesWritten(),
                    remuxer.droppedSequences(), remuxer.pairJumps(), bytes,
                    waitNs / 1_000_000, (System.nanoTime() - startNs) / 1_000_000);
            result.pairByTime = pair && sources[0].byTime ? sources[0].byTimeReason : null;
            result.slowed = slowed.get();
            result.streamedUs = remuxer.streamedUs();
            result.subtitleCues = subtitleCues;
            result.subtitleError = subtitleError;
            result.periodTrimmedSamples = remuxer.periodTrimmedSamples();
            result.leadingFramesDropped = remuxer.leadingFramesDropped();
            result.leadSoundTrimmed = remuxer.leadSoundTrimmed();
            result.videoStartUs = remuxer.videoStartUs() != C.TIME_UNSET ? remuxer.videoStartUs() : -1;
            result.audioStartUs = remuxer.audioStartUs() != C.TIME_UNSET ? remuxer.audioStartUs() : -1;
            if (live || fileLive) {
                Source s = sources[0];
                storageLow |= space.wasLow;
                result.liveError = liveError;
                result.liveEnd = stopped ? "stopped"
                        : liveError != null ? liveError.getMessage()
                        : storageLow ? "storage low"
                        : ahead.endReason() != null ? ahead.endReason()
                        : "ended";
                result.liveSkipped = skipped;
                result.liveMissed = s.missed + (pair ? sources[1].missed : 0);
                result.liveRestarts = s.restarts + (pair ? sources[1].restarts : 0);
                result.liveSequences = Math.max(s.sequences, pair ? sources[1].sequences : 0);
            }
            return result;
        } catch (HlsUnsupportedException e) {
            remuxer.abandon();
            ok = true;
            if (!output.delete() && output.exists()) {
                throw new IOException("cannot delete " + output, e);
            }
            throw e;
        } catch (IOException | RuntimeException e) {
            if (remuxer.samplesWritten() == 0 && !stopped) {
                // Failed before a sample: no file to keep.
                remuxer.abandon();
                ok = true;
                if (!output.delete() && output.exists()) {
                    e.addSuppressed(new IOException("cannot delete " + output));
                }
            }
            throw e;
        } finally {
            ahead.close();
            if (!ok) {
                remuxer.endTogether();
                closeQuietly(remuxer);
            }
            indexWritten = remuxer.indexWritten();
            committed = false;
        }
    }

    /**
     * A live segment that can be left out: the server dropped it (403, 404,
     * 410) or it kept failing past its short patience. Not a reload or a
     * stop.
     */
    private static boolean skippable(IOException e) {
        return !(e instanceof LiveReloadException) && !(e instanceof InterruptedIOException)
                && !(e instanceof TooLargeException) && !(e instanceof DecryptException);
    }

    /**
     * Whether an error after media ends a live recording as recorded: the
     * file is closed with what it holds. Not when the disk is full (closing
     * would fail too, and the row should say why).
     */
    private static boolean endsRecording(HlsRemuxer remuxer, IOException e) {
        if (remuxer.samplesWritten() == 0) {
            return false;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && (m.contains("ENOSPC") || m.contains("No space left"))) {
                return false;
            }
        }
        return true;
    }

    /** Whether {@link #stop()} was called. */
    public boolean isStopped() {
        return stopped;
    }

    /**
     * A segment's bytes, decrypted. Fetched again when the AES padding does
     * not check out or the bytes end inside a packet or a box (a body cut
     * short with no error); a refetch of the same length is taken as the
     * segment as the server has it.
     */
    private byte[] segment(Job job, HlsMediaPlaylist.Segment seg) throws IOException {
        Source source = job.source;
        HttpUrl url = HttpUrl.parse(seg.uri);
        if (url == null) {
            throw new IOException("bad segment URL");
        }
        int lastLength = -1;
        for (int attempt = 1; ; attempt++) {
            byte[] raw = fetch(job, url, seg.byteOffset, seg.byteLength, maxSegmentBytes).bytes;
            byte[] data = raw;
            if (seg.isEncrypted()) {
                try {
                    data = decrypt(job, raw, seg.key, seg.mediaSequence);
                } catch (DecryptException e) {
                    if (useRecordedKey(job, seg.key)) {
                        // A single-use key: the capture's probe took the real one.
                        attempt--;
                        continue;
                    }
                    if (attempt >= MAX_ATTEMPTS) {
                        throw e;
                    }
                    source.forgetWhole(seg.uri);
                    backoff(attempt, job::halted);
                    continue;
                }
                if (!HlsRemuxer.recognizable(data) && useRecordedKey(job, seg.key)) {
                    // A wrong key whose padding happened to check out.
                    attempt--;
                    continue;
                }
            }
            if (attempt < MAX_ATTEMPTS && !source.oddLengthStream && raw.length != lastLength
                    && SegmentBytes.truncated(data)) {
                lastLength = raw.length;
                source.forgetWhole(seg.uri);
                backoff(attempt, job::halted);
                continue;
            }
            if (attempt > 1 && raw.length == lastLength) {
                // The same length again: that is the segment as the server
                // has it, and the stream's other segments are likely alike.
                source.oddLengthStream = true;
            }
            return data;
        }
    }

    /**
     * Reads a segment too large to hold (over {@link #maxSegmentBytes}) as a
     * stream: its first {@link SegmentBytes#MAX_PREFIX} bytes are read (and
     * unwrapped) to know what it is, the rest flows to the extractor as it
     * arrives, AES-128 decrypted on the way ({@link HlsRemuxer#feedStream}).
     * A dropped connection is opened again where it stopped ({@link HttpReader}).
     * Memory stays a few MB, whatever the size.
     *
     * @return the bytes read
     */
    private long streamSegment(Item item, HlsRemuxer remuxer, boolean pair, int discontinuity,
                               @Nullable Listener listener, long totalUs, long bytesBefore)
            throws IOException, HlsUnsupportedException {
        HlsMediaPlaylist.Segment seg = item.segment;
        HttpReader r = new HttpReader(client, headers, seg.uri, ranges);
        streaming = r;
        if (stopped) {
            r.stop();
        }
        if (committed) {
            r.waitOutages();
        }
        Cipher cipher = null;
        if (seg.isEncrypted()) {
            byte[] k = keyBytes(item, seg.key);
            byte[] iv = seg.key.iv != null ? seg.key.iv : sequenceIv(seg.mediaSequence);
            try {
                cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(iv));
            } catch (GeneralSecurityException e) {
                throw new DecryptException(e);
            }
        }
        try {
            r.open(Math.max(0, seg.byteOffset));
            SegmentStream rest = new SegmentStream(r, cipher, seg.byteLength,
                    listener, seg, totalUs, bytesBefore);
            if (item.source.openEnded && r.length() == C.LENGTH_UNSET) {
                rest.pace = new Pace(remuxer);
            }
            byte[] head = new byte[SegmentBytes.MAX_PREFIX];
            int n = 0;
            while (n < head.length) {
                int got = rest.read(head, n, head.length - n);
                if (got == C.RESULT_END_OF_INPUT) {
                    break;
                }
                n += got;
            }
            head = SegmentBytes.unwrap(n < head.length ? Arrays.copyOf(head, n) : head);
            int lane = pair ? item.lane : 0;
            remuxer.feedStream(lane, head, rest, item.init, pair ? item.order : discontinuity,
                    item.sampleAes, pair ? seg.startUs : C.TIME_UNSET);
            return rest.raw;
        } finally {
            r.close();
            streaming = null;
        }
    }

    /** A streamed segment's bytes after the head: read, bounded by its byte range, decrypted. */
    private final class SegmentStream implements DataReader {
        private final HttpReader reader;
        @Nullable private final Cipher cipher;
        private final long length;
        @Nullable private final Listener listener;
        private final HlsMediaPlaylist.Segment seg;
        private final long totalUs;
        private final long bytesBefore;
        private final byte[] raw64 = new byte[64 * 1024];
        private byte[] plain = new byte[0];
        private int plainPos;
        private boolean finished;
        private long lastProgressAt;
        private long lastProgressNs;
        private long lastSpaceNs;
        /** Raw bytes read off the network. */
        long raw;
        /** A file that may be a live stream, else null. */
        @Nullable Pace pace;

        SegmentStream(HttpReader reader, @Nullable Cipher cipher, long length, @Nullable Listener listener,
                      HlsMediaPlaylist.Segment seg, long totalUs, long bytesBefore) {
            this.reader = reader;
            this.cipher = cipher;
            this.length = length;
            this.listener = listener;
            this.seg = seg;
            this.totalUs = totalUs;
            this.bytesBefore = bytesBefore;
        }

        @Override
        public int read(byte[] buffer, int offset, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            while (plainPos >= plain.length) {
                if (finished) {
                    return C.RESULT_END_OF_INPUT;
                }
                fill();
            }
            int n = Math.min(len, plain.length - plainPos);
            System.arraycopy(plain, plainPos, buffer, offset, n);
            plainPos += n;
            return n;
        }

        private void fill() throws IOException {
            if (pace != null && !fileLive && pace.live()) {
                // Its server sends it as it happens. From here on it is a
                // recording: what ends it, a drop too, ends it as recorded.
                fileLive = true;
                reader.endOnDrop();
                if (listener != null) {
                    listener.onLive();
                }
            }
            long now = System.nanoTime();
            if (fileLive && now - lastSpaceNs >= 1_000_000_000L) {
                lastSpaceNs = now;
                if (space.low(pace.remuxer)) {
                    finished = true;
                    plain = new byte[0];
                    plainPos = 0;
                    return;
                }
            }
            int want = (int) Math.min(raw64.length, length >= 0 ? length - raw : Long.MAX_VALUE);
            int n = want > 0 ? reader.read(raw64, 0, want) : C.RESULT_END_OF_INPUT;
            plainPos = 0;
            if (n == C.RESULT_END_OF_INPUT) {
                finished = true;
                plain = new byte[0];
                if (cipher != null) {
                    try {
                        byte[] last = cipher.doFinal();
                        plain = last != null ? last : plain;
                    } catch (GeneralSecurityException e) {
                        throw new DecryptException(e);
                    }
                }
                return;
            }
            raw += n;
            if (cipher != null) {
                byte[] out = cipher.update(raw64, 0, n);
                plain = out != null ? out : new byte[0];
            } else {
                plain = Arrays.copyOf(raw64, n);
            }
            if (listener != null && (raw - lastProgressAt >= 1 << 20
                    || (fileLive && now - lastProgressNs >= 1_000_000_000L))) {
                lastProgressAt = raw;
                lastProgressNs = now;
                long size = length >= 0 ? length : reader.length();
                long at = seg.startUs;
                if (totalUs > 0 && size > 0) {
                    at = seg.startUs + seg.durationUs * Math.min(raw, size) / size;
                }
                // With no length in time (one media file of unknown
                // duration), the bytes are the progress.
                listener.onProgress(at, totalUs, bytesBefore + raw);
            }
        }
    }

    /**
     * The room a recording leaves on the volume it is written to. It ends
     * while its index still fits (and a checkpoint writes a second copy before
     * the first is let go): a full disk would lose it, and the phone's other
     * apps need room too.
     */
    private static final class Space {
        private final File folder;
        private final long floor;
        boolean wasLow;

        Space(File folder) {
            this.folder = folder;
            // 0 when the system cannot say.
            floor = Math.min(spaceFloorBytes, freeSpace.applyAsLong(folder) / 2);
        }

        boolean low(HlsRemuxer remuxer) {
            if (floor > 0 && freeSpace.applyAsLong(folder) < Math.max(floor, 3 * remuxer.indexBytes())) {
                wasLow = true;
            }
            return wasLow;
        }
    }

    /**
     * Whether a file with no stated length is a live stream, by how fast it
     * comes: over {@link #paceWindowMs} the server sent about as much media as
     * time passed. Nothing in the headers says it: a file made on the fly has
     * no length either, but comes as fast as the line allows. The first
     * seconds are left out (a live server sends what it has buffered).
     */
    private static final class Pace {
        private final HlsRemuxer remuxer;
        private final long windowMs = paceWindowMs;
        private final long openedNs = System.nanoTime();
        private long fromNs;
        private long fromUs;

        Pace(HlsRemuxer remuxer) {
            this.remuxer = remuxer;
        }

        boolean live() {
            long now = System.nanoTime();
            if (fromNs == 0) {
                if ((now - openedNs) / 1_000_000 >= windowMs / 6) {
                    start(now);
                }
                return false;
            }
            long tookUs = (now - fromNs) / 1_000;
            if (tookUs < windowMs * 1_000) {
                return false;
            }
            long mediaUs = remuxer.streamedUs() - fromUs;
            if (mediaUs >= tookUs * 0.8 && mediaUs <= tookUs * 1.25) {
                return true;
            }
            start(now);
            return false;
        }

        private void start(long now) {
            fromNs = now;
            fromUs = remuxer.streamedUs();
        }
    }

    private void closeQuietly(HlsRemuxer remuxer) {
        try {
            remuxer.close();
        } catch (IOException | RuntimeException ignored) {
            // The error being thrown wins.
        }
    }

    private byte[] initSection(Job job, HlsMediaPlaylist.InitSection init) throws IOException {
        Source source = job.source;
        synchronized (source.initLock) {
            return initSectionLocked(job, source, init);
        }
    }

    private byte[] initSectionLocked(Job job, Source source, HlsMediaPlaylist.InitSection init)
            throws IOException {
        HlsMediaPlaylist.Key key = init.isEncrypted() ? init.key : null;
        String id = init.id != null ? init.id : init.uri + "@" + init.offset + ":" + init.length;
        if (key != null) {
            id += "#" + key.uri + "#" + (key.iv != null ? Arrays.toString(key.iv) : init.sequence);
        }
        if (id.equals(source.lastInitKey) && source.lastInit != null) {
            return source.lastInit;
        }
        HttpUrl url = HttpUrl.parse(init.uri);
        if (url == null) {
            throw new IOException("bad init URL");
        }
        long offset = init.length >= 0 ? init.offset : (init.offset > 0 ? init.offset : -1);
        byte[] data = fetch(job, url, offset, init.length, maxSegmentBytes).bytes;
        if (key != null) {
            // RFC 8216 4.3.2.5: the key in force at the EXT-X-MAP tag; its
            // IV is required there, the sequence number is only a fallback.
            data = decrypt(job, data, key, init.sequence);
        }
        source.lastInitKey = id;
        source.lastInit = data;
        return data;
    }

    private byte[] decrypt(Job job, byte[] data, @Nullable HlsMediaPlaylist.Key key, long sequence)
            throws IOException {
        byte[] k = keyBytes(job, key);
        byte[] iv = key.iv != null ? key.iv : sequenceIv(sequence);
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(iv));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new DecryptException(e);
        }
    }

    /**
     * A SAMPLE-AES segment's key and IV, for the remuxer to decrypt its
     * samples; for ClearKey the keys of its KIDs, or null when the segment
     * needs none (a clear init).
     */
    @Nullable
    private SampleAes sampleAes(Job job, HlsMediaPlaylist.Segment seg, @Nullable byte[] init)
            throws IOException {
        if (seg.key.clearKey) {
            return clearKeySampleAes(job, seg, init);
        }
        byte[] k = keyBytes(job, seg.key);
        byte[] iv = seg.key.iv != null ? seg.key.iv : sequenceIv(seg.mediaSequence);
        return new SampleAes(k, iv);
    }

    /** ClearKey keys by KID (lowercase hex), for every lane of this download; "" = a raw key. */
    private final Map<String, byte[]> clearKeys = new HashMap<>();
    /** ClearKey keys the capture's page gave its player (KID hex to key); none asked for. */
    private volatile Map<String, byte[]> pageKeys = Collections.emptyMap();

    /** The keys the capture's page gave its player ({@link PageClearKeys}), KID hex to key hex. */
    public void setPageKeys(@Nullable Map<String, String> keys) {
        pageKeys = PageClearKeys.bytes(keys);
    }

    /** The KIDs the page gave keys for. */
    public Set<String> pageKids() {
        return pageKeys.keySet();
    }
    /** License requests made for KIDs met only in a sample (key rotation). */
    private int rotationFetches;
    /** The client for license requests: no redirects (a hop to another host is no answer). */
    @Nullable private OkHttpClient licenseClient;

    static final int MAX_ROTATION_FETCHES = 16;
    private static final MediaType JSON = MediaType.parse("application/json");

    private SampleAes clearKeySampleAes(Job job, HlsMediaPlaylist.Segment seg, @Nullable byte[] init)
            throws IOException {
        HlsMediaPlaylist.Key key = seg.key;
        // A DRM system's pssh beside the ClearKey one does not stop it: the
        // manifest chose ClearKey, and its key opens the track (the user's
        // call: "the key is open anyway").
        ClearKeys.InitInfo info = ClearKeys.inspect(init);
        if (init != null && info.schemes.isEmpty() && info.kids.isEmpty()) {
            return null; // a clear track: nothing to ask for
        }
        List<String> want = ClearKeys.union(key.kids, info.kids);
        Map<String, byte[]> keys = new LinkedHashMap<>();
        boolean allFromPage = !want.isEmpty();
        for (String kid : want) {
            byte[] k = pageKeys.get(kid);
            if (k != null) {
                keys.put(kid, k);
            } else {
                allFromPage = false;
            }
        }
        if (!allFromPage) {
            // The page gave none or not all: the license URL for the rest.
            synchronized (clearKeys) {
                keys.putAll(clearKeysLocked(job, key, want));
            }
        }
        byte[] iv = key.iv != null ? key.iv : sequenceIv(seg.mediaSequence);
        byte[] raw = keys.get("");
        if (raw == null && keys.size() == 1 && want.isEmpty()) {
            raw = keys.values().iterator().next();
        }
        SampleAes sa;
        if (raw != null) {
            sa = new SampleAes(raw, iv);
        } else if (keys.isEmpty() && want.isEmpty()) {
            throw new IOException("ClearKey: no KID named and no key given");
        } else {
            // A KID with no key in the answer is the remuxer's "encrypted,
            // no key": no file, as when nothing gives a key.
            sa = new SampleAes(keys, HlsMediaPlaylist.METHOD_CLEARKEY.equals(key.method) && isHttp(key.uri)
                    ? kid -> rotationKey(job, key, kid) : null);
        }
        return sa;
    }

    /** The keys of {@code want}, from the cache or one request for the missing ones. */
    private Map<String, byte[]> clearKeysLocked(Job job, HlsMediaPlaylist.Key key, List<String> want)
            throws IOException {
        String prefix = key.uri + "#";
        Map<String, byte[]> out = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        for (String kid : want) {
            byte[] k = clearKeys.get(prefix + kid);
            if (k != null) {
                out.put(kid, k);
            } else {
                missing.add(kid);
            }
        }
        byte[] raw = clearKeys.get(prefix);
        if (raw != null && missing.size() == want.size()) {
            out.put("", raw);
            return out;
        }
        if (!missing.isEmpty() || want.isEmpty()) {
            Map<String, byte[]> got = requestClearKeys(job, key, missing);
            for (Map.Entry<String, byte[]> e : got.entrySet()) {
                clearKeys.put(prefix + e.getKey(), e.getValue());
                if (e.getKey().isEmpty() || want.contains(e.getKey()) || want.isEmpty()) {
                    out.put(e.getKey(), e.getValue());
                }
            }
        }
        return out;
    }

    /** A KID met only in a sample: one more license request, bounded per download. */
    @Nullable
    private byte[] rotationKey(Job job, HlsMediaPlaylist.Key key, String kid) {
        synchronized (clearKeys) {
            byte[] k = clearKeys.get(key.uri + "#" + kid);
            if (k != null) {
                return k;
            }
            if (rotationFetches >= MAX_ROTATION_FETCHES) {
                return null;
            }
            rotationFetches++;
            try {
                Map<String, byte[]> got = requestClearKeys(job, key, Collections.singletonList(kid));
                for (Map.Entry<String, byte[]> e : got.entrySet()) {
                    clearKeys.put(key.uri + "#" + e.getKey(), e.getValue());
                }
                return got.get(kid);
            } catch (IOException e) {
                return null;
            }
        }
    }

    /**
     * Asks a ClearKey key URI for {@code kids}. A data: URI is read where it
     * is; DASH's license URL is POSTed the EME request; an HLS ClearKey URI
     * is fetched like an identity key (a raw key or a JWK set). Only the
     * KIDs asked for count.
     */
    private Map<String, byte[]> requestClearKeys(Job job, HlsMediaPlaylist.Key key, List<String> kids)
            throws IOException {
        byte[] inline = ClearKeys.dataUri(key.uri);
        if (inline != null) {
            return ClearKeys.keysFrom(inline, kids);
        }
        HttpUrl url = key.uri != null ? HttpUrl.parse(key.uri) : null;
        if (url == null) {
            throw new IOException("ClearKey: bad key URL");
        }
        if (!HlsMediaPlaylist.METHOD_CLEARKEY.equals(key.method)) {
            // HLS: the key itself, raw or as a JWK set.
            return ClearKeys.keysFrom(fetchKey(job, url, ClearKeys.MAX_ANSWER_BYTES).bytes, kids);
        }
        if (kids.isEmpty()) {
            throw new IOException("ClearKey: no KID to ask for");
        }
        HttpUrl source = key.source != null ? HttpUrl.parse(key.source) : null;
        refusePrivateAddress(url, source);
        LicensePost post = new LicensePost(licenseHeaders(url, source),
                ClearKeys.requestBody(kids).getBytes(StandardCharsets.UTF_8), licenseClient());
        byte[] answer = fetch(job, url, -1, -1, ClearKeys.MAX_ANSWER_BYTES, false, post).bytes;
        return ClearKeys.parseJwkSet(new String(answer, StandardCharsets.UTF_8), kids);
    }

    private synchronized OkHttpClient licenseClient() {
        if (licenseClient == null) {
            licenseClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build();
        }
        return licenseClient;
    }

    /**
     * The headers of a license request: the capture's own when the license
     * URL is the manifest's origin (scheme, host, port); to another origin
     * only User-Agent and Accept-Language, with the page's origin as Origin
     * and Referer, as a browser sends them, never a Cookie or Authorization.
     */
    private Headers licenseHeaders(HttpUrl url, @Nullable HttpUrl source) {
        return originHeaders(url, source).newBuilder().set("Content-Type", "application/json").build();
    }

    /**
     * The capture's headers when {@code url} is {@code source}'s origin; to
     * another origin only User-Agent and Accept-Language, with the page's
     * origin as Origin and Referer (a license server, an ad server).
     */
    private Headers originHeaders(HttpUrl url, @Nullable HttpUrl source) {
        Headers.Builder b = new Headers.Builder();
        boolean sameOrigin = source != null && source.scheme().equals(url.scheme())
                && source.host().equalsIgnoreCase(url.host()) && source.port() == url.port();
        if (sameOrigin) {
            b.addAll(SafeHeaders.ofWhole(headers));
        } else {
            Headers all = SafeHeaders.of(headers);
            for (String name : new String[]{"User-Agent", "Accept-Language"}) {
                String v = all.get(name);
                if (v != null) {
                    b.set(name, v);
                }
            }
            String page = all.get("Referer");
            HttpUrl pageUrl = page != null ? HttpUrl.parse(page) : source;
            if (pageUrl != null) {
                String origin = pageUrl.scheme() + "://" + pageUrl.host()
                        + (pageUrl.port() == HttpUrl.defaultPort(pageUrl.scheme()) ? "" : ":" + pageUrl.port());
                b.set("Origin", origin);
                b.set("Referer", origin + "/");
            }
        }
        return b.build();
    }

    /**
     * Remote Periods asked for by this download, by placeholder and URL (a
     * live reload asks again): the body, or the refusal (a link refused once
     * stays refused, or a break could be written twice: as its default
     * content, then as what a later answer held).
     */
    private final Map<String, Object> remotePeriods = new LinkedHashMap<String, Object>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
            return size() > 256;
        }
    };
    /** Transient failures per key: a link that keeps failing is refused. */
    private final Map<String, Integer> remoteFailures = new HashMap<>();
    /** Transient failures after which a link counts as refused (live: a slow ad server must not freeze the manifest). */
    static final int REMOTE_MAX_FAILURES = 3;
    @Nullable private OkHttpClient remoteClient;

    /**
     * Fetches the remote content of a DASH manifest's xlink Periods
     * ({@link DashManifest#parse(byte[], HttpUrl, DashManifest.RemoteLoader)}),
     * usually an ad server's: the capture's headers only to the manifest's
     * origin, no credentials on a redirect to another, no private address
     * unless the manifest is on one. A 4xx is {@link DashManifest.RemoteRefused}
     * (the placeholder's own content is used), remembered for the download;
     * a timeout or a 5xx after the retries is thrown, and the third one for a
     * link counts as refused.
     */
    public DashManifest.RemoteLoader remotePeriodLoader(HttpUrl manifest) {
        return new DashManifest.RemoteLoader() {
            @Override
            public Document cached(HttpUrl url, String slot) throws IOException {
                Object o;
                synchronized (remotePeriods) {
                    o = remotePeriods.get(slot + " " + url);
                }
                if (o instanceof DashManifest.RemoteRefused) {
                    throw (DashManifest.RemoteRefused) o;
                }
                return (Document) o;
            }

            @Override
            public Document fetch(HttpUrl url, String slot) throws IOException {
                String key = slot + " " + url;
                try {
                    Document d = fetchRemotePeriod(url, manifest);
                    remember(key, d);
                    return d;
                } catch (DashManifest.RemoteRefused e) {
                    remember(key, e);
                    throw e;
                } catch (InterruptedIOException e) {
                    throw e;
                } catch (IOException e) {
                    int n;
                    synchronized (remotePeriods) {
                        Integer was = remoteFailures.get(key);
                        n = (was != null ? was : 0) + 1;
                        remoteFailures.put(key, n);
                    }
                    if (n >= REMOTE_MAX_FAILURES) {
                        DashManifest.RemoteRefused r = new DashManifest.RemoteRefused(
                                "remote Period failed " + n + " times: " + e.getMessage());
                        remember(key, r);
                        throw r;
                    }
                    throw e;
                }
            }
        };
    }

    private void remember(String key, Object answer) {
        synchronized (remotePeriods) {
            remotePeriods.put(key, answer);
            remoteFailures.remove(key);
        }
    }

    private Document fetchRemotePeriod(HttpUrl url, HttpUrl manifest) throws IOException {
        if (isPrivate(client.dns(), url.host()) && !isPrivate(client.dns(), manifest.host())) {
            throw new DashManifest.RemoteRefused("remote Period on a private address");
        }
        Fetched f;
        try {
            f = fetch(new Job(null), url, -1, -1, DashManifest.MAX_REMOTE_BYTES, false,
                    new LicensePost(originHeaders(url, manifest), null, remoteClient(manifest)));
        } catch (HttpStatusException e) {
            if (e.code >= 400 && e.code < 500) {
                throw new DashManifest.RemoteRefused("remote Period: HTTP " + e.code);
            }
            throw e;
        } catch (TooLargeException e) {
            throw new DashManifest.RemoteRefused("remote Period too large");
        }
        return new Document(f.bytes, f.url, f.serverMs, f.atNanos);
    }

    private synchronized OkHttpClient remoteClient(HttpUrl manifest) {
        if (remoteClient == null) {
            Dns dns = client.dns();
            boolean manifestPrivate = isPrivate(dns, manifest.host());
            remoteClient = client.newBuilder().addNetworkInterceptor(chain -> {
                Request r = chain.request();
                HttpUrl first = chain.call().request().url();
                if (!sameOrigin(r.url(), first)) {
                    r = r.newBuilder().removeHeader("Cookie").removeHeader("Authorization").build();
                    if (!manifestPrivate && isPrivate(dns, r.url().host())) {
                        throw new DashManifest.RemoteRefused("remote Period redirected to a private address");
                    }
                }
                return chain.proceed(r);
            }).build();
        }
        return remoteClient;
    }

    private static boolean sameOrigin(HttpUrl a, HttpUrl b) {
        return a.scheme().equals(b.scheme()) && a.host().equalsIgnoreCase(b.host()) && a.port() == b.port();
    }

    /**
     * A license URL on a loopback, link-local or private address is refused
     * unless the manifest's own host is one: a manifest must not aim a
     * request at the phone or its network.
     */
    private void refusePrivateAddress(HttpUrl url, @Nullable HttpUrl source) throws IOException {
        if (!isPrivate(client.dns(), url.host())) {
            return;
        }
        if (source != null && isPrivate(client.dns(), source.host())) {
            return;
        }
        throw new IOException("ClearKey: license URL on a private address");
    }

    public static boolean isPrivate(Dns dns, String host) {
        if (host.equalsIgnoreCase("localhost") || host.toLowerCase(Locale.ROOT).endsWith(".localhost")) {
            return true;
        }
        List<InetAddress> addresses;
        try {
            addresses = dns.lookup(host);
        } catch (IOException e) {
            return false; // the request will fail on its own
        }
        for (InetAddress a : addresses) {
            byte[] b = a.getAddress();
            boolean ula = b.length == 16 && (b[0] & 0xFE) == 0xFC;
            if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                    || a.isAnyLocalAddress() || ula) {
                return true;
            }
        }
        return false;
    }

    private static boolean isHttp(@Nullable String uri) {
        return uri != null && (uri.startsWith("https://") || uri.startsWith("http://"));
    }

    /** A request of its own shape: a license POST (headers, JSON body, client), or with no body a GET. */
    static final class LicensePost {
        final Headers headers;
        @Nullable final byte[] body;
        final OkHttpClient client;

        LicensePost(Headers headers, @Nullable byte[] body, OkHttpClient client) {
            this.headers = headers;
            this.body = body;
            this.client = client;
        }
    }

    /** The key at {@code key}'s URI, fetched once per download (a single-use key is asked for once). */
    private byte[] keyBytes(Job job, @Nullable HlsMediaPlaylist.Key key) throws IOException {
        if (key == null || key.uri == null) {
            throw new IOException((key != null ? key.method : "AES-128") + " segment without a key URI");
        }
        byte[] k;
        Map<String, byte[]> keys = job.source.keys;
        synchronized (keys) {
            k = keys.get(key.uri);
            if (k == null) {
                byte[] inline = ClearKeys.dataUri(key.uri);
                if (inline != null) {
                    k = inline;
                } else {
                    HttpUrl url = HttpUrl.parse(key.uri);
                    if (url == null) {
                        throw new IOException("bad key URL");
                    }
                    k = fetchKey(job, url, key.clearKey ? ClearKeys.MAX_ANSWER_BYTES : 1024).bytes;
                }
                if (key.clearKey && k.length != 16) {
                    // ClearKey: a JWK set of one key is the segment's key.
                    Map<String, byte[]> set = ClearKeys.keysFrom(k, key.kids);
                    if (set.size() == 1) {
                        k = set.values().iterator().next();
                    }
                }
                if (k.length != 16) {
                    throw new IOException("AES key is " + k.length + " bytes, not 16");
                }
                keys.put(key.uri, k);
            }
        }
        return k;
    }

    /**
     * Swaps the key of {@code key}'s URI for the copy another reader fetched
     * first ({@link KeyCache}), once per URI. Whether it did.
     */
    private boolean useRecordedKey(Job job, @Nullable HlsMediaPlaylist.Key key) {
        if (key == null || key.uri == null) {
            return false;
        }
        Map<String, byte[]> keys = job.source.keys;
        synchronized (keys) {
            if (!job.source.recordedKeyTried.add(key.uri)) {
                return false;
            }
            byte[] current = keys.get(key.uri);
            byte[] other = current != null ? KeyCache.other(key.uri, current) : null;
            if (other == null) {
                return false;
            }
            keys.put(key.uri, other);
            return true;
        }
    }

    /** RFC 8216 5.2: the IV is the media sequence number as a 128-bit big-endian integer. */
    static byte[] sequenceIv(long sequence) {
        return ByteBuffer.allocate(16).putLong(0).putLong(sequence).array();
    }

    private static final class Fetched {
        final byte[] bytes;
        final HttpUrl url;
        long serverMs = -1;
        long atNanos;

        Fetched(byte[] bytes, HttpUrl url) {
            this.bytes = bytes;
            this.url = url;
        }
    }

    /**
     * When the server answered, on {@link System#nanoTime}: halfway through
     * the request's own round trip, counted back from when its headers
     * arrived ({@code headersNanos}). Never from before the call: a wait for
     * the host gate, DNS, TCP and TLS are not the server's time.
     */
    static long answeredAtNanos(Response r, long headersNanos) {
        long sent = r.sentRequestAtMillis();
        long received = r.receivedResponseAtMillis();
        if (sent <= 0 || received < sent) {
            return headersNanos;
        }
        return headersNanos - (received - sent) * 1_000_000L / 2;
    }

    /** A response's Date plus its Age (a cached copy is older than its Date), epoch ms, or -1. */
    static long serverTimeMs(@Nullable String date, @Nullable String age) {
        if (date == null) {
            return -1;
        }
        long ms;
        try {
            ms = ZonedDateTime.parse(date.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return -1;
        }
        if (age != null) {
            try {
                long a = Long.parseLong(age.trim());
                if (a > 0 && a < 86_400) {
                    ms += a * 1000;
                }
            } catch (NumberFormatException ignored) {
                // no Age
            }
        }
        return ms;
    }

    /**
     * GET with the capture's headers, a Range for a byte range, retries for
     * transient failures. {@code offset} -1 = no Range; {@code length} -1 =
     * to the end.
     */
    private Fetched fetch(Job job, HttpUrl url, long offset, long length, long max) throws IOException {
        return fetch(job, url, offset, length, max, false);
    }

    /**
     * {@link #fetch(Job, HttpUrl, long, long, long)}; with {@code sniffPlaylist}
     * a body that does not start as a playlist ends the read at its head
     * ({@link HeadOnly}), so a media file is not read for {@link #MAX_PLAYLIST_BYTES}.
     */
    private Fetched fetch(Job job, HttpUrl url, long offset, long length, long max,
                          boolean sniffPlaylist) throws IOException {
        return fetch(job, url, offset, length, max, sniffPlaylist, null, ranges);
    }

    /** A key: never asked for by Range, whatever the server's media needs. */
    private Fetched fetchKey(Job job, HttpUrl url, long max) throws IOException {
        return fetch(job, url, -1, -1, max, false, null, null);
    }

    /** With {@code post} a license request. */
    private Fetched fetch(Job job, HttpUrl url, long offset, long length, long max,
                          boolean sniffPlaylist, @Nullable LicensePost post) throws IOException {
        return fetch(job, url, offset, length, max, sniffPlaylist, post, null);
    }

    /** With {@code rules} a refusal may be asked about once more, the other way round ({@link RangeRules}). */
    private Fetched fetch(Job job, HttpUrl url, long offset, long length, long max, boolean sniffPlaylist,
                          @Nullable LicensePost post, @Nullable RangeRules rules) throws IOException {
        Source s = post == null ? job.source : null;
        byte[] whole = offset >= 0 && s != null ? s.whole(url.toString(), offset, length) : null;
        if (whole != null) {
            return new Fetched(slice(whole, offset, length), url);
        }
        Patience patience = job.outageMs >= 0
                ? Patience.live(committed, job.outageMs, job::halted)
                : new Patience(committed, job::halted);
        // A server that answers, but not what was asked: waiting changes nothing.
        Patience wrongAnswer = new Patience(false, job::halted);
        // The one more try, the other way round, and how the first was refused.
        boolean turned = false;
        boolean turnedRanged = false;
        HttpStatusException refused = null;
        while (true) {
            IOException last;
            long retryAfterMs = 0;
            if (job.halted()) {
                throw new InterruptedIOException("stopped");
            }
            Request.Builder rb = new Request.Builder().url(url)
                    .headers(post != null ? post.headers : SafeHeaders.ofWhole(headers))
                    .tag(EngineRequest.class, EngineRequest.INSTANCE);
            if (post != null && post.body != null) {
                rb.post(RequestBody.create(post.body, JSON));
            }
            // As the rules say (a whole file bare, a part by Range, or not), then the other way.
            boolean byRule = offset >= 0 ? rules == null || !rules.refusesRange(url)
                    : rules != null && rules.needsRange(url);
            boolean ranged = turned ? turnedRanged : byRule;
            if (ranged && offset >= 0) {
                String end = length >= 0 ? String.valueOf(offset + length - 1) : "";
                rb.header("Range", "bytes=" + offset + "-" + end);
            } else if (ranged) {
                rb.header("Range", "bytes=0-");
            }
            Call call = (post != null ? post.client : client).newCall(rb.build());
            job.call = call;
            running.add(job);
            if (job.halted()) {
                // stop() may have looked before the call was there.
                call.cancel();
            }
            HostGate gate = HostGate.of(url.host());
            // Let go before any wait for a retry.
            // A license request waits like a playlist, not a segment.
            try (Closeable inside = gate.enter(job instanceof Item && post == null, job::halted);
                 Response r = call.execute()) {
                long headersNanos = System.nanoTime();
                int code = r.code();
                if (code == 429 || code == 503) {
                    retryAfterMs = retryAfterMs(r.header("Retry-After"), System.currentTimeMillis());
                    if (s != null && s.live()) {
                        // Longer, and the segments are gone from the playlist.
                        retryAfterMs = Math.min(retryAfterMs, Math.max(1_000, s.targetUs / 1_000));
                    }
                    slowed.incrementAndGet();
                    gate.slowDown(retryAfterMs);
                }
                if (code == 425) {
                    // Too early: a live segment past the edge.
                    retryAfterMs = Math.max(TOO_EARLY_MS,
                            retryAfterMs(r.header("Retry-After"), System.currentTimeMillis()));
                }
                if (turned && refused != null && !(code == 429 || code >= 500)) {
                    boolean served = code >= 200 && code < 300;
                    if (turnedRanged) {
                        rules.ranged(url, served);
                    } else if (served && offset < 0) {
                        rules.servedBareToo(url);
                    }
                    if (!served) {
                        throw refused;
                    }
                    refused = null;
                }
                if (code == 429 || code == 425 || code >= 500) {
                    last = new IOException("HTTP " + code + " for " + url);
                } else if (code < 200 || code >= 300) {
                    refused = new HttpStatusException(code, url);
                    if (rules != null && !turned && (offset < 0
                            ? ranged ? rules.doubtsRange(url, code) : rules.askRanged(url, code)
                            : ranged && rules.askBare(url, r, offset))) {
                        turned = true;
                        turnedRanged = !ranged;
                        continue;
                    }
                    throw refused;
                } else {
                    ResponseBody body = r.body();
                    if (sniffPlaylist) {
                        // A radio stream (ICY) is classified from its first
                        // bytes: 256 KB of a 32 kbps stream is a minute.
                        byte[] head = notPlaylistHead(body.source(), isIcy(r) ? 1024 : FILE_HEAD_BYTES);
                        if (head != null) {
                            throw new HeadOnly(head, url, r);
                        }
                    }
                    long declared = body.contentLength();
                    if (declared > max) {
                        throw new TooLargeException(declared, url);
                    }
                    byte[] bytes = readCapped(body, max, url);
                    if (offset < 0 && code == 206 && HttpReader.rangeTotal(r.header("Content-Range")) > bytes.length) {
                        // Only a piece of it: read as a stream, piece by piece.
                        throw new TooLargeException(HttpReader.rangeTotal(r.header("Content-Range")), url);
                    }
                    if (offset >= 0 && code == 200) {
                        // Range ignored: cut the slice out of the whole
                        // resource, and keep it for the next ranges.
                        if (length >= 0 && offset + length > bytes.length) {
                            throw new WrongRangeException("resource shorter than its byte range");
                        }
                        if (turned) {
                            rules.servedBare(url);
                        }
                        if (s != null) {
                            s.keepWhole(url.toString(), bytes);
                        }
                        bytes = slice(bytes, offset, length);
                    } else if (offset >= 0 && code == 206 && rangeStart(r) >= 0
                            && rangeStart(r) != offset) {
                        throw new WrongRangeException("206 for another range: " + r.header("Content-Range"));
                    } else if (offset >= 0 && length >= 0 && bytes.length > length) {
                        bytes = Arrays.copyOf(bytes, (int) length);
                    } else if (offset >= 0 && length >= 0 && bytes.length < length
                            && rangeEnd(r) >= offset + length - 1) {
                        // The server promised the whole range and sent less.
                        throw new IOException("206 short: " + bytes.length + " of " + length);
                    }
                    Fetched f = new Fetched(bytes, r.request().url());
                    f.serverMs = serverTimeMs(r.header("Date"), r.header("Age"));
                    f.atNanos = answeredAtNanos(r, headersNanos);
                    return f;
                }
            } catch (HttpStatusException | TooLargeException | HeadOnly | DashManifest.RemoteRefused e) {
                throw e;
            } catch (WrongRangeException e) {
                wrongAnswer.failed(e);
                continue;
            } catch (IOException e) {
                if (job.halted()) {
                    throw new InterruptedIOException("stopped");
                }
                last = e;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                // OkHttp is Kotlin: an InterruptedException reaches here undeclared.
                if (job.halted()) {
                    throw new InterruptedIOException("stopped");
                }
                InterruptedIOException i = new InterruptedIOException("interrupted");
                i.initCause(e);
                throw i;
            } finally {
                running.remove(job);
                job.call = null;
            }
            patience.failed(last, retryAfterMs);
        }
    }

    /**
     * A Retry-After (RFC 9110 10.2.3: seconds, or an HTTP date) as ms from
     * {@code nowMs}, at most 30 s; 0 when absent, past or unreadable.
     */
    static long retryAfterMs(@Nullable String header, long nowMs) {
        if (header == null || header.trim().isEmpty()) {
            return 0;
        }
        String v = header.trim();
        long ms;
        try {
            ms = Long.parseLong(v) * 1000;
        } catch (NumberFormatException e) {
            try {
                ms = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - nowMs;
            } catch (DateTimeParseException e2) {
                return 0;
            }
        }
        return ms <= 0 ? 0 : Math.min(MAX_PAUSE_MS, ms);
    }

    /** Waits before retry {@code attempt} (1-based), checking {@code stopped} every 100 ms. */
    static void backoff(int attempt, BooleanSupplier stopped) throws IOException {
        backoff(attempt, stopped, 0);
    }

    /** As {@link #backoff(int, BooleanSupplier)}, waiting at least {@code minMs} (a Retry-After). */
    static void backoff(int attempt, BooleanSupplier stopped, long minMs) throws IOException {
        long until = System.currentTimeMillis() + Math.max(minMs, Math.min(
                Patience.maxBackoffMs, backoffBaseMs * (1L << Math.min(20, attempt - 1))));
        while (System.currentTimeMillis() < until) {
            if (stopped.getAsBoolean()) {
                throw new InterruptedIOException("stopped");
            }
            try {
                Thread.sleep(Math.min(100, Math.max(1, until - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted");
            }
        }
    }

    private static byte[] readCapped(ResponseBody body, long max, HttpUrl url) throws IOException {
        BufferedSource src = body.source();
        long declared = body.contentLength();
        if (declared >= 0) {
            // Straight into the array: a segment is not held twice on the way.
            byte[] bytes = new byte[(int) declared];
            src.readFully(bytes);
            return bytes;
        }
        Buffer buf = new Buffer();
        while (src.read(buf, 64 * 1024) != -1) {
            if (buf.size() > max) {
                throw new TooLargeException(buf.size(), url);
            }
        }
        return buf.readByteArray();
    }

    /** The last byte of a 206's Content-Range, or -1. */
    static long rangeEnd(Response r) {
        String cr = r.header("Content-Range");
        if (cr == null) {
            return -1;
        }
        int dash = cr.indexOf('-');
        int slash = cr.indexOf('/');
        if (dash < 0 || slash < dash) {
            return -1;
        }
        try {
            return Long.parseLong(cr.substring(dash + 1, slash).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The first byte of a 206's Content-Range, or -1. */
    static long rangeStart(Response r) {
        String cr = r.header("Content-Range");
        if (cr == null) {
            return -1;
        }
        int sp = cr.indexOf(' ');
        int dash = cr.indexOf('-');
        if (sp < 0 || dash < sp) {
            return -1;
        }
        try {
            return Long.parseLong(cr.substring(sp + 1, dash).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static byte[] slice(byte[] all, long offset, long length) throws IOException {
        if (offset > all.length) {
            throw new IOException("byte range past the resource");
        }
        int from = (int) offset;
        int to = length >= 0 ? (int) Math.min(all.length, offset + length) : all.length;
        return Arrays.copyOfRange(all, from, to);
    }

    /** The server's answer is not the byte range asked for. */
    private static final class WrongRangeException extends IOException {
        WrongRangeException(String message) {
            super(message);
        }
    }

    /**
     * The playlist is a master: {@link HlsMasterResolver} names the media
     * playlists it stands for (its text is {@link #lastPlaylistText}).
     */
    public static final class MasterPlaylistException extends HlsUnsupportedException {
        MasterPlaylistException() {
            super("master playlist");
        }
    }

    /** A live playlist could not be reloaded (past its retries) or no longer fits this path. */
    static final class LiveReloadException extends IOException {
        LiveReloadException(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** How much of a non-playlist body is kept for {@link MediaFileKind}: what {@link SegmentBytes} unwraps. */
    static final int FILE_HEAD_BYTES = SegmentBytes.MAX_PREFIX;

    /**
     * Null when the body starts as an HLS playlist (after a BOM and
     * whitespace), else its first {@link #FILE_HEAD_BYTES}, read through a
     * peek. A body of whitespace only counts as a playlist (the parser says
     * what is wrong with it).
     */
    @Nullable
    static byte[] notPlaylistHead(BufferedSource source, int headBytes) throws IOException {
        BufferedSource start = source.peek();
        start.request(1024);
        byte[] first = start.readByteArray(Math.min(1024, start.getBuffer().size()));
        int p = 0;
        if (first.length >= 3 && (first[0] & 0xFF) == 0xEF && (first[1] & 0xFF) == 0xBB
                && (first[2] & 0xFF) == 0xBF) {
            p = 3;
        }
        while (p < first.length && (first[p] == ' ' || first[p] == '\t' || first[p] == '\r' || first[p] == '\n')) {
            p++;
        }
        if (p >= first.length) {
            return null;
        }
        byte[] tag = "#EXTM3U".getBytes(StandardCharsets.US_ASCII);
        boolean playlist = first.length - p >= tag.length;
        for (int i = 0; playlist && i < tag.length; i++) {
            playlist = first[p + i] == tag[i];
        }
        if (playlist) {
            return null;
        }
        if (headBytes <= first.length) {
            return first;
        }
        BufferedSource head = source.peek();
        head.request(headBytes);
        return head.readByteArray(Math.min(headBytes, head.getBuffer().size()));
    }

    /** An internet radio answer (SHOUTcast/Icecast {@code icy-*} headers). */
    static boolean isIcy(Response r) {
        Headers h = r.headers();
        for (int i = 0; i < h.size(); i++) {
            if (h.name(i).toLowerCase(Locale.ROOT).startsWith("icy-")) {
                return true;
            }
        }
        return false;
    }

    /** Inside {@link #fetch}: the body is not a playlist; its head and the response's facts. */
    private static final class HeadOnly extends IOException {
        final byte[] head;
        final HttpUrl asked;
        final HttpUrl url;
        final Headers headers;
        final long contentLength;

        HeadOnly(byte[] head, HttpUrl asked, Response r) {
            super("not a playlist");
            this.head = head;
            this.asked = asked;
            this.url = r.request().url();
            this.headers = r.headers();
            this.contentLength = r.body().contentLength();
        }
    }

    /**
     * The URL serves no playlist: a media file or a DASH manifest
     * ({@link MediaFileKind}). Only its head was read; the caller asks for
     * the file again.
     */
    public static final class NotPlaylistException extends HlsUnsupportedException {
        /** The body's first bytes, at most {@link #FILE_HEAD_BYTES}. */
        public final byte[] head;
        /** The URL asked for (before redirects): the file's URL to download. */
        public final String askedUrl;
        /** The URL that answered (after redirects). */
        public final String url;
        /** The answer's headers (Content-Type, Content-Disposition, Location, icy-*). */
        public final Headers headers;
        /** Content-Length, -1 when not stated. */
        public final long contentLength;

        NotPlaylistException(HeadOnly h) {
            super(Kind.NOT_HLS, "not a playlist");
            this.head = h.head;
            this.askedUrl = h.asked.toString();
            this.url = h.url.toString();
            this.headers = h.headers;
            this.contentLength = h.contentLength;
        }
    }

    /** A response over the segment cap. */
    static final class TooLargeException extends IOException {
        TooLargeException(long size, HttpUrl url) {
            super("segment over " + maxSegmentBytes + " bytes (" + size + "): " + url);
        }
    }

    /** The AES padding did not check out: a wrong key, or bytes damaged on the way. */
    public static final class DecryptException extends IOException {
        DecryptException(Throwable cause) {
            super("AES-128 decrypt failed", cause);
        }
    }

    /** A refused request that a retry would not change. */
    public static class HttpStatusException extends IOException {
        public final int code;
        /** The URL that was refused. */
        public final String url;

        HttpStatusException(int code, HttpUrl url) {
            super("HTTP " + code + " for " + url);
            this.code = code;
            this.url = url.toString();
        }

        HttpStatusException(HttpStatusException e) {
            super(e.getMessage(), e);
            this.code = e.code;
            this.url = e.url;
        }
    }

    /**
     * A computed live DASH segment still not there after its wait: the
     * encoder stalled or the stream ended. Skipped like a gone segment, but
     * the recording ends on how long they have been missing
     * ({@link #liveEndMs}), not on three in a row.
     */
    static final class ComputedMissingException extends HttpStatusException {
        /** The missing segment's length. */
        final long durationUs;
        /** Its lane (a pair's audio is 1). */
        final int lane;

        ComputedMissingException(HttpStatusException e, long durationUs, int lane) {
            super(e);
            this.durationUs = durationUs;
            this.lane = lane;
        }
    }

    /**
     * {@link #fetchDocument(String)} that waits out an outage for at most
     * {@code outageMs} before it throws (a live manifest reload: the last
     * copy is read meanwhile).
     */
    public Document fetchDocument(String url, long outageMs) throws IOException {
        HttpUrl u = HttpUrl.parse(url);
        if (u == null) {
            throw new IOException("not an http(s) URL");
        }
        Job job = new Job(null);
        job.outageMs = outageMs;
        Fetched f = fetch(job, u, -1, -1, MAX_PLAYLIST_BYTES);
        return new Document(f.bytes, f.url, f.serverMs, f.atNanos);
    }
}
