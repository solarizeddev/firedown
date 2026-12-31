package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

/**
 * The MP4 sample entries Media3's muxer does not write, for codecs broadcast
 * and radio HLS carries: AC-3 ({@code ac-3} + {@code dac3}, ETSI TS 102 366
 * Annex F), E-AC-3 ({@code ec-3} + {@code dec3}, Annex G), MPEG-1/2 audio
 * layers I-III ({@code mp4a} + an {@code esds} with object type 0x6B or 0x69
 * and no decoder-specific info) and MPEG-1/2 video ({@code mp4v} + an
 * {@code esds} with object type 0x6A or 0x61 and the sequence header as its
 * decoder-specific info), FLAC ({@code fLaC} + {@code dfLa}, the FLAC-in-ISOBMFF
 * spec) and ALAC ({@code alac} + {@code alac} with the magic cookie), laid out
 * as FFmpeg's movenc writes them; DTS core and DTS-HD ({@code mp4a} + an
 * {@code esds} with object type 0xA9, as movenc writes it) and DTS Express
 * (0xAC), MPEG-H as {@code mhm1} + {@code mhaC} from the MHAS config packet,
 * and AC-4 as {@code ac-4} + {@code dac4} from the frame's TOC ({@link Ac4Dsi}).
 * An fMP4 source's own entry wins over these ({@link SourceSampleEntry}).
 *
 * <p>The AC-3 and E-AC-3 boxes carry fields of the bitstream (bsid, bsmod,
 * acmod, lfeon, the bit rate) that Media3's {@link Format} does not, so they
 * are read from the track's first sync frame ({@link #needsFirstSample}).
 * Without one (a track with no sample), they are derived from the format.
 *
 * <p>Pure Java over bytes: the JDK harness runs the real class.
 */
@OptIn(markerClass = UnstableApi.class)
public final class ExtraSampleEntries {

    private static final List<String> MIMES = Arrays.asList(MimeTypes.AUDIO_AC3,
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_MPEG,
            MimeTypes.AUDIO_MPEG_L1, MimeTypes.AUDIO_MPEG_L2, MimeTypes.VIDEO_MPEG2,
            MimeTypes.VIDEO_MPEG, MimeTypes.AUDIO_FLAC, MimeTypes.AUDIO_ALAC,
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS,
            MimeTypes.AUDIO_MPEGH_MHM1, MimeTypes.AUDIO_AC4);

    private ExtraSampleEntries() {
    }

    /** Whether this class writes the codec's sample entry. */
    public static boolean handles(@Nullable String mime) {
        return mime != null && MIMES.contains(mime);
    }

    /** Whether the entry is built from the first sample (AC-3, E-AC-3, DTS, MPEG-H, AC-4). */
    public static boolean needsFirstSample(Format format) {
        String m = format.sampleMimeType;
        return MimeTypes.AUDIO_AC3.equals(m) || MimeTypes.AUDIO_E_AC3.equals(m)
                || MimeTypes.AUDIO_E_AC3_JOC.equals(m) || MimeTypes.AUDIO_DTS.equals(m)
                || MimeTypes.AUDIO_DTS_HD.equals(m) || MimeTypes.AUDIO_MPEGH_MHM1.equals(m)
                || MimeTypes.AUDIO_AC4.equals(m);
    }

