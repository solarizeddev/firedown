package com.solarized.firedown.hls;

import android.util.SparseArray;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ConstantBitrateSeekMap;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.amr.AmrExtractor;
import androidx.media3.extractor.avi.AviExtractor;
import androidx.media3.extractor.flac.FlacExtractor;
import androidx.media3.extractor.flv.FlvExtractor;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.mp3.Mp3Extractor;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.ogg.OggExtractor;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.Ac3Extractor;
import androidx.media3.extractor.ts.Ac4Extractor;
import androidx.media3.extractor.ts.AdtsExtractor;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.PsExtractor;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.extractor.ts.TsPayloadReader;
import androidx.media3.extractor.wav.WavExtractor;

import com.google.common.collect.ImmutableList;
import com.solarized.firedown.utils.CredentialHeaders;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/**
 * A media file's facts without FFmpeg: what the native metadata reader told
 * the capture code (format, duration, streams, codecs, sizes, a picture's
 * dHash), read with the headers only.
 *
 * <p>The head is sniffed first: an HLS playlist (a master is handed back as
 * text; a media playlist is read with its first segment), a DASH manifest
 * (left to FFmpeg, whose download it is), a WebVTT or SRT file, a picture
 * ({@link ImageHeaders}, and its dHash from the {@link PixelDecoder}), else a
 * container one of Media3's extractors recognizes. The extractor is driven
 * until it has named its tracks, given each a format and said how long the
 * file is; its seeks (an MP4's moov at the end, a TS file's last PCR, an
 * Ogg file's last page) become ranged requests. A byte budget and a deadline
 * bound a file that never says.
 *
 * <p>Names are FFmpeg's ({@link CodecNames}, the demuxer names below), so
 * the code written against FFmpeg's answers reads these unchanged. Stream
 * numbers are never given: the native downloader picks its own.
 */
@OptIn(markerClass = UnstableApi.class)
public final class MediaProbe {

    /** A picture decoder for the dHash (BitmapFactory on the phone). */
    public interface PixelDecoder {
        /**
         * The picture's pixels, decoded no smaller than {@code minWidth} x
         * {@code minHeight} where the picture is that large, or null.
         */
        @Nullable
        Pixels decode(byte[] data, int length, int width, int height, int minWidth, int minHeight);
    }

    public static final class Pixels {
        public final int[] argb;
        public final int width;
        public final int height;

        public Pixels(int[] argb, int width, int height) {
            this.argb = argb;
            this.width = width;
            this.height = height;
        }
    }

    /** A DASH manifest with nothing to read: broken, empty, or protected tracks only. */
    public static final class DashException extends IOException {
        DashException() {
            super("DASH manifest");
        }
    }

    /** Bytes sniffed before deciding what the file is. */
    static int headBytes = 64 << 10;
    /** A picture larger than this gets no dHash. */
    static int imageMaxBytes = 8 << 20;
    /** How far into a large picture its header is looked for. */
    static final int IMAGE_HEADER_MAX_BYTES = 1 << 20;
    /** Bytes an extractor may read before the probe settles for what it has. */
    static long avBudget = 5L << 20;
    /** A TS file whose video has not shown its format yet (its SPS) may read this far. */
    static long tsVideoBudget = 10L << 20;
    /** An MP4's moov is read whole, as FFmpeg does; a long film's is several MB. */
    static long mp4Budget = 40L << 20;
    /** A probe gives up after this long. */
    public static long deadlineMs = 30_000;
    /** A playlist larger than this is not read. */
    static int playlistMaxBytes = 16 << 20;
    /** Bytes of a segment read for its tracks. */
    static int segmentHeadBytes = 1 << 20;
    /** A forward seek shorter than this is read through, not a new request. */
    static final long SKIP_LIMIT = 1L << 20;
    /**
     * A server that ignores Range is read through at most this far to reach an
     * offset (a moov at the end of a file up to the moov budget; FFmpeg reads
     * through any length).
     */
    public static long maxRangeSkip = 40L << 20;
    /** New positions an extractor may open (its seeks) before the probe settles. */
    static int maxOpens = 12;
    /** New positions the fragment walk may open over HTTP. */
    static int fragmentOpens = 6;
    /** The live segment probed is this many from the playlist's end (FFmpeg's live start). */
    static final int LIVE_EDGE_SEGMENTS = 3;
    /** A progressive file's keyframe is looked for this far in (past a fade-in), or a tenth of it. */
    static final long FILE_FRAME_US = 3_000_000L;
    /** A VOD playlist's keyframe comes from the segment holding this time, or a tenth of it. */
    static final long PLAYLIST_FRAME_US = 10_000_000L;
    /** A keyframe larger than this is not kept (no picture of a tile needs it). */
    static final int KEYFRAME_MAX_BYTES = 4 << 20;
    /** Seeks a segment held in memory may ask for before its read is given up. */
    private static final int MAX_SEGMENT_SEEKS = 4;
    /** The dHash's picture is decoded at about this multiple of its 9x8 grid. */
    static final int HASH_DECODE_MIN_W = 72;
    static final int HASH_DECODE_MIN_H = 64;

    private final RangeRules ranges = new RangeRules();
    private final OkHttpClient client;
    private final Map<String, String> headers;
    @Nullable private PixelDecoder pixels;
    private volatile boolean stopped;
    @Nullable private volatile TrackBytes active;
    /** {@link System#nanoTime()} past which the probe stops reading. */
    private long deadline;
    /** A pair shares one deadline: the second file's probe keeps the first's. */
    private boolean keepDeadline;
    /** Bytes a keyframe may cost (a segment head; four of it for a file); 0: none wanted. */
    private int keyframeBytes;
    private static final List<String> FRAGMENT_BOXES = Arrays.asList("styp", "moof", "sidx", "emsg", "prft");
    /** Whether an AES-128 key may be fetched; else only {@link KeyCache}'s. */
    private boolean fetchKeys = true;
    /** As {@link #fetchKeys}, for a key only the keyframe needs: said by {@link #setFetchKeys} alone. */
    private boolean fetchFrameKeys;
    private Map<String, byte[]> pageKeys = Collections.emptyMap();
    /** Whether bytes may be read for the keyframe alone (else only from what the facts read). */
    private boolean keyframeExtraReads = true;
    /** A read for the keyframe alone was made (kept when the probe then fails). */
    private volatile boolean keyframeExtraSpent;
    /** Where a file's keyframe is wanted (a Regenerate's position); 0: the default. */
    private long keyframeAtUs;
    /** How many places gave one flat colour (a slate, a film that opens dark): each step is further in. */
    private int keyframeStep;
    /** Times the default place, by step. */
    private static final int[] STEP_TIMES = {1, 4, 20};
    /** And at most this many tenths of a known length. */
    private static final int[] STEP_TENTHS = {1, 4, 5};
    /** And at least this many: a film's first minute is logos, a tenth in is a scene. */
    private static final int[] STEP_FROM_TENTHS = {0, 1, 3};
    /** The last step there is. */
    public static final int LAST_KEYFRAME_STEP = 2;
    /** Why the last probe stopped reading: complete, budget, eof, deadline. */
    private String stopReason = "";
    private static final String BUDGET = "budget";
    private static final String RANGE_IGNORED = "range ignored";

    public MediaProbe(OkHttpClient client, Map<String, String> headers) {
        // No single request may outlive the probe's own deadline.
        this.client = client.newBuilder().callTimeout(deadlineMs, TimeUnit.MILLISECONDS).build();
        this.headers = headers;
    }

    public void setPixelDecoder(@Nullable PixelDecoder decoder) {
        pixels = decoder;
    }

    /**
     * Also hand over one video keyframe ({@link ProbeResult#keyframe}) for a
     * thumbnail: from a playlist's segment (10 s in, or a tenth, the live
     * edge when live), else from the file (3 s in, or a tenth), reading at
     * most {@code maxBytes} of a segment and four times that of a file. A
     * SAMPLE-AES or DRM stream gives none.
     */
    public void setWantKeyframe(int maxBytes) {
        keyframeBytes = Math.max(0, maxBytes);
    }

    /**
     * Whether the keyframe may cost reads of its own: an fMP4 playlist's
     * segment head, an MP4's sample tables, a file read to its frame. Off,
     * only a keyframe from the bytes the facts read anyway is taken (a TS
     * playlist's segment). {@link ProbeResult#keyframeExtra} says whether
     * such a read was made.
     */
    public void setKeyframeExtraReads(boolean allowed) {
        keyframeExtraReads = allowed;
    }

    /** Whether any probe of this instance read bytes for the keyframe alone, failed ones included. */
    public boolean keyframeExtraSpent() {
        return keyframeExtraSpent;
    }

    /**
     * Whether a key no one has read yet may be fetched. A single-use key's
     * second fetch is a decoy, so a thumbnail first goes without (keys already
     * in {@link KeyCache} are used), and fetches only for a tile left bare.
     */
    public void setFetchKeys(boolean fetch) {
        fetchKeys = fetch;
        fetchFrameKeys = fetch;
    }

    /** ClearKey keys the page gave its player ({@link PageClearKeys#forTab}), for the frame. */
    public void setPageKeys(Map<String, String> keys) {
        pageKeys = PageClearKeys.bytes(keys);
    }

    /** A file's keyframe at or after {@code timeUs} instead of the default (a Regenerate). */
    public void setKeyframeAt(long timeUs) {
        keyframeAtUs = Math.max(0, timeUs);
    }

    /** 0: the keyframe at the default place; up to {@link #LAST_KEYFRAME_STEP}: further in. */
    public void setKeyframeStep(int step) {
        keyframeStep = Math.max(0, Math.min(step, LAST_KEYFRAME_STEP));
    }

    /** {@code defaultUs} in, at most a tenth of a length that is known (not 0); further in by the step. */
    private long frameTarget(long defaultUs, long durationUs) {
        long at = defaultUs * STEP_TIMES[keyframeStep];
        if (durationUs <= 0) return at;
        return Math.max(Math.min(at, durationUs * STEP_TENTHS[keyframeStep] / 10),
                durationUs * STEP_FROM_TENTHS[keyframeStep] / 10);
    }

    /** Why the last probe stopped reading (for the shadow log). */
    public String stopReason() {
        return stopReason;
    }

    /** Makes a probe in progress return (throwing) as soon as it can. Any thread. */
    public void stop() {
        stopped = true;
        TrackBytes r = active;
        if (r != null) {
            r.stop();
        }
    }

    /**
     * The file at {@code url}, or null when it is not media this reads.
     *
     * @throws DashException for a DASH manifest with nothing to read
     * @throws IOException   for a failed request
     */
    @Nullable
    public ProbeResult probeUrl(String url) throws IOException {
        HttpReader reader = new HttpReader(client, headers, url, ranges).refusedIsFinal();
        reader.setMaxSkip(maxRangeSkip);
        try {
            return probe(reader, true);
        } finally {
            reader.close();
        }
    }

    /** A file on the phone by its path, or null when it is not media this reads. */
    @Nullable
    public ProbeResult probeFile(RandomAccessFile file) throws IOException {
        LocalBytes reader = new LocalBytes(file);
        try {
            return probe(reader, false);
        } finally {
            reader.close();
        }
    }

    /** A file on the phone by its descriptor, or null when it is not media this reads. */
    @Nullable
    public ProbeResult probeFile(FileChannel channel) throws IOException {
        LocalBytes reader = new LocalBytes(channel);
        try {
            return probe(reader, false);
        } finally {
            reader.close();
        }
    }

    /**
     * A video and its audio, two files read as one (FFmpeg's multi-input
     * probe): the video's facts with the audio's streams added, the longer
     * duration. Null when the video is not media.
     */
    @Nullable
    public ProbeResult probePair(String videoUrl, String audioUrl) throws IOException {
        deadline = System.nanoTime() + deadlineMs * 1_000_000L;
        keepDeadline = true;
        ProbeResult video;
        ProbeResult audio;
        try {
            video = probeUrl(videoUrl);
            if (video == null) {
                return null;
            }
            audio = probeUrl(audioUrl);
        } finally {
            keepDeadline = false;
        }
        if (audio != null) {
            for (ProbeResult.Stream s : audio.streams) {
                if (s.type == ProbeResult.AUDIO) {
                    video.streams.add(s);
                }
            }
            video.durationUs = Math.max(video.durationUs, audio.durationUs);
            video.bytesRead += audio.bytesRead;
            video.requests += audio.requests;
        }
        return video;
    }

