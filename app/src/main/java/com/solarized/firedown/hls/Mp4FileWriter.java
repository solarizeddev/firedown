package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.FiredownBoxes;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;

/**
 * A classic (non-fragmented) MP4 writer whose memory does not grow with the
 * file: what the index needs about each sample (size, time, keyframe) is
 * spilled to a scratch file as the sample is written, and the sample tables
 * are built at close by streaming over it twice. Media3's Mp4Muxer keeps an
 * object per sample until close and then builds the tables in memory, which a
 * many-hour VOD does not fit in a phone's Java heap (FFmpeg's mov muxer keeps
 * its table too, but in native memory, outside that limit).
 *
 * <p>Layout: {@code ftyp}, a {@code free} box reserved for the index, then
 * {@code mdat}. At close the {@code moov} goes into the reserved space when it
 * fits (the file starts playing before it is all read, as FFmpeg's
 * {@code faststart} does), else after {@code mdat}. The codec boxes (avcC,
 * hvcC, esds...) are Media3's ({@link FiredownBoxes}).
 *
 * <p>Timestamps come in presentation order per track's decode order (B-frames
 * reorder video). Decode times are the presentation times sorted, found with a
 * window over the stream ({@link #REORDER_WINDOW} samples), and the
 * composition offsets are written so none is negative; an edit list puts each
 * track's first presented sample at its presentation time.
 *
 * <p>Writes go through {@link RandomAccessFile}, never a {@code FileChannel}: an interrupt of the writing thread (Finish)
 * must not close the file under the index.
 *
 * <p>A live recording checkpoints its index ({@link #enableCheckpoints}): at a
 * segment's end, once {@link #checkpointIntervalUs} of media has passed, the
 * mdat so far is closed, a {@code moov} covering every sample written goes
 * right after it, and a new mdat opens after that (chunk offsets are
 * absolute, so one moov covers every earlier mdat). A kill then loses the
 * last interval, not the recording. The moov is written as {@code free},
 * made durable, the marker box after {@code ftyp} pointed at it, the previous
 * checkpoint renamed {@code free}, and only then is it named {@code moov}: the
 * file never holds two, and {@link Mp4Recovery} names the marked one when the
 * kill fell in the last window. After a kill the last mdat claims only up to
 * its checkpoint; the bytes after are unreferenced. Durable against a process
 * kill and, with the syncs, against a power loss at a checkpoint.
 *
 * <p>Single-threaded.
 */
@OptIn(markerClass = UnstableApi.class)
final class Mp4FileWriter implements Closeable {

    static final int VIDEO_TIMESCALE = 90_000;
    static final int MOVIE_TIMESCALE = 1000;
    /** The samples of a video track searched for HDR static metadata SEI. */
    static final int HDR_SEARCH_SAMPLES = 8;
    /** Media between two index checkpoints at least (a live recording). */
    static long CHECKPOINT_MIN_US = 60_000_000L;
    /** ... and at most: a long recording's moov is megabytes, written each time. */
    static final long CHECKPOINT_MAX_US = 600_000_000L;
    /** Each MB of moov stretches the interval by {@link #CHECKPOINT_MIN_US}: bounded dead space. */
    private static final long CHECKPOINT_MOOV_STEP = 1L << 20;
    /** Samples kept to sort presentation times into decode times: far past any GOP's reordering. */
    static final int REORDER_WINDOW = 256;
    private static final int RECORD_BYTES = 4 + 8 + 1;
    private static final int OUT_BUFFER = 256 * 1024;
    /** Index bytes reserved per second of expected media with video (~900 needed at 60 fps + AAC). */
    private static final long RESERVE_PER_SECOND = 1000;
    /** Per audio frame of a sound-only file: a size, its share of stts and chunk offsets (~4.5 used). */
    private static final long RESERVE_PER_AUDIO_FRAME = 6;
    /** 12 h at 60 fps still gets its index at the front. */
    private static final long RESERVE_MAX = 48L * 1024 * 1024;

    private final RandomAccessFile file;
    private final File scratchDir;
    private final List<TrackState> tracks = new ArrayList<>();
    private final byte[] out = new byte[OUT_BUFFER];
    private final NalUnits nals = new NalUnits();
    private final byte[] nalLength = new byte[4];
    private int outLength;
    private long position;
    private long reserveStart;
    private final long expectedSeconds;
    /** Sized and written at the first sample, once the tracks are known. */
    private long reserveSize;
    private long mdatStart = -1;
    private int lastTrack = -1;
    private boolean closed;
    /** Cut every track at the earliest track's end when closing (see {@link #endTracksTogether}). */
    private boolean endTogether;
    /** Where the tracks were cut at close, or {@link Long#MAX_VALUE}: nothing was cut. */
    private long cutAtUs = Long.MAX_VALUE;
    private boolean indexWritten;
    private long samples;
    /** The moov's udta (title, author), empty for none. */
    private byte[] udta = new byte[0];
    /** Index checkpoints (a live recording); see the class comment. */
    private boolean checkpoints;
    /** The newest checkpoint moov, or -1. */
    private long checkpointAt = -1;
    private long checkpointedUs;
    private long checkpointIntervalUs = CHECKPOINT_MIN_US;
    private long maxMediaUs = Long.MIN_VALUE;
    private int checkpointCount;

    /**
     * @param output the file, created or replaced
     * @param scratchDir where the sample index is spilled (deleted on close)
     * @param expectedDurationUs the media's expected length, to size the reserved
     *     index space; 0 when unknown
     */
    Mp4FileWriter(File output, File scratchDir, long expectedDurationUs) throws IOException {
        this.scratchDir = scratchDir;
        file = new RandomAccessFile(output, "rw");
        file.setLength(0);
        writeBytes(ftyp());
        reserveStart = position;
        expectedSeconds = Math.max(0, expectedDurationUs) / 1_000_000;
    }

    /**
     * Writes the reserve and opens mdat, before the first sample: sized for
     * the tracks there are (a sound-only file needs a fraction of a video
     * file's index). A moov that does not fit goes after mdat.
     */
    private void startMdat() throws IOException {
        if (checkpoints) {
            // The marker: which checkpoint is the newest (Mp4Recovery).
            byte[] marker = new byte[Mp4Recovery.MARKER_SIZE];
            putInt(marker, 0, marker.length);
            putFourcc(marker, 4, "free");
            putFourcc(marker, 8, Mp4Recovery.MARKER_TAG);
            writeBytes(marker, 0, marker.length);
            reserveStart = position;
        }
        long perSecond = 0;
        boolean anyVideo = false;
        for (TrackState t : tracks) {
            if (MimeTypes.isVideo(t.format.sampleMimeType)) {
                anyVideo = true;
            } else {
                // 1024 samples a frame (AAC); shorter frames (Opus) overflow to a moov after mdat.
                int rate = t.format.sampleRate > 0 ? t.format.sampleRate : 48_000;
                perSecond += (rate / 1024 + 1) * RESERVE_PER_AUDIO_FRAME;
            }
        }
        if (anyVideo) {
            perSecond = RESERVE_PER_SECOND;
        }
        reserveSize = Math.min(RESERVE_MAX, 64 * 1024 + expectedSeconds * perSecond);
        // A free box over the whole reserve, rewritten at close.
        byte[] reserve = new byte[(int) Math.min(reserveSize, 1 << 20)];
        putInt(reserve, 0, (int) reserveSize);
        putFourcc(reserve, 4, "free");
        writeBytes(reserve, 0, reserve.length);
        for (long left = reserveSize - reserve.length; left > 0; ) {
            int n = (int) Math.min(left, 1 << 20);
            Arrays.fill(reserve, (byte) 0);
            writeBytes(reserve, 0, n);
            left -= n;
        }
        mdatStart = position;
        // mdat with a 64-bit size, patched at close.
        byte[] mdat = new byte[16];
        putInt(mdat, 0, 1);
        putFourcc(mdat, 4, "mdat");
        writeBytes(mdat, 0, 16);
    }

