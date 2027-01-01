package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Which Representations of a DASH manifest make the download, one per Period
 * and track: the HLS master's rules ({@link HlsMasterResolver}) on the
 * Representations' sizes, codecs and bandwidths.
 *
 * <p>Video: the request's frame size, exact, then within 16 rows on the short
 * side (portrait or landscape), H.264 first among equals, then bandwidth; a
 * size not listed takes the nearest rung at or below, else the smallest above;
 * no size asked for: the highest bandwidth. Trick-play and image sets, sets
 * with an EssentialProperty this does not know, and protected Representations
 * are never chosen.
 *
 * <p>Audio: the phone's language, else Role main, else the first; never an
 * audio description or a commentary while another set exists; within the set
 * AAC first, then bandwidth.
 *
 * <p>Across Periods, the track is kept by AdaptationSet and Representation
 * {@code @id} first, then by position and size (video) or language and roles
 * (audio). A Period with no such track (an ad with no sound) has none: its
 * playlist lacks that sequence, which the pair download already takes.
 */
public final class DashResolver {

    /** Rows a size may be off on its short side and still be the one asked for. */
    private static final int SLACK = 16;

    public static final class Choice {
        /** One per Period, null where the Period has none. Null when no Period has video. */
        @Nullable public final List<DashManifest.Representation> video;
        /** The same for audio; null when the video carries it (muxed) or there is none. */
        @Nullable public final List<DashManifest.Representation> audio;
        public final String why;
        /**
         * A live recording: the first Period this cannot read (protected, or
         * nothing readable), where the recording ends; -1 when none.
         */
        public final int endPeriod;

        Choice(@Nullable List<DashManifest.Representation> video,
               @Nullable List<DashManifest.Representation> audio, String why, int endPeriod) {
            this.video = video;
            this.audio = audio;
            this.why = why;
            this.endPeriod = endPeriod;
        }

        public boolean audioOnly() {
            return video == null && audio != null;
        }
    }

    private DashResolver() {}

    /**
     * @param resolution the picked rendition's frame size, "WxH", or null
     * @param language   the phone's language ("en"), or null
     * @throws HlsUnsupportedException DRM when only protected Representations
     *                                 would play, else when nothing can
     */
    public static Choice resolve(DashManifest m, @Nullable String resolution, @Nullable String language)
            throws HlsUnsupportedException {
        return resolve(m, resolution, language, false);
    }

