package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.MpegAudioUtil;

import java.util.Arrays;

/**
 * An MPEG-1 system stream (ISO/IEC 11172-1: the .mpg of the nineties, a
 * VideoCD's .dat), which Media3 does not read: its first packets say what it
 * holds, its first and last time stamps how long it is, and a stretch of it
 * gives an I picture. Nothing more: such a file is saved as it is served.
 */
@OptIn(markerClass = UnstableApi.class)
final class Mpeg1System {

    private static final int VIDEO = 0xE0;
    private static final int AUDIO = 0xC0;

    /** The one video and the one audio stream's bytes of a stretch, and the time stamps met. */
    private byte[] video = new byte[0];
    private int videoLength;
    private byte[] audio = new byte[0];
    private int audioLength;
    private int videoId;
    private int audioId;
    long firstUs = -1;
    long lastUs = -1;

    private Mpeg1System() {}

    static boolean sniff(byte[] head, int n) {
        return n > 16 && head[0] == 0 && head[1] == 0 && head[2] == 1 && (head[3] & 0xFF) == 0xBA
                && (head[4] & 0xF1) == 0x21;
    }

    /** The packets of a stretch of the file, from its first whole pack on. */
    static Mpeg1System of(byte[] d, int n) {
        Mpeg1System s = new Mpeg1System();
        int at = 0;
        while (at + 12 < n && !sniff(Arrays.copyOfRange(d, at, Math.min(n, at + 17)), 17)) {
            int next = IntraPicture.startCode(d, at + 1);
            if (next >= n) {
                return s;
            }
            at = next;
        }
        while (at + 6 < n) {
            if (d[at] != 0 || d[at + 1] != 0 || d[at + 2] != 1) {
                // Padding, or damage: on to the next start code.
                at = IntraPicture.startCode(d, at + 1);
                continue;
            }
            int id = d[at + 3] & 0xFF;
            if (id == 0xB9) {
                break;
            }
            if (id == 0xBA) {
                at += 12;
                continue;
            }
            if (id < 0xBB) {
                at += 4;
                continue;
            }
            int end = at + 6 + ((d[at + 4] & 0xFF) << 8 | d[at + 5] & 0xFF);
            if (end > n) {
                break;
            }
            if (id >= AUDIO && id < 0xF0) {
                s.packet(d, at + 6, end, id);
            }
            at = end;
        }
        return s;
    }

    /** ISO/IEC 11172-1 2.4.3.3: stuffing, the buffer's size, the time stamps, the payload. */
    private void packet(byte[] d, int at, int end, int id) {
        while (at < end && (d[at] & 0xFF) == 0xFF) {
            at++;
        }
        if (at + 2 < end && (d[at] & 0xC0) == 0x40) {
            at += 2;
        }
        int kind = at < end ? d[at] & 0xF0 : 0;
        if ((kind == 0x20 || kind == 0x30) && at + 5 <= end) {
            long pts = (long) (d[at] >> 1 & 7) << 30 | (d[at + 1] & 0xFF) << 22 | (d[at + 2] & 0xFE) << 14
                    | (d[at + 3] & 0xFF) << 7 | (d[at + 4] & 0xFE) >> 1;
            long us = pts * 100 / 9;
            firstUs = firstUs < 0 ? us : Math.min(firstUs, us);
            lastUs = Math.max(lastUs, us);
            at += kind == 0x20 ? 5 : 10;
        } else {
            at++;
        }
        if (at >= end) {
            return;
        }
        if (id >= VIDEO) {
            if (videoId == 0 || videoId == id) {
                videoId = id;
                video = appended(video, videoLength, d, at, end);
                videoLength += end - at;
            }
        } else if (audioId == 0 || audioId == id) {
            audioId = id;
            if (audioLength < 8 << 10) {
                audio = appended(audio, audioLength, d, at, end);
                audioLength += end - at;
            }
        }
    }

    private static byte[] appended(byte[] to, int length, byte[] d, int from, int end) {
        byte[] out = to.length >= length + end - from ? to : Arrays.copyOf(to, Math.max(length + end - from, 2 * length));
        System.arraycopy(d, from, out, length, end - from);
        return out;
    }

    /** The streams as FFmpeg names them. */
    void streams(ProbeResult res) {
        int header = sequence(0);
        if (header >= 0) {
            boolean two = (video[next(header + 4) + 3] & 0xFF) == 0xB5;
            ProbeResult.Stream v = new ProbeResult.Stream(ProbeResult.VIDEO, two ? "mpeg2video" : "mpeg1video");
            v.width = (video[header + 4] & 0xFF) << 4 | (video[header + 5] & 0xF0) >> 4;
            v.height = (video[header + 5] & 0x0F) << 8 | video[header + 6] & 0xFF;
            res.streams.add(v);
        }
        for (int i = 0; i + 4 <= audioLength; i++) {
            MpegAudioUtil.Header h = new MpegAudioUtil.Header();
            if (h.setForHeaderData((audio[i] & 0xFF) << 24 | (audio[i + 1] & 0xFF) << 16
                    | (audio[i + 2] & 0xFF) << 8 | audio[i + 3] & 0xFF)) {
                ProbeResult.Stream a = new ProbeResult.Stream(ProbeResult.AUDIO,
                        MimeTypes.AUDIO_MPEG_L1.equals(h.mimeType) ? "mp1"
                                : MimeTypes.AUDIO_MPEG_L2.equals(h.mimeType) ? "mp2" : "mp3");
                a.sampleRate = h.sampleRate;
                a.channels = h.channels;
                a.bitRate = h.bitrate;
                res.streams.add(a);
                return;
            }
        }
    }

    /** The next sequence header with its first 8 bytes here, or -1. */
    private int sequence(int from) {
        for (int i = next(from); i + 12 < videoLength; i = next(i + 4)) {
            if ((video[i + 3] & 0xFF) == 0xB3) {
                return i;
            }
        }
        return -1;
    }

    private int next(int from) {
        return Math.min(IntraPicture.startCode(video, from), Math.max(0, videoLength - 4));
    }

    /** The first I picture after a sequence header, that header in front; null when none is here whole. */
    @Nullable
    Keyframe keyframe(ProbeResult.Stream s) {
        int from = sequence(0);
        while (from >= 0) {
            int picture = -1;
            for (int i = next(from + 4); i + 6 < videoLength; i = next(i + 4)) {
                int code = video[i + 3] & 0xFF;
                if (code == 0xB3 || code == 0 && picture >= 0 || code == 0xB8 && picture >= 0) {
                    if (picture < 0) {
                        break;
                    }
                    Format f = new Format.Builder().setWidth(s.width).setHeight(s.height)
                            .setSampleMimeType("mpeg2video".equals(s.codecName) ? MimeTypes.VIDEO_MPEG2
                                    : MimeTypes.VIDEO_MPEG).build();
                    return new Keyframe(f, Arrays.copyOfRange(video, from, i), Math.max(0, firstUs));
                }
                if (code == 0) {
                    if ((video[i + 5] >> 3 & 7) != 1) {
                        break;
                    }
                    picture = i;
                }
            }
            from = sequence(from + 4);
        }
        return null;
    }
}
