package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.container.OpusUtil;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.ts.ElementaryStreamReader;
import androidx.media3.extractor.ts.TsPayloadReader;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Opus in MPEG-TS (the ETSI mapping FFmpeg's mpegts muxer and demuxer follow),
 * which Media3's TS extractor does not read: stream
 * type 0x06 with a registration descriptor "Opus", the channel configuration
 * in a DVB extension descriptor (tag 0x7F, extension 0x80). Each access unit
 * in a PES payload starts with a control header: 11 bits 0x3FF, the
 * start-trim, end-trim and control-extension flags, two reserved bits, the
 * size (a run of 0xFF bytes plus a last one), the trims when flagged and the
 * extension when flagged; then the Opus packet.
 *
 * <p>The packets go out as Media3's Opus samples, timed from the PES PTS and
 * each packet's own duration (its TOC). The identification header is built
 * from the channel configuration (RFC 7845 channel mapping family 0 for one
 * or two channels, 1 with the Vorbis order above), pre-skip taken from the
 * first packet's start trim.
 */
@OptIn(markerClass = UnstableApi.class)
public final class OpusTsReader implements ElementaryStreamReader {

    /** The registration descriptor's format identifier, "Opus". */
    private static final long OPUS_FORMAT_IDENTIFIER = 0x4F707573L;

    // RFC 7845 section 5.1.1.2, by channel_config_code 0..8 (0 is dual mono).
    private static final int[] STREAMS = {1, 1, 1, 2, 2, 3, 4, 4, 5};
    private static final int[] COUPLED = {1, 0, 1, 1, 2, 2, 2, 3, 3};
    private static final int[][] MAPPING = {
            {0}, {0, 1}, {0, 2, 1}, {0, 1, 2, 3}, {0, 4, 1, 2, 3},
            {0, 4, 1, 2, 3, 5}, {0, 4, 1, 2, 3, 5, 6}, {0, 6, 1, 2, 3, 4, 5, 7}};

    private final int channelConfig;
    private final ByteArrayOutputStream pes = new ByteArrayOutputStream();
    @Nullable private TrackOutput output;
    @Nullable private String formatId;
    private boolean formatSent;
    private long pesTimeUs = C.TIME_UNSET;
    /** Where the next packet goes when its PES carried no PTS. */
    private long nextUs = C.TIME_UNSET;

    private OpusTsReader(int channelConfig) {
        this.channelConfig = channelConfig;
    }

    /**
     * A reader for this elementary stream, or null when its descriptors do not
     * say Opus (or name a channel configuration outside 0..8).
     */
    @Nullable
    public static OpusTsReader forDescriptors(byte[] descriptors) {
        boolean opus = false;
        int config = -1;
        for (int p = 0; p + 2 <= descriptors.length; ) {
            int tag = descriptors[p] & 0xFF;
            int len = descriptors[p + 1] & 0xFF;
            int body = p + 2;
            if (body + len > descriptors.length) {
                break;
            }
            if (tag == 0x05 && len >= 4) {
                long id = ((long) (descriptors[body] & 0xFF) << 24) | ((descriptors[body + 1] & 0xFF) << 16)
                        | ((descriptors[body + 2] & 0xFF) << 8) | (descriptors[body + 3] & 0xFF);
                opus |= id == OPUS_FORMAT_IDENTIFIER;
            } else if (tag == 0x7F && len >= 2 && (descriptors[body] & 0xFF) == 0x80) {
                config = descriptors[body + 1] & 0xFF;
            }
            p = body + len;
        }
        if (!opus) {
            return null;
        }
        if (config < 0) {
            config = 2; // No extension descriptor: stereo, as FFmpeg assumes.
        }
        return config <= 8 ? new OpusTsReader(config) : null;
    }

    @Override
    public void seek() {
        pes.reset();
        nextUs = C.TIME_UNSET;
    }

    @Override
    public void createTracks(ExtractorOutput extractorOutput, TsPayloadReader.TrackIdGenerator idGenerator) {
        idGenerator.generateNewId();
        formatId = idGenerator.getFormatId();
        output = extractorOutput.track(idGenerator.getTrackId(), C.TRACK_TYPE_AUDIO);
    }

    @Override
    public void packetStarted(long pesTimeUs, int flags) {
        this.pesTimeUs = pesTimeUs;
    }

    @Override
    public void consume(ParsableByteArray data) {
        int n = data.bytesLeft();
        pes.write(data.getData(), data.getPosition(), n);
        data.skipBytes(n);
    }

    @Override
    public void packetFinished() {
        byte[] p = pes.toByteArray();
        pes.reset();
        long timeUs = pesTimeUs != C.TIME_UNSET ? pesTimeUs : nextUs;
        int at = 0;
        while (at + 2 <= p.length) {
            if (((p[at] & 0xFF) << 3 | (p[at + 1] & 0xFF) >> 5) != 0x3FF) {
                return; // Not a control header: the rest of this PES is lost.
            }
            boolean startTrim = (p[at + 1] & 0x10) != 0;
            boolean endTrim = (p[at + 1] & 0x08) != 0;
            boolean extension = (p[at + 1] & 0x04) != 0;
            at += 2;
            int size = 0;
            while (at < p.length) {
                int b = p[at++] & 0xFF;
                size += b;
                if (b != 0xFF) {
                    break;
                }
            }
            int trim = 0;
            if (startTrim) {
                if (at + 2 > p.length) {
                    return;
                }
                trim = ((p[at] & 0x1F) << 8) | (p[at + 1] & 0xFF);
                at += 2;
            }
            if (endTrim) {
                at += 2;
            }
            if (extension) {
                if (at >= p.length) {
                    return;
                }
                at += 1 + (p[at] & 0xFF);
            }
            if (size <= 0 || at + size > p.length) {
                return;
            }
            byte[] packet = Arrays.copyOfRange(p, at, at + size);
            at += size;
            sendFormat(trim);
            long duration = OpusUtil.getPacketDurationUs(packet);
            if (timeUs != C.TIME_UNSET && output != null) {
                output.sampleData(new ParsableByteArray(packet), size);
                output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, size, 0, null);
                timeUs += duration;
            }
        }
        nextUs = timeUs;
    }

    private void sendFormat(int preSkip) {
        if (formatSent || output == null) {
            return;
        }
        formatSent = true;
        byte[] head = identificationHeader(channelConfig, preSkip);
        output.format(new Format.Builder()
                .setId(formatId)
                .setSampleMimeType(MimeTypes.AUDIO_OPUS)
                .setChannelCount(head[9] & 0xFF)
                .setSampleRate(OpusUtil.SAMPLE_RATE)
                .setInitializationData(OpusUtil.buildInitializationData(head))
                .build());
    }

    /** OpusHead (RFC 7845 section 5.1) for a channel_config_code of 0..8. */
    static byte[] identificationHeader(int config, int preSkip) {
        int channels = config == 0 ? 2 : config;
        int family = config == 0 ? 255 : channels > 2 ? 1 : 0;
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        h.write('O');
        h.write('p');
        h.write('u');
        h.write('s');
        h.write('H');
        h.write('e');
        h.write('a');
        h.write('d');
        h.write(1); // version
        h.write(channels);
        h.write(preSkip & 0xFF); // little-endian
        h.write(preSkip >> 8);
        int rate = OpusUtil.SAMPLE_RATE;
        h.write(rate & 0xFF);
        h.write(rate >> 8);
        h.write(rate >> 16);
        h.write(rate >> 24);
        h.write(0); // output gain
        h.write(0);
        h.write(family);
        if (family != 0) {
            h.write(STREAMS[config]);
            h.write(COUPLED[config]);
            for (int c : MAPPING[channels - 1]) {
                h.write(c);
            }
        }
        return h.toByteArray();
    }
}
