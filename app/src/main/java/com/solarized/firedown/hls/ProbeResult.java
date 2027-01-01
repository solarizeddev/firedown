package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * What {@link MediaProbe} learned about a file, in FFmpeg's vocabulary (the
 * native metadata reader's callbacks: format name, duration, streams with
 * FFmpeg codec names, the ftyp major brand, the picture's dHash), so the code
 * that reads MediaInfo reads this the same way.
 */
public final class ProbeResult {

    /** FFmpeg's AVMediaType values, as StreamInfo.CodecType numbers them. */
    public static final int AUDIO = 1;
    public static final int VIDEO = 2;
    public static final int SUBTITLE = 3;
    public static final int ATTACHMENT = 4;

    public static final class Stream {
        public final int type;
        public final String codecName;
        public int width;
        public int height;
        public int sampleRate;
        public int channels;
        /** Bits per second; 0 unknown. */
        public int bitRate;
        @Nullable public String language;

        public Stream(int type, String codecName) {
            this.type = type;
            this.codecName = codecName;
        }

        @Override
        public String toString() {
            if (type == VIDEO) return "video " + codecName + " " + width + "x" + height + " " + bitRate;
            if (type == AUDIO) return "audio " + codecName + " " + sampleRate + "Hz " + channels + "ch " + bitRate;
            return (type == SUBTITLE ? "subtitle " : "other ") + codecName;
        }
    }

    /** FFmpeg's demuxer name ("mov,mp4,m4a,3gp,3g2,mj2", "matroska,webm", "hls", "png_pipe"...). */
    public String formatName;
    /** Microseconds; 0 when unknown or live (the native reader reports 0 for both). */
    public long durationUs;
    /** An unfinished HLS playlist. */
    public boolean live;
    @Nullable public String majorBrand;
    /** One video keyframe, when the probe was asked for one ({@link MediaProbe#setWantKeyframe}). */
    @Nullable public Keyframe keyframe;
    /** Bytes were read for the keyframe alone ({@link MediaProbe#setKeyframeExtraReads}). */
    public boolean keyframeExtra;
    /** Why no keyframe came when one was wanted. */
    @Nullable public String keyframeMiss;
    /** The bytes allowed ran out before the keyframe ended: more of them may bring it. */
    public boolean keyframeCut;
    /** It took a key no one has read yet, and this probe may not fetch it ({@link MediaProbe#setFetchKeys}). */
    public boolean keyframeNeedsKey;
    /** {@link DHash} of a picture; 0 none. */
    public long pHash;
    /** The file's length in bytes when known, else -1. */
    public long length = -1;
    public final List<Stream> streams = new ArrayList<>();
    /** The text of a master playlist: the caller lists its renditions instead. */
    @Nullable public String masterText;
    /** Where a master or a media playlist was answered from (after redirects). */
    @Nullable public String finalUrl;
    /** Bytes read and requests made, for the budget checks. */
    public long bytesRead;
    public int requests;

    public boolean hasVideo() {
        for (Stream s : streams) {
            if (s.type == VIDEO) return true;
        }
        return false;
    }

    public boolean hasAudio() {
        for (Stream s : streams) {
            if (s.type == AUDIO) return true;
        }
        return false;
    }

    @Override
    public String toString() {
        return formatName + " " + durationUs + "us brand=" + majorBrand + " streams=" + streams
                + (live ? " live" : "") + (pHash != 0 ? " phash=" + Long.toHexString(pHash) : "");
    }
}
