package com.solarized.firedown.hls;

import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;

/**
 * One video keyframe as a Media3 extractor handed it over: the track's
 * {@link Format} (its parameter sets) and the sample's bytes (Annex B for
 * H.264/H.265, as Media3 writes them). {@link KeyframeClip} makes a one-frame
 * MP4 of it, which the platform decodes.
 */
@OptIn(markerClass = UnstableApi.class)
public final class Keyframe {
    public final Format format;
    public final byte[] data;
    /** The sample's time in its stream, for the log. */
    public final long timeUs;

    Keyframe(Format format, byte[] data, long timeUs) {
        this.format = format;
        this.data = data;
        this.timeUs = timeUs;
    }

    @Override
    public String toString() {
        return format.sampleMimeType + " " + format.width + "x" + format.height + " " + data.length
                + " bytes at " + timeUs + "us";
    }
}
