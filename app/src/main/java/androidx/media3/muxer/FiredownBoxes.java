package androidx.media3.muxer;

import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;

/**
 * Media3's sample-entry and NAL-conversion code for Firedown's own MP4 writer
 * ({@code com.solarized.firedown.hls.Mp4FileWriter}). {@code Boxes} and
 * {@code AnnexBUtils} are package-private in media3-muxer; this class lives in
 * their package to reach them, so the codec-specific boxes (avcC, hvcC, av1C,
 * vpcC, esds, dOps) stay Media3's, maintained with the library.
 */
@UnstableApi
public final class FiredownBoxes {

    private FiredownBoxes() {}

    /**
     * The stsd sample entry for a track (avc1, hvc1, av01, vp09, mp4a, Opus),
     * built as Media3's Mp4Muxer builds it.
     *
     * @throws IllegalArgumentException or IllegalStateException when the
     *     format lacks what its codec box needs (no csd, an odd SPS)
     */
    public static ByteBuffer sampleEntry(Format format) {
        return MimeTypes.isVideo(format.sampleMimeType)
                ? Boxes.videoSampleEntry(format)
                : Boxes.audioSampleEntry(format);
    }

    /** Whether the track's samples are Annex B (start codes), to be length-prefixed in MP4. */
    public static boolean isAnnexB(Format format) {
        return AnnexBUtils.doesSampleContainAnnexBNalUnits(format);
    }

    /** One sample with start codes, rewritten with 4-byte NAL lengths. */
    public static ByteBuffer toAvcc(ByteBuffer annexB) {
        return AnnexBToAvccConverter.DEFAULT.process(annexB);
    }
}