    /**
     * The facts of a master playlist ({@code master}, a result with
     * {@link ProbeResult#masterText}): those of the rendition a download with
     * no quality picked takes, with its audio when that is a playlist of its
     * own. Null when it lists nothing to play.
     */
    @Nullable
    public ProbeResult probeMaster(ProbeResult master, @Nullable String language) throws IOException {
        HttpUrl base = master.finalUrl != null ? HttpUrl.parse(master.finalUrl) : null;
        if (master.masterText == null || base == null) {
            return null;
        }
        HlsMasterResolver.Choice choice;
        try {
            choice = HlsMasterResolver.resolve(master.masterText, base, null, language);
        } catch (HlsUnsupportedException e) {
            stopReason = "master: " + e.getMessage();
            return null;
        }
        ProbeResult r = choice.audioUrl != null ? probePair(choice.videoUrl, choice.audioUrl)
                : probeUrl(choice.videoUrl);
        // A rendition that is a master again is no rendition.
        return r != null && r.masterText == null ? r : null;
    }

    @Nullable
    ProbeResult probe(TrackBytes reader, boolean network) throws IOException {
        if (stopped) {
            throw new InterruptedIOException("stopped");
        }
        if (!keepDeadline) {
            deadline = System.nanoTime() + deadlineMs * 1_000_000L;
        }
        watch(reader);
        stopReason = "";
        try {
            reader.open(0);
            long length = reader.length();
            DefaultExtractorInput input = new DefaultExtractorInput(reader, 0, length);
            byte[] head = new byte[headBytes];
            int n = peek(input, head);
            input.resetPeekPosition();
            ProbeResult res = new ProbeResult();
            res.length = length;
            ProbeResult out = sniffed(res, reader, input, head, n, network);
            if (out != null) {
                out.bytesRead += consumed(reader);
                if (reader instanceof HttpReader) {
                    out.requests += ((HttpReader) reader).requests();
                }
                if (keyframeBytes > 0 && out.keyframe == null && out.keyframeMiss == null) {
                    out.keyframeMiss = out.masterText != null ? "master"
                            : !out.hasVideo() ? "no video"
                            : "none in the bytes read (" + stopReason + ")";
                }
            }
            return out;
        } finally {
            active = null;
        }
    }

    @Nullable
    private ProbeResult sniffed(ProbeResult res, TrackBytes reader, DefaultExtractorInput input,
                                byte[] head, int n, boolean network) throws IOException {
        String text = leadingText(head, n);
        if (text.startsWith("#EXTM3U")) {
            byte[] all = readAll(input, playlistMaxBytes);
            if (all == null) {
                return null;
            }
            String url = reader instanceof HttpReader ? ((HttpReader) reader).finalUrl() : null;
            String asked = reader instanceof HttpReader ? ((HttpReader) reader).url() : null;
            return playlist(res, new String(all, StandardCharsets.UTF_8), url, asked);
        }
        if (text.startsWith("<") && MediaFileKind.of(Arrays.copyOf(head, n)).route == MediaFileKind.Route.DASH) {
            // The root element can come after a long comment.
            byte[] all = readAll(input, playlistMaxBytes);
            String url = reader instanceof HttpReader ? ((HttpReader) reader).finalUrl() : null;
            // The answer's own clock, for a live manifest's newest segment.
            long serverMs = reader instanceof HttpReader
                    ? HlsDownloader.serverTimeMs(((HttpReader) reader).header("Date"),
                    ((HttpReader) reader).header("Age")) : -1;
            return dash(res, all, url, serverMs);
        }
        if (text.startsWith("WEBVTT")) {
            res.formatName = "webvtt";
            res.streams.add(new ProbeResult.Stream(ProbeResult.SUBTITLE, "webvtt"));
            stopReason = "complete";
            return res;
        }
        if (isSrt(text)) {
            res.formatName = "srt";
            res.streams.add(new ProbeResult.Stream(ProbeResult.SUBTITLE, "subrip"));
            stopReason = "complete";
            return res;
        }
        ImageHeaders.Info image = ImageHeaders.read(head, n);
        if (image != null && SegmentBytes.coversTs(head, n)) {
            // A stream's piece dressed as a picture: named for what it is, so
            // the capture drops it as it drops every piece.
            res.formatName = "mpegts";
            stopReason = "MPEG-TS behind a picture";
            return res;
        }
        if (image != null) {
            return image(res, image, input, null);
        }
        if (n == head.length && (isJpeg(head) || isTiff(head))) {
            // A JPEG whose EXIF or ICC segments push its SOF past the head, a
            // TIFF whose directory follows its pixels.
            if (res.length != C.LENGTH_UNSET && res.length <= imageMaxBytes) {
                // Hashed anyway: read once, parsed and hashed from the one copy.
                byte[] all = readAll(input, imageMaxBytes);
                image = all != null ? ImageHeaders.read(all, all.length) : null;
                if (image != null) {
                    return image(res, image, input, all);
                }
            } else {
                // Too large to hash (or of unknown length): its header only.
                byte[] more = new byte[IMAGE_HEADER_MAX_BYTES];
                int m = peek(input, more);
                input.resetPeekPosition();
                image = ImageHeaders.read(more, m);
                if (image != null) {
                    return image(res, image, input, null);
                }
            }
            stopReason = "no picture header";
            return null;
        }
        if (n >= 27 && head[0] == 'O' && head[1] == 'g' && head[2] == 'g' && head[3] == 'S') {
            List<OggHeaders.Stream> ogg = OggHeaders.streams(head, n);
            if (ogg != null && OggHeaders.needsOwnReader(ogg)) {
                return ogg(res, reader, ogg, head, n);
            }
        }
        if (Mpeg1System.sniff(head, n)) {
            return mpeg1(res, reader, network);
        }
        if (OldContainers.read(head, n, res.length, res)) {
            stopReason = "complete";
            return res;
        }
        if (n > 0 && looksLikeText(head, n)) {
            // HTML, JSON, XML: an error page or a login wall, not media.
            stopReason = "text";
            return null;
        }
        return av(res, reader, input, head, n, network);
    }

    // ---------------------------------------------------------------- MPEG-1 system streams

    /** Enough for a sequence header, its picture and the audio's first frames. */
    private static final int MPEG1_HEAD_BYTES = 512 << 10;
    private static final int MPEG1_TAIL_BYTES = 128 << 10;

    /** An .mpg of the MPEG-1 kind, which no extractor here reads ({@link Mpeg1System}). */
    @Nullable
    private ProbeResult mpeg1(ProbeResult res, TrackBytes reader, boolean network) throws IOException {
        res.formatName = "mpeg";
        reader.open(0);
        byte[] first = readUpTo(reader, MPEG1_HEAD_BYTES);
        Mpeg1System s = Mpeg1System.of(first, first.length);
        s.streams(res);
        if (res.streams.isEmpty()) {
            stopReason = "no stream in the MPEG-1 file";
            return null;
        }
        boolean far = res.length != C.LENGTH_UNSET && res.length > first.length && !rangeIgnored(reader);
        long lastUs = s.lastUs;
        if (far) {
            byte[] tail = at(reader, res.length - Math.min(res.length, MPEG1_TAIL_BYTES), MPEG1_TAIL_BYTES);
            lastUs = Math.max(lastUs, Mpeg1System.of(tail, tail.length).lastUs);
        }
        res.durationUs = s.firstUs >= 0 ? Math.max(0, lastUs - s.firstUs) : 0;
        stopReason = "complete";
        if (keyframeBytes > 0 && res.hasVideo()) {
            ProbeResult.Stream v = res.streams.get(0);
            long wantedUs = keyframeAtUs > 0 ? keyframeAtUs : frameTarget(FILE_FRAME_US, res.durationUs);
            if (far && res.durationUs > 0 && wantedUs > 0 && !rangeIgnored(reader)
                    && (!network || keyframeExtraReads)) {
                if (network) {
                    res.keyframeExtra = true;
                    keyframeExtraSpent = true;
                }
                // Close to the time: such files run at a constant rate.
                long from = (long) ((double) wantedUs / res.durationUs * res.length);
                byte[] there = at(reader, Math.min(from, res.length), keyframeBytes);
                res.keyframe = Mpeg1System.of(there, there.length).keyframe(v);
            }
            if (res.keyframe == null) {
                res.keyframe = s.keyframe(v);
            }
        }
        return res;
    }

    /** Up to {@code max} bytes from {@code offset} on; none when they can't be had. */
    private byte[] at(TrackBytes reader, long offset, int max) throws IOException {
        capSkip(reader, avBudget);
        try {
            reader.open(offset);
            return readUpTo(reader, max);
        } catch (IOException e) {
            if (stopped) {
                throw e;
            }
            return new byte[0];
        }
    }

    // ---------------------------------------------------------------- Ogg

    /** The Ogg tail read for its last granules: pages are at most 64 KB apart. */
    private static final int OGG_TAIL_BYTES = 128 << 10;

    /**
     * An Ogg file Media3 cannot read (Theora, or a Skeleton stream first):
     * its streams from the BOS pages, how long each runs from the granule of
     * its last page in the file's tail, as FFmpeg's ogg demuxer reports it.
     */
    @Nullable
    private ProbeResult ogg(ProbeResult res, TrackBytes reader, List<OggHeaders.Stream> streams,
                            byte[] head, int n) throws IOException {
        res.formatName = "ogg";
        for (OggHeaders.Stream o : streams) {
            if (o.kind == OggHeaders.OTHER) {
                continue;
            }
            ProbeResult.Stream s = new ProbeResult.Stream(
                    o.kind == OggHeaders.THEORA ? ProbeResult.VIDEO : ProbeResult.AUDIO, o.codecName());
            s.width = o.width;
            s.height = o.height;
            s.sampleRate = o.sampleRate;
            s.channels = o.channels;
            s.bitRate = Math.max(0, o.bitRate);
            res.streams.add(s);
        }
        if (res.streams.isEmpty()) {
            stopReason = "no stream in the Ogg file";
            return null;
        }
        byte[] tail;
        int tailLen;
        if (res.length != C.LENGTH_UNSET && res.length <= n) {
            tail = head;
            tailLen = n;
        } else if (res.length != C.LENGTH_UNSET && !rangeIgnored(reader)) {
            capSkip(reader, avBudget);
            long from = Math.max(0, res.length - OGG_TAIL_BYTES);
            try {
                reader.open(from);
                tail = readUpTo(reader, (int) (res.length - from));
                tailLen = tail.length;
            } catch (IOException e) {
                if (stopped) {
                    throw e;
                }
                tail = null;
                tailLen = 0;
            }
        } else {
            tail = null;
            tailLen = 0;
        }
        long durationUs = 0;
        if (tail != null) {
            for (OggHeaders.Stream o : streams) {
                long us = o.granuleUs(OggHeaders.lastGranule(tail, tailLen, o.serial));
                durationUs = Math.max(durationUs, us);
            }
        }
        res.durationUs = durationUs;
        stopReason = "complete";
        return res;
    }

    // ---------------------------------------------------------------- pictures

    private ProbeResult image(ProbeResult res, ImageHeaders.Info info, DefaultExtractorInput input,
                              @Nullable byte[] read) throws IOException {
        res.formatName = info.formatName;
        res.majorBrand = info.majorBrand;
        ProbeResult.Stream s = new ProbeResult.Stream(ProbeResult.VIDEO, info.codecName);
        s.width = info.width;
        s.height = info.height;
        res.streams.add(s);
        PixelDecoder decoder = pixels;
        if (decoder != null && (res.length < 0 || res.length <= imageMaxBytes)) {
            byte[] all = read != null ? read : readAll(input, imageMaxBytes);
            if (all != null) {
                Pixels p;
                try {
                    p = decoder.decode(all, all.length, info.width, info.height,
                            HASH_DECODE_MIN_W, HASH_DECODE_MIN_H);
                } catch (RuntimeException | OutOfMemoryError e) {
                    // A picture the decoder chokes on: named, no hash.
                    p = null;
                }
                if (p != null) {
                    res.pHash = DHash.of(p.argb, p.width, p.height);
                }
            }
        }
        stopReason = "complete";
        return res;
    }

