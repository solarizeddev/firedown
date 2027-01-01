package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.FiredownBoxes;

import com.google.common.collect.ImmutableList;

import java.io.File;
import java.io.IOException;

/**
 * A one-frame MP4 of a {@link Keyframe}, written by the downloads' own
 * {@link Mp4FileWriter}: ftyp, the sample in mdat, a moov with one track. The
 * platform's reader then only ever parses boxes we wrote; the frame's bytes
 * are the source's. A file the phone's media service cannot open (FLV, AVI,
 * a container whose boxes crash its reader) or a segment head (TS, fMP4) is
 * decoded this way.
 */
@OptIn(markerClass = UnstableApi.class)
public final class KeyframeClip {

    private KeyframeClip() {}

    /** Writes the clip to {@code out}; {@code scratch} holds the writer's index while it runs. */
    public static void write(Keyframe k, File out, File scratch) throws IOException {
        Mp4FileWriter w = new Mp4FileWriter(out, scratch, 0);
        boolean done = false;
        try {
            int track = w.addTrack(prepared(k));
            w.writeSample(track, k.data, 0, k.data.length, 0, true);
            w.close();
            done = true;
        } catch (IllegalArgumentException e) {
            // A codec the writer has no box for (VP8 in MP4).
            throw new IOException("no sample entry for " + k.format.sampleMimeType, e);
        } finally {
            if (!done) {
                w.abandon();
            }
        }
    }

    /**
     * The format with the codec configuration its box needs: VP9's and AV1's
     * from the keyframe itself (Matroska states none), MPEG-4 Part 2's from
     * the headers before its first picture (AVI states none).
     */
    static Format prepared(Keyframe k) {
        Format f = FiredownBoxes.withCsdFromSample(k.format, k.data);
        if (MimeTypes.VIDEO_MP4V.equals(f.sampleMimeType) && f.initializationData.isEmpty()) {
            byte[] config = mpeg4Config(k.data);
            if (config != null) {
                f = f.buildUpon().setInitializationData(ImmutableList.of(config)).build();
            }
        }
        return f;
    }

    /** The bytes before the first VOP start code (00 00 01 B6): VOS, VO and VOL, or null. */
    @Nullable
    static byte[] mpeg4Config(byte[] d) {
        for (int i = 0; i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1 && (d[i + 3] & 0xFF) == 0xB6) {
                if (i == 0) {
                    return null;
                }
                byte[] c = new byte[i];
                System.arraycopy(d, 0, c, 0, i);
                return c;
            }
        }
        return null;
    }
}
