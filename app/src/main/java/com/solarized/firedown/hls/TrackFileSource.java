package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.flac.FlacExtractor;
import androidx.media3.extractor.flv.FlvExtractor;
import androidx.media3.extractor.mp3.Mp3Extractor;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.ogg.OggExtractor;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.AdtsExtractor;
import androidx.media3.extractor.ts.TsExtractor;

import com.google.common.collect.ImmutableList;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import okhttp3.OkHttpClient;

/**
 * One track of a whole file over HTTP (a DASH SegmentBase track: Bilibili's
 * {@code .m4s}, Meta's DASH tracks, a page's {@code video.mp4} plus
 * {@code audio.m4a}), streamed through Media3's extractor for its container:
 * fragmented MP4, classic MP4, Matroska/WebM, MPEG-TS, FLV, Ogg, FLAC, raw
 * MP3 or ADTS, chosen by Media3's own sniff. Only the first track of the
 * wanted type is kept.
 *
 * <p>Pull model ({@link #advance()}): each call reads until at least one
 * sample is queued or the file ends, so two sources can be interleaved by
 * time without either being held whole. Memory: the extractor's buffers and
 * the samples of one read.
 *
 * <p>Seeks the extractor asks for (a classic MP4's moov at the end) become a
 * new HTTP request at that offset; a forward seek under {@link #SKIP_LIMIT}
 * is read through instead.
 *
 * <p>fMP4 edit lists are applied here from the moov ({@link Mp4EditLists}),
 * as the HLS path does; Mp4Extractor applies its own.
 *
 * <p>A file on the phone ({@link #local}, the audio extraction) is read the
 * same way through {@link LocalBytes}, with the default-flagged track of the wanted type
 * rather than the first, an fMP4 audio edit kept as the format's encoder
 * delay instead of a shift, and each Opus block's DiscardPadding kept.
 */
@OptIn(markerClass = UnstableApi.class)
final class TrackFileSource implements Closeable {

    /** A forward seek shorter than this is read through, not a new request. */
    static final long SKIP_LIMIT = 1L << 20;
    /** Bytes looked through for a moov at the start of an MP4. */
    private static final int MOOV_PEEK_LIMIT = 4 << 20;
    /** A sample of this many bytes is not media this path holds in memory. */
    private static final int MAX_SAMPLE_BYTES = 32 << 20;

    /** A sample read, on the file's own clock. */
    static final class Sample {
        final byte[] data;
        final long timeUs;
        final int flags;
        /** Matroska DiscardPadding of an Opus block (nanoseconds), else 0. */
        final long discardPaddingNs;

        Sample(byte[] data, long timeUs, int flags) {
            this(data, timeUs, flags, 0);
        }

        Sample(byte[] data, long timeUs, int flags, long discardPaddingNs) {
            this.data = data;
            this.timeUs = timeUs;
            this.flags = flags;
            this.discardPaddingNs = discardPaddingNs;
        }
    }

    private final TrackBytes reader;
    private final int wantType;
    private final boolean local;
    /** Every track of the wanted type, in the order the extractor named them. */
    private final List<Track> candidates = new ArrayList<>();
    @Nullable private Track chosen;
    private long durationUs = C.TIME_UNSET;
    /** The extractor has named every track. */
    private boolean tracksEnded;
    private final ArrayDeque<Sample> queue = new ArrayDeque<>();
    @Nullable private Extractor extractor;
    private ExtractorInput input;
    private final PositionHolder seek = new PositionHolder();
    @Nullable private Format format;
    private long editOffsetUs;
    /** The moov's sample entries of the wanted type, in trak order; null when none was read. */
    @Nullable private List<byte[]> sourceEntries;
    /** A classic MP4 whose moov was not at the start: looked for at the end once. */
    private boolean moovAtEndPending;
    @Nullable private volatile TrackBytes sideReader;
    private boolean ended;

    TrackFileSource(OkHttpClient client, Map<String, String> headers, String url, int wantType) {
        this(new HttpReader(client, headers, url), wantType, false);
    }

    /**
     * @param local a file on the phone: more containers, the default track
     *              (see the class comment)
     */
    TrackFileSource(TrackBytes reader, int wantType, boolean local) {
        this.reader = reader;
        this.wantType = wantType;
        this.local = local;
    }

