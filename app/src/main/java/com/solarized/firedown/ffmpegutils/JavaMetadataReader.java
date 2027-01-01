package com.solarized.firedown.ffmpegutils;

import android.util.Log;

import androidx.annotation.Nullable;

import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.data.di.NetworkModule;
import com.solarized.firedown.hls.Keyframe;
import com.solarized.firedown.hls.MediaProbe;
import com.solarized.firedown.hls.ProbeResult;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import okhttp3.OkHttpClient;

/**
 * The metadata probe without FFmpeg ({@link MediaProbe}), behind FFmpeg's
 * reader's surface: the facts land in an {@link FFmpegMetaData} in FFmpeg's
 * vocabulary, so everything after the probe reads them as it always did.
 *
 * <p>Two inputs go to FFmpeg's reader instead, whose download they are: a
 * DASH manifest, and a master playlist behind a URL the capture code did not
 * take for one (its stream numbers are FFmpeg's). Stream numbers are never
 * given here: the native downloader picks its own.
 */
public final class JavaMetadataReader implements MetadataReader {

    private static final String TAG = "JavaProbe";

    private final OkHttpClient client;
    @Nullable private MediaProbe probe;
    @Nullable private FFmpegMetaData meta;
    @Nullable private ProbeResult result;
    /** FFmpeg's reader, for a DASH manifest or an unannounced master. */
    @Nullable private FFmpegMetaDataReader delegate;
    /** Why the last probe failed: an IOException, or what crashed it (a bug, an OOM). */
    @Nullable private Throwable failure;
    private volatile boolean stopped;

    public JavaMetadataReader() {
        this(NetworkModule.requireClient());
    }

    public JavaMetadataReader(OkHttpClient client) {
        this.client = client;
    }

    @Override
    public FFmpegMetaData getStreamInfo(String uri, Map<String, String> headers, boolean bitmap) throws IOException {
        MediaProbe p = newProbe(headers);
        long t0 = System.currentTimeMillis();
        try {
            if (isPath(uri)) {
                String path = uri.startsWith("file://") ? uri.substring(7) : uri;
                // A RandomAccessFile, not a channel: a thread interrupt (a
                // Finish during a download's file check) closes a channel.
                try (RandomAccessFile f = new RandomAccessFile(path, "r")) {
                    result = p.probeFile(f);
                }
            } else {
                result = p.probeUrl(uri);
            }
        } catch (MediaProbe.DashException e) {
            return toFFmpeg(uri, headers, "DASH manifest");
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // Whatever goes wrong, the capture goes on without this probe.
            failure = e;
            log("failed " + e.getClass().getSimpleName() + " " + e.getMessage() + " " + uri);
            return null;
        }
        if (result != null && result.masterText != null) {
            return toFFmpeg(uri, headers, "master playlist");
        }
        log(describe(t0) + " " + uri);
        return facts();
    }

    @Override
    public FFmpegMetaData getStreamInfo(String[] urls, Map<String, String> sharedHeaders, boolean bitmap)
            throws IOException {
        if (urls.length == 1) {
            return getStreamInfo(urls[0], sharedHeaders, bitmap);
        }
        MediaProbe p = newProbe(sharedHeaders);
        long t0 = System.currentTimeMillis();
        try {
            result = p.probePair(urls[0], urls[1]);
        } catch (MediaProbe.DashException e) {
            delegate = new FFmpegMetaDataReader();
            return delegate.getStreamInfo(urls, sharedHeaders, bitmap);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            failure = e;
            log("pair failed " + e.getClass().getSimpleName() + " " + e.getMessage());
            return null;
        }
        log("pair " + describe(t0));
        return facts();
    }

    @Override
    public FFmpegMetaData getStreamInfo(InputStream in, String name, long length, boolean bitmap) throws IOException {
        if (!(in instanceof FileInputStream)) {
            return null;
        }
        MediaProbe p = newProbe(new HashMap<>());
        long t0 = System.currentTimeMillis();
        try {
            result = p.probeFile(((FileInputStream) in).getChannel());
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            failure = e;
            return null;
        }
        log(describe(t0) + " " + name);
        return facts();
    }