    long samplesWritten() {
        return samples;
    }

    /** A live recording: the index is checkpointed as it runs. Before the first sample. */
    void enableCheckpoints() {
        if (mdatStart >= 0) {
            throw new IllegalStateException("after the first sample");
        }
        checkpoints = true;
    }

    int checkpoints() {
        return checkpointCount;
    }

    /**
     * A segment's samples are all written: checkpoints the index when one is
     * due. A checkpoint that fails is not a reason to stop the recording; the
     * next one is tried after another interval.
     */
    void segmentWritten() throws IOException {
        if (!checkpoints || closed || mdatStart < 0 || samples == 0
                || maxMediaUs - checkpointedUs < checkpointIntervalUs) {
            return;
        }
        checkpoint();
    }

    private void checkpoint() throws IOException {
        flush();
        long mdatEnd = position;
        long cut = endTogether ? commonEndUs() : Long.MAX_VALUE;
        List<TrackTables> tables = new ArrayList<>();
        for (TrackState t : tracks) {
            if (t.count == 0) {
                continue;
            }
            long keep = cut == Long.MAX_VALUE ? t.count : t.countUpTo(cut);
            if (keep > 0) {
                tables.add(new TrackTables(t.view(keep)));
            }
        }
        checkpointedUs = maxMediaUs;
        if (tables.isEmpty()) {
            return;
        }
        file.seek(mdatStart + 8);
        file.writeLong(mdatEnd - mdatStart);
        boolean co64 = mdatEnd > 0xFFFFFFFFL;
        long moovSize = moovSize(tables, co64);
        long moovAt = mdatEnd;
        file.seek(moovAt);
        writeMoov(tables, co64, moovSize);
        checkMoovSize(moovAt, moovSize);
        sync();
        writeMarker(moovAt);
        sync();
        if (checkpointAt >= 0) {
            rename(checkpointAt, "free");
            sync();
        }
        rename(moovAt, "moov");
        sync();
        checkpointAt = moovAt;
        checkpointCount++;
        checkpointIntervalUs = Math.min(CHECKPOINT_MAX_US,
                Math.max(CHECKPOINT_MIN_US, CHECKPOINT_MIN_US * (moovSize / CHECKPOINT_MOOV_STEP)));
        // A new mdat after the checkpoint.
        position = moovAt + moovSize;
        file.seek(position);
        mdatStart = position;
        byte[] mdat = new byte[16];
        putInt(mdat, 0, 1);
        putFourcc(mdat, 4, "mdat");
        putInt(mdat, 12, 16);
        writeBytes(mdat, 0, 16);
        lastTrack = -1;
    }

    private void writeMarker(long moovAt) throws IOException {
        byte[] at = new byte[8];
        putInt(at, 0, (int) (moovAt >>> 32));
        putInt(at, 4, (int) moovAt);
        file.seek(reserveStart - Mp4Recovery.MARKER_SIZE + 12);
        file.write(at);
    }

    private void rename(long boxAt, String type) throws IOException {
        byte[] name = new byte[4];
        putFourcc(name, 0, type);
        file.seek(boxAt + 4);
        file.write(name);
    }

    private void sync() throws IOException {
        file.getFD().sync();
    }

    /**
     * The title and author the file carries ({@link
     * com.solarized.firedown.utils.MediaTags}), written into the moov at
     * close; null or empty for none. A tag that cannot be built is left out,
     * never a reason to lose the file.
     */
    void setTags(Map<String, String> tags) {
        setTags(tags, null);
    }

    /** The same, with an audio file's cover art (a JPEG or PNG; null for none). */
    void setTags(Map<String, String> tags, byte[] cover) {
        byte[] box;
        try {
            box = Mp4Tags.udta(tags, cover);
        } catch (RuntimeException e) {
            box = new byte[0];
        }
        udta = box;
    }

    /**
     * Adds a track. Throws {@link IllegalArgumentException} when the format
     * cannot be written (no codec configuration, an unsupported codec): the
     * sample entry is built now, not at close, so that refusal comes before
     * any sample is written.
     */
    int addTrack(Format format) throws IOException {
        return addTrack(format, null);
    }

    /**
     * Adds a track whose sample entry is the source's own ({@link SourceSampleEntry}),
     * for a codec no writer here builds; with {@code sourceEntry} null, as
     * {@link #addTrack(Format)}.
     */
    int addTrack(Format format, @Nullable byte[] sourceEntry) throws IOException {
        return addTrack(format, sourceEntry, null);
    }

    /**
     * As {@link #addTrack(Format, byte[])}, with HDR static metadata boxes
     * ({@code mdcv}, {@code clli}: {@link SourceSampleEntry#hdrBoxes}) added to
     * a video entry built here. A video track with none gets them from its
     * first samples' SEI ({@link HdrSei}).
     */
    int addTrack(Format format, @Nullable byte[] sourceEntry, @Nullable byte[] hdrBoxes)
            throws IOException {
        if (closed) {
            throw new IllegalStateException("closed");
        }
        byte[] entryBytes;
        int nalLengthSize = 0;
        if (sourceEntry != null) {
            entryBytes = sourceEntry;
            nalLengthSize = SourceSampleEntry.nalLengthSize(sourceEntry);
        } else if (ExtraSampleEntries.handles(format.sampleMimeType)) {
            // AC-3/E-AC-3 read their box from the first sync frame.
            entryBytes = ExtraSampleEntries.needsFirstSample(format)
                    ? null : ExtraSampleEntries.build(format, null);
        } else {
            ByteBuffer entry;
            try {
                entry = FiredownBoxes.sampleEntry(format);
            } catch (IllegalStateException | NullPointerException | IndexOutOfBoundsException e) {
                throw new IllegalArgumentException(e.getMessage(), e);
            }
            entryBytes = new byte[entry.remaining()];
            entry.get(entryBytes);
        }
        if (entryBytes != null && sourceEntry == null) {
            entryBytes = SourceSampleEntry.withHdrBoxes(entryBytes, hdrBoxes);
        }
        TrackState t = new TrackState(tracks.size() + 1, format, entryBytes,
                new IndexFile(scratchDir), sourceEntry != null, nalLengthSize);
        t.hdrSearch = t.annexB && entryBytes != null && t.nalLengthSize > 0
                && !SourceSampleEntry.hasChild(entryBytes, "mdcv")
                && !SourceSampleEntry.hasChild(entryBytes, "clli")
                && (MimeTypes.VIDEO_H264.equals(format.sampleMimeType)
                || MimeTypes.VIDEO_H265.equals(format.sampleMimeType));
        tracks.add(t);
        return tracks.size() - 1;
    }