    /**
     * @param live a recording: a Period this cannot read after one it can ends
     *             the recording there ({@link Choice#endPeriod}) instead of
     *             refusing it; a live manifest lists a Period before it starts
     */
    public static Choice resolve(DashManifest m, @Nullable String resolution, @Nullable String language,
                                 boolean live) throws HlsUnsupportedException {
        boolean sawProtected = false;
        int endPeriod = -1;
        List<DashManifest.Representation> video = new ArrayList<>();
        List<DashManifest.Representation> audio = new ArrayList<>();
        boolean anyVideo = false;
        boolean anyAudio = false;
        DashManifest.Representation prevVideo = null;
        DashManifest.Representation prevAudio = null;
        int[] wanted = HlsMasterResolver.parseSize(resolution);
        String why = "";
        for (DashManifest.Period p : m.periods) {
            if (endPeriod >= 0) {
                video.add(null);
                audio.add(null);
                continue;
            }
            List<DashManifest.Representation> vCands = new ArrayList<>();
            List<DashManifest.AdaptationSet> aSets = new ArrayList<>();
            // What the Period lists, choosable or not: a track it lists that
            // none of its Representations can give is refused, never lost
            // silently (a protected programme between clear ads, protected
            // video beside clear audio, a set behind an unknown property).
            boolean listsVideo = false;
            boolean listsAudio = false;
            boolean videoProtected = false;
            boolean audioProtected = false;
            boolean mainProtected = false;
            String unknown = null;
            for (DashManifest.AdaptationSet s : p.sets) {
                if (s.trickOrImages) {
                    continue;
                }
                boolean setHasAudio = false;
                for (DashManifest.Representation r : s.representations) {
                    int t = r.type();
                    listsVideo |= t == DashManifest.VIDEO && !r.dependent;
                    listsAudio |= t == DashManifest.AUDIO;
                    if (s.unknownEssential || r.dependent) {
                        if (s.unknownEssential && unknown == null) {
                            unknown = s.unknownScheme;
                        }
                        continue;
                    }
                    if (r.protectedContent) {
                        sawProtected = true;
                        videoProtected |= t == DashManifest.VIDEO;
                        audioProtected |= t == DashManifest.AUDIO;
                        mainProtected |= t == DashManifest.VIDEO && s.roles.contains("main");
                        continue;
                    }
                    if (t == DashManifest.VIDEO) {
                        vCands.add(r);
                    } else if (t == DashManifest.AUDIO) {
                        setHasAudio = true;
                    }
                }
                if (setHasAudio) {
                    aSets.add(s);
                }
            }
            List<DashManifest.Representation> main = mainSets(vCands);
            HlsUnsupportedException refused = null;
            if (main.isEmpty() && mainProtected) {
                // The programme is protected: never an alternate camera or sign language instead.
                refused = HlsUnsupportedException.drm("a DASH Period whose main video is DRM-protected");
            } else if (!main.isEmpty()) {
                vCands = main;
            }
            if (refused == null && listsVideo && vCands.isEmpty()) {
                refused = videoProtected
                        ? HlsUnsupportedException.drm("a DASH Period whose video is DRM-protected")
                        : new HlsUnsupportedException("a DASH Period whose video this cannot read" + because(unknown));
            }
            boolean muxedVideo = false;
            for (DashManifest.Representation r : vCands) {
                muxedVideo |= r.muxed();
            }
            if (refused == null && listsAudio && aSets.isEmpty() && !muxedVideo) {
                refused = audioProtected
                        ? HlsUnsupportedException.drm("a DASH Period whose sound is DRM-protected")
                        : new HlsUnsupportedException("a DASH Period whose sound this cannot read" + because(unknown));
            }
            if (refused != null) {
                if (live && (anyVideo || anyAudio)) {
                    endPeriod = p.index;
                    video.add(null);
                    audio.add(null);
                    continue;
                }
                throw refused;
            }
            DashManifest.Representation v = null;
            if (!vCands.isEmpty()) {
                if (prevVideo != null) {
                    v = sameTrack(prevVideo, vCands);
                }
                if (v == null) {
                    int[] w = prevVideo != null ? new int[]{prevVideo.width, prevVideo.height} : wanted;
                    v = pickVideo(vCands, w);
                }
                if (prevVideo == null) {
                    why = "video " + v.width + "x" + v.height + " " + v.codecs + " @" + v.bandwidth;
                }
                prevVideo = v;
                anyVideo = true;
            }
            video.add(v);
            DashManifest.Representation a = null;
            if (!aSets.isEmpty() && (v == null || !v.muxed())) {
                if (prevAudio != null) {
                    a = sameAudio(prevAudio, aSets);
                }
                if (a == null) {
                    a = pickAudio(aSets, prevAudio != null ? prevAudio.set.lang : language,
                            prevAudio != null ? prevAudio.set.roles : null);
                }
                if (a != null) {
                    if (prevAudio == null) {
                        why += (why.isEmpty() ? "" : ", ") + "audio " + a.set.lang + " " + a.codecs + " @" + a.bandwidth;
                    }
                    prevAudio = a;
                    anyAudio = true;
                }
            }
            audio.add(a);
        }
        if (!anyVideo && !anyAudio) {
            if (sawProtected) {
                throw HlsUnsupportedException.drm("protected DASH representations only");
            }
            throw new HlsUnsupportedException("a DASH manifest with no video or audio this reads");
        }
        return new Choice(anyVideo ? video : null, anyAudio ? audio : null, why, endPeriod);
    }

    private static String because(@Nullable String unknownScheme) {
        return unknownScheme != null ? " (EssentialProperty " + unknownScheme + ")" : "";
    }

    /** The candidates in sets that say Role main (several such sets are one pool). */
    static List<DashManifest.Representation> mainSets(List<DashManifest.Representation> cands) {
        List<DashManifest.Representation> main = new ArrayList<>();
        for (DashManifest.Representation r : cands) {
            if (r.set().roles.contains("main")) {
                main.add(r);
            }
        }
        return main;
    }

    /**
     * When several video sets are listed and some say Role main, only those:
     * the programme, not a sign-language or camera-angle set.
     */
    static List<DashManifest.Representation> mainSetsFirst(List<DashManifest.Representation> cands) {
        List<DashManifest.Representation> main = mainSets(cands);
        return main.isEmpty() ? cands : main;
    }

