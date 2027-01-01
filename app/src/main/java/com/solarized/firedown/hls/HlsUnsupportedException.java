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
    /**
     * Samples encrypted with no key to read them: a download can never be
     * completed, so what was written before them is deleted, not kept as a
     * partial file (a live recording keeps what it recorded).
     */
    public final boolean encrypted;

    public HlsUnsupportedException(String message) {
        this(Kind.UNSUPPORTED, message);
    }

    public HlsUnsupportedException(Kind kind, String message) {
        this(kind, message, false);
    }

    private HlsUnsupportedException(Kind kind, String message, boolean encrypted) {
        super(message);
        this.kind = kind;
        this.encrypted = encrypted;
    }

    /** Encrypted samples with no key; DRM when a DRM system names them. */
    public static HlsUnsupportedException encrypted(boolean drm, String message) {
        return new HlsUnsupportedException(drm ? Kind.DRM : Kind.UNSUPPORTED, message, true);
    }

    public static HlsUnsupportedException notHls(String message) {
        return new HlsUnsupportedException(Kind.NOT_HLS, message);
    }

    public static HlsUnsupportedException drm(String message) {
        return new HlsUnsupportedException(Kind.DRM, message);
    }
}
