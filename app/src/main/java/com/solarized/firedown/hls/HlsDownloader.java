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
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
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
 * Downloads a finished (VOD) HLS media playlist into one MP4 with no FFmpeg:
 * the playlist and every segment come over the app's OkHttp client with the
 * capture's headers, AES-128 segments are decrypted with javax.crypto, and
 * {@link HlsRemuxer} writes the MP4 through Media3's extractors and muxer.
 *
 * <p>What it refuses, before writing anything, with
 * {@link HlsUnsupportedException}: a master playlist, a live playlist, a key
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

        Result(boolean stopped, long durationUs, long samples, int droppedSequences, int pairJumps) {
            this.pairJumps = pairJumps;
            this.stopped = stopped;
            this.durationUs = durationUs;
            this.samples = samples;
            this.droppedSequences = droppedSequences;
        }
    }

    static final int MAX_ATTEMPTS = Patience.MAX_ATTEMPTS;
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
    /** Backoff before retry n (1-based), ms. Mutable for the harness. */
    static long backoffBaseMs = 1000;

    private final OkHttpClient client;
    private final Map<String, String> headers;
    /** The playlist being read from; null while a playlist itself is loaded. */
    @Nullable private Source source;
    /** A sample has been written: an outage is waited out ({@link Patience}). */
    private boolean committed;

    @Nullable private File scratchDir;
    @Nullable private Map<String, String> tags;
    private boolean indexWritten;

    private volatile boolean stopped;
    @Nullable private volatile Call currentCall;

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

    /** Whether the last download closed its file with the index written (it plays). */
    public boolean indexWritten() {
        return indexWritten;
    }

    /** Stops the download: the current request is cancelled, and what was written is kept. */
    public void stop() {
        stopped = true;
        Call c = currentCall;
        if (c != null) {
            c.cancel();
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
        Fetched f = fetch(url, -1, -1, MAX_PLAYLIST_BYTES);
        String text = new String(f.bytes, StandardCharsets.UTF_8);
        HlsMediaPlaylist playlist;
        try {
            playlist = HlsMediaPlaylist.parse(text, f.url);
        } catch (IllegalArgumentException e) {
            throw new HlsUnsupportedException("not an HLS playlist: " + e.getMessage());
        }
        if (playlist.master) {
            throw new HlsUnsupportedException("master playlist");
        }
        if (!playlist.isFinished()) {
            throw new HlsUnsupportedException("live playlist");
        }
        if (playlist.iFramesOnly) {
            throw new HlsUnsupportedException("I-frame playlist");
        }
        if (playlist.segments.isEmpty()) {
            throw new HlsUnsupportedException("no segments");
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
        return playlist;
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

    /** One playlist on its way into the file, with what only its own requests share. */
    private static final class Source {
        final HlsMediaPlaylist playlist;
        /** Each segment's sequence by order, 0, 1, 2, whatever number the playlist starts at. */
        final int[] sequence;
        final int sequences;
        int next;
        /** The last sequence a segment of was fed. */
        int fed = -1;
        final Map<String, byte[]> keys = new HashMap<>();
        @Nullable String lastInitKey;
        @Nullable byte[] lastInit;
        /** A resource a server answered whole to a ranged request: the next ranges are cut from it. */
        @Nullable String wholeUri;
        @Nullable byte[] wholeBytes;
        /** The stream's TS segments are not whole packets on the server: no refetch for that. */
        boolean oddLengthStream;

        Source(HlsMediaPlaylist playlist) {
            this.playlist = playlist;
            int n = playlist.segments.size();
            sequence = new int[n];
            int order = -1;
            int last = 0;
            for (int i = 0; i < n; i++) {
                int d = playlist.segments.get(i).discontinuitySequence;
                if (i == 0 || d != last) {
                    order++;
                    last = d;
                }
                sequence[i] = order;
            }
            sequences = order + 1;
        }

        /** Moves past gap segments. RFC 8216 4.4.4.7: a gap segment must not be loaded. */
        boolean ended() {
            while (next < sequence.length && playlist.segments.get(next).gap) {
                next++;
            }
            return next >= sequence.length;
        }

        int nextSequence() {
            return sequence[next];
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
            return playlist.segments.get(next).startUs <= o.playlist.segments.get(o.next).startUs;
        }
    }

    private Result run(Source[] sources, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        indexWritten = false;
        committed = false;
        boolean pair = sources.length == 2;
        long durationUs = 0;
        for (Source s : sources) {
            durationUs = Math.max(durationUs, s.playlist.durationUs);
        }
        File scratch = scratchDir != null ? scratchDir : output.getAbsoluteFile().getParentFile();
        Mp4FileWriter writer = new Mp4FileWriter(output, scratch, durationUs);
        writer.setTags(tags);
        HlsRemuxer remuxer = pair ? HlsRemuxer.pair(writer) : new HlsRemuxer(writer);
        long bytes = 0;
        long doneUs = 0;
        boolean ok = false;
        try {
            while (!stopped) {
                int lane = 0;
                if (sources[0].ended()) {
                    lane = pair ? 1 : 0;
                } else if (pair && !sources[1].ended() && sources[1].before(sources[0])) {
                    lane = 1;
                }
                source = sources[lane];
                if (source.ended()) {
                    break;
                }
                int order = source.nextSequence();
                if (pair) {
                    Source other = sources[1 - lane];
                    if (other.fed != order && (other.ended() || other.nextSequence() > order)) {
                        remuxer.absent(1 - lane, order);
                    }
                }
                HlsMediaPlaylist.Segment seg = source.playlist.segments.get(source.next);
                // From the first sample on, giving up costs the file.
                committed = remuxer.samplesWritten() > 0;
                byte[] init;
                byte[] data;
                try {
                    init = seg.init != null ? initSection(seg.init) : null;
                    data = segment(seg);
                } catch (TooLargeException e) {
                    if (remuxer.samplesWritten() == 0) {
                        throw new HlsUnsupportedException(e.getMessage());
                    }
                    throw e;
                } catch (DecryptException e) {
                    if (!stopped && remuxer.samplesWritten() == 0) {
                        // A single-use key (niconico): the capture's probe got
                        // the real one, this is the decoy. FFmpeg kept it.
                        throw new HlsUnsupportedException(e.getMessage());
                    }
                    throw e;
                } catch (IOException e) {
                    if (stopped) {
                        break;
                    }
                    throw e;
                } catch (OutOfMemoryError e) {
                    if (remuxer.samplesWritten() == 0) {
                        throw new HlsUnsupportedException("out of memory reading a segment");
                    }
                    throw new IOException("out of memory reading a segment", e);
                }
                bytes += data.length;
                try {
                    if (pair) {
                        remuxer.feed(lane, data, init, order);
                    } else {
                        remuxer.feed(data, init, seg.discontinuitySequence, seg.startUs);
                    }
                } catch (HlsUnsupportedException e) {
                    if (remuxer.samplesWritten() > 0) {
                        // Committed: half a file in Java and the rest in FFmpeg
                        // would be two different files.
                        throw new IOException("unsupported after start: " + e.getMessage(), e);
                    }
                    throw e;
                } catch (IOException e) {
                    if (stopped) {
                        // Finish's interrupt surfaced in the extractor or a
                        // write: a stop, and what was written is kept.
                        break;
                    }
                    throw e;
                } catch (OutOfMemoryError | RuntimeException e) {
                    // A codec box Media3 cannot build, or memory: before the
                    // first sample FFmpeg takes it, after it the download fails.
                    if (remuxer.samplesWritten() == 0) {
                        throw new HlsUnsupportedException("MP4 writer: " + e);
                    }
                    throw new IOException("MP4 writer: " + e, e);
                }
                source.next++;
                source.fed = order;
                doneUs = Math.max(doneUs, seg.startUs + seg.durationUs);
                if (listener != null) {
                    listener.onProgress(doneUs, durationUs, bytes);
                }
            }
            if (stopped) {
                // The interrupt that came with the stop is ours; the index
                // still has to be written.
                Thread.interrupted();
            }
            if (remuxer.samplesWritten() == 0 && !stopped) {
                throw new HlsUnsupportedException("no audio or video track");
            }
            if (listener != null) {
                listener.onFinishing();
            }
            remuxer.close();
            ok = true;
            return new Result(stopped, remuxer.writtenEndUs(), remuxer.samplesWritten(),
                    remuxer.droppedSequences(), remuxer.pairJumps());
        } catch (HlsUnsupportedException e) {
            remuxer.abandon();
            ok = true;
            if (!output.delete() && output.exists()) {
                throw new IOException("cannot delete " + output, e);
            }
            throw e;
        } finally {
            if (!ok) {
                closeQuietly(remuxer);
            }
            indexWritten = remuxer.indexWritten();
            // Nothing of this download stays in memory with the object.
            source = null;
            committed = false;
        }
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
    private byte[] segment(HlsMediaPlaylist.Segment seg) throws IOException {
        HttpUrl url = HttpUrl.parse(seg.uri);
        if (url == null) {
            throw new IOException("bad segment URL");
        }
        int lastLength = -1;
        for (int attempt = 1; ; attempt++) {
            byte[] raw = fetch(url, seg.byteOffset, seg.byteLength, maxSegmentBytes).bytes;
            byte[] data = raw;
            if (seg.isEncrypted()) {
                try {
                    data = decrypt(raw, seg.key, seg.mediaSequence);
                } catch (DecryptException e) {
                    if (attempt >= MAX_ATTEMPTS) {
                        throw e;
                    }
                    forgetWhole(seg.uri);
                    sleepBackoff(attempt);
                    continue;
                }
            }
            if (attempt < MAX_ATTEMPTS && !source.oddLengthStream && raw.length != lastLength
                    && SegmentBytes.truncated(data)) {
                lastLength = raw.length;
                forgetWhole(seg.uri);
                sleepBackoff(attempt);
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

    private void forgetWhole(String uri) {
        if (uri.equals(source.wholeUri)) {
            source.wholeUri = null;
            source.wholeBytes = null;
        }
    }

    private void closeQuietly(HlsRemuxer remuxer) {
        try {
            remuxer.close();
        } catch (IOException | RuntimeException ignored) {
            // The error being thrown wins.
        }
    }

    private byte[] initSection(HlsMediaPlaylist.InitSection init) throws IOException {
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
        byte[] data = fetch(url, offset, init.length, maxSegmentBytes).bytes;
        if (key != null) {
            // RFC 8216 4.3.2.5: the key in force at the EXT-X-MAP tag; its
            // IV is required there, the sequence number is only a fallback.
            data = decrypt(data, key, init.sequence);
        }
        source.lastInitKey = id;
        source.lastInit = data;
        return data;
    }

    private byte[] decrypt(byte[] data, @Nullable HlsMediaPlaylist.Key key, long sequence)
            throws IOException {
        if (key == null || key.uri == null) {
            throw new IOException("AES-128 segment without a key URI");
        }
        byte[] k = source.keys.get(key.uri);
        if (k == null) {
            HttpUrl url = HttpUrl.parse(key.uri);
            if (url == null) {
                throw new IOException("bad key URL");
            }
            k = fetch(url, -1, -1, 1024).bytes;
            if (k.length != 16) {
                throw new IOException("AES key is " + k.length + " bytes, not 16");
            }
            source.keys.put(key.uri, k);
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
    private Fetched fetch(HttpUrl url, long offset, long length, long max) throws IOException {
        Source s = source;
        if (offset >= 0 && s != null && s.wholeBytes != null && url.toString().equals(s.wholeUri)
                && (length < 0 || offset + length <= s.wholeBytes.length)) {
            return new Fetched(slice(s.wholeBytes, offset, length), url);
        }
        Patience patience = new Patience(committed, () -> stopped);
        // A server that answers, but not what was asked: waiting changes nothing.
        Patience wrongAnswer = new Patience(false, () -> stopped);
        while (true) {
            IOException last;
            if (stopped) {
                throw new InterruptedIOException("stopped");
            }
            Request.Builder rb = new Request.Builder().url(url).headers(SafeHeaders.of(headers));
            if (offset >= 0) {
                String end = length >= 0 ? String.valueOf(offset + length - 1) : "";
                rb.header("Range", "bytes=" + offset + "-" + end);
            }
            Call call = client.newCall(rb.build());
            currentCall = call;
            if (stopped) {
                // stop() may have read currentCall before it was set.
                call.cancel();
            }
            try (Response r = call.execute()) {
                int code = r.code();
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
                            s.wholeUri = url.toString();
                            s.wholeBytes = bytes;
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
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                last = e;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                // OkHttp is Kotlin: an InterruptedException reaches here undeclared.
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                InterruptedIOException i = new InterruptedIOException("interrupted");
                i.initCause(e);
                throw i;
            } finally {
                currentCall = null;
            }
            patience.failed(last);
        }
    }

    private void sleepBackoff(int attempt) throws IOException {
        backoff(attempt, () -> stopped);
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
