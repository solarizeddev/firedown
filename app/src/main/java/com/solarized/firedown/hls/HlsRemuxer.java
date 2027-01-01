package com.solarized.firedown.hls;

import android.util.SparseArray;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.DrmInitData;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp3.Mp3Extractor;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.Ac3Extractor;
import androidx.media3.extractor.ts.AdtsExtractor;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.DtsReader;
import androidx.media3.extractor.ts.PesReader;
import androidx.media3.extractor.ts.PsExtractor;
import androidx.media3.extractor.ts.TsPayloadReader;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.muxer.Mp4Muxer;

import com.google.common.collect.ImmutableList;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Turns HLS segments into one MP4, with no FFmpeg: each segment is read by
 * Media3's own extractor (MPEG-TS, or fragmented MP4 after its EXT-X-MAP init
 * section), the way ExoPlayer reads it for playback, and every sample is handed
 * to {@link Mp4FileWriter}, whose memory does not grow with the file.
 *
 * <p><b>Timestamps.</b> One extractor per discontinuity sequence, as
 * {@code HlsMediaChunk} does, each with its own {@link TimestampAdjuster}
 * (which follows the MPEG-TS 33-bit wrap inside the sequence). The samples of
 * a sequence's first segment are held until it ends; then the sequence is
 * anchored: its earliest sample, on any track, goes exactly where the media
 * written so far ends (time zero for the first sequence), and every track
 * keeps its offset to the others. So the timestamp reset at an ad splice
 * continues the timeline with no jump, no gap and no overlap, whatever the
 * EXTINFs say. Holding the first segment also means nothing is written before
 * every track's codec is known to be writable, so an unsupported one still
 * leaves the whole stream to FFmpeg.
 *
 * <p><b>A pair of renditions</b> (video and audio each in a playlist of its
 * own, {@link #pair}) is read by two {@link Lane}s, one extractor each, onto
 * one file. The two share a sequence's {@link TimestampAdjuster}, so their
 * samples stay on one clock, and the sequence is anchored only when the first
 * segment of BOTH is in, on the earliest sample of either: decided by the
 * first lane alone, sound that starts before the picture would overlap the
 * sequence before.
 *
 * <p><b>Tracks.</b> At most one video and one audio track, matched across
 * sequences by type; captions, ID3 and other metadata tracks are dropped. A
 * codec the muxer cannot write (MP3, AC-3, E-AC-3, DTS in TS) throws
 * {@link HlsUnsupportedException} before any of its samples is written, so the
 * caller can hand the whole stream to FFmpeg.
 *
 * <p>The AAC "Main" mislabel some encoders write into ADTS headers is
 * relabelled LC in the track format, for the same reason the native muxer does
 * it: Android's AAC decoder cannot decode Main, and the streams are LC.
 *
 * <p>Single-threaded: one download thread feeds it.
 */
@OptIn(markerClass = UnstableApi.class)
public final class HlsRemuxer implements Closeable {

    /** A segment's container, from its first bytes. */
    static final int CONTAINER_TS = 1;
    static final int CONTAINER_FMP4 = 2;
    /** MPEG program stream (.mpg/.vob segments): FFmpeg's HLS reads any container. */
    static final int CONTAINER_PS = 10;
    /** An MPEG-1 system stream: recognized, and refused by name. */
    static final int CONTAINER_MPEG1_PS = 11;
    /** Packed audio (RFC 8216 3.4): ADTS AAC, MP3, AC-3 / E-AC-3 frames behind an ID3 tag. */
    static final int CONTAINER_PACKED_AAC = 2 + PackedAudio.AAC;
    static final int CONTAINER_PACKED_MP3 = 2 + PackedAudio.MP3;
    static final int CONTAINER_PACKED_AC3 = 2 + PackedAudio.AC3;
    /**
     * A segment whose every track starts this far before where the track
     * ends, or this far after, was spliced in without EXT-X-DISCONTINUITY.
     * A track continuing a segment starts within a frame of its end.
     */
    static final long JUMP_BACK_US = 500_000;
    static final long JUMP_FORWARD_US = 30_000_000;
    /**
     * Frames held while a sequence waits for its first keyframe: past this
     * the stream has none Media3 flags (recovery-point I-frames) and its
     * frames are written from the first one held.
     */
    static final int MAX_LEADING_FRAMES = 250;
    /**
     * Segments a stream's start waits for a video keyframe, or for the
     * parameter sets of a video stream its PMT names, before it is written
     * as it is (frames from the first, or sound only).
     */
    static final int MAX_START_WAIT_SEGMENTS = 8;
    /** How far a sound part may overlap what its lane wrote and still go at its playlist time. */
    static final long MAX_OVERHANG_US = 500_000;
    /** Seeks one segment may ask for before it is taken as a loop. */
    static final int MAX_SEEKS_PER_SEGMENT = 16;
    /** A streamed segment's held samples are written out past this many bytes. Mutable for the harness. */
    static long streamFlushBytes = 4 << 20;
    /** And, with {@link #setOpenEnded}, every this much media. Mutable for the harness. */
    static long streamFlushUs = 20_000_000;
    /** A step between two samples of a stream longer than this, either way, is a clock starting over. */
    private static final long STREAM_JUMP_US = 5_000_000;
    /** A track of a stream this far back (more than B-frames reorder) is on another clock; ahead: {@link #JUMP_FORWARD_US}. */
    private static final long STREAM_BACK_US = 1_000_000;
    /** How many flushes the other track is waited for after one jumped. */
    private static final int MAX_JUMP_WAITS = 2;

    /** The lanes of a pair, for {@link #feed(int, byte[], byte[], int, SampleAes)}. */
    static final int VIDEO_LANE = 0;
    static final int AUDIO_LANE = 1;
    /**
     * A pair's first samples of a sequence are expected on one clock. Further
     * apart than this they are not, and each lane is placed by its own.
     */
    static final long MAX_PAIR_OFFSET_US = 10_000_000;
    /**
     * What a pair's shared adjuster reads for the first sample it sees: not 0,
     * the other lane's first sample may lie before it.
     */
    private static final long PAIR_BASE_US = 60_000_000;

    private final Mp4FileWriter muxer;
    private final LogicalTrack video = new LogicalTrack(C.TRACK_TYPE_VIDEO);
    private final LogicalTrack audio = new LogicalTrack(C.TRACK_TYPE_AUDIO);
    /** One lane with both tracks, or a pair's two with one each. */
    private final Lane[] lanes;
    /** A pair's current sequence: its discontinuity number and shared clock. */
    private int pairDiscontinuity = Integer.MIN_VALUE;
    @Nullable private TimestampAdjuster pairAdjuster;

    private boolean closed;
    /** close() is finishing the last sequence: a start still waiting is written as it is. */
    private boolean closing;
    /** The start waited past a segment with no video keyframe (its sound is cut to the picture). */
    private boolean startWaited;
    private boolean anySequenceAnchored;
    /** A pair paired by time (see {@link #setPairByTime}). */
    private boolean pairByTime;
    /** The one segment to come may never end ({@link #setOpenEnded}). */
    private boolean openEnded;
    private int implicitSplices;
    private int pairJumps;

    /** Where the next segment starts in its resource ({@link #setSegmentPosition}). */
    private long segmentPosition;

    /**
     * Where the next segment fed starts in the resource it was read from: its
     * EXT-X-BYTERANGE offset, 0 for a whole file. Consumed by that segment.
     */
    void setSegmentPosition(long position) {
        segmentPosition = Math.max(0, position);
    }

    /** The next segment's DASH Period ({@link #setSegmentPeriod}). */
    private boolean segmentDash;
    private long segmentPtoUs;
    private long segmentPeriodDurationUs = -1;
    private long periodTrimmedSamples;

    /**
     * The next segment fed is DASH, of a Period that starts at {@code ptoUs}
     * on its media's clock and lasts {@code durationUs} (-1 unknown).
     * Consumed by that segment. Its samples are placed by their time in the
     * Period, so two Representations with different offsets line up, and its
     * sound outside the Period is dropped ({@link #periodWindow}).
     */
    void setSegmentPeriod(long ptoUs, long durationUs) {
        segmentDash = true;
        segmentPtoUs = Math.max(0, ptoUs);
        segmentPeriodDurationUs = durationUs;
    }

    /** Audio frames dropped for lying outside their DASH Period. */
    public long periodTrimmedSamples() {
        return periodTrimmedSamples;
    }

    HlsRemuxer(Mp4FileWriter muxer) {
        this(muxer, false);
    }

    private HlsRemuxer(Mp4FileWriter muxer, boolean pair) {
        this.muxer = muxer;
        lanes = pair ? new Lane[] {new Lane(video), new Lane(audio)}
                : new Lane[] {new Lane(video, audio)};
    }

    /** A remuxer for a video rendition and an audio rendition. */
    static HlsRemuxer pair(Mp4FileWriter muxer) {
        return new HlsRemuxer(muxer, true);
    }

    /**
     * Where a stretch of the video's stream landed in the file: from
     * {@code firstRawUs} (the stream's own unwrapped timestamp, µs) on, a
     * timestamp t is at {@code t + adjusterOffsetUs + sequenceOffsetUs}.
     * Recorded per sequence (its order among the playlist's discontinuity
     * sequences) and again at each re-anchor inside one, so a subtitle cue,
     * stamped on the stream's clock, is placed where its frames went.
     */
    private static final class Anchor {
        final int ordinal;
        final long firstRawUs;
        final long adjusterOffsetUs;
        final long sequenceOffsetUs;

        Anchor(int ordinal, long firstRawUs, long adjusterOffsetUs, long sequenceOffsetUs) {
            this.ordinal = ordinal;
            this.firstRawUs = firstRawUs;
            this.adjusterOffsetUs = adjusterOffsetUs;
            this.sequenceOffsetUs = sequenceOffsetUs;
        }
    }

    /** 2^33 ticks of 90 kHz, in µs: where an MPEG timestamp wraps. */
    private static final long PTS_PERIOD_US = (1L << 33) * 100 / 9;

    private final List<Anchor> anchors = new ArrayList<>();

    /** One playlist's way in: its extractor and where its sequence stands. */
    private static final class Lane {
        final LogicalTrack[] tracks;
        @Nullable Extractor extractor;
        int extractorDiscontinuity = Integer.MIN_VALUE;
        /** Discontinuity sequences seen, in order: the current one's index. */
        int ordinal = -1;
        /** The anchor last recorded for this lane: a new one when either changes. */
        @Nullable TimestampAdjuster anchoredAdjuster;
        long anchoredOffsetUs = Long.MIN_VALUE;
        int extractorContainer;
        /** A program stream's AC-3 substream kept (ProgramStreams), 0 before one is seen. */
        final int[] psSubstream = {0};
        @Nullable byte[] extractorInit;
        /** The current TS extractor's readers that need an end of stream (endOfStream). */
        final List<TsPayloadReader> endOfStreamReaders = new ArrayList<>();
        /** The fMP4 init section's tracks, for a codec written with the source's entry. */
        List<SourceSampleEntry.Track> initTracks = Collections.emptyList();
        /** The segment being fed comes with a key (set before its init is read). */
        boolean incomingKey;
        /** The init section's schm scheme type (cenc, cbcs, cens, cbc1), or null. */
        @Nullable String cencScheme;
        /** Video PIDs of the current TS sequence, for the closing packets (see {@link TsTail}). */
        Map<Integer, Integer> tsVideoPids = Collections.emptyMap();
        final List<SegmentTrack> segmentTracks = new ArrayList<>();
        /** Samples of the current sequence held until it is anchored. */
        final List<Held> held = new ArrayList<>();
        /** The bytes in {@link #held}, roughly (a streamed segment writes them out past a limit). */
        long heldBytes;
        /** The media it brought, a clock that starts over included; and how much of it is written. */
        long streamedUs;
        long streamFlushedUs;
        /** Flushes since one track's clock jumped and the other's has not ({@link #anchorStream}). */
        int jumpWaits;
        /** The segment is read as a stream ({@link #feedStream}): its samples are written as they pass. */
        boolean streaming;
        /**
         * The streamed TS fed last stopped before its end (a stop, an error,
         * or a cut mid-packet):
         * its last frames never finished arriving, so the end-of-stream flush
         * ({@link TsTail}, the PUSI to the DTS/MPEG-4 readers) is not run: it
         * would write them half empty.
         */
        boolean cutShort;
        boolean anchored;
        long sequenceOffsetUs;
        /** A pair: the last sequence this lane's first segment is in of, or that it has none of. */
        int readyDiscontinuity = Integer.MIN_VALUE;
        /** SAMPLE-AES: this segment's key and IV, and the last segment's (its last frame comes now). */
        @Nullable SampleAes sampleAes;
        @Nullable SampleAes previousSampleAes;
        /** The current TS sequence's PMT named SAMPLE-AES stream types. */
        boolean encryptedVideo;
        boolean encryptedAudio;
        boolean encryptedEac3;
        /** The current sequence's clock: it unwraps 33-bit timestamps (packed audio's ID3 ones too). */
        @Nullable TimestampAdjuster adjuster;
        /** Packed audio: what this segment's extractor times are shifted by, and where the last ended. */
        long packedOffsetUs;
        long packedEndUs;
        long packedLastUs = C.TIME_UNSET;

        Lane(LogicalTrack... tracks) {
            this.tracks = tracks;
            for (LogicalTrack t : tracks) {
                t.lane = this;
            }
        }

        boolean has(LogicalTrack t) {
            return t.lane == this;
        }

        /** Segments the stream's start has waited for a keyframe or parameter sets. */
        int startSegmentsWaited;
        /** A pair's segment being read: where its playlist puts it, or C.TIME_UNSET. */
        long playlistStartUs = C.TIME_UNSET;
        /**
         * The DASH Period of the segment being read: its start on the media's
         * clock (subtracted from every sample) and its length; and whether
         * the window is off for this sequence (its first segment's sound lay
         * wholly outside it: the manifest and the media disagree).
         */
        boolean dashPeriod;
        long periodPtoUs;
        long periodDurationUs = -1;
        boolean windowOff;
        /** The sequence is the file's first: its priming frame before the Period is kept. */
        boolean firstOfFile;
        /** The sequence's video is not cut: its first segment's pictures all lie past the Period's end. */
        boolean videoWindowOff;
        /**
         * The Period time of the first keyframe at or past the Period's end,
         * {@link C#TIME_UNSET} until one is met: the sequence's pictures from
         * there on are dropped. A time, not a flag, because the window runs
         * more than once over the same held samples.
         */
        long videoEndKeyUs = C.TIME_UNSET;

        /** The sequence adjuster's offset, {@link C#TIME_UNSET} before it has one. */
        long adjusterOffsetUs() {
            return adjuster != null ? adjuster.getTimestampOffsetUs() : C.TIME_UNSET;
        }

        long earliestHeld() {
            long earliest = Long.MAX_VALUE;
            for (Held h : held) {
                earliest = Math.min(earliest, h.timeUs);
            }
            return earliest;
        }
    }

    private boolean isPair() {
        return lanes.length == 2;
    }

    /** Samples written so far, on every track. */
    public long samplesWritten() {
        return video.samples + audio.samples;
    }

    /** Sequences whose audio or video was dropped for a format the track cannot carry. */
    public int droppedSequences() {
        return video.droppedSequences + audio.droppedSequences;
    }

    /** Where the video's and the sound's first samples are in the file, µs (C.TIME_UNSET for none). */
    public long videoStartUs() {
        return video.firstWrittenUs;
    }

    public long audioStartUs() {
        return audio.firstWrittenUs;
    }

    /** Video frames dropped because their sequence had not reached a keyframe. */
    public long leadingFramesDropped() {
        return video.leadingDropped;
    }

    /** Segments re-anchored for a timestamp jump with no EXT-X-DISCONTINUITY. */
    public int implicitSplices() {
        return implicitSplices;
    }

    /** A pair's segments that jumped with no EXT-X-DISCONTINUITY, written where they say. */
    public int pairJumps() {
        return pairJumps;
    }

    /**
     * The one file to come may never end: what is held is also written by its
     * length, not only by its bytes (a radio stream brings 4 MB in minutes).
     */
    void setOpenEnded() {
        openEnded = true;
    }

    /** How much media the segment being streamed has brought, written or held. */
    long streamedUs() {
        return lanes[0].streamedUs;
    }

    /** About what the index would take now. */
    long indexBytes() {
        // stsz, stts, ctts, stss: 24 bytes at most; the chunk offsets are few.
        return samplesWritten() * 24;
    }

    /** End of the media written so far, in microseconds (the later of the two tracks). */
    public long writtenEndUs() {
        // After close, a pair's tracks may have been cut to a common end.
        return Math.min(Math.max(video.endUs(), audio.endUs()), muxer.cutAtUs());
    }

    /**
     * Reads one segment and writes its samples.
     *
     * @param data the segment's bytes, decrypted
     * @param init the EXT-X-MAP section in effect, decrypted, or null
     * @param discontinuitySequence the segment's discontinuity sequence number
     * @param segmentStartUs the segment's start on the playlist's timeline
     */
    public void feed(byte[] data, @Nullable byte[] init, int discontinuitySequence,
                     long segmentStartUs) throws IOException, HlsUnsupportedException {
        feed(lanes[0], data, init, discontinuitySequence, null);
    }

    /** {@link #feed}, a SAMPLE-AES segment with its key and IV (null for a clear one). */
    public void feed(byte[] data, @Nullable byte[] init, int discontinuitySequence,
                     @Nullable SampleAes sampleAes) throws IOException, HlsUnsupportedException {
        feed(lanes[0], data, init, discontinuitySequence, sampleAes);
    }

    /**
     * Reads one segment of a pair. The caller keeps the lanes in step: a
     * sequence is begun only when both lanes are done with the one before,
     * and the first segments of both come before anything else of it.
     *
     * @param lane {@link #VIDEO_LANE} or {@link #AUDIO_LANE}
     */
    void feed(int lane, byte[] data, @Nullable byte[] init, int discontinuitySequence,
              @Nullable SampleAes sampleAes) throws IOException, HlsUnsupportedException {
        feed(lane, data, init, discontinuitySequence, sampleAes, C.TIME_UNSET);
    }

    /**
     * {@link #feed(int, byte[], byte[], int, SampleAes)} with the segment's
     * start on its playlist's timeline, which a pair by time places a new
     * sequence of a lane by (see {@link #setPairByTime}).
     */
    void feed(int lane, byte[] data, @Nullable byte[] init, int discontinuitySequence,
              @Nullable SampleAes sampleAes, long playlistStartUs) throws IOException, HlsUnsupportedException {
        lanes[lane].playlistStartUs = playlistStartUs;
        feed(lanes[lane], data, init, discontinuitySequence, sampleAes);
    }

    /**
     * A segment read as a stream, too large to hold: {@code head} its first
     * bytes (unwrapped, at least {@link SegmentBytes#MAX_PREFIX} unless the
     * segment is shorter), {@code rest} the bytes after them. Its samples are
     * written every {@link #streamFlushBytes} instead of at its end, so memory
     * stays flat whatever its size.
     *
     * @param playlistStartUs the segment's start on its playlist's timeline
     *     (a pair), or {@link C#TIME_UNSET}
     */
    void feedStream(int lane, byte[] head, DataReader rest, @Nullable byte[] init,
                    int discontinuitySequence, @Nullable SampleAes sampleAes, long playlistStartUs)
            throws IOException, HlsUnsupportedException {
        Lane l = lanes[lane];
        if (isPair()) {
            l.playlistStartUs = playlistStartUs;
        }
        feed(l, head, rest, init, discontinuitySequence, sampleAes);
    }

    /**
     * The container a segment's first bytes (already unwrapped) read as:
     * {@link #CONTAINER_TS}, {@link #CONTAINER_FMP4}, a packed audio kind, or 0.
     */
    static int containerOf(byte[] data) {
        return sniff(data);
    }

    /** A pair: this lane has no segment in the sequence, the other must not wait for it. */
    void absent(int lane, int discontinuitySequence) {
        lanes[lane].readyDiscontinuity = discontinuitySequence;
    }

    private void feed(Lane l, byte[] data, @Nullable byte[] init, int discontinuitySequence,
                      @Nullable SampleAes sampleAes) throws IOException, HlsUnsupportedException {
        feed(l, data, null, init, discontinuitySequence, sampleAes);
    }

    /** {@code rest}: the segment goes on past {@code data}, read as a stream ({@link #feedStream}). */
    private void feed(Lane l, byte[] data, @Nullable DataReader rest, @Nullable byte[] init,
                      int discontinuitySequence, @Nullable SampleAes sampleAes)
            throws IOException, HlsUnsupportedException {
        try {
            feedLane(l, data, rest, init, discontinuitySequence, sampleAes);
        } catch (UnsupportedRuntime u) {
            // A refusal from outside an extractor run (a held sample's entry).
            throw u.reason;
        }
    }

    private void feedLane(Lane l, byte[] data, @Nullable DataReader rest, @Nullable byte[] init,
                          int discontinuitySequence, @Nullable SampleAes sampleAes)
            throws IOException, HlsUnsupportedException {
        if (closed) {
            throw new IllegalStateException("closed");
        }
        data = SegmentBytes.unwrap(data);
        if (init != null) {
            init = SegmentBytes.unwrap(init);
        }
        // Known before a new extractor reads the init: a key beside a DRM
        // system's pssh opens the track.
        l.incomingKey = sampleAes != null;
        int container = sniff(init != null ? init : data);
        if (container == 0) {
            container = sniff(data);
        }
        if (container == 0) {
            throw new HlsUnsupportedException("segment is neither MPEG-TS, fragmented MP4, MPEG-PS nor packed audio");
        }
        if (container == CONTAINER_MPEG1_PS) {
            throw new HlsUnsupportedException("an MPEG-1 system stream segment");
        }
        if (container == CONTAINER_PS) {
            data = ProgramStreams.prepare(data, l.psSubstream);
        }
        boolean packed = isPacked(container);
        long packedTimestamp = PackedAudio.NO_TIMESTAMP;
        if (packed) {
            packedTimestamp = PackedAudio.timestamp(data);
            data = Arrays.copyOfRange(data, PackedAudio.afterId3(data), data.length);
            init = null;
        }
        boolean newExtractor = l.extractor == null
                || discontinuitySequence != l.extractorDiscontinuity
                || container != l.extractorContainer
                || !sameBytes(init, l.extractorInit);
        if (newExtractor) {
            startExtractor(l, container, init, discontinuitySequence);
        } else if (packed || container == CONTAINER_PS) {
            // A packed segment is its own stream: a fresh extractor, times from
            // 0. So is a program stream segment: Media3's PsExtractor flushes
            // its readers at each input's end (which keeps a segment's last
            // frame), so one fed across segments loses its place; a fresh one
            // per segment, on the sequence's clock, starts at its pack header.
            Extractor old = l.extractor;
            if (old != null) {
                old.release();
            }
            Extractor e = packed ? packedExtractor(container) : new PsExtractor(l.adjuster);
            e.init(new Output(l));
            l.extractor = e;
        }
        if (packed) {
            if (packedTimestamp != PackedAudio.NO_TIMESTAMP && l.adjuster != null) {
                l.packedOffsetUs = l.adjuster.adjustTsTimestamp(packedTimestamp);
            } else {
                // No timestamp: the segment follows the last one.
                l.packedOffsetUs = newExtractor ? 0 : l.packedEndUs;
            }
            l.packedLastUs = C.TIME_UNSET;
            l.encryptedAudio = sampleAes != null;
            l.encryptedEac3 = sampleAes != null && container == CONTAINER_PACKED_AC3
                    && data.length > 5 && ((data[5] & 0xF8) >> 3) > 10;
        }
        if (container == CONTAINER_TS && l.tsVideoPids.isEmpty() && l.has(video)) {
            l.tsVideoPids = TsTail.videoPids(data);
        }
        // In TS the previous segment's last frame is completed only when this
        // segment's first one starts: it is the first video sample this run
        // emits, and it belongs to the previous segment's clock.
        video.carryOver = l.has(video) && !newExtractor && container == CONTAINER_TS
                && video.samplesInSequence > 0;
        l.previousSampleAes = newExtractor ? null : l.sampleAes;
        l.sampleAes = sampleAes;
        // Only fMP4 addresses its samples by position.
        long base = container == CONTAINER_FMP4 ? segmentPosition : 0;
        segmentPosition = 0;
        // Read at every segment: a live Period's @duration can come later.
        l.dashPeriod = segmentDash;
        l.periodPtoUs = segmentDash ? segmentPtoUs : 0;
        l.periodDurationUs = segmentDash ? segmentPeriodDurationUs : -1;
        segmentDash = false;
        segmentPtoUs = 0;
        segmentPeriodDurationUs = -1;
        if (newExtractor && !l.anchored) {
            l.windowOff = false;
            l.videoWindowOff = false;
            l.videoEndKeyUs = C.TIME_UNSET;
            // Decided when the sequence starts: the window is applied again
            // at every segment, after the file's first sequence is placed.
            l.firstOfFile = !anySequenceAnchored;
        }
        // What a cut stream left (cutShort) is decided by the segment fed last.
        l.cutShort = false;
        if (rest == null) {
            run(l, data, base);
        } else {
            l.streaming = true;
            l.streamedUs = 0;
            l.streamFlushedUs = 0;
            l.jumpWaits = 0;
            for (LogicalTrack t : l.tracks) {
                t.streamClockUs = C.TIME_UNSET;
                t.streamLatestUs = C.TIME_UNSET;
                t.streamedUs = 0;
            }
            ConcatReader reader = new ConcatReader(data, rest, container == CONTAINER_TS);
            boolean completed = false;
            try {
                runStream(l, reader, base);
                completed = true;
            } finally {
                l.streaming = false;
                // A stop, an error, or the input ending inside a packet.
                l.cutShort = container == CONTAINER_TS && (!completed || reader.endedInsidePacket);
            }
        }
        video.carryOver = false;
        l.readyDiscontinuity = discontinuitySequence;
        if (rest != null && !isPair()) {
            anchorStream(l, true);
        } else {
            anchor(l);
        }
    }

    /**
     * Writes the MP4's index and closes the file. What was written so far is
     * a complete file, so a download the user stopped keeps it.
     */
    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        closing = true;
        boolean ok = false;
        try {
            for (Lane l : lanes) {
                finishSequence(l);
            }
            ok = true;
        } catch (HlsUnsupportedException e) {
            throw new IOException(e.getMessage(), e);
        } finally {
            if (ok) {
                muxer.close();
            } else {
                // The index is still written: what was downloaded plays.
                try {
                    muxer.close();
                } catch (IOException | RuntimeException ignored) {
                    // The error being thrown wins.
                }
            }
        }
    }

    /**
     * Pairs the lanes by time: the playlists do not splice alike (another
     * number of discontinuities, or lengths apart). The two start together on
     * one clock as usual; after that each lane places a new sequence right
     * after what it has written itself, on a clock of its own.
     */
    void setPairByTime() {
        pairByTime = true;
    }

    private boolean trimLeadSound;
    private long leadSoundTrimmed;

    /**
     * A live pair: the recording starts on its first picture. The two lanes'
     * start segments hold the same moment, so the sound's can start up to a
     * segment before the picture's (ORF: 3.8 s of sound with no picture);
     * that sound is dropped. A VOD pair keeps its source's offset.
     */
    void setTrimLeadSound() {
        trimLeadSound = true;
    }

    /** Audio frames dropped from before a live pair's first picture. */
    public long leadSoundTrimmed() {
        return leadSoundTrimmed;
    }

    /**
     * The input has ended: a start still waiting for a keyframe or parameter
     * sets is written as it is (see {@link #MAX_START_WAIT_SEGMENTS}).
     */
    void endOfInput() throws IOException, HlsUnsupportedException {
        if (anySequenceAnchored) {
            return;
        }
        closing = true;
        try {
            for (Lane l : lanes) {
                if (!l.anchored) {
                    finishSequence(l);
                }
            }
        } catch (UnsupportedRuntime u) {
            throw u.reason;
        }
    }

    /** A pair that did not run to the end of both playlists: its tracks end together. */
    void endTogether() {
        if (lanes.length > 1) {
            muxer.endTracksTogether();
        }
    }

    /** Whether the closed file has its index (see {@link Mp4FileWriter#indexWritten}). */
    boolean indexWritten() {
        return muxer.indexWritten();
    }

    /** Drops everything: the output is deleted by the caller, the scratch files here. */
    void abandon() {
        closed = true;
        for (Lane l : lanes) {
            Extractor e = l.extractor;
            if (e != null) {
                e.release();
                l.extractor = null;
            }
            l.held.clear();
        }
        muxer.abandon();
    }

    /** Completes the current sequence's last video frame and releases its extractor. */
    private void finishSequence(Lane l) throws IOException, HlsUnsupportedException {
        Extractor e = l.extractor;
        if (e == null) {
            return;
        }
        if (l.extractorContainer == CONTAINER_TS && !l.tsVideoPids.isEmpty() && !l.cutShort) {
            run(l, TsTail.packets(l.tsVideoPids));
        }
        if (l.extractorContainer == CONTAINER_TS && !l.cutShort) {
            endOfStream(l);
        }
        l.cutShort = false;
        anchor(l);
        e.release();
        l.extractor = null;
        l.tsVideoPids = Collections.emptyMap();
    }

    /**
     * The end of the stream for the TS readers TsTail does not close: Media3's
     * DTS and MPEG-4 part 2 readers emit their last frame only on the empty
     * payload-unit start the TS extractor sends at the end of input, which it
     * never sends in HLS mode (a segment is not the end of the stream). The
     * extractor is discarded after this, so the readers' state does not matter.
     */
    private void endOfStream(Lane l) throws IOException, HlsUnsupportedException {
        try {
            for (TsPayloadReader r : l.endOfStreamReaders) {
                r.consume(new ParsableByteArray(), TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR);
            }
        } catch (UnsupportedRuntime u) {
            throw u.reason;
        } catch (UncheckedIOException w) {
            throw w.getCause();
        } finally {
            l.endOfStreamReaders.clear();
        }
    }

    private void startExtractor(Lane l, int container, @Nullable byte[] init,
                                int discontinuitySequence) throws IOException, HlsUnsupportedException {
        finishSequence(l);
        l.endOfStreamReaders.clear();
        TimestampAdjuster adjuster;
        boolean newSequence = true;
        if (isPair()) {
            // One clock for both lanes. A new init section inside a sequence
            // stays on it, and keeps the place the sequence was given.
            newSequence = discontinuitySequence != l.extractorDiscontinuity;
            if (pairByTime && anySequenceAnchored) {
                // By time, a later sequence of one lane need not be the other's:
                // a clock of its own (a new init section keeps the lane's).
                adjuster = newSequence || l.adjuster == null
                        ? new TimestampAdjuster(PAIR_BASE_US) : l.adjuster;
            } else {
                if (pairAdjuster == null || discontinuitySequence != pairDiscontinuity) {
                    pairDiscontinuity = discontinuitySequence;
                    pairAdjuster = new TimestampAdjuster(PAIR_BASE_US);
                }
                adjuster = pairAdjuster;
            }
        } else {
            // The adjuster only unwraps the sequence's timestamps (its first
            // sample reads 0); anchor() places the sequence on the timeline.
            adjuster = new TimestampAdjuster(0);
        }
        if (discontinuitySequence != l.extractorDiscontinuity) {
            l.ordinal++;
        }
        l.adjuster = adjuster;
        l.packedEndUs = 0;
        l.packedLastUs = C.TIME_UNSET;
        l.psSubstream[0] = 0;
        if (newSequence) {
            l.anchored = false;
        }
        l.held.clear();
        l.heldBytes = 0;
        for (LogicalTrack t : l.tracks) {
            t.startSequence();
        }
        Extractor e;
        if (container == CONTAINER_TS) {
            e = new TsExtractor(
                    TsExtractor.MODE_HLS,
                    TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                    SubtitleParser.Factory.UNSUPPORTED,
                    adjuster,
                    new SampleAesStreamTypes(l, new DefaultTsPayloadReaderFactory(
                            DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM,
                            Collections.emptyList())),
                    TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
        } else if (isPacked(container)) {
            e = packedExtractor(container);
        } else if (container == CONTAINER_PS) {
            e = new PsExtractor(adjuster);
        } else {
            // Edit lists are applied here (Mp4EditLists): the extractor
            // handles only single-entry ones.
            e = new FragmentedMp4Extractor(
                    SubtitleParser.Factory.UNSUPPORTED,
                    FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS
                            | FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                    adjuster,
                    /* sideloadedTrack= */ null,
                    /* closedCaptionFormats= */ ImmutableList.of(),
                    /* additionalEmsgTrackOutput= */ null);
        }
        Mp4EditLists edits = container == CONTAINER_FMP4 && init != null ? Mp4EditLists.parse(init) : null;
        if (l.has(video)) {
            video.editOffsetUs = edits != null ? edits.videoOffsetUs : 0;
        }
        if (l.has(audio)) {
            audio.editOffsetUs = edits != null ? edits.audioOffsetUs : 0;
        }
        l.segmentTracks.clear();
        l.encryptedVideo = false;
        l.encryptedAudio = false;
        l.encryptedEac3 = false;
        e.init(new Output(l));
        l.extractor = e;
        l.extractorDiscontinuity = discontinuitySequence;
        l.extractorContainer = container;
        l.extractorInit = init;
        l.initTracks = container == CONTAINER_FMP4 && init != null
                ? SourceSampleEntry.tracks(init) : Collections.emptyList();
        l.cencScheme = null;
        if (container == CONTAINER_FMP4 && init != null) {
            for (String scheme : ClearKeys.inspect(init).schemes) {
                l.cencScheme = scheme;
            }
        }
        if (container == CONTAINER_FMP4 && init != null) {
            run(l, init);
        }
    }

    private void run(Lane l, byte[] data) throws IOException, HlsUnsupportedException {
        run(l, data, 0);
    }

    /**
     * @param base where {@code data} starts in its resource: an fMP4 fragment
     *     can address its samples from the file's start (a tfhd base data
     *     offset, FFmpeg's default), which a byte-range segment then needs.
     */
    private void run(Lane l, byte[] data, long base) throws IOException, HlsUnsupportedException {
        Extractor e = l.extractor;
        if (e == null) {
            throw new IllegalStateException("no extractor");
        }
        // A program stream given its length first scans it for its duration
        // (two seeks inside the segment, for a seek map nothing here uses):
        // with no length it just reads.
        long length = l.extractorContainer == CONTAINER_PS ? C.LENGTH_UNSET : base + data.length;
        ExtractorInput input = new DefaultExtractorInput(new BytesReader(data, 0), base, length);
        PositionHolder seek = new PositionHolder();
        int seeks = 0;
        try {
            while (true) {
                int result = e.read(input, seek);
                if (result == Extractor.RESULT_END_OF_INPUT) {
                    break;
                }
                if (result == Extractor.RESULT_SEEK) {
                    // The whole segment is in memory: a seek inside it (an
                    // fMP4 sidx or mfra scan) is a new input at that offset.
                    long to = seek.position - base;
                    if (to < 0 || to > data.length || ++seeks > MAX_SEEKS_PER_SEGMENT) {
                        throw new HlsUnsupportedException("extractor seek to " + to + " of " + data.length);
                    }
                    input = new DefaultExtractorInput(new BytesReader(data, (int) to), base + to, length);
                }
            }
        } catch (UnsupportedRuntime u) {
            throw u.reason;
        } catch (UncheckedIOException w) {
            throw w.getCause();
        } catch (EOFException eof) {
            // A segment cut short: what was read stands.
        }
    }

    /**
     * {@link #run} over a stream: the extractor's seeks may only go forward
     * (they skip), as a stream cannot go back.
     */
    private void runStream(Lane l, ConcatReader reader, long base) throws IOException, HlsUnsupportedException {
        Extractor e = l.extractor;
        if (e == null) {
            throw new IllegalStateException("no extractor");
        }
        ExtractorInput input = new DefaultExtractorInput(reader, base, C.LENGTH_UNSET);
        PositionHolder seek = new PositionHolder();
        int seeks = 0;
        try {
            while (true) {
                int result = e.read(input, seek);
                if (result == Extractor.RESULT_END_OF_INPUT) {
                    break;
                }
                if (result == Extractor.RESULT_SEEK) {
                    long to = seek.position - base;
                    if (to < reader.position() || ++seeks > MAX_SEEKS_PER_SEGMENT) {
                        throw new HlsUnsupportedException("a seek back to " + to + " in a streamed segment");
                    }
                    reader.skipTo(to);
                    input = new DefaultExtractorInput(reader, base + to, C.LENGTH_UNSET);
                }
            }
        } catch (UnsupportedRuntime u) {
            throw u.reason;
        } catch (UncheckedIOException w) {
            throw w.getCause();
        } catch (EOFException eof) {
            // A segment cut short: what was read stands.
        }
    }

    /** Whether {@code data} reads as a segment this remuxer takes (TS, fMP4 or packed audio). */
    static boolean recognizable(byte[] data) {
        return sniff(SegmentBytes.unwrap(data)) != 0;
    }

    static boolean isPacked(int container) {
        return container >= CONTAINER_PACKED_AAC && container <= CONTAINER_PACKED_AC3;
    }

    private static Extractor packedExtractor(int container) {
        switch (container) {
            case CONTAINER_PACKED_AAC:
                return new AdtsExtractor();
            case CONTAINER_PACKED_MP3:
                return new Mp3Extractor();
            default:
                return new Ac3Extractor();
        }
    }

    private static int sniff(byte[] b) {
        if (SegmentBytes.isProgramStream(b, 0)) {
            // MPEG-2 only: an MPEG-1 system stream's pack header starts '0010'
            // and its PES headers are another layout, which Media3 cannot read.
            return b.length > 4 && (b[4] & 0xC0) == 0x40 ? CONTAINER_PS : CONTAINER_MPEG1_PS;
        }
        if (b.length >= 189 && b[0] == 0x47 && b[188] == 0x47) {
            return CONTAINER_TS;
        }
        if (b.length >= 1 && b[0] == 0x47 && b.length < 189) {
            return CONTAINER_TS;
        }
        if (b.length >= 8) {
            String type = new String(b, 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("ftyp") || type.equals("styp") || type.equals("moov")
                    || type.equals("moof") || type.equals("sidx") || type.equals("emsg")
                    || type.equals("prft")) {
                return CONTAINER_FMP4;
            }
        }
        int kind = PackedAudio.kind(b);
        return kind == PackedAudio.NONE ? 0 : 2 + kind;
    }

    private static boolean sameBytes(@Nullable byte[] a, @Nullable byte[] b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        return Arrays.equals(a, b);
    }

    /** Relabels an AAC Main (object type 1) AudioSpecificConfig as LC (2). */
    static Format fixAacMain(Format format) {
        if (!MimeTypes.AUDIO_AAC.equals(format.sampleMimeType) || format.initializationData.isEmpty()) {
            return format;
        }
        byte[] asc = format.initializationData.get(0);
        if (asc.length < 2 || ((asc[0] & 0xFF) >> 3) != 1) {
            return format;
        }
        byte[] fixed = asc.clone();
        fixed[0] = (byte) ((2 << 3) | (fixed[0] & 0x07));
        List<byte[]> data = new ArrayList<>(format.initializationData);
        data.set(0, fixed);
        return format.buildUpon().setInitializationData(data).build();
    }

    /**
     * Writes the samples held for the segment just read. The first segment of
     * a sequence anchors it: its earliest sample, on any track, goes where
     * the media written so far ends (time zero for the first sequence). A
     * later segment keeps the sequence's offset, unless every track in it
     * starts far from where that track ends: then it was spliced in without
     * EXT-X-DISCONTINUITY, and it is anchored afresh. A single track
     * resuming late (video back after a pause while the audio ran on) is not
     * a splice and keeps its time.
     *
     * <p>A pair waits for both lanes, and never re-anchors by itself: its
     * segment boundaries do not align, so one lane's jump says nothing about
     * the other's place.
     */
    private void anchor(Lane l) throws HlsUnsupportedException {
        periodWindow(l);
        if (!l.anchored) {
            if (!anySequenceAnchored && l.has(video)) {
                // A stream that starts mid-GOP (no keyframe Media3 recognizes yet),
                // or whose PMT names video with no SPS to make a track of yet:
                // the next segments are read first, everything held.
                boolean noKey = video.muxerId >= 0 && !video.keyframeInSequence;
                boolean noSps = video.muxerId < 0 && !l.tsVideoPids.isEmpty();
                if ((noKey || noSps) && !closing && ++l.startSegmentsWaited <= MAX_START_WAIT_SEGMENTS) {
                    startWaited = true;
                    return;
                }
                if (noKey) {
                    // None came: the stream is written from its first frame, as FFmpeg does.
                    video.promoteLeading();
                }
                if (startWaited && !isPair() && video.sequenceKeyUs != C.TIME_UNSET) {
                    // The file starts at the picture: the sound held from before it goes.
                    long key = video.sequenceKeyUs;
                    l.held.removeIf(h -> h.track == audio && h.timeUs < key);
                }
            }
            if (isPair()) {
                anchorPair(l);
                return;
            }
            if (l.held.isEmpty()) {
                return;
            }
            long target = anySequenceAnchored ? writtenEndUs() : 0;
            l.sequenceOffsetUs = target - l.earliestHeld();
            l.anchored = true;
            anySequenceAnchored = true;
        } else if (!isPair() && !l.held.isEmpty() && segmentJumped(l)) {
            l.sequenceOffsetUs = writtenEndUs() - l.earliestHeld();
            implicitSplices++;
        } else if (isPair() && !l.held.isEmpty() && segmentJumped(l)) {
            pairJumps++;
            if (pairByTime) {
                placeByTime(l);
            }
        }
        writeHeld(l);
    }

    /**
     * {@link #anchor} for what a streamed segment brought so far, which can
     * hold a splice anywhere (two recordings joined into one file, an encoder
     * that started over): each track's clock jumps at a sample of its own, the
     * sound a little after the picture or before it. What came before the jump
     * is written on the old clock; what came after waits until every track has
     * jumped, then goes where the media ends. One track alone ahead while
     * another goes on (video back after a pause, a still picture now and then)
     * keeps its time.
     */
    private void anchorStream(Lane l, boolean ended) throws HlsUnsupportedException {
        // What is held has its place already: one track jumped, another went on.
        boolean placed = false;
        while (true) {
            List<Held> before = new ArrayList<>();
            List<Held> after = new ArrayList<>();
            boolean mayGoOn = false; // a track with no jump, which may be over or not
            boolean back = false;
            int firstJump = Integer.MAX_VALUE;
            int lastSteady = -1;
            for (LogicalTrack t : l.tracks) {
                long clock = t.streamClockUs;
                int last = -1;
                t.streamJumped = false;
                for (int i = 0; i < l.held.size(); i++) {
                    Held h = l.held.get(i);
                    if (h.track != t) {
                        continue;
                    }
                    last = i;
                    if (!t.streamJumped && clock != C.TIME_UNSET
                            && (h.timeUs < clock - STREAM_BACK_US || h.timeUs > clock + JUMP_FORWARD_US)) {
                        t.streamJumped = true;
                        back |= h.timeUs < clock;
                        firstJump = Math.min(firstJump, i);
                    }
                    if (t.streamJumped) {
                        after.add(h);
                    } else {
                        before.add(h);
                        clock = clock == C.TIME_UNSET ? h.timeUs : Math.max(clock, h.timeUs);
                    }
                }
                t.nextStreamClockUs = clock;
                if (!t.streamJumped && clock != C.TIME_UNSET) {
                    mayGoOn = true;
                    lastSteady = Math.max(lastSteady, last);
                }
            }
            // Another track brought samples on its old clock past the jump.
            boolean goesOn = placed || lastSteady > firstJump;
            l.held.clear();
            l.held.addAll(before);
            if (after.isEmpty() || !before.isEmpty()) {
                if (placed) {
                    writeHeld(l);
                } else {
                    anchor(l);
                }
                if (!l.held.isEmpty()) {
                    // Still waiting for the file's first keyframe.
                    l.held.addAll(after);
                    return;
                }
                for (LogicalTrack t : l.tracks) {
                    t.streamClockUs = t.nextStreamClockUs;
                }
            }
            if (after.isEmpty()) {
                l.jumpWaits = 0;
                return;
            }
            l.held.addAll(after);
            if (!placed && mayGoOn && !ended && ++l.jumpWaits <= MAX_JUMP_WAITS) {
                l.heldBytes = 0;
                return;
            }
            l.jumpWaits = 0;
            if (!l.anchored || back || !goesOn) {
                for (LogicalTrack t : l.tracks) {
                    t.streamClockUs = C.TIME_UNSET;
                }
                if (l.anchored) {
                    l.sequenceOffsetUs = writtenEndUs() - l.earliestHeld();
                    implicitSplices++;
                }
                placed = false;
            } else {
                for (LogicalTrack t : l.tracks) {
                    if (t.streamJumped) {
                        t.streamClockUs = C.TIME_UNSET;
                    }
                }
                placed = true;
            }
        }
    }

    /** Places a pair's sequence, once the first segment of both lanes is in. */
    private void anchorPair(Lane l) throws HlsUnsupportedException {
        Lane other = lanes[l == lanes[VIDEO_LANE] ? AUDIO_LANE : VIDEO_LANE];
        if (pairByTime && anySequenceAnchored) {
            // A later sequence of a pair by time, on its own clock.
            if (l.held.isEmpty()) {
                return;
            }
            placeByTime(l);
            l.anchored = true;
            writeHeld(l);
            return;
        }
        if (other.readyDiscontinuity != l.extractorDiscontinuity) {
            return;
        }
        boolean both = other.extractorDiscontinuity == l.extractorDiscontinuity;
        if (both && other.anchored) {
            // The other lane went on alone, this one had nothing until now.
            l.sequenceOffsetUs = other.sequenceOffsetUs;
            l.anchored = true;
            writeHeld(l);
            return;
        }
        periodWindow(other);
        if (trimLeadSound && both && !anySequenceAnchored) {
            Lane pictures = lanes[VIDEO_LANE];
            Lane sound = lanes[AUDIO_LANE];
            long first = pictures.earliestHeld();
            if (first != Long.MAX_VALUE) {
                long half = (audio.frameUs != Long.MAX_VALUE && audio.frameUs > 0
                        ? audio.frameUs : defaultAudioFrameUs()) / 2;
                int before = sound.held.size();
                sound.held.removeIf(h -> h.track == audio && h.timeUs + half < first);
                leadSoundTrimmed += before - sound.held.size();
            }
        }
        long mine = l.earliestHeld();
        long theirs = both ? other.earliestHeld() : Long.MAX_VALUE;
        if (mine == Long.MAX_VALUE && theirs == Long.MAX_VALUE) {
            return;
        }
        boolean oneClock = mine == Long.MAX_VALUE || theirs == Long.MAX_VALUE
                || Math.abs(mine - theirs) <= MAX_PAIR_OFFSET_US;
        if (!anySequenceAnchored) {
            if (video.muxerId < 0 || audio.muxerId < 0) {
                throw new HlsUnsupportedException(
                        video.muxerId < 0 ? "no video in the video playlist" : "no audio in the audio playlist");
            }
            // First samples far apart (!oneClock): each lane starts at zero, below.
        }
        long target = anySequenceAnchored ? writtenEndUs() : 0;
        long earliest = Math.min(mine, theirs);
        l.sequenceOffsetUs = target - (oneClock ? earliest : mine);
        l.anchored = true;
        anySequenceAnchored = true;
        if (both) {
            other.sequenceOffsetUs = target - (oneClock ? earliest : theirs);
            other.anchored = true;
            writeHeld(other);
        }
        writeHeld(l);
    }

    private void writeHeld(Lane l) {
        recordAnchor(l);
        periodWindow(l);
        // Track by track: each track's samples of the segment are one chunk.
        for (LogicalTrack t : l.tracks) {
            for (Held h : l.held) {
                if (h.track == t) {
                    t.writeNow(h.data, 0, h.data.length, h.timeUs + l.sequenceOffsetUs, h.flags);
                }
            }
        }
        l.held.clear();
        l.heldBytes = 0;
        try {
            // A live recording's index, checkpointed when one is due.
            muxer.segmentWritten();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A DASH sequence's sound outside its Period, dropped as a player's
     * append window drops it: a packager's segments can run past the
     * Period's end, and the next Period's first segment can start before
     * its start (nomor: 1.962 s audio segments against 250 s Periods). Kept,
     * the next Period was anchored on sound before its start, and the
     * picture waited. A frame goes by its middle at both ends, so at a join
     * of one stream each frame is kept by exactly one Period. The file's
     * first frame may lie wholly within a frame before the start (the AAC
     * priming the decoder needs); at a join the previous Period's last frame
     * does that. Video is cut by whole GOPs ({@link #videoWindow}). When a sequence's first segment's sound lies wholly outside,
     * the manifest and the media disagree, and the window is off for it.
     */
    private void periodWindow(Lane l) {
        if (!l.dashPeriod || l.held.isEmpty()) {
            return;
        }
        TimestampAdjuster a = l.adjuster;
        long offset = a != null ? a.getTimestampOffsetUs() : C.TIME_UNSET;
        if (offset == C.TIME_UNSET) {
            return;
        }
        videoWindow(l, offset);
        if (l.windowOff || !l.has(audio)) {
            return;
        }
        long frame = audio.frameUs != Long.MAX_VALUE && audio.frameUs > 0 ? audio.frameUs : defaultAudioFrameUs();
        long half = frame / 2;
        long duration = l.periodDurationUs;
        boolean firstOfFile = l.firstOfFile;
        int outside = 0;
        int sound = 0;
        long latest = Long.MIN_VALUE;
        long earliest = Long.MAX_VALUE;
        for (Held h : l.held) {
            if (h.track != audio) {
                continue;
            }
            sound++;
            long p = h.timeUs - offset;
            latest = Math.max(latest, p);
            earliest = Math.min(earliest, p);
            if (outsidePeriod(p, half, frame, duration, firstOfFile)) {
                outside++;
            }
        }
        if (outside == 0) {
            return;
        }
        // Sound wholly outside that still meets the window within a frame (a
        // fragment that ends where the Period starts, read by a Period sharing
        // its file) is dropped; only sound further away means the manifest
        // and the media disagree.
        boolean meetsWindow = latest + 2 * frame >= 0 && (duration <= 0 || earliest - frame < duration);
        if (!l.anchored && outside == sound && !meetsWindow) {
            l.windowOff = true;
            return;
        }
        l.held.removeIf(h -> h.track == audio
                && outsidePeriod(h.timeUs - offset, half, frame, duration, firstOfFile));
        periodTrimmedSamples += outside;
    }

    /**
     * A DASH sequence's pictures outside its Period, cut by whole GOPs: the
     * first segment starts at the last keyframe at or before the Period's
     * start, and the sequence ends before the first keyframe at or past its
     * end (only when another Period follows). A reference is never broken and
     * no picture freezes; the worst case, a cut inside a GOP, shows part of
     * one GOP twice. It matters where Periods share one file (a programme
     * split by ad breaks) and a fragment holds several GOPs: each Period
     * reads the fragment that crosses the cut, and its pictures were written
     * by both. An edge within {@link DashLoader#EDGE_US} counts as on it.
     * When the first segment's pictures all lie past the end, the manifest
     * and the media disagree, and nothing is cut. At an open-GOP cut the end
     * keyframe's leading pictures, shown before the end, are in neither
     * part: the first has no keyframe they decode from, the second drops
     * them with the GOP before its first keyframe (MSE loses them too).
     */
    private void videoWindow(Lane l, long offset) {
        if (!l.has(video) || l.videoWindowOff) {
            return;
        }
        long duration = l.periodDurationUs;
        long edge = DashLoader.EDGE_US;
        if (!l.anchored) {
            Held startKey = null;
            boolean anyPicture = false;
            boolean allPast = duration > 0;
            for (Held h : l.held) {
                if (h.track != video) {
                    continue;
                }
                anyPicture = true;
                long p = h.timeUs - offset;
                if (duration <= 0 || p < duration - edge) {
                    allPast = false;
                }
                if ((h.flags & C.BUFFER_FLAG_KEY_FRAME) != 0 && p <= edge) {
                    startKey = h;
                }
            }
            if (!anyPicture) {
                return;
            }
            if (allPast) {
                l.videoWindowOff = true;
                return;
            }
            if (startKey != null) {
                int before = l.held.size();
                boolean reached = false;
                boolean pastNextKey = false;
                for (Iterator<Held> it = l.held.iterator(); it.hasNext(); ) {
                    Held h = it.next();
                    if (h.track != video) {
                        continue;
                    }
                    if (h == startKey) {
                        reached = true;
                        continue;
                    }
                    if (!reached) {
                        it.remove();
                        l.heldBytes -= h.data.length;
                    } else if (!pastNextKey) {
                        if ((h.flags & C.BUFFER_FLAG_KEY_FRAME) != 0) {
                            pastNextKey = true;
                        } else if (h.timeUs < startKey.timeUs && !decodableLeading(video.format, h.data)) {
                            // An open GOP's leading picture: its reference was in the GOP just
                            // dropped. No harness fixture has one (the H.264 fixtures flag only
                            // IDR pictures as keyframes), so this is pinned by review only.
                            it.remove();
                            l.heldBytes -= h.data.length;
                        }
                    }
                }
                video.sequenceKeyUs = startKey.timeUs;
                periodTrimmedSamples += before - l.held.size();
            }
        }
        if (duration <= 0) {
            return;
        }
        int before = l.held.size();
        boolean past = false;
        for (Iterator<Held> it = l.held.iterator(); it.hasNext(); ) {
            Held h = it.next();
            if (h.track != video) {
                continue;
            }
            long p = h.timeUs - offset;
            if (l.videoEndKeyUs == C.TIME_UNSET && (h.flags & C.BUFFER_FLAG_KEY_FRAME) != 0
                    && p >= duration - edge) {
                l.videoEndKeyUs = p;
                past = true;
            }
            // Past the end keyframe in decode order (its leading pictures too),
            // or later than it in time (the next segments, and a repeat pass).
            if (past || (l.videoEndKeyUs != C.TIME_UNSET && p >= l.videoEndKeyUs)) {
                it.remove();
                l.heldBytes -= h.data.length;
            }
        }
        periodTrimmedSamples += before - l.held.size();
    }

    private static boolean outsidePeriod(long periodUs, long half, long frame, long durationUs, boolean firstOfFile) {
        if (durationUs > 0 && periodUs + half >= durationUs) {
            return true;
        }
        return periodUs + half < 0 && !(firstOfFile && periodUs >= -frame);
    }

    /** An audio frame's length before two frames have said it: AAC's 1024 samples. */
    private long defaultAudioFrameUs() {
        Format f = audio.format;
        int rate = f != null && f.sampleRate > 0 ? f.sampleRate : 48_000;
        return 1024L * 1_000_000 / rate;
    }

    /** Notes where this stretch of the video lane lands (see {@link Anchor}). */
    private void recordAnchor(Lane l) {
        Lane subtitleLane = lanes[isPair() ? VIDEO_LANE : 0];
        TimestampAdjuster a = l.adjuster;
        if (l != subtitleLane || a == null || l.held.isEmpty()
                || (a == l.anchoredAdjuster && l.sequenceOffsetUs == l.anchoredOffsetUs)) {
            return;
        }
        long offset = a.getTimestampOffsetUs();
        if (offset == C.TIME_UNSET) {
            return;
        }
        long first = l.earliestHeld();
        anchors.add(new Anchor(l.ordinal, first - offset, offset, l.sequenceOffsetUs));
        l.anchoredAdjuster = a;
        l.anchoredOffsetUs = l.sequenceOffsetUs;
    }

    /**
     * Where in the file a moment of the video's stream is: {@code pts90k} a
     * 90 kHz timestamp (modulo 2^33) in the {@code ordinal}-th discontinuity
     * sequence; {@link C#TIME_UNSET} when that sequence wrote nothing.
     */
    long fileTimeUs(int ordinal, long pts90k) {
        long raw = pts90k * 100 / 9;
        // The stretch that holds the moment: the latest start at or before it,
        // else (a cue before the first frame) the sequence's first stretch.
        Anchor best = null;
        long bestUs = 0;
        boolean bestHolds = false;
        for (Anchor a : anchors) {
            if (a.ordinal != ordinal) {
                continue;
            }
            long k = Math.round((double) (a.firstRawUs - raw) / PTS_PERIOD_US);
            long u = raw + k * PTS_PERIOD_US;
            boolean holds = u >= a.firstRawUs;
            if (best == null || (holds && (!bestHolds || a.firstRawUs > best.firstRawUs))) {
                best = a;
                bestUs = u;
                bestHolds = holds;
            }
        }
        if (best == null) {
            return C.TIME_UNSET;
        }
        return bestUs + best.adjusterOffsetUs + best.sequenceOffsetUs;
    }

    /** The muxer, for a subtitle track added once the media is in. */
    Mp4FileWriter muxer() {
        return muxer;
    }

    /**
     * A pair by time: the lane's segment goes where its playlist puts it (the
     * playlists' timeline is what the two renditions share when their tags
     * disagree), never before what the lane has written.
     */
    private void placeByTime(Lane l) {
        long end = 0;
        for (LogicalTrack t : l.tracks) {
            end = Math.max(end, t.endUs());
        }
        long want = l.playlistStartUs;
        if (want != C.TIME_UNSET && end - want <= MAX_OVERHANG_US
                && l.has(audio) && !l.has(video) && audio.frameUs != Long.MAX_VALUE) {
            // A sound part goes where its playlist says, in WHOLE frames after
            // what was written. A part carries more than its EXTINF (priming, a
            // rounded-up last frame), so the frames at its start that overlap
            // what was written go; the rest follows the last written frame
            // after a whole number of frames, the playlist's position rounded
            // to the nearest one. A partial step would shorten or lengthen the
            // last frame before the join, and a player that plays the decoded
            // sound back to back would fall behind by it at every join. Each
            // part is placed from its own playlist time, so the rounding (under
            // half a frame) never adds up.
            long frame = audio.frameUs;
            long ideal = want - l.earliestHeld();
            long cut = end - frame / 2;
            l.held.removeIf(h -> h.track == audio && h.timeUs + ideal < cut);
            long first = l.earliestHeld();
            if (first == Long.MAX_VALUE) {
                l.sequenceOffsetUs = ideal;
                return;
            }
            long steps = Math.max(0, Math.round((double) (first + ideal - end) / frame));
            l.sequenceOffsetUs = end + steps * frame - first;
            return;
        }
        long target = want != C.TIME_UNSET ? Math.max(end, want) : end;
        l.sequenceOffsetUs = target - l.earliestHeld();
    }

    private boolean segmentJumped(Lane l) {
        int jumped = 0;
        for (LogicalTrack t : l.tracks) {
            if (t.maxUs == C.TIME_UNSET) {
                continue;
            }
            long first = Long.MAX_VALUE;
            for (Held h : l.held) {
                if (h.track == t) {
                    first = Math.min(first, h.timeUs);
                }
            }
            if (first == Long.MAX_VALUE) {
                continue;
            }
            long delta = first + l.sequenceOffsetUs - t.endUs();
            if (delta >= -JUMP_BACK_US && delta <= JUMP_FORWARD_US) {
                return false;
            }
            jumped++;
        }
        return jumped > 0;
    }

    private static final class Held {
        final LogicalTrack track;
        final byte[] data;
        final long timeUs;
        final int flags;

        Held(LogicalTrack track, byte[] data, long timeUs, int flags) {
            this.track = track;
            this.data = data;
            this.timeUs = timeUs;
            this.flags = flags;
        }
    }

    /**
     * A format's H.264/H.265 parameter sets as Annex B, or null for another
     * codec. Media3 gives them as NAL units with start codes (the samples are
     * Annex B too; the muxer writes both length-prefixed).
     */
    @Nullable
    static byte[] parameterSets(Format f) {
        String mime = f.sampleMimeType;
        if (!MimeTypes.VIDEO_H264.equals(mime) && !MimeTypes.VIDEO_H265.equals(mime)
                || f.initializationData.isEmpty()) {
            return null;
        }
        int total = 0;
        for (byte[] b : f.initializationData) {
            total += b.length + (startsWithStartCode(b) ? 0 : 4);
        }
        byte[] out = new byte[total];
        int p = 0;
        for (byte[] b : f.initializationData) {
            if (!startsWithStartCode(b)) {
                out[p + 3] = 1;
                p += 4;
            }
            System.arraycopy(b, 0, out, p, b.length);
            p += b.length;
        }
        return out;
    }

    /**
     * Whether a frame shown before its sequence's first keyframe decodes from
     * that keyframe: an H.265 or VVC RADL picture (it references only the
     * random-access picture and what follows it). RASL pictures, and leading
     * frames of H.264 (which has no such marking), reference the GOP before
     * and are dropped. The sample is Annex B, as Media3 hands it over.
     */
    static boolean decodableLeading(@Nullable Format f, byte[] data) {
        if (f == null || f.sampleMimeType == null) {
            return false;
        }
        boolean hevc = MimeTypes.VIDEO_H265.equals(f.sampleMimeType)
                || (MimeTypes.VIDEO_DOLBY_VISION.equals(f.sampleMimeType) && f.codecs != null
                && f.codecs.startsWith("dvh"));
        boolean vvc = MimeTypes.VIDEO_H266.equals(f.sampleMimeType);
        if (!hevc && !vvc) {
            return false;
        }
        for (int i = 0; i + 4 < data.length; i++) {
            if (data[i] != 0 || data[i + 1] != 0 || data[i + 2] != 1) {
                continue;
            }
            int h = i + 3;
            if (hevc) {
                int nalType = (data[h] >> 1) & 0x3F;
                if (nalType < 32) {
                    // RADL_N 6, RADL_R 7 (ITU-T H.265 Table 7-1).
                    return nalType == 6 || nalType == 7;
                }
            } else {
                int nalType = (data[h + 1] >> 3) & 0x1F;
                if (nalType < 12) {
                    // RADL_NUT 2 (ITU-T H.266 Table 5).
                    return nalType == 2;
                }
            }
            i = h;
        }
        return false;
    }

    /**
     * An init section's pssh naming a DRM system: any system but ClearKey and
     * the W3C common id ({@link DashManifest#NOT_DRM_SYSTEMS}).
     */
    public static boolean isDrmSystem(@Nullable DrmInitData drm) {
        if (drm == null) {
            return false;
        }
        for (int i = 0; i < drm.schemeDataCount; i++) {
            UUID u = drm.get(i).uuid;
            if (u == null || C.UUID_NIL.equals(u)) {
                continue;
            }
            boolean drmSystem = true;
            for (String n : DashManifest.NOT_DRM_SYSTEMS) {
                if (UUID.fromString(n).equals(u)) {
                    drmSystem = false;
                }
            }
            if (drmSystem) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameInitData(Format a, Format b) {
        if (a.initializationData.size() != b.initializationData.size()) {
            return false;
        }
        for (int i = 0; i < a.initializationData.size(); i++) {
            if (!Arrays.equals(a.initializationData.get(i), b.initializationData.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean startsWithStartCode(byte[] b) {
        return (b.length >= 4 && b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 1)
                || (b.length >= 3 && b[0] == 0 && b[1] == 0 && b[2] == 1);
    }

    /** An unchecked carrier: TrackOutput.format cannot throw a checked exception. */
    private static final class UnsupportedRuntime extends RuntimeException {
        final HlsUnsupportedException reason;

        UnsupportedRuntime(HlsUnsupportedException reason) {
            super(reason);
            this.reason = reason;
        }
    }

    /** One output track of the MP4, fed by the extractors of every sequence. */
    private final class LogicalTrack {
        final int type;
        /** The lane that feeds this track. */
        Lane lane;
        int muxerId = -1;
        @Nullable Format format;
        /** The source's sample entry the track was added with, or null. */
        @Nullable byte[] sourceEntry;
        /** The latest time written out of a stream, on the stream's own clock. */
        long streamClockUs = C.TIME_UNSET;
        /** Whether what is held of this track holds a jump of its clock. */
        boolean streamJumped;
        /** The latest sample that arrived, and the media this track brought so far. */
        long streamLatestUs = C.TIME_UNSET;
        long streamedUs;
        long nextStreamClockUs = C.TIME_UNSET;
        long samples;
        /** Sequences whose samples were dropped for a format the track cannot carry. */
        int droppedSequences;
        /** A sequence has carried parameter sets other than the sample description's. */
        boolean parameterSetsChanged;
        long lastUs = C.TIME_UNSET;
        /** The current sequence's edit-list offset (fMP4 only). */
        long editOffsetUs;
        /** The file time of the first sample written (the log's start check). */
        long firstWrittenUs = C.TIME_UNSET;
        /** The shortest step between consecutive samples: one frame, B-frames or not. */
        long frameUs = Long.MAX_VALUE;
        /** Highest presentation time written (B-frames arrive out of order). */
        long maxUs = C.TIME_UNSET;
        /** The current sequence has delivered a keyframe on this track. */
        boolean keyframeInSequence;
        /** Leading frames dropped because their sequence had not reached a keyframe yet. */
        long leadingDropped;
        /** The next sample is the previous segment's last frame (TS): written on its clock. */
        boolean carryOver;
        /** Samples of the current sequence passed to the writer or held. */
        long samplesInSequence;
        /** Frames of the current sequence held until its first keyframe. */
        final List<Held> leading = new ArrayList<>();
        /**
         * Presentation time of the sequence's first keyframe: a frame shown
         * before it (an open GOP's leading B-frames) refers to the GOP before,
         * which this sequence does not have.
         */
        long sequenceKeyUs = C.TIME_UNSET;

        LogicalTrack(int type) {
            this.type = type;
        }

        void startSequence() {
            keyframeInSequence = false;
            sequenceKeyUs = C.TIME_UNSET;
            samplesInSequence = 0;
            carryOver = false;
            leadingDropped += leading.size();
            leading.clear();
        }

        /** The held leading frames are written from the first, marked as the sync point. */
        void promoteLeading() {
            if (leading.isEmpty()) {
                return;
            }
            keyframeInSequence = true;
            Held first = leading.get(0);
            sequenceKeyUs = first.timeUs;
            leading.set(0, new Held(this, first.data, first.timeUs,
                    first.flags | C.BUFFER_FLAG_KEY_FRAME));
            lane.held.addAll(leading);
            leading.clear();
        }

        long endUs() {
            if (maxUs == C.TIME_UNSET) {
                return 0;
            }
            return maxUs + (frameUs == Long.MAX_VALUE ? 1 : frameUs);
        }

        /**
         * The first format a track sees becomes its sample description. A later
         * sequence (an ad break) may carry another: the same codec with in-band
         * parameter changes (a new resolution in the SPS) is written as is, but
         * audio at another codec, sample rate or channel count would decode at
         * the wrong speed or as noise under the first description, and video in
         * another codec would not decode at all. Such a sequence's samples on
         * that track are dropped: the ad plays silent, or holds the last frame.
         *
         * @return whether the sequence's samples on this track are written
         */
        boolean setFormat(Format f, @Nullable byte[] sourceEntry) {
            String mime = f.sampleMimeType;
            List<String> allowed = type == C.TRACK_TYPE_VIDEO
                    ? Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES
                    : Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES;
            // The source's own entry (fMP4) for the codecs whose box no writer
            // here builds in full: it describes the stream better than a box
            // rebuilt from the Format would.
            byte[] copied = SourceSampleEntry.handles(mime) ? sourceEntry : null;
            boolean written = copied != null
                    || (mime != null && (allowed.contains(mime) || ExtraSampleEntries.handles(mime)));
            if (muxerId >= 0) {
                if (this.sourceEntry != null) {
                    return copied != null && Arrays.equals(this.sourceEntry, copied);
                }
                return compatible(format, f);
            }
            if (!written) {
                throw new UnsupportedRuntime(new HlsUnsupportedException(
                        "codec the MP4 writer does not take: " + mime));
            }
            Format chosen = type == C.TRACK_TYPE_AUDIO ? fixAacMain(f) : f;
            if (chosen.drmInitData != null) {
                // Written clear: no protection scheme in the sample entry.
                chosen = chosen.buildUpon().setDrmInitData(null).build();
            }
            try {
                // A box built here from the Format loses the source's HDR
                // static metadata; it is copied over (H.265, AV1 in fMP4).
                byte[] hdr = copied == null && type == C.TRACK_TYPE_VIDEO
                        ? SourceSampleEntry.hdrBoxes(sourceEntry) : null;
                muxerId = muxer.addTrack(chosen, copied, hdr);
            } catch (IllegalArgumentException e) {
                throw new UnsupportedRuntime(new HlsUnsupportedException(
                        "MP4 writer refused the " + mime + " track: " + e.getMessage()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            format = chosen;
            this.sourceEntry = copied;
            return true;
        }

        private boolean compatible(@Nullable Format first, Format next) {
            if (first == null || first.sampleMimeType == null
                    || !first.sampleMimeType.equals(next.sampleMimeType)) {
                return false;
            }
            if (type == C.TRACK_TYPE_AUDIO) {
                return first.sampleRate == next.sampleRate
                        && first.channelCount == next.channelCount;
            }
            return true;
        }

        /** A sample from the extractor, on the sequence's own clock. */
        void write(byte[] buf, int offset, int size, long timeUs, int flags) {
            if (muxerId < 0 || timeUs == C.TIME_UNSET) {
                return;
            }
            timeUs += editOffsetUs;
            // A DASH sample's time in its Period (its Representation's offset
            // subtracted): two Representations with different offsets line up.
            timeUs -= lane.periodPtoUs;
            if (carryOver) {
                carryOver = false;
                long laneOffset = lane.adjusterOffsetUs();
                if (type == C.TRACK_TYPE_VIDEO && lane.videoEndKeyUs != C.TIME_UNSET
                        && laneOffset != C.TIME_UNSET && timeUs - laneOffset >= lane.videoEndKeyUs) {
                    // The sequence's pictures ended at its Period's end (videoWindow).
                    periodTrimmedSamples++;
                    return;
                }
                if (lane.anchored && keyframeInSequence) {
                    samplesInSequence++;
                    writeNow(buf, offset, size, timeUs + lane.sequenceOffsetUs, flags);
                    return;
                }
            }
            samplesInSequence++;
            Held sample = new Held(this, Arrays.copyOfRange(buf, offset, offset + size),
                    timeUs, flags);
            if (type == C.TRACK_TYPE_VIDEO && !keyframeInSequence) {
                if ((flags & C.BUFFER_FLAG_KEY_FRAME) == 0) {
                    // Frames before a sequence's first keyframe refer to
                    // pictures this file does not have: held, and dropped
                    // when the keyframe comes.
                    leading.add(sample);
                    if (leading.size() > MAX_LEADING_FRAMES) {
                        // No keyframe Media3 flags (recovery-point I-frames):
                        // the frames decode from here, the first is the sync point.
                        promoteLeading();
                    }
                    return;
                }
                keyframeInSequence = true;
                sequenceKeyUs = timeUs;
                leadingDropped += leading.size();
                leading.clear();
            } else if (type == C.TRACK_TYPE_VIDEO && sequenceKeyUs != C.TIME_UNSET
                    && timeUs < sequenceKeyUs && samplesInSequence < 64
                    && sequenceKeyUs - timeUs < STREAM_JUMP_US
                    && !decodableLeading(format, sample.data)) {
                leadingDropped++;
                return;
            }
            // Every sample waits for its segment's end (anchor()), or in a
            // streamed segment for the next few MB.
            lane.held.add(sample);
            lane.heldBytes += sample.data.length;
            boolean longEnough = false;
            if (lane.streaming) {
                // Each track by its own steps: a fragmented MP4 brings a whole
                // fragment of picture, then the same stretch of sound.
                long step = streamLatestUs == C.TIME_UNSET ? 0 : timeUs - streamLatestUs;
                if (streamLatestUs == C.TIME_UNSET || Math.abs(step) > STREAM_JUMP_US) {
                    streamLatestUs = timeUs; // the start, or another clock
                } else if (step > 0) {
                    streamLatestUs = timeUs;
                    streamedUs += step;
                    lane.streamedUs = Math.max(lane.streamedUs, streamedUs);
                }
                longEnough = openEnded && lane.streamedUs - lane.streamFlushedUs >= streamFlushUs;
            }
            if (lane.streaming && (longEnough || lane.heldBytes >= streamFlushBytes)
                    && (!isPair() || lane.anchored)) {
                lane.streamFlushedUs = lane.streamedUs;
                try {
                    if (isPair()) {
                        anchor(lane);
                    } else {
                        anchorStream(lane, false);
                    }
                } catch (HlsUnsupportedException e) {
                    throw new UnsupportedRuntime(e);
                }
            }
        }

        /** A sample on the output timeline. */
        void writeNow(byte[] buf, int offset, int size, long timeUs, int flags) {
            if (firstWrittenUs == C.TIME_UNSET) {
                firstWrittenUs = timeUs;
            }
            if (lastUs != C.TIME_UNSET) {
                long delta = timeUs - lastUs;
                if (delta > 0 && delta < frameUs) {
                    frameUs = delta;
                }
            }
            if (type == C.TRACK_TYPE_AUDIO && lastUs != C.TIME_UNSET && timeUs <= lastUs) {
                // Audio has no reordering: a sample at or before the previous
                // one would make a negative duration. It goes right after it.
                timeUs = lastUs + (frameUs == Long.MAX_VALUE ? 1 : frameUs);
            }
            lastUs = timeUs;
            if (maxUs == C.TIME_UNSET || timeUs > maxUs) {
                maxUs = timeUs;
            }
            try {
                muxer.writeSample(muxerId, buf, offset, size, timeUs,
                        (flags & C.BUFFER_FLAG_KEY_FRAME) != 0);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (IllegalArgumentException e) {
                // An entry built from the first sample (AC-4's dac4, AC-3's dac3)
                // that the stream cannot give: refused before anything is written.
                if (samples == 0) {
                    throw new UnsupportedRuntime(new HlsUnsupportedException(
                            "MP4 writer refused the " + (format != null ? format.sampleMimeType : "?")
                                    + " track: " + e.getMessage()));
                }
                throw e;
            }
            samples++;
        }
    }

    /** The extractor's per-track output: buffers sample bytes until their metadata arrives. */
    /** avc3 / hev1: the samples looked through for parameter sets before the stream is refused. */
    static final int MAX_SAMPLES_WITHOUT_SETS = 300;

    private final class SegmentTrack implements TrackOutput {
        @Nullable final LogicalTrack target;
        byte[] data = new byte[64 * 1024];
        int length;
        /** This sequence's format does not fit the track's: its samples are dropped. */
        boolean dropped;
        private boolean dropCounted;
        /**
         * Parameter sets (SPS/PPS, VPS for H.265) put in front of each keyframe:
         * a later sequence whose codec configuration differs from the track's
         * (an fMP4 ad with its own init section) would otherwise be decoded with
         * the first sequence's, which only the in-band copy a TS stream carries
         * overrides.
         */
        @Nullable byte[] inbandPrefix;
        /**
         * An H.264/H.265 format with no parameter sets (avc3 / hev1 with an
         * empty config): held back until the samples bring them
         * ({@link InbandParameterSets}); the frames before are dropped (they
         * come before the first keyframe that carries them).
         */
        @Nullable private Format awaitingSets;
        @Nullable private InbandParameterSets.Collector sets;
        private int samplesWithoutSets;
        /** The init section's pssh boxes: which system an encrypted sample with no key is for. */
        @Nullable private DrmInitData drmInit;

        final Lane lane;
        final int trackType;
        /** MPEG-2 video: guessed times corrected (Mpeg2Times). */
        @Nullable private Mpeg2Times mpeg2;

        SegmentTrack(@Nullable LogicalTrack target, Lane lane, int trackType) {
            this.target = target;
            this.lane = lane;
            this.trackType = trackType;
        }

        @Override
        public void format(Format format) {
            drmInit = format.drmInitData;
            if (lane.sampleAes == null && !lane.incomingKey && isDrmSystem(drmInit)) {
                // Refused at the init section, before a clear lead is written.
                // With a key (identity, ClearKey) a DRM system's pssh beside
                // it is packaging: the key opens the track.
                throw new UnsupportedRuntime(HlsUnsupportedException.encrypted(true, "an init section naming a DRM system"));
            }
            if (MimeTypes.VIDEO_MPEG2.equals(format.sampleMimeType) && mpeg2 == null) {
                mpeg2 = new Mpeg2Times();
            }
            if (target != null && trackType == C.TRACK_TYPE_VIDEO && InbandParameterSets.needed(format)) {
                awaitingSets = format;
                sets = new InbandParameterSets.Collector(format);
                samplesWithoutSets = 0;
                return;
            }
            awaitingSets = null;
            sets = null;
            applyFormat(format);
        }

        private void applyFormat(Format format) {
            if (target != null) {
                Format before = target.format;
                dropped = !target.setFormat(format, sourceEntry());
                if (dropped && !dropCounted) {
                    dropCounted = true;
                    target.droppedSequences++;
                }
                inbandPrefix = null;
                if (!dropped && before != null) {
                    // Once one sequence has carried its own parameter sets, the
                    // decoder holds those: every later sequence carries its own
                    // too, the first sequence's included.
                    byte[] sets = parameterSets(format);
                    if (sets != null && (target.parameterSetsChanged || !sameInitData(before, format))) {
                        target.parameterSetsChanged = true;
                        inbandPrefix = sets;
                    }
                }
            }
        }

        /** The track's Common Encryption scheme: the format's, else the init's schm. */
        @Nullable
        private String cencScheme() {
            return drmInit != null && drmInit.schemeType != null ? drmInit.schemeType : lane.cencScheme;
        }

        /** The first init-section track of this type: the one {@code claim} feeds. */
        @Nullable
        private byte[] sourceEntry() {
            for (SourceSampleEntry.Track t : lane.initTracks) {
                if (t.type == trackType) {
                    return t.entry;
                }
            }
            return null;
        }

        @Override
        public int sampleData(DataReader input, int len, boolean allowEndOfInput,
                              int sampleDataPart) throws IOException {
            ensure(len);
            int read = input.read(data, length, len);
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) {
                    return C.RESULT_END_OF_INPUT;
                }
                throw new EOFException();
            }
            length += read;
            return read;
        }

        @Override
        public void sampleData(ParsableByteArray src, int len, int sampleDataPart) {
            ensure(len);
            src.readBytes(data, length, len);
            length += len;
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset,
                                   @Nullable CryptoData cryptoData) {
            if (isPacked(lane.extractorContainer)) {
                timeUs += lane.packedOffsetUs;
                long step = lane.packedLastUs != C.TIME_UNSET ? timeUs - lane.packedLastUs : 0;
                lane.packedLastUs = timeUs;
                lane.packedEndUs = Math.max(lane.packedEndUs, timeUs + Math.max(step, 0));
            }
            int start = length - offset - size;
            if (start < 0 || size < 0) {
                throw new IllegalStateException("sample outside its data");
            }
            if (cryptoData != null || (flags & C.BUFFER_FLAG_ENCRYPTED) != 0) {
                // Common Encryption in fMP4 (SAMPLE-AES, SAMPLE-AES-CTR) with the
                // playlist's own key or a ClearKey key; without one it is DRM.
                if (lane.sampleAes == null || cryptoData == null) {
                    throw new UnsupportedRuntime(isDrmSystem(drmInit)
                            ? HlsUnsupportedException.encrypted(true, "samples protected by a DRM system")
                            : HlsUnsupportedException.encrypted(false, "encrypted samples with no key"));
                }
                int sample;
                try {
                    sample = lane.sampleAes.decryptCommon(data, start, size,
                            cryptoData.cryptoMode == C.CRYPTO_MODE_AES_CTR,
                            cryptoData.encryptedBlocks, cryptoData.clearBlocks,
                            // cbcs starts the chain over at each subsample, cbc1 runs it on.
                            cryptoData.cryptoMode == C.CRYPTO_MODE_AES_CBC
                                    && !C.CENC_TYPE_cbc1.equals(cencScheme()), cryptoData.encryptionKey);
                } catch (SampleAes.NoKeyException e) {
                    throw new UnsupportedRuntime(HlsUnsupportedException.encrypted(false,
                            "encrypted samples of KID " + e.kid + " with no ClearKey key"));
                }
                // The sample is clear now, past its encryption prefix.
                size -= sample - start;
                start = sample;
                flags &= ~C.BUFFER_FLAG_ENCRYPTED;
            }
            if (mpeg2 != null && target != null && !dropped) {
                timeUs = mpeg2.correct(data, start, start + size, timeUs);
            }
            if (awaitingSets != null && sets != null) {
                sets.add(data, start, start + size);
                Format built = sets.format(awaitingSets);
                if (built == null) {
                    if (++samplesWithoutSets > MAX_SAMPLES_WITHOUT_SETS) {
                        throw new UnsupportedRuntime(new HlsUnsupportedException(
                                "H.264/H.265 with no parameter sets in its entry nor in its first "
                                        + MAX_SAMPLES_WITHOUT_SETS + " samples"));
                    }
                    System.arraycopy(data, start + size, data, 0, offset);
                    length = offset;
                    return;
                }
                awaitingSets = null;
                sets = null;
                applyFormat(built);
            }
            if (target != null && !dropped) {
                if (lane.sampleAes != null || lane.previousSampleAes != null) {
                    // The frame a TS run emits first is the last segment's.
                    SampleAes keys = trackType == C.TRACK_TYPE_VIDEO && target.carryOver
                            ? lane.previousSampleAes : lane.sampleAes;
                    if (keys != null && trackType == C.TRACK_TYPE_VIDEO && lane.encryptedVideo) {
                        byte[] clear = keys.decryptH264(data, start, size);
                        writeDecrypted(clear, timeUs, flags);
                        System.arraycopy(data, start + size, data, 0, offset);
                        length = offset;
                        return;
                    }
                    if (keys != null && trackType == C.TRACK_TYPE_AUDIO && lane.encryptedAudio) {
                        if (lane.encryptedEac3) {
                            keys.decryptEac3(data, start, size);
                        } else {
                            keys.decryptAudio(data, start, size);
                        }
                    }
                }
                if (inbandPrefix != null && (flags & C.BUFFER_FLAG_KEY_FRAME) != 0) {
                    byte[] withSets = new byte[inbandPrefix.length + size];
                    System.arraycopy(inbandPrefix, 0, withSets, 0, inbandPrefix.length);
                    System.arraycopy(data, start, withSets, inbandPrefix.length, size);
                    target.write(withSets, 0, withSets.length, timeUs, flags);
                } else {
                    target.write(data, start, size, timeUs, flags);
                }
            }
            // Keep the bytes after this sample (the next one's start).
            System.arraycopy(data, start + size, data, 0, offset);
            length = offset;
        }

        private void writeDecrypted(byte[] clear, long timeUs, int flags) {
            if (inbandPrefix != null && (flags & C.BUFFER_FLAG_KEY_FRAME) != 0) {
                byte[] withSets = new byte[inbandPrefix.length + clear.length];
                System.arraycopy(inbandPrefix, 0, withSets, 0, inbandPrefix.length);
                System.arraycopy(clear, 0, withSets, inbandPrefix.length, clear.length);
                target.write(withSets, 0, withSets.length, timeUs, flags);
            } else {
                target.write(clear, 0, clear.length, timeUs, flags);
            }
        }

        private void ensure(int more) {
            if (length + more > data.length) {
                int size = data.length;
                while (length + more > size) {
                    size *= 2;
                }
                data = Arrays.copyOf(data, size);
            }
        }
    }

    /**
     * Media3's TS payload readers for SAMPLE-AES streams: their PMT stream
     * types (0xDB, 0xCF, 0xC1, 0xC2) are the clear ones' readers, and the
     * lane notes which tracks need decrypting (the readers only parse what
     * SAMPLE-AES leaves clear).
     */
    /** PES packets with private data (ISO/IEC 13818-1 Table 2-34): the descriptors say what. */
    private static final int STREAM_TYPE_PRIVATE_PES = 0x06;
    /** The largest DTS-HD extension substream header, as Media3's factory gives DtsReader. */
    private static final int DTS_HEADER_MAX = 4096;

    private static final class SampleAesStreamTypes implements TsPayloadReader.Factory {
        private final Lane lane;
        private final DefaultTsPayloadReaderFactory delegate;

        SampleAesStreamTypes(Lane lane, DefaultTsPayloadReaderFactory delegate) {
            this.lane = lane;
            this.delegate = delegate;
        }

        @Override
        public SparseArray<TsPayloadReader> createInitialPayloadReaders() {
            return delegate.createInitialPayloadReaders();
        }

        @Nullable
        @Override
        public TsPayloadReader createPayloadReader(int streamType, TsPayloadReader.EsInfo esInfo) {
            if (SampleAes.isEncryptedStreamType(streamType)) {
                if (streamType == SampleAes.STREAM_TYPE_H264) {
                    lane.encryptedVideo = true;
                } else {
                    lane.encryptedAudio = true;
                    lane.encryptedEac3 = streamType == SampleAes.STREAM_TYPE_E_AC3;
                }
                streamType = SampleAes.clearStreamType(streamType);
            }
            // Opus: a registration descriptor Media3's PMT reader does not map
            // (it hands private PES over as the descriptors' type, -1 here).
            TsPayloadReader reader = null;
            if (streamType == STREAM_TYPE_PRIVATE_PES || streamType == -1) {
                OpusTsReader opus = OpusTsReader.forDescriptors(esInfo.descriptorBytes);
                if (opus != null) {
                    reader = new PesReader(opus);
                }
            }
            if (reader == null && streamType == TsExtractor.TS_STREAM_TYPE_HDMV_DTS) {
                // 0x82 is DTS on Blu-ray and SCTE-27 subtitles elsewhere, which
                // is why Media3 leaves it off. A track appears only once the
                // reader has found DTS in it (LazyTracks), so a subtitle stream
                // never takes the place of the real audio.
                reader = new PesReader(new LazyTracks(new DtsReader(esInfo.language,
                        esInfo.getRoleFlags(), DTS_HEADER_MAX, MimeTypes.VIDEO_MP2T)));
            }
            if (reader == null) {
                reader = delegate.createPayloadReader(streamType, esInfo);
            }
            if (reader != null && !TsTail.closesStreamType(streamType)) {
                lane.endOfStreamReaders.add(reader);
            }
            return reader;
        }
    }

    private final class Output implements ExtractorOutput {
        private final Lane lane;

        Output(Lane lane) {
            this.lane = lane;
        }

        @Override
        public TrackOutput track(int id, int type) {
            if (isPacked(lane.extractorContainer) || lane.extractorContainer == CONTAINER_PS) {
                // Each packed or program stream segment's extractor writes on
                // the sequence's track.
                for (SegmentTrack t : lane.segmentTracks) {
                    if (t.trackType == type) {
                        return t;
                    }
                }
            }
            LogicalTrack target = null;
            if (type == C.TRACK_TYPE_VIDEO) {
                target = claim(video);
            } else if (type == C.TRACK_TYPE_AUDIO) {
                target = claim(audio);
            }
            SegmentTrack t = new SegmentTrack(target, lane, type);
            lane.segmentTracks.add(t);
            return t;
        }

        /**
         * The first extractor track of a type feeds the logical track; a second
         * is dropped, and so is one the lane does not carry (sound muxed into
         * a pair's video rendition).
         */
        @Nullable
        private LogicalTrack claim(LogicalTrack track) {
            if (!lane.has(track)) {
                return null;
            }
            for (SegmentTrack t : lane.segmentTracks) {
                if (t.target == track) {
                    return null;
                }
            }
            return track;
        }

        @Override
        public void endTracks() {
        }

        @Override
        public void seekMap(SeekMap seekMap) {
        }
    }

    /**
     * A segment's head bytes, then the stream that follows them, as one
     * {@link DataReader} that knows its position (read and skipped).
     */
    private static final class ConcatReader implements DataReader {
        private static final int TS_PACKET = 188;
        private final byte[] head;
        private final DataReader rest;
        private final boolean ts;
        private int headPos;
        private long position;
        private final byte[] skipBuffer = new byte[64 * 1024];
        /**
         * MPEG-TS that ended inside a packet (a cut): known, so no
         * end-of-stream flush runs after it ({@code Lane.cutShort}), which
         * could complete the partial packet's frame with stuffing or close a
         * video frame that never finished arriving. The bytes are all
         * delivered: a packet that spans two segments is completed by the next.
         */
        boolean endedInsidePacket;

        ConcatReader(byte[] head, DataReader rest, boolean ts) {
            this.head = head;
            this.rest = rest;
            this.ts = ts;
        }

        long position() {
            return position;
        }

        void skipTo(long to) throws IOException {
            while (position < to) {
                int n = read(skipBuffer, 0, (int) Math.min(skipBuffer.length, to - position));
                if (n == C.RESULT_END_OF_INPUT) {
                    throw new EOFException("streamed segment ends before " + to);
                }
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            int n;
            if (headPos < head.length) {
                n = Math.min(length, head.length - headPos);
                System.arraycopy(head, headPos, buffer, offset, n);
                headPos += n;
            } else {
                n = rest.read(buffer, offset, length);
                if (n == C.RESULT_END_OF_INPUT) {
                    // The head starts on a packet (unwrapped to the TS sync).
                    endedInsidePacket = ts && position % TS_PACKET != 0;
                    return n;
                }
            }
            position += n;
            return n;
        }
    }

    /** A {@link DataReader} over a byte array, from an offset. */
    private static final class BytesReader implements DataReader {
        private final byte[] bytes;
        private int pos;

        BytesReader(byte[] bytes, int from) {
            this.bytes = bytes;
            this.pos = from;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (length == 0) {
                return 0;
            }
            if (pos >= bytes.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int n = Math.min(length, bytes.length - pos);
            System.arraycopy(bytes, pos, buffer, offset, n);
            pos += n;
            return n;
        }
    }
}