    /**
     * The sample entry.
     *
     * @param firstSample the track's first sample, or null
     * @throws IllegalArgumentException for a format this class does not write,
     *     or MPEG-2 video with no sequence header
     */
    public static byte[] build(Format format, @Nullable byte[] firstSample) {
        String m = format.sampleMimeType;
        if (MimeTypes.AUDIO_AC3.equals(m)) {
            return audioEntry("ac-3", format, box("dac3", dac3(format, firstSample)));
        }
        if (MimeTypes.AUDIO_E_AC3.equals(m) || MimeTypes.AUDIO_E_AC3_JOC.equals(m)) {
            return audioEntry("ec-3", format, box("dec3", dec3(format, firstSample)));
        }
        if (MimeTypes.AUDIO_MPEG.equals(m) || MimeTypes.AUDIO_MPEG_L1.equals(m)
                || MimeTypes.AUDIO_MPEG_L2.equals(m)) {
            // MPEG-1 rates (32, 44.1, 48 kHz) are 0x6B; the half rates of MPEG-2 0x69.
            int oti = format.sampleRate >= 32000 || format.sampleRate == Format.NO_VALUE ? 0x6B : 0x69;
            return audioEntry("mp4a", format, esds(oti, false, null, format));
        }
        if (MimeTypes.AUDIO_DTS.equals(m) || MimeTypes.AUDIO_DTS_HD.equals(m)) {
            // As movenc writes DTS: mp4a with the DTS object type. A core-only
            // decoder plays the core of DTS-HD; Media3 reads the extension from
            // the samples (DtsUtil.updateFormatWithDtsHdInfo).
            return audioEntry("mp4a", format, esds(0xA9, false, null, withBitrate(format, dtsCoreBitrate(firstSample))));
        }
        if (MimeTypes.AUDIO_DTS_EXPRESS.equals(m)) {
            // DTS Express (LBR) has no core: its own object type.
            return audioEntry("mp4a", format, esds(0xAC, false, null, format));
        }
        if (MimeTypes.AUDIO_MPEGH_MHM1.equals(m)) {
            return audioEntry("mhm1", withChannels(format, 0), mhaC(format, firstSample));
        }
        if (MimeTypes.AUDIO_AC4.equals(m)) {
            if (firstSample == null) {
                throw new IllegalArgumentException("AC-4 without a frame");
            }
            return audioEntry("ac-4", format, box("dac4", Ac4Dsi.fromFrame(firstSample)));
        }
        if (MimeTypes.AUDIO_FLAC.equals(m)) {
            return audioEntry("fLaC", format, flacBitsPerSample(format), dfLa(format));
        }
        if (MimeTypes.AUDIO_ALAC.equals(m)) {
            return audioEntry("alac", format, alacBitDepth(format), alacBox(format));
        }
        if (MimeTypes.VIDEO_MPEG2.equals(m) || MimeTypes.VIDEO_MPEG.equals(m)) {
            if (format.initializationData.isEmpty()) {
                throw new IllegalArgumentException("MPEG video without a sequence header");
            }
            int oti = MimeTypes.VIDEO_MPEG2.equals(m) ? 0x61 : 0x6A;
            return visualEntry("mp4v", format, esds(oti, true, format.initializationData.get(0), format));
        }
        throw new IllegalArgumentException("not an extra codec: " + m);
    }

    // ---- AC-3 / E-AC-3 ---------------------------------------------------------

    /** The sync frame's start, or -1. */
    static int syncFrame(@Nullable byte[] s) {
        if (s == null) {
            return -1;
        }
        for (int i = 0; i + 1 < s.length; i++) {
            if ((s[i] & 0xFF) == 0x0B && (s[i + 1] & 0xFF) == 0x77) {
                return i;
            }
        }
        return -1;
    }

    /** fscod(2) bsid(5) bsmod(3) acmod(3) lfeon(1) bit_rate_code(5) reserved(5). */
    static byte[] dac3(Format format, @Nullable byte[] first) {
        int fscod;
        int bsid = 8;
        int bsmod = 0;
        int acmod;
        int lfeon;
        int bitRateCode;
        int at = syncFrame(first);
        if (at >= 0 && first.length >= at + 8) {
            Bits b = new Bits(first, at + 4);
            fscod = b.read(2);
            int frmsizecod = b.read(6);
            bsid = b.read(5);
            bsmod = b.read(3);
            acmod = b.read(3);
            if ((acmod & 1) != 0 && acmod != 1) {
                b.read(2); // cmixlev
            }
            if ((acmod & 4) != 0) {
                b.read(2); // surmixlev
            }
            if (acmod == 2) {
                b.read(2); // dsurmod
            }
            lfeon = b.read(1);
            bitRateCode = frmsizecod >> 1;
        } else {
            fscod = fscodOf(format.sampleRate);
            int ch = format.channelCount;
            lfeon = ch == 6 ? 1 : 0;
            acmod = acmodOf(ch - lfeon);
            bitRateCode = bitRateCodeOf(format.averageBitrate != Format.NO_VALUE
                    ? format.averageBitrate : format.bitrate);
        }
        int v = (fscod << 22) | (bsid << 17) | (bsmod << 14) | (acmod << 11) | (lfeon << 10)
                | (bitRateCode << 5);
        return new byte[] {(byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }

    /**
     * data_rate(13) num_ind_sub(3), then for the one independent substream:
     * fscod(2) bsid(5) reserved(1) asvc(1) bsmod(3) acmod(3) lfeon(1)
     * reserved(3) num_dep_sub(4) reserved(1), then
     * flag_ec3_extension_type_a(1) and reserved(7).
     */
    static byte[] dec3(Format format, @Nullable byte[] first) {
        int fscod;
        int bsid = 16;
        int acmod;
        int lfeon;
        int dataRate;
        int at = syncFrame(first);
        if (at >= 0 && first.length >= at + 6) {
            Bits b = new Bits(first, at + 2);
            b.read(2); // strmtyp
            b.read(3); // substreamid
            int frmsiz = b.read(11);
            fscod = b.read(2);
            int blocks;
            int rate;
            if (fscod == 3) {
                int fscod2 = b.read(2);
                blocks = 6;
                rate = new int[] {24000, 22050, 16000, 0}[fscod2];
            } else {
                blocks = new int[] {1, 2, 3, 6}[b.read(2)];
                rate = new int[] {48000, 44100, 32000}[fscod];
            }
            acmod = b.read(3);
            lfeon = b.read(1);
            bsid = b.read(5);
            long bytes = (frmsiz + 1L) * 2;
            dataRate = rate > 0 ? (int) Math.round(bytes * 8.0 * rate / (256.0 * blocks) / 1000.0) : 0;
        } else {
            fscod = fscodOf(format.sampleRate);
            int ch = format.channelCount;
            lfeon = ch == 6 || ch == 8 ? 1 : 0;
            acmod = acmodOf(Math.min(5, ch - lfeon));
            int bps = format.averageBitrate != Format.NO_VALUE ? format.averageBitrate : format.bitrate;
            dataRate = bps > 0 ? bps / 1000 : 0;
        }
        dataRate = Math.min(dataRate, 0x1FFF);
        // Six bytes, as movenc writes: the last is flag_ec3_extension_type_a
        // (no Atmos JOC) and reserved bits.
        byte[] out = new byte[6];
        // data_rate(13) num_ind_sub(3) = 0 (one substream)
        out[0] = (byte) (dataRate >> 5);
        out[1] = (byte) ((dataRate & 0x1F) << 3);
        // fscod(2) bsid(5) reserved(1)
        out[2] = (byte) ((fscod << 6) | (bsid << 1));
        // asvc(1) bsmod(3) acmod(3) lfeon(1); bsmod 0 (complete main)
        out[3] = (byte) ((acmod << 1) | lfeon);
        // reserved(3) num_dep_sub(4) reserved(1)
        out[4] = 0;
        return out;
    }

    static int fscodOf(int rate) {
        if (rate == 44100) {
            return 1;
        }
        if (rate == 32000) {
            return 2;
        }
        return 0;
    }

    /** The AC-3 audio coding mode for a channel count without the LFE. */
    static int acmodOf(int channels) {
        switch (channels) {
            case 1:
                return 1;
            case 3:
                return 3;
            case 4:
                return 6;
            case 5:
                return 7;
            default:
                return 2;
        }
    }

    /** ETSI TS 102 366 table F.4.1: kbps to bit_rate_code. */
    static int bitRateCodeOf(int bps) {
        int[] kbps = {32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640};
        int k = bps > 0 ? bps / 1000 : 192;
        for (int i = 0; i < kbps.length; i++) {
            if (kbps[i] >= k) {
                return i;
            }
        }
        return kbps.length - 1;
    }

    // ---- DTS -------------------------------------------------------------------

    /** Core bit rates by the RATE field (ETSI TS 102 114 Table 5-7); 0 = open or variable. */
    private static final int[] DTS_RATES = {32000, 56000, 64000, 96000, 112000, 128000, 192000,
            224000, 256000, 320000, 384000, 448000, 512000, 576000, 640000, 768000, 960000,
            1024000, 1152000, 1280000, 1344000, 1408000, 1411200, 1472000, 1536000, 0, 0, 0, 0, 0, 0, 0};

    /** The core frame's bit rate (big-endian 16-bit sync), or 0. */
    static int dtsCoreBitrate(@Nullable byte[] s) {
        if (s == null) {
            return 0;
        }
        for (int i = 0; i + 10 <= s.length; i++) {
            if ((s[i] & 0xFF) == 0x7F && (s[i + 1] & 0xFF) == 0xFE
                    && (s[i + 2] & 0xFF) == 0x80 && (s[i + 3] & 0xFF) == 0x01) {
                Bits b = new Bits(s, i + 4);
                b.read(1 + 5 + 1 + 7 + 14 + 6 + 4); // FTYPE SHORT CPF NBLKS FSIZE AMODE SFREQ
                return DTS_RATES[b.read(5)];
            }
        }
        return 0;
    }

    private static Format withBitrate(Format format, int bps) {
        if (bps <= 0) {
            return format;
        }
        return format.buildUpon().setAverageBitrate(bps).setPeakBitrate(bps).build();
    }

    private static Format withChannels(Format format, int channels) {
        return format.buildUpon().setChannelCount(channels).build();
    }

    // ---- MPEG-H ----------------------------------------------------------------

    /**
     * mhaC (ISO/IEC 23008-3 20.5): configurationVersion 1, the profile level,
     * the reference channel layout and the mpegh3daConfig, taken from the
     * MHAS config packet in the first frame. A frame with none (the config
     * comes later): no mhaC, which mhm1 allows (the configuration is in band).
     */
    static byte[] mhaC(Format format, @Nullable byte[] first) {
        byte[] config = mhasConfig(first);
        if (config == null || config.length == 0) {
            return new byte[0];
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(1);
        body.write(config[0] & 0xFF); // mpegh3daProfileLevelIndication
        body.write(referenceChannelLayout(config));
        int16(body, config.length);
        body.write(config, 0, config.length);
        return box("mhaC", body.toByteArray());
    }

    /** The payload of the first MHAS packet of type MPEGH3DACFG (1), or null. */
    @Nullable
    static byte[] mhasConfig(@Nullable byte[] s) {
        if (s == null) {
            return null;
        }
        Bits b = new Bits(s, 0);
        while (b.bitsLeft() > 24) {
            int type = escaped(b, 3, 8, 8);
            escaped(b, 2, 8, 32); // label
            int length = escaped(b, 11, 24, 24);
            if (b.bitsLeft() < 0 || (b.position() & 7) != 0 || b.bytePosition() + length > s.length) {
                return null;
            }
            int at = b.bytePosition();
            if (type == 1) {
                return Arrays.copyOfRange(s, at, at + length);
            }
            b.skipBytes(length);
        }
        return null;
    }

    private static int escaped(Bits b, int n1, int n2, int n3) {
        int v = b.read(n1);
        if (v == (1 << n1) - 1) {
            int v2 = b.read(n2);
            v += v2;
            if (v2 == (1 << n2) - 1) {
                v += b.read(n3);
            }
        }
        return v;
    }

    /** CICPspeakerLayoutIdx of SpeakerConfig3d when speakerLayoutType is 0, else 0. */
    static int referenceChannelLayout(byte[] config) {
        Bits b = new Bits(config, 1);
        if (b.read(5) == 0x1F) { // usacSamplingFrequencyIndex
            b.read(24);
        }
        b.read(3 + 1 + 1); // coreSbrFrameLengthIndex, cfg_reserved, receiverDelayCompensation
        if (b.read(2) != 0) { // speakerLayoutType
            return 0;
        }
        return b.read(6);
    }

    // ---- esds ------------------------------------------------------------------

    static byte[] esds(int oti, boolean video, @Nullable byte[] dsi, Format format) {
        ByteArrayOutputStream dcd = new ByteArrayOutputStream();
        dcd.write(oti);
        dcd.write(((video ? 0x04 : 0x05) << 2) | 0x01);
        int buffer = video ? 0x017700 : 0x000300;
        dcd.write(buffer >> 16);
        dcd.write(buffer >> 8);
        dcd.write(buffer);
        int peak = format.peakBitrate != Format.NO_VALUE ? format.peakBitrate : 0;
        int avg = format.averageBitrate != Format.NO_VALUE ? format.averageBitrate : 0;
        int32(dcd, peak);
        int32(dcd, avg);
        if (dsi != null && dsi.length > 0) {
            descriptor(dcd, 0x05, dsi);
        }
        ByteArrayOutputStream es = new ByteArrayOutputStream();
        es.write(0);
        es.write(0); // ES_ID
        es.write(0); // flags, priority
        descriptor(es, 0x04, dcd.toByteArray());
        descriptor(es, 0x06, new byte[] {0x02});
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int32(body, 0); // version, flags
        descriptor(body, 0x03, es.toByteArray());
        return box("esds", body.toByteArray());
    }

    private static void descriptor(ByteArrayOutputStream out, int tag, byte[] payload) {
        out.write(tag);
        int len = payload.length;
        // Four-byte size form, as movenc writes it: no ambiguity for any length.
        out.write(0x80 | ((len >> 21) & 0x7F));
        out.write(0x80 | ((len >> 14) & 0x7F));
        out.write(0x80 | ((len >> 7) & 0x7F));
        out.write(len & 0x7F);
        out.write(payload, 0, payload.length);
    }

    // ---- sample entries ------------------------------------------------------

    // ---- FLAC / ALAC ----------------------------------------------------------

    /**
     * dfLa: a FullBox (version 0) holding the FLAC metadata blocks, STREAMINFO
     * first. Media3 hands them as "fLaC" followed by the blocks.
     */
    static byte[] dfLa(Format format) {
        byte[] init = flacInit(format);
        byte[] body = new byte[4 + init.length - 4];
        System.arraycopy(init, 4, body, 4, init.length - 4);
        return box("dfLa", body);
    }

    private static byte[] flacInit(Format format) {
        if (format.initializationData.isEmpty() || format.initializationData.get(0).length < 4 + 4 + 34) {
            throw new IllegalArgumentException("FLAC without its STREAMINFO");
        }
        return format.initializationData.get(0);
    }

    /** bits_per_sample from STREAMINFO (after "fLaC" and the block header). */
    static int flacBitsPerSample(Format format) {
        byte[] init = flacInit(format);
        int si = 8;
        return (((init[si + 12] & 0x01) << 4) | ((init[si + 13] & 0xF0) >> 4)) + 1;
    }

    /** The alac box: a FullBox (version 0) holding the 24-byte ALACSpecificConfig. */
    static byte[] alacBox(Format format) {
        if (format.initializationData.isEmpty() || format.initializationData.get(0).length < 24) {
            throw new IllegalArgumentException("ALAC without its magic cookie");
        }
        byte[] cookie = format.initializationData.get(0);
        byte[] body = new byte[4 + cookie.length];
        System.arraycopy(cookie, 0, body, 4, cookie.length);
        return box("alac", body);
    }

    static int alacBitDepth(Format format) {
        return alacBox(format)[8 + 4 + 5] & 0xFF;
    }

    private static byte[] audioEntry(String fourcc, Format format, byte[] codecBox) {
        return audioEntry(fourcc, format, 16, codecBox);
    }

    private static byte[] audioEntry(String fourcc, Format format, int sampleSize, byte[] codecBox) {
        ByteArrayOutputStream c = new ByteArrayOutputStream();
        int32(c, 0);
        int16(c, 0);       // reserved
        int16(c, 1);       // data reference index
        int32(c, 0);
        int32(c, 0);       // reserved
        int channels = format.channelCount != Format.NO_VALUE ? format.channelCount : 2;
        int16(c, channels);
        int16(c, sampleSize);
        int16(c, 0);       // pre-defined
        int16(c, 0);       // reserved
        int rate = format.sampleRate != Format.NO_VALUE ? format.sampleRate : 48000;
        // A 16.16 field: a rate over 65535 (96 kHz FLAC) is written as 0, as movenc does.
        int32(c, rate <= 0xFFFF ? rate << 16 : 0);
        c.write(codecBox, 0, codecBox.length);
        return box(fourcc, c.toByteArray());
    }

    private static byte[] visualEntry(String fourcc, Format format, byte[] codecBox) {
        ByteArrayOutputStream c = new ByteArrayOutputStream();
        int32(c, 0);
        int16(c, 0);       // reserved
        int16(c, 1);       // data reference index
        int16(c, 0);       // pre-defined
        int16(c, 0);       // reserved
        int32(c, 0);
        int32(c, 0);
        int32(c, 0);       // pre-defined
        int16(c, format.width != Format.NO_VALUE ? format.width : 0);
        int16(c, format.height != Format.NO_VALUE ? format.height : 0);
        int32(c, 0x00480000);
        int32(c, 0x00480000); // 72 dpi
        int32(c, 0);       // reserved
        int16(c, 1);       // frame count
        for (int i = 0; i < 32; i++) {
            c.write(0);    // compressor name
        }
        int16(c, 0x0018);  // depth
        int16(c, 0xFFFF);  // pre-defined -1
        c.write(codecBox, 0, codecBox.length);
        return box(fourcc, c.toByteArray());
    }

    static byte[] box(String type, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int32(out, 8 + body.length);
        for (int i = 0; i < 4; i++) {
            out.write(type.charAt(i));
        }
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static void int32(ByteArrayOutputStream o, int v) {
        o.write(v >>> 24);
        o.write(v >>> 16);
        o.write(v >>> 8);
        o.write(v);
    }

    private static void int16(ByteArrayOutputStream o, int v) {
        o.write(v >>> 8);
        o.write(v);
    }

    /** Big-endian bit reader. */
    static final class Bits {
        private final byte[] d;
        private int bit;

        Bits(byte[] d, int byteOffset) {
            this.d = d;
            this.bit = byteOffset * 8;
        }

        int read(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int idx = bit >> 3;
                int b = idx < d.length ? (d[idx] >> (7 - (bit & 7))) & 1 : 0;
                v = (v << 1) | b;
                bit++;
            }
            return v;
        }

        /** Bits left before the end; negative once read past it. */
        int bitsLeft() {
            return d.length * 8 - bit;
        }

        int position() {
            return bit;
        }

        int bytePosition() {
            return bit >> 3;
        }

        void skipBytes(int n) {
            bit += n * 8;
        }
    }
}
