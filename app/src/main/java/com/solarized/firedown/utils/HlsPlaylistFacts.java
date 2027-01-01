package com.solarized.firedown.utils;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an HLS playlist's text says about the stream: whether it is a media
 * playlist at all, whether it is finished and how long it is, and whether its
 * keys belong to a DRM system. Text only: no segment and no key is fetched.
 *
 * <p>Pure Java, so the JVM tests run it.
 */
public final class HlsPlaylistFacts {

    /** Lists segments (a media playlist, not a master and not an error page). */
    public final boolean media;
    /** A stream still being written. */
    public final boolean live;
    /** The sum of the segments' lengths; 0 when live or unknown. */
    public final long durationUs;
    /** Some of it opens only with a DRM system's key (Widevine, PlayReady, FairPlay). */
    public final boolean drm;

    private static final Pattern EXTINF = Pattern.compile("^#EXTINF:\\s*(\\d+(?:\\.\\d+)?)");
    private static final Pattern METHOD = Pattern.compile("[:,]METHOD=([A-Za-z0-9-]+)");
    private static final Pattern KEYFORMAT = Pattern.compile("[:,]KEYFORMAT=\"([^\"]*)\"");
    private static final Pattern KEY_URI = Pattern.compile("[:,]URI=\"([^\"]*)\"");

    private HlsPlaylistFacts(boolean media, boolean live, long durationUs, boolean drm) {
        this.media = media;
        this.live = live;
        this.durationUs = durationUs;
        this.drm = drm;
    }

    public static HlsPlaylistFacts of(String text) {
        boolean hls = false;
        boolean segments = false;
        boolean finished = false;
        // The keys in force: a segment may name several, one per key system,
        // and any plain one opens it. A key line after a segment starts anew.
        boolean plainKey = false;
        boolean drmKey = false;
        boolean segmentSinceKey = false;
        boolean drm = false;
        double seconds = 0;
        if (text != null) {
            for (String raw : text.split("\\r?\\n")) {
                String line = raw.trim();
                if (!hls) {
                    // A byte order mark before the first tag is not content.
                    if (line.startsWith("\uFEFF")) line = line.substring(1);
                    if (line.isEmpty()) continue;
                    if (!line.startsWith("#EXTM3U")) break;
                    hls = true;
                } else if (line.startsWith("#EXTINF:")) {
                    segments = true;
                    segmentSinceKey = true;
                    drm |= drmKey && !plainKey;
                    Matcher m = EXTINF.matcher(line);
                    if (m.find()) seconds += Double.parseDouble(m.group(1));
                } else if (line.startsWith("#EXT-X-ENDLIST")) {
                    finished = true;
                } else if (line.startsWith("#EXT-X-PLAYLIST-TYPE:")) {
                    finished |= line.substring("#EXT-X-PLAYLIST-TYPE:".length()).trim().equalsIgnoreCase("VOD");
                } else if (line.startsWith("#EXT-X-KEY:") || line.startsWith("#EXT-X-SESSION-KEY:")) {
                    String method = group(METHOD, line);
                    if (method == null) continue;
                    if (segmentSinceKey || method.equalsIgnoreCase("NONE")) {
                        plainKey = false;
                        drmKey = false;
                        segmentSinceKey = false;
                    }
                    if (method.equalsIgnoreCase("NONE")) continue;
                    if (needsDrm(line)) drmKey = true;
                    else plainKey = true;
                }
            }
        }
        return new HlsPlaylistFacts(segments, segments && !finished,
                finished ? Math.round(seconds * 1_000_000d) : 0,
                // A master has no segments: what its session keys say.
                segments ? drm : drmKey && !plainKey);
    }

    /** ClearKey's two names: its key is handed out in the open. */
    private static final Set<String> OPEN_FORMATS = Set.of("identity", "org.w3.clearkey",
            "urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e");

    /** A key only a DRM system can deliver: any KEYFORMAT but an open one, or FairPlay's skd: address. */
    private static boolean needsDrm(String line) {
        String format = group(KEYFORMAT, line);
        if (format != null && !format.isEmpty() && !OPEN_FORMATS.contains(format.toLowerCase(Locale.ROOT))) return true;
        String uri = group(KEY_URI, line);
        return uri != null && uri.regionMatches(true, 0, "skd:", 0, 4);
    }

    private static String group(Pattern pattern, String line) {
        Matcher m = pattern.matcher(line);
        return m.find() ? m.group(1) : null;
    }
}