    /**
     * Adds a subtitle track: 3GPP timed text ({@code tx3g}), which Android's
     * MediaPlayer, ExoPlayer, VLC, QuickTime and FFmpeg read (WebVTT in MP4,
     * {@code wvtt}, is ExoPlayer and FFmpeg only). Its samples are a 16-bit
     * length and UTF-8 text, contiguous: an empty one fills a gap. Written
     * enabled (the user chose it), language in mdhd.
     *
     * @param language a language tag ("en") or ISO 639-2 code, or null for "und"
     */
    int addTextTrack(@Nullable String language) throws IOException {
        Format format = new Format.Builder()
                .setSampleMimeType(MimeTypes.APPLICATION_TX3G)
                .setLanguage(language)
                .build();
        return addTrack(format, tx3gEntry());
    }

    /** A tx3g sample entry (3GPP TS 26.245 5.16): centred at the bottom, white, one font. */
    static byte[] tx3gEntry() {
        byte[] font = "Serif".getBytes(StandardCharsets.ISO_8859_1);
        int ftab = 8 + 2 + 2 + 1 + font.length;
        int size = 8 + 8 + 4 + 1 + 1 + 4 + 8 + 12 + ftab;
        byte[] e = new byte[size];
        putInt(e, 0, size);
        putFourcc(e, 4, "tx3g");
        e[15] = 1;                    // data_reference_index
        int p = 16 + 4;               // displayFlags 0
        e[p++] = 1;                   // horizontal: centre
        e[p++] = (byte) 0xFF;         // vertical: bottom
        p += 4;                       // background: transparent
        p += 8;                       // BoxRecord: the whole frame
        p += 4;                       // StyleRecord: startChar, endChar 0
        e[p + 1] = 1;                 // font ID 1
        p += 2;
        p += 1;                       // face: plain
        e[p++] = 0x12;                // size 18
        e[p++] = (byte) 0xFF;         // white
        e[p++] = (byte) 0xFF;
        e[p++] = (byte) 0xFF;
        e[p++] = (byte) 0xFF;
        putInt(e, p, ftab);
        putFourcc(e, p + 4, "ftab");
        e[p + 9] = 1;                 // one entry
        e[p + 11] = 1;                // font ID 1
        e[p + 12] = (byte) font.length;
        System.arraycopy(font, 0, e, p + 13, font.length);
        return e;
    }

    /** Writes one sample (Annex B for H.264/H.265; the bytes are not kept). */
    void writeSample(int trackIndex, byte[] data, int offset, int length, long presentationUs,
                     boolean keyframe) throws IOException {
        if (mdatStart < 0) {
            startMdat();
        }
        TrackState t = tracks.get(trackIndex);
        if (t.entry == null) {
            t.entry = ExtraSampleEntries.build(t.format, Arrays.copyOfRange(data, offset, offset + length));
        }
        if (t.ac4) {
            // An MP4 sample is the raw frame: no sync header (TS frames have
            // one, Media3's MP4 extractor adds one), no CRC.
            int[] raw = Ac4Dsi.rawFrame(data, offset, length);
            offset = raw[0];
            length = raw[1];
        }
        if (t.annexB) {
            nals.find(data, offset, offset + length);
            if (t.hdrSearch) {
                findHdr(t, data);
            }
        }
        if (trackIndex != lastTrack) {
            t.startChunk(position);
            lastTrack = trackIndex;
        }
        int size = length;
        if (t.annexB) {
            size = nals.avccSize() + (t.nalLengthSize - 4) * nals.count();
            for (int i = 0; i < nals.count(); i++) {
                int unit = nals.length(i);
                putLength(nalLength, t.nalLengthSize, unit);
                writeBytes(nalLength, 0, t.nalLengthSize);
                writeBytes(data, nals.start(i), unit);
            }
        } else {
            writeBytes(data, offset, length);
        }
        t.addSample(size, presentationUs, keyframe);
        samples++;
        maxMediaUs = Math.max(maxMediaUs, presentationUs);
    }

    /**
     * Looks for HDR static metadata SEI in the sample just split into NAL
     * units, for the first {@link #HDR_SEARCH_SAMPLES} samples of the track
     * (encoders put it with the first keyframe).
     */
    private void findHdr(TrackState t, byte[] data) {
        boolean hevc = MimeTypes.VIDEO_H265.equals(t.format.sampleMimeType);
        for (int i = 0; i < nals.count(); i++) {
            HdrSei.scan(data, nals.start(i), nals.start(i) + nals.length(i), hevc, t.hdrFound);
        }
        boolean both = t.hdrFound[0] != null && t.hdrFound[1] != null;
        if (both || t.count + 1 >= HDR_SEARCH_SAMPLES) {
            t.entry = SourceSampleEntry.withHdrBoxes(t.entry, HdrSei.join(t.hdrFound));
            t.hdrSearch = false;
        }
    }

    /**
     * Keeps an audio track's priming out of the presentation: the edit list
     * starts at the format's {@code encoderDelay} and leaves out its
     * {@code encoderPadding}, as the source MP4's edit did, and lasts no longer
     * than {@code presentedUs} when that is above 0 (the source's edit length).
     * For the audio extraction, which writes the samples as the source had them.
     */
    void keepGapless(int trackIndex, long presentedUs) {
        TrackState t = tracks.get(trackIndex);
        t.gapless = true;
        t.gaplessPresentedUs = Math.max(0, presentedUs);
    }

    /**
     * The padding at the track's end, known only once its last sample came (a
     * Matroska source's DiscardPadding): left out of the gapless edit like
     * the format's {@code encoderPadding}. Call before {@link #close}.
     */
    void setEncoderPadding(int trackIndex, int samples) {
        TrackState t = tracks.get(trackIndex);
        t.gapless = true;
        t.paddingSamples = Math.max(0, samples);
    }

    /**
     * The file ended early (a stop, a Finish, a source cut short): the audio's
     * last sample is not the stream's end, so a gapless edit keeps the encoder
     * delay but no longer leaves out the padding or caps the length.
     */
    void endedEarly() {
        for (TrackState t : tracks) {
            t.endedEarly = true;
        }
    }

    /**
     * At close, cuts every track at the time the earliest one ends: a pair
     * of renditions stopped (or ended live) while one lane is a segment
     * ahead of the other. The cut samples' bytes stay in mdat, unreferenced.
     */
    void endTracksTogether() {
        endTogether = true;
    }

    /** Stops writing and deletes the scratch files; the output is left as it is. */
    void abandon() {
        if (closed) {
            return;
        }
        closed = true;
        for (TrackState t : tracks) {
            t.discard();
        }
        try {
            file.close();
        } catch (IOException ignored) {
            // Being thrown away.
        }
    }

    /** Whether {@link #close} got as far as naming the index: only then does the file play. */
    boolean indexWritten() {
        return indexWritten;
    }

