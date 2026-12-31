package com.solarized.firedown.hls;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Prepares an MPEG-2 program stream segment for Media3's PsExtractor. Two
 * things it gets wrong are put right in the bytes, so the extractor itself is
 * used as it is:
 *
 * <ul>
 *   <li>A PES packet with no PTS reaches the payload reader with the time 0
 *       (its TS twin passes "unset"), so a frame starting in such a packet is
 *       placed at the start of the stream. Here its payload is appended to
 *       the previous packet of the same stream, whose PTS then covers it: the
 *       readers give a frame with no timestamp of its own the previous one's
 *       plus a frame duration, which is what "unset" does.</li>
 *   <li>A private stream 1 payload goes to its AC-3 reader as it is. A
 *       DVD-style stream puts a substream header before it (ISO/IEC 13818-1
 *       leaves private stream 1 to the application; the DVD-Video layout is
 *       the one in use): one byte naming the substream (0x80-0x87 AC-3,
 *       0x88-0x8F DTS, 0xA0-0xA7 LPCM, 0x20-0x3F subpictures), then three
 *       bytes (frame count, first access unit pointer) for AC-3, which land
 *       inside a frame wherever a frame spans packets. The first AC-3
 *       substream keeps its packets with that header removed; the other
 *       private stream 1 packets (another AC-3 language, DTS, LPCM,
 *       subpictures) are left out, as one reader cannot tell them apart. A
 *       payload that starts with an AC-3 sync word has no substream header.</li>
 * </ul>
 *
 * <p>Anything that does not parse as MPEG-2 packs and PES packets is copied
 * through from there on. Pure Java: the JDK harness runs the real class.
 */
final class ProgramStreams {

    private static final int PACK = 0xBA;
    private static final int SYSTEM_HEADER = 0xBB;
    private static final int PRIVATE_STREAM_1 = 0xBD;
    private static final int PROGRAM_END = 0xB9;
    private static final int AC3_FIRST = 0x80;
    private static final int AC3_LAST = 0x87;
    /** AC-3's substream header: the id, then frame count and pointer. */
    private static final int AC3_SUBSTREAM_HEADER = 4;
    private static final int MAX_PES_LENGTH = 0xFFFF;

    /** One packet of the output: raw bytes, or a PES whose payload may grow. */
    private static final class Packet {
        final byte[] raw;
        final int streamId;
        /** From the flags byte through the end of the header data. */
        final byte[] header;
        final ByteArrayOutputStream payload;

        Packet(byte[] raw) {
            this.raw = raw;
            this.streamId = -1;
            this.header = null;
            this.payload = null;
        }

        Packet(int streamId, byte[] header, byte[] d, int from, int to) {
            this.raw = null;
            this.streamId = streamId;
            this.header = header;
            this.payload = new ByteArrayOutputStream(Math.max(16, to - from));
            this.payload.write(d, from, to - from);
        }
    }

    private ProgramStreams() {
    }

    /**
     * The segment prepared as above; the bytes themselves when nothing changes.
     *
     * @param substream the AC-3 substream kept so far, 0 for none yet; [0] is
     *     updated with the one chosen
     */
    static byte[] prepare(byte[] d, int[] substream) {
        List<Packet> out = new ArrayList<>();
        Map<Integer, Packet> lastOf = new HashMap<>();
        boolean changed = false;
        int p = 0;
        while (p + 4 <= d.length) {
            if (d[p] != 0 || d[p + 1] != 0 || d[p + 2] != 1) {
                break;
            }
            int code = d[p + 3] & 0xFF;
            int size;
            if (code == PACK) {
                if (p + 14 > d.length || (d[p + 4] & 0xC0) != 0x40) {
                    break; // short, or an MPEG-1 pack: not this layout
                }
                size = 14 + (d[p + 13] & 0x07);
            } else if (code == PROGRAM_END) {
                size = 4;
            } else if (code < SYSTEM_HEADER || p + 6 > d.length) {
                break;
            } else {
                size = 6 + (((d[p + 4] & 0xFF) << 8) | (d[p + 5] & 0xFF));
            }
            if (p + size > d.length) {
                break;
            }
            boolean media = code == PRIVATE_STREAM_1 || (code >= 0xC0 && code <= 0xEF);
            if (!media || size < 9 || (d[p + 6] & 0xC0) != 0x80) {
                out.add(new Packet(copy(d, p, size)));
                p += size;
                continue;
            }
            int headerEnd = p + 9 + (d[p + 8] & 0xFF);
            if (headerEnd > p + size) {
                out.add(new Packet(copy(d, p, size)));
                p += size;
                continue;
            }
            int payloadStart = headerEnd;
            int streamKey = code;
            if (code == PRIVATE_STREAM_1 && headerEnd < p + size) {
                int id = d[headerEnd] & 0xFF;
                boolean ac3Sync = id == 0x0B && headerEnd + 1 < p + size
                        && (d[headerEnd + 1] & 0xFF) == 0x77;
                if (!ac3Sync) {
                    boolean ac3 = id >= AC3_FIRST && id <= AC3_LAST;
                    if (ac3 && substream[0] == 0) {
                        substream[0] = id;
                    }
                    changed = true;
                    if (!ac3 || id != substream[0] || headerEnd + AC3_SUBSTREAM_HEADER > p + size) {
                        p += size; // another substream: left out
                        continue;
                    }
                    payloadStart = headerEnd + AC3_SUBSTREAM_HEADER;
                }
            }
            boolean hasPts = (d[p + 7] & 0x80) != 0;
            Packet previous = lastOf.get(streamKey);
            int length = p + size - payloadStart;
            if (!hasPts && previous != null
                    && previous.header.length + previous.payload.size() + length <= MAX_PES_LENGTH) {
                // No timestamp: the previous packet's covers it.
                previous.payload.write(d, payloadStart, p + size - payloadStart);
                changed = true;
            } else {
                Packet packet = new Packet(code, copy(d, p + 6, headerEnd - (p + 6)), d, payloadStart, p + size);
                out.add(packet);
                lastOf.put(streamKey, packet);
            }
            p += size;
        }
        if (!changed) {
            return d;
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream(d.length);
        for (Packet k : out) {
            if (k.raw != null) {
                o.write(k.raw, 0, k.raw.length);
                continue;
            }
            int length = k.header.length + k.payload.size();
            o.write(0);
            o.write(0);
            o.write(1);
            o.write(k.streamId);
            o.write(length >>> 8);
            o.write(length);
            o.write(k.header, 0, k.header.length);
            byte[] payload = k.payload.toByteArray();
            o.write(payload, 0, payload.length);
        }
        o.write(d, p, d.length - p);
        return o.toByteArray();
    }

    private static byte[] copy(byte[] d, int from, int length) {
        byte[] b = new byte[length];
        System.arraycopy(d, from, b, 0, length);
        return b;
    }
}
