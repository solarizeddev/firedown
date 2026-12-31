package com.solarized.firedown.utils;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pieces a finished HLS subtitle playlist lists, each with its place in
 * the video. Pure Java, so the JVM tests run it.
 */
public final class HlsSubtitlePlaylist {

    public static final class Piece {
        public final String url;
        public final long startMs;
        public final long lengthMs;
        /** An EXT-X-DISCONTINUITY precedes it. */
        public final boolean discontinuity;

        Piece(String url, long startMs, long lengthMs, boolean discontinuity) {
            this.url = url;
            this.startMs = startMs;
            this.lengthMs = lengthMs;
            this.discontinuity = discontinuity;
        }
    }

    public final List<Piece> pieces;
    /** Pieces are encrypted, ranges of one file, or no WebVTT (TTML in MP4): not read. */
    public final boolean unsupported;

    private static final Pattern EXTINF = Pattern.compile("^#EXTINF:\\s*(\\d+(?:\\.\\d+)?)");

    private static final Pattern WEBVTT = Pattern.compile("^[^?#]*\\.(?:web)?vtt(?:[?#]|$)", Pattern.CASE_INSENSITIVE);

    private HlsSubtitlePlaylist(List<Piece> pieces, boolean unsupported) {
        this.pieces = pieces;
        this.unsupported = unsupported;
    }

    /** @param baseUrl the address that answered with {@code text} */
    public static HlsSubtitlePlaylist parse(String text, String baseUrl) {
        List<Piece> pieces = new ArrayList<>();
        boolean unsupported = false;
        if (text != null && text.replace("\uFEFF", "").trim().startsWith("#EXTM3U")) {
            double at = 0;
            double length = 0;
            boolean discontinuity = false;
            for (String raw : text.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty()) continue;
                Matcher m = EXTINF.matcher(line);
                if (m.find()) {
                    length = Double.parseDouble(m.group(1));
                } else if (line.equals("#EXT-X-DISCONTINUITY")) {
                    discontinuity = true;
                } else if (line.startsWith("#EXT-X-BYTERANGE:") || line.startsWith("#EXT-X-MAP:")
                        || line.startsWith("#EXT-X-KEY:") && !line.contains("METHOD=NONE")) {
                    unsupported = true;
                } else if (!line.startsWith("#")) {
                    if (!WEBVTT.matcher(line).find()) unsupported = true;
                    pieces.add(new Piece(resolve(line, baseUrl), Math.round(at * 1000),
                            Math.round(length * 1000), discontinuity));
                    at += length;
                    length = 0;
                    discontinuity = false;
                }
            }
        }
        return new HlsSubtitlePlaylist(pieces, unsupported);
    }

    private static String resolve(String url, String base) {
        if (url.regionMatches(true, 0, "https://", 0, 8) || url.regionMatches(true, 0, "http://", 0, 7)) {
            return url;
        }
        try {
            return URI.create(base).resolve(url).toString();
        } catch (IllegalArgumentException e) {
            return url;
        }
    }
}