    /**
     * Opens the file and picks its extractor. Throws
     * {@link HlsUnsupportedException} for a container this path does not read.
     */
    void open() throws IOException, HlsUnsupportedException {
        reader.open(0);
        input = new DefaultExtractorInput(reader, 0, reader.length());
        List<Extractor> sniffed = new ArrayList<>(Arrays.asList(
                new MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED,
                        MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES
                                | MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA),
                new FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED,
                        FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS
                                | FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                        null, null, ImmutableList.of(), null),
                new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED,
                        Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA)));
        // Containers a page serves as one file, a file on the phone and a
        // track of a merge alike (a TS track's duration read is a few ranged
        // requests). The raw audio sniffs come last: they scan for sync words.
        sniffed.add(new TsExtractor());
        sniffed.add(new FlvExtractor());
        sniffed.add(new OggExtractor());
        sniffed.add(new FlacExtractor());
        sniffed.add(new Mp3Extractor());
        sniffed.add(new AdtsExtractor());
        for (Extractor e : sniffed) {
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
        if (extractor == null) {
            throw HlsUnsupportedException.notHls("a container this path does not read");
        }
        if (extractor instanceof FragmentedMp4Extractor || extractor instanceof Mp4Extractor) {
            // A moov at the start (fragmented, or a classic file written for
            // streaming): the wanted track's own sample entry, and for a
            // fragmented file its edit lists. A moov at the end is not peeked.
            byte[] moov = peekMoov(input);
            if (moov != null) {
                sourceEntries = entriesOf(moov);
            } else if (extractor instanceof Mp4Extractor) {
                moovAtEndPending = true;
            }
            Mp4EditLists edits = moov != null && extractor instanceof FragmentedMp4Extractor
                    ? Mp4EditLists.parse(moov) : null;
            if (edits != null) {
                editOffsetUs = wantType == C.TRACK_TYPE_VIDEO ? edits.videoOffsetUs : edits.audioOffsetUs;
            }
        }
        if (extractor instanceof MatroskaExtractor) {
            peekMatroskaHead(input);
        }
        extractor.init(new Output());
    }

    @Nullable private Map<Long, Long> codecDelays;

    /** The head of the file read for the Matroska tracks' CodecDelay (the Tracks come before any Cluster). */
    static final int MATROSKA_HEAD_BYTES = 256 << 10;

    private void peekMatroskaHead(ExtractorInput in) throws IOException {
        byte[] head = new byte[MATROSKA_HEAD_BYTES];
        int got = 0;
        try {
            while (got < head.length) {
                int r = in.peek(head, got, head.length - got);
                if (r == C.RESULT_END_OF_INPUT) {
                    break;
                }
                got += r;
            }
        } finally {
            in.resetPeekPosition();
        }
        codecDelays = MatroskaDelays.parse(head, got);
        cuesOffset = MatroskaDelays.cuesOffset(head, got);
    }

    /** Where a Matroska file's Cues start, or -1. */
    private long cuesOffset = -1;

    boolean isMatroska() {
        return extractor instanceof MatroskaExtractor;
    }

    /** An MP4 (classic or fragmented): its duration is the track's edit length. */
    boolean isMp4() {
        return extractor instanceof Mp4Extractor || extractor instanceof FragmentedMp4Extractor;
    }

    /** The tail read for a Matroska track's last DiscardPadding. */
    static final int MATROSKA_TAIL_BYTES = 64 << 10;

    /**
     * The DiscardPadding of the chosen Matroska track's last block, ns, or 0:
     * Media3 passes it on for Opus only. A file on the phone only (one more
     * read of its tail).
     */
    long lastDiscardPaddingNs() {
        Track t = chosen;
        long length = reader.length();
        if (t == null || !local || !(extractor instanceof MatroskaExtractor) || length <= 0) {
            return 0;
        }
        long found = discardBefore(length, t.id);
        if (found < 0 && cuesOffset > 0 && cuesOffset < length) {
            // The Cues after the last Cluster filled the tail: the bytes before them.
            found = discardBefore(cuesOffset, t.id);
        }
        return Math.max(0, found);
    }

    /** The DiscardPadding of the track's last BlockGroup in the 64 KB before {@code end}; -1: none found. */
    private long discardBefore(long end, int track) {
        int n = (int) Math.min(MATROSKA_TAIL_BYTES, end);
        byte[] tail = new byte[n];
        TrackBytes r = reader.another();
        try {
            r.open(end - n);
            int got = 0;
            while (got < n) {
                int k = r.read(tail, got, n - got);
                if (k == C.RESULT_END_OF_INPUT) {
                    break;
                }
                got += k;
            }
            return MatroskaDelays.lastDiscardPaddingNs(tail, got, track);
        } catch (IOException e) {
            return -1;
        } finally {
            r.close();
        }
    }

    /**
     * The chosen track's CodecDelay, ns (the samples a decoder drops at the
     * start of a Matroska track), or 0.
     */
    long codecDelayNs() {
        Track t = chosen;
        if (t == null || codecDelays == null) {
            return 0;
        }
        Long d = codecDelays.get((long) t.id);
        return d != null ? d : 0;
    }

    /** From here on an outage is waited out ({@link Patience}). */
    void waitOutages() {
        reader.waitOutages();
    }

    /** The wanted track's format once the extractor has seen it, else null. */
    @Nullable
    Format format() {
        return format;
    }

    /**
     * The wanted track's duration as its container states it (an MP4 track's
     * edit length), else the file's, else {@code C.TIME_UNSET}.
     */
    long durationUs() {
        Track t = chosen;
        if (t != null && t.ownDurationUs != C.TIME_UNSET && t.ownDurationUs > 0) {
            return t.ownDurationUs;
        }
        return durationUs;
    }

    /**
     * Whether the extractor appends Android's 4-byte sample count to each
     * Vorbis packet (Matroska, Ogg); an MP4's Vorbis packets are as stored.
     */
    boolean vorbisSamplesCarryCount() {
        return extractor instanceof MatroskaExtractor || extractor instanceof OggExtractor;
    }

    /** The file ended before its container named its tracks (an MP4 whose moov was lost). */
    boolean endedBeforeTracks() {
        return ended && !tracksEnded && candidates.isEmpty();
    }

    /**
     * The file has no track of the wanted type: the extractor named its tracks
     * without one, or the file ended.
     */
    boolean noWantedTrack() {
        return candidates.isEmpty() && (tracksEnded || ended);
    }

    /**
     * The wanted track's sample entry in an MP4 whose moov is at the start
     * (encryption wrapper removed), else null.
     */
    @Nullable
    byte[] sourceEntry() {
        List<byte[]> entries = sourceEntries;
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        // The chosen track's own entry: over HTTP always the first; locally
        // the default track may be another, matched by its place among the
        // tracks of the type (Mp4Extractor names them in trak order). When
        // the counts differ (a trak Media3 skipped), only the first is sure.
        int index = chosen != null ? candidates.indexOf(chosen) : 0;
        if (index > 0 && entries.size() != candidates.size()) {
            return null;
        }
        return index >= 0 && index < entries.size() ? entries.get(index) : null;
    }

    /**
     * As {@link #sourceEntry()}, also reading a classic MP4's moov after its
     * mdat (the top-level boxes walked with ranged reads: a few small
     * requests), for a codec that needs the entry. Null when there is none.
     */
    @Nullable
    byte[] sourceEntryReadingEnd() throws IOException {
        if (sourceEntries == null && moovAtEndPending) {
            moovAtEndPending = false;
            byte[] moov = moovAtEnd();
            if (moov != null) {
                sourceEntries = entriesOf(moov);
            }
        }
        return sourceEntry();
    }

    private List<byte[]> entriesOf(byte[] moov) {
        List<byte[]> out = new ArrayList<>();
        for (SourceSampleEntry.Track t : SourceSampleEntry.tracks(moov)) {
            if (t.type == wantType) {
                out.add(t.entry);
            }
        }
        return out;
    }

    /** A moov this path reads from the end at most (a long film's tables). */
    private static final int MOOV_END_LIMIT = 32 << 20;

    @Nullable
    private byte[] moovAtEnd() throws IOException {
        long length = reader.length();
        if (length <= 0) {
            return null;
        }
        TrackBytes r = reader.another();
        sideReader = r;
        try {
            byte[] h = new byte[16];
            long p = 0;
            for (int boxes = 0; boxes < 64 && p + 8 <= length; boxes++) {
                r.open(p);
                if (!readFully(r, h, 0, 8)) {
                    return null;
                }
                long size = ((h[0] & 0xFFL) << 24) | ((h[1] & 0xFFL) << 16)
                        | ((h[2] & 0xFFL) << 8) | (h[3] & 0xFFL);
                int headerSize = 8;
                if (size == 1) {
                    if (!readFully(r, h, 8, 8)) {
                        return null;
                    }
                    size = 0;
                    for (int k = 8; k < 16; k++) {
                        size = (size << 8) | (h[k] & 0xFFL);
                    }
                    headerSize = 16;
                } else if (size == 0) {
                    size = length - p;
                }
                if (size < headerSize || p + size > length) {
                    return null;
                }
                if (new String(h, 4, 4, StandardCharsets.ISO_8859_1).equals("moov")) {
                    if (size > MOOV_END_LIMIT) {
                        return null;
                    }
                    byte[] box = new byte[(int) size];
                    System.arraycopy(h, 0, box, 0, headerSize);
                    return readFully(r, box, headerSize, (int) size - headerSize) ? box : null;
                }
                p += size;
            }
            return null;
        } finally {
            sideReader = null;
            r.close();
        }
    }

    private static boolean readFully(TrackBytes r, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = r.read(b, off, len);
            if (n < 0) {
                return false;
            }
            off += n;
            len -= n;
        }
        return true;
    }

    /** The next queued sample without removing it, or null. */
    @Nullable
    Sample peek() {
        return queue.peekFirst();
    }

    @Nullable
    Sample poll() {
        return queue.pollFirst();
    }

    boolean ended() {
        return ended && queue.isEmpty();
    }

    long bytesRead() {
        return reader.bytesRead();
    }

    long length() {
        return reader.length();
    }

    /** Reads until a sample is queued or the file ends. */
    void advance() throws IOException, HlsUnsupportedException {
        Extractor e = extractor;
        if (e == null) {
            throw new IllegalStateException("not open");
        }
        while (queue.isEmpty() && !ended) {
            if (local && tracksEnded && candidates.isEmpty()) {
                // Nothing of the wanted type: the rest of the file is not read.
                return;
            }
            int result;
            try {
                result = e.read(input, seek);
            } catch (Unsupported u) {
                throw u.reason;
            } catch (EOFException eof) {
                // The bytes ended inside a box or a block: a connection that
                // closed cleanly mid-file, not the end of the track.
                throw new IOException("track file cut short at " + reader.position(), eof);
            }
            if (result == Extractor.RESULT_END_OF_INPUT) {
                ended = true;
            } else if (result == Extractor.RESULT_SEEK) {
                seekTo(seek.position);
            }
        }
    }

    private void seekTo(long to) throws IOException {
        long at = input.getPosition();
        if (to >= at && to - at <= SKIP_LIMIT && (reader.length() == C.LENGTH_UNSET || to < reader.length())) {
            input.skipFully((int) (to - at));
            return;
        }
        if (reader.length() != C.LENGTH_UNSET && to >= reader.length()) {
            // A seek to the end (a box running to the end of the file): no
            // request, which a server would answer 416; the reader reads as ended.
            reader.parkAt(to);
        } else {
            reader.open(to);
        }
        input = new DefaultExtractorInput(reader, to, reader.length());
    }

    void stop() {
        reader.stop();
        TrackBytes side = sideReader;
        if (side != null) {
            side.stop();
        }
    }

    @Override
    public void close() {
        Extractor e = extractor;
        if (e != null) {
            e.release();
        }
        reader.close();
    }

    /** The top-level moov of an MP4, peeked from the start, or null. */
    @Nullable
    private static byte[] peekMoov(ExtractorInput in) throws IOException {
        try {
            return peekMoovOrThrow(in);
        } catch (EOFException e) {
            return null;
        } finally {
            in.resetPeekPosition();
        }
    }

    @Nullable
    private static byte[] peekMoovOrThrow(ExtractorInput in) throws IOException {
        {
            byte[] header = new byte[16];
            long peeked = 0;
            while (peeked < MOOV_PEEK_LIMIT) {
                if (!in.peekFully(header, 0, 8, true)) {
                    return null;
                }
                long size = ((header[0] & 0xFFL) << 24) | ((header[1] & 0xFFL) << 16)
                        | ((header[2] & 0xFFL) << 8) | (header[3] & 0xFFL);
                String type = new String(header, 4, 4, StandardCharsets.ISO_8859_1);
                int headerSize = 8;
                if (size == 1) {
                    in.peekFully(header, 8, 8);
                    size = 0;
                    for (int k = 8; k < 16; k++) {
                        size = (size << 8) | (header[k] & 0xFFL);
                    }
                    headerSize = 16;
                }
                if (size < headerSize) {
                    return null;
                }
                if (type.equals("moov")) {
                    if (size > MOOV_PEEK_LIMIT) {
                        return null;
                    }
                    byte[] box = new byte[(int) size];
                    System.arraycopy(header, 0, box, 0, headerSize);
                    in.peekFully(box, headerSize, (int) size - headerSize);
                    return box;
                }
                if (type.equals("moof") || type.equals("mdat")) {
                    return null;
                }
                if (peeked + size > MOOV_PEEK_LIMIT) {
                    // Peeking buffers what it passes: a large box before the
                    // moov (uuid, free) is not held; the edit lists are skipped.
                    return null;
                }
                in.advancePeekPosition((int) (size - headerSize));
                peeked += size;
            }
            return null;
        }
    }

    private static final class Unsupported extends RuntimeException {
        final HlsUnsupportedException reason;

        Unsupported(HlsUnsupportedException reason) {
            super(reason);
            this.reason = reason;
        }
    }

    private final class Output implements ExtractorOutput {
        @Override
        public TrackOutput track(int id, int type) {
            if (type != wantType) {
                return new Discard();
            }
            if (!local) {
                // Over HTTP the first track of the type, as always.
                if (!candidates.isEmpty()) {
                    return new Discard();
                }
                Track t = new Track(id);
                candidates.add(t);
                chosen = t;
                return t;
            }
            Track t = new Track(id);
            candidates.add(t);
            return t;
        }

        @Override
        public void endTracks() {
            tracksEnded = true;
            if (chosen != null || candidates.isEmpty()) {
                return;
            }
            for (Track t : candidates) {
                if (t.own == null) {
                    // A format still to come (MPEG-TS finds it in the stream):
                    // the first sample decides.
                    return;
                }
            }
            choose();
        }

        @Override
        public void seekMap(SeekMap seekMap) {
            long d = seekMap.getDurationUs();
            if (d != C.TIME_UNSET && d > 0) {
                durationUs = d;
            }
        }
    }

    /**
     * The track to keep among the wanted type's: the one the container marks
     * default, never one describing the video (an audio description) while
     * another exists, else the first.
     */
    private void choose() {
        // Only tracks whose format is known can be told apart (MPEG-TS sends
        // a stream's format with its first frame): an audio description
        // whose format is still to come is not taken for a plain track.
        List<Track> known = new ArrayList<>();
        for (Track t : candidates) {
            if (t.own != null) {
                known.add(t);
            }
        }
        chosen = pick(known.isEmpty() ? candidates : known);
        if (chosen.own != null) {
            format = adjusted(chosen.own);
        }
    }

    static <T extends HasFormat> T pick(List<T> tracks) {
        T firstPlain = null;
        for (T t : tracks) {
            Format f = t.format();
            boolean describes = f != null && (f.roleFlags & C.ROLE_FLAG_DESCRIBES_VIDEO) != 0;
            if (describes) {
                continue;
            }
            if (f != null && (f.selectionFlags & C.SELECTION_FLAG_DEFAULT) != 0) {
                return t;
            }
            if (firstPlain == null) {
                firstPlain = t;
            }
        }
        return firstPlain != null ? firstPlain : tracks.get(0);
    }

    /** A track with a format, for {@link #pick}. */
    interface HasFormat {
        @Nullable
        Format format();
    }

    /**
     * The format as written: for a local fMP4 audio track whose edit list skips
     * the start (AAC priming), that skip as the encoder delay, the samples
     * kept (Mp4Extractor reports a classic MP4's the same way).
     */
    private Format adjusted(Format f) {
        if (local && wantType == C.TRACK_TYPE_AUDIO && editOffsetUs < 0 && f.sampleRate > 0
                && f.encoderDelay == 0) {
            long delay = Math.round(-editOffsetUs * (double) f.sampleRate / C.MICROS_PER_SECOND);
            if (delay > 0 && delay <= Integer.MAX_VALUE) {
                return f.buildUpon().setEncoderDelay((int) delay).build();
            }
        }
        return f;
    }

    /** Collects the samples of one track of the wanted type; only the chosen one keeps them. */
    private final class Track implements TrackOutput, HasFormat {
        /** The extractor's id for it (a Matroska TrackNumber). */
        final int id;
        private byte[] data = new byte[64 * 1024];
        private int length;
        @Nullable Format own;
        long ownDurationUs = C.TIME_UNSET;

        Track(int id) {
            this.id = id;
        }

        @Override
        public void durationUs(long durationUs) {
            ownDurationUs = durationUs;
        }

        @Override
        @Nullable
        public Format format() {
            return own;
        }

        @Override
        public void format(Format f) {
            if (own != null && chosen == this && !sameDescription(own, f)) {
                // A whole-track file with a second sample description: the
                // MP4 has one per track, written now it would be decoded wrong.
                throw new Unsupported(new HlsUnsupportedException("the track changes its sample description"));
            }
            own = f;
            if (chosen == this) {
                format = adjusted(f);
            }
        }

        @Override
        public int sampleData(DataReader in, int len, boolean allowEndOfInput, int part)
                throws IOException {
            ensure(len);
            int n = in.read(data, length, len);
            if (n == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) {
                    return C.RESULT_END_OF_INPUT;
                }
                throw new EOFException();
            }
            length += n;
            return n;
        }

        @Override
        public void sampleData(ParsableByteArray src, int len, int part) {
            ensure(len);
            src.readBytes(data, length, len);
            length += len;
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset,
                                   @Nullable CryptoData cryptoData) {
            if (chosen == null) {
                choose();
            }
            int start = length - offset - size;
            if (start < 0 || size < 0) {
                throw new IllegalStateException("sample outside its data");
            }
            if (chosen != this) {
                // Another track of the type: read and dropped.
                System.arraycopy(data, start + size, data, 0, offset);
                length = offset;
                return;
            }
            if (cryptoData != null || (flags & C.BUFFER_FLAG_ENCRYPTED) != 0) {
                boolean drm = HlsRemuxer.isDrmSystem(own != null ? own.drmInitData : null);
                throw new Unsupported(HlsUnsupportedException.encrypted(drm,
                        drm ? "samples protected by a DRM system" : "encrypted samples with no key"));
            }
            if (timeUs != C.TIME_UNSET) {
                int from = start;
                int to = start + size;
                long discardNs = 0;
                if ((flags & C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA) != 0 && size >= 4) {
                    // [4-byte frame size][frame][supplemental: WebM BlockAdditions
                    // or DiscardPadding]: only the frame goes into the MP4.
                    int frame = ((data[start] & 0xFF) << 24) | ((data[start + 1] & 0xFF) << 16)
                            | ((data[start + 2] & 0xFF) << 8) | (data[start + 3] & 0xFF);
                    if (frame >= 0 && frame <= size - 4) {
                        from = start + 4;
                        to = from + frame;
                        if (wantType == C.TRACK_TYPE_AUDIO && start + size - to == 8) {
                            // Matroska writes an Opus block's DiscardPadding so:
                            // 8 bytes, little-endian nanoseconds.
                            discardNs = ByteBuffer.wrap(data, to, 8)
                                    .order(ByteOrder.LITTLE_ENDIAN).getLong();
                        }
                    }
                }
                // Local audio keeps its own clock: an fMP4 edit became the
                // encoder delay (adjusted), not a shift.
                long shift = local && wantType == C.TRACK_TYPE_AUDIO ? 0 : editOffsetUs;
                queue.addLast(new Sample(Arrays.copyOfRange(data, from, to),
                        timeUs + shift, flags & ~C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA,
                        Math.max(0, discardNs)));
            }
            System.arraycopy(data, start + size, data, 0, offset);
            length = offset;
        }

        private void ensure(int more) {
            if (length + more > data.length) {
                if (length + more > MAX_SAMPLE_BYTES) {
                    throw new Unsupported(new HlsUnsupportedException("a sample over "
                            + MAX_SAMPLE_BYTES + " bytes"));
                }
                int size = data.length;
                while (length + more > size) {
                    size *= 2;
                }
                data = Arrays.copyOf(data, size);
            }
        }
    }

    private static boolean sameDescription(Format a, Format b) {
        if (a.sampleMimeType == null || !a.sampleMimeType.equals(b.sampleMimeType)
                || a.width != b.width || a.height != b.height
                || a.sampleRate != b.sampleRate || a.channelCount != b.channelCount
                || a.initializationData.size() != b.initializationData.size()) {
            return false;
        }
        for (int i = 0; i < a.initializationData.size(); i++) {
            if (!Arrays.equals(a.initializationData.get(i), b.initializationData.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** Reads past the tracks this source does not keep. */
    private static final class Discard implements TrackOutput {
        private final byte[] skip = new byte[16 * 1024];

        @Override
        public void format(Format format) {
        }

        @Override
        public int sampleData(DataReader in, int len, boolean allowEndOfInput, int part)
                throws IOException {
            int n = in.read(skip, 0, Math.min(len, skip.length));
            if (n == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) {
                    return C.RESULT_END_OF_INPUT;
                }
                throw new EOFException();
            }
            return n;
        }

        @Override
        public void sampleData(ParsableByteArray src, int len, int part) {
            src.skipBytes(len);
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset,
                                   @Nullable CryptoData cryptoData) {
        }
    }
}
