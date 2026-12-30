package com.solarized.firedown.hls;

/**
 * The stream is a shape the Java HLS path does not handle (a master
 * playlist, a live playlist, a DRM or SAMPLE-AES key, a codec the MP4 writer
 * does not take). Thrown before anything is committed, so the caller can hand
 * the download to FFmpeg instead.
 */
public final class HlsUnsupportedException extends Exception {
    public HlsUnsupportedException(String message) {
        super(message);
    }
}