    /** The Representation of {@code prev}'s track in another Period: the same ids, then the same set position. */
    @Nullable
    private static DashManifest.Representation sameTrack(DashManifest.Representation prev,
                                                         List<DashManifest.Representation> cands) {
        if (prev.set.id != null) {
            for (DashManifest.Representation r : cands) {
                if (prev.set.id.equals(r.set.id) && prev.id.equals(r.id)) {
                    return r;
                }
            }
        }
        for (DashManifest.Representation r : cands) {
            if (!prev.id.isEmpty() && prev.id.equals(r.id)) {
                return r;
            }
        }
        return null;
    }

    @Nullable
    private static DashManifest.Representation sameAudio(DashManifest.Representation prev,
                                                         List<DashManifest.AdaptationSet> sets) {
        for (DashManifest.AdaptationSet s : sets) {
            for (DashManifest.Representation r : s.representations) {
                if (r.protectedContent || r.type() != DashManifest.AUDIO) {
                    continue;
                }
                if (prev.set.id != null && prev.set.id.equals(s.id) && prev.id.equals(r.id)) {
                    return r;
                }
            }
        }
        return null;
    }

    static DashManifest.Representation pickVideo(List<DashManifest.Representation> cands, int[] wanted) {
        if (wanted != null) {
            DashManifest.Representation exact = best(cands, wanted, 0);
            if (exact != null) {
                return exact;
            }
            DashManifest.Representation close = best(cands, wanted, SLACK);
            if (close != null) {
                return close;
            }
            // The nearest rung at or below, else the smallest above.
            int want = Math.min(wanted[0], wanted[1]);
            DashManifest.Representation below = null;
            DashManifest.Representation above = null;
            for (DashManifest.Representation r : cands) {
                int side = shortSide(r);
                if (side <= 0) {
                    continue;
                }
                if (side <= want) {
                    if (below == null || side > shortSide(below) || (side == shortSide(below) && better(r, below))) {
                        below = r;
                    }
                } else if (above == null || side < shortSide(above) || (side == shortSide(above) && better(r, above))) {
                    above = r;
                }
            }
            if (below != null) {
                return below;
            }
            if (above != null) {
                return above;
            }
        }
        DashManifest.Representation top = null;
        for (DashManifest.Representation r : cands) {
            if (top == null || r.bandwidth > top.bandwidth) {
                top = r;
            }
        }
        return top;
    }

    /** What a DASH capture offers: one video per frame size, and the audio. */
    public static final class Qualities {
        /** The Representation {@link #resolve} downloads for each frame size, largest first. */
        public final List<DashManifest.Representation> video;
        @Nullable public final DashManifest.Representation audio;

        Qualities(List<DashManifest.Representation> video, @Nullable DashManifest.Representation audio) {
            this.video = video;
            this.audio = audio;
        }
    }

    /**
     * The qualities a capture lists, from the first Period that has video (else
     * audio): for each distinct frame size the Representation {@link #resolve}
     * would download when asked for that size, so two rows never download the
     * same file; Representations of no stated size are one row (the highest
     * bandwidth). Null when nothing would play (none, or protected only).
     */
    @Nullable
    public static Qualities qualities(DashManifest m, @Nullable String language) {
        boolean sawProtected = false;
        List<DashManifest.Representation> firstVideo = null;
        List<DashManifest.AdaptationSet> firstAudio = null;
        for (DashManifest.Period p : m.periods) {
            List<DashManifest.Representation> vCands = new ArrayList<>();
            List<DashManifest.AdaptationSet> aSets = new ArrayList<>();
            for (DashManifest.AdaptationSet s : p.sets) {
                if (s.trickOrImages || s.unknownEssential) {
                    continue;
                }
                boolean setHasAudio = false;
                for (DashManifest.Representation r : s.representations) {
                    if (r.dependent) {
                        continue;
                    }
                    if (r.protectedContent) {
                        sawProtected = true;
                        continue;
                    }
                    if (r.type() == DashManifest.VIDEO) {
                        vCands.add(r);
                    } else if (r.type() == DashManifest.AUDIO) {
                        setHasAudio = true;
                    }
                }
                if (setHasAudio) {
                    aSets.add(s);
                }
            }
            if (firstVideo == null && !vCands.isEmpty()) {
                firstVideo = mainSetsFirst(vCands);
                if (firstAudio == null && !aSets.isEmpty()) {
                    firstAudio = aSets;
                }
                break;
            }
            if (firstAudio == null && !aSets.isEmpty()) {
                firstAudio = aSets;
            }
        }
        List<DashManifest.Representation> video = new ArrayList<>();
        if (firstVideo != null) {
            boolean unsized = false;
            for (DashManifest.Representation r : firstVideo) {
                if (r.width <= 0 || r.height <= 0) {
                    unsized = true;
                    continue;
                }
                DashManifest.Representation pick = pickVideo(firstVideo, new int[]{r.width, r.height});
                if (pick != null && !video.contains(pick)) {
                    video.add(pick);
                }
            }
            if (unsized && video.isEmpty()) {
                video.add(pickVideo(firstVideo, null));
            }
            video.sort((a, b) -> Integer.compare(shortSide(b), shortSide(a)));
        }
        DashManifest.Representation audio = null;
        boolean muxed = !video.isEmpty() && video.get(0).muxed();
        if (firstAudio != null && !muxed) {
            audio = pickAudio(firstAudio, language, null);
        }
        if (video.isEmpty() && audio == null) {
            return null;
        }
        return new Qualities(video, audio);
    }

