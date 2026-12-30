package com.solarized.firedown;

import com.bumptech.glide.load.Option;
import com.bumptech.glide.load.Options;
import com.solarized.firedown.utils.FileUriHelper;

public class GlideRequestOptions {

    public static final Option<String> MIMETYPE = Option.memory("mimetype", FileUriHelper.MIMETYPE_BINARY_OCTET);

    public static final Option<String> FILEPATH = Option.memory("filepath", "");

    public static final Option<Long> LENGTH = Option.memory("long", 0L);

    public static final Option<Long> FRAME = Option.memory("frame", 0L);

    public static final Option<String> HEADERS = Option.memory("headers", "");

    public static final Option<String> KEY = Option.memory("key", "");

    /** The native thumbnailer's "auto" position: a few seconds in (past the
     *  usual black opening frame), the head when that fails. */
    public static final long AUTO_POSITION = -1L;

    /**
     * The position (µs) an FFmpeg Glide decoder asks the native thumbnailer
     * for: {@link #FRAME} when set (the list's frame — the black-skip offset
     * or a Regenerate position), else {@link #LENGTH} when set (the Media /
     * Image viewers), else {@link #AUTO_POSITION}.
     *
     * <p>Both options default to {@code 0}, so {@code options.get} is never
     * null: the decoders used to test {@code length == null → -1}, which never
     * ran, and every request without LENGTH (the Captured sheet's frame grabs,
     * the list's Uri fallback) decoded position 0 — the head frame, often
     * black. A non-positive value is "not set". (FFmpegThumbnailer itself
     * keeps 0 = the head for its direct callers.)
     */
    public static long streamPosition(Options options) {
        Long frame = options.get(FRAME);
        if (frame != null && frame > 0) return frame;
        Long length = options.get(LENGTH);
        if (length != null && length > 0) return length;
        return AUTO_POSITION;
    }
}
