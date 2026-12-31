package com.solarized.firedown.hls;

/**
 * A stream this path does not download, thrown before anything is committed.
 * {@link Kind#NOT_HLS}: not an HLS playlist at all (a DASH manifest, a
 * progressive file, two files that are not MP4 or WebM), which the caller
 * hands to FFmpeg. Anything else is an error: an HLS stream nothing here can
 * read is one FFmpeg cannot read either.
 */
public class HlsUnsupportedException extends Exception {

    /** Why the stream is not downloaded. */
    public enum Kind {
        /** Not HLS: FFmpeg's input. */
        NOT_HLS,
        /** A key system's key (FairPlay, Widevine, PlayReady): DRM. */
        DRM,
        /** HLS in a shape or codec nothing here reads. */
        UNSUPPORTED
    }

    public final Kind kind;

    public HlsUnsupportedException(String message) {
        this(Kind.UNSUPPORTED, message);
    }

    public HlsUnsupportedException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public static HlsUnsupportedException notHls(String message) {
        return new HlsUnsupportedException(Kind.NOT_HLS, message);
    }

    public static HlsUnsupportedException drm(String message) {
        return new HlsUnsupportedException(Kind.DRM, message);
    }
}
