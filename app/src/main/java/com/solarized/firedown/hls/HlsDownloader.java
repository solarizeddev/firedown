package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;

import com.solarized.firedown.okhttp.SafeHeaders;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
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
    /** Segments fetched at the same time, and fetched or being fetched ahead. Mutable for the harness. */
    static int PARALLEL = 3;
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
    /** Planned segments a live source keeps before it drops them. */
    static final int DROP_CONSUMED = 256;
    /** The longest a live segment is waited for: past it the server has dropped it. Mutable for the harness. */
    static long liveSegmentOutageMs = 30_000;
    /** Live segments the server refuses in a row (403, 404, 410) before the session counts as over. */
    static final int MAX_GONE_IN_A_ROW = 3;
    /** Live segments that fail in a row, for any reason, before the recording ends. */
    static final int MAX_FAILED_IN_A_ROW = 10;
    /** Backoff before retry n (1-based), ms. Mutable for the harness. */
    static long backoffBaseMs = 1000;

    private final OkHttpClient client;
    private final Map<String, String> headers;
    /** A sample has been written: an outage is waited out ({@link Patience}). */
    private volatile boolean committed;
    /** The server asked for fewer requests (429, 503): nothing is fetched ahead any more. */
    private volatile boolean crowded;

    @Nullable private File scratchDir;
    /** Whether {@link #load} takes a live playlist (for {@link #record}). */
    private boolean recordLive;
    /** The last playlist text {@link #load} read. */
    @Nullable private String lastText;
    @Nullable private Map<String, String> tags;
    private boolean indexWritten;

    private volatile boolean stopped;
    /** What is being fetched now, for {@link #stop} to cancel. */
    private final Set<Job> running = ConcurrentHashMap.newKeySet();

    public HlsDownloader(OkHttpClient client, Map<String, String> headers) {
        this.client = client;
        this.headers = headers;
    }

    /** Where the MP4 writer spills its sample index (an app cache dir); default the output's dir. */
    public void setScratchDir(@Nullable File dir) {
        scratchDir = dir;
    }

    /** The file's title and author (MediaTags), written into the moov; null for none. */
    public void setTags(@Nullable Map<String, String> tags) {
        this.tags = tags;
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

    /** Fetches a playlist's text, with the capture's headers and the usual retries. */
    public String fetchText(String playlistUrl) throws IOException {
        HttpUrl url = HttpUrl.parse(playlistUrl);
        if (url == null) {
            throw new IOException("not an http(s) URL");
        }
        return new String(fetch(new Job(null), url, -1, -1, MAX_PLAYLIST_BYTES).bytes,
                StandardCharsets.UTF_8);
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
    }

    /**
     * Fetches and checks the playlist. Throws {@link HlsUnsupportedException}
     * for a shape this path does not take.
     */
    public HlsMediaPlaylist load(String playlistUrl) throws IOException, HlsUnsupportedException {
        HttpUrl url = HttpUrl.parse(playlistUrl);
        if (url == null) {
            throw new HlsUnsupportedException("not an http(s) URL");
        }
        Fetched f = fetch(new Job(null), url, -1, -1, MAX_PLAYLIST_BYTES);
        String text = new String(f.bytes, StandardCharsets.UTF_8);
        lastText = text;
        HlsMediaPlaylist playlist;
        try {
            playlist = HlsMediaPlaylist.parse(text, f.url);
        } catch (IllegalArgumentException e) {
            throw new HlsUnsupportedException("not an HLS playlist: " + e.getMessage());
        }
        if (!playlist.master && !playlist.isFinished() && !recordLive) {
            throw new HlsUnsupportedException("live playlist");
        }
        checkShape(playlist);
        if (playlist.segments.isEmpty()) {
            throw new HlsUnsupportedException("no segments");
        }
        return playlist;
    }

    /** What this path does not take, in a playlist first loaded or reloaded. */
    static void checkShape(HlsMediaPlaylist playlist) throws HlsUnsupportedException {
        if (playlist.master) {
            throw new HlsUnsupportedException("master playlist");
        }
        if (playlist.iFramesOnly) {
            throw new HlsUnsupportedException("I-frame playlist");
        }
        for (HlsMediaPlaylist.Segment seg : playlist.segments) {
            if (seg.byteLength > maxSegmentBytes) {
                // Known now, not three hours in.
                throw new HlsUnsupportedException("byte range of " + seg.byteLength + " bytes");
            }
        }
        String method = playlist.unsupportedKeyMethod();
        if (method != null) {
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
     * Downloads a video playlist and an audio playlist (a master's
     * EXT-X-MEDIA audio) into one MP4. Both are {@link #load loaded} by the
     * caller. The one that is behind is read next, sequence by sequence, and
     * the sequences are paired by order.
     */
    public Result downloadPair(HlsMediaPlaylist video, HlsMediaPlaylist audio, File output,
                               @Nullable Listener listener) throws IOException, HlsUnsupportedException {
        checkPair(video, audio);
        return run(new Source[] {new Source(video), new Source(audio)}, output, listener);
    }

    /** Refuses two playlists that do not splice alike, or are not equally long. */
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
        final Object initLock = new Object();
        @Nullable String lastInitKey;
        @Nullable byte[] lastInit;
        /** A resource a server answered whole to a ranged request: the next ranges are cut from it. */
        @Nullable String wholeUri;
        @Nullable byte[] wholeBytes;
        /** The stream's TS segments are not whole packets on the server: no refetch for that. */
        volatile boolean oddLengthStream;
        /** The largest segment so far, to reckon with for the next ones. */
        volatile long largest;

        /** A live recording: the URL reloaded (as typed), null for a finished playlist. */
        @Nullable final HttpUrl liveUrl;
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
            this.playlist = playlist;
            this.liveUrl = url;
            finish(playlist, appendFrom(playlist, edge(playlist), false));
            if (sequences == 0) {
                sequences = 1;
            }
        }

        private static int edge(HlsMediaPlaylist p) {
            return Math.max(0, p.segments.size() - LIVE_EDGE_SEGMENTS);
        }

        static String key(HlsMediaPlaylist.Segment seg) {
            return seg.uri + "@" + seg.byteOffset;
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
                    return finish(p, appendFrom(p, edge(p), true));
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
                return finish(p, appendFrom(p, at + 1, false));
            }
            int start = 0;
            while (start < list.size() && seen.containsKey(key(list.get(start)))) {
                start++;
            }
            if (start >= list.size()) {
                return finish(p, 0);
            }
            HlsMediaPlaylist.Segment first = list.get(start);
            if (lastMediaSequence != Long.MIN_VALUE && first.mediaSequence > lastMediaSequence + 1) {
                missed += first.mediaSequence - lastMediaSequence - 1;
            }
            return finish(p, appendFrom(p, start, lastKey != null));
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
         * Appends {@code p}'s segments from {@code start}; the first starts a
         * new sequence when {@code split}, the others when the playlist's
         * discontinuity number changes.
         */
        private int appendFrom(HlsMediaPlaylist p, int start, boolean split) {
            List<HlsMediaPlaylist.Segment> list = p.segments;
            int added = 0;
            for (int i = start; i < list.size(); i++) {
                HlsMediaPlaylist.Segment seg = list.get(i);
                String key = key(seg);
                if (seen.containsKey(key)) {
                    continue;
                }
                boolean newSequence = i == start ? split
                        : seg.discontinuitySequence != list.get(i - 1).discontinuitySequence;
                int order = lastOrder < 0 ? 0 : lastOrder + (newSequence ? 1 : 0);
                segments.add(seg.rebased(liveEndUs, order));
                sequence.add(order);
                lastOrder = order;
                sequences = order + 1;
                liveEndUs += seg.durationUs;
                lastMediaSequence = seg.mediaSequence;
                lastKey = key;
                seen.put(key, Boolean.TRUE);
                added++;
            }
            return added;
        }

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
            return liveUrl != null;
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

        /**
         * Whether this source's next segment goes before the other's: the
         * earlier sequence first, then the source that has not begun it (the
         * remuxer places a sequence when it has seen both), then by time.
         */
        boolean before(Source o) {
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
            if (segment.init != null && source.live()) {
                try {
                    init = initSection(this, segment.init);
                } catch (InterruptedIOException e) {
                    throw e;
                } catch (IOException e) {
                    // The segments after it need it: never skipped.
                    throw new InitSectionException(e);
                }
            } else {
                init = segment.init != null ? initSection(this, segment.init) : null;
            }
            byte[] d = segment(this, segment);
            data = d;
            source.largest = Math.max(source.largest, d.length);
        }

        @Override
        public void run() {
            try {
                fetch();
                reserve(data.length);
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
     * Hands the download thread the segments in the file's order, and has the
     * next ones fetched while it writes: {@link #PARALLEL} at a time, up to
     * {@link #AHEAD} waiting, within {@link #aheadBudget} bytes over all
     * downloads together. In turn, a 4K download had
     * its connection idle half the time.
     *
     * <p>Nothing is fetched ahead before the first sample is written (FFmpeg
     * may still take the stream over), nor from a server that ignores Range
     * (the whole file would come once per request) or has asked for fewer
     * requests. An error waits for its segment's turn: all before it is
     * written first.
     */
    private final class Ahead {
        private final Source[] sources;
        private final ArrayDeque<Item> queue = new ArrayDeque<>();
        @Nullable private ExecutorService pool;
        private boolean outOfMemory;
        /** A live recording's reloads, or null. */
        @Nullable final LiveReload live;

        Ahead(Source[] sources) {
            this.sources = sources;
            live = sources.length == 1 && sources[0].live() ? new LiveReload(sources[0]) : null;
        }

        /** The next segment with its bytes, or null at the end. */
        @Nullable
        Item next() throws IOException {
            if (live != null && live.endReason == null && live.due()) {
                // On schedule even while the writer is behind: what the
                // reload lists is fetched ahead before it slides out.
                try {
                    live.reload();
                } catch (LiveReloadException e) {
                    // What is already listed is written first.
                    live.deferred = e;
                    live.endReason = e.getMessage();
                }
            }
            fill();
            Item item = queue.poll();
            if (item == null) {
                item = plan();
            }
            while (item == null && live != null && live.endReason == null && !stopped) {
                live.waitUntilDue();
                if (stopped) {
                    break;
                }
                live.reload();
                fill();
                item = queue.poll();
                if (item == null) {
                    item = plan();
                }
            }
            if (item == null) {
                if (live != null && live.deferred != null && !stopped) {
                    LiveReloadException e = live.deferred;
                    live.deferred = null;
                    throw e;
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
            while (committed && !stopped && !crowded && !outOfMemory && queue.size() < AHEAD) {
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
                    pool = Executors.newFixedThreadPool(PARALLEL, r -> {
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
            if (pair) {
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
            return Math.max(liveEndMs, 6 * targetMs());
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
                    return HlsMediaPlaylist.parse(new String(f.bytes, StandardCharsets.UTF_8), f.url);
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
    }

    private Result run(Source[] sources, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        indexWritten = false;
        committed = false;
        boolean pair = sources.length == 2;
        boolean live = !pair && sources[0].live();
        long durationUs = 0;
        if (!live) {
            for (Source s : sources) {
                durationUs = Math.max(durationUs, s.playlist.durationUs);
            }
        }
        File scratch = scratchDir != null ? scratchDir : output.getAbsoluteFile().getParentFile();
        Mp4FileWriter writer = new Mp4FileWriter(output, scratch, durationUs);
        writer.setTags(tags);
        HlsRemuxer remuxer = pair ? HlsRemuxer.pair(writer) : new HlsRemuxer(writer);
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
        Ahead ahead = new Ahead(sources);
        try {
            while (!stopped) {
                // From the first sample on, giving up costs the file.
                committed = remuxer.samplesWritten() > 0;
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
                    if (!stopped && remuxer.samplesWritten() == 0) {
                        // A single-use key (niconico): the capture's probe got
                        // the real one, this is the decoy. FFmpeg kept it.
                        throw new HlsUnsupportedException(e.getMessage());
                    }
                    if (live && endsRecording(remuxer, e)) {
                        liveError = e;
                        break;
                    }
                    throw e;
                } catch (IOException e) {
                    if (stopped) {
                        break;
                    }
                    if (live && skippable(e)) {
                        skipped++;
                        liveBump++;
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
                bytes += data.length;
                IOException fed = null;
                try {
                    if (pair) {
                        remuxer.feed(item.lane, data, init, item.order);
                    } else {
                        remuxer.feed(data, init, seg.discontinuitySequence + liveBump, seg.startUs);
                    }
                } catch (HlsUnsupportedException e) {
                    if (remuxer.samplesWritten() == 0) {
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
                    // first sample FFmpeg takes it, after it the download fails.
                    if (remuxer.samplesWritten() == 0) {
                        throw new HlsUnsupportedException("MP4 writer: " + e);
                    }
                    fed = new IOException("MP4 writer: " + e, e);
                }
                if (fed != null) {
                    if (live && endsRecording(remuxer, fed)) {
                        liveError = fed;
                        break;
                    }
                    throw fed;
                }
                goneInARow = 0;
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
                if (liveError != null) {
                    throw liveError;
                }
                throw new HlsUnsupportedException("no audio or video track");
            }
            if (listener != null) {
                listener.onFinishing();
            }
            remuxer.close();
            ok = true;
            Result result = new Result(stopped, remuxer.writtenEndUs(), remuxer.samplesWritten(),
                    remuxer.droppedSequences(), remuxer.pairJumps(), bytes,
                    waitNs / 1_000_000, (System.nanoTime() - startNs) / 1_000_000);
            if (live) {
                Source s = sources[0];
                result.liveError = liveError;
                result.liveEnd = stopped ? "stopped"
                        : liveError != null ? liveError.getMessage()
                        : ahead.live != null && ahead.live.endReason != null ? ahead.live.endReason
                        : "ended";
                result.liveSkipped = skipped;
                result.liveMissed = s.missed;
                result.liveRestarts = s.restarts;
            }
            return result;
        } catch (HlsUnsupportedException e) {
            remuxer.abandon();
            ok = true;
            if (!output.delete() && output.exists()) {
                throw new IOException("cannot delete " + output, e);
            }
            throw e;
        } finally {
            ahead.close();
            if (!ok) {
                closeQuietly(remuxer);
            }
            indexWritten = remuxer.indexWritten();
            committed = false;
        }
    }

    /**
     * A live segment that can be left out: the server dropped it (403, 404,
     * 410) or it kept failing past its short patience. Not a reload, an
     * init section the next segments need, or a stop.
     */
    private static boolean skippable(IOException e) {
        return !(e instanceof LiveReloadException) && !(e instanceof InitSectionException)
                && !(e instanceof InterruptedIOException) && !(e instanceof TooLargeException)
                && !(e instanceof DecryptException);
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
                    if (attempt >= MAX_ATTEMPTS) {
                        throw e;
                    }
                    source.forgetWhole(seg.uri);
                    backoff(attempt, job::halted);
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
        String id = init.uri + "@" + init.offset + ":" + init.length;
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
        if (key == null || key.uri == null) {
            throw new IOException("AES-128 segment without a key URI");
        }
        byte[] k;
        Map<String, byte[]> keys = job.source.keys;
        synchronized (keys) {
            k = keys.get(key.uri);
            if (k == null) {
                HttpUrl url = HttpUrl.parse(key.uri);
                if (url == null) {
                    throw new IOException("bad key URL");
                }
                k = fetch(job, url, -1, -1, 1024).bytes;
                if (k.length != 16) {
                    throw new IOException("AES key is " + k.length + " bytes, not 16");
                }
                keys.put(key.uri, k);
            }
        }
        byte[] iv = key.iv != null ? key.iv : sequenceIv(sequence);
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(iv));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new DecryptException(e);
        }
    }

    /** RFC 8216 5.2: the IV is the media sequence number as a 128-bit big-endian integer. */
    static byte[] sequenceIv(long sequence) {
        return ByteBuffer.allocate(16).putLong(0).putLong(sequence).array();
    }

    private static final class Fetched {
        final byte[] bytes;
        final HttpUrl url;

        Fetched(byte[] bytes, HttpUrl url) {
            this.bytes = bytes;
            this.url = url;
        }
    }

    /**
     * GET with the capture's headers, a Range for a byte range, retries for
     * transient failures. {@code offset} -1 = no Range; {@code length} -1 =
     * to the end.
     */
    private Fetched fetch(Job job, HttpUrl url, long offset, long length, long max) throws IOException {
        Source s = job.source;
        byte[] whole = offset >= 0 && s != null ? s.whole(url.toString(), offset, length) : null;
        if (whole != null) {
            return new Fetched(slice(whole, offset, length), url);
        }
        Patience patience = job.outageMs >= 0
                ? new Patience(committed, job.outageMs, job::halted)
                : new Patience(committed, job::halted);
        // A server that answers, but not what was asked: waiting changes nothing.
        Patience wrongAnswer = new Patience(false, job::halted);
        while (true) {
            IOException last;
            if (job.halted()) {
                throw new InterruptedIOException("stopped");
            }
            Request.Builder rb = new Request.Builder().url(url).headers(SafeHeaders.of(headers));
            if (offset >= 0) {
                String end = length >= 0 ? String.valueOf(offset + length - 1) : "";
                rb.header("Range", "bytes=" + offset + "-" + end);
            }
            Call call = client.newCall(rb.build());
            job.call = call;
            running.add(job);
            if (job.halted()) {
                // stop() may have looked before the call was there.
                call.cancel();
            }
            try (Response r = call.execute()) {
                int code = r.code();
                if (code == 429 || code == 503) {
                    crowded = true;
                }
                if (code == 429 || code >= 500) {
                    last = new IOException("HTTP " + code + " for " + url);
                } else if (code < 200 || code >= 300) {
                    throw new HttpStatusException(code, url);
                } else {
                    ResponseBody body = r.body();
                    long declared = body.contentLength();
                    if (declared > max) {
                        throw new TooLargeException(declared, url);
                    }
                    byte[] bytes = readCapped(body, max, url);
                    if (offset >= 0 && code == 200) {
                        // Range ignored: cut the slice out of the whole
                        // resource, and keep it for the next ranges.
                        if (length >= 0 && offset + length > bytes.length) {
                            throw new WrongRangeException("resource shorter than its byte range");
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
                    return new Fetched(bytes, r.request().url());
                }
            } catch (HttpStatusException | TooLargeException e) {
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
            patience.failed(last);
        }
    }

    /** Waits before retry {@code attempt} (1-based), checking {@code stopped} every 100 ms. */
    static void backoff(int attempt, BooleanSupplier stopped) throws IOException {
        long until = System.currentTimeMillis() + Math.min(
                Patience.maxBackoffMs, backoffBaseMs * (1L << Math.min(20, attempt - 1)));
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

    /** A live playlist could not be reloaded (past its retries) or no longer fits this path. */
    static final class LiveReloadException extends IOException {
        LiveReloadException(String message, @Nullable Throwable cause) {
            super(message, cause);
        }
    }

    /** A live segment's init section could not be had. */
    static final class InitSectionException extends IOException {
        InitSectionException(IOException cause) {
            super("init section: " + cause.getMessage(), cause);
        }
    }

    /** A response over the segment cap. */
    static final class TooLargeException extends IOException {
        TooLargeException(long size, HttpUrl url) {
            super("segment over " + maxSegmentBytes + " bytes (" + size + "): " + url);
        }
    }

    /** The AES padding did not check out: a wrong key, or bytes damaged on the way. */
    static final class DecryptException extends IOException {
        DecryptException(Throwable cause) {
            super("AES-128 decrypt failed", cause);
        }
    }

    /** A refused request that a retry would not change. */
    public static final class HttpStatusException extends IOException {
        public final int code;

        HttpStatusException(int code, HttpUrl url) {
            super("HTTP " + code + " for " + url);
            this.code = code;
        }
    }
}
