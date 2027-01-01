package com.solarized.firedown.ffmpegutils;

import android.util.Log;

import com.solarized.firedown.data.capture.CaptureFacts;
import com.solarized.firedown.utils.FileUriHelper;

import java.util.ArrayList;
import java.util.Locale;

/**
 * What the capture code makes of a probe's facts (FFmpegMetaData: format
 * name, streams, major brand): the file's mime type and its quality list.
 * One definition for every metadata reader, FFmpeg's and the Java one.
 */
public final class MetadataFacts {

    private static final String TAG = "MetadataFacts";

    /** "Pick the audio yourself" to the native downloader. */
    static final int UNKNOWN_STREAM = -1;

    private MetadataFacts() {}

    public static String mimeType(FFmpegMetaData meta, String contentType) {

        String formatName = meta.getFormatName();

        boolean hasVideo = hasVideoStream(meta.getFFmpegStreamInfo());

        Log.d(TAG, "getMimeType: " + " formatName: " + formatName);

        if (formatName.contains("mp4")) {
            // AVIF / HEIF still images live in an ISO BMFF container that
            // ffprobe reports under the mov,mp4,m4a,3gp,3g2,mj2 format
            // family with a single AV1 / HEVC video stream. Without the
            // major_brand check below we hand back image/avif-as-mp4 and
            // the download lands on disk as .mp4 with a video icon.
            String brand = meta.getMajorBrand();
            if (brand != null) {
                switch (brand) {
                    case "avif":
                    case "avis":
                        return FileUriHelper.MIMETYPE_AVIF;
                    case "heic":
                    case "heix":
                    case "heim":
                    case "heis":
                        return FileUriHelper.MIMETYPE_HEIC;
                    case "mif1":
                    case "msf1":
                        return FileUriHelper.MIMETYPE_HEIF;
                }
            }
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MP4;
            return FileUriHelper.MIMETYPE_MP4;
        } else if (formatName.contains("mp3"))
            return FileUriHelper.AUDIO_MP3;
        // Raw audio formats — FFmpeg's format probe reports the codec
        // name directly (no container) for ADTS AAC, FLAC, WAV, Opus.
        // Without these branches the chain falls through to the trailing
        // else and returns MIMETYPE_MP4, which then drives the download
        // strategy to write the file as .mp4 even though the bytes on
        // disk are raw AAC / FLAC / WAV — losing the correct extension
        // and breaking media-player association.
        else if (formatName.contains("aac"))
            return FileUriHelper.MIMETYPE_AUDIO_AAC;
        else if (formatName.contains("flac"))
            return FileUriHelper.MIMETYPE_AUDIO_FLAC;
        else if (formatName.contains("wav"))
            return FileUriHelper.MIMETYPE_AUDIO_WAV;
        else if (formatName.equals("matroska")) {
            // The Java probe names a Matroska file by its DocType; FFmpeg
            // names every one "matroska,webm", read as WebM below.
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MATROSKA;
            return FileUriHelper.MIMETYPE_MATROSKA;
        } else if (formatName.contains("webm")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_WEBM_AUDIO;
            return FileUriHelper.MIMETYPE_WEBM;
        } else if (formatName.contains("mpegts")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MP4;
            return FileUriHelper.MIMETYPE_MP4;
        } else if (formatName.contains("mpd") || formatName.equals("dash")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MP4;
            return FileUriHelper.MIMETYPE_MP4;
        } else if (formatName.contains("hls")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MP4;
            return FileUriHelper.MIMETYPE_MP4;
        } else if (formatName.contains("gif"))
            return FileUriHelper.MIMETYPE_GIF;
        else if (formatName.contains("png"))
            return FileUriHelper.MIMETYPE_PNG;
        else if (formatName.contains("webp"))
            return FileUriHelper.MIMETYPE_WEBP;
        // Before "jpeg": FFmpeg's and the Java probe's JPEG XL formats are
        // jpegxl_pipe and jpegxl_anim, which "jpeg" would take for a JPEG.
        else if (formatName.contains("jpegxl"))
            return FileUriHelper.MIMETYPE_JXL;
        else if (formatName.contains("jpeg"))
            return FileUriHelper.MIMETYPE_JPEG;
        else if (formatName.contains("bmp"))
            return FileUriHelper.MIMETYPE_BMP;
        else if (formatName.contains("tiff"))
            return FileUriHelper.MIMETYPE_TIFF;
        else if (formatName.contains("lrc"))
            return FileUriHelper.MIMETYPE_TXT;
        else if (formatName.contains("image")) {
            if (FileUriHelper.isSVG(contentType))
                return FileUriHelper.MIMETYPE_SVG;
            return FileUriHelper.MIMETYPE_JPEG;
        } else if (formatName.contains("ico"))
            return FileUriHelper.MIMETYPE_ICO;
        else if (formatName.contains("flv"))
            return FileUriHelper.MIMETYPE_X_FLV;
        else if (formatName.contains("srt"))
            return FileUriHelper.MIMETYPE_SRT;
        else if (formatName.contains("webvtt"))
            return FileUriHelper.MIMETYPE_VTT;
        else if (formatName.contains("svg_pipe"))
            return FileUriHelper.MIMETYPE_SVG;
        else if (formatName.contains("ogg")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_OGG;
            return FileUriHelper.MIMETYPE_VIDEO_OGG;
        } else {
            return FileUriHelper.MIMETYPE_MP4;
        }
    }

