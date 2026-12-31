package com.solarized.firedown.hls;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The packets that make Media3's TS reader finish a stream's last video frame.
 *
 * <p>In {@code TsExtractor.MODE_HLS} the H.264/H.265 reader writes a frame
 * out only once the next access unit starts, and at the end of input it does
 * not (the end-of-input flush is skipped in HLS mode). For playback that loses
 * nothing: the next segment completes the frame. For a download the last
 * frame of every discontinuity sequence would be lost. So when a sequence
 * ends, the remuxer feeds one more TS packet per video PID: a PES with no
 * timestamp holding only an access unit delimiter. Its start completes the
 * pending frame; the delimiter itself is left pending and never written.
 * MODE_HLS does not check continuity counters, so the packet's counter is free.
 */
final class TsTail {

    static final int STREAM_TYPE_H264 = 0x1B;
    static final int STREAM_TYPE_H265 = 0x24;
    static final int STREAM_TYPE_MPEG1_VIDEO = 0x01;
    static final int STREAM_TYPE_MPEG2_VIDEO = 0x02;

    private static final byte[] AUD_H264 = {0, 0, 0, 1, 0x09, (byte) 0xF0};
    private static final byte[] AUD_H265 = {0, 0, 0, 1, 0x46, 0x01, 0x50};
    /** MPEG-1/2 video: a picture start code (H262Reader ends a frame on the next picture). */
    private static final byte[] PICTURE_MPEG = {0, 0, 1, 0x00, 0, 0};

    private TsTail() {}

    /** Video elementary PIDs (H.264, H.265, MPEG-1/2) of the first program, by stream type; empty if not found. */
    /** Whether {@link #packets} completes this stream type's last frame (the video types it knows). */
    static boolean closesStreamType(int streamType) {
        return streamType == STREAM_TYPE_H264 || streamType == STREAM_TYPE_H265
                || streamType == STREAM_TYPE_MPEG1_VIDEO || streamType == STREAM_TYPE_MPEG2_VIDEO;
    }

    static Map<Integer, Integer> videoPids(byte[] ts) {
        Map<Integer, Integer> out = new LinkedHashMap<>();
        int pmtPid = -1;
        for (int p = 0; p + 188 <= ts.length; p += 188) {
            if (ts[p] != 0x47) {
                return out;
            }
            int pid = ((ts[p + 1] & 0x1F) << 8) | (ts[p + 2] & 0xFF);
            boolean pusi = (ts[p + 1] & 0x40) != 0;
            if (!pusi) {
                continue;
            }
            int start = payloadStart(ts, p);
            if (start < 0) {
                continue;
            }
            int pointer = ts[start] & 0xFF;
            int t = start + 1 + pointer;
            if (t + 3 > p + 188) {
                continue;
            }
            if (pid == 0 && pmtPid < 0 && (ts[t] & 0xFF) == 0x00) {
                int sectionLength = ((ts[t + 1] & 0x0F) << 8) | (ts[t + 2] & 0xFF);
                int end = Math.min(t + 3 + sectionLength - 4, p + 188);
                for (int e = t + 8; e + 4 <= end; e += 4) {
                    int program = ((ts[e] & 0xFF) << 8) | (ts[e + 1] & 0xFF);
                    if (program != 0) {
                        pmtPid = ((ts[e + 2] & 0x1F) << 8) | (ts[e + 3] & 0xFF);
                        break;
                    }
                }
            } else if (pid == pmtPid && (ts[t] & 0xFF) == 0x02) {
                int sectionLength = ((ts[t + 1] & 0x0F) << 8) | (ts[t + 2] & 0xFF);
                int end = Math.min(t + 3 + sectionLength - 4, p + 188);
                if (t + 12 > end) {
                    return out;
                }
                int infoLength = ((ts[t + 10] & 0x0F) << 8) | (ts[t + 11] & 0xFF);
                int e = t + 12 + infoLength;
                while (e + 5 <= end) {
                    // SAMPLE-AES H.264 (0xDB) closes like clear H.264.
                    int type = SampleAes.clearStreamType(ts[e] & 0xFF);
                    int esPid = ((ts[e + 1] & 0x1F) << 8) | (ts[e + 2] & 0xFF);
                    int esInfo = ((ts[e + 3] & 0x0F) << 8) | (ts[e + 4] & 0xFF);
                    if (type == STREAM_TYPE_H264 || type == STREAM_TYPE_H265
                            || type == STREAM_TYPE_MPEG1_VIDEO || type == STREAM_TYPE_MPEG2_VIDEO) {
                        out.put(esPid, type);
                    }
                    e += 5 + esInfo;
                }
                return out;
            }
        }
        return out;
    }

    /** One closing packet per PID (see the class comment). */
    static byte[] packets(Map<Integer, Integer> videoPids) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<Integer, Integer> e : videoPids.entrySet()) {
            int type = e.getValue();
            byte[] aud = type == STREAM_TYPE_H265 ? AUD_H265
                    : type == STREAM_TYPE_H264 ? AUD_H264 : PICTURE_MPEG;
            out.write(packet(e.getKey(), aud), 0, 188);
        }
        return out.toByteArray();
    }

    private static byte[] packet(int pid, byte[] aud) {
        // PES: start code, stream id 0xE0, length 0 (unbounded), '10' marker,
        // no PTS/DTS, header data length 0, then the delimiter.
        byte[] pes = new byte[9 + aud.length];
        pes[2] = 1;
        pes[3] = (byte) 0xE0;
        pes[6] = (byte) 0x80;
        System.arraycopy(aud, 0, pes, 9, aud.length);
        byte[] p = new byte[188];
        p[0] = 0x47;
        p[1] = (byte) (0x40 | ((pid >> 8) & 0x1F));
        p[2] = (byte) (pid & 0xFF);
        p[3] = 0x30; // adaptation field + payload, counter 0
        int stuffing = 188 - 4 - 1 - pes.length; // adaptation field bytes after its length byte
        p[4] = (byte) stuffing;
        if (stuffing > 0) {
            p[5] = 0x00; // adaptation flags
            for (int i = 6; i < 5 + stuffing; i++) {
                p[i] = (byte) 0xFF;
            }
        }
        System.arraycopy(pes, 0, p, 5 + stuffing, pes.length);
        return p;
    }

    private static int payloadStart(byte[] ts, int p) {
        int afc = (ts[p + 3] >> 4) & 0x3;
        if ((afc & 0x1) == 0) {
            return -1;
        }
        int start = p + 4;
        if ((afc & 0x2) != 0) {
            start += 1 + (ts[p + 4] & 0xFF);
        }
        return start < p + 188 ? start : -1;
    }
}
