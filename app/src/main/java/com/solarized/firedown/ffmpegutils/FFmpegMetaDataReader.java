package com.solarized.firedown.ffmpegutils;

import android.text.TextUtils;
import android.util.Log;

import com.solarized.firedown.data.capture.CaptureFacts;
import com.solarized.firedown.utils.FileUriHelper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;

public class FFmpegMetaDataReader {

    private static final String TAG = FFmpegMetaDataReader.class.getSimpleName();

    private long mNativeMetadataReader;

    /**
     * Multi-stream support: up to MAX_METADATA_STREAMS (3) input channels.
     * Index 0 is always the primary. For single-input calls only index 0 is used.
     */
    private static final int MAX_METADATA_STREAMS = 3;

    private final ReadableByteChannel[] mInputChannels = new ReadableByteChannel[MAX_METADATA_STREAMS];

    private final InputStream[] mInputStreams = new InputStream[MAX_METADATA_STREAMS];

    private final long[] mStreamLengths = new long[MAX_METADATA_STREAMS];

    private final long[] mLastReadEndPositions = new long[MAX_METADATA_STREAMS];

    private FFmpegMetaData mFFmpegMetaData;

    private static final int UNKNOWN_STREAM = -1;

    private static final boolean SUPPORTED = FFmpegLoader.ensureLoaded();

