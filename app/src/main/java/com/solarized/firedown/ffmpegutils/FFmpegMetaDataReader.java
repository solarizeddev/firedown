package com.solarized.firedown.ffmpegutils;

import com.solarized.firedown.media.MediaInfo;
import com.solarized.firedown.media.MetadataFacts;
import com.solarized.firedown.media.MetadataReader;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.media.StreamInfo;
import android.text.TextUtils;
import android.util.Log;


import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.util.ArrayList;
import java.util.Map;

public class FFmpegMetaDataReader implements MetadataReader {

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

    private MediaInfo mFFmpegMetaData;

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
            mFFmpegMetaData = new MediaInfo();
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "FFmpegMetaDataReader init failed", e);
            throw new RuntimeException("Native init failed", e);
        }
    }

    // ========================================================================
    // Single-input entry points
    // ========================================================================

    public MediaInfo getStreamInfo(InputStream inputStream, String url, long length, boolean bitmap) throws IOException {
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

    public MediaInfo getStreamInfo(String uri, Map<String, String> headers, boolean bitmap) throws IOException {
        if (!SUPPORTED) {
            throw new IOException("ABI Not supported");
        }

        if (TextUtils.isEmpty(uri)) {
            Log.e(TAG, "Error extracting metaData Uri empty: " + uri);
            return null;
        }

        Map<String, String> dict = FFmpegOptions.build(headers, uri);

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
     * @return merged MediaInfo or null on error
     */
    public MediaInfo getStreamInfo(String[] urls, Map<String, String>[] headers, boolean bitmap) throws IOException {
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
                dicts[i] = FFmpegOptions.build(headers[i], urls[0]);
            }
        }

        if (extractMetadata(urls, dicts, bitmap) < 0) {
            Log.e(TAG, "Error extracting metaData multi URLs");
            return null;
        }

        return mFFmpegMetaData;
    }

    /**
     * Convenience overload: multi-URL with shared headers.
     */
    public MediaInfo getStreamInfo(String[] urls, Map<String, String> sharedHeaders, boolean bitmap) throws IOException {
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
     * @return merged MediaInfo or null on error
     */
    public MediaInfo getStreamInfo(InputStream[] inputStreams, String[] urls, long[] lengths, boolean bitmap) throws IOException {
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

    private void setStreamsInfo(StreamInfo[] streamInfo) {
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
        return MetadataFacts.mimeType(mFFmpegMetaData, contentType);
    }

    public ArrayList<StreamEntity> getStreams() {
        return MetadataFacts.streams(mFFmpegMetaData);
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
            MediaInfo meta = reader.getStreamInfo(path, null, false);
            if (meta == null) {
                return null;
            }
            ArrayList<StreamEntity> streams = reader.getStreams();
            if (streams == null) {
                return null;
            }
            for (StreamEntity stream : streams) {
                if (stream != null
                        && stream.getCodecType() == StreamInfo.CodecType.VIDEO.getValue()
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