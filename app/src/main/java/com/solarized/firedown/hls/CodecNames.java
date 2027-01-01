package com.solarized.firedown.hls;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;

import java.util.Locale;

/**
 * FFmpeg's codec name ({@code AVCodecDescriptor.name}) for a track Media3
 * read, the names the capture code and the quality picker were written
 * against ("h264", "aac", "opus"...).
 */
@OptIn(markerClass = UnstableApi.class)
public final class CodecNames {

    private CodecNames() {}

    /** FFmpeg's name for {@code format}'s codec, or "none" when there is no counterpart. */
    public static String of(Format format) {
        String mime = format.sampleMimeType;
        if (mime == null) {
            return "none";
        }
        if (MimeTypes.VIDEO_DOLBY_VISION.equals(mime)) {
            // FFmpeg names Dolby Vision by the codec underneath it.
            return dolbyVisionBase(format.codecs);
        }
        String name = of(mime, format.pcmEncoding);
        return name != null ? name : "none";
    }

    /** dvav/dva1: H.264; dav1: AV1; dvhe/dvh1 (and anything else): HEVC. */
    static String dolbyVisionBase(@Nullable String codecs) {
        if (codecs != null) {
            String c = codecs.toLowerCase(Locale.ROOT);
            if (c.startsWith("dvav") || c.startsWith("dva1")) {
                return "h264";
            }
            if (c.startsWith("dav1")) {
                return "av1";
            }
        }
        return "hevc";
    }

    @Nullable
    static String of(String mime, int pcmEncoding) {
        switch (mime) {
            case MimeTypes.VIDEO_H264: return "h264";
            case MimeTypes.VIDEO_H265:
            case MimeTypes.VIDEO_MV_HEVC: return "hevc";
            case MimeTypes.VIDEO_H266: return "vvc";
            case MimeTypes.VIDEO_AV1: return "av1";
            case MimeTypes.VIDEO_VP9: return "vp9";
            case MimeTypes.VIDEO_VP8: return "vp8";
            case MimeTypes.VIDEO_MP4V:
            case MimeTypes.VIDEO_DIVX: return "mpeg4";
            case MimeTypes.VIDEO_MP42: return "msmpeg4v2";
            case MimeTypes.VIDEO_MP43: return "msmpeg4v3";
            case MimeTypes.VIDEO_H263: return "h263";
            case MimeTypes.VIDEO_MPEG2: return "mpeg2video";
            case MimeTypes.VIDEO_MPEG: return "mpeg1video";
            case MimeTypes.VIDEO_VC1: return "vc1";
            case MimeTypes.VIDEO_MJPEG: return "mjpeg";
            case MimeTypes.VIDEO_APV: return "apv";
            case MimeTypes.AUDIO_AAC: return "aac";
            case MimeTypes.AUDIO_MPEG: return "mp3";
            case MimeTypes.AUDIO_MPEG_L2: return "mp2";
            case MimeTypes.AUDIO_MPEG_L1: return "mp1";
            case MimeTypes.AUDIO_OPUS: return "opus";
            case MimeTypes.AUDIO_VORBIS: return "vorbis";
            case MimeTypes.AUDIO_FLAC: return "flac";
            case MimeTypes.AUDIO_ALAC: return "alac";
            case MimeTypes.AUDIO_AC3: return "ac3";
            case MimeTypes.AUDIO_E_AC3:
            case MimeTypes.AUDIO_E_AC3_JOC: return "eac3";
            case MimeTypes.AUDIO_AC4: return "ac4";
            case MimeTypes.AUDIO_TRUEHD: return "truehd";
            case MimeTypes.AUDIO_DTS:
            case MimeTypes.AUDIO_DTS_HD:
            case MimeTypes.AUDIO_DTS_EXPRESS:
            case MimeTypes.AUDIO_DTS_X: return "dts";
            case MimeTypes.AUDIO_AMR_NB: return "amr_nb";
            case MimeTypes.AUDIO_AMR_WB: return "amr_wb";
            case MimeTypes.AUDIO_MPEGH_MHA1:
            case MimeTypes.AUDIO_MPEGH_MHM1: return "mpegh_3d_audio";
            case MimeTypes.AUDIO_ALAW: return "pcm_alaw";
            case MimeTypes.AUDIO_MLAW: return "pcm_mulaw";
            case MimeTypes.AUDIO_MSGSM: return "gsm_ms";
            case MimeTypes.AUDIO_IAMF: return "iamf";
            case MimeTypes.AUDIO_RAW: return pcm(pcmEncoding);
            case MimeTypes.TEXT_VTT:
            case MimeTypes.APPLICATION_MP4VTT: return "webvtt";
            case MimeTypes.APPLICATION_SUBRIP: return "subrip";
            case MimeTypes.TEXT_SSA: return "ass";
            case MimeTypes.APPLICATION_TX3G: return "mov_text";
            case MimeTypes.APPLICATION_TTML: return "ttml";
            case MimeTypes.APPLICATION_PGS: return "hdmv_pgs_subtitle";
            case MimeTypes.APPLICATION_DVBSUBS: return "dvb_subtitle";
            case MimeTypes.APPLICATION_VOBSUB: return "dvd_subtitle";
            case MimeTypes.APPLICATION_CEA608:
            case MimeTypes.APPLICATION_MP4CEA608: return "eia_608";
            case MimeTypes.IMAGE_JPEG: return "mjpeg";
            case MimeTypes.IMAGE_PNG: return "png";
            default: return null;
        }
    }

    private static String pcm(int encoding) {
        switch (encoding) {
            case C.ENCODING_PCM_8BIT: return "pcm_u8";
            case C.ENCODING_PCM_16BIT: return "pcm_s16le";
            case C.ENCODING_PCM_16BIT_BIG_ENDIAN: return "pcm_s16be";
            case C.ENCODING_PCM_24BIT: return "pcm_s24le";
            case C.ENCODING_PCM_24BIT_BIG_ENDIAN: return "pcm_s24be";
            case C.ENCODING_PCM_32BIT: return "pcm_s32le";
            case C.ENCODING_PCM_32BIT_BIG_ENDIAN: return "pcm_s32be";
            case C.ENCODING_PCM_FLOAT: return "pcm_f32le";
            case C.ENCODING_PCM_FLOAT_BIG_ENDIAN: return "pcm_f32be";
            case C.ENCODING_PCM_DOUBLE: return "pcm_f64le";
            case C.ENCODING_PCM_DOUBLE_BIG_ENDIAN: return "pcm_f64be";
            default: return "pcm_s16le";
        }
    }

    /** FFmpeg's media type for a Media3 track type. */
    static int mediaType(int trackType) {
        switch (trackType) {
            case C.TRACK_TYPE_AUDIO: return ProbeResult.AUDIO;
            case C.TRACK_TYPE_VIDEO: return ProbeResult.VIDEO;
            case C.TRACK_TYPE_TEXT: return ProbeResult.SUBTITLE;
            default: return 0;
        }
    }
}
