package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import okhttp3.HttpUrl;

/**
 * Names the media playlists a master stands for: the variant the user
 * picked and, when its audio is a playlist of its own, that playlist. The
 * Java path then downloads or records them as it does a capture that named
 * a media playlist itself.
 *
 * <p>The pick is made from what the request says about the rendition (its
 * frame size), never from FFmpeg's stream numbers: those depend on which
 * playlists FFmpeg opened and how many streams each holds. A frame size is
 * matched exactly, then within 16 rows on the short side (1088 is 1080p);
 * among equals H.264 first (the MP4 writer's surest codec), then the highest
 * bandwidth. With no frame size to go by, only an unambiguous master is
 * taken (one variant, or one with video); anything else is refused, and
 * FFmpeg takes the stream: a wrong rung would be a silent wrong download.
 *
 * <p>The audio follows the variant's own AUDIO group: DEFAULT=YES, else an
 * AUTOSELECT rendition in the phone's language, else the first; never an
 * audio description. A group with no URI is audio muxed in the variant.
 *
 * <p>Pure Java (OkHttp's {@link HttpUrl} resolves the URIs), so the JDK
 * harness runs the real class.
 */
public final class HlsMasterResolver {

    /** Rows a frame size may differ by on its short side and still be the same rung. */
    static final int SIZE_SLACK = 16;

    /** What the master stands for. */
    public static final class Choice {
        public final String videoUrl;
        /** The audio playlist, or null when the variant carries its audio. */
        @Nullable public final String audioUrl;
        /** Why this variant, for the log. */
        public final String why;
        /** The variant's CODECS name no video codec: a sound-only stream (named .m4a). */
        public final boolean audioOnly;
        /** The master's EXT-X-DEFINE variables, for its media playlists' IMPORT. */
        public Map<String, String> variables = Collections.emptyMap();

        Choice(String videoUrl, @Nullable String audioUrl, String why, boolean audioOnly) {
            this.videoUrl = videoUrl;
            this.audioUrl = audioUrl;
            this.why = why;
            this.audioOnly = audioOnly;
        }
    }

    static final class Variant {
        final String uri;
        final long bandwidth;
        final int width;
        final int height;
        @Nullable final String codecs;
        @Nullable final String audioGroup;

        Variant(String uri, long bandwidth, int width, int height, @Nullable String codecs,
                @Nullable String audioGroup) {
            this.uri = uri;
            this.bandwidth = bandwidth;
            this.width = width;
            this.height = height;
            this.codecs = codecs;
            this.audioGroup = audioGroup;
        }

        int shortSide() {
            return Math.min(width, height);
        }

        boolean sized() {
            return width > 0 && height > 0;
        }

        /** Whether CODECS names a video codec (an audio-only variant names only mp4a/ac-3/...). */
        boolean hasVideo() {
            if (codecs == null) {
                return sized();
            }
            String c = codecs.toLowerCase(Locale.ROOT);
            return c.contains("avc") || c.contains("hvc") || c.contains("hev") || c.contains("av01")
                    || c.contains("vp09") || c.contains("vp8") || c.contains("dvh") || c.contains("dva")
                    || c.contains("dav1") || c.contains("vvc1") || c.contains("vvi1")
                    || c.contains("mp4v") || c.contains("apv1");
        }

        boolean avc() {
            return codecs != null && codecs.toLowerCase(Locale.ROOT).contains("avc");
        }
    }

    static final class Rendition {
        final String group;
        @Nullable final String uri;
        final boolean isDefault;
        final boolean autoselect;
        @Nullable final String language;
        final boolean describesVideo;

        Rendition(String group, @Nullable String uri, boolean isDefault, boolean autoselect,
                  @Nullable String language, boolean describesVideo) {
            this.group = group;
            this.uri = uri;
            this.isDefault = isDefault;
            this.autoselect = autoselect;
            this.language = language;
            this.describesVideo = describesVideo;
        }
    }

    private HlsMasterResolver() {
    }