    // ---------------------------------------------------------------- containers

    private static final String MP4_NAME = "mov,mp4,m4a,3gp,3g2,mj2";

    private List<Extractor> extractors() {
        return new ArrayList<>(Arrays.asList(
                new MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED,
                        MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES
                                | MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA),
                fragmentedMp4(),
                mp4(true),
                new FlvExtractor(),
                new FlacExtractor(),
                new WavExtractor(),
                new AmrExtractor(AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING),
                new PsExtractor(),
                new OggExtractor(),
                ts(),
                new AviExtractor(),
                // The raw audio sniffs come last: they scan for sync words.
                new Ac3Extractor(),
                new Ac4Extractor(),
                new Mp3Extractor(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING),
                new AdtsExtractor(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)));
    }

    private static FragmentedMp4Extractor fragmentedMp4() {
        // Several sidx boxes (one per segment) are summed into one duration.
        return new FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED,
                FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA
                        | FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX
                        | FragmentedMp4Extractor.FLAG_DISABLE_ARTWORK_METADATA,
                null, null, ImmutableList.of(), null);
    }

    /**
     * @param tablesOmitted Media3's metadata mode: the moov's sample tables
     *                      are not built and nothing past the moov is read
     */
    private static Mp4Extractor mp4(boolean tablesOmitted) {
        int flags = Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA | Mp4Extractor.FLAG_DISABLE_ARTWORK_METADATA;
        if (tablesOmitted) {
            flags |= Mp4Extractor.FLAG_OMIT_TRACK_SAMPLE_TABLE;
        }
        return new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, flags);
    }

    @Nullable
    private ProbeResult av(ProbeResult res, TrackBytes reader, DefaultExtractorInput input,
                           byte[] head, int n, boolean network) throws IOException {
        Extractor extractor = null;
        for (Extractor e : extractors()) {
            boolean match;
            try {
                match = e.sniff(input);
            } catch (EOFException eof) {
                match = false;
            } finally {
                input.resetPeekPosition();
            }
            if (match) {
                extractor = e;
                break;
            }
        }
        if (extractor == null && n >= 12 && ascii(head, 4, 4).equals("ftyp")) {
            // An ISO file whose brands Media3's sniff does not list (FFmpeg
            // reads any): taken as one all the same.
            extractor = MediaFileKind.fragmented(Arrays.copyOf(head, n)) ? fragmentedMp4() : mp4(true);
        }
        if (extractor == null) {
            stopReason = "unknown";
            return null;
        }
        res.formatName = formatName(extractor, head, n);
        if (res.formatName.equals(MP4_NAME) && n >= 12 && ascii(head, 4, 4).equals("ftyp")) {
            res.majorBrand = ascii(head, 8, 4).trim();
        }
        // A keyframe wanted of an MP4: one read with its sample tables, the
        // facts and the frame (a seek to its sync sample 3 s in) together.
        // The metadata mode would need a second read of the whole moov.
        boolean mp4Frame = keyframeBytes > 0 && keyframeExtraReads && extractor instanceof Mp4Extractor;
        if (mp4Frame) {
            res.keyframeExtra = true;
            keyframeExtraSpent = true;
        }
        Output output;
        if (mp4Frame) {
            extractor = mp4(false);
            Output o = new Output();
            o.keyframeAfterUs = keyframeAtUs > 0 ? keyframeAtUs : frameTarget(FILE_FRAME_US, 0);
            o.keyframeAtTenth = keyframeAtUs <= 0;
            output = drive(extractor, reader, input, res.length, o, o.keyframeAfterUs, -1);
        } else {
            output = drive(extractor, reader, input, res.length);
        }
        if (!mp4Frame && extractor instanceof Mp4Extractor && output.declaredWithoutFormat()) {
            // MPEG audio and DTS in an MP4: Media3 tells their codec from the
            // first sample, which the metadata mode never reads.
            reader.open(0);
            Extractor full = mp4(false);
            output = drive(full, reader, new DefaultExtractorInput(reader, 0, res.length), res.length);
        }
        boolean told = fill(res, output, extractor);
        if (extractor instanceof Mp4Extractor && !res.hasVideo() && !stopReason.equals(RANGE_IGNORED)
                && (!told || res.majorBrand == null || res.majorBrand.equals("qt"))) {
            // A codec the extractor has no name for, left out as if the file
            // had no picture (or nothing at all).
            told |= unknownVideo(res, reader, network);
        }
        if (!told) {
            return null;
        }
        if (res.keyframe != null) {
            return res;
        }
        if (extractor instanceof FragmentedMp4Extractor && !rangeIgnored(reader)
                && (!network || res.durationUs == 0 || !(contains(head, n, "mehd") || contains(head, n, "sidx")))) {
            // The fragments themselves, as FFmpeg reads them: a file with no
            // mehd and no sidx states no duration, one with several sidx
            // boxes or samples in its moov states only part of it. Over
            // HTTP a stated one is taken, and the walk is bounded.
            long budget = network ? avBudget : Long.MAX_VALUE;
            long walked = 0;
            capSkip(reader, budget);
            try {
                walked = FragmentDuration.of(reader, res.length, budget,
                        network ? fragmentOpens : Integer.MAX_VALUE, this::pastDeadline);
            } catch (IOException e) {
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                // A walk that failed (Range ignored, a dropped connection):
                // the stated duration stands.
            }
            if (walked > 0) {
                res.durationUs = walked;
                singleFileBitrates(res);
            }
        }
        if (extractor instanceof FlvExtractor && res.durationUs == 0 && res.length > 15
                && !rangeIgnored(reader)) {
            // No onMetaData duration: the last tag's timestamp, as FFmpeg
            // reads it from the end of a seekable file.
            long last = flvLastTimestampUs(reader, res.length);
            if (last > 0) {
                res.durationUs = last;
                singleFileBitrates(res);
            }
        }
        boolean guessed = output.measureGuess && output.durationGuessed;
        if (rawAudio(extractor) && (res.durationUs == 0 || guessed) && res.length > output.firstDataPosition) {
            // Raw audio with no header saying how long (an MP3 with no Xing
            // or VBRI, an AC-3 file, ADTS behind an ID3 tag): the audio's
            // bytes over the bitrate of the frames read, as FFmpeg estimates
            // it; else over the header's bitrate.
            long bitrate = output.measuredAudioBitrate();
            if (bitrate <= 0 && !guessed) {
                for (ProbeResult.Stream s : res.streams) {
                    bitrate += s.bitRate;
                }
            }
            if (bitrate > 0) {
                res.durationUs = (res.length - output.firstDataPosition) * 8L * 1_000_000L / bitrate;
            }
        }
        if (mp4Frame) {
            res.keyframe = output.keyframe();
            res.keyframeCut = res.keyframe == null && BUDGET.equals(stopReason) && output.wantsKeyframe();
        } else if (keyframeBytes > 0 && res.hasVideo() && !keyframeExtraReads) {
            res.keyframeMiss = "a file's frame needs a read of its own";
        } else if (keyframeBytes > 0 && res.hasVideo() && !rangeIgnored(reader)) {
            res.keyframeExtra = true;
            keyframeExtraSpent = true;
            res.keyframe = fileKeyframe(extractor, reader, res);
        }
        return res;
    }

    /** The moov's size this reads at most. */
    private static final int MOOV_MAX_BYTES = 8 << 20;
    /** Boxes looked at for it, a small request each. */
    private static final int MAX_TOP_BOXES = 8;

    /** The video tracks no extractor names ({@link Mp4Tracks}), and a Motion JPEG frame. */
    private boolean unknownVideo(ProbeResult res, TrackBytes reader, boolean network) throws IOException {
        byte[] moov = null;
        long pos = 0;
        for (int i = 0; i < MAX_TOP_BOXES && moov == null && !rangeIgnored(reader); i++) {
            byte[] h = at(reader, pos, 16);
            if (h.length < 16) {
                break;
            }
            long size = (h[0] & 0xFFL) << 24 | (h[1] & 0xFF) << 16 | (h[2] & 0xFF) << 8 | h[3] & 0xFF;
            if (size == 1) {
                size = 0;
                for (int k = 8; k < 16; k++) {
                    size = size << 8 | h[k] & 0xFF;
                }
            }
            if (ascii(h, 4, 4).equals("moov") && size <= MOOV_MAX_BYTES) {
                moov = at(reader, pos, (int) size);
            } else if (size < 8) {
                break;
            }
            pos += size;
        }
        if (moov == null || moov.length < 16) {
            return false;
        }
        List<Mp4Tracks.Track> tracks = Mp4Tracks.video(moov, STEP_TENTHS[keyframeStep] / 10.0);
        for (Mp4Tracks.Track t : tracks) {
            ProbeResult.Stream s = new ProbeResult.Stream(ProbeResult.VIDEO, t.codecName);
            s.width = t.width;
            s.height = t.height;
            res.streams.add(0, s);
            res.durationUs = Math.max(res.durationUs, t.durationUs);
            if (keyframeBytes > 0 && "mjpeg".equals(t.codecName) && t.sampleSize > 0
                    && res.keyframe == null && (!network || keyframeExtraReads)) {
                res.keyframeExtra = true;
                keyframeExtraSpent = true;
                byte[] frame = at(reader, t.sampleAt, t.sampleSize);
                if (frame.length == t.sampleSize) {
                    res.keyframe = new Keyframe(new Format.Builder().setSampleMimeType(MimeTypes.VIDEO_MJPEG)
                            .setWidth(t.width).setHeight(t.height).build(), frame, 0);
                }
            }
        }
        if (!tracks.isEmpty()) {
            singleFileBitrates(res);
        }
        return !tracks.isEmpty();
    }

    /**
     * A file's keyframe near {@link #FILE_FRAME_US}: a fresh extractor with
     * its sample tables (an MP4's metadata mode reads none) seeks there when
     * it can, else reads forward to it; a budget that runs out keeps the
     * latest keyframe before it.
     */
    @Nullable
    private Keyframe fileKeyframe(Extractor used, TrackBytes reader, ProbeResult res) throws IOException {
        Extractor e = freshLike(used);
        if (e == null) {
            return null;
        }
        long at = keyframeAtUs > 0 ? keyframeAtUs
                : frameTarget(FILE_FRAME_US, res.durationUs);
        Output o = new Output();
        o.keyframeAfterUs = at;
        // An MP4's seek points are its sync samples; elsewhere (a TS or PS
        // binary search) a seek lands mid-GOP, so the file is read forward.
        long seekTo = e instanceof Mp4Extractor || e instanceof FragmentedMp4Extractor ? at : 0;
        String reason = stopReason;
        try {
            reader.open(0);
            drive(e, reader, new DefaultExtractorInput(reader, 0, res.length), res.length, o, seekTo,
                    consumed(reader) + 4L * keyframeBytes);
        } catch (IOException ex) {
            if (stopped) {
                throw new InterruptedIOException("stopped");
            }
            // No picture; the facts stand.
        }
        Keyframe k = o.keyframe();
        res.keyframeCut = k == null && BUDGET.equals(stopReason) && o.wantsKeyframe();
        stopReason = reason;
        return k;
    }

    /** A new extractor of the same kind, with an MP4's sample tables. */
    @Nullable
    private Extractor freshLike(Extractor e) {
        if (e instanceof Mp4Extractor) {
            return mp4(false);
        }
        if (e instanceof FragmentedMp4Extractor) {
            return fragmentedMp4();
        }
        for (Extractor c : extractors()) {
            if (c.getClass() == e.getClass()) {
                return c;
            }
        }
        return null;
    }

    /** Runs {@code extractor} until it has said what the file holds, or a bound is reached. */
    private Output drive(Extractor extractor, TrackBytes reader, DefaultExtractorInput first,
                         long length) throws IOException {
        return drive(extractor, reader, first, length, null, 0, -1);
    }

    /**
     * @param given     the output to fill (a keyframe wanted), or null for the facts' own
     * @param seekToUs  once the extractor can seek, go there first (a keyframe near it); 0: no seek
     * @param budgetEnd the bytes consumed at which reading stops; -1: the facts' budgets
     */
    private Output drive(Extractor extractor, TrackBytes reader, DefaultExtractorInput first,
                         long length, @Nullable Output given, long seekToUs, long budgetEnd)
            throws IOException {
        Output output = given != null ? given : new Output();
        if (given == null && rawAudio(extractor) && length != C.LENGTH_UNSET) {
            // A raw audio file with no header saying how long: FFmpeg's
            // estimate is the bitrate of the frames it read over the length.
            output.wantSamples = RAW_AUDIO_FRAMES;
            // Media3's MP3 reader takes the first frame's bitrate, wrong for a
            // VBR file without a Xing header; its ADTS average is of the frames
            // it read while sniffing, 3% off on FFmpeg 9.1's encoder output.
            output.measureGuess = extractor instanceof Mp3Extractor || extractor instanceof AdtsExtractor;
        }
        extractor.init(output);
        ExtractorInput input = first;
        PositionHolder seek = new PositionHolder();
        boolean mp4 = extractor instanceof Mp4Extractor;
        boolean ts = extractor instanceof TsExtractor;
        output.ts = ts;
        int opens = 0;
        boolean seeked = seekToUs <= 0;
        while (true) {
            if (stopped) {
                throw new InterruptedIOException("stopped");
            }
            if (pastDeadline()) {
                stopReason = "deadline";
                break;
            }
            if (output.complete()) {
                stopReason = "complete";
                break;
            }
            long budget = budgetEnd >= 0 ? budgetEnd
                    : mp4 ? mp4Budget : ts && output.videoWithoutFormat() ? tsVideoBudget : avBudget;
            if (consumed(reader) > budget) {
                stopReason = BUDGET;
                break;
            }
            int result;
            try {
                result = extractor.read(input, seek);
            } catch (EOFException e) {
                stopReason = "eof";
                break;
            } catch (IOException e) {
                if (stopped) {
                    throw new InterruptedIOException("stopped");
                }
                if (output.anyFormat()) {
                    // A malformed tail, a cut file: what was read stands.
                    stopReason = "error " + e.getClass().getSimpleName();
                    break;
                }
                throw e;
            }
            if (result == Extractor.RESULT_END_OF_INPUT) {
                // The file's real end: its last frame is whole.
                output.inputWasWhole();
                stopReason = "eof";
                break;
            }
            if (!seeked && output.seekMap != null && output.tracksEnded) {
                // A keyframe near a time: once the file can seek, go there
                // (before any seek the extractor asked for: that one is moot).
                seeked = true;
                if (keyframeBytes > 0 && budgetEnd < 0) {
                    // The facts are read: the frame gets the keyframe budget, no more.
                    budgetEnd = consumed(reader) + 4L * keyframeBytes;
                }
                if (output.seekMap.isSeekable()) {
                    long target = seekToUs;
                    long d = output.seekMap.getDurationUs();
                    if (output.keyframeAtTenth && d != C.TIME_UNSET && d > 0) {
                        target = frameTarget(FILE_FRAME_US, d);
                    }
                    SeekMap.SeekPoints points = output.seekMap.getSeekPoints(target);
                    // Further in, the one before can be the flat one again.
                    SeekPoint point = keyframeStep > 0 ? points.second : points.first;
                    long to = point.position;
                    if (++opens > maxOpens) {
                        stopReason = "opens";
                        break;
                    }
                    extractor.seek(to, point.timeUs);
                    capSkip(reader, budget);
                    try {
                        reader.open(to);
                    } catch (HttpReader.RangeIgnoredException e) {
                        stopReason = RANGE_IGNORED;
                        break;
                    }
                    input = new DefaultExtractorInput(reader, to, length);
                    output.acceptNextKeyframe();
                    continue;
                }
            }
            if (result == Extractor.RESULT_SEEK) {
                long to = seek.position;
                long at = input.getPosition();
                if (to > at && to - at < SKIP_LIMIT && (length == C.LENGTH_UNSET || to <= length)) {
                    input.skipFully((int) (to - at), true);
                } else if (length != C.LENGTH_UNSET && to >= length) {
                    reader.parkAt(to);
                    input = new DefaultExtractorInput(reader, to, length);
                } else {
                    if (++opens > maxOpens) {
                        stopReason = "opens";
                        break;
                    }
                    capSkip(reader, budget);
                    try {
                        reader.open(to);
                    } catch (HttpReader.RangeIgnoredException e) {
                        // A server that sends the whole file for every seek:
                        // what was read stands.
                        stopReason = RANGE_IGNORED;
                        break;
                    }
                    input = new DefaultExtractorInput(reader, to, length);
                }
            }
        }
        extractor.release();
        return output;
    }

    /** Frames of a raw audio file read to measure its bitrate (about 8 s of MP3 or AAC). */
    static final int RAW_AUDIO_FRAMES = 300;

    static boolean rawAudio(Extractor e) {
        return e instanceof Mp3Extractor || e instanceof AdtsExtractor || e instanceof Ac3Extractor
                || e instanceof Ac4Extractor || e instanceof AmrExtractor;
    }

    /** The streams and duration from what the extractor said; false when it said nothing. */
    private boolean fill(ProbeResult res, Output output, Extractor extractor) {
        long trackDurationUs = 0;
        for (Track t : output.tracks) {
            int type = CodecNames.mediaType(t.type);
            if (type == 0) {
                continue;
            }
            if (t.format == null && type == ProbeResult.SUBTITLE) {
                continue;
            }
            ProbeResult.Stream s = new ProbeResult.Stream(type,
                    t.format != null ? CodecNames.of(t.format) : "none");
            Format f = t.format;
            if (f != null) {
                if (type == ProbeResult.VIDEO) {
                    s.width = Math.max(0, f.width);
                    s.height = Math.max(0, f.height);
                } else if (type == ProbeResult.AUDIO) {
                    // FFmpeg reports Opus at its decoder's 48 kHz, whatever
                    // rate the stream was made from.
                    s.sampleRate = "opus".equals(s.codecName) ? 48000 : Math.max(0, f.sampleRate);
                    s.channels = Math.max(0, f.channelCount);
                }
                int bitrate = f.averageBitrate != Format.NO_VALUE ? f.averageBitrate : f.peakBitrate;
                s.bitRate = Math.max(0, bitrate);
                s.language = iso3(f.language);
            }
            res.streams.add(s);
            if (t.durationUs != C.TIME_UNSET) {
                trackDurationUs = Math.max(trackDurationUs, t.durationUs);
            }
        }
        if (res.streams.isEmpty()) {
            return false;
        }
        long d = output.durationUs;
        if (d == C.TIME_UNSET || d <= 0) {
            d = trackDurationUs;
        }
        res.durationUs = Math.max(0, d);
        if (extractor instanceof Ac3Extractor) {
            for (ProbeResult.Stream s : res.streams) {
                if ("eac3".equals(s.codecName)) {
                    res.formatName = "eac3";
                }
            }
        }
        singleFileBitrates(res);
        return true;
    }

    /**
     * A progressive file is downloaded whole: its bitrate is its length over
     * its duration (FFmpeg's sum of the streams' bitrates, which the capture
     * code reads, is that within the container's overhead). The video gets
     * what the audio streams do not account for.
     */
    static void singleFileBitrates(ProbeResult res) {
        if (res.length <= 0 || res.durationUs <= 0) {
            return;
        }
        long total = res.length * 8L * 1_000_000L / res.durationUs;
        if (total <= 0 || total > Integer.MAX_VALUE) {
            return;
        }
        ProbeResult.Stream video = null;
        int videos = 0;
        long audio = 0;
        for (ProbeResult.Stream s : res.streams) {
            if (s.type == ProbeResult.VIDEO) {
                videos++;
                video = s;
            } else if (s.type == ProbeResult.AUDIO) {
                audio += s.bitRate;
            }
        }
        if (videos == 1) {
            long rest = total - audio;
            video.bitRate = (int) (rest > 0 ? rest : total);
        } else if (videos == 0) {
            for (ProbeResult.Stream s : res.streams) {
                if (s.type == ProbeResult.AUDIO && s.bitRate <= 0) {
                    s.bitRate = (int) total;
                    break;
                }
            }
        }
    }

    /** FFmpeg's demuxer name for the container {@code extractor} reads. */
    static String formatName(Extractor extractor, byte[] head, int n) {
        if (extractor instanceof Mp4Extractor || extractor instanceof FragmentedMp4Extractor) {
            return MP4_NAME;
        }
        if (extractor instanceof MatroskaExtractor) {
            // FFmpeg names both "matroska,webm"; a Matroska file's own DocType
            // says which it is (and gives it its own mime type).
            return "matroska".equals(ebmlDocType(head, n)) ? "matroska" : "matroska,webm";
        }
        if (extractor instanceof TsExtractor) return "mpegts";
        if (extractor instanceof FlvExtractor) return "flv";
        if (extractor instanceof OggExtractor) return "ogg";
        if (extractor instanceof FlacExtractor) return "flac";
        if (extractor instanceof WavExtractor) return "wav";
        if (extractor instanceof AmrExtractor) return "amr";
        if (extractor instanceof AviExtractor) return "avi";
        if (extractor instanceof PsExtractor) return "mpeg";
        if (extractor instanceof Ac3Extractor) return "ac3";
        if (extractor instanceof Ac4Extractor) return "ac4";
        if (extractor instanceof Mp3Extractor) return "mp3";
        if (extractor instanceof AdtsExtractor) return "aac";
        return "unknown";
    }

    /** The EBML header's DocType ("webm", "matroska"), or null. */
    @Nullable
    static String ebmlDocType(byte[] b, int n) {
        // DocType is element 0x4282 inside the EBML header at the start.
        int end = Math.min(n, 64);
        for (int i = 4; i + 3 < end; i++) {
            if ((b[i] & 0xFF) == 0x42 && (b[i + 1] & 0xFF) == 0x82) {
                int size = b[i + 2] & 0xFF;
                if ((size & 0x80) != 0) {
                    int len = size & 0x7F;
                    if (i + 3 + len <= n) {
                        return new String(b, i + 3, len, StandardCharsets.ISO_8859_1).trim();
                    }
                }
                return null;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- HLS

    /**
     * A playlist: a master is handed back as text (the caller lists its
     * renditions); a media playlist gets its duration from its segments and
     * its streams from its first segment (an fMP4's init section alone).
     */
    @Nullable
    /**
     * A DASH manifest's facts, read from the manifest alone: its length (0 and
     * live for a live one), one video stream per quality a download can take
     * ({@link DashResolver#qualities}: one per frame size, with its bandwidth)
     * and the audio it would take. A manifest this cannot read, or one of
     * protected Representations only, has no facts ({@link DashException}).
     * A keyframe when wanted ({@link #dashKeyframe}).
     *
     * @param serverMs the manifest answer's Date + Age, epoch ms, or -1
     */
    private ProbeResult dash(ProbeResult res, @Nullable byte[] xml, @Nullable String url, long serverMs)
            throws IOException {
        HttpUrl base = url != null ? HttpUrl.parse(url) : null;
        if (xml == null || base == null) {
            throw new DashException();
        }
        DashManifest m;
        try {
            m = DashManifest.parse(xml, base, remotePeriodLoader(base, res)).withPageKeys(pageKeys.keySet());
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new DashException();
        }
        if (m.remotePeriods) {
            throw new DashException();
        }
        DashResolver.Qualities q = DashResolver.qualities(m, Locale.getDefault().getLanguage());
        if (q == null) {
            throw new DashException();
        }
        res.formatName = "dash";
        res.finalUrl = url;
        res.live = m.live();
        long duration = m.durationUs;
        if (duration <= 0) {
            duration = 0;
            for (DashManifest.Period p : m.periods) {
                if (p.durationUs <= 0) {
                    duration = 0;
                    break;
                }
                duration = Math.max(duration, p.startUs + p.durationUs);
            }
        }
        res.durationUs = res.live ? 0 : duration;
        for (DashManifest.Representation r : q.video) {
            ProbeResult.Stream st = new ProbeResult.Stream(ProbeResult.VIDEO, dashCodecName(r, true));
            st.width = Math.max(0, r.width);
            st.height = Math.max(0, r.height);
            st.bitRate = (int) Math.min(Integer.MAX_VALUE, Math.max(0, r.bandwidth));
            res.streams.add(st);
        }
        if (q.audio != null) {
            ProbeResult.Stream st = new ProbeResult.Stream(ProbeResult.AUDIO, dashCodecName(q.audio, false));
            st.bitRate = (int) Math.min(Integer.MAX_VALUE, Math.max(0, q.audio.bandwidth));
            st.language = q.audio.set().lang;
            res.streams.add(st);
        }
        stopReason = "complete";
        if (keyframeBytes > 0) {
            try {
                dashKeyframe(m, q, url, serverMs, res);
            } catch (InterruptedIOException e) {
                throw e;
            } catch (IOException | HlsUnsupportedException | RuntimeException e) {
                res.keyframe = null;
                res.keyframeMiss = "DASH segment: " + e.getMessage();
            }
        }
        return res;
    }

    /**
     * A DASH capture's keyframe: the init section and the head of one media
     * segment of the smallest clear video Representation, both within the
     * keyframe's bytes. A VOD's from min(10 s, a tenth) into its longest
     * Period (a pre-roll ad is a Period of its own); a live one's from the
     * newest segment but one, placed by the manifest answer's own clock
     * (the phone's may be off). A SegmentBase file is read from its start:
     * its moov and first fragment.
     */
    private void dashKeyframe(DashManifest m, DashResolver.Qualities q, String url, long serverMs,
                              ProbeResult res) throws IOException, HlsUnsupportedException {
        if (q.video.isEmpty()) {
            res.keyframeMiss = "no video";
            return;
        }
        if (!keyframeExtraReads) {
            res.keyframeMiss = "a DASH segment needs a read of its own";
            return;
        }
        DashManifest.Representation smallest = q.video.get(q.video.size() - 1);
        String size = smallest.width > 0 && smallest.height > 0 ? smallest.width + "x" + smallest.height : null;
        DashResolver.Choice c = DashResolver.resolve(m, size, Locale.getDefault().getLanguage());
        if (c.video == null) {
            res.keyframeMiss = "no video";
            return;
        }
        int pi = dashFramePeriod(m, c.video);
        DashManifest.Representation r = c.video.get(pi);
        DashManifest.Period period = m.periods.get(pi);
        DashManifest.Addressing a;
        if (m.dynamic) {
            if (m.availabilityStartMs == DashManifest.NOT_LIVE) {
                res.keyframeMiss = "a live DASH manifest with no availabilityStartTime";
                return;
            }
            long now = serverMs > 0 ? serverMs : System.currentTimeMillis();
            a = DashManifest.addressing(r, (now - m.availabilityStartMs) * 1000, m.timeShiftBufferDepthUs);
        } else {
            a = DashManifest.addressing(r);
        }
        res.keyframeExtra = true;
        keyframeExtraSpent = true;
        if (a.singleFile()) {
            byte[] data = fetchBytes(a.fileUrl, 0, -1, null, 0, keyframeBytes, res, url, false);
            if (data == null || data.length == 0) {
                res.keyframeMiss = "segment unreadable";
                return;
            }
            dashFrameFrom(res, data, data.length + 16 < keyframeBytes);
            return;
        }
        if (a.segments.isEmpty()) {
            res.keyframeMiss = "no segment";
            return;
        }
        DashManifest.Seg seg;
        if (m.dynamic) {
            // The newest may not be there yet when the clock is a little ahead.
            seg = a.segments.get(Math.max(0, a.segments.size() - 2));
        } else {
            long periodUs = period.durationUs > 0 ? period.durationUs : Math.max(0, m.durationUs - period.startUs);
            long target = frameTarget(PLAYLIST_FRAME_US, Math.max(1, periodUs));
            seg = a.segments.get(a.segments.size() - 1);
            for (DashManifest.Seg s : a.segments) {
                if (s.startUs + s.durationUs > target) {
                    seg = s;
                    break;
                }
            }
        }
        byte[] init = new byte[0];
        if (a.initUrl != null) {
            init = fetchBytes(a.initUrl, a.initOffset, a.initLength, null, 0, keyframeBytes, res, url, false);
            if (init == null || init.length == 0) {
                res.keyframeMiss = "init section unreadable";
                return;
            }
        }
        int want = keyframeBytes - init.length;
        if (want <= 0) {
            res.keyframeMiss = "init section past the frame's bytes";
            return;
        }
        byte[] head = fetchBytes(seg.url, seg.offset, seg.length, null, 0, want, res, url, false);
        if (head == null || head.length == 0) {
            res.keyframeMiss = "segment unreadable";
            return;
        }
        boolean whole = head.length + 16 < want || (seg.length > 0 && seg.length <= want);
        byte[] both = Arrays.copyOf(init, init.length + head.length);
        System.arraycopy(head, 0, both, init.length, head.length);
        dashFrameFrom(res, both, whole);
    }

    /**
     * The Period a DASH frame comes from: a live manifest's newest with
     * video, else the longest with video (the programme, not its pre-roll),
     * else the first with video.
     */
    private static int dashFramePeriod(DashManifest m, List<DashManifest.Representation> video) {
        int first = -1;
        int longest = -1;
        int newest = -1;
        for (int i = 0; i < video.size(); i++) {
            if (video.get(i) == null) {
                continue;
            }
            if (first < 0) {
                first = i;
            }
            newest = i;
            long d = m.periods.get(i).durationUs;
            if (d > 0 && (longest < 0 || d > m.periods.get(longest).durationUs)) {
                longest = i;
            }
        }
        if (m.dynamic) {
            return newest;
        }
        return longest >= 0 ? longest : first;
    }

    /** The first keyframe of a DASH init + segment head, onto {@code res} (its streams untouched). */
    private void dashFrameFrom(ProbeResult res, byte[] data, boolean whole) throws IOException {
        ProbeResult tmp = new ProbeResult();
        segmentStreams(tmp, data, true, whole, pageKeys.isEmpty() ? null : new SampleAes(pageKeys, null));
        res.keyframe = tmp.keyframe;
        res.keyframeCut = tmp.keyframeCut;
        if (tmp.keyframe == null) {
            res.keyframeMiss = tmp.keyframeMiss != null ? tmp.keyframeMiss : "none in the DASH segment";
        }
    }

    /** FFmpeg's name for a Representation's codec ("none" when its codecs name none this knows). */
    private static String dashCodecName(DashManifest.Representation r, boolean video) {
        String codecs = r.codecs;
        if (codecs != null) {
            for (String c : codecs.split(",")) {
                String mime = MimeTypes.getMediaMimeType(c.trim());
                if (mime == null || MimeTypes.isVideo(mime) != video) {
                    continue;
                }
                String name = MimeTypes.VIDEO_DOLBY_VISION.equals(mime)
                        ? CodecNames.dolbyVisionBase(c.trim()) : CodecNames.of(mime, Format.NO_VALUE);
                if (name != null) {
                    return name;
                }
            }
        }
        return "none";
    }

    private ProbeResult playlist(ProbeResult res, String text, @Nullable String url,
                                 @Nullable String asked) throws IOException {
        HttpUrl base = url != null ? HttpUrl.parse(url) : null;
        if (base == null) {
            return null;
        }
        res.formatName = "hls";
        res.finalUrl = url;
        HlsMediaPlaylist playlist;
        try {
            playlist = HlsMediaPlaylist.parse(text, base);
        } catch (IllegalArgumentException e) {
            stopReason = "not a playlist";
            return null;
        }
        if (playlist.master) {
            res.masterText = text;
            stopReason = "master";
            return res;
        }
        res.live = !playlist.isFinished();
        res.durationUs = res.live ? 0 : playlist.durationUs;
        HlsMediaPlaylist.Segment first = null;
        // A live playlist is read where a download starts (its edge): the
        // window's oldest segment may be gone by the time it is asked for.
        // A thumbnail of a VOD comes from 10 s in (or a tenth): past a fade
        // from black, a bumper.
        int from = res.live ? Math.max(0, playlist.segments.size() - LIVE_EDGE_SEGMENTS)
                : keyframeBytes > 0 ? segmentAt(playlist, frameTarget(PLAYLIST_FRAME_US, Math.max(1, res.durationUs))) : 0;
        for (int i = from; i < playlist.segments.size(); i++) {
            HlsMediaPlaylist.Segment s = playlist.segments.get(i);
            if (!s.gap) {
                first = s;
                break;
            }
        }
        if (first == null) {
            stopReason = "no segment";
            if (keyframeBytes > 0 && res.keyframeMiss == null) {
                res.keyframeMiss = stopReason;
            }
            return res;
        }
        boolean frame = keyframeBytes > 0;
        // SAMPLE-AES leaves the headers clear but not the pictures.
        SampleAes sampleKeys = null;
        if (frame && first.isSampleAes()) {
            sampleKeys = sampleKeys(first, res, asked);
            frame = sampleKeys != null;
        } else if (frame && !pageKeys.isEmpty() && first.init != null) {
            sampleKeys = new SampleAes(pageKeys, null);
        }
        int want = frame ? Math.min(segmentHeadBytes, keyframeBytes) : segmentHeadBytes;
        byte[] data;
        // A head shorter than asked for is the whole segment: its last frame is whole.
        boolean whole = false;
        if (first.init != null) {
            data = fetchBytes(first.init.uri, first.init.offset, first.init.length,
                    first.init.key, first.init.sequence, segmentHeadBytes, res, asked, fetchKeys);
            if (frame && data != null && data.length > 0 && !keyframeExtraReads) {
                res.keyframeMiss = "an fMP4 segment needs a read of its own";
            } else if (frame && data != null && data.length > 0) {
                // An init section holds no picture: the segment's head after it.
                res.keyframeExtra = true;
                keyframeExtraSpent = true;
                byte[] head = fetchBytes(first.uri, first.byteOffset, first.byteLength,
                        first.key, first.mediaSequence, want, res, asked, fetchFrameKeys);
                if (head != null && head.length > 0) {
                    whole = head.length + 16 < want || (first.byteLength > 0 && first.byteLength <= want);
                    byte[] both = Arrays.copyOf(data, data.length + head.length);
                    System.arraycopy(head, 0, both, data.length, head.length);
                    data = both;
                }
            }
        } else {
            data = fetchBytes(first.uri, first.byteOffset, first.byteLength,
                    first.key, first.mediaSequence, want, res, asked, fetchKeys);
            whole = data != null && (data.length + 16 < want || (first.byteLength > 0 && first.byteLength <= want));
        }
        if (data == null || data.length == 0) {
            stopReason = "segment unreadable";
            if (keyframeBytes > 0 && res.keyframeMiss == null) {
                res.keyframeMiss = stopReason;
            }
            return res;
        }
        data = SegmentBytes.unwrap(data);
        segmentStreams(res, data, frame, whole, sampleKeys);
        stopReason = "complete";
        return res;
    }

    /** The index of the segment holding {@code timeUs} (the last one past the end). */
    static int segmentAt(HlsMediaPlaylist playlist, long timeUs) {
        long t = 0;
        for (int i = 0; i < playlist.segments.size(); i++) {
            t += playlist.segments.get(i).durationUs;
            if (t > timeUs) {
                return i;
            }
        }
        return Math.max(0, playlist.segments.size() - 1);
    }

    /** The tracks of a segment's (or an init section's) head; its first keyframe when wanted. */
    private void segmentStreams(ProbeResult res, byte[] data, boolean frame, boolean whole,
                                @Nullable SampleAes sampleKeys) throws IOException {
        ByteReader bytes = new ByteReader(data);
        DefaultExtractorInput input = new DefaultExtractorInput(bytes, 0, C.LENGTH_UNSET);
        ProbeTsReaders tsReaders = new ProbeTsReaders();
        Extractor extractor = segmentReader(data, tsReaders);
        if (extractor == null) {
            return;
        }
        Output output = new Output();
        if (frame) {
            output.keyframeAfterUs = 0;
        }
        if (sampleKeys != null) {
            output.sampleKeys = sampleKeys;
            output.cbc1 = ClearKeys.inspect(data).schemes.contains(C.CENC_TYPE_cbc1);
            output.tsReaders = tsReaders;
        }
        output.ts = extractor instanceof TsExtractor;
        extractor.init(output);
        PositionHolder seek = new PositionHolder();
        int seeks = 0;
        boolean seekBroke = false;
        while (!output.complete()) {
            if (stopped) {
                throw new InterruptedIOException("stopped");
            }
            int r;
            try {
                r = extractor.read(input, seek);
            } catch (EOFException e) {
                break;
            } catch (IOException e) {
                if (output.anyFormat()) {
                    break;
                }
                throw e;
            }
            if (r == Extractor.RESULT_SEEK) {
                // The segment is in memory: a seek is a new position in it
                // (the fMP4 reader goes back to the first moof after two sidx).
                if (++seeks > MAX_SEGMENT_SEEKS || seek.position < 0 || seek.position > data.length) {
                    seekBroke = true;
                    break;
                }
                // A sample after the seek proves nothing about one before it.
                output.forgetPending();
                bytes.pos = (int) seek.position;
                input = new DefaultExtractorInput(bytes, seek.position, C.LENGTH_UNSET);
                continue;
            }
            if (r == Extractor.RESULT_END_OF_INPUT) {
                break;
            }
        }
        long durationUs = res.durationUs;
        fill(res, output, extractor);
        res.durationUs = durationUs;
        if (frame) {
            if (whole && !seekBroke) {
                output.inputWasWhole();
            }
            res.keyframe = output.keyframe();
            res.keyframeCut = res.keyframe == null && !whole && output.wantsKeyframe();
            if (res.keyframe == null && seekBroke && res.keyframeMiss == null) {
                res.keyframeMiss = "a seek past the bytes read";
            }
        }
        // A playlist's streams carry no bitrate (FFmpeg's do not either).
        for (ProbeResult.Stream s : res.streams) {
            s.bitRate = 0;
        }
    }

    /**
     * Up to {@code max} bytes of {@code [offset, offset + length)} of {@code uri}
     * (length -1: to the end), AES-128 decrypted. The key is the one already
     * fetched for this URI when there is one: a single-use key's second fetch
     * is a decoy. {@code mayFetch}: else it may be asked for, and is when the
     * copy at hand (the page's player's) does not open the segment either.
     */
    @Nullable
    private byte[] fetchBytes(String uri, long offset, long length, @Nullable HlsMediaPlaylist.Key key,
                              long sequence, int max, ProbeResult res, String playlistUrl,
                              boolean mayFetch) throws IOException {
        int want = length > 0 ? (int) Math.min(length, max) : max;
        boolean aes = key != null && HlsMediaPlaylist.METHOD_AES_128.equals(key.method) && key.uri != null;
        if (aes) {
            want -= want % 16;
            if (!mayFetch && knownKey(key) == null) {
                // No one has read the key: not even the segment is asked for.
                res.keyframeMiss = "AES-128 key not read yet";
                res.keyframeNeedsKey = true;
                return null;
            }
        }
        HttpReader r = new HttpReader(client, headersFor(uri, playlistUrl), uri, ranges).refusedIsFinal();
        r.setMaxSkip(maxRangeSkip);
        watch(r);
        byte[] data;
        try {
            r.open(Math.max(0, offset));
            data = readUpTo(r, want);
            res.bytesRead += r.bytesRead();
            res.requests += r.requests();
        } finally {
            r.close();
        }
        if (!aes) {
            return data;
        }
        byte[] iv = key.iv != null ? key.iv : HlsDownloader.sequenceIv(sequence);
        byte[] known = knownKey(key);
        byte[] clear = known != null ? cbcDecrypted(data, known, iv) : null;
        if (clear != null && opens(clear)) {
            return clear;
        }
        if (mayFetch && ClearKeys.dataUri(key.uri) == null) {
            byte[] k = fetchKey(key, res, playlistUrl);
            if (k == null && known == null) {
                return null;
            }
            byte[] other = k != null ? cbcDecrypted(data, k, iv) : null;
            if (other != null && opens(other)) {
                // Kept for the download: a single-use key answers only once.
                KeyCache.recordProven(key.uri, k);
                return other;
            }
            clear = clear != null ? clear : other;
        }
        // A decoy (someone spent the key) must not take the real one's place.
        res.keyframeMiss = "the key does not open the segment";
        res.keyframeNeedsKey = true;
        return clear;
    }

    /** Whether decrypted bytes are a stream's: a wrong key gives noise. */
    private static boolean opens(byte[] clear) throws IOException {
        if (clear.length >= 8) {
            // An fMP4 segment has no ftyp of its own, which the reader's sniff asks for.
            String box = new String(clear, 4, 4, StandardCharsets.ISO_8859_1);
            if (FRAGMENT_BOXES.contains(box)) {
                return true;
            }
        }
        return segmentReader(SegmentBytes.unwrap(clear), new ProbeTsReaders()) != null;
    }

    /** {@code data}'s whole blocks, or null for a key AES does not take. */
    @Nullable
    private static byte[] cbcDecrypted(byte[] data, byte[] k, byte[] iv) {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(iv));
            return cipher.doFinal(data, 0, data.length - data.length % 16);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    /** The playlist's key when it stands in the playlist itself or someone read it, else null. */
    @Nullable
    private static byte[] knownKey(HlsMediaPlaylist.Key key) {
        byte[] inline = ClearKeys.dataUri(key.uri);
        return inline != null ? oneKey(key, inline) : KeyCache.get(key.uri);
    }

    @Nullable
    private byte[] fetchKey(HlsMediaPlaylist.Key key, ProbeResult res, String playlistUrl) throws IOException {
        HttpReader r = new HttpReader(client, headersFor(key.uri, playlistUrl), key.uri).refusedIsFinal();
        watch(r);
        try {
            r.open(0);
            // One byte more than a key: a longer answer (a page) is none, but for ClearKey's key sets.
            byte[] k = readUpTo(r, key.clearKey ? ClearKeys.MAX_ANSWER_BYTES : 17);
            res.requests += r.requests();
            return oneKey(key, k);
        } finally {
            r.close();
        }
    }

    /** The one key an answer holds: its 16 bytes, or a ClearKey set of one. */
    @Nullable
    private static byte[] oneKey(HlsMediaPlaylist.Key key, byte[] answer) {
        if (answer.length == 16) {
            return answer;
        }
        Map<String, byte[]> set = key.clearKey ? ClearKeys.keysFrom(answer, key.kids) : Collections.emptyMap();
        return set.size() == 1 ? set.values().iterator().next() : null;
    }

    /** The reader that knows a segment's (or an init section's) first bytes, or null: noise, a wrong key's. */
    @Nullable
    private static Extractor segmentReader(byte[] data, ProbeTsReaders tsReaders) throws IOException {
        DefaultExtractorInput input = new DefaultExtractorInput(new ByteReader(data), 0, C.LENGTH_UNSET);
        for (Extractor e : new Extractor[] {fragmentedMp4(), ts(tsReaders),
                new MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES),
                new Ac3Extractor(), new Mp3Extractor(), new AdtsExtractor()}) {
            try {
                if (e.sniff(input)) {
                    return e;
                }
            } catch (EOFException eof) {
                // Too short for this one.
            } finally {
                input.resetPeekPosition();
            }
        }
        return null;
    }

    /** What decrypts a SAMPLE-AES or ClearKey segment's samples, or null with the reason in {@code res}. */
    @Nullable
    private SampleAes sampleKeys(HlsMediaPlaylist.Segment segment, ProbeResult res, String playlistUrl)
            throws IOException {
        HlsMediaPlaylist.Key key = segment.key;
        if (!pageKeys.isEmpty() && (key.clearKey || key.uri == null)) {
            return new SampleAes(pageKeys, null);
        }
        if (key.uri == null || HlsMediaPlaylist.METHOD_CLEARKEY.equals(key.method)) {
            res.keyframeMiss = "a ClearKey license is asked for a download only";
            return null;
        }
        byte[] k = knownKey(key);
        if (k == null && !fetchFrameKeys) {
            res.keyframeMiss = key.method + " key not read yet";
            res.keyframeNeedsKey = true;
            return null;
        }
        if (k == null) {
            k = fetchKey(key, res, playlistUrl);
            if (k == null) {
                res.keyframeMiss = key.method + " key unreadable";
                return null;
            }
            // For the download and the tile's next read. Headers stay clear under
            // SAMPLE-AES, so nothing proves it here; no one had asked before.
            KeyCache.record(key.uri, k);
        }
        return new SampleAes(k, key.iv != null ? key.iv : HlsDownloader.sequenceIv(segment.mediaSequence));
    }

    private byte[] readUpTo(TrackBytes r, int max) throws IOException {
        byte[] buf = new byte[Math.max(0, max)];
        int got = 0;
        while (got < buf.length) {
            checkRunning();
            int k = r.read(buf, got, buf.length - got);
            if (k == C.RESULT_END_OF_INPUT) {
                break;
            }
            got += k;
        }
        return got == buf.length ? buf : Arrays.copyOf(buf, got);
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Makes {@code r} the reader {@link #stop()} reaches, under the probe's
     * deadline; a stop that came before it was watched stops it now.
     */
    private void watch(TrackBytes r) {
        active = r;
        if (r instanceof HttpReader) {
            ((HttpReader) r).setDeadline(deadline);
        }
        if (stopped) {
            r.stop();
        }
    }

    /** Before an open: a Range-ignoring server may be read through only as far as the budget left. */
    private static void capSkip(TrackBytes r, long budget) {
        if (r instanceof HttpReader) {
            ((HttpReader) r).setMaxSkip(Math.max(0, Math.min(maxRangeSkip, budget - consumed(r))));
        }
    }

    /** The server sent a whole file for a ranged request: no further seeks are worth making. */
    private static boolean rangeIgnored(TrackBytes r) {
        return r instanceof HttpReader && ((HttpReader) r).skipped() > 0;
    }

    private boolean pastDeadline() {
        return stopped || System.nanoTime() - deadline > 0;
    }

    /** Throws when stopped or past the deadline (inside reads that have no other way out). */
    private void checkRunning() throws InterruptedIOException {
        if (stopped) {
            throw new InterruptedIOException("stopped");
        }
        if (System.nanoTime() - deadline > 0) {
            stopReason = "deadline";
            throw new InterruptedIOException("deadline");
        }
    }

    /** Bytes taken from the network or the file, the ones read through to reach an offset included. */
    private static long consumed(TrackBytes r) {
        long n = r.bytesRead();
        if (r instanceof HttpReader) {
            n += ((HttpReader) r).skipped();
        }
        return n;
    }

    /** At most this many xlink Periods fetched for one probe. */
    static final int PROBE_REMOTE_FETCHES = 4;
    /** A remote Period's body, at most, for the probe. */
    static final int PROBE_REMOTE_BYTES = 512 * 1024;
    @Nullable private OkHttpClient remoteClient;

    /** The probe's client, refusing a redirect to a private address unless the manifest is on one. */
    private synchronized OkHttpClient remoteClient(HttpUrl manifest) {
        if (remoteClient == null) {
            Dns dns = client.dns();
            boolean manifestPrivate = HlsDownloader.isPrivate(dns, manifest.host());
            remoteClient = client.newBuilder().addNetworkInterceptor(chain -> {
                if (!manifestPrivate && HlsDownloader.isPrivate(dns, chain.request().url().host())) {
                    throw new DashManifest.RemoteRefused("remote Period redirected to a private address");
                }
                return chain.proceed(chain.request());
            }).build();
        }
        return remoteClient;
    }

    /**
     * An xlink Period's remote content for the probe: at most
     * {@link #PROBE_REMOTE_FETCHES}, sent no credentials (User-Agent and
     * Accept-Language only: an ad server's answer is not the user's), never
     * to a private address unless the manifest is on one. Any failure, or past
     * the count, is {@link DashManifest.RemoteRefused}: the placeholder's own
     * content stands in (facts, not the download).
     */
    private DashManifest.RemoteLoader remotePeriodLoader(HttpUrl manifest, ProbeResult res) {
        int[] fetches = {0};
        return (url, slot) -> {
            if (++fetches[0] > PROBE_REMOTE_FETCHES) {
                throw new DashManifest.RemoteRefused("probe: remote Period budget spent");
            }
            if (HlsDownloader.isPrivate(client.dns(), url.host())
                    && !HlsDownloader.isPrivate(client.dns(), manifest.host())) {
                throw new DashManifest.RemoteRefused("remote Period on a private address");
            }
            Map<String, String> h = new HashMap<>();
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase("User-Agent") || e.getKey().equalsIgnoreCase("Accept-Language")) {
                    h.put(e.getKey(), e.getValue());
                }
            }
            HttpReader r = new HttpReader(remoteClient(manifest), h, url.toString()).refusedIsFinal();
            watch(r);
            try {
                r.open(0);
                byte[] body = readUpTo(r, PROBE_REMOTE_BYTES + 1);
                res.bytesRead += r.bytesRead();
                res.requests += r.requests();
                if (body.length > PROBE_REMOTE_BYTES) {
                    throw new DashManifest.RemoteRefused("probe: remote Period over " + PROBE_REMOTE_BYTES + " bytes");
                }
                HttpUrl answered = HttpUrl.parse(r.finalUrl());
                return new HlsDownloader.Document(body, answered != null ? answered : url, -1, 0);
            } catch (InterruptedIOException | DashManifest.RemoteRefused e) {
                if (stopped || e instanceof DashManifest.RemoteRefused) {
                    throw e;
                }
                throw new DashManifest.RemoteRefused("remote Period: " + e.getMessage());
            } catch (IOException e) {
                // A slow ad server must not cost the capture: these are facts,
                // the placeholder's own content gives them.
                throw new DashManifest.RemoteRefused("remote Period: " + e.getMessage());
            } finally {
                r.close();
            }
        };
    }

    /**
     * The headers for a segment or key: an {@code Authorization} goes only to
     * the playlist's own host (a segment CDN or a key server elsewhere never
     * gets it, as the downloader sends it).
     */
    private Map<String, String> headersFor(String uri, @Nullable String playlistUrl) {
        // The URL asked for, not the one a redirect landed on: OkHttp dropped
        // Authorization on a hop to another host, and so does this.
        if (CredentialHeaders.sameHost(uri, playlistUrl)) {
            return headers;
        }
        Map<String, String> h = new HashMap<>(headers);
        CredentialHeaders.dropAuthorization(h);
        return h;
    }

    /** The TS reader: SAMPLE-AES stream types read as their clear codecs, Opus by its descriptor. */
    static TsExtractor ts() {
        return ts(new ProbeTsReaders());
    }

    private static TsExtractor ts(ProbeTsReaders readers) {
        return new TsExtractor(TsExtractor.MODE_SINGLE_PMT, TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                SubtitleParser.Factory.UNSUPPORTED,
                new TimestampAdjuster(0), readers, TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
    }

    /**
     * SAMPLE-AES leaves the parameter sets and frame headers clear, so an
     * encrypted stream type (0xDB H.264, 0xCF AAC, 0xC1 AC-3, 0xC2 E-AC-3) is
     * read as its clear type; Opus in TS has a registration descriptor
     * Media3's factory does not map.
     */
    private static final class ProbeTsReaders implements TsPayloadReader.Factory {
        private final DefaultTsPayloadReaderFactory delegate = new DefaultTsPayloadReaderFactory(
                DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS
                        | DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES);
        /** The H.264 stream's pictures are encrypted (SAMPLE-AES). */
        boolean h264Encrypted;

        @Override
        public SparseArray<TsPayloadReader> createInitialPayloadReaders() {
            return delegate.createInitialPayloadReaders();
        }

        @Nullable
        @Override
        public TsPayloadReader createPayloadReader(int streamType, TsPayloadReader.EsInfo esInfo) {
            if (SampleAes.isEncryptedStreamType(streamType)) {
                h264Encrypted |= streamType == SampleAes.STREAM_TYPE_H264;
                streamType = SampleAes.clearStreamType(streamType);
            }
            if (streamType == STREAM_TYPE_PRIVATE_PES || streamType == -1) {
                OpusTsReader opus = OpusTsReader.forDescriptors(esInfo.descriptorBytes);
                if (opus != null) {
                    return new PesReader(opus);
                }
            }
            return delegate.createPayloadReader(streamType, esInfo);
        }
    }

    /** PES packets with private data: the descriptors say what. */
    private static final int STREAM_TYPE_PRIVATE_PES = 0x06;

    /**
     * An FLV file's last tag time: the 4 bytes at the end are the last tag's
     * size, its header the timestamp (24 bits and an extension byte).
     */
    private long flvLastTimestampUs(TrackBytes reader, long length) {
        try {
            // The tail of a few bytes: a server that would send the file to reach it is not asked.
            capSkip(reader, avBudget);
            reader.open(length - 4);
            byte[] b = readUpTo(reader, 4);
            if (b.length != 4) {
                return 0;
            }
            long prev = ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
            long tag = length - 4 - prev;
            if (prev < 11 || tag < 9) {
                return 0;
            }
            capSkip(reader, avBudget);
            reader.open(tag + 4);
            byte[] t = readUpTo(reader, 4);
            if (t.length != 4) {
                return 0;
            }
            long ms = ((t[3] & 0xFFL) << 24) | ((t[0] & 0xFFL) << 16) | ((t[1] & 0xFFL) << 8) | (t[2] & 0xFFL);
            return ms * 1000L;
        } catch (IOException e) {
            return 0;
        }
    }

    private int peek(DefaultExtractorInput input, byte[] into) throws IOException {
        int got = 0;
        while (got < into.length) {
            checkRunning();
            int k = input.peek(into, got, into.length - got);
            if (k == C.RESULT_END_OF_INPUT) {
                break;
            }
            got += k;
        }
        return got;
    }

    /** The whole of what {@code input} holds, or null when it is larger than {@code max}. */
    @Nullable
    private byte[] readAll(ExtractorInput input, int max) throws IOException {
        byte[] buf = new byte[64 << 10];
        int got = 0;
        while (true) {
            checkRunning();
            if (got == buf.length) {
                if (buf.length >= max) {
                    return null;
                }
                buf = Arrays.copyOf(buf, (int) Math.min((long) buf.length * 2, max));
            }
            int k = input.read(buf, got, buf.length - got);
            if (k == C.RESULT_END_OF_INPUT) {
                break;
            }
            got += k;
        }
        return Arrays.copyOf(buf, got);
    }

    /** The head's printable start (after a BOM and whitespace), at most 512 chars. */
    static String leadingText(byte[] b, int n) {
        if (n >= 2 && ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFE
                || (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF)) {
            // UTF-16 with its byte order mark (a subtitle file from Windows).
            String t = new String(b, 0, Math.min(n, 1024) & ~1,
                    (b[0] & 0xFF) == 0xFF ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16BE);
            return t.substring(1).trim();
        }
        int p = 0;
        if (n >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
            p = 3;
        }
        while (p < n && (b[p] == ' ' || b[p] == '\t' || b[p] == '\r' || b[p] == '\n')) {
            p++;
        }
        int end = Math.min(n, p + 512);
        StringBuilder sb = new StringBuilder();
        for (int i = p; i < end; i++) {
            int c = b[i] & 0xFF;
            if (c < 0x09 || (c > 0x0D && c < 0x20)) {
                break;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }

    /** The whole of what was sniffed is text (no control bytes in its first KB). */
    static boolean looksLikeText(byte[] b, int n) {
        int end = Math.min(n, 1024);
        int p = 0;
        if (end >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
            p = 3;
        }
        if (p >= end) {
            return false;
        }
        for (int i = p; i < end; i++) {
            int c = b[i] & 0xFF;
            if (c < 0x09 || (c > 0x0D && c < 0x20)) {
                return false;
            }
        }
        char first = (char) (b[p] & 0xFF);
        return first == '<' || first == '{' || first == '[';
    }

    /** "1", a line break, then a "00:00:01,000 --> " cue time. */
    static boolean isSrt(String text) {
        int nl = text.indexOf('\n');
        if (nl <= 0 || nl > 12) {
            return false;
        }
        String first = text.substring(0, nl).trim();
        if (first.isEmpty() || !first.chars().allMatch(Character::isDigit)) {
            return false;
        }
        int next = text.indexOf('\n', nl + 1);
        String cue = next > 0 ? text.substring(nl + 1, next) : text.substring(nl + 1);
        return cue.matches("\\s*-?\\d{1,2}:\\d{2}:\\d{2}[,.]\\d{1,3}\\s*-->.*");
    }

    private static boolean isJpeg(byte[] b) {
        return (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF;
    }

    /** Whether {@code what} (a box type) appears in the first {@code n} bytes. */
    static boolean contains(byte[] b, int n, String what) {
        byte[] w = what.getBytes(StandardCharsets.ISO_8859_1);
        outer:
        for (int i = 0; i + w.length <= n; i++) {
            for (int k = 0; k < w.length; k++) {
                if (b[i + k] != w[k]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static boolean isTiff(byte[] b) {
        return (b[0] == 'I' && b[1] == 'I' && b[2] == 42 && b[3] == 0)
                || (b[0] == 'M' && b[1] == 'M' && b[2] == 0 && b[3] == 42);
    }

    private static String ascii(byte[] b, int off, int n) {
        return new String(b, off, n, StandardCharsets.ISO_8859_1);
    }

    /** FFmpeg's stream language tag is ISO 639-2 ("eng"); Media3's is BCP 47 ("en"). */
    @Nullable
    static String iso3(@Nullable String language) {
        if (language == null || language.isEmpty() || language.equals("und")) {
            return null;
        }
        try {
            return Locale.forLanguageTag(language).getISO3Language();
        } catch (MissingResourceException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- extractor output

    private static final class Track implements TrackOutput {
        final int type;
        @Nullable Format format;
        long durationUs = C.TIME_UNSET;
        private final byte[] scratch = new byte[64 << 10];

        /** What decrypts this track's samples, or null. */
        @Nullable private final SampleAes keys;
        private final Output output;

        Track(int type, Output output) {
            this.type = type;
            this.output = output;
            this.keys = output.sampleKeys;
        }

        @Override
        public void format(Format f) {
            format = f;
        }

        @Override
        public void durationUs(long d) {
            durationUs = d;
        }

        @Override
        public int sampleData(DataReader in, int len, boolean allowEndOfInput, int part) throws IOException {
            int n = in.read(scratch, 0, Math.min(len, scratch.length));
            if (n == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) {
                    return C.RESULT_END_OF_INPUT;
                }
                throw new EOFException();
            }
            keep(scratch, 0, n);
            return n;
        }

        @Override
        public void sampleData(ParsableByteArray src, int len, int part) {
            if (capturing) {
                keep(src.getData(), src.getPosition(), len);
            }
            src.skipBytes(len);
        }

        // A keyframe for a thumbnail (a video track, when wanted): the bytes
        // since the last sample's end, cut at each sample's metadata.
        boolean capturing;
        /** The keyframe is taken at or after this time from the first sample (0: the first). */
        long keyframeAfterUs;
        @Nullable Keyframe keyframe;
        /** The latest keyframe before {@link #keyframeAfterUs}: what a budget that ran out leaves. */
        @Nullable Keyframe earlier;
        /**
         * The last keyframe cut, not yet known whole: a TS reader hands over
         * a frame cut at the end of the input as if it were whole. The next
         * sample of the track proves it ended.
         */
        @Nullable private Keyframe unconfirmed;
        private boolean unconfirmedInTime;
        /**
         * The first I picture that is no IDR (broadcast streams with only
         * recovery points have no other): later pictures may lean on ones
         * before it, it does not. Second choice.
         */
        @Nullable Keyframe recovery;
        private byte[] pending = new byte[0];
        private int pendingLength;
        private long firstSampleUs = C.TIME_UNSET;

        private void keep(byte[] b, int off, int n) {
            if (!capturing || n <= 0) {
                return;
            }
            if (pendingLength + n > KEYFRAME_MAX_BYTES + (1 << 20)) {
                // Past any keyframe a tile needs: nothing kept of this sample.
                pendingLength = 0;
                return;
            }
            if (pendingLength + n > pending.length) {
                pending = Arrays.copyOf(pending, Math.max(pendingLength + n, pending.length * 2 + 4096));
            }
            System.arraycopy(b, off, pending, pendingLength, n);
            pendingLength += n;
        }

        /** After a seek inside a segment: nothing cut before it counts as whole. */
        void forgetPending() {
            unconfirmed = null;
            pendingLength = 0;
        }

        /** After a seek: the next keyframe is the one. */
        void acceptNext() {
            keyframeAfterUs = 0;
            firstSampleUs = C.TIME_UNSET;
            pendingLength = 0;
        }

        /** The frame before this sample ended where this one starts: it is whole. */
        private void confirm() {
            Keyframe k = unconfirmed;
            if (k == null) {
                return;
            }
            unconfirmed = null;
            int slices = output.ts ? slices(k) : IDR;
            if (slices == INTRA) {
                recovery = recovery != null ? recovery : k;
            } else if (slices == MIXED) {
                // Half of it is an earlier picture's.
                return;
            } else if (unconfirmedInTime) {
                keyframe = k;
                capturing = false;
                pending = new byte[0];
                pendingLength = 0;
            } else {
                earlier = k;
            }
        }

        /** At the end of an input that was not cut (a whole segment): the last frame is whole too. */
        void inputWasWhole() {
            confirm();
        }

        private static final int IDR = 0;
        private static final int INTRA = 1;
        private static final int MIXED = 2;

        /**
         * What an H.264 picture flagged in a TS is: an IDR picture, one of I
         * slices only, or one whose first slice alone is (a stream refreshed
         * a part of the picture at a time).
         */
        private static int slices(Keyframe k) {
            if (!MimeTypes.VIDEO_H264.equals(k.format.sampleMimeType)) {
                return IDR;
            }
            byte[] d = k.data;
            int found = INTRA;
            for (int i = IntraPicture.startCode(d, 0); i + 3 < d.length; i = IntraPicture.startCode(d, i + 3)) {
                int type = d[i + 3] & 0x1F;
                if (type == 5) {
                    return IDR;
                }
                if (type == 1 || type == 2) {
                    // first_mb_in_slice, then slice_type: 2, 4, 7 and 9 are I and SI.
                    IntraPicture.Bits b = new IntraPicture.Bits(d, i + 4, Math.min(d.length, i + 20));
                    b.ue();
                    int slice = b.ue() % 5;
                    if (slice != 2 && slice != 4) {
                        found = MIXED;
                    }
                }
            }
            return found;
        }

        private boolean decrypts(CryptoData crypto) {
            return keys != null && keys.keyFor(crypto.encryptionKey) != null;
        }

        /** A sample in the clear, as {@link HlsRemuxer} decrypts it. */
        private byte[] decrypted(byte[] sample, @Nullable CryptoData crypto) {
            if (keys != null && crypto != null) {
                int from = keys.decryptCommon(sample, 0, sample.length, crypto.cryptoMode == C.CRYPTO_MODE_AES_CTR,
                        crypto.encryptedBlocks, crypto.clearBlocks,
                        crypto.cryptoMode == C.CRYPTO_MODE_AES_CBC && !output.cbc1, crypto.encryptionKey);
                return Arrays.copyOfRange(sample, from, sample.length);
            }
            return keys != null && output.tsReaders != null && output.tsReaders.h264Encrypted
                    ? keys.decryptH264(sample, 0, sample.length) : sample;
        }

        private void cut(long timeUs, int flags, int size, int offset, @Nullable CryptoData crypto) {
            confirm();
            if (!capturing) {
                return;
            }
            int end = pendingLength - offset;
            int start = end - size;
            if ((flags & C.BUFFER_FLAG_KEY_FRAME) != 0 && start >= 0 && size > 0
                    && size <= KEYFRAME_MAX_BYTES && format != null) {
                if (firstSampleUs == C.TIME_UNSET) {
                    firstSampleUs = timeUs;
                }
                byte[] frame = decrypted(Arrays.copyOfRange(pending, start, end), crypto);
                Format keyFormat = format.drmInitData != null
                        ? format.buildUpon().setDrmInitData(null).build() : format;
                if (InbandParameterSets.needed(format)) {
                    // avc3 / hev1 with an empty config: the keyframe's own sets.
                    InbandParameterSets.Collector sets = new InbandParameterSets.Collector(format);
                    sets.add(frame, 0, frame.length);
                    Format built = sets.format(keyFormat);
                    if (built != null) {
                        keyFormat = built;
                    }
                }
                unconfirmed = new Keyframe(keyFormat, frame, timeUs);
                unconfirmedInTime = timeUs - firstSampleUs >= keyframeAfterUs;
            } else if (firstSampleUs == C.TIME_UNSET && start >= 0) {
                firstSampleUs = timeUs;
            }
            // The bytes after the sample belong to the next one.
            if (end < 0 || offset < 0) {
                // Part of it was dropped (past the size kept): start over.
                pendingLength = 0;
                return;
            }
            if (offset > 0) {
                System.arraycopy(pending, end, pending, 0, offset);
            }
            pendingLength = offset;
        }

        /** Samples seen: a raw audio file's bitrate is measured on them. */
        int samples;
        long sampleBytes;
        long firstTimeUs = C.TIME_UNSET;
        long lastTimeUs = C.TIME_UNSET;

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData cryptoData) {
            if (capturing) {
                if (cryptoData != null && !decrypts(cryptoData)) {
                    // Encrypted samples with no key: no picture from them.
                    capturing = false;
                    pending = new byte[0];
                    pendingLength = 0;
                } else {
                    cut(timeUs, flags, size, offset, cryptoData);
                }
            }
            samples++;
            sampleBytes += size;
            if (firstTimeUs == C.TIME_UNSET) {
                firstTimeUs = timeUs;
            }
            lastTimeUs = timeUs;
        }

        /** Bits per second over the samples seen, or 0 for fewer than two. */
        long measuredBitrate() {
            if (samples < 2 || lastTimeUs <= firstTimeUs) {
                return 0;
            }
            // The span covers samples - 1 frame lengths; the bytes, samples of them.
            double perFrameUs = (double) (lastTimeUs - firstTimeUs) / (samples - 1);
            return (long) (sampleBytes * 8.0 * 1_000_000.0 / (perFrameUs * samples));
        }
    }

    private static final class Output implements ExtractorOutput {
        final List<Track> tracks = new ArrayList<>();
        boolean tracksEnded;
        boolean seekMapSeen;
        /** The duration is a guess from the first frame's bitrate (no Xing, VBRI, header). */
        boolean durationGuessed;
        long durationUs = C.TIME_UNSET;
        /** Where the first frame is (after an ID3 tag, a junk prefix). */
        long firstDataPosition;
        /** Raw audio: read this many frames before the duration is worked out. */
        int wantSamples;
        /** MP3: a duration Media3 took from the first frame's bitrate is measured instead. */
        boolean measureGuess;
        /** A video keyframe is wanted this far in (-1: none wanted). */
        long keyframeAfterUs = -1;
        /** The keyframe's time is at most a tenth of the file (the default, not a Regenerate's). */
        boolean keyframeAtTenth;
        @Nullable SeekMap seekMap;
        /** What decrypts the samples (SAMPLE-AES, ClearKey), how cbc1 chains, and what the TS says. */
        @Nullable SampleAes sampleKeys;
        boolean cbc1;
        @Nullable ProbeTsReaders tsReaders;
        /** MPEG-TS, whose reader flags any picture of I slices ({@link Track#recovery}). */
        boolean ts;

        @Override
        public TrackOutput track(int id, int type) {
            Track t = new Track(type, this);
            if (keyframeAfterUs >= 0 && type == C.TRACK_TYPE_VIDEO && !hasVideoTrack()) {
                t.capturing = true;
                t.keyframeAfterUs = keyframeAfterUs;
            }
            tracks.add(t);
            return t;
        }

        private boolean hasVideoTrack() {
            for (Track t : tracks) {
                if (t.type == C.TRACK_TYPE_VIDEO) return true;
            }
            return false;
        }

        /** The keyframe wanted, else the latest one before its time, else null. */
        @Nullable
        Keyframe keyframe() {
            for (Track t : tracks) {
                if (t.type == C.TRACK_TYPE_VIDEO) {
                    return t.keyframe != null ? t.keyframe : t.earlier != null ? t.earlier : t.recovery;
                }
            }
            return null;
        }

        /** Still reading for a keyframe (or for the sample that proves one whole). */
        boolean wantsKeyframe() {
            for (Track t : tracks) {
                if (t.capturing) return true;
            }
            return false;
        }

        /** The input ended where the source does (a segment read whole). */
        void inputWasWhole() {
            for (Track t : tracks) {
                t.inputWasWhole();
            }
        }

        void acceptNextKeyframe() {
            for (Track t : tracks) {
                if (t.capturing) t.acceptNext();
            }
        }

        void forgetPending() {
            for (Track t : tracks) {
                if (t.capturing) t.forgetPending();
            }
        }

        @Override
        public void endTracks() {
            tracksEnded = true;
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            this.seekMap = seekMap;
            seekMapSeen = true;
            durationGuessed = seekMap instanceof ConstantBitrateSeekMap;
            firstDataPosition = Math.max(0, seekMap.getSeekPoints(0).first.position);
            long d = seekMap.getDurationUs();
            if (d != C.TIME_UNSET && d > 0) {
                durationUs = d;
            }
        }

        boolean anyFormat() {
            for (Track t : tracks) {
                if (t.format != null) return true;
            }
            return false;
        }

        boolean declaredWithoutFormat() {
            for (Track t : tracks) {
                if (t.format == null && (t.type == C.TRACK_TYPE_AUDIO || t.type == C.TRACK_TYPE_VIDEO)) return true;
            }
            return false;
        }

        boolean videoWithoutFormat() {
            for (Track t : tracks) {
                if (t.type == C.TRACK_TYPE_VIDEO && t.format == null) return true;
            }
            return false;
        }

        /** Every track named and described, and the length known. */
        boolean complete() {
            if (!tracksEnded || !seekMapSeen || tracks.isEmpty()) {
                return false;
            }
            for (Track t : tracks) {
                if (t.format == null && CodecNames.mediaType(t.type) != 0) {
                    return false;
                }
            }
            if (keyframeAfterUs >= 0 && wantsKeyframe()) {
                return false;
            }
            if (wantSamples > 0 && ((measureGuess && durationGuessed) || durationUs == C.TIME_UNSET)) {
                for (Track t : tracks) {
                    if (t.type == C.TRACK_TYPE_AUDIO && t.samples < wantSamples) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** The audio track's bitrate measured over the frames read, or 0. */
        long measuredAudioBitrate() {
            for (Track t : tracks) {
                if (t.type == C.TRACK_TYPE_AUDIO) {
                    return t.measuredBitrate();
                }
            }
            return 0;
        }
    }

    /** A byte array as a Media3 DataReader (a segment's head). */
    private static final class ByteReader implements DataReader {
        private final byte[] data;
        private int pos;

        ByteReader(byte[] data) {
            this.data = data;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (length == 0) {
                return 0;
            }
            if (pos >= data.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int n = Math.min(length, data.length - pos);
            System.arraycopy(data, pos, buffer, offset, n);
            pos += n;
            return n;
        }
    }
}
