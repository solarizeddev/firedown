package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import com.google.common.primitives.Bytes;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A {@link Keyframe} as a picture file, where a picture format holds that
 * codec's intra frames: no video decoder is asked. VP8 is a lossy WebP and
 * Motion JPEG a JPEG, both decoded by Android on every version; an AV1
 * keyframe is an AVIF, for the phones and profiles with no AV1 video decoder.
 */
@OptIn(markerClass = UnstableApi.class)
public final class KeyframeStill {

    private static final int OBU_SEQUENCE_HEADER = 1;
    private static final int OBU_TEMPORAL_DELIMITER = 2;

    private KeyframeStill() {}

    /** Whether the frame is best read as a picture at once: no MP4 or Android video path for it. */
    public static boolean isPicture(Keyframe k) {
        return MimeTypes.VIDEO_VP8.equals(k.format.sampleMimeType)
                || MimeTypes.VIDEO_MJPEG.equals(k.format.sampleMimeType);
    }

    /** The picture file, or null for another codec or a frame that is not one. */
    @Nullable
    public static byte[] of(Keyframe k) {
        String mime = k.format.sampleMimeType;
        if (MimeTypes.VIDEO_VP8.equals(mime)) {
            return webp(k.data);
        }
        if (MimeTypes.VIDEO_MJPEG.equals(mime)) {
            return jpeg(k.data);
        }
        if (MimeTypes.VIDEO_AV1.equals(mime)) {
            return avif(k);
        }
        return null;
    }

    /** A simple lossy WebP (RFC 9649 2.5): the VP8 key frame is its whole payload. */
    @Nullable
    static byte[] webp(byte[] d) {
        // RFC 6386 9.1: bit 0 clear = a key frame, then the start code 9D 01 2A.
        if (d.length < 10 || (d[0] & 1) != 0 || (d[3] & 0xFF) != 0x9D || d[4] != 1 || d[5] != 0x2A) {
            return null;
        }
        int padded = d.length + (d.length & 1);
        ByteBuffer b = ByteBuffer.allocate(20 + padded).order(ByteOrder.LITTLE_ENDIAN);
        b.put(ascii("RIFF")).putInt(12 + padded).put(ascii("WEBP"));
        b.put(ascii("VP8 ")).putInt(d.length).put(d);
        return b.array();
    }