    /**
     * @param text       the master playlist's body
     * @param base       the URL that answered it (relative URIs resolve against it)
     * @param resolution the picked rendition's frame size, "WxH", or null
     * @param language   the phone's language ("en"), or null
     * @throws HlsUnsupportedException when the master lists no variant
     */
    public static Choice resolve(String text, HttpUrl base, @Nullable String resolution,
                                 @Nullable String language) throws HlsUnsupportedException {
        List<Variant> variants = new ArrayList<>();
        List<Rendition> audio = new ArrayList<>();
        Map<String, String> vars = parse(text, base, variants, audio);
        if (variants.isEmpty()) {
            throw new HlsUnsupportedException("master playlist with no variant");
        }
        Variant pick;
        String why;
        int[] wanted = parseSize(resolution);
        if (wanted != null) {
            pick = best(variants, wanted, 0);
            why = "exact " + resolution;
            if (pick == null) {
                pick = best(variants, wanted, SIZE_SLACK);
                why = "near " + resolution;
            }
            if (pick == null) {
                pick = nearest(variants, wanted);
                why = "nearest to " + resolution;
            }
            if (pick == null) {
                // No variant states a frame size: the best one.
                pick = highest(variants);
                why = "no sizes listed, the highest bit rate";
            }
        } else {
            pick = unambiguous(variants);
            why = "the only video variant";
            if (pick == null) {
                pick = highest(variants);
                why = "the highest bit rate";
            }
        }
        String audioUrl = audioFor(pick, audio, language);
        boolean audioOnly = pick.codecs != null && !pick.hasVideo() && audioUrl == null;
        Choice c = new Choice(pick.uri, audioUrl, why + " (" + pick.width + "x" + pick.height + ", "
                + pick.bandwidth + " bit/s" + (pick.codecs != null ? ", " + pick.codecs : "") + ")", audioOnly);
        c.variables = vars;
        return c;
    }

    /** The best variant whose short side is within {@code slack} rows of the wanted one's. */
    @Nullable
    private static Variant best(List<Variant> variants, int[] wanted, int slack) {
        int want = Math.min(wanted[0], wanted[1]);
        Variant best = null;
        for (Variant v : variants) {
            if (!v.sized() || !v.hasVideo()) {
                continue;
            }
            boolean match = slack == 0
                    ? (v.width == wanted[0] && v.height == wanted[1])
                            || (v.width == wanted[1] && v.height == wanted[0])
                    : Math.abs(v.shortSide() - want) <= slack;
            if (!match) {
                continue;
            }
            if (best == null || better(v, best)) {
                best = v;
            }
        }
        return best;
    }

    /**
     * A sized video variant nearest the wanted short side: the largest not
     * above it (the quality asked for, or less), else the smallest above.
     */
    @Nullable
    private static Variant nearest(List<Variant> variants, int[] wanted) {
        int want = Math.min(wanted[0], wanted[1]);
        Variant below = null;
        Variant above = null;
        for (Variant v : variants) {
            if (!v.sized() || !v.hasVideo()) {
                continue;
            }
            int side = v.shortSide();
            if (side <= want) {
                if (below == null || side > below.shortSide()
                        || (side == below.shortSide() && better(v, below))) {
                    below = v;
                }
            } else if (above == null || side < above.shortSide()
                    || (side == above.shortSide() && better(v, above))) {
                above = v;
            }
        }
        return below != null ? below : above;
    }

    /** The variant with video (any, when none has) and the highest bit rate. */
    private static Variant highest(List<Variant> variants) {
        Variant best = null;
        boolean anyVideo = false;
        for (Variant v : variants) {
            anyVideo |= v.codecs == null || v.hasVideo();
        }
        for (Variant v : variants) {
            if (anyVideo && v.codecs != null && !v.hasVideo()) {
                continue;
            }
            if (best == null || v.bandwidth > best.bandwidth) {
                best = v;
            }
        }
        return best;
    }

    private static boolean better(Variant a, Variant b) {
        if (a.avc() != b.avc()) {
            return a.avc();
        }
        return a.bandwidth > b.bandwidth;
    }

    /** One variant, or one with video, else null. */
    @Nullable
    private static Variant unambiguous(List<Variant> variants) {
        if (variants.size() == 1) {
            return variants.get(0);
        }
        Variant only = null;
        for (Variant v : variants) {
            if (v.hasVideo() && v.codecs != null) {
                if (only != null && !only.uri.equals(v.uri)) {
                    return null;
                }
                only = v;
            }
        }
        return only;
    }

