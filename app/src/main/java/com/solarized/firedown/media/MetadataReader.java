package com.solarized.firedown.media;

import com.solarized.firedown.ffmpegutils.FFmpegMetaDataReader;
import androidx.annotation.Nullable;

import com.solarized.firedown.hls.Keyframe;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Map;

/**
 * A probe of a media file: FFmpeg's native one ({@link FFmpegMetaDataReader})
 * or the Java one ({@link JavaMetadataReader}). Both report the same facts in
 * FFmpeg's vocabulary ({@link MediaInfo}); {@link MetadataFacts} turns
 * them into a mime type and a quality list.
 *
 * <p>One probe per reader. {@link #stop()} may come from another thread and
 * makes a blocked probe return; {@link #release()} after the probe returned.
 */
public interface MetadataReader {

    /** A URL (with the capture's headers) or a path on the phone; null when it is not media. */
    MediaInfo getStreamInfo(String uri, Map<String, String> headers, boolean bitmap) throws IOException;

    /** Several URLs read as one (a video and its audio); null when they are not media. */
    MediaInfo getStreamInfo(String[] urls, Map<String, String> sharedHeaders, boolean bitmap) throws IOException;

    /** A file's bytes ({@code length} -1 when unknown); null when they are not media. */
    MediaInfo getStreamInfo(InputStream in, String name, long length, boolean bitmap) throws IOException;

    /** The probed file's quality list. */
    ArrayList<StreamEntity> getStreams();

    /** The probed file's mime type ({@code contentType}: what the server said). */
    String getMimeType(String contentType);

    /**
     * Before the probe: also hand over one video keyframe (a Captured tile's
     * picture), at most {@code maxBytes} of a segment. With
     * {@code extraReads} false only from the bytes the probe reads anyway (a
     * TS playlist's segment); true, it may also read for it alone (an fMP4
     * segment head, an MP4's sample tables). Only the Java reader can;
     * FFmpeg's ignores it.
     */
    default void wantKeyframe(int maxBytes, boolean extraReads) {
    }

    /** Whether the probe read bytes for the keyframe alone. */
    default boolean keyframeCostExtra() {
        return false;
    }

    /** Why no keyframe came when one was wanted, or null. */
    @Nullable
    default String keyframeMiss() {
        return null;
    }

    /** Whether this reader read the file itself with a keyframe wanted: its answer is final. */
    default boolean readKeyframe() {
        return false;
    }

    /** The keyframe the probe read, or null. */
    @Nullable
    default Keyframe keyframe() {
        return null;
    }

    void stop();

    void release();
}
