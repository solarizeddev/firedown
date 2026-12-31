package com.solarized.firedown.hls;

import java.io.ByteArrayOutputStream;

/**
 * The HDR static metadata an H.264 or H.265 stream carries in SEI messages
 * (mastering_display_colour_volume, payload type 137, and
 * content_light_level_info, 144: H.264 Annex D, H.265 Annex D), turned into
 * the {@code mdcv} and {@code clli} boxes of an MP4 sample entry (ISO/IEC
 * 23001-8 / ISO/IEC 14496-12, whose fields are the SEI's, in its order). A TS
 * stream has no sample entry to copy them from, and Media3's reader keeps
 * them in the bitstream only; a player that reads the boxes (not the SEI) then
 * knows the brightness range the picture was mastered for.
 *
 * <p>Pure Java over bytes: the JDK harness runs the real class.
 */
final class HdrSei {

    private static final int MDCV = 137;
    private static final int CLLI = 144;

    private HdrSei() {
    }

    /**
     * Reads one NAL unit (start code excluded): when it is an SEI holding the
     * mastering display or the content light level, the box is stored in
     * {@code found[0]} ({@code mdcv}) or {@code found[1]} ({@code clli}). An
     * encoder may send the two in separate SEI units.
     *
     * @param hevc whether the NAL header is H.265's (2 bytes) rather than H.264's (1)
     */
    static void scan(byte[] d, int from, int to, boolean hevc, byte[][] found) {
        int header = hevc ? 2 : 1;
        if (to - from <= header) {
            return;
        }
        int type = hevc ? (d[from] >> 1) & 0x3F : d[from] & 0x1F;
        // H.264 SEI is 6; H.265 prefix SEI is 39 (suffix SEI, 40, never carries these).
        if (type != (hevc ? 39 : 6)) {
            return;
        }
        byte[] rbsp = unescape(d, from + header, to);
        int p = 0;
        while (p < rbsp.length) {
            int payloadType = 0;
            while (p < rbsp.length && (rbsp[p] & 0xFF) == 0xFF) {
                payloadType += 255;
                p++;
            }
            if (p >= rbsp.length) {
                break;
            }
            payloadType += rbsp[p++] & 0xFF;
            int payloadSize = 0;
            while (p < rbsp.length && (rbsp[p] & 0xFF) == 0xFF) {
                payloadSize += 255;
                p++;
            }
            if (p >= rbsp.length) {
                break;
            }
            payloadSize += rbsp[p++] & 0xFF;
            if (payloadSize > rbsp.length - p) {
                break;
            }
            if (payloadType == MDCV && payloadSize >= 24 && found[0] == null) {
                found[0] = box("mdcv", rbsp, p, 24);
            } else if (payloadType == CLLI && payloadSize >= 4 && found[1] == null) {
                found[1] = box("clli", rbsp, p, 4);
            }
            p += payloadSize;
            // rbsp_trailing_bits: a lone 0x80 ends the message list.
            if (p == rbsp.length - 1 && (rbsp[p] & 0xFF) == 0x80) {
                break;
            }
        }
    }

    /** {@code mdcv} then {@code clli}, the ones found; empty for neither. */
    static byte[] join(byte[][] found) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] b : found) {
            if (b != null) {
                out.write(b, 0, b.length);
            }
        }
        return out.toByteArray();
    }

    private static byte[] box(String type, byte[] src, int at, int len) {
        byte[] b = new byte[8 + len];
        int size = b.length;
        b[0] = (byte) (size >>> 24);
        b[1] = (byte) (size >>> 16);
        b[2] = (byte) (size >>> 8);
        b[3] = (byte) size;
        for (int i = 0; i < 4; i++) {
            b[4 + i] = (byte) type.charAt(i);
        }
        System.arraycopy(src, at, b, 8, len);
        return b;
    }

    /** The NAL payload with its emulation prevention bytes (00 00 03) removed. */
    static byte[] unescape(byte[] d, int from, int to) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(to - from);
        int zeros = 0;
        for (int i = from; i < to; i++) {
            int b = d[i] & 0xFF;
            if (zeros >= 2 && b == 3) {
                zeros = 0;
                continue;
            }
            out.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return out.toByteArray();
    }
}