    @Nullable
    private static String audioFor(Variant v, List<Rendition> audio, @Nullable String language) {
        if (v.audioGroup == null) {
            return null;
        }
        List<Rendition> group = new ArrayList<>();
        for (Rendition r : audio) {
            if (r.group.equals(v.audioGroup) && !r.describesVideo) {
                group.add(r);
            }
        }
        if (group.isEmpty()) {
            return null;
        }
        Rendition pick = null;
        for (Rendition r : group) {
            if (r.isDefault) {
                pick = r;
                break;
            }
        }
        if (pick == null && language != null) {
            for (Rendition r : group) {
                if (r.autoselect && r.language != null && sameLanguage(r.language, language)) {
                    pick = r;
                    break;
                }
            }
        }
        if (pick == null) {
            pick = group.get(0);
        }
        // No URI: the audio is in the variant's own segments.
        return pick.uri;
    }

    private static boolean sameLanguage(String a, String b) {
        String x = a.toLowerCase(Locale.ROOT);
        String y = b.toLowerCase(Locale.ROOT);
        int dx = x.indexOf('-');
        int dy = y.indexOf('-');
        return (dx > 0 ? x.substring(0, dx) : x).equals(dy > 0 ? y.substring(0, dy) : y);
    }

    @Nullable
    static int[] parseSize(@Nullable String s) {
        if (s == null) {
            return null;
        }
        int x = s.toLowerCase(Locale.ROOT).indexOf('x');
        if (x <= 0) {
            return null;
        }
        try {
            int w = Integer.parseInt(s.substring(0, x).trim());
            int h = Integer.parseInt(s.substring(x + 1).trim());
            return w > 0 && h > 0 ? new int[] {w, h} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** @return the master's variables (EXT-X-DEFINE) */
    static Map<String, String> parse(String text, HttpUrl base, List<Variant> variants, List<Rendition> audio) {
        String[] lines = text.split("\r\n|\r|\n");
        String pendingInf = null;
        Map<String, String> vars = new HashMap<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#EXT-X-DEFINE:")) {
                HlsMediaPlaylist.define(line.substring(14), base, vars, Collections.emptyMap());
                continue;
            }
            line = HlsMediaPlaylist.substitute(line, vars);
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingInf = line.substring(18);
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                String attrs = line.substring(13);
                if (!"AUDIO".equalsIgnoreCase(HlsMediaPlaylist.attr(attrs, "TYPE"))) {
                    continue;
                }
                String group = HlsMediaPlaylist.attr(attrs, "GROUP-ID");
                if (group == null) {
                    continue;
                }
                String uri = HlsMediaPlaylist.attr(attrs, "URI");
                HttpUrl u = uri != null ? base.resolve(uri) : null;
                String ch = HlsMediaPlaylist.attr(attrs, "CHARACTERISTICS");
                audio.add(new Rendition(group, u != null ? u.toString() : null,
                        "YES".equalsIgnoreCase(HlsMediaPlaylist.attr(attrs, "DEFAULT")),
                        "YES".equalsIgnoreCase(HlsMediaPlaylist.attr(attrs, "AUTOSELECT")),
                        HlsMediaPlaylist.attr(attrs, "LANGUAGE"),
                        ch != null && ch.contains("describes-video")));
            } else if (line.startsWith("#")) {
                continue;
            } else if (pendingInf != null) {
                HttpUrl u = base.resolve(line);
                String inf = pendingInf;
                pendingInf = null;
                if (u == null) {
                    continue;
                }
                long bw = parseLong(HlsMediaPlaylist.attr(inf, "AVERAGE-BANDWIDTH"));
                if (bw <= 0) {
                    bw = parseLong(HlsMediaPlaylist.attr(inf, "BANDWIDTH"));
                }
                int[] size = parseSize(HlsMediaPlaylist.attr(inf, "RESOLUTION"));
                variants.add(new Variant(u.toString(), bw, size != null ? size[0] : 0,
                        size != null ? size[1] : 0, HlsMediaPlaylist.attr(inf, "CODECS"),
                        HlsMediaPlaylist.attr(inf, "AUDIO")));
            }
        }
        return vars;
    }

    private static long parseLong(@Nullable String s) {
        if (s == null) {
            return 0;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
