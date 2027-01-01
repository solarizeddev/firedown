package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.CodecSpecificDataUtil;
import androidx.media3.container.NalUnitUtil;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * H.264 and H.265 whose parameter sets are in the stream, not in the sample
 * entry: avc3 / hev1 with an empty avcC / hvcC (BBC's live channels), whose
 * Format Media3 hands over with no initialization data, no size and no codec
 * string. The MP4 writer needs them for avc1 / hvc1 (the entry every player
 * takes; Apple's refuse hev1), so they are read from the samples: SPS and PPS,
 * VPS too for H.265, every one seen until all are in (they need not come with
 * the first keyframe). The frame size and the codec string come from the SPS,
 * as Media3's TS readers build them. The samples keep their in-band copies,
 * which avc1 / hvc1 allow.
 */
final class InbandParameterSets {

    private InbandParameterSets() {}

    /** The format names H.264 or H.265 and carries no parameter sets. */
    static boolean needed(Format f) {
        String mime = f.sampleMimeType;
        return (MimeTypes.VIDEO_H264.equals(mime) || MimeTypes.VIDEO_H265.equals(mime))
                && f.initializationData.isEmpty();
    }

    /** What the samples of one track brought so far. */
    static final class Collector {
        private final boolean hevc;
        private final List<byte[]> vps = new ArrayList<>();
        private final List<byte[]> sps = new ArrayList<>();
        private final List<byte[]> pps = new ArrayList<>();
        private final NalUnits units = new NalUnits();

        Collector(Format f) {
            hevc = MimeTypes.VIDEO_H265.equals(f.sampleMimeType);
        }

        /** Reads the parameter sets of an Annex B sample {@code d[from, to)}. */
        void add(byte[] d, int from, int to) {
            try {
                units.find(d, from, to);
            } catch (IllegalStateException e) {
                return;
            }
            for (int i = 0; i < units.count(); i++) {
                int at = units.start(i);
                int len = units.length(i);
                if (len < 2) {
                    continue;
                }
                byte[] nal = Arrays.copyOfRange(d, at, at + len);
                if (hevc) {
                    int type = (d[at] >> 1) & 0x3F;
                    if (type == 32) {
                        keep(vps, nal);
                    } else if (type == 33) {
                        keep(sps, nal);
                    } else if (type == 34) {
                        keep(pps, nal);
                    }
                } else {
                    int type = d[at] & 0x1F;
                    if (type == 7) {
                        keep(sps, nal);
                    } else if (type == 8) {
                        keep(pps, nal);
                    }
                }
            }
        }

        private static void keep(List<byte[]> into, byte[] nal) {
            for (byte[] b : into) {
                if (Arrays.equals(b, nal)) {
                    return;
                }
            }
            if (into.size() < 16) {
                into.add(nal);
            }
        }

        boolean complete() {
            return !sps.isEmpty() && !pps.isEmpty() && (!hevc || !vps.isEmpty());
        }

        /** {@code f} with the sets, its size and codec string; null while incomplete or unreadable. */
        @Nullable
        Format format(Format f) {
            if (!complete()) {
                return null;
            }
            try {
                return hevc ? hevcFormat(f) : avcFormat(f);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private Format avcFormat(Format f) {
            List<byte[]> init = new ArrayList<>();
            for (byte[] b : sps) {
                init.add(withStartCode(b));
            }
            for (byte[] b : pps) {
                init.add(withStartCode(b));
            }
            byte[] first = sps.get(0);
            NalUnitUtil.SpsData s = NalUnitUtil.parseSpsNalUnit(first, 0, first.length);
            return f.buildUpon()
                    .setCodecs(CodecSpecificDataUtil.buildAvcCodecString(
                            s.profileIdc, s.constraintsFlagsAndReservedZero2Bits, s.levelIdc))
                    .setWidth(s.width)
                    .setHeight(s.height)
                    .setPixelWidthHeightRatio(s.pixelWidthHeightRatio)
                    .setColorInfo(new ColorInfo.Builder()
                            .setColorSpace(s.colorSpace)
                            .setColorRange(s.colorRange)
                            .setColorTransfer(s.colorTransfer)
                            .setLumaBitdepth(s.bitDepthLumaMinus8 + 8)
                            .setChromaBitdepth(s.bitDepthChromaMinus8 + 8)
                            .build())
                    .setInitializationData(init)
                    .build();
        }

        private Format hevcFormat(Format f) {
            ByteArrayOutputStream csd = new ByteArrayOutputStream();
            for (List<byte[]> l : Arrays.asList(vps, sps, pps)) {
                for (byte[] b : l) {
                    byte[] w = withStartCode(b);
                    csd.write(w, 0, w.length);
                }
            }
            byte[] first = sps.get(0);
            NalUnitUtil.H265SpsData s = NalUnitUtil.parseH265SpsNalUnit(first, 0, first.length, null);
            String codecs = f.codecs;
            if (s.profileTierLevel != null) {
                codecs = CodecSpecificDataUtil.buildHevcCodecString(
                        s.profileTierLevel.generalProfileSpace,
                        s.profileTierLevel.generalTierFlag,
                        s.profileTierLevel.generalProfileIdc,
                        s.profileTierLevel.generalProfileCompatibilityFlags,
                        s.profileTierLevel.constraintBytes,
                        s.profileTierLevel.generalLevelIdc);
            }
            return f.buildUpon()
                    .setCodecs(codecs)
                    .setWidth(s.width)
                    .setHeight(s.height)
                    .setPixelWidthHeightRatio(s.pixelWidthHeightRatio)
                    .setColorInfo(new ColorInfo.Builder()
                            .setColorSpace(s.colorSpace)
                            .setColorRange(s.colorRange)
                            .setColorTransfer(s.colorTransfer)
                            .setLumaBitdepth(s.bitDepthLumaMinus8 + 8)
                            .setChromaBitdepth(s.bitDepthChromaMinus8 + 8)
                            .build())
                    .setMaxNumReorderSamples(s.maxNumReorderPics)
                    .setMaxSubLayers(s.maxSubLayersMinus1 + 1)
                    .setInitializationData(Collections.singletonList(csd.toByteArray()))
                    .build();
        }
    }

    private static byte[] withStartCode(byte[] nal) {
        byte[] out = new byte[nal.length + 4];
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }
}