    /**
     * The JPEG a Motion JPEG frame is: its first field when it holds two, and
     * the standard Huffman tables when it names none (AVI's "AVI1" frames).
     */
    @Nullable
    static byte[] jpeg(byte[] d) {
        int start = Bytes.indexOf(d, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
        if (start < 0) {
            return null;
        }
        int pos = start + 2;
        while (pos + 4 <= d.length) {
            if ((d[pos] & 0xFF) != 0xFF) {
                return null;
            }
            int marker = d[pos + 1] & 0xFF;
            if (marker == 0xFF) {
                pos++;
                continue;
            }
            if (marker == 0xC4) {
                return start == 0 ? d : Arrays.copyOfRange(d, start, d.length);
            }
            if (marker == 0xDA) {
                byte[] out = new byte[d.length - start + HUFFMAN_TABLES.length];
                System.arraycopy(d, start, out, 0, pos - start);
                System.arraycopy(HUFFMAN_TABLES, 0, out, pos - start, HUFFMAN_TABLES.length);
                System.arraycopy(d, pos, out, pos - start + HUFFMAN_TABLES.length, d.length - pos);
                return out;
            }
            pos += 2 + ((d[pos + 2] & 0xFF) << 8 | d[pos + 3] & 0xFF);
        }
        return null;
    }

    /** An AVIF still (AV1 Image File Format): one item, its av1C and size, the frame in mdat. */
    @Nullable
    static byte[] avif(Keyframe k) {
        Format f = KeyframeClip.prepared(k);
        if (f.initializationData.isEmpty() || f.width <= 0 || f.height <= 0) {
            return null;
        }
        byte[] av1C = f.initializationData.get(0);
        if (av1C.length < 4 || (av1C[0] & 0xFF) != 0x81) {
            return null;
        }
        byte[] item = avifItem(k.data, av1C);
        if (item == null) {
            return null;
        }
        boolean high = (av1C[2] & 0x40) != 0;
        boolean twelve = (av1C[2] & 0x20) != 0;
        byte depth = (byte) (high ? twelve ? 12 : 10 : 8);
        boolean mono = (av1C[2] & 0x10) != 0;

        byte[] pixi = mono ? new byte[] {0, 0, 0, 0, 1, depth} : new byte[] {0, 0, 0, 0, 3, depth, depth, depth};
        byte[] ipco = box("ipco",
                box("ispe", ByteBuffer.allocate(12).putInt(0).putInt(f.width).putInt(f.height).array()),
                box("pixi", pixi), box("av1C", av1C));
        // One item with properties 1, 2 and 3, the codec's essential.
        byte[] ipma = box("ipma", new byte[] {0, 0, 0, 0, 0, 0, 0, 1, 0, 1, 3, 1, 2, (byte) 0x83});
        byte[] hdlr = box("hdlr", new byte[8], ascii("pict"), new byte[13]);
        byte[] pitm = box("pitm", new byte[] {0, 0, 0, 0, 0, 1});
        byte[] infe = box("infe", new byte[] {2, 0, 0, 0, 0, 1, 0, 0}, ascii("av01"), new byte[1]);
        byte[] iinf = box("iinf", new byte[] {0, 0, 0, 0, 0, 1}, infe);
        byte[] iprp = box("iprp", ipco, ipma);
        byte[] ftyp = box("ftyp", ascii("avif"), new byte[4], ascii("avifmif1miaf"));
        // iloc: 4-byte offsets and lengths, no base offset, one extent from the file's start.
        int ilocSize = 8 + 4 + 2 + 2 + 2 + 2 + 2 + 8;
        int meta = 12 + hdlr.length + pitm.length + ilocSize + iinf.length + iprp.length;
        int offset = ftyp.length + meta + 8;
        byte[] iloc = box("iloc", ByteBuffer.allocate(ilocSize - 8).putInt(0).put((byte) 0x44).put((byte) 0)
                .putShort((short) 1).putShort((short) 1).putShort((short) 0).putShort((short) 1)
                .putInt(offset).putInt(item.length).array());
        return Bytes.concat(ftyp, box("meta", new byte[4], hdlr, pitm, iloc, iinf, iprp), box("mdat", item));
    }

    /**
     * The sample without its temporal delimiters, with av1C's sequence header
     * in front when it has none of its own; null for OBUs that do not add up.
     */
    @Nullable
    private static byte[] avifItem(byte[] d, byte[] av1C) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(d.length + av1C.length);
        boolean sequence = false;
        int pos = 0;
        while (pos < d.length) {
            int header = d[pos] & 0xFF;
            int type = header >> 3 & 0xF;
            int at = pos + 1 + ((header & 4) != 0 ? 1 : 0);
            long size;
            if ((header & 2) != 0) {
                size = 0;
                int shift = 0;
                while (true) {
                    if (at >= d.length || shift > 28) {
                        return null;
                    }
                    int b = d[at++] & 0xFF;
                    size |= (long) (b & 0x7F) << shift;
                    shift += 7;
                    if ((b & 0x80) == 0) {
                        break;
                    }
                }
            } else {
                size = d.length - at;
            }
            if (size < 0 || at + size > d.length) {
                return null;
            }
            int end = (int) (at + size);
            if (type != OBU_TEMPORAL_DELIMITER) {
                out.write(d, pos, end - pos);
            }
            sequence |= type == OBU_SEQUENCE_HEADER;
            pos = end;
        }
        if (out.size() == 0) {
            return null;
        }
        return sequence ? out.toByteArray()
                : Bytes.concat(Arrays.copyOfRange(av1C, 4, av1C.length), out.toByteArray());
    }

    private static byte[] box(String type, byte[]... parts) {
        byte[] body = Bytes.concat(parts);
        return ByteBuffer.allocate(8 + body.length).putInt(8 + body.length).put(ascii(type)).put(body).array();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** ITU-T T.81 K.3: the four tables a decoder of Motion JPEG is expected to know, as one DHT. */
    private static final byte[] HUFFMAN_TABLES = huffmanTables();

    private static byte[] huffmanTables() {
        byte[] dcValues = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
        byte[] body = Bytes.concat(
                new byte[] {0x00}, hex("00010501010101010100000000000000"), dcValues,
                new byte[] {0x10}, hex("0002010303020403050504040000017d"), hex(""
                        + "01020300041105122131410613516107227114328191a1082342b1c11552d1f0"
                        + "2433627282090a161718191a25262728292a3435363738393a434445464748494a"
                        + "535455565758595a636465666768696a737475767778797a838485868788898a"
                        + "92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6"
                        + "c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa"),
                new byte[] {0x01}, hex("00030101010101010101010000000000"), dcValues,
                new byte[] {0x11}, hex("00020102040403040705040400010277"), hex(""
                        + "000102031104052131061241510761711322328108144291a1b1c109233352f0"
                        + "156272d10a162434e125f11718191a262728292a35363738393a434445464748"
                        + "494a535455565758595a636465666768696a737475767778797a828384858687"
                        + "88898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3"
                        + "c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa"));
        return ByteBuffer.allocate(4 + body.length).putShort((short) 0xFFC4)
                .putShort((short) (2 + body.length)).put(body).array();
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }
}
