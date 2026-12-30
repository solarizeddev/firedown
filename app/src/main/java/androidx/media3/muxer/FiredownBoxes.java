package androidx.media3.muxer;

import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.CodecSpecificDataUtil;
import androidx.media3.common.util.UnstableApi;

import com.google.common.collect.ImmutableList;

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
        if (MimeTypes.AUDIO_OPUS.equals(format.sampleMimeType)) {
            return opusSampleEntry(format);
        }
        return MimeTypes.isVideo(format.sampleMimeType)
                ? Boxes.videoSampleEntry(format)
                : Boxes.audioSampleEntry(format);
    }

    /**
     * The Opus sample entry with a correct dOps. Media3's dOpsBox (1.11.1)
     * copies the OpusHead fields as they are, little-endian, where
     * "Encapsulation of Opus in ISOBMFF" 4.3.2 has PreSkip, InputSampleRate
     * and OutputGain big-endian: its files carry a pre-skip of 14,337 for 312
     * and a mangled input rate.
     */
    static ByteBuffer opusSampleEntry(Format format) {
        byte[] head = CodecSpecificDataUtil.getOpusInitializationData(format);
        if (head.length < 19) {
            throw new IllegalArgumentException("OpusHead is " + head.length + " bytes");
        }
        int channels = head[9] & 0xFF;
        int preSkip;
        long inputRate;
        int gain;
        if (head[8] == 0) {
            // Version 0: Media3's Mp4 parsers give "OpusHead" + the dOps body
            // as found, already big-endian.
            preSkip = ((head[10] & 0xFF) << 8) | (head[11] & 0xFF);
            inputRate = ((head[12] & 0xFFL) << 24) | ((head[13] & 0xFFL) << 16)
                    | ((head[14] & 0xFFL) << 8) | (head[15] & 0xFFL);
            gain = (short) (((head[16] & 0xFF) << 8) | (head[17] & 0xFF));
        } else {
            // Version 1: an RFC 7845 OpusHead (Ogg, Matroska), little-endian.
            preSkip = (head[10] & 0xFF) | ((head[11] & 0xFF) << 8);
            inputRate = (head[12] & 0xFFL) | ((head[13] & 0xFFL) << 8)
                    | ((head[14] & 0xFFL) << 16) | ((head[15] & 0xFFL) << 24);
            gain = (short) ((head[16] & 0xFF) | ((head[17] & 0xFF) << 8));
        }
        int family = head[18] & 0xFF;
        int mappingBytes = family != 0 ? 2 + channels : 0;
        if (family != 0 && head.length < 21 + channels) {
            throw new IllegalArgumentException("OpusHead channel mapping cut short");
        }
        ByteBuffer dops = ByteBuffer.allocate(11 + mappingBytes);
        dops.put((byte) 0);              // Version
        dops.put((byte) channels);       // OutputChannelCount
        dops.putShort((short) preSkip);  // big-endian from here
        dops.putInt((int) inputRate);
        dops.putShort((short) gain);
        dops.put((byte) family);
        if (family != 0) {
            dops.put(head, 19, 2 + channels); // StreamCount, CoupledCount, ChannelMapping
        }
        dops.flip();
        ByteBuffer dopsBox = BoxUtils.wrapIntoBox("dOps", dops);

        ByteBuffer contents = ByteBuffer.allocate(28 + dopsBox.remaining());
        contents.putInt(0);                       // reserved
        contents.putShort((short) 0);             // reserved
        contents.putShort((short) 1);             // data reference index
        contents.putInt(0);                       // reserved
        contents.putInt(0);
        contents.putShort((short) channels);
        contents.putShort((short) 16);            // sample size
        contents.putShort((short) 0);             // pre-defined
        contents.putShort((short) 0);             // reserved
        contents.putInt(48000 << 16);             // Opus in MP4 is always 48 kHz
        contents.put(dopsBox);
        contents.flip();
        return BoxUtils.wrapIntoBox("Opus", contents);
    }

    /** Whether the track's samples are Annex B (start codes), to be length-prefixed in MP4. */
    public static boolean isAnnexB(Format format) {
        return AnnexBUtils.doesSampleContainAnnexBNalUnits(format);
    }

    /**
     * A VP9 or AV1 format with no codec configuration (VP9 in WebM carries
     * none) completed from its first sample, as Mp4Writer does; any other
     * format is returned as it is.
     */
    public static Format withCsdFromSample(Format format, byte[] firstSample) {
        if (!format.initializationData.isEmpty()) {
            return format;
        }
        byte[] csd;
        if (MimeTypes.VIDEO_VP9.equals(format.sampleMimeType)) {
            csd = CodecSpecificDataUtil.buildVp9CodecPrivateFromUncompressedHeader(
                    ByteBuffer.wrap(firstSample));
        } else if (MimeTypes.VIDEO_AV1.equals(format.sampleMimeType)) {
            csd = Av1ConfigUtil.createAv1CodecConfigurationRecord(ByteBuffer.wrap(firstSample));
        } else {
            return format;
        }
        return format.buildUpon().setInitializationData(ImmutableList.of(csd)).build();
    }

    /** One sample with start codes, rewritten with 4-byte NAL lengths. */
    public static ByteBuffer toAvcc(ByteBuffer annexB) {
        return AnnexBToAvccConverter.DEFAULT.process(annexB);
    }
}
