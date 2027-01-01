package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Metadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.container.OpusUtil;
import androidx.media3.container.VorbisUtil;
import androidx.media3.extractor.MpegAudioUtil;
import androidx.media3.extractor.metadata.id3.TextInformationFrame;
import androidx.media3.extractor.metadata.vorbis.VorbisComment;
import androidx.media3.muxer.Mp4Muxer;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The audio of a downloaded file, copied out with no re-encoding and no
 * FFmpeg: one track read by Media3's extractor for its container
 * ({@link TrackFileSource} over {@link LocalBytes}), written as the file its
 * codec plays in:
 * <ul>
 *   <li>AAC, ALAC, AC-3, E-AC-3, DTS, MPEG-H, MP2... → .m4a ({@link Mp4FileWriter});
 *       AAC priming kept out of the presentation by an edit list</li>
 *   <li>MP3 → .mp3, the frames as they are, behind an ID3v2.3 tag and a Xing
 *       frame (length, seek table, and the LAME gapless fields when the
 *       source states its delay)</li>
 *   <li>Opus → .opus and Vorbis → .ogg ({@link OggWriter}), the pre-skip and an
 *       end trim kept</li>
 *   <li>FLAC → .flac, the stream's own metadata blocks and frames (a raw
 *       .flac source hands only its STREAMINFO: its picture is not kept)</li>
 * </ul>
 *
 * <p>The track is the one the container marks default, never an audio
 * description while another exists. The output starts at 0: a video whose
 * sound starts late gives a file that starts with the sound.
 *
 * <p>Call {@link #open()} first (it reads up to the track's format, which
 * names the output's kind), then {@link #extract}.
 */
@OptIn(markerClass = UnstableApi.class)
public final class AudioExtractor implements Closeable {

    /** The file the audio is written as. */
    public enum Kind {
        M4A("m4a", "audio/mp4"),
        OPUS("opus", "audio/ogg"),
        OGG("ogg", "audio/ogg"),
        MP3("mp3", "audio/mpeg"),
        FLAC("flac", "audio/flac");

        public final String extension;
        public final String mimeType;

        Kind(String extension, String mimeType) {
            this.extension = extension;
            this.mimeType = mimeType;
        }
    }

    /** Why the audio cannot be extracted: the file has none, or it is in a form this does not write. */
    public static final class Refused extends Exception {
        public static final int NO_AUDIO = 1;
        public static final int UNSUPPORTED = 2;

        public final int reason;

        Refused(int reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    /**
     * The source ended inside its data: what was read before is in the output,
     * which plays; the extraction still failed.
     */
    public static final class CutShort extends IOException {
        CutShort(IOException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** Reading the source failed (not the output's writing): the row's "couldn't read". */
    public static final class ReadException extends IOException {
        ReadException(IOException cause) {
            super(cause.getMessage(), cause);
        }

        ReadException(String message) {
            super(message);
        }
    }

    /** A failure reading the source inside the copy loop, told apart from a failed write. */
    private static final class ReadFailure extends IOException {
        final IOException cause;

        ReadFailure(IOException cause) {
            super(cause);
            this.cause = cause;
        }
    }

    public interface Progress {
        /** @param totalUs the source's duration, or {@code C.TIME_UNSET} */
        void onProgress(long doneUs, long totalUs);
    }

    private final TrackFileSource source;
    @Nullable private Format format;
    @Nullable private Kind kind;
    private volatile boolean stopped;
    private long samplesWritten;

    /** @param channel the source file; read by position, the caller's to close */
    public AudioExtractor(FileChannel channel) throws IOException {
        this(localBytes(channel));
    }

    private static LocalBytes localBytes(FileChannel channel) throws ReadException {
        try {
            return new LocalBytes(channel);
        } catch (IOException e) {
            throw new ReadException(e);
        }
    }

    AudioExtractor(TrackBytes bytes) {
        source = new TrackFileSource(bytes, C.TRACK_TYPE_AUDIO, true);
    }

    /** Reads the file up to its audio track's format; the kind of file it is written as. */
    public Kind open() throws IOException, Refused {
        try {
            source.open();
            while (source.format() == null && !source.noWantedTrack() && !source.ended()) {
                checkStopped();
                source.advance();
            }
        } catch (HlsUnsupportedException e) {
            throw new Refused(Refused.UNSUPPORTED, e.getMessage());
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException e) {
            throw new ReadException(e);
        }
        Format f = source.format();
        if (f == null) {
            if (source.endedBeforeTracks()) {
                // An MP4 whose moov is lost, a file cut before its headers:
                // a read failure, not a video with no sound.
                throw new ReadException("the file ended before its tracks were named");
            }
            throw new Refused(Refused.NO_AUDIO, "no audio track");
        }
        long delayNs = source.codecDelayNs();
        if (delayNs > 0 && delayNs <= MAX_CODEC_DELAY_NS && f.encoderDelay == 0 && f.sampleRate > 0
                && !MimeTypes.AUDIO_OPUS.equals(f.sampleMimeType)) {
            // A Matroska track's CodecDelay (FFmpeg writes it for MP3, AAC and
            // Vorbis; Media3 reads it for Opus only): the start trim kept.
            f = f.buildUpon().setEncoderDelay((int) Math.round(delayNs * (double) f.sampleRate / 1e9)).build();
        }
        format = f;
        kind = kindOf(f);
        if (kind == Kind.M4A && !m4aTakes(f)) {
            throw new Refused(Refused.UNSUPPORTED, "an audio codec the MP4 writer does not take: "
                    + f.sampleMimeType);
        }
        return kind;
    }

    @Nullable
    public Format format() {
        return format;
    }

    /** The source's duration, or {@code C.TIME_UNSET}. */
    public long durationUs() {
        return source.durationUs();
    }

    public long samplesWritten() {
        return samplesWritten;
    }

    static Kind kindOf(Format f) {
        String mime = f.sampleMimeType;
        if (MimeTypes.AUDIO_MPEG.equals(mime)) {
            return Kind.MP3;
        }
        if (MimeTypes.AUDIO_OPUS.equals(mime)) {
            return Kind.OPUS;
        }
        if (MimeTypes.AUDIO_VORBIS.equals(mime)) {
            return Kind.OGG;
        }
        if (MimeTypes.AUDIO_FLAC.equals(mime)) {
            return Kind.FLAC;
        }
        return Kind.M4A;
    }

    /** The longest source title kept (MediaTags.MAX_TITLE_CHARS). */
    static final int MAX_SOURCE_TITLE_CHARS = 2000;

    /** The longest source artist kept, one line (MediaTags.AUTHOR_MAX_CHARS). */
    static final int MAX_SOURCE_ARTIST_CHARS = 80;

    /**
     * The capture's tags, with a title or artist it lacks taken from the
     * source file's own (an MP4's ilst, ID3, a Vorbis comment: what Media3
     * puts on the track's format; Matroska's Tags are not read). A capture's
     * own title wins: a file's tags are often an encoder's leftovers. The
     * file's values get the capture's limits: a title cut at 2000
     * characters, an artist only as one line of 80 at most; several
     * artists (an ID3v2.4 list, repeated ARTIST comments) are joined.
     */
    @Nullable
    static Map<String, String> withSourceTags(@Nullable Map<String, String> tags,
                                              @Nullable Metadata metadata) {
        if (metadata == null) {
            return tags;
        }
        String title = null;
        StringBuilder artist = new StringBuilder();
        for (int i = 0; i < metadata.length(); i++) {
            Metadata.Entry e = metadata.get(i);
            if (e instanceof TextInformationFrame) {
                TextInformationFrame t = (TextInformationFrame) e;
                if ("TIT2".equals(t.id) || "TT2".equals(t.id)) {
                    // The last one: an MP4's ilst can carry the track field
                    // (also read as TIT2) before its name.
                    String v = firstNonBlank(t.values);
                    if (v != null) {
                        title = v;
                    }
                } else if ("TPE1".equals(t.id) || "TP1".equals(t.id)) {
                    for (String v : t.values) {
                        appendArtist(artist, v);
                    }
                }
            } else if (e instanceof VorbisComment) {
                VorbisComment c = (VorbisComment) e;
                if ("TITLE".equals(c.key) && c.value != null && !c.value.trim().isEmpty()) {
                    if (title == null) {
                        title = c.value.trim();
                    }
                } else if ("ARTIST".equals(c.key)) {
                    appendArtist(artist, c.value);
                }
            }
        }
        if (title != null && title.length() > MAX_SOURCE_TITLE_CHARS) {
            int end = MAX_SOURCE_TITLE_CHARS;
            if (Character.isLowSurrogate(title.charAt(end))) {
                end--;
            }
            title = title.substring(0, end).trim();
        }
        String a = artist.toString();
        if (a.isEmpty() || a.length() > MAX_SOURCE_ARTIST_CHARS || a.indexOf('\n') >= 0
                || a.indexOf('\r') >= 0) {
            a = null;
        }
        if (title == null && a == null) {
            return tags;
        }
        Map<String, String> out = tags != null ? new HashMap<>(tags) : new HashMap<>();
        if (title != null && !out.containsKey("title")) {
            out.put("title", title);
        }
        if (a != null && !out.containsKey("artist") && !a.equals(out.get("title"))) {
            out.put("artist", a);
        }
        return out;
    }

    @Nullable
    private static String firstNonBlank(List<String> values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    private static void appendArtist(StringBuilder artist, @Nullable String value) {
        if (value == null || value.trim().isEmpty()) {
            return;
        }
        if (artist.length() > 0) {
            artist.append(", ");
        }
        artist.append(value.trim());
    }

    private static boolean m4aTakes(Format f) {
        String mime = f.sampleMimeType;
        return mime != null && (Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES.contains(mime)
                || ExtraSampleEntries.handles(mime) || SourceSampleEntry.handles(mime));
    }

    /**
     * Writes the audio to {@code output}. On a stop or a failure before any
     * sample, {@code output} is deleted; a source cut short after some samples
     * leaves them written and throws {@link CutShort}.
     *
     * @param tags title and artist ({@code MediaTags}), or null; a key
     *             missing there is taken from the source's own tags
     */
    public void extract(File output, File scratchDir, @Nullable Map<String, String> tags,
                        @Nullable Progress progress) throws IOException, Refused {
        Format f = format;
        Kind k = kind;
        if (f == null || k == null) {
            throw new IllegalStateException("not open");
        }
        tags = withSourceTags(tags, f.metadata);
        Sink sink;
        try {
            sink = openSink(k, f, output, scratchDir, tags);
        } catch (IllegalArgumentException e) {
            deleteQuietly(output);
            throw new Refused(Refused.UNSUPPORTED, e.getMessage());
        }
        long totalUs = source.durationUs();
        long origin = C.TIME_UNSET;
        long lastUs = C.TIME_UNSET;
        long stepUs = Long.MAX_VALUE;
        long frameUs = defaultFrameUs(f);
        long lastDiscardNs = 0;
        // Matroska stamps frames in whole milliseconds: an AAC frame copied
        // into an MP4 goes back on its 1024-sample grid when its stamp is
        // within that rounding, so the durations add up to whole frames.
        double gridUs = source.isMatroska() && k == Kind.M4A && f.sampleRate > 0
                && MimeTypes.AUDIO_AAC.equals(f.sampleMimeType) ? 1024 * 1e6 / f.sampleRate : 0;
        boolean closed = false;
        try {
            while (true) {
                checkStopped();
                TrackFileSource.Sample s = source.poll();
                if (s == null) {
                    if (source.ended()) {
                        break;
                    }
                    try {
                        source.advance();
                    } catch (HlsUnsupportedException e) {
                        throw new Refused(Refused.UNSUPPORTED, e.getMessage());
                    } catch (InterruptedIOException e) {
                        throw e;
                    } catch (IOException e) {
                        // Only a READ failure keeps what was written: a
                        // failed write is the output's, which is not kept.
                        throw new ReadFailure(e);
                    }
                    continue;
                }
                if (origin == C.TIME_UNSET) {
                    origin = s.timeUs;
                }
                long t = s.timeUs - origin;
                if (gridUs > 0) {
                    double onGrid = Math.rint(t / gridUs) * gridUs;
                    if (Math.abs(t - onGrid) <= MATROSKA_STAMP_US) {
                        t = Math.round(onGrid);
                    }
                }
                if (lastUs != C.TIME_UNSET) {
                    if (t > lastUs) {
                        stepUs = Math.min(stepUs, t - lastUs);
                    } else {
                        // Audio never goes back: a repeated or late time is
                        // the frame after the last one.
                        t = lastUs + (stepUs != Long.MAX_VALUE ? stepUs : frameUs);
                    }
                }
                if (sink.write(s, t)) {
                    samplesWritten++;
                    lastDiscardNs = s.discardPaddingNs;
                }
                lastUs = t;
                if (progress != null) {
                    progress.onProgress(t, totalUs);
                }
            }
            if (samplesWritten == 0) {
                // A track the header names and no sample carries: nothing to keep.
                throw new Refused(Refused.NO_AUDIO, "the audio track holds no samples");
            }
            if (lastDiscardNs == 0 && k != Kind.OPUS) {
                // Media3 passes a Matroska block's DiscardPadding on for Opus only.
                lastDiscardNs = source.lastDiscardPaddingNs();
            }
            if (lastDiscardNs > 0 && f.sampleRate > 0 && k != Kind.OPUS) {
                // Opus counts it in its own granule (OpusSink).
                sink.endTrim((int) Math.round(lastDiscardNs * (double) f.sampleRate / 1e9));
            }
            sink.close();
            closed = true;
        } catch (ReadFailure e) {
            IOException cause = e.cause;
            if (!stopped && samplesWritten > 0) {
                // The source ended inside its data: what was read plays.
                try {
                    sink.close();
                    closed = true;
                } catch (IOException | RuntimeException ignored) {
                    // The read error is what is reported.
                }
                if (closed) {
                    throw new CutShort(cause);
                }
            }
            throw new ReadException(cause);
        } finally {
            if (!closed) {
                sink.abandon();
                deleteQuietly(output);
            }
        }
    }

    public void stop() {
        stopped = true;
        source.stop();
    }

    @Override
    public void close() {
        source.close();
    }

    private void checkStopped() throws InterruptedIOException {
        if (stopped) {
            throw new InterruptedIOException("stopped");
        }
    }

    /** One audio frame, for a time that repeats before the stream has shown its step. */
    /** A CodecDelay past this is a broken file's (a second is generous): not used. */
    private static final long MAX_CODEC_DELAY_NS = 1_000_000_000L;

    /** A Matroska timestamp's rounding (the usual 1 ms TimestampScale). */
    private static final long MATROSKA_STAMP_US = 1_000;

    private static long defaultFrameUs(Format f) {
        int rate = f.sampleRate > 0 ? f.sampleRate : 48_000;
        int samples;
        if (MimeTypes.AUDIO_OPUS.equals(f.sampleMimeType)) {
            samples = 960;
        } else if (MimeTypes.AUDIO_MPEG.equals(f.sampleMimeType)) {
            samples = 1152;
        } else {
            samples = 1024;
        }
        return samples * C.MICROS_PER_SECOND / rate;
    }

    private Sink openSink(Kind k, Format f, File output, File scratchDir,
                          @Nullable Map<String, String> tags) throws IOException {
        switch (k) {
            case MP3:
                return new Mp3Sink(output, f, tags);
            case FLAC:
                return new FlacSink(output, flacHeader(f, tags));
            case OPUS:
                return new OpusSink(output, f, opusHead(f), tags);
            case OGG:
                return new VorbisSink(output, f, tags, source.vorbisSamplesCarryCount());
            case M4A:
            default:
                return new M4aSink(output, scratchDir, f, tags);
        }
    }

    private static void deleteQuietly(File f) {
        if (f.exists() && !f.delete()) {
            f.deleteOnExit();
        }
    }

    // ---- sinks --------------------------------------------------------------

    private interface Sink {
        /** @return whether the sample was written (an empty or broken one is not) */
        boolean write(TrackFileSource.Sample s, long timeUs) throws IOException;

        /**
         * The samples to leave out at the end (the last Matroska block's
         * DiscardPadding), told before {@link #close} of a whole file.
         */
        default void endTrim(int samples) {
        }

        void close() throws IOException;

        void abandon();
    }

    private final class M4aSink implements Sink {
        private final Mp4FileWriter writer;
        private final int track;

        M4aSink(File output, File scratchDir, Format f, @Nullable Map<String, String> tags)
                throws IOException {
            long expected = source.durationUs();
            writer = new Mp4FileWriter(output, scratchDir, expected != C.TIME_UNSET ? expected : 0);
            boolean ok = false;
            try {
                if (tags != null) {
                    writer.setTags(tags);
                }
                Format chosen = HlsRemuxer.fixAacMain(f);
                byte[] entry;
                try {
                    entry = SourceSampleEntry.handles(chosen.sampleMimeType)
                            ? source.sourceEntryReadingEnd() : null;
                } catch (InterruptedIOException e) {
                    throw e;
                } catch (IOException e) {
                    throw new ReadException(e);
                }
                if (entry == null && SourceSampleEntry.handles(chosen.sampleMimeType)
                        && !Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES.contains(chosen.sampleMimeType)
                        && !ExtraSampleEntries.handles(chosen.sampleMimeType)) {
                    throw new IllegalArgumentException("no sample entry for " + chosen.sampleMimeType);
                }
                track = writer.addTrack(chosen, entry);
                if (chosen.encoderDelay > 0 || chosen.encoderPadding > 0) {
                    // The container's duration is the source's edit length
                    // (Media3's MP4 readers report it so).
                    // A Matroska file's duration is the Segment's (ms), not the
                    // track's: no cap then.
                    writer.keepGapless(track, expected != C.TIME_UNSET && source.isMp4() ? expected : 0);
                }
                ok = true;
            } finally {
                if (!ok) {
                    writer.abandon();
                }
            }
        }

        @Override
        public boolean write(TrackFileSource.Sample s, long timeUs) throws IOException {
            if (s.data.length == 0) {
                return false;
            }
            writer.writeSample(track, s.data, 0, s.data.length, timeUs, true);
            return true;
        }

        @Override
        public void endTrim(int samples) {
            writer.setEncoderPadding(track, samples);
        }

        @Override
        public void close() throws IOException {
            writer.close();
        }

        @Override
        public void abandon() {
            writer.abandon();
        }
    }

    /** A sink writing straight to the output file. */
    private abstract static class StreamSink implements Sink {
        final OutputStream out;
        private boolean closed;

        StreamSink(File output) throws IOException {
            out = new BufferedOutputStream(new FileOutputStream(output), 64 * 1024);
        }

        /** For a constructor that fails after the stream is open: the file is the caller's to delete. */
        final void closeQuietly() {
            closed = true;
            try {
                out.close();
            } catch (IOException ignored) {
                // Failing already.
            }
        }

        void finish() throws IOException {
        }

        @Override
        public final void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                finish();
            } finally {
                out.close();
            }
        }

        @Override
        public final void abandon() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                out.close();
            } catch (IOException ignored) {
                // Being deleted.
            }
        }
    }

    /**
     * The frames behind an ID3v2.3 tag (TIT2, TPE1) and a Xing frame: an MP3
     * frame holding no audio that states the frame and byte counts, a seek
     * table, and in its LAME fields the encoder delay and padding (an MP4
     * source's edit list), which FFmpeg, Media3 and Android's MP3 reader trim.
     * Written blank first and filled in once the frames are known.
     */
    private static final class Mp3Sink implements Sink {
        private final RandomAccessFile file;
        private Format format;
        private final long xingAt;
        @Nullable private byte[] xing;
        private boolean xingTried;
        private long position;
        private long[] offsets = new long[1024];
        private int frames;
        private int firstBitrate = -1;
        private boolean variable;
        private boolean closed;
        private final byte[] buffer = new byte[64 * 1024];
        private int buffered;

        Mp3Sink(File output, Format f, @Nullable Map<String, String> tags) throws IOException {
            byte[] id3 = id3(tags);
            file = new RandomAccessFile(output, "rw");
            format = f;
            try {
                file.setLength(0);
                file.write(id3);
            } catch (IOException e) {
                file.close();
                throw e;
            }
            xingAt = id3.length;
            position = xingAt;
        }

        @Override
        public boolean write(TrackFileSource.Sample s, long timeUs) throws IOException {
            if (s.data.length < 4) {
                return false;
            }
            int header = ((s.data[0] & 0xFF) << 24) | ((s.data[1] & 0xFF) << 16)
                    | ((s.data[2] & 0xFF) << 8) | (s.data[3] & 0xFF);
            if (!xingTried) {
                // Decided on the first frame only: the Xing frame must come
                // before every audio frame, where close() fills it in.
                xingTried = true;
                xing = xingFrame(header);
                if (xing != null) {
                    put(xing, 0, xing.length);
                }
            }
            int bitrate = (header >>> 12) & 15;
            if (firstBitrate < 0) {
                firstBitrate = bitrate;
            } else if (bitrate != firstBitrate) {
                variable = true;
            }
            if (frames == offsets.length) {
                offsets = Arrays.copyOf(offsets, frames * 2);
            }
            offsets[frames++] = position - xingAt;
            put(s.data, 0, s.data.length);
            return true;
        }

        private void put(byte[] b, int off, int len) throws IOException {
            if (buffered + len > buffer.length) {
                drain();
            }
            if (len > buffer.length) {
                file.write(b, off, len);
            } else {
                System.arraycopy(b, off, buffer, buffered, len);
                buffered += len;
            }
            position += len;
        }

        private void drain() throws IOException {
            if (buffered > 0) {
                file.write(buffer, 0, buffered);
                buffered = 0;
            }
        }

        @Override
        public void endTrim(int samples) {
            format = format.buildUpon().setEncoderPadding(samples).build();
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                drain();
                if (xing != null && frames > 0) {
                    fillXing(xing, variable, frames, position - xingAt, offsets, format);
                    file.seek(xingAt);
                    file.write(xing);
                }
            } finally {
                file.close();
            }
        }

        @Override
        public void abandon() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                file.close();
            } catch (IOException ignored) {
                // Being deleted.
            }
        }
    }

    /** Where the Xing tag sits in a frame: after the header and the side information. */
    static int xingOffset(int header) {
        boolean mpeg1 = ((header >>> 19) & 3) == 3;
        boolean mono = ((header >>> 6) & 3) == 3;
        return 4 + (mpeg1 ? (mono ? 17 : 32) : (mono ? 9 : 17));
    }

    /** Bytes the Xing frame's fields take after the tag offset (Xing, flags, counts, TOC, quality, LAME). */
    private static final int XING_FIELDS = 4 + 4 + 4 + 4 + 100 + 4 + 36;

    /**
     * A blank Xing frame shaped like the stream's first frame (version, sample
     * rate, channel mode), no CRC, at the lowest bitrate whose frame holds the
     * fields; null for a header that is not layer III.
     */
    @Nullable
    static byte[] xingFrame(int first) {
        if (((first >>> 17) & 3) != 1 || MpegAudioUtil.getFrameSize(first) <= 0) {
            return null;
        }
        // Protection bit 1 (no CRC), padding 0, private 0.
        int base = (first | 0x00010000) & ~0x00000300;
        for (int index = 1; index < 15; index++) {
            int h = (base & ~0x0000F000) | (index << 12);
            int size = MpegAudioUtil.getFrameSize(h);
            if (size >= xingOffset(h) + XING_FIELDS) {
                byte[] frame = new byte[size];
                frame[0] = (byte) (h >>> 24);
                frame[1] = (byte) (h >>> 16);
                frame[2] = (byte) (h >>> 8);
                frame[3] = (byte) h;
                return frame;
            }
        }
        return null;
    }

    /**
     * Fills a Xing frame: "Xing" (variable bitrate) or "Info", the frame count
     * (the Xing frame not counted), the byte count (from the Xing frame on), a
     * 100-entry seek table, a quality of 0, and the LAME fields, whose delay
     * and padding follow LAME's convention: the decoder's 529 samples taken
     * off the delay and added to the padding.
     */
    static void fillXing(byte[] frame, boolean variable, int frames, long bytes, long[] offsets, Format f) {
        int header = ((frame[0] & 0xFF) << 24) | ((frame[1] & 0xFF) << 16) | ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF);
        int p = xingOffset(header);
        System.arraycopy((variable ? "Xing" : "Info").getBytes(StandardCharsets.ISO_8859_1), 0, frame, p, 4);
        p += 4;
        putBe(frame, p, 4, 0x0F);
        p += 4;
        putBe(frame, p, 4, frames);
        p += 4;
        putBe(frame, p, 4, (int) Math.min(bytes, 0xFFFFFFFFL));
        p += 4;
        for (int i = 0; i < 100; i++) {
            int at = (int) Math.min(frames - 1, (long) i * frames / 100);
            long offset = offsets[at];
            frame[p + i] = (byte) Math.min(255, offset * 256 / Math.max(1, bytes));
        }
        p += 100;
        putBe(frame, p, 4, 0);
        p += 4;
        if (f.encoderDelay >= 529) {
            // The LAME extension: encoder string, then fields this file does
            // not know left 0, then delay and padding at bytes 21-23. A delay
            // under the decoder's 529 has no LAME form (readers would skip
            // 529 samples the source did not): left out, no trim then.
            System.arraycopy("LAME3.100".getBytes(StandardCharsets.ISO_8859_1), 0, frame, p, 9);
            int delay = Math.max(0, Math.min(4095, f.encoderDelay - 529));
            int padding = Math.max(0, Math.min(4095, f.encoderPadding + 529));
            int field = (delay << 12) | padding;
            frame[p + 21] = (byte) (field >>> 16);
            frame[p + 22] = (byte) (field >>> 8);
            frame[p + 23] = (byte) field;
        }
    }

    private static void putBe(byte[] b, int at, int n, int v) {
        for (int i = 0; i < n; i++) {
            b[at + i] = (byte) (v >>> (8 * (n - 1 - i)));
        }
    }

    static byte[] id3(@Nullable Map<String, String> tags) {
        if (tags == null) {
            return new byte[0];
        }
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        id3Frame(frames, "TIT2", tags.get("title"));
        id3Frame(frames, "TPE1", tags.get("artist"));
        if (frames.size() == 0) {
            return new byte[0];
        }
        int size = frames.size();
        byte[] tag = new byte[10 + size];
        tag[0] = 'I';
        tag[1] = 'D';
        tag[2] = '3';
        tag[3] = 3;
        // Sizes in the tag header are syncsafe: 7 bits a byte.
        tag[6] = (byte) ((size >>> 21) & 0x7F);
        tag[7] = (byte) ((size >>> 14) & 0x7F);
        tag[8] = (byte) ((size >>> 7) & 0x7F);
        tag[9] = (byte) (size & 0x7F);
        System.arraycopy(frames.toByteArray(), 0, tag, 10, size);
        return tag;
    }

    private static void id3Frame(ByteArrayOutputStream out, String id, @Nullable String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        // Encoding 1: UTF-16 with a byte order mark, which ID3v2.3 readers all take.
        byte[] text = value.getBytes(StandardCharsets.UTF_16LE);
        int size = 1 + 2 + text.length;
        byte[] header = new byte[10];
        System.arraycopy(id.getBytes(StandardCharsets.ISO_8859_1), 0, header, 0, 4);
        header[4] = (byte) (size >>> 24);
        header[5] = (byte) (size >>> 16);
        header[6] = (byte) (size >>> 8);
        header[7] = (byte) size;
        out.write(header, 0, 10);
        out.write(1);
        out.write(0xFF);
        out.write(0xFE);
        out.write(text, 0, text.length);
    }

    /**
     * "fLaC", the stream's metadata blocks (its own comments, padding and seek
     * table left out) and a VORBIS_COMMENT with the tags, then the frames.
     */
    private static final class FlacSink extends StreamSink {
        FlacSink(File output, byte[] header) throws IOException {
            super(output);
            try {
                out.write(header);
            } catch (IOException e) {
                closeQuietly();
                throw e;
            }
        }

        @Override
        public boolean write(TrackFileSource.Sample s, long timeUs) throws IOException {
            if (s.data.length == 0) {
                return false;
            }
            out.write(s.data);
            return true;
        }
    }

    static byte[] flacHeader(Format f, @Nullable Map<String, String> tags) {
        if (f.initializationData.isEmpty()) {
            throw new IllegalArgumentException("FLAC without its STREAMINFO");
        }
        byte[] init = f.initializationData.get(0);
        if (init.length < 4 + 4 + 34 || init[0] != 'f' || init[1] != 'L' || init[2] != 'a' || init[3] != 'C') {
            throw new IllegalArgumentException("FLAC without its STREAMINFO");
        }
        ByteArrayOutputStream blocks = new ByteArrayOutputStream();
        int p = 4;
        boolean streamInfo = false;
        while (p + 4 <= init.length) {
            int type = init[p] & 0x7F;
            boolean last = (init[p] & 0x80) != 0;
            int len = ((init[p + 1] & 0xFF) << 16) | ((init[p + 2] & 0xFF) << 8) | (init[p + 3] & 0xFF);
            if (p + 4 + len > init.length) {
                break;
            }
            // 1 PADDING, 3 SEEKTABLE (offsets into the source), 4 VORBIS_COMMENT: written anew.
            if (type != 1 && type != 3 && type != 4) {
                streamInfo |= type == 0;
                writeBlock(blocks, type, init, p + 4, len, false);
            }
            p += 4 + len;
            if (last) {
                break;
            }
        }
        if (!streamInfo) {
            throw new IllegalArgumentException("FLAC without its STREAMINFO");
        }
        byte[] comment = vorbisComment(tags, false);
        writeBlock(blocks, 4, comment, 0, comment.length, true);
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write('f');
        header.write('L');
        header.write('a');
        header.write('C');
        byte[] b = blocks.toByteArray();
        header.write(b, 0, b.length);
        return header.toByteArray();
    }

    private static void writeBlock(ByteArrayOutputStream out, int type, byte[] data, int off, int len,
                                   boolean last) {
        out.write((last ? 0x80 : 0) | type);
        out.write(len >>> 16);
        out.write(len >>> 8);
        out.write(len);
        out.write(data, off, len);
    }

    private static final String VENDOR = "Firedown";

    /**
     * A Vorbis comment block (the packet body after any signature): vendor,
     * then TITLE and ARTIST, lengths little-endian; with {@code framing}, the
     * Vorbis header's closing framing bit.
     */
    static byte[] vorbisComment(@Nullable Map<String, String> tags, boolean framing) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] vendor = VENDOR.getBytes(StandardCharsets.UTF_8);
        le32(out, vendor.length);
        out.write(vendor, 0, vendor.length);
        String title = tags != null ? tags.get("title") : null;
        String artist = tags != null ? tags.get("artist") : null;
        int count = (title != null && !title.isEmpty() ? 1 : 0) + (artist != null && !artist.isEmpty() ? 1 : 0);
        le32(out, count);
        if (title != null && !title.isEmpty()) {
            byte[] c = ("TITLE=" + title).getBytes(StandardCharsets.UTF_8);
            le32(out, c.length);
            out.write(c, 0, c.length);
        }
        if (artist != null && !artist.isEmpty()) {
            byte[] c = ("ARTIST=" + artist).getBytes(StandardCharsets.UTF_8);
            le32(out, c.length);
            out.write(c, 0, c.length);
        }
        if (framing) {
            out.write(1);
        }
        return out.toByteArray();
    }

    private static void le32(ByteArrayOutputStream out, int v) {
        out.write(v);
        out.write(v >>> 8);
        out.write(v >>> 16);
        out.write(v >>> 24);
    }

    /** At most this much audio in an Ogg page, so a player can seek (RFC 7845 asks for about a second). */
    private static final long PAGE_SPAN_SECONDS = 1;
    /** An Ogg page is flushed past this many bytes. */
    private static final int PAGE_BYTES = 4096;

    /**
     * Opus in Ogg (RFC 7845): OpusHead (from the track's own, little-endian),
     * OpusTags, then a packet per sample, granule positions counted in 48 kHz
     * samples from the stream's start (pre-skip included); the last page's
     * granule leaves out the end trim (Matroska DiscardPadding, an MP4's
     * encoder padding).
     */
    private static final class OpusSink extends StreamSink {
        private final OggWriter ogg;
        private long granule;
        private long pageStart;
        /** An MP4 source's encoder padding (its edit list's end). */
        private final long paddingSamples;
        /** The DiscardPadding of the last block read: only the last block's counts. */
        private long lastDiscardNs;

        OpusSink(File output, Format f, byte[] head, @Nullable Map<String, String> tags) throws IOException {
            super(output);
            ogg = new OggWriter(out, serialOf(f));
            try {
                ogg.packet(head, 0, head.length, 0);
                ogg.flush();
                byte[] tagsPacket = opusTags(tags);
                ogg.packet(tagsPacket, 0, tagsPacket.length, 0);
                ogg.flush();
            } catch (IOException e) {
                closeQuietly();
                throw e;
            }
            paddingSamples = Math.max(0, f.encoderPadding);
        }

        @Override
        public boolean write(TrackFileSource.Sample s, long timeUs) throws IOException {
            if (s.data.length == 0) {
                return false;
            }
            int n = OpusUtil.parsePacketAudioSampleCount(ByteBuffer.wrap(s.data));
            granule += n;
            lastDiscardNs = s.discardPaddingNs;
            ogg.packet(s.data, 0, s.data.length, granule);
            if (ogg.pageBytes() >= PAGE_BYTES || granule - pageStart >= OpusUtil.SAMPLE_RATE * PAGE_SPAN_SECONDS) {
                ogg.flush();
                pageStart = granule;
            }
            return true;
        }

        @Override
        void finish() throws IOException {
            long trim = lastDiscardNs > 0
                    ? Math.round(lastDiscardNs * (double) OpusUtil.SAMPLE_RATE / 1_000_000_000.0)
                    : paddingSamples;
            // RFC 7845 4.4: the end trim comes off the last page's samples.
            trim = Math.min(trim, granule - pageStart);
            ogg.finish(granule - trim);
        }
    }

    /** OpusHead (RFC 7845 5.1), version 1, little-endian, from the track's own. */
    static byte[] opusHead(Format f) {
        if (f.initializationData.isEmpty()) {
            throw new IllegalArgumentException("Opus without its OpusHead");
        }
        byte[] in = f.initializationData.get(0);
        if (in.length < 19 || in[0] != 'O' || in[1] != 'p' || in[7] != 'd') {
            throw new IllegalArgumentException("Opus without its OpusHead");
        }
        byte[] head = in.clone();
        if (in[8] == 0) {
            // Media3's MP4 reader hands the dOps body behind "OpusHead": version
            // 0, its 16- and 32-bit fields big-endian. Ogg wants version 1,
            // little-endian; the channel mapping is in the same order.
            head[8] = 1;
            head[10] = in[11];
            head[11] = in[10];
            head[12] = in[15];
            head[13] = in[14];
            head[14] = in[13];
            head[15] = in[12];
            head[16] = in[17];
            head[17] = in[16];
        }
        return head;
    }

    static byte[] opusTags(@Nullable Map<String, String> tags) {
        byte[] body = vorbisComment(tags, false);
        byte[] packet = new byte[8 + body.length];
        System.arraycopy("OpusTags".getBytes(StandardCharsets.ISO_8859_1), 0, packet, 0, 8);
        System.arraycopy(body, 0, packet, 8, body.length);
        return packet;
    }

    /**
     * Vorbis in Ogg: the identification header alone on the first page, the
     * comment and setup headers on the next, then the audio from a new page;
     * granule positions from the packets' block sizes (Vorbis I spec 4.3.8).
     * Media3's Matroska and Ogg readers append 4 bytes to every Vorbis sample
     * (a sample count for Android's decoder); they are not part of the packet.
     */
    private static final class VorbisSink extends StreamSink {
        private final OggWriter ogg;
        private final VorbisUtil.VorbisIdHeader idHeader;
        private final VorbisUtil.Mode[] modes;
        private long granule;
        private long pageStart;
        private int previousBlock;
        private boolean seenFirst;
        /** Bytes after each packet that are not the packet (Media3's sample count). */
        private final int trailing;
        /** Samples left out at the end ({@link #endTrim}). */
        private int trim;

        VorbisSink(File output, Format f, @Nullable Map<String, String> tags, boolean samplesCarryCount)
                throws IOException {
            this(output, f, vorbisHeaders(f), tags, samplesCarryCount);
        }

        private VorbisSink(File output, Format f, Object[] headers, @Nullable Map<String, String> tags,
                           boolean samplesCarryCount) throws IOException {
            super(output);
            idHeader = (VorbisUtil.VorbisIdHeader) headers[0];
            modes = (VorbisUtil.Mode[]) headers[1];
            trailing = samplesCarryCount ? 4 : 0;
            byte[] id = f.initializationData.get(0);
            byte[] setup = f.initializationData.get(1);
            ogg = new OggWriter(out, serialOf(f));
            try {
                ogg.packet(id, 0, id.length, 0);
                ogg.flush();
                byte[] body = vorbisComment(tags, true);
                byte[] comment = new byte[7 + body.length];
                comment[0] = 3;
                System.arraycopy("vorbis".getBytes(StandardCharsets.ISO_8859_1), 0, comment, 1, 6);
                System.arraycopy(body, 0, comment, 7, body.length);
                ogg.packet(comment, 0, comment.length, 0);
                ogg.packet(setup, 0, setup.length, 0);
                ogg.flush();
            } catch (IOException e) {
                closeQuietly();
                throw e;
            }
        }

        @Override
        public boolean write(TrackFileSource.Sample s, long timeUs) throws IOException {
            int len = s.data.length - trailing;
            if (len <= 0) {
                return false;
            }
            int block = VorbisUtil.getPacketBlockSize(s.data[0], idHeader, modes);
            granule += VorbisUtil.getSampleCountInPacket(block, previousBlock, seenFirst);
            previousBlock = block;
            seenFirst = true;
            ogg.packet(s.data, 0, len, granule);
            if (ogg.pageBytes() >= PAGE_BYTES
                    || granule - pageStart >= (long) idHeader.sampleRate * PAGE_SPAN_SECONDS) {
                ogg.flush();
                pageStart = granule;
            }
            return true;
        }

        @Override
        public void endTrim(int samples) {
            trim = samples;
        }

        @Override
        void finish() throws IOException {
            // Vorbis I 4.3.8 / RFC 7845-style: a last granule short of the
            // samples decoded trims the end, from the last page's samples.
            ogg.finish(trim > 0 ? granule - Math.min(trim, granule - pageStart) : -1);
        }
    }

    /** The identification header and modes, read before the output is opened. */
    static Object[] vorbisHeaders(Format f) {
        if (f.initializationData.size() < 2) {
            throw new IllegalArgumentException("Vorbis without its headers");
        }
        try {
            VorbisUtil.VorbisIdHeader id = VorbisUtil.readVorbisIdentificationHeader(
                    new ParsableByteArray(f.initializationData.get(0)));
            VorbisUtil.Mode[] modes = VorbisUtil.readVorbisModes(
                    new ParsableByteArray(f.initializationData.get(1)), id.channels);
            return new Object[]{id, modes};
        } catch (ParserException e) {
            throw new IllegalArgumentException("Vorbis headers: " + e.getMessage(), e);
        }
    }

    /** A stream serial from the codec header: the same file gives the same bytes. */
    private static int serialOf(Format f) {
        int h = 0x46444F47; // "FDOG"
        for (byte[] b : f.initializationData) {
            for (byte x : b) {
                h = h * 31 + x;
            }
        }
        return h;
    }
}
