package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.FiredownBoxes;
import androidx.media3.muxer.Mp4Muxer;

import com.solarized.firedown.sync.StallGuard;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.List;
import java.util.Map;

import okhttp3.OkHttpClient;

/**
 * Merges a video track file and an audio track file (DASH SegmentBase, a
 * page's separate {@code video.mp4} and {@code audio.m4a}) into one MP4 with
 * no FFmpeg, streaming both: {@link TrackFileSource} reads each over its own
 * HTTP connection, the source that is behind in time is read next, about
 * {@link #INTERLEAVE_US} at a time, and {@link Mp4FileWriter} writes the file
 * with memory that does not grow with it.
 *
 * <p>Timestamps are the files' own, both moved by one common origin (the
 * earlier of the two first samples), so a pair cut from a live stream (a
 * large base time) does not start with hours of empty edit and keeps its
 * relative offset.
 *
 * <p>What it does not take ({@link HlsUnsupportedException}, before the first
 * sample is written, so the caller can use FFmpeg): an HLS playlist or any
 * container other than MP4/fMP4/WebM, a missing track, a codec the writer
 * does not write, encrypted samples.
 */
@OptIn(markerClass = UnstableApi.class)
public final class TrackMerger {

    /** How far one track is written ahead of the other before switching. */
    static final long INTERLEAVE_US = 500_000;
    /** Video frames looked through for the first keyframe before giving the file to FFmpeg. */
    static final int MAX_LEADING_FRAMES = 300;

    public interface Listener {
        void onProgress(long bytes, long totalBytes);

        default void onFinishing() {
        }
    }

    public static final class Result {
        public final boolean stopped;
        public final long samples;
        public final long durationUs;

        Result(boolean stopped, long samples, long durationUs) {
            this.stopped = stopped;
            this.samples = samples;
            this.durationUs = durationUs;
        }
    }

    private final OkHttpClient client;
    private final Map<String, String> headers;
    @Nullable private File scratchDir;
    @Nullable private Map<String, String> tags;
    @Nullable private volatile TrackFileSource video;
    @Nullable private volatile TrackFileSource audio;
    private volatile boolean stopped;
    private boolean indexWritten;

    public TrackMerger(OkHttpClient client, Map<String, String> headers) {
        // A body that drips is given up, as in HlsDownloader (null: local files only).
        this.client = client == null ? null : client.newBuilder()
                .addInterceptor(StallGuard.interceptor(() -> HlsDownloader.stallMs)).build();
        this.headers = headers;
    }