    @Override
    public ArrayList<FFmpegEntity> getStreams() {
        if (delegate != null) {
            return delegate.getStreams();
        }
        return MetadataFacts.streams(meta);
    }

    @Override
    public String getMimeType(String contentType) {
        if (delegate != null) {
            return delegate.getMimeType(contentType);
        }
        return MetadataFacts.mimeType(meta, contentType);
    }

    @Override
    public void stop() {
        stopped = true;
        MediaProbe p = probe;
        if (p != null) {
            p.stop();
        }
        FFmpegMetaDataReader d = delegate;
        if (d != null) {
            d.stop();
        }
    }

    @Override
    public void release() {
        if (delegate != null) {
            delegate.release();
            delegate = null;
        }
        meta = null;
    }

    /**
     * One video keyframe of {@code url} for a Captured tile's picture: a
     * media playlist's segment head (the segment 10 s in, the live edge) or a
     * file's keyframe near 3 s, reading at most {@code maxBytes} of a segment.
     * No key is fetched (a single-use key's second fetch is a decoy): an
     * AES-128 stream gets one only when its key is already in KeyCache.
     * Null when there is none, or anything failed.
     */
    @Nullable
    public Keyframe keyframe(String url, Map<String, String> headers, int maxBytes) {
        MediaProbe p = newProbe(headers);
        p.setPixelDecoder(null);
        p.setWantKeyframe(maxBytes);
        p.setFetchKeys(false);
        try {
            ProbeResult r = p.probeUrl(url);
            if (r == null) {
                log("keyframe: none, not media (" + p.stopReason() + ") " + url);
                return null;
            }
            log("keyframe: " + (r.keyframe != null ? r.keyframe : "none: " + r.keyframeMiss)
                    + " read=" + r.bytesRead + " requests=" + r.requests + " " + url);
            return r.keyframe;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            log("keyframe failed " + e.getClass().getSimpleName() + " " + url);
            return null;
        }
    }

    /** What the probe read (null when it was not media, or it failed). */
    @Nullable
    public ProbeResult result() {
        return result;
    }

    /** Why the probe failed, if a request did. */
    @Nullable
    public Throwable failure() {
        return failure;
    }

    /** The probe went to FFmpeg's reader (DASH, an unannounced master). */
    public boolean delegated() {
        return delegate != null;
    }

    /** Bytes a keyframe may cost when the capture wants one ({@link #wantKeyframe}); 0: none. */
    private int keyframeBytes;
    /** Whether the keyframe may cost reads of its own. */
    private boolean keyframeExtraReads;

    @Override
    public void wantKeyframe(int maxBytes, boolean extraReads) {
        keyframeBytes = maxBytes;
        keyframeExtraReads = extraReads;
    }

    @Override
    public boolean keyframeCostExtra() {
        // The probe's own flag: a read for the frame alone counts even when
        // the probe failed after it.
        MediaProbe p = probe;
        return p != null && p.keyframeExtraSpent();
    }

    @Nullable
    @Override
    public String keyframeMiss() {
        ProbeResult r = result;
        if (delegate != null) {
            return "read by FFmpeg";
        }
        return r != null ? r.keyframeMiss : "not media";
    }

    @Override
    public boolean readKeyframe() {
        return keyframeBytes > 0 && delegate == null && result != null;
    }

    @Nullable
    @Override
    public Keyframe keyframe() {
        ProbeResult r = result;
        return delegate == null && r != null ? r.keyframe : null;
    }

