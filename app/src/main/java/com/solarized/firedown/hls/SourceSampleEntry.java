package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.VvcConfig;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The sample entry an fMP4 source carries, copied into the output for a codec
 * no writer here builds a box for: AC-4 ({@code ac-4} + {@code dac4}), DTS
 * ({@code dtsc}, {@code dtsh}, {@code dtsl}, {@code dtse}, {@code dtsx} or
 * {@code mp4a} with a DTS object type), MPEG-H ({@code mha1}, {@code mhm1}),
 * VVC ({@code vvc1}, {@code vvi1}), Dolby Vision (its base codec's entry or
 * {@code dvh1}/{@code dvhe}/{@code dva1}/{@code dvav}/{@code dav1}, with
 * {@code dvcC}/{@code dvvC}/{@code dvwC}), A-law / mu-law and PCM
 * ({@code ipcm}/{@code fpcm} + {@code pcmC}, {@code lpcm}, {@code twos},
 * {@code sowt}: Media3's writer takes 16-bit integer PCM only). The source's
 * entry is the codec's own description; nothing is lost re-deriving it.
 * Media3's own writer rebuilds a Dolby Vision configuration from the profile
 * and level alone (the compatibility id and layer flags are lost) and refuses
 * profile 10 (AV1).
 *
 * <p>The samples must then be the source's bytes, which is not what Media3's
 * extractor hands over for two of them: it prepends a 7-byte sync header to
 * each AC-4 frame (the writer strips it, {@link Ac4Dsi#rawFrame}) and writes
 * H.264, H.265 and VVC NAL units with start codes ({@link #nalLengthSize}).
 *
 * <p>An encrypted entry ({@code enca}, {@code encv}) is written as its original
 * format (the {@code frma} inside {@code sinf}) with {@code sinf} removed: the
 * samples arrive decrypted.
 *
 * <p>Pure Java over bytes: the JDK harness runs the real class.
 */
@OptIn(markerClass = UnstableApi.class)
public final class SourceSampleEntry {

    /** One track of an init section. */
    public static final class Track {
        /** {@link C#TRACK_TYPE_AUDIO}, {@link C#TRACK_TYPE_VIDEO} or another type. */
        public final int type;
        /** The first sample entry, cleaned ({@link #clean}). */
        public final byte[] entry;

        Track(int type, byte[] entry) {
            this.type = type;
            this.entry = entry;
        }
    }

    private static final List<String> MIMES = Arrays.asList(MimeTypes.AUDIO_AC4,
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS,
            MimeTypes.AUDIO_DTS_UHD_P2, MimeTypes.AUDIO_MPEGH_MHA1, MimeTypes.AUDIO_MPEGH_MHM1,
            MimeTypes.VIDEO_H266, MimeTypes.VIDEO_DOLBY_VISION, MimeTypes.AUDIO_ALAW,
            MimeTypes.AUDIO_MLAW, MimeTypes.AUDIO_RAW);

    private static final int AUDIO_ENTRY_HEADER = 8 + 28;
    private static final int VIDEO_ENTRY_HEADER = 8 + 78;

    private SourceSampleEntry() {
    }

    /** Whether a track of this codec is written with its source's entry. */
    public static boolean handles(@Nullable String mime) {
        return mime != null && MIMES.contains(mime);
    }

    /** The tracks of an init section in {@code trak} order; empty when there is no moov. */
    public static List<Track> tracks(byte[] init) {
        List<Track> out = new ArrayList<>();
        int moov = find(init, 0, init.length, "moov");
        if (moov < 0) {
            return out;
        }
        int end = moov + size(init, moov);
        for (int p = moov + 8; p + 8 <= end; p += Math.max(8, size(init, p))) {
            if (!type(init, p).equals("trak")) {
                continue;
            }
            int trakEnd = p + size(init, p);
            int mdia = find(init, p + 8, trakEnd, "mdia");
            if (mdia < 0) {
                continue;
            }
            int mdiaEnd = mdia + size(init, mdia);
            int hdlr = find(init, mdia + 8, mdiaEnd, "hdlr");
            int minf = find(init, mdia + 8, mdiaEnd, "minf");
            int stbl = minf < 0 ? -1 : find(init, minf + 8, minf + size(init, minf), "stbl");
            int stsd = stbl < 0 ? -1 : find(init, stbl + 8, stbl + size(init, stbl), "stsd");
            if (hdlr < 0 || stsd < 0 || stsd + 16 + 8 > init.length) {
                continue;
            }
            String handler = hdlr + 20 <= init.length ? new String(init, hdlr + 16, 4,
                    StandardCharsets.ISO_8859_1) : "";
            int trackType = handler.equals("soun") ? C.TRACK_TYPE_AUDIO
                    : handler.equals("vide") ? C.TRACK_TYPE_VIDEO : C.TRACK_TYPE_UNKNOWN;
            int entry = stsd + 16;
            int entrySize = size(init, entry);
            if (entrySize < 8 || entry + entrySize > stsd + size(init, stsd)) {
                continue;
            }
            byte[] e = Arrays.copyOfRange(init, entry, entry + entrySize);
            try {
                out.add(new Track(trackType, clean(e, trackType)));
            } catch (IllegalArgumentException ignored) {
                // A malformed entry: that track is not copied.
            }
        }
        return out;
    }

    /**
     * The entry with an encryption wrapper removed: {@code enca}/{@code encv}
     * renamed to the format {@code frma} names, and the {@code sinf} box dropped.
     */
    static byte[] clean(byte[] entry, int trackType) {
        String fourcc = type(entry, 0);
        if (!fourcc.equals("enca") && !fourcc.equals("encv")) {
            return entry;
        }
        int header = fourcc.equals("encv") ? VIDEO_ENTRY_HEADER : audioHeader(entry);
        if (entry.length < header) {
            throw new IllegalArgumentException("short entry");
        }
        ByteArrayOutputStream children = new ByteArrayOutputStream();
        String original = null;
        for (int p = header; p + 8 <= entry.length; ) {
            int s = size(entry, p);
            if (s < 8 || p + s > entry.length) {
                throw new IllegalArgumentException("bad child box");
            }
            if (type(entry, p).equals("sinf")) {
                int frma = find(entry, p + 8, p + s, "frma");
                if (frma >= 0 && frma + 12 <= entry.length) {
                    original = type(entry, frma + 4);
                }
            } else {
                children.write(entry, p, s);
            }
            p += s;
        }
        if (original == null) {
            throw new IllegalArgumentException("no original format");
        }
        byte[] kids = children.toByteArray();
        byte[] out = new byte[header + kids.length];
        System.arraycopy(entry, 0, out, 0, header);
        System.arraycopy(kids, 0, out, header, kids.length);
        putInt(out, 0, out.length);
        byte[] name = original.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(name, 0, out, 4, 4);
        return out;
    }

    /** The audio entry's header: QuickTime versions 1 and 2 add 16 and 36 bytes. */
    private static int audioHeader(byte[] entry) {
        int version = entry.length >= 18 ? ((entry[16] & 0xFF) << 8) | (entry[17] & 0xFF) : 0;
        return AUDIO_ENTRY_HEADER + (version == 1 ? 16 : version == 2 ? 36 : 0);
    }

    /**
     * The NAL length field size the entry's configuration declares, for a
     * codec the extractor hands over with start codes (H.264, H.265, VVC); 0
     * for any other (AV1 is OBUs, audio is frames).
     */
    public static int nalLengthSize(byte[] entry) {
        int avcC = find(entry, VIDEO_ENTRY_HEADER, entry.length, "avcC");
        if (avcC >= 0) {
            // AVCDecoderConfigurationRecord: lengthSizeMinusOne in the low
            // two bits of its fifth byte (ISO/IEC 14496-15 5.3.3.1).
            if (size(entry, avcC) < 8 + 5) {
                throw new IllegalArgumentException("short avcC");
            }
            return (entry[avcC + 8 + 4] & 0x03) + 1;
        }
        int hvcC = find(entry, VIDEO_ENTRY_HEADER, entry.length, "hvcC");
        if (hvcC >= 0) {
            // HEVCDecoderConfigurationRecord: lengthSizeMinusOne in the low
            // two bits of its 22nd byte (ISO/IEC 14496-15 8.3.3.1).
            if (size(entry, hvcC) < 8 + 22) {
                throw new IllegalArgumentException("short hvcC");
            }
            return (entry[hvcC + 8 + 21] & 0x03) + 1;
        }
        String fourcc = type(entry, 0);
        if (!fourcc.equals("vvc1") && !fourcc.equals("vvi1")) {
            return 0;
        }
        int vvcC = find(entry, VIDEO_ENTRY_HEADER, entry.length, "vvcC");
        if (vvcC < 0) {
            throw new IllegalArgumentException("VVC entry without vvcC");
        }
        ParsableByteArray box = new ParsableByteArray(
                Arrays.copyOfRange(entry, vvcC, vvcC + size(entry, vvcC)));
        box.setPosition(8);
        try {
            return VvcConfig.parse(box).nalUnitLengthFieldLength;
        } catch (Exception e) {
            throw new IllegalArgumentException("bad vvcC: " + e.getMessage(), e);
        }
    }

    /**
     * The HDR static metadata boxes of a visual entry ({@code mdcv}, the
     * mastering display, and {@code clli}, the content light level),
     * concatenated in that order; empty for none or for a non-visual entry.
     * Media3's writer drops both for H.265 and AV1, and its Format keeps them
     * rounded (luminance in whole cd/m2), so they are copied from the source.
     */
    public static byte[] hdrBoxes(@Nullable byte[] entry) {
        if (entry == null || entry.length < VIDEO_ENTRY_HEADER) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String fourcc : new String[]{"mdcv", "clli"}) {
            int p = find(entry, VIDEO_ENTRY_HEADER, entry.length, fourcc);
            if (p >= 0) {
                out.write(entry, p, size(entry, p));
            }
        }
        return out.toByteArray();
    }

    /**
     * {@code mdcv} and {@code clli} from a format's HDR static info (CTA-861.3,
     * as Media3 keeps a Matroska track's MasteringMetadata: little-endian,
     * primaries R, G, B in 0.00002 units, luminance in whole cd/m2), for a
     * source with no MP4 entry to copy them from; empty for none. The minimum
     * luminance is below 1 cd/m2 on every HDR display and Media3 rounds it to
     * 0: written as 0.
     */
    public static byte[] hdrBoxes(@Nullable ColorInfo color) {
        byte[] info = color != null ? color.hdrStaticInfo : null;
        if (info == null || info.length < 25 || info[0] != 0) {
            return new byte[0];
        }
        ByteBuffer in = ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN);
        in.position(1);
        int[] v = new int[12];
        for (int i = 0; i < v.length; i++) {
            v[i] = in.getShort() & 0xFFFF;
        }
        ByteBuffer out = ByteBuffer.allocate(32 + (v[10] > 0 || v[11] > 0 ? 12 : 0));
        out.putInt(32).put("mdcv".getBytes(StandardCharsets.ISO_8859_1));
        // ST 2086 order: G, B, R, then the white point.
        int[] order = {2, 3, 4, 5, 0, 1, 6, 7};
        for (int i : order) {
            out.putShort((short) v[i]);
        }
        out.putInt(v[8] * 10_000);
        out.putInt(v[9] * 10_000);
        if (out.remaining() == 12) {
            out.putInt(12).put("clli".getBytes(StandardCharsets.ISO_8859_1));
            out.putShort((short) v[10]).putShort((short) v[11]);
        }
        return out.array();
    }

    /** Whether a visual entry has a child box of this type. */
    static boolean hasChild(byte[] entry, String fourcc) {
        return entry.length >= VIDEO_ENTRY_HEADER
                && find(entry, VIDEO_ENTRY_HEADER, entry.length, fourcc) >= 0;
    }

    /**
     * A visual entry with boxes appended to its children (its size fixed);
     * the entry itself when the boxes are empty or it already has an
     * {@code mdcv} (the source's description wins).
     */
    public static byte[] withHdrBoxes(byte[] entry, @Nullable byte[] boxes) {
        if (boxes == null || boxes.length == 0 || entry.length < VIDEO_ENTRY_HEADER
                || hasChild(entry, "mdcv") || hasChild(entry, "clli")) {
            return entry;
        }
        byte[] out = Arrays.copyOf(entry, entry.length + boxes.length);
        System.arraycopy(boxes, 0, out, entry.length, boxes.length);
        putInt(out, 0, out.length);
        return out;
    }

    // ---- boxes -----------------------------------------------------------------

    /** The first box of a type in [from, to), or -1. */
    static int find(byte[] d, int from, int to, String fourcc) {
        for (int p = from; p + 8 <= to; ) {
            int s = size(d, p);
            if (s < 8 || p + s > to) {
                return -1;
            }
            if (type(d, p).equals(fourcc)) {
                return p;
            }
            p += s;
        }
        return -1;
    }

    static int size(byte[] d, int p) {
        if (p + 4 > d.length) {
            return 0;
        }
        return ((d[p] & 0xFF) << 24) | ((d[p + 1] & 0xFF) << 16) | ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
    }

    static String type(byte[] d, int p) {
        if (p + 8 > d.length) {
            return "";
        }
        return new String(d, p + 4, 4, StandardCharsets.ISO_8859_1);
    }

    private static void putInt(byte[] d, int p, int v) {
        d[p] = (byte) (v >>> 24);
        d[p + 1] = (byte) (v >>> 16);
        d[p + 2] = (byte) (v >>> 8);
        d[p + 3] = (byte) v;
    }
}
