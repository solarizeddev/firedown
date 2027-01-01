package com.solarized.firedown.sabr;

/** The harness's SabrDownloader: only the sink Fmp4Muxer implements (the real one needs OkHttp protobuf and the pool). */
public final class SabrDownloader {
    public interface SegmentSink {
        void onSegment(boolean isAudio, boolean isInit, long durationMs, byte[] data);
    }

    private SabrDownloader() {}
}
