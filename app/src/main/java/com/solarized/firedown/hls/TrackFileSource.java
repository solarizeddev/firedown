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
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.text.SubtitleParser;

import com.google.common.collect.ImmutableList;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;

import okhttp3.OkHttpClient;

/**
 * One track of a whole file over HTTP (a DASH SegmentBase track: Bilibili's
 * {@code .m4s}, Meta's DASH tracks, a page's {@code video.mp4} plus
 * {@code audio.m4a}), streamed through Media3's extractor for its container:
 * fragmented MP4, classic MP4, or Matroska/WebM, chosen by Media3's own sniff.
 * Only the first track of the wanted type is kept.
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

        Sample(byte[] data, long timeUs, int flags) {
            this.data = data;
            this.timeUs = timeUs;
            this.flags = flags;
        }
    }

    private final HttpReader reader;
    private final int wantType;
    private final ArrayDeque<Sample> queue = new ArrayDeque<>();
    @Nullable private Extractor extractor;
    private ExtractorInput input;
    private final PositionHolder seek = new PositionHolder();
    @Nullable private Format format;
    private long editOffsetUs;
    @Nullable private byte[] sourceEntry;
    private final OkHttpClient client;
    private final Map<String, String> headers;
    private final String url;
    /** A classic MP4 whose moov was not at the start: looked for at the end once. */
    private boolean moovAtEndPending;
    @Nullable private volatile HttpReader sideReader;
    private boolean ended;
    private boolean claimed;

    TrackFileSource(OkHttpClient client, Map<String, String> headers, String url, int wantType) {
        this.reader = new HttpReader(client, headers, url);
        this.wantType = wantType;
        this.client = client;
        this.headers = headers;
        this.url = url;
    }

    /**
     * Opens the file and picks its extractor. Throws
     * {@link HlsUnsupportedException} for a container this path does not read.
     */
    void open() throws IOException, HlsUnsupportedException {
        reader.open(0);
        input = new DefaultExtractorInput(reader, 0, reader.length());
        Extractor[] candidates = {
                new MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED,
                        MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES
                                | MatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA),
                new FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED,
                        FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS
                                | FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                        null, null, ImmutableList.of(), null),
                new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED,
                        Mp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA),
        };
        for (Extractor e : candidates) {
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
            throw HlsUnsupportedException.notHls("not MP4 or WebM");
        }
        if (extractor instanceof FragmentedMp4Extractor || extractor instanceof Mp4Extractor) {
            // A moov at the start (fragmented, or a classic file written for
            // streaming): the wanted track's own sample entry, and for a
            // fragmented file its edit lists. A moov at the end is not peeked.
            byte[] moov = peekMoov(input);
            if (moov != null) {
                sourceEntry = entryOf(moov);
            } else if (extractor instanceof Mp4Extractor) {
                moovAtEndPending = true;
            }
            Mp4EditLists edits = moov != null && extractor instanceof FragmentedMp4Extractor
                    ? Mp4EditLists.parse(moov) : null;
            if (edits != null) {
                editOffsetUs = wantType == C.TRACK_TYPE_VIDEO ? edits.videoOffsetUs : edits.audioOffsetUs;
            }
        }
        extractor.init(new Output());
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
     * The wanted track's sample entry in an MP4 whose moov is at the start
     * (encryption wrapper removed), else null.
     */
    @Nullable
    byte[] sourceEntry() {
        return sourceEntry;
    }

    /**
     * As {@link #sourceEntry()}, also reading a classic MP4's moov after its
     * mdat (the top-level boxes walked with ranged reads: a few small
     * requests), for a codec that needs the entry. Null when there is none.
     */
    @Nullable
    byte[] sourceEntryReadingEnd() throws IOException {
        if (sourceEntry == null && moovAtEndPending) {
            moovAtEndPending = false;
            byte[] moov = moovAtEnd();
            if (moov != null) {
                sourceEntry = entryOf(moov);
            }
        }
        return sourceEntry;
    }

    @Nullable
    private byte[] entryOf(byte[] moov) {
        for (SourceSampleEntry.Track t : SourceSampleEntry.tracks(moov)) {
            if (t.type == wantType) {
                return t.entry;
            }
        }
        return null;
    }

    /** A moov this path reads from the end at most (a long film's tables). */
    private static final int MOOV_END_LIMIT = 32 << 20;

    @Nullable
    private byte[] moovAtEnd() throws IOException {
        long length = reader.length();
        if (length <= 0) {
            return null;
        }
        HttpReader r = new HttpReader(client, headers, url);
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

    private static boolean readFully(HttpReader r, byte[] b, int off, int len) throws IOException {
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
        HttpReader side = sideReader;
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
            if (type == wantType && !claimed) {
                claimed = true;
                return new Track();
            }
            return new Discard();
        }

        @Override
        public void endTracks() {
        }

        @Override
        public void seekMap(SeekMap seekMap) {
        }
    }

    /** Collects the wanted track's samples. */
    private final class Track implements TrackOutput {
        private byte[] data = new byte[64 * 1024];
        private int length;

        @Override
        public void format(Format f) {
            if (format != null && !sameDescription(format, f)) {
                // A whole-track file with a second sample description: the
                // MP4 has one per track, written now it would be decoded wrong.
                throw new Unsupported(new HlsUnsupportedException("the track changes its sample description"));
            }
            format = f;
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
            if (cryptoData != null || (flags & C.BUFFER_FLAG_ENCRYPTED) != 0) {
                throw new Unsupported(new HlsUnsupportedException("encrypted samples"));
            }
            int start = length - offset - size;
            if (start < 0 || size < 0) {
                throw new IllegalStateException("sample outside its data");
            }
            if (timeUs != C.TIME_UNSET) {
                int from = start;
                int to = start + size;
                if ((flags & C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA) != 0 && size >= 4) {
                    // [4-byte frame size][frame][supplemental: WebM BlockAdditions
                    // or DiscardPadding]: only the frame goes into the MP4.
                    int frame = ((data[start] & 0xFF) << 24) | ((data[start + 1] & 0xFF) << 16)
                            | ((data[start + 2] & 0xFF) << 8) | (data[start + 3] & 0xFF);
                    if (frame >= 0 && frame <= size - 4) {
                        from = start + 4;
                        to = from + frame;
                    }
                }
                queue.addLast(new Sample(Arrays.copyOfRange(data, from, to),
                        timeUs + editOffsetUs, flags & ~C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA));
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