    private MediaProbe newProbe(Map<String, String> headers) {
        MediaProbe p = new MediaProbe(client, headers != null ? headers : new HashMap<>());
        p.setPixelDecoder(new BitmapPixels());
        if (keyframeBytes > 0) {
            // The capture's own probe: its facts may fetch a key (as FFmpeg
            // would), and the keyframe comes from the same bytes.
            p.setWantKeyframe(keyframeBytes);
            p.setKeyframeExtraReads(keyframeExtraReads);
        }
        probe = p;
        if (stopped) {
            p.stop();
        }
        return p;
    }

    private FFmpegMetaData toFFmpeg(String uri, Map<String, String> headers, String why) throws IOException {
        log("to FFmpeg: " + why + " " + uri);
        delegate = new FFmpegMetaDataReader();
        if (stopped) {
            delegate.stop();
        }
        return delegate.getStreamInfo(uri, headers, false);
    }

    /** The probe's result as FFmpeg's reader would have reported it; null when not media. */
    @Nullable
    private FFmpegMetaData facts() {
        ProbeResult r = result;
        if (r == null || r.streams.isEmpty()) {
            return null;
        }
        meta = toMetaData(r);
        return meta;
    }

    /** The native reader's callbacks, from a probe result. */
    static FFmpegMetaData toMetaData(ProbeResult r) {
        FFmpegMetaData m = new FFmpegMetaData();
        m.setInputFormatName(r.formatName);
        m.setDuration(r.live ? 0 : r.durationUs);
        m.setPHash(r.pHash);
        Map<String, String> metadata = new HashMap<>();
        if (r.majorBrand != null) {
            metadata.put("major_brand", r.majorBrand);
        }
        m.setMetaData(metadata);
        FFmpegStreamInfo[] infos = new FFmpegStreamInfo[r.streams.size()];
        for (int i = 0; i < infos.length; i++) {
            ProbeResult.Stream s = r.streams.get(i);
            FFmpegStreamInfo info = new FFmpegStreamInfo();
            info.setMediaType(mediaType(s.type));
            info.setCodecName(s.codecName);
            info.setWidth(s.width);
            info.setHeight(s.height);
            info.setEncodedWidth(s.width);
            info.setEncodedHeight(s.height);
            info.setSamplingRate(s.sampleRate);
            info.setBitRate(s.bitRate);
            // "Pick it yourself" to the native downloader: these are not FFmpeg's indices.
            info.setStreamNumber(MetadataFacts.UNKNOWN_STREAM);
            if (s.language != null) {
                Map<String, String> tags = new HashMap<>();
                tags.put("language", s.language);
                info.setMetadata(tags);
            }
            infos[i] = info;
        }
        m.setStreamsInfo(infos);
        return m;
    }

    private static FFmpegStreamInfo.CodecType mediaType(int type) {
        switch (type) {
            case ProbeResult.AUDIO: return FFmpegStreamInfo.CodecType.AUDIO;
            case ProbeResult.VIDEO: return FFmpegStreamInfo.CodecType.VIDEO;
            case ProbeResult.SUBTITLE: return FFmpegStreamInfo.CodecType.SUBTITLE;
            case ProbeResult.ATTACHMENT: return FFmpegStreamInfo.CodecType.ATTACHMENT;
            default: return FFmpegStreamInfo.CodecType.UNKNOWN;
        }
    }

    private String describe(long t0) {
        ProbeResult r = result;
        MediaProbe p = probe;
        long ms = System.currentTimeMillis() - t0;
        if (r == null) {
            return "not media (" + (p != null ? p.stopReason() : "") + ") " + ms + "ms";
        }
        String frame = "";
        if (keyframeBytes > 0) {
            frame = " frame=" + (r.keyframe != null ? r.keyframe + (r.keyframeExtra ? " (own read)" : " (free)")
                    : "none: " + r.keyframeMiss);
        }
        return r + " read=" + r.bytesRead + " requests=" + r.requests + " stop="
                + (p != null ? p.stopReason() : "") + frame + " " + ms + "ms";
    }

    private static boolean isPath(String uri) {
        return uri.startsWith("/") || uri.startsWith("file://");
    }

    private static void log(String m) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, m);
        }
    }
}