    /** Writes the index and closes the file. With no sample written, the file is left empty. */
    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            flush();
            if (samples == 0) {
                file.setLength(0);
                return;
            }
            for (TrackState t : tracks) {
                if (t.hdrSearch) {
                    t.entry = SourceSampleEntry.withHdrBoxes(t.entry, HdrSei.join(t.hdrFound));
                    t.hdrSearch = false;
                }
            }
            if (endTogether) {
                trimToCommonEnd();
            }
            long mdatEnd = position;
            file.seek(mdatStart + 8);
            file.writeLong(mdatEnd - mdatStart);
            List<TrackTables> tables = new ArrayList<>();
            for (TrackState t : tracks) {
                t.finishIndex();
                if (t.count > 0) {
                    tables.add(new TrackTables(t));
                }
            }
            boolean co64 = mdatEnd > 0xFFFFFFFFL;
            long moovSize = moovSize(tables, co64);
            long moovAt;
            if (moovSize + 8 <= reserveSize) {
                // Into the reserve, before mdat; the rest stays a free box.
                moovAt = reserveStart;
                file.seek(moovAt);
                writeMoov(tables, co64, moovSize);
                checkMoovSize(moovAt, moovSize);
                byte[] free = new byte[8];
                putInt(free, 0, (int) (reserveSize - moovSize));
                putFourcc(free, 4, "free");
                writeRaw(free, 0, 8);
            } else {
                moovAt = mdatEnd;
                file.seek(moovAt);
                writeMoov(tables, co64, moovSize);
                checkMoovSize(moovAt, moovSize);
            }
            flushRaw();
            if (checkpointAt >= 0) {
                // The final index replaces the newest checkpoint: durable
                // first, then the checkpoint goes (the marker still names it
                // until this index is named), then this one is named.
                sync();
                rename(checkpointAt, "free");
                sync();
            }
            // Written as a free box, named moov last: a close that fails
            // halfway leaves no half index for a player to read.
            file.seek(moovAt + 4);
            byte[] name = new byte[4];
            putFourcc(name, 0, "moov");
            file.write(name);
            indexWritten = true;
        } finally {
            for (TrackState t : tracks) {
                t.discard();
            }
            file.close();
        }
    }

    /** The earliest track's last presentation time, or {@link Long#MAX_VALUE} with fewer than two tracks. */
    private long commonEndUs() {
        long end = Long.MAX_VALUE;
        int withSamples = 0;
        for (TrackState t : tracks) {
            if (t.count > 0 && !t.text) {
                end = Math.min(end, t.maxPtsUs);
                withSamples++;
            }
        }
        return withSamples < 2 ? Long.MAX_VALUE : end;
    }

    /** Drops each track's samples presented after the earliest track's last one. */
    private void trimToCommonEnd() throws IOException {
        long end = commonEndUs();
        if (end == Long.MAX_VALUE) {
            return;
        }
        for (TrackState t : tracks) {
            if (t.count == 0 || t.text || t.maxPtsUs <= end) {
                continue;
            }
            IndexFile.Reader r = t.index.reader();
            long keep = 0;
            while (r.next() && r.ptsUs <= end) {
                keep++;
            }
            if (keep == 0) {
                // The tracks do not overlap: nothing to line up.
                continue;
            }
            samples -= t.count - keep;
            t.truncate(keep);
            cutAtUs = end;
        }
    }

    /** The time the tracks were cut at by {@link #endTracksTogether}, or {@link Long#MAX_VALUE}. */
    long cutAtUs() {
        return cutAtUs;
    }

    private void checkMoovSize(long moovAt, long moovSize) throws IOException {
        flushRaw();
        if (moovAt + moovSize != file.getFilePointer()) {
            throw new IOException("moov is " + (file.getFilePointer() - moovAt)
                    + " bytes, sized " + moovSize);
        }
    }

    // ---- sample data ------------------------------------------------------

    private void writeBytes(byte[] b) throws IOException {
        writeBytes(b, 0, b.length);
    }

    private void writeBytes(byte[] b, int off, int len) throws IOException {
        if (len > out.length - outLength) {
            flush();
        }
        if (len >= out.length) {
            file.write(b, off, len);
        } else {
            System.arraycopy(b, off, out, outLength, len);
            outLength += len;
        }
        position += len;
    }

    private void flush() throws IOException {
        if (outLength > 0) {
            file.write(out, 0, outLength);
            outLength = 0;
        }
    }

    // ---- the index --------------------------------------------------------

    /** Writes raw bytes at the file pointer (close only, after the data is flushed). */
    private void writeRaw(byte[] b, int off, int len) throws IOException {
        if (len > out.length - outLength) {
            flushRaw();
        }
        if (len >= out.length) {
            file.write(b, off, len);
        } else {
            System.arraycopy(b, off, out, outLength, len);
            outLength += len;
        }
    }

    private void flushRaw() throws IOException {
        flush();
    }

    private final Box box = new Box();

    /** A writer of big-endian fields into the output buffer. */
    private final class Box {
        private final byte[] scratch = new byte[8];

        void u8(int v) throws IOException {
            scratch[0] = (byte) v;
            writeRaw(scratch, 0, 1);
        }

        void u16(int v) throws IOException {
            scratch[0] = (byte) (v >> 8);
            scratch[1] = (byte) v;
            writeRaw(scratch, 0, 2);
        }

        void u32(long v) throws IOException {
            putInt(scratch, 0, (int) v);
            writeRaw(scratch, 0, 4);
        }

        void u64(long v) throws IOException {
            putInt(scratch, 0, (int) (v >>> 32));
            putInt(scratch, 4, (int) v);
            writeRaw(scratch, 0, 8);
        }

        void header(long size, String type) throws IOException {
            u32(size);
            fourcc(type);
        }

        void fullHeader(long size, String type, int version, int flags) throws IOException {
            header(size, type);
            u32(((long) version << 24) | (flags & 0xFFFFFF));
        }

        void fourcc(String s) throws IOException {
            byte[] b = s.getBytes(StandardCharsets.ISO_8859_1);
            writeRaw(b, 0, 4);
        }

        void bytes(byte[] b) throws IOException {
            writeRaw(b, 0, b.length);
        }

        void zeros(int n) throws IOException {
            for (int i = 0; i < n; i++) {
                u8(0);
            }
        }

        void matrix() throws IOException {
            u32(0x00010000);
            u32(0);
            u32(0);
            u32(0);
            u32(0x00010000);
            u32(0);
            u32(0);
            u32(0);
            u32(0x40000000);
        }
    }

    /** What the tables of one track need, computed in a first pass over its index. */
    private static final class TrackTables {
        final TrackState t;
        final int timescale;
        final boolean video;
        final boolean text;
        int sttsEntries;
        int cttsEntries;
        int syncCount;
        /** The shift that keeps composition offsets non-negative (B-frames). */
        long delayTicks;
        long minPtsTicks;
        /** Decode time of the first sample: the decode timeline starts there. */
        long firstDtsTicks;
        long mediaDurationTicks;
        long presentedDurationTicks;
        final int stscEntries;

        TrackTables(TrackState t) throws IOException {
            this.t = t;
            video = MimeTypes.isVideo(t.format.sampleMimeType);
            text = t.text;
            int rate = t.format.sampleRate;
            timescale = video ? VIDEO_TIMESCALE : text ? MOVIE_TIMESCALE : (rate > 0 ? rate : VIDEO_TIMESCALE);
            stscEntries = t.stscEntries();
            Pass p = new Pass(this);
            long prevDelta = Long.MIN_VALUE;
            long prevCtts = Long.MIN_VALUE;
            long maxEnd = Long.MIN_VALUE;
            minPtsTicks = Long.MAX_VALUE;
            long count = 0;
            long lastDelta = 0;
            long firstDts = 0;
            long lastDts = 0;
            Sample s;
            while ((s = p.next()) != null) {
                if (count == 0) {
                    firstDts = s.dtsTicks;
                }
                lastDts = s.dtsTicks;
                if (s.key) {
                    syncCount++;
                }
                minPtsTicks = Math.min(minPtsTicks, s.ptsTicks);
                delayTicks = Math.max(delayTicks, s.dtsTicks - s.ptsTicks);
                if (s.durationTicks != prevDelta) {
                    sttsEntries++;
                    prevDelta = s.durationTicks;
                }
                lastDelta = s.durationTicks;
                maxEnd = Math.max(maxEnd, s.ptsTicks + s.durationTicks);
                count++;
            }
            firstDtsTicks = firstDts;
            mediaDurationTicks = lastDts - firstDts + lastDelta;
            presentedDurationTicks = maxEnd - minPtsTicks;
            if (!video) {
                // Audio is not reordered: decode time is presentation time
                // (kept increasing), no composition offsets.
                delayTicks = 0;
                minPtsTicks = firstDts;
                presentedDurationTicks = mediaDurationTicks;
                // Opus priming (pre-skip) is NOT trimmed by the edit: the dOps
                // box carries it and decoders apply it (FFmpeg writes it so);
                // trimming it here too would skip it twice.
                if (t.gapless && t.format.sampleRate > 0) {
                    // AAC priming and padding, written with the samples: the
                    // edit starts after the delay and ends before the padding,
                    // as the source's own edit did (ticks are samples here).
                    long delay = Math.round(t.format.encoderDelay * (double) timescale / t.format.sampleRate);
                    int paddingSamples = t.paddingSamples >= 0 ? t.paddingSamples : t.format.encoderPadding;
                    long padding = t.endedEarly ? 0
                            : Math.round(paddingSamples * (double) timescale / t.format.sampleRate);
                    if (delay >= 0 && padding >= 0 && delay + padding < mediaDurationTicks) {
                        delayTicks = delay;
                        presentedDurationTicks = mediaDurationTicks - delay - padding;
                        if (t.gaplessPresentedUs > 0 && !t.endedEarly) {
                            // The source's edit length: its last frame's own
                            // (shorter) duration is not in the sample times.
                            presentedDurationTicks = Math.max(1,
                                    Math.min(presentedDurationTicks, ticks(t.gaplessPresentedUs)));
                        }
                    }
                }
            }
            // Composition offsets, with the delay known: a second pass.
            if (video) {
                Pass q = new Pass(this);
                while ((s = q.next()) != null) {
                    long ctts = s.ptsTicks - s.dtsTicks + delayTicks;
                    if (ctts != prevCtts) {
                        cttsEntries++;
                        prevCtts = ctts;
                    }
                }
                if (cttsEntries == 1 && prevCtts == 0) {
                    cttsEntries = 0;
                }
            }
        }

        long ticks(long us) {
            return Math.round(us * (double) timescale / 1_000_000.0);
        }

        boolean allSync() {
            return syncCount == t.count;
        }
    }

    private static final class Sample {
        int size;
        boolean key;
        long ptsTicks;
        long dtsTicks;
        long durationTicks;
    }

    /**
     * One pass over a track's index, in decode order, yielding each sample's
     * presentation time, its decode time and its duration (to the next
     * decode time). Video decode times are the presentation times sorted,
     * with a bounded window (B-frames); audio is not reordered, its decode
     * time is its presentation time, kept increasing. The returned sample is
     * reused by the next call.
     */
    private static final class Pass {
        private final TrackTables tt;
        private final IndexFile.Reader in;
        private final long[] heap = new long[REORDER_WINDOW + 2];
        private int heapSize;
        private final long[] ringPts = new long[REORDER_WINDOW + 2];
        private final int[] ringSize = new int[REORDER_WINDOW + 2];
        private final boolean[] ringKey = new boolean[REORDER_WINDOW + 2];
        private final Sample sample = new Sample();
        private long read;
        private long emitted;
        private long sortedTaken;
        private long lastSorted = Long.MIN_VALUE;
        private long pendingDts = Long.MIN_VALUE;
        private boolean pending;
        private long lastDuration;

        Pass(TrackTables tt) throws IOException {
            this.tt = tt;
            in = tt.t.index.reader();
        }

        /** The next sample, or null at the end. */
        Sample next() throws IOException {
            // Fill the window so that the smallest time in it is the next decode time.
            while (read - emitted <= REORDER_WINDOW && read < tt.t.count) {
                if (!in.next()) {
                    throw new IOException("sample index ends early");
                }
                long ticks = tt.ticks(in.ptsUs);
                int slot = (int) (read % ringPts.length);
                ringPts[slot] = ticks;
                ringSize[slot] = in.size;
                ringKey[slot] = in.key;
                if (tt.video) {
                    push(ticks);
                }
                read++;
            }
            if (!pending) {
                if (sortedTaken >= read) {
                    return null;
                }
                pendingDts = sorted();
                pending = true;
            }
            Sample s = sample;
            int slot = (int) (emitted % ringPts.length);
            s.size = ringSize[slot];
            s.key = ringKey[slot];
            s.ptsTicks = ringPts[slot];
            s.dtsTicks = pendingDts;
            emitted++;
            if (sortedTaken < read) {
                long next = sorted();
                s.durationTicks = Math.max(1, next - pendingDts);
                pendingDts = next;
            } else {
                s.durationTicks = lastDuration > 0 ? lastDuration : defaultDuration();
                pending = false;
            }
            lastDuration = s.durationTicks;
            return s;
        }

        private long sorted() {
            long v = tt.video ? pop() : ringPts[(int) (sortedTaken % ringPts.length)];
            sortedTaken++;
            if (v <= lastSorted) {
                // Reordered deeper than the window, or audio stepping back:
                // keep decode times increasing.
                v = lastSorted + 1;
            }
            lastSorted = v;
            return v;
        }

        private void push(long v) {
            int i = heapSize++;
            heap[i] = v;
            while (i > 0) {
                int parent = (i - 1) / 2;
                if (heap[parent] <= heap[i]) {
                    break;
                }
                long tmp = heap[parent];
                heap[parent] = heap[i];
                heap[i] = tmp;
                i = parent;
            }
        }

        private long pop() {
            long top = heap[0];
            heap[0] = heap[--heapSize];
            int i = 0;
            while (true) {
                int l = 2 * i + 1;
                int r = l + 1;
                int m = i;
                if (l < heapSize && heap[l] < heap[m]) {
                    m = l;
                }
                if (r < heapSize && heap[r] < heap[m]) {
                    m = r;
                }
                if (m == i) {
                    break;
                }
                long tmp = heap[m];
                heap[m] = heap[i];
                heap[i] = tmp;
                i = m;
            }
            return top;
        }

        private long defaultDuration() {
            return tt.video ? tt.timescale / 30 : 1024;
        }
    }

    private long moovSize(List<TrackTables> tables, boolean co64) {
        long size = 8 + mvhdSize(tables);
        for (TrackTables tt : tables) {
            size += trakSize(tt, co64);
        }
        return size + udta.length;
    }

    private static boolean wide(long v) {
        return v > 0xFFFFFFFFL;
    }

    private long movieDuration(List<TrackTables> tables) {
        long d = 0;
        for (TrackTables tt : tables) {
            d = Math.max(d, editDurationMovie(tt) + emptyEditMovie(tt));
        }
        return d;
    }

    private static long toMovie(long ticks, int timescale) {
        return Math.round(ticks * (double) MOVIE_TIMESCALE / timescale);
    }

    private static long editDurationMovie(TrackTables tt) {
        // Rounded up: an edit a fraction of a millisecond short would cut the
        // last sample, which players then drop or clamp.
        long movie = (tt.presentedDurationTicks * MOVIE_TIMESCALE + tt.timescale - 1) / tt.timescale;
        return Math.max(1, movie);
    }

    private static long emptyEditMovie(TrackTables tt) {
        return toMovie(tt.minPtsTicks, tt.timescale);
    }

    private int mvhdSize(List<TrackTables> tables) {
        return wide(movieDuration(tables)) ? 120 : 108;
    }

    private long trakSize(TrackTables tt, boolean co64) {
        long size = 8;
        size += tkhdSize(tt);
        size += edtsSize(tt);
        size += mdiaSize(tt, co64);
        return size;
    }

    private int tkhdSize(TrackTables tt) {
        return wide(emptyEditMovie(tt) + editDurationMovie(tt)) ? 104 : 92;
    }

    private int elstEntries(TrackTables tt) {
        return emptyEditMovie(tt) > 0 ? 2 : 1;
    }

    private boolean elstWide(TrackTables tt) {
        return wide(editDurationMovie(tt)) || wide(emptyEditMovie(tt))
                || wide(tt.minPtsTicks + tt.delayTicks - tt.firstDtsTicks);
    }

    private int edtsSize(TrackTables tt) {
        int entry = elstWide(tt) ? 20 : 12;
        return 8 + 16 + elstEntries(tt) * entry;
    }

    private long mdiaSize(TrackTables tt, boolean co64) {
        return 8 + mdhdSize(tt) + hdlrSize(tt) + minfSize(tt, co64);
    }

    private int mdhdSize(TrackTables tt) {
        return wide(tt.mediaDurationTicks) ? 44 : 32;
    }

    private static String handlerName(TrackTables tt) {
        return tt.video ? "VideoHandler" : tt.text ? "SubtitleHandler" : "SoundHandler";
    }

    private int hdlrSize(TrackTables tt) {
        return 32 + handlerName(tt).length() + 1;
    }

    private long minfSize(TrackTables tt, boolean co64) {
        int mhd = tt.video ? 20 : tt.text ? 12 : 16;
        int dinf = 8 + 16 + 12;
        return 8 + mhd + dinf + stblSize(tt, co64);
    }

    private long stblSize(TrackTables tt, boolean co64) {
        long size = 8;
        size += 16 + tt.t.entry().length;                     // stsd
        size += 16 + 8L * tt.sttsEntries;                     // stts
        if (tt.cttsEntries > 0) {
            size += 16 + 8L * tt.cttsEntries;                 // ctts
        }
        if (!tt.allSync()) {
            size += 16 + 4L * tt.syncCount;                   // stss
        }
        size += 16 + 12L * tt.stscEntries;                    // stsc
        size += 20 + 4L * tt.t.count;                         // stsz
        size += 16 + (co64 ? 8L : 4L) * tt.t.chunkCount;      // stco / co64
        return size;
    }

    private void writeMoov(List<TrackTables> tables, boolean co64, long moovSize) throws IOException {
        Box b = box;
        b.header(moovSize, "free");
        long dur = movieDuration(tables);
        boolean v1 = wide(dur);
        b.fullHeader(mvhdSize(tables), "mvhd", v1 ? 1 : 0, 0);
        if (v1) {
            b.u64(0);
            b.u64(0);
            b.u32(MOVIE_TIMESCALE);
            b.u64(dur);
        } else {
            b.u32(0);
            b.u32(0);
            b.u32(MOVIE_TIMESCALE);
            b.u32(dur);
        }
        b.u32(0x00010000); // rate
        b.u16(0x0100);     // volume
        b.zeros(10);
        b.matrix();
        b.zeros(24);
        b.u32(tables.size() + 1L);
        for (TrackTables tt : tables) {
            writeTrak(tt, co64);
        }
        b.bytes(udta);
    }

    private void writeTrak(TrackTables tt, boolean co64) throws IOException {
        Box b = box;
        b.header(trakSize(tt, co64), "trak");
        long tkDur = emptyEditMovie(tt) + editDurationMovie(tt);
        boolean v1 = wide(tkDur);
        b.fullHeader(tkhdSize(tt), "tkhd", v1 ? 1 : 0, 3);
        if (v1) {
            b.u64(0);
            b.u64(0);
            b.u32(tt.t.id);
            b.u32(0);
            b.u64(tkDur);
        } else {
            b.u32(0);
            b.u32(0);
            b.u32(tt.t.id);
            b.u32(0);
            b.u32(tkDur);
        }
        b.zeros(8);
        b.u16(0); // layer
        b.u16(0); // alternate group
        b.u16(tt.video || tt.text ? 0 : 0x0100);
        b.u16(0);
        b.matrix();
        Format f = tt.t.format;
        int width = tt.video && f.width > 0 ? f.width : 0;
        int height = tt.video && f.height > 0 ? f.height : 0;
        if (tt.video && f.pixelWidthHeightRatio > 0 && f.pixelWidthHeightRatio != 1f) {
            width = Math.round(width * f.pixelWidthHeightRatio);
        }
        b.u32((long) width << 16);
        b.u32((long) height << 16);

        // edts / elst: an empty edit up to the first presented sample, then the media.
        boolean ew = elstWide(tt);
        b.header(edtsSize(tt), "edts");
        b.fullHeader(edtsSize(tt) - 8L, "elst", ew ? 1 : 0, 0);
        b.u32(elstEntries(tt));
        if (emptyEditMovie(tt) > 0) {
            edit(ew, emptyEditMovie(tt), -1);
        }
        edit(ew, editDurationMovie(tt), tt.minPtsTicks + tt.delayTicks - tt.firstDtsTicks);

        b.header(mdiaSize(tt, co64), "mdia");
        boolean mv1 = wide(tt.mediaDurationTicks);
        b.fullHeader(mdhdSize(tt), "mdhd", mv1 ? 1 : 0, 0);
        if (mv1) {
            b.u64(0);
            b.u64(0);
            b.u32(tt.timescale);
            b.u64(tt.mediaDurationTicks);
        } else {
            b.u32(0);
            b.u32(0);
            b.u32(tt.timescale);
            b.u32(tt.mediaDurationTicks);
        }
        b.u16(packedLanguage(tt.t.format.language));
        b.u16(0);
        String name = handlerName(tt);
        b.fullHeader(hdlrSize(tt), "hdlr", 0, 0);
        b.u32(0);
        b.fourcc(tt.video ? "vide" : tt.text ? "sbtl" : "soun");
        b.zeros(12);
        b.bytes(name.getBytes(StandardCharsets.ISO_8859_1));
        b.u8(0);

        b.header(minfSize(tt, co64), "minf");
        if (tt.video) {
            b.fullHeader(20, "vmhd", 0, 1);
            b.zeros(8);
        } else if (tt.text) {
            // A null media header, as FFmpeg writes for tx3g in MP4.
            b.fullHeader(12, "nmhd", 0, 0);
        } else {
            b.fullHeader(16, "smhd", 0, 0);
            b.zeros(4);
        }
        b.header(36, "dinf");
        b.fullHeader(28, "dref", 0, 0);
        b.u32(1);
        b.fullHeader(12, "url ", 0, 1);

        b.header(stblSize(tt, co64), "stbl");
        b.fullHeader(16L + tt.t.entry().length, "stsd", 0, 0);
        b.u32(1);
        b.bytes(tt.t.entry());
        writeTimeTables(tt);
        writeStsc(tt);
        writeStsz(tt);
        writeChunkOffsets(tt, co64);
    }

    private void edit(boolean wide, long durationMovie, long mediaTime) throws IOException {
        if (wide) {
            box.u64(durationMovie);
            box.u64(mediaTime);
        } else {
            box.u32(durationMovie);
            box.u32(mediaTime);
        }
        box.u16(1);
        box.u16(0);
    }

    private void writeTimeTables(TrackTables tt) throws IOException {
        Box b = box;
        b.fullHeader(16 + 8L * tt.sttsEntries, "stts", 0, 0);
        b.u32(tt.sttsEntries);
        Pass p = new Pass(tt);
        Sample s;
        long run = 0;
        long value = Long.MIN_VALUE;
        while ((s = p.next()) != null) {
            if (s.durationTicks != value) {
                if (run > 0) {
                    b.u32(run);
                    b.u32(value);
                }
                value = s.durationTicks;
                run = 0;
            }
            run++;
        }
        if (run > 0) {
            b.u32(run);
            b.u32(value);
        }
        if (tt.cttsEntries > 0) {
            b.fullHeader(16 + 8L * tt.cttsEntries, "ctts", 0, 0);
            b.u32(tt.cttsEntries);
            p = new Pass(tt);
            run = 0;
            value = Long.MIN_VALUE;
            while ((s = p.next()) != null) {
                long ctts = s.ptsTicks - s.dtsTicks + tt.delayTicks;
                if (ctts != value) {
                    if (run > 0) {
                        b.u32(run);
                        b.u32(value);
                    }
                    value = ctts;
                    run = 0;
                }
                run++;
            }
            if (run > 0) {
                b.u32(run);
                b.u32(value);
            }
        }
        if (!tt.allSync()) {
            b.fullHeader(16 + 4L * tt.syncCount, "stss", 0, 0);
            b.u32(tt.syncCount);
            p = new Pass(tt);
            long n = 1;
            while ((s = p.next()) != null) {
                if (s.key) {
                    b.u32(n);
                }
                n++;
            }
        }
    }

    private void writeStsc(TrackTables tt) throws IOException {
        Box b = box;
        TrackState t = tt.t;
        b.fullHeader(16 + 12L * tt.stscEntries, "stsc", 0, 0);
        b.u32(tt.stscEntries);
        int prev = -1;
        for (int i = 0; i < t.chunkCount; i++) {
            if (t.chunkSamples[i] != prev) {
                b.u32(i + 1L);
                b.u32(t.chunkSamples[i]);
                b.u32(1);
                prev = t.chunkSamples[i];
            }
        }
    }

    private void writeStsz(TrackTables tt) throws IOException {
        Box b = box;
        b.fullHeader(20 + 4L * tt.t.count, "stsz", 0, 0);
        b.u32(0);
        b.u32(tt.t.count);
        // Sizes in decode order: straight from the index.
        IndexFile.Reader in = tt.t.index.reader();
        for (long i = 0; i < tt.t.count; i++) {
            if (!in.next()) {
                throw new IOException("sample index ends early");
            }
            b.u32(in.size);
        }
    }

    private void writeChunkOffsets(TrackTables tt, boolean co64) throws IOException {
        Box b = box;
        TrackState t = tt.t;
        b.fullHeader(16 + (co64 ? 8L : 4L) * t.chunkCount, co64 ? "co64" : "stco", 0, 0);
        b.u32(t.chunkCount);
        for (int i = 0; i < t.chunkCount; i++) {
            if (co64) {
                b.u64(t.chunkOffsets[i]);
            } else {
                b.u32(t.chunkOffsets[i]);
            }
        }
    }

    // ---- per track --------------------------------------------------------

    private static final class TrackState {
        final int id;
        final Format format;
        /** The stsd entry; null until the first sample for a codec built from it. */
        @Nullable byte[] entry;
        final boolean annexB;
        /** The NAL length field written before each unit of an Annex B track. */
        final int nalLengthSize;
        /** AC-4: each sample loses its sync header. */
        final boolean ac4;
        /** A subtitle track (tx3g). */
        final boolean text;
        /** Still looking for HDR static metadata in the samples' SEI. */
        boolean hdrSearch;
        /** Audio whose edit list skips the format's encoder delay and padding ({@link #keepGapless}). */
        boolean gapless;
        /** With {@link #gapless}: the presented length the source stated, or 0. */
        long gaplessPresentedUs;
        /** {@link #setEncoderPadding}: the padding known at the end, in place of the format's, or -1. */
        int paddingSamples = -1;
        /** {@link #endedEarly()}: the padding is not trimmed, the length not capped. */
        boolean endedEarly;
        /** The mdcv and clli boxes found in SEI so far. */
        final byte[][] hdrFound = new byte[2][];
        final IndexFile index;
        long count;
        long[] chunkOffsets = new long[256];
        int[] chunkSamples = new int[256];
        int chunkCount;

        /** A view of the first {@code keep} samples (a checkpoint's index), sharing the index file. */
        TrackState view(long keep) {
            TrackState v = new TrackState(id, format, entry(), index, false, 0);
            v.gapless = gapless;
            v.gaplessPresentedUs = gaplessPresentedUs;
            v.paddingSamples = paddingSamples;
            long left = keep;
            int chunks = 0;
            v.chunkOffsets = Arrays.copyOf(chunkOffsets, Math.max(1, chunkCount));
            v.chunkSamples = Arrays.copyOf(chunkSamples, Math.max(1, chunkCount));
            while (chunks < chunkCount && left > 0) {
                int inChunk = (int) Math.min(chunkSamples[chunks], left);
                v.chunkSamples[chunks] = inChunk;
                left -= inChunk;
                chunks++;
            }
            v.chunkCount = chunks;
            v.count = keep;
            v.maxPtsUs = maxPtsUs;
            return v;
        }

        /** How many samples, in decode order, are presented at or before {@code endUs}. */
        long countUpTo(long endUs) throws IOException {
            if (maxPtsUs <= endUs) {
                return count;
            }
            IndexFile.Reader r = index.reader();
            long keep = 0;
            while (keep < count && r.next() && r.ptsUs <= endUs) {
                keep++;
            }
            return keep;
        }

        TrackState(int id, Format format, byte[] entry, IndexFile index, boolean sourceEntry,
                   int sourceNalLengthSize) {
            this.id = id;
            this.format = format;
            this.entry = entry;
            this.ac4 = MimeTypes.AUDIO_AC4.equals(format.sampleMimeType);
            this.text = MimeTypes.APPLICATION_TX3G.equals(format.sampleMimeType);
            if (sourceEntry) {
                // VVC from the extractor has start codes; the entry declares its field.
                this.annexB = sourceNalLengthSize > 0;
                this.nalLengthSize = sourceNalLengthSize;
            } else {
                this.annexB = format.sampleMimeType != null
                        && (format.sampleMimeType.equals(MimeTypes.VIDEO_H264)
                        || format.sampleMimeType.equals(MimeTypes.VIDEO_H265))
                        && FiredownBoxes.isAnnexB(format);
                this.nalLengthSize = 4;
            }
            this.index = index;
        }

        byte[] entry() {
            if (entry == null) {
                entry = ExtraSampleEntries.build(format, null);
            }
            return entry;
        }

        void startChunk(long offset) {
            if (chunkCount == chunkOffsets.length) {
                chunkOffsets = Arrays.copyOf(chunkOffsets, chunkCount * 2);
                chunkSamples = Arrays.copyOf(chunkSamples, chunkCount * 2);
            }
            chunkOffsets[chunkCount] = offset;
            chunkSamples[chunkCount] = 0;
            chunkCount++;
        }

        long maxPtsUs = Long.MIN_VALUE;

        void addSample(int size, long ptsUs, boolean key) throws IOException {
            index.append(size, ptsUs, key);
            chunkSamples[chunkCount - 1]++;
            count++;
            maxPtsUs = Math.max(maxPtsUs, ptsUs);
        }

        /** Keeps the first n samples (in decode order) and their chunks. */
        void truncate(long n) throws IOException {
            long left = n;
            int chunks = 0;
            while (chunks < chunkCount && left > 0) {
                int inChunk = (int) Math.min(chunkSamples[chunks], left);
                chunkSamples[chunks] = inChunk;
                left -= inChunk;
                chunks++;
            }
            chunkCount = chunks;
            count = n;
            index.truncate(n * RECORD_BYTES);
        }

        int stscEntries() {
            int n = 0;
            int prev = -1;
            for (int i = 0; i < chunkCount; i++) {
                if (chunkSamples[i] != prev) {
                    n++;
                    prev = chunkSamples[i];
                }
            }
            return n;
        }

        void finishIndex() throws IOException {
            index.flush();
            if (index.length() != count * RECORD_BYTES) {
                throw new IOException("sample index is " + index.length() + " bytes, not "
                        + count * RECORD_BYTES);
            }
        }

        void discard() {
            index.close();
        }
    }

    /**
     * A track's sample records in a scratch file that is unlinked as soon as
     * it is open: nothing is left behind by a process kill, and nothing (a
     * cache purge hours into a download) can remove it under the writer.
     * Read back through the same descriptor.
     */
    private static final class IndexFile {
        private final RandomAccessFile raf;
        private final byte[] buf = new byte[RECORD_BYTES * 4096];
        private int len;
        private long end;

        IndexFile(File dir) throws IOException {
            File f = File.createTempFile(".fdmp4", ".idx", dir);
            raf = new RandomAccessFile(f, "rw");
            if (!f.delete()) {
                f.deleteOnExit();
            }
        }

        void append(int size, long ptsUs, boolean key) throws IOException {
            if (len + RECORD_BYTES > buf.length) {
                flush();
            }
            putInt(buf, len, size);
            putInt(buf, len + 4, (int) (ptsUs >>> 32));
            putInt(buf, len + 8, (int) ptsUs);
            buf[len + 12] = (byte) (key ? 1 : 0);
            len += RECORD_BYTES;
        }

        void flush() throws IOException {
            if (len > 0) {
                raf.seek(end);
                raf.write(buf, 0, len);
                end += len;
                len = 0;
            }
        }

        long length() {
            return end + len;
        }

        void truncate(long bytes) throws IOException {
            flush();
            raf.setLength(bytes);
            end = bytes;
        }

        Reader reader() throws IOException {
            flush();
            return new Reader();
        }

        void close() {
            try {
                raf.close();
            } catch (IOException ignored) {
                // Unlinked already: the space goes with the descriptor.
            }
        }

        /** Sequential reads from the start; each reader keeps its own position. */
        final class Reader {
            private final byte[] rbuf = new byte[RECORD_BYTES * 4096];
            private int rlen;
            private int rpos;
            private long filePos;
            int size;
            long ptsUs;
            boolean key;

            boolean next() throws IOException {
                if (rpos + RECORD_BYTES > rlen) {
                    int keep = rlen - rpos;
                    System.arraycopy(rbuf, rpos, rbuf, 0, keep);
                    rlen = keep;
                    rpos = 0;
                    raf.seek(filePos);
                    int want = (int) Math.min(rbuf.length - rlen, end - filePos);
                    if (want > 0) {
                        raf.readFully(rbuf, rlen, want);
                        filePos += want;
                        rlen += want;
                    }
                    if (rlen < RECORD_BYTES) {
                        return false;
                    }
                }
                size = getInt(rbuf, rpos);
                ptsUs = ((long) getInt(rbuf, rpos + 4) << 32) | (getInt(rbuf, rpos + 8) & 0xFFFFFFFFL);
                key = rbuf[rpos + 12] != 0;
                rpos += RECORD_BYTES;
                return true;
            }
        }
    }

    /**
     * mdhd's packed ISO 639-2/T code, from a language tag as Media3 keeps it
     * ("en", normalized to two letters where one exists) or a three-letter
     * code; "und" for none or anything else.
     */
    static int packedLanguage(@Nullable String language) {
        String l = "und";
        if (language != null && !language.isEmpty()) {
            try {
                l = Locale.forLanguageTag(language).getISO3Language();
            } catch (MissingResourceException e) {
                l = "und";
            }
        }
        if (l.length() != 3 || !l.chars().allMatch(c -> c >= 'a' && c <= 'z')) {
            l = "und";
        }
        return ((l.charAt(0) - 0x60) << 10) | ((l.charAt(1) - 0x60) << 5) | (l.charAt(2) - 0x60);
    }

    // ---- helpers ----------------------------------------------------------

    private static byte[] ftyp() {
        byte[] b = new byte[32];
        putInt(b, 0, 32);
        putFourcc(b, 4, "ftyp");
        putFourcc(b, 8, "isom");
        putInt(b, 12, 0x200);
        putFourcc(b, 16, "isom");
        putFourcc(b, 20, "iso2");
        putFourcc(b, 24, "avc1");
        putFourcc(b, 28, "mp41");
        return b;
    }

    /** A big-endian length field of 1 to 4 bytes. */
    private static void putLength(byte[] b, int bytes, int v) {
        for (int i = 0; i < bytes; i++) {
            b[i] = (byte) (v >>> (8 * (bytes - 1 - i)));
        }
    }

    private static void putInt(byte[] b, int at, int v) {
        b[at] = (byte) (v >>> 24);
        b[at + 1] = (byte) (v >>> 16);
        b[at + 2] = (byte) (v >>> 8);
        b[at + 3] = (byte) v;
    }

    private static int getInt(byte[] b, int at) {
        return ((b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16)
                | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
    }

    private static void putFourcc(byte[] b, int at, String s) {
        for (int i = 0; i < 4; i++) {
            b[at + i] = (byte) s.charAt(i);
        }
    }
}
