package com.solarized.firedown.data.capture;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.utils.FileUriHelper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a tap on a capture saves, under the sheet's standing choice ("Quality:
 * 1080p · Captions: My language"). One place decides it, and the tile's facts,
 * the tap, the batch and the options page's first selection all read it: a
 * tile that states one thing while the tap saves another is the one bug this
 * line cannot have.
 *
 * <ul>
 *   <li><b>Quality is a maximum</b>, compared by the frame's SHORT side (what
 *       "1080p" names, {@link CaptureFacts#qualityLabel}): the best rendition
 *       at or below it, or the lowest one when all are above. A video with a
 *       rendition whose size nothing states (a bitrate or a tier label) can't
 *       be ranked, so the choice stands down and the tap saves what it always
 *       did, as with "Best".</li>
 *   <li><b>Captions</b> a video's own playlist lists are that video's
 *       ({@link BrowserDownloadEntity#getCaptionOf}), and so are files named
 *       after its own ("Film.de.srt" beside "Film.mp4"). Others are matched to a
 *       video by its page's address alone, so
 *       they are only added by themselves when that page has ONE video: with
 *       several, a tap would save another video's track beside this one. One
 *       track, of those that name their language (YouTube, X, TikTok), in the phone's language, a person's before a generated one.</li>
 * </ul>
 *
 * <p>Pure: no Android, so the capture harness runs it.
 */
public final class CaptureChoice {

    /** No maximum: the best quality, the default. */
    public static final int BEST = 0;

    /** The Quality menu, the same on every page: it is remembered. */
    private static final int[] QUALITIES = {BEST, 1080, 720, 480};

    /** Encoders round a frame up to a multiple of 16: 1088 is "1080p". */
    private static final int ROUNDING = 16;

    /** "720p", "1080p60": the label of a rendition whose width is unknown. */
    private static final Pattern HEIGHT_LABEL = Pattern.compile("(\\d{3,4})p(?:\\d{2,3})?");

    /** "[en]", "[es-419]", "[en-auto]", the tag a track's file name carries. */
    private static final Pattern LANGUAGE_TAG = Pattern.compile("\\[([A-Za-z0-9-]+)]");

    private static final String AUTO = "-auto";

    /** The sheet's standing choice. */
    public static final class Setting {
        public final int maxQuality;
        public final boolean captions;
        /** The phone's language as BCP 47, most specific first ("es-ES", "es"). */
        @NonNull public final List<String> languages;

        public Setting(int maxQuality, boolean captions, @NonNull List<String> languages) {
            this.maxQuality = maxQuality;
            this.captions = captions;
            this.languages = languages;
        }
    }

    /** What the sheet did before it had a choice: the best quality, no captions. */
    public static final Setting DEFAULT = new Setting(BEST, false, Collections.emptyList());

    /** Nothing to state and nothing to choose: a file, an image. */
    public static final CaptureChoice NONE = new CaptureChoice(null, null, false, false, false, false);

    /** The rendition a tap downloads; null when the capture names none. */
    @Nullable public final StreamEntity stream;
    /** The track saved with it, or null. */
    @Nullable public final BrowserDownloadEntity caption;
    /** Captions are on and this video's page has some, but none is saved with
     *  it: another language, or whose they are can't be told. */
    public final boolean captionMissing;
    /** The Quality menu changes what this capture's tap saves. */
    public final boolean qualityApplies;
    /** The Captions menu can add one of this video's tracks. */
    public final boolean captionsApply;
    /** The options page has something to offer: renditions, an audio language
     *  or captions. */
    public final boolean options;

    private CaptureChoice(@Nullable StreamEntity stream, @Nullable BrowserDownloadEntity caption,
                          boolean captionMissing, boolean qualityApplies, boolean captionsApply,
                          boolean options) {
        this.stream = stream;
        this.caption = caption;
        this.captionMissing = captionMissing;
        this.qualityApplies = qualityApplies;
        this.captionsApply = captionsApply;
        this.options = options;
    }

    @NonNull
    public static int[] qualities() {
        return QUALITIES.clone();
    }

    /** The choice for one capture. {@code order} is DownloadRequest.from's. */
    @NonNull
    public static CaptureChoice of(@NonNull BrowserDownloadEntity entity, @NonNull Setting setting,
                                   @NonNull Captions captions, @NonNull Comparator<StreamEntity> order) {
        List<StreamEntity> streams = entity.getStreams();
        boolean several = streams != null && streams.size() > 1;
        if (!CaptureSections.isVideo(entity)) {
            return new CaptureChoice(CaptureFacts.defaultVariant(entity, order), null, false, false, false, several);
        }
        List<BrowserDownloadEntity> tracks = captions.tracksOf(entity);
        boolean named = false;
        for (BrowserDownloadEntity track : tracks) named |= languageTag(track.getFileName()) != null;
        List<BrowserDownloadEntity> sure = captions.ownTracksOf(entity);
        boolean own = false;
        for (BrowserDownloadEntity track : sure) own |= languageTag(track.getFileName()) != null;
        BrowserDownloadEntity caption = setting.captions && own ? pickTrack(sure, setting.languages) : null;
        return new CaptureChoice(stream(entity, setting.maxQuality, order), caption,
                setting.captions && named && caption == null,
                hasLadder(streams), own, several || !tracks.isEmpty());
    }

    /** The rendition a tap downloads with this maximum. */
    @Nullable
    public static StreamEntity stream(@NonNull BrowserDownloadEntity entity, int maxQuality,
                                      @NonNull Comparator<StreamEntity> order) {
        StreamEntity best = CaptureFacts.defaultVariant(entity, order);
        List<StreamEntity> streams = entity.getStreams();
        if (maxQuality <= BEST || !hasLadder(streams)) {
            return best;
        }
        List<StreamEntity> sorted = new ArrayList<>(streams);
        // The order's first among equals: at one height the same rendition
        // "Best" would take.
        sorted.sort(order);
        StreamEntity under = null;
        StreamEntity lowest = null;
        for (StreamEntity stream : sorted) {
            int side = shortSide(stream);
            if (stream.isAudioOnly()) continue;
            if (side <= maxQuality + ROUNDING && (under == null || side > shortSide(under))) under = stream;
            if (lowest == null || side < shortSide(lowest)) lowest = stream;
        }
        return under != null ? under : lowest;
    }

    /** At least two video qualities, every one of a known size. */
    private static boolean hasLadder(@Nullable List<StreamEntity> streams) {
        if (streams == null) return false;
        int first = 0;
        boolean differ = false;
        for (StreamEntity stream : streams) {
            if (stream == null) return false;
            if (stream.isAudioOnly()) continue;
            int side = shortSide(stream);
            if (side <= 0) return false;
            if (first == 0) first = side;
            else if (side != first) differ = true;
        }
        return differ;
    }

    /** The frame's short side, or 0 when nothing states it. */
    private static int shortSide(@NonNull StreamEntity stream) {
        if (stream.getWidth() > 0 && stream.getHeight() > 0) {
            return Math.min(stream.getWidth(), stream.getHeight());
        }
        String info = stream.getInfo();
        Matcher m = info != null ? HEIGHT_LABEL.matcher(info.trim()) : null;
        return m != null && m.matches() ? Integer.parseInt(m.group(1)) : 0;
    }

    // ── Captions ─────────────────────────────────────────────────────────

    /** A tab's subtitle tracks and videos by page address. */
    public static final class Captions {

        public static final Captions NONE =
                new Captions(Collections.emptyMap(), Collections.emptyMap(), Collections.emptySet(),
                        Collections.emptyMap());

        /** The tracks no listed video claims, by page. */
        private final Map<String, List<BrowserDownloadEntity>> mTracks;
        /** The tracks a listed video's playlist names, or that are named after
         *  its file, by that video's uid. */
        private final Map<Integer, List<BrowserDownloadEntity>> mListed;
        /** Of those, the ones named after the file, by their own uid. */
        private final Set<Integer> mNamed;
        private final Map<String, Integer> mVideos;

        private Captions(Map<String, List<BrowserDownloadEntity>> tracks,
                         Map<Integer, List<BrowserDownloadEntity>> listed, Set<Integer> named,
                         Map<String, Integer> videos) {
            mTracks = tracks;
            mListed = listed;
            mNamed = named;
            mVideos = videos;
        }

        @NonNull
        public static Captions of(@Nullable Collection<BrowserDownloadEntity> tab) {
            if (tab == null || tab.isEmpty()) return NONE;
            Map<String, List<BrowserDownloadEntity>> tracks = new HashMap<>();
            Map<Integer, List<BrowserDownloadEntity>> listed = new HashMap<>();
            Map<String, Integer> videos = new HashMap<>();
            Set<Integer> named = new HashSet<>();
            for (BrowserDownloadEntity e : tab) {
                if (e != null && CaptureSections.isVideo(e)) listed.put(e.getUid(), new ArrayList<>());
            }
            for (BrowserDownloadEntity e : tab) {
                if (e != null && isListed(e, listed)) {
                    listed.get(e.getCaptionOf()).add(e);
                    continue;
                }
                String origin = e != null ? e.getFileOrigin() : null;
                if (origin == null || origin.isEmpty()) continue;
                if (FileUriHelper.isSubtitle(e.getMimeType())) {
                    for (BrowserDownloadEntity video : besideOf(e, tab)) {
                        listed.get(video.getUid()).add(e);
                        named.add(e.getUid());
                    }
                    if (named.contains(e.getUid())) continue;
                    tracks.computeIfAbsent(origin, k -> new ArrayList<>()).add(e);
                } else if (CaptureSections.isVideo(e)) {
                    videos.merge(origin, 1, Integer::sum);
                }
            }
            return new Captions(tracks, listed, named, videos);
        }

        /** The videos of the track's page whose file it is named after ("Film.de.srt"
         *  beside "Film.mp4"): several are one film in several formats. */
        @NonNull
        private static List<BrowserDownloadEntity> besideOf(@NonNull BrowserDownloadEntity track,
                                                            @NonNull Collection<BrowserDownloadEntity> tab) {
            List<BrowserDownloadEntity> videos = new ArrayList<>();
            if (languageTag(track.getFileName()) == null) return videos;
            for (BrowserDownloadEntity e : tab) {
                if (e != null && CaptureSections.isVideo(e) && track.getFileOrigin().equals(e.getFileOrigin())
                        && SubtitleNames.isBeside(track.getFileUrl(), e.getFileUrl())) {
                    videos.add(e);
                }
            }
            return videos;
        }

        /** A track of a video that is itself listed. */
        private static boolean isListed(@NonNull BrowserDownloadEntity e,
                                        @NonNull Map<Integer, List<BrowserDownloadEntity>> listed) {
            return e.getCaptionOf() != 0 && FileUriHelper.isSubtitle(e.getMimeType())
                    && listed.containsKey(e.getCaptionOf());
        }

        /** What the video's options page lists: the tracks of its own playlist,
         *  then every track of its page no other video claims. */
        @NonNull
        public List<BrowserDownloadEntity> tracksOf(@NonNull BrowserDownloadEntity video) {
            List<BrowserDownloadEntity> tracks = new ArrayList<>(listedOf(video));
            tracks.addAll(mTracks.getOrDefault(video.getFileOrigin(), Collections.emptyList()));
            return tracks;
        }

        /** The tracks that are surely this video's: its playlist lists them,
         *  they are named after its file, or its page has no other video. */
        @NonNull
        List<BrowserDownloadEntity> ownTracksOf(@NonNull BrowserDownloadEntity video) {
            return Integer.valueOf(1).equals(mVideos.get(video.getFileOrigin())) ? tracksOf(video) : listedOf(video);
        }

        private List<BrowserDownloadEntity> listedOf(@NonNull BrowserDownloadEntity video) {
            return mListed.getOrDefault(video.getUid(), Collections.emptyList());
        }

        /**
         * A track its video already offers (the Captions menu, its options
         * page): not an item of the sheet, where it was a second door to one
         * file and cost a whole tile. A track keeps its tile when nothing
         * adds it: its page has no video, or several, or the track names no
         * language (a plain site's .vtt), which "My language" can't match.
         */
        public boolean ridesWithVideo(@NonNull BrowserDownloadEntity e) {
            if (isListed(e, mListed) || mNamed.contains(e.getUid())) return true;
            return FileUriHelper.isSubtitle(e.getMimeType()) && e.getFileOrigin() != null
                    && languageTag(e.getFileName()) != null
                    && Integer.valueOf(1).equals(mVideos.get(e.getFileOrigin()));
        }
    }

    /** The track in the phone's language: its exact tag, then a wider one
     *  ("zh-Hans" on a zh-Hans-CN phone), then any region of it. A person's
     *  before a generated one, whichever region. */
    @Nullable
    static BrowserDownloadEntity pickTrack(@NonNull List<BrowserDownloadEntity> tracks,
                                           @NonNull List<String> languages) {
        BrowserDownloadEntity best = null;
        int bestRank = Integer.MAX_VALUE;
        for (BrowserDownloadEntity track : tracks) {
            String tag = languageTag(track.getFileName());
            int match = tag != null ? match(baseTag(tag), languages) : -1;
            if (match < 0) continue;
            int rank = match + (isAuto(tag) ? 100 : 0);
            if (rank < bestRank) {
                best = track;
                bestRank = rank;
            }
        }
        return best;
    }

    /** How closely a tag names one of the languages: 0 is the
     *  first one's own tag; -1 not at all. */
    private static int match(@NonNull String tag, @NonNull List<String> languages) {
        String t = tag.toLowerCase(Locale.ROOT);
        int closest = -1;
        for (int i = 0; i < languages.size(); i++) {
            String l = languages.get(i).toLowerCase(Locale.ROOT);
            int here = t.equals(l) ? Math.min(i, 1) : l.startsWith(t + "-") ? 1
                    : root(t).equals(root(l)) ? 2 : -1;
            if (here >= 0 && (closest < 0 || here < closest)) closest = here;
        }
        return closest;
    }

    private static String root(@NonNull String tag) {
        int dash = tag.indexOf('-');
        return dash > 0 ? tag.substring(0, dash) : tag;
    }

    /** "Title [en-auto].srt" → "en-auto": the tag GeckoInspectTask puts in a
     *  track's name, the last one there. Null without one. */
    @Nullable
    public static String languageTag(@Nullable String fileName) {
        if (fileName == null) return null;
        Matcher m = LANGUAGE_TAG.matcher(fileName);
        String last = null;
        while (m.find()) last = m.group(1);
        return last;
    }

    /** A generated track. */
    public static boolean isAuto(@Nullable String tag) {
        return tag != null && tag.endsWith(AUTO);
    }

    /** "en-auto" → "en". */
    @NonNull
    public static String baseTag(@NonNull String tag) {
        return isAuto(tag) ? tag.substring(0, tag.length() - AUTO.length()) : tag;
    }

    // ── The line above the list ──────────────────────────────────────────

    /** Whether the Quality menu changes anything in the list shown. */
    public static boolean anyQuality(@NonNull List<CaptureItem> items) {
        for (CaptureItem item : items) if (item.choice.qualityApplies) return true;
        return false;
    }

    /** Whether the Captions menu changes anything in the list shown. */
    public static boolean anyCaptions(@NonNull List<CaptureItem> items) {
        for (CaptureItem item : items) if (item.choice.captionsApply) return true;
        return false;
    }

    /** The same tile: what it states and whether it has options. */
    boolean sameAs(@NonNull CaptureChoice o) {
        return sameStream(stream, o.stream) && uid(caption) == uid(o.caption)
                && captionMissing == o.captionMissing && qualityApplies == o.qualityApplies
                && captionsApply == o.captionsApply && options == o.options;
    }

    private static boolean sameStream(@Nullable StreamEntity a, @Nullable StreamEntity b) {
        if (a == null || b == null) return a == b;
        return a.getWidth() == b.getWidth() && a.getHeight() == b.getHeight()
                && java.util.Objects.equals(a.getInfo(), b.getInfo())
                && java.util.Objects.equals(a.getStreamUrl(), b.getStreamUrl());
    }

    private static int uid(@Nullable BrowserDownloadEntity e) {
        return e != null ? e.getUid() : -1;
    }
}