    public void setScratchDir(@Nullable File dir) {
        scratchDir = dir;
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

    public boolean indexWritten() {
        return indexWritten;
    }

    public boolean isStopped() {
        return stopped;
    }

    /** Stops the merge: the requests are cancelled, what was written is kept. */
    public void stop() {
        stopped = true;
        TrackFileSource v = video;
        if (v != null) {
            v.stop();
        }
        TrackFileSource a = audio;
        if (a != null) {
            a.stop();
        }
    }

    /**
     * Merges {@code videoUrl} and {@code audioUrl} into {@code output}. On
     * {@link HlsUnsupportedException} nothing is left on disk.
     */
    public Result merge(String videoUrl, String audioUrl, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        return merge(new TrackFileSource(client, headers, videoUrl, C.TRACK_TYPE_VIDEO),
                new TrackFileSource(client, headers, audioUrl, C.TRACK_TYPE_AUDIO), output, listener, false);
    }

    /**
     * Rewrites the video and the audio of one local file into a classic MP4
     * at {@code output}: the SABR download's repair, for an inline fragmented
     * MP4 the muxer gave up on after its header (a torn last fragment) or
     * that a reader refused. The file is read twice, once per track.
     *
     * <p>A file that ends inside a fragment ends there: the IOException is
     * thrown with what came before it written and indexed
     * ({@link #indexWritten()}), so the caller keeps that. A track with no
     * samples (the download ended before its first fragment) is left out and
     * the other written alone. Read through a RandomAccessFile: a thread
     * interrupt (a Finish, the system timeout) would close a FileChannel under
     * the read.
     */
    public Result remuxFile(File input, File output, @Nullable Listener listener)
            throws IOException, HlsUnsupportedException {
        try (RandomAccessFile in = new RandomAccessFile(input, "r")) {
            // One file, read by position, for both tracks.
            return merge(new TrackFileSource(new LocalBytes(in), C.TRACK_TYPE_VIDEO, true),
                    new TrackFileSource(new LocalBytes(in), C.TRACK_TYPE_AUDIO, true), output, listener, true);
        }
    }

    private Result merge(TrackFileSource v, TrackFileSource a, File output, @Nullable Listener listener,
                         boolean oneTrackOk) throws IOException, HlsUnsupportedException {
        indexWritten = false;
        video = v;
        audio = a;
        Mp4FileWriter writer = null;
        boolean ok = false;
        try {
            if (stopped) {
                throw new HlsUnsupportedException("stopped before start");
            }
            v.open();
            a.open();
            v.advance();
            a.advance();
            // The video starts at a keyframe: the frames before one refer to
            // pictures the file lacks, and VP9/AV1 configuration is read from it.
            for (int dropped = 0; v.peek() != null
                    && (v.peek().flags & C.BUFFER_FLAG_KEY_FRAME) == 0; dropped++) {
                if (dropped > MAX_LEADING_FRAMES) {
                    // Keyframes not flagged (recovery-point I-frames): written as they come.
                    break;
                }
                v.poll();
                if (v.peek() == null) {
                    v.advance();
                }
            }
            Format vf = v.format();
            Format af = a.format();
            boolean hasVideo = vf != null && v.peek() != null;
            boolean hasAudio = af != null && a.peek() != null;
            if (!hasVideo && !(oneTrackOk && hasAudio)) {
                throw new HlsUnsupportedException("no video track in the video file");
            }
            if (!hasAudio && !(oneTrackOk && hasVideo)) {
                throw new HlsUnsupportedException("no audio track in the audio file");
            }
            // A codec no writer here builds (Dolby Vision, 24-bit PCM, DTS,
            // AC-4...) is written with the source's own entry, as for HLS.
            byte[] vEntry = hasVideo && SourceSampleEntry.handles(vf.sampleMimeType) ? v.sourceEntryReadingEnd() : null;
            byte[] aEntry = hasAudio && SourceSampleEntry.handles(af.sampleMimeType) ? a.sourceEntryReadingEnd() : null;
            if (hasVideo && vEntry == null) {
                check(vf, Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES);
            }
            if (hasAudio && aEntry == null) {
                check(af, Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES);
            }
            // HDR static metadata the built entry would drop: the MP4 source's
            // boxes, else a Matroska source's MasteringMetadata.
            byte[] hdr = null;
            if (hasVideo && vEntry == null) {
                byte[] built = mayCarryHdr(vf) ? v.sourceEntryReadingEnd() : v.sourceEntry();
                hdr = built != null ? SourceSampleEntry.hdrBoxes(built)
                        : SourceSampleEntry.hdrBoxes(vf.colorInfo);
            }
            File scratch = scratchDir != null ? scratchDir : output.getAbsoluteFile().getParentFile();
            // The stated length sizes the index's reserve: the moov goes first.
            long stated = Math.max(hasVideo ? v.durationUs() : C.TIME_UNSET, hasAudio ? a.durationUs() : C.TIME_UNSET);
            writer = new Mp4FileWriter(output, scratch, stated > 0 ? stated : 0);
            writer.setTags(tags, cover);
            int vTrack = -1;
            int aTrack = -1;
            try {
                if (hasVideo) {
                    vTrack = vEntry != null ? writer.addTrack(vf, vEntry)
                            : writer.addTrack(FiredownBoxes.withCsdFromSample(vf, v.peek().data), null, hdr);
                }
                if (hasAudio) {
                    aTrack = aEntry != null ? writer.addTrack(af, aEntry)
                            : writer.addTrack(HlsRemuxer.fixAacMain(af));
                }
                if (hasAudio && (af.encoderDelay > 0 || af.encoderPadding > 0)) {
                    // The source's edit skipped the encoder's priming (AAC's
                    // 1024 samples): written back, or the sound plays that
                    // much late (FFmpeg's copy keeps the edit too).
                    long presented = a.durationUs();
                    writer.keepGapless(aTrack, presented != C.TIME_UNSET ? presented : 0);
                }
            } catch (IllegalArgumentException e) {
                throw new HlsUnsupportedException("MP4 writer refused a track: " + e.getMessage());
            }
            long origin = !hasAudio ? v.peek().timeUs : !hasVideo ? a.peek().timeUs
                    : Math.min(v.peek().timeUs, a.peek().timeUs);
            Lane vl = new Lane(v, writer, vTrack, true, origin, hasVideo);
            Lane al = new Lane(a, writer, aTrack, false, origin, hasAudio);
            if (hasAudio && af.sampleRate > 0) {
                al.defaultStepUs = (MimeTypes.AUDIO_OPUS.equals(af.sampleMimeType) ? 960 : 1024)
                        * 1_000_000L / af.sampleRate;
            }
            long total = Math.max(0, v.length()) + Math.max(0, a.length());
            boolean committed = false;
            while (!stopped && !(vl.done() && al.done())) {
                if (!committed && writer.samplesWritten() > 0) {
                    committed = true;
                    v.waitOutages();
                    a.waitOutages();
                }
                Lane behind;
                Lane other;
                if (vl.done()) {
                    behind = al;
                    other = vl;
                } else if (al.done()) {
                    behind = vl;
                    other = al;
                } else if (vl.headUs() <= al.headUs()) {
                    behind = vl;
                    other = al;
                } else {
                    behind = al;
                    other = vl;
                }
                long until = other.done() ? Long.MAX_VALUE : other.headUs() + INTERLEAVE_US;
                behind.writeUntil(until);
                if (listener != null) {
                    listener.onProgress(v.bytesRead() + a.bytesRead(), total);
                }
            }
            if (stopped) {
                // The interrupt that came with the stop is ours.
                Thread.interrupted();
                writer.endedEarly();
                writer.endTracksTogether();
            }
            if (writer.samplesWritten() == 0) {
                if (stopped) {
                    writer.abandon();
                    deleteQuietly(output);
                    return new Result(true, 0, 0);
                }
                throw new HlsUnsupportedException("nothing written");
            }
            if (listener != null && !stopped) {
                listener.onFinishing();
            }
            long samples = writer.samplesWritten();
            long end = Math.max(vl.lastUs, al.lastUs);
            writer.close();
            ok = true;
            return new Result(stopped, samples, end);
        } catch (HlsUnsupportedException e) {
            // Encrypted samples: the rest can never be read, so no partial file.
            if (writer != null && writer.samplesWritten() > 0 && !e.encrypted) {
                throw new IOException("unsupported after start: " + e.getMessage(), e);
            }
            if (writer != null) {
                writer.abandon();
            }
            ok = true;
            deleteQuietly(output);
            throw e;
        } catch (Exception | OutOfMemoryError e) {
            // Exception, not IOException: OkHttp (Kotlin) can throw an
            // undeclared InterruptedException out of a request.
            long samples = writer != null ? writer.samplesWritten() : 0;
            if (stopped) {
                // A stop that surfaced as an error (the cancelled request).
                Thread.interrupted();
                ok = true;
                if (samples == 0) {
                    if (writer != null) {
                        writer.abandon();
                    }
                    deleteQuietly(output);
                    return new Result(true, 0, 0);
                }
                writer.endedEarly();
                writer.endTracksTogether();
                writer.close();
                return new Result(true, samples, 0);
            }
            if (samples == 0) {
                // Nothing written: no partial file to keep.
                if (writer != null) {
                    writer.abandon();
                }
                ok = true;
                deleteQuietly(output);
            }
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("merge: " + e, e);
        } finally {
            if (!ok && writer != null) {
                try {
                    // The index is still written: what was merged plays,
                    // its tracks ending together and the sound not trimmed.
                    writer.endedEarly();
                    writer.endTracksTogether();
                    writer.close();
                } catch (IOException | RuntimeException ignored) {
                    // The error being thrown wins.
                }
            }
            indexWritten = writer != null && writer.indexWritten();
            v.close();
            a.close();
            video = null;
            audio = null;
        }
    }

    /** A PQ or HLG video, whose mdcv / clli a built entry would drop. */
    private static boolean mayCarryHdr(Format f) {
        return f.colorInfo != null && (f.colorInfo.colorTransfer == C.COLOR_TRANSFER_ST2084
                || f.colorInfo.colorTransfer == C.COLOR_TRANSFER_HLG);
    }

    private static void check(Format f, List<String> allowed) throws HlsUnsupportedException {
        if (f.sampleMimeType == null
                || (!allowed.contains(f.sampleMimeType) && !ExtraSampleEntries.handles(f.sampleMimeType))) {
            throw new HlsUnsupportedException("codec the MP4 writer does not take: " + f.sampleMimeType);
        }
    }

    private static void deleteQuietly(File f) {
        if (f.exists() && !f.delete()) {
            f.deleteOnExit();
        }
    }

    /** One source's samples on their way to the writer. */
    private final class Lane {
        final TrackFileSource source;
        final Mp4FileWriter writer;
        final int track;
        final boolean isVideo;
        final long origin;
        long lastUs = C.TIME_UNSET;
        long stepUs = Long.MAX_VALUE;
        boolean keyframeSeen;
        long keyUs = C.TIME_UNSET;
        long afterKey;
        /** One audio frame when the stream has not shown its own step yet. */
        long defaultStepUs = 21_333;
        private boolean clamped;

        /** False for a track the file does not have (remuxFile only): done at once. */
        final boolean present;

        Lane(TrackFileSource source, Mp4FileWriter writer, int track, boolean isVideo, long origin,
             boolean present) {
            this.present = present;
            this.source = source;
            this.writer = writer;
            this.track = track;
            this.isVideo = isVideo;
            this.origin = origin;
        }

        boolean done() {
            return !present || source.ended();
        }

        /** The next sample's time on the output clock (call when not done). */
        long headUs() {
            TrackFileSource.Sample s = source.peek();
            return s != null ? s.timeUs - origin : (lastUs == C.TIME_UNSET ? 0 : lastUs);
        }

        void writeUntil(long untilUs) throws IOException, HlsUnsupportedException {
            while (!stopped) {
                if (source.peek() == null) {
                    source.advance();
                    if (source.peek() == null) {
                        return;
                    }
                }
                TrackFileSource.Sample s = source.peek();
                long t = s.timeUs - origin;
                if (t > untilUs) {
                    return;
                }
                source.poll();
                if (t < 0) {
                    // Before the common origin (a B-frame shown before the first sample).
                    continue;
                }
                boolean key = (s.flags & C.BUFFER_FLAG_KEY_FRAME) != 0;
                if (isVideo) {
                    if (!keyframeSeen) {
                        if (!key) {
                            continue;
                        }
                        keyframeSeen = true;
                        keyUs = t;
                    } else if (t < keyUs && afterKey < 64) {
                        // An open GOP's leading frames: they refer to a GOP the file lacks.
                        afterKey++;
                        continue;
                    }
                    afterKey++;
                } else if (lastUs != C.TIME_UNSET && t <= lastUs) {
                    // Audio has no reordering: a sample at or before the last one
                    // (laced Matroska frames sharing a block's time) goes right after it.
                    t = lastUs + (stepUs == Long.MAX_VALUE ? defaultStepUs : stepUs);
                    clamped = true;
                }
                if (!clamped && lastUs != C.TIME_UNSET && t > lastUs && t - lastUs < stepUs) {
                    stepUs = t - lastUs;
                }
                clamped = false;
                writer.writeSample(track, s.data, 0, s.data.length, t, key);
                if (lastUs == C.TIME_UNSET || t > lastUs) {
                    lastUs = t;
                }
            }
        }
    }
}