    public FFmpegMetaDataReader() {
        if (!SUPPORTED) {
            Log.w(TAG, "Native libraries not available");
            return;
        }
        try {
            int result = initMetadataReader();
            if (result < 0) {
                throw new RuntimeException("initMetadataReader failed with: " + result);
            }
            mFFmpegMetaData = new FFmpegMetaData();
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "FFmpegMetaDataReader init failed", e);
            throw new RuntimeException("Native init failed", e);
        }
    }

    // ========================================================================
    // Single-input entry points
    // ========================================================================

    public FFmpegMetaData getStreamInfo(InputStream inputStream, String url, long length, boolean bitmap) throws IOException {
        if (!SUPPORTED) {
            throw new IOException("ABI Not supported");
        }

        if (inputStream == null) {
            Log.e(TAG, "Error extracting metaData InputStream null");
            return null;
        }

        clearStreamState();
        mStreamLengths[0] = length;
        mInputStreams[0] = inputStream;
        mInputChannels[0] = Channels.newChannel(inputStream);

        if (extractMetadataInputStream(new InputStream[]{inputStream}, new String[]{url}, bitmap) < 0) {
            Log.e(TAG, "Error extracting metaData InputStream: " + inputStream);
            return null;
        }

        return mFFmpegMetaData;
    }

    public FFmpegMetaData getStreamInfo(String uri, Map<String, String> headers, boolean bitmap) throws IOException {
        if (!SUPPORTED) {
            throw new IOException("ABI Not supported");
        }

        if (TextUtils.isEmpty(uri)) {
            Log.e(TAG, "Error extracting metaData Uri empty: " + uri);
            return null;
        }

        Map<String, String> dict = FFmpegUtils.buildFFmpegOptions(headers, uri);

        @SuppressWarnings("unchecked")
        Map<String, String>[] dicts = new Map[]{dict};

        if (extractMetadata(new String[]{uri}, dicts, bitmap) < 0) {
            Log.e(TAG, "Error extracting metaData Uri: " + uri);
            return null;
        }

        return mFFmpegMetaData;
    }

    // ========================================================================
    // Multi-input entry points
    // ========================================================================

    /**
     * Read metadata from multiple URL inputs and merge their streams.
     * For example: one video-only MP4 URL + one audio-only MP4 URL.
     *
     * @param urls     array of URLs (max 3)
     * @param headers  per-URL headers (nullable entries ok, array length must match urls)
     * @param bitmap   whether to extract a thumbnail
     * @return merged FFmpegMetaData or null on error
     */
    public FFmpegMetaData getStreamInfo(String[] urls, Map<String, String>[] headers, boolean bitmap) throws IOException {
        if (!SUPPORTED) {
            throw new IOException("ABI Not supported");
        }

        if (urls == null || urls.length == 0) {
            Log.e(TAG, "Error extracting metaData: no URLs provided");
            return null;
        }

        if (urls.length > MAX_METADATA_STREAMS) {
            Log.e(TAG, "Error: too many inputs (" + urls.length + "), max " + MAX_METADATA_STREAMS);
            return null;
        }

        @SuppressWarnings("unchecked")
        Map<String, String>[] dicts = new Map[urls.length];

        for (int i = 0; i < urls.length; i++) {
            if (headers != null && i < headers.length && headers[i] != null) {
                dicts[i] = FFmpegUtils.buildFFmpegOptions(headers[i], urls[0]);
            }
        }

        if (extractMetadata(urls, dicts, bitmap) < 0) {
            Log.e(TAG, "Error extracting metaData multi URLs");
            return null;
        }

        return mFFmpegMetaData;
    }

    /**
     * Add Codecs info.
     */
    private String getRelatedAudioCodec(int bitrate, FFmpegStreamInfo[] fFmpegStreamInfo) {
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

    /**
     * Convenience overload: multi-URL with shared headers.
     */
    public FFmpegMetaData getStreamInfo(String[] urls, Map<String, String> sharedHeaders, boolean bitmap) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, String>[] perUrlHeaders = new Map[urls.length];
        for (int i = 0; i < urls.length; i++) {
            perUrlHeaders[i] = sharedHeaders;
        }
        return getStreamInfo(urls, perUrlHeaders, bitmap);
    }

    /**
     * Read metadata from multiple InputStream inputs and merge their streams.
     *
     * @param inputStreams  array of InputStreams (max 3)
     * @param urls         per-stream filenames/URLs for format probing
     * @param lengths      per-stream content lengths (use -1 if unknown)
     * @param bitmap       whether to extract a thumbnail
     * @return merged FFmpegMetaData or null on error
     */
    public FFmpegMetaData getStreamInfo(InputStream[] inputStreams, String[] urls, long[] lengths, boolean bitmap) throws IOException {
        if (!SUPPORTED) {
            throw new IOException("ABI Not supported");
        }

        if (inputStreams == null || inputStreams.length == 0) {
            Log.e(TAG, "Error extracting metaData: no InputStreams provided");
            return null;
        }

        if (inputStreams.length > MAX_METADATA_STREAMS) {
            Log.e(TAG, "Error: too many inputs (" + inputStreams.length + "), max " + MAX_METADATA_STREAMS);
            return null;
        }

        if (urls == null || urls.length != inputStreams.length) {
            Log.e(TAG, "Error: urls array must match inputStreams length");
            return null;
        }

        clearStreamState();

        for (int i = 0; i < inputStreams.length; i++) {
            if (inputStreams[i] == null) {
                Log.e(TAG, "Error: InputStream[" + i + "] is null");
                return null;
            }
            mInputStreams[i] = inputStreams[i];
            mInputChannels[i] = Channels.newChannel(inputStreams[i]);
            mStreamLengths[i] = (lengths != null && i < lengths.length) ? lengths[i] : -1;
            mLastReadEndPositions[i] = 0;
        }

        if (extractMetadataInputStream(inputStreams, urls, bitmap) < 0) {
            Log.e(TAG, "Error extracting metaData multi InputStreams");
            return null;
        }

        return mFFmpegMetaData;
    }


    // ========================================================================
    // Lifecycle
    // ========================================================================

    public void release() {
        if (!SUPPORTED) {
            Log.w(TAG, "dealloc system NOT SUPPORTED");
            return;
        }
        for (int i = 0; i < MAX_METADATA_STREAMS; i++) {
            try {
                if (mInputStreams[i] != null) {
                    mInputStreams[i].close();
                    mInputStreams[i] = null;
                }
            } catch (IOException e) {
                Log.e(TAG, "release stream " + i, e);
            }
            mInputChannels[i] = null;
        }
        mFFmpegMetaData.release();
        mFFmpegMetaData = null;
        deallocMetadataReader();
    }


    public void stop() {
        if (!SUPPORTED) {
            Log.w(TAG, "dealloc system NOT SUPPORTED");
            return;
        }
        stopMetadataReader();
    }

    // ========================================================================
    // Callbacks from native code
    // ========================================================================

    private void setDuration(long duration) {
        mFFmpegMetaData.setDuration(duration);
    }

    /** Content-dedup perceptual hash of the image's first frame (0 = none).
     *  Called from native code after metadata is reported. */
    private void setPerceptualHash(long pHash) {
        mFFmpegMetaData.setPHash(pHash);
    }

    private void bitmapRender() {
        mFFmpegMetaData.bitmapRender();
    }

    private void bitmapError() {
        mFFmpegMetaData.bitmapError();
    }

    private ByteBuffer bitmapInit(int size, int width, int height) {
        if (width <= 0 || height <= 0)
            return null;
        return mFFmpegMetaData.bitmapInit(size, width, height);
    }

    private void setStreamsInfo(FFmpegStreamInfo[] streamInfo) {
        mFFmpegMetaData.setStreamsInfo(streamInfo);
    }

    /**
     * Called from native code with the stream index so we route to the correct InputStream.
     * Signature: (IJI)J — seekInputStream(int streamIndex, long seekPos, int whence)
     */
    private long seekInputStream(int streamIndex, long seekPos, int whence) {
        try {
            InputStream is = mInputStreams[streamIndex];

            if (is == null)
                return FFmpegConstants.FFMPEG_AVERROR_EOF;

            // Handle FFmpeg's size request
            if (whence == FFmpegConstants.AVSEEK_SIZE) {
                return mStreamLengths[streamIndex];
            }

            if (whence == FFmpegConstants.SEEK_SET) {
                if (seekPos < mLastReadEndPositions[streamIndex]) {
                    is.reset();
                    mLastReadEndPositions[streamIndex] = 0;
                }
                long toSkip = seekPos - mLastReadEndPositions[streamIndex];
                mLastReadEndPositions[streamIndex] += skipFully(is, toSkip);
            } else if (whence == FFmpegConstants.SEEK_CUR) {
                mLastReadEndPositions[streamIndex] += skipFully(is, seekPos);
            }

            return mLastReadEndPositions[streamIndex];
        } catch (IOException e) {
            Log.e(TAG, "seekInputStream[" + streamIndex + "]", e);
            return FFmpegConstants.FFMPEG_AVERROR_EOF;
        }
    }

    /**
     * InputStream.skip is allowed to skip fewer bytes than requested even when
     * not at EOF. FFmpeg expects the seek target to actually be reached, so we
     * loop until we've skipped the full amount or skip() returns 0 (which
     * effectively means EOF — InputStream.skip's contract). For non-positive
     * input, returns 0 to match skip()'s contract that negative skip is a no-op.
     */
    private static long skipFully(InputStream is, long n) throws IOException {
        if (n <= 0)
            return 0;
        long remaining = n;
        while (remaining > 0) {
            long skipped = is.skip(remaining);
            if (skipped <= 0)
                break;
            remaining -= skipped;
        }
        return n - remaining;
    }

    /**
     * Called from native code with the stream index so we route to the correct InputStream.
     * Signature: (ILjava/nio/ByteBuffer;I)I — readInputStream(int streamIndex, ByteBuffer buffer, int length)
     */
    private int readInputStream(int streamIndex, ByteBuffer buffer, int length) {
        try {
            ReadableByteChannel channel = mInputChannels[streamIndex];

            if (channel != null) {
                buffer.clear();
                buffer.limit(Math.min(length, buffer.capacity()));

                int bytesRead = channel.read(buffer);

                if (bytesRead > 0) {
                    mLastReadEndPositions[streamIndex] += bytesRead;
                    return bytesRead;
                }
                return bytesRead; // -1 for EOF
            }
        } catch (IOException e) {
            Log.e(TAG, "readInputStream[" + streamIndex + "] error", e);
        }
        return FFmpegConstants.FFMPEG_AVERROR_EOF;
    }

    // ========================================================================
    // Format/stream analysis helpers
    // ========================================================================

    public String getMimeType(String contentType) {

        String mFormatName = mFFmpegMetaData.getFormatName();

        boolean hasVideo = hasVideoStream(mFFmpegMetaData.getFFmpegStreamInfo());

        Log.d(TAG, "getMimeType: " + " mFormatName: " + mFormatName);

        if (mFormatName.contains("mp4")) {
            // AVIF / HEIF still images live in an ISO BMFF container that
            // ffprobe reports under the mov,mp4,m4a,3gp,3g2,mj2 format
            // family with a single AV1 / HEVC video stream. Without the
            // major_brand check below we hand back image/avif-as-mp4 and
            // the download lands on disk as .mp4 with a video icon.
            String brand = mFFmpegMetaData.getMajorBrand();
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
        } else if (mFormatName.contains("mp3"))
            return FileUriHelper.AUDIO_MP3;
        // Raw audio formats — FFmpeg's format probe reports the codec
        // name directly (no container) for ADTS AAC, FLAC, WAV, Opus.
        // Without these branches the chain falls through to the trailing
        // else and returns MIMETYPE_MP4, which then drives the download
        // strategy to write the file as .mp4 even though the bytes on
        // disk are raw AAC / FLAC / WAV — losing the correct extension
        // and breaking media-player association.
        else if (mFormatName.contains("aac"))
            return FileUriHelper.MIMETYPE_AUDIO_AAC;
        else if (mFormatName.contains("flac"))
            return FileUriHelper.MIMETYPE_AUDIO_FLAC;
        else if (mFormatName.contains("wav"))
            return FileUriHelper.MIMETYPE_AUDIO_WAV;
        else if (mFormatName.contains("webm")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_WEBM_AUDIO;
            return FileUriHelper.MIMETYPE_WEBM;
        } else if (mFormatName.contains("mpegts")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MP4;
            return FileUriHelper.MIMETYPE_MP4;
        } else if (mFormatName.contains("mpd")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MP4;
            return FileUriHelper.MIMETYPE_MP4;
        } else if (mFormatName.contains("hls")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_MP4;
            return FileUriHelper.MIMETYPE_MP4;
        } else if (mFormatName.contains("gif"))
            return FileUriHelper.MIMETYPE_GIF;
        else if (mFormatName.contains("png"))
            return FileUriHelper.MIMETYPE_PNG;
        else if (mFormatName.contains("webp"))
            return FileUriHelper.MIMETYPE_WEBP;
        else if (mFormatName.contains("jpeg"))
            return FileUriHelper.MIMETYPE_JPEG;
        else if (mFormatName.contains("lrc"))
            return FileUriHelper.MIMETYPE_TXT;
        else if (mFormatName.contains("image")) {
            if (FileUriHelper.isSVG(contentType))
                return FileUriHelper.MIMETYPE_SVG;
            return FileUriHelper.MIMETYPE_JPEG;
        } else if (mFormatName.contains("ico"))
            return FileUriHelper.MIMETYPE_ICO;
        else if (mFormatName.contains("flv"))
            return FileUriHelper.MIMETYPE_X_FLV;
        else if (mFormatName.contains("srt"))
            return FileUriHelper.MIMETYPE_SRT;
        else if (mFormatName.contains("webvtt"))
            return FileUriHelper.MIMETYPE_VTT;
        else if (mFormatName.contains("svg_pipe"))
            return FileUriHelper.MIMETYPE_SVG;
        else if (mFormatName.contains("ogg")) {
            if (!hasVideo)
                return FileUriHelper.MIMETYPE_AUDIO_OGG;
            return FileUriHelper.MIMETYPE_VIDEO_OGG;
        } else {
            return FileUriHelper.MIMETYPE_MP4;
        }
    }

    public ArrayList<FFmpegEntity> getStreams() {
        if (mFFmpegMetaData == null) {
            return null;
        }

        ArrayList<FFmpegEntity> arrayList = new ArrayList<>();

        FFmpegStreamInfo[] fFmpegStreamInfos = mFFmpegMetaData.getFFmpegStreamInfo();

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
                        if (mFFmpegMetaData.isImage()) {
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

    /**
     * Probe a finished local file and return its image resolution as "WxH"
     * (the format the parser/getStreams path uses for images), or null if it
     * can't be determined. Self-contained — opens, reads, and releases its own
     * reader. Used by tasks that create an image entity outside the normal
     * DownloadTask flow (saved frames, made GIFs) and so don't get its
     * metadata backfill.
     */
    public static String probeImageResolution(String path) {
        if (TextUtils.isEmpty(path)) {
            return null;
        }
        FFmpegMetaDataReader reader = new FFmpegMetaDataReader();
        try {
            FFmpegMetaData meta = reader.getStreamInfo(path, null, false);
            if (meta == null) {
                return null;
            }
            ArrayList<FFmpegEntity> streams = reader.getStreams();
            if (streams == null) {
                return null;
            }
            for (FFmpegEntity stream : streams) {
                if (stream != null
                        && stream.getCodecType() == FFmpegStreamInfo.CodecType.VIDEO.getValue()
                        && !TextUtils.isEmpty(stream.getInfo())) {
                    return stream.getInfo();
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            reader.stop();
            reader.release();
        }
    }


    private boolean hasVideoStream(FFmpegStreamInfo[] fFmpegStreamInfo) {
        for (FFmpegStreamInfo info : fFmpegStreamInfo) {

            if (info == null)
                continue;

            FFmpegStreamInfo.CodecType codecType = info.getMediaType();

            if (codecType == FFmpegStreamInfo.CodecType.VIDEO)
                return true;

        }
        return false;
    }

    private boolean hasAudioStream(FFmpegStreamInfo[] fFmpegStreamInfo) {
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

    private int getRelatedAudioNumber(int bitrate, FFmpegStreamInfo[] fFmpegStreamInfo) {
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

    private void setInputFormatName(String formatName) {
        Log.d(TAG, "setInputFormatName: " + formatName);
        mFFmpegMetaData.setInputFormatName(formatName);
    }

    private void setMetaData(Map<String, String> data) {
        mFFmpegMetaData.setMetaData(data);
    }

    // ========================================================================
    // Internal helpers
    // ========================================================================

    private void clearStreamState() {
        for (int i = 0; i < MAX_METADATA_STREAMS; i++) {
            mInputChannels[i] = null;
            mInputStreams[i] = null;
            mStreamLengths[i] = 0;
            mLastReadEndPositions[i] = 0;
        }
    }

    // ========================================================================
    // Native methods
    // ========================================================================

    /**
     * Extract metadata from one or more URLs.
     * For single-input, pass a length-1 array.
     */
    private native int extractMetadata(String[] urls, Map<String, String>[] dictionaries, boolean bitmap);

    /**
     * Extract metadata from one or more InputStreams.
     * For single-input, pass a length-1 array.
     */
    private native int extractMetadataInputStream(InputStream[] streams, String[] filenames, boolean bitmap);

    private native int initMetadataReader();

    private native void deallocMetadataReader();

    private native void stopMetadataReader();

}