    @Nullable
    private static DashManifest.Representation best(List<DashManifest.Representation> cands, int[] wanted, int slack) {
        int want = Math.min(wanted[0], wanted[1]);
        DashManifest.Representation out = null;
        for (DashManifest.Representation r : cands) {
            boolean match;
            if (slack == 0) {
                match = (r.width == wanted[0] && r.height == wanted[1])
                        || (r.width == wanted[1] && r.height == wanted[0]);
            } else {
                match = shortSide(r) > 0 && Math.abs(shortSide(r) - want) <= slack;
            }
            if (match && (out == null || better(r, out))) {
                out = r;
            }
        }
        return out;
    }

    /** H.264 first among equals (every phone decodes it), then bandwidth. */
    private static boolean better(DashManifest.Representation a, DashManifest.Representation b) {
        boolean aAvc = isAvc(a);
        boolean bAvc = isAvc(b);
        if (aAvc != bAvc) {
            return aAvc;
        }
        return a.bandwidth > b.bandwidth;
    }

    private static boolean isAvc(DashManifest.Representation r) {
        return r.codecs != null && r.codecs.toLowerCase(Locale.ROOT).startsWith("avc");
    }

    private static int shortSide(DashManifest.Representation r) {
        if (r.width <= 0 || r.height <= 0) {
            return 0;
        }
        return Math.min(r.width, r.height);
    }

    @Nullable
    static DashManifest.Representation pickAudio(List<DashManifest.AdaptationSet> sets, @Nullable String language,
                                                 @Nullable List<String> roles) {
        List<DashManifest.AdaptationSet> plain = new ArrayList<>();
        for (DashManifest.AdaptationSet s : sets) {
            if (!s.description && !s.roles.contains("commentary")) {
                plain.add(s);
            }
        }
        List<DashManifest.AdaptationSet> pool = plain.isEmpty() ? sets : plain;
        DashManifest.AdaptationSet chosen = null;
        if (language != null) {
            for (DashManifest.AdaptationSet s : pool) {
                if (s.lang != null && sameLanguage(s.lang, language)
                        && (roles == null || roles.isEmpty() || s.roles.equals(roles))) {
                    chosen = s;
                    break;
                }
            }
            if (chosen == null) {
                for (DashManifest.AdaptationSet s : pool) {
                    if (s.lang != null && sameLanguage(s.lang, language)) {
                        chosen = s;
                        break;
                    }
                }
            }
        }
        if (chosen == null) {
            for (DashManifest.AdaptationSet s : pool) {
                if (s.roles.contains("main")) {
                    chosen = s;
                    break;
                }
            }
        }
        if (chosen == null) {
            chosen = pool.get(0);
        }
        DashManifest.Representation out = null;
        for (DashManifest.Representation r : chosen.representations) {
            if (r.protectedContent || r.type() != DashManifest.AUDIO) {
                continue;
            }
            if (out == null || betterAudio(r, out)) {
                out = r;
            }
        }
        return out;
    }

    private static boolean betterAudio(DashManifest.Representation a, DashManifest.Representation b) {
        boolean aAac = a.codecs != null && a.codecs.toLowerCase(Locale.ROOT).startsWith("mp4a");
        boolean bAac = b.codecs != null && b.codecs.toLowerCase(Locale.ROOT).startsWith("mp4a");
        if (aAac != bAac) {
            return aAac;
        }
        return a.bandwidth > b.bandwidth;
    }

    private static boolean sameLanguage(String a, String b) {
        String x = a.toLowerCase(Locale.ROOT);
        String y = b.toLowerCase(Locale.ROOT);
        int dx = x.indexOf('-');
        int dy = y.indexOf('-');
        return (dx > 0 ? x.substring(0, dx) : x).equals(dy > 0 ? y.substring(0, dy) : y);
    }
}