    public static ArrayList<FFmpegEntity> streams(FFmpegMetaData meta) {
        if (meta == null) {
            return null;
        }

        ArrayList<FFmpegEntity> arrayList = new ArrayList<>();

        FFmpegStreamInfo[] fFmpegStreamInfos = meta.getFFmpegStreamInfo();

        if (fFmpegStreamInfos != null) {
            int fileBitrate = singleFileBitrate(fFmpegStreamInfos);
            for (FFmpegStreamInfo info : fFmpegStreamInfos) {

                if (info == null)
                    continue;

                FFmpegStreamInfo.CodecType codecType = info.getMediaType();

                if (codecType == FFmpegStreamInfo.CodecType.VIDEO) {
                    FFmpegEntity FFmpegEntity = new FFmpegEntity();
                    int bitrate = info.getBitRate();
                    FFmpegEntity.setCodecType(FFmpegStreamInfo.CodecType.VIDEO.getValue());
                    if (info.getHeight() != 0 && info.getWidth() != 0) {
                        if (meta.isImage()) {
                            if (info.getCodecName() != null && info.getCodecName().contains("svg")) {
                                FFmpegEntity.setInfo(String.format(Locale.getDefault(), "%dx%d", info.getEncodedWidth(), info.getEncodedHeight()));
                            } else {
                                FFmpegEntity.setInfo(String.format(Locale.getDefault(), "%dx%d", info.getWidth(), info.getHeight()));
                            }
                        } else {
                            FFmpegEntity.setInfo(CaptureFacts.qualityLabel(info.getWidth(), info.getHeight()));
                        }
                    }
                    FFmpegEntity.setDimensions(info.getWidth(), info.getHeight());
                    FFmpegEntity.setVideoStreamNumber(info.getStreamNumber());
                    FFmpegEntity.setAudioStreamNumber(getRelatedAudioNumber(bitrate, fFmpegStreamInfos));
                    FFmpegEntity.setStreamDescription(info.getDisplayDescription());
                    FFmpegEntity.setVideoCodec(info.getCodecName());
                    // The RENDITION's bitrate (the size estimate's input — see
                    // FFmpegEntity.bitrate): a single-video file is downloaded
                    // whole, its audio included, so it counts every stream;
                    // with several videos (an HLS master) each counts its own.
                    FFmpegEntity.setBitrate(fileBitrate > 0 ? fileBitrate : bitrate);
                    FFmpegEntity.setAudioCodec(getRelatedAudioCodec(bitrate, fFmpegStreamInfos));
                    arrayList.add(FFmpegEntity);
                }
            }

            if (arrayList.isEmpty()) {

                for (FFmpegStreamInfo info : fFmpegStreamInfos) {

                    if (info == null)
                        continue;

                    FFmpegStreamInfo.CodecType codecType = info.getMediaType();

                    if (codecType == FFmpegStreamInfo.CodecType.AUDIO) {
                        FFmpegEntity FFmpegEntity = new FFmpegEntity();
                        FFmpegEntity.setInfo(FFmpegUtils.formatSampleRate(info.getSamplingRate()));
                        FFmpegEntity.setCodecType(FFmpegStreamInfo.CodecType.AUDIO.getValue());
                        FFmpegEntity.setAudioStreamNumber(info.getStreamNumber());
                        FFmpegEntity.setStreamDescription(info.getDisplayDescription());
                        FFmpegEntity.setAudioCodec(info.getCodecName());
                        FFmpegEntity.setBitrate(info.getBitRate());
                        arrayList.add(FFmpegEntity);
                    }
                }
            }
        }

        return arrayList;

    }

    static boolean hasVideoStream(FFmpegStreamInfo[] fFmpegStreamInfo) {
        for (FFmpegStreamInfo info : fFmpegStreamInfo) {

            if (info == null)
                continue;

            FFmpegStreamInfo.CodecType codecType = info.getMediaType();

            if (codecType == FFmpegStreamInfo.CodecType.VIDEO)
                return true;

        }
        return false;
    }

    static boolean hasAudioStream(FFmpegStreamInfo[] fFmpegStreamInfo) {
        for (FFmpegStreamInfo info : fFmpegStreamInfo) {

            if (info == null)
                continue;

            FFmpegStreamInfo.CodecType codecType = info.getMediaType();

            if (codecType == FFmpegStreamInfo.CodecType.AUDIO)
                return true;

        }
        return false;
    }

    /**
     * The summed bitrate of every stream when the input holds exactly one
     * video stream (a progressive file, downloaded byte for byte), else 0.
     * 0 too when the video's own bitrate is unknown: a sum without it would
     * be the audio's alone.
     */
    private static int singleFileBitrate(FFmpegStreamInfo[] infos) {
        int videos = 0;
        long videoBitrate = 0;
        long total = 0;
        for (FFmpegStreamInfo info : infos) {
            if (info == null) {
                continue;
            }
            if (info.getMediaType() == FFmpegStreamInfo.CodecType.VIDEO) {
                videos++;
                videoBitrate = Math.max(0, info.getBitRate());
            }
            total += Math.max(0, info.getBitRate());
        }
        if (videos != 1 || videoBitrate <= 0 || total > Integer.MAX_VALUE) {
            return 0;
        }
        return (int) total;
    }

    private static int getRelatedAudioNumber(int bitrate, FFmpegStreamInfo[] fFmpegStreamInfo) {
        // Pair the audio for a video stream by matching the video's bitrate. This
        // is only meaningful when the video carries a REAL (non-zero) bitrate: on
        // a muxed HLS master ffmpeg reports per-stream bit_rate=0 for every stream,
        // so the old unconditional `bitrate == info.getBitRate()` matched 0==0 and
        // returned the FIRST audio — pairing every quality with the lowest rung's
        // audio, which lives in a DIFFERENT variant program than the chosen video
        // (the unplayable-Periscope/X bug: two child playlists muxed at once).
        // When we can't pair reliably, return UNKNOWN_STREAM (-1 = "auto", the
        // FFmpegDownloader contract) and let the native downloader pick the audio
        // in the SAME AVProgram as the chosen video (av_find_best_stream with
        // related_stream), exactly as `ffmpeg -i master.m3u8 -c copy` does — rather
        // than emit a confidently-wrong index here.
        if (bitrate <= 0) {
            return UNKNOWN_STREAM;
        }
        for (FFmpegStreamInfo info : fFmpegStreamInfo) {

            if (info == null)
                continue;

            FFmpegStreamInfo.CodecType codecType = info.getMediaType();

            if (codecType == FFmpegStreamInfo.CodecType.AUDIO && bitrate == info.getBitRate())
                return info.getStreamNumber();

        }
        return UNKNOWN_STREAM;
    }

    /**
     * Add Codecs info.
     */
    private static String getRelatedAudioCodec(int bitrate, FFmpegStreamInfo[] fFmpegStreamInfo) {
        // Same bitrate-collapse guard as getRelatedAudioNumber: a zero video
        // bitrate (every stream on a muxed HLS master) would match the FIRST
        // audio's codec. Return null instead — VariantProcessor backfills the
        // audio codec from the probe of the actually-selected variant.
        if (bitrate <= 0) {
            return null;
        }
        for (FFmpegStreamInfo info : fFmpegStreamInfo) {
            if (info == null)
                continue;
            if (info.getMediaType() == FFmpegStreamInfo.CodecType.AUDIO && bitrate == info.getBitRate())
                return info.getCodecName();
        }
        return null;
    }

}
