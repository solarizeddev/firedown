package com.solarized.firedown.data.capture;

import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.data.entity.BrowserDownloadEntity;
import com.solarized.firedown.data.entity.CaptureDownloadState;
import com.solarized.firedown.media.StreamEntity;
import com.solarized.firedown.utils.FileUriHelper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The Captured sheet's section rules, as pure functions the view model calls
 * on every emission (see {@link CaptureItem} for the layout they produce).
 */
public final class CaptureSections {

    /**
     * Ceiling on the origins one status query binds. SQLite before 3.32 (every
     * Android below 11) refuses more than 999 bound variables, and a single
     * statement with more fails outright rather than degrading. Past this many
     * distinct pages in one tab's capture list the marks simply stop for the
     * oldest ones.
     */
    public static final int MAX_ORIGINS = 900;

    private CaptureSections() {
    }

    /** An image capture renders as a square, GIF and SVG included: they sit
     *  among the images, labelled on their square. */
    public static boolean isSquare(@NonNull BrowserDownloadEntity e) {
        return FileUriHelper.isImage(e.getMimeType());
    }

    /** Everything else renders as a tile: the Downloads grid tile, for a
     *  video, its audio, a subtitle track or any other file alike. */
    public static boolean isTile(@NonNull BrowserDownloadEntity e) {
        return !isSquare(e);
    }

    /** A video (HLS/DASH manifests included: isVideo knows their mime types).
     *  Not an audio capture in a video container (the entity's audio flag, an
     *  m4a served as video/mp4) nor an audio playlist (audio/mpegurl, which
     *  isVideo also accepts): those rank with the audio, carry no caption
     *  count and are named "Audio on …" when their name is a filename. */
    public static boolean isVideo(@NonNull BrowserDownloadEntity e) {
        return !isAudioCapture(e) && FileUriHelper.isVideo(e.getMimeType());
    }

    public static boolean isAudioCapture(@NonNull BrowserDownloadEntity e) {
        return e.isAudio() || FileUriHelper.isAudio(e.getMimeType());
    }

    /**
     * Order inside a group: the video first, then its audio, its subtitles,
     * any other file, and the images last — the media are what a visit to the
     * sheet is usually for, and the images sit as one block below them instead
     * of interleaving. Ranks 0–3 are all tiles, so a video and its audio sit
     * side by side on one line (its subtitles too, when they have no door:
     * see {@link CaptureChoice.Captions#ridesWithVideo}).
     */
    public static int typeRank(@NonNull BrowserDownloadEntity e) {
        String mime = e.getMimeType();
        if (isVideo(e)) return 0;
        if (isAudioCapture(e)) return 1;
        if (FileUriHelper.isSubtitle(mime)) return 2;
        if (FileUriHelper.isImage(mime)) return 4;
        return 3;
    }

    /** The rows a short earlier list shows at most. */
    public static final int EARLIER_ROWS = 3;

    /**
     * What the sheet lists: the page's captures, then the earlier pages'. A
     * long earlier list is short until the user opens it: its first
     * {@link #EARLIER_ROWS} rows and one line of its pictures. Taken from the
     * whole group and not from what the limit left, so a busy page above
     * doesn't empty it.
     *
     * @param current      the page's captures, sorted
     * @param earlier      the earlier pages', sorted ({@link #typeRank}: the
     *                     pictures last)
     * @param open         every earlier capture is wanted
     * @param pictureLine  the pictures on one line of this screen
     * @param limit        at most this many of the page's, and of the earlier
     *                     pictures (0: all). The earlier rows are never cut:
     *                     the pictures follow them, and "+27" promises those.
     */
    @NonNull
    public static List<BrowserDownloadEntity> shown(@NonNull List<BrowserDownloadEntity> current,
                                                    @NonNull List<BrowserDownloadEntity> earlier,
                                                    boolean open, int pictureLine, int limit) {
        int all = limit > 0 ? limit : Integer.MAX_VALUE;
        List<BrowserDownloadEntity> out = new ArrayList<>(current.subList(0, Math.min(all, current.size())));
        int mostRows = open ? Integer.MAX_VALUE : EARLIER_ROWS;
        int mostPictures = open ? all : pictureLine;
        int rows = 0;
        int pictures = 0;
        for (BrowserDownloadEntity e : earlier) {
            if (isSquare(e) ? pictures++ < mostPictures : rows++ < mostRows) out.add(e);
        }
        return out;
    }

    /**
     * The sheet's items for the captures {@link #shown} picked: the current
     * page's tiles, then an "Images" header and its squares; then the earlier
     * pages' heading, their captures as rows, and their pictures as squares.
     * The past is a quiet list, so nothing of it looks like the page's own.
     *
     * @param shown          captures to show, group by group and then by
     *                       {@link #typeRank}
     * @param isCurrent      whether a capture belongs to the page shown now
     * @param isOtherItem    whether a capture of the current page is another
     *                       item of the site (a swipe feed's next clip, loaded
     *                       ahead): never the page's one big video, and it
     *                       doesn't keep the page's own from being it
     * @param currentImages  images in the current group BEFORE the limit, so
     *                       the header's count doesn't grow as the user
     *                       scrolls more in
     * @param earlier        the earlier group's facts, before the limit too
     * @param marks          download marks by capture uid
     * @param choice         what a tap on a capture saves
     */
    @NonNull
    public static List<CaptureItem> build(@NonNull List<BrowserDownloadEntity> shown,
                                          @NonNull Predicate<BrowserDownloadEntity> isCurrent,
                                          @NonNull Predicate<BrowserDownloadEntity> isOtherItem,
                                          int currentImages,
                                          @NonNull Earlier earlier,
                                          @NonNull Map<Integer, CaptureMark> marks,
                                          @NonNull Function<BrowserDownloadEntity, CaptureChoice> choice) {
        List<CaptureItem> out = new ArrayList<>(shown.size() + 3);
        boolean multiSite = earlier.domains.size() > 1;
        // The page's videos, counted in what is shown: its videos lead it
        // (typeRank), so a list limit cuts them only past the limit itself,
        // never down to a misleading one.
        int currentVideos = 0;
        // The tiles of a page are labelled alike; a row has room for the word.
        boolean markOnly = false;
        Map<Integer, CaptureChoice> choices = new HashMap<>();
        for (BrowserDownloadEntity e : shown) {
            if (isSquare(e)) continue;
            CaptureChoice c = choice.apply(e);
            choices.put(e.getUid(), c);
            if (!isCurrent.test(e)) continue;
            if (isVideo(e) && !isOtherItem.test(e)) currentVideos++;
            markOnly |= c.options || c.caption != null || c.captionMissing;
        }
        int group = -1;
        boolean headerAdded = false;
        int pictures = 0;
        for (BrowserDownloadEntity e : shown) {
            int g = isCurrent.test(e) ? CaptureItem.GROUP_CURRENT : CaptureItem.GROUP_EARLIER;
            if (g != group) {
                group = g;
                headerAdded = false;
                if (g == CaptureItem.GROUP_EARLIER) out.add(earlier.toItem());
            }
            CaptureMark mark = marks.get(e.getUid());
            CaptureChoice saves = choices.getOrDefault(e.getUid(), CaptureChoice.NONE);
            if (isSquare(e)) {
                int more = 0;
                if (g == CaptureItem.GROUP_EARLIER) {
                    // One line of pictures needs no header of its own.
                    headerAdded |= !earlier.open || earlier.images <= earlier.pictureLine;
                    pictures++;
                    if (!earlier.open && pictures == earlier.pictureLine && earlier.images > pictures) {
                        more = earlier.images - pictures + 1;
                    }
                }
                if (!headerAdded) {
                    out.add(CaptureItem.header(g, g == CaptureItem.GROUP_CURRENT ? currentImages : earlier.images));
                    headerAdded = true;
                }
                out.add(CaptureItem.square(e, g, more, mark));
            } else if (g == CaptureItem.GROUP_EARLIER) {
                out.add(CaptureItem.row(e, multiSite, saves, mark));
            } else {
                boolean onlyVideo = currentVideos == 1 && isVideo(e) && !isOtherItem.test(e);
                out.add(CaptureItem.tile(e, onlyVideo, markOnly && !onlyVideo && isVideo(e), saves, mark));
            }
        }
        return out;
    }

    /**
     * The positions of the squares an "Images" header heads: every square
     * that follows it until the next item that is not one (the earlier pages'
     * heading, or the end). Empty for anything but a header. The header's select check
     * selects exactly these, and a square's own toggle repaints the header it
     * finds through {@link #headerAbove}.
     */
    @NonNull
    public static List<Integer> squaresUnder(@NonNull List<CaptureItem> items, int header) {
        if (header < 0 || header >= items.size()
                || items.get(header).type != CaptureItem.TYPE_HEADER) {
            return Collections.emptyList();
        }
        List<Integer> out = new ArrayList<>();
        for (int i = header + 1; i < items.size(); i++) {
            if (items.get(i).type != CaptureItem.TYPE_SQUARE) break;
            out.add(i);
        }
        return out;
    }

    /** The header heading a square, or -1: the nearest header above it with
     *  nothing but squares between them. */
    public static int headerAbove(@NonNull List<CaptureItem> items, int position) {
        if (position < 0 || position >= items.size()
                || items.get(position).type != CaptureItem.TYPE_SQUARE) {
            return -1;
        }
        for (int i = position - 1; i >= 0; i--) {
            int type = items.get(i).type;
            if (type == CaptureItem.TYPE_HEADER) return i;
            if (type != CaptureItem.TYPE_SQUARE) return -1;
        }
        return -1;
    }

    /** A media file extension, as the catcher names a capture after its URL. */
    private static final Pattern MEDIA_EXTENSION = Pattern.compile(
            "\\.(?:mp4|m4v|mov|webm|mkv|avi|m3u8|mpd|ts|mp3|m4a|aac|wav|flac|ogg|opus)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BARE_TOKEN = Pattern.compile("[a-z0-9]{1,16}");
    private static final Pattern WHITESPACE = Pattern.compile("\\s");

    /**
     * Whether a capture's name is a filename rather than a title: what an
     * embedded player's capture is called when the page names nothing better
     * ("src", "master.m3u8", "6aaaf5204d3859992c30a380.mp4", "videoplayback").
     * Such a tile reads "Video on news.example" instead. The rule after
     * stripping a media extension: no whitespace, and either a long token with
     * digits in it (a hash or an id — the catcher's isFilenameLikeTitle test)
     * or one short lowercase word (a URL segment). A name with a space, a
     * capital or a separator is somebody's title and is kept.
     */
    public static boolean isFilenameLike(@Nullable String name) {
        if (name == null) return true;
        String s = MEDIA_EXTENSION.matcher(name.trim()).replaceFirst("").trim();
        if (s.isEmpty()) return true;
        if (WHITESPACE.matcher(s).find()) return false;
        int digits = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) digits++;
        }
        if (s.length() >= 12 && digits >= 3) return true;
        return BARE_TOKEN.matcher(s).matches();
    }

    /** The earlier group's facts, taken BEFORE the limit. */
    public static final class Earlier {
        public final int total;
        public final int images;
        public final boolean open;
        /** Something of the page shown now sits above the earlier captures. */
        public final boolean belowPage;
        /** The pictures on one line of this screen. */
        public final int pictureLine;
        @NonNull public final List<String> domains;

        public Earlier(int total, int images, boolean open, boolean belowPage, int pictureLine,
                       @NonNull List<String> domains) {
            this.total = total;
            this.images = images;
            this.open = open;
            this.belowPage = belowPage;
            this.pictureLine = pictureLine;
            this.domains = domains;
        }

        public static final Earlier NONE = new Earlier(0, 0, false, false, 1, Collections.emptyList());

        CaptureItem toItem() {
            boolean many = total - images > EARLIER_ROWS || images > pictureLine;
            return CaptureItem.earlier(total, open, many, many && belowPage, domains);
        }
    }

    /**
     * Whether every earlier capture is shown. Always when nothing of the page
     * shown now is listed (no page, or nothing caught yet): they are then all
     * the list holds. Otherwise the user's choice, the short list until they
     * make one.
     *
     * @param choice       the user's last tap, or null before any
     * @param currentTotal the page's captures in the list
     */
    public static boolean earlierOpen(@Nullable Boolean choice, int currentTotal) {
        return currentTotal == 0 || Boolean.TRUE.equals(choice);
    }

    /** Distinct non-empty origins of the given captures, in order, capped at
     *  {@link #MAX_ORIGINS}: the status query's bound list. */
    @NonNull
    public static List<String> origins(@Nullable Collection<BrowserDownloadEntity> captures) {
        if (captures == null || captures.isEmpty()) return Collections.emptyList();
        Set<String> origins = new LinkedHashSet<>();
        for (BrowserDownloadEntity e : captures) {
            if (e == null) continue;
            String origin = e.getFileOrigin();
            if (!TextUtils.isEmpty(origin)) {
                origins.add(origin);
                if (origins.size() >= MAX_ORIGINS) break;
            }
        }
        return new ArrayList<>(origins);
    }

    /** The status rows as one mark per download URL; two rows for one URL
     *  (a retry beside the failed attempt) keep the stronger mark. */
    @NonNull
    public static Map<String, CaptureMark> marksByUrl(@Nullable List<CaptureDownloadState> rows) {
        return marksByUrl(rows, null);
    }

    /** As {@link #marksByUrl(List)}, a running row taking its live progress
     *  from {@code live} (a tick is no longer a row write): its percentage
     *  and live flag — never over the row's "Finishing…". */
    public static Map<String, CaptureMark> marksByUrl(@Nullable List<CaptureDownloadState> rows,
                                                      @Nullable com.solarized.firedown.data.repository.LiveProgressStore live) {
        if (rows == null || rows.isEmpty()) return Collections.emptyMap();
        Map<String, CaptureMark> byUrl = new HashMap<>();
        for (CaptureDownloadState row : rows) {
            if (row == null || TextUtils.isEmpty(row.url)) continue;
            int progress = row.progress;
            boolean isLive = row.live;
            com.solarized.firedown.data.repository.LiveProgressStore.Live l = live != null ? live.get(row.uid) : null;
            if (l != null && row.status == com.solarized.firedown.data.Download.PROGRESS
                    && row.progress != com.solarized.firedown.data.Download.PROCESSING_PROGRESS) {
                progress = l.percent;
                isLive = l.live;
            }
            CaptureMark mark = CaptureMark.fromRow(row.status, progress, isLive, row.errorType,
                    row.resolution);
            if (mark != null) {
                byUrl.put(row.url, CaptureMark.stronger(byUrl.get(row.url), mark));
            }
        }
        return byUrl;
    }

    /**
     * The mark of each capture, by uid. A download stores the URL it fetched,
     * which is the capture's own URL or, for a capture with quality variants,
     * the URL of the variant that was picked ({@code DownloadRequest.from}
     * swaps it in). So a capture matches on its URL plus every variant's; a
     * YouTube download keeps the capture URL (its variants carry no URL of
     * their own) and matches on the first.
     */
    @NonNull
    public static Map<Integer, CaptureMark> marksByUid(@Nullable Collection<BrowserDownloadEntity> captures,
                                                       @NonNull Map<String, CaptureMark> byUrl) {
        if (captures == null || captures.isEmpty() || byUrl.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Integer, CaptureMark> byUid = new HashMap<>();
        for (BrowserDownloadEntity e : captures) {
            if (e == null) continue;
            CaptureMark mark = byUrl.get(e.getFileUrl());
            List<StreamEntity> streams = e.getStreams();
            if (streams != null) {
                for (StreamEntity stream : streams) {
                    String url = stream != null ? stream.getStreamUrl() : null;
                    if (!TextUtils.isEmpty(url)) {
                        mark = CaptureMark.stronger(mark, byUrl.get(url));
                    }
                }
            }
            if (mark != null) {
                byUid.put(e.getUid(), mark);
            }
        }
        return byUid;
    }

    /**
     * Counts for the batch summary card. A capture with no row yet is pending:
     * the engine inserts its row a moment after the dispatch.
     */
    @NonNull
    public static BatchSummary summarize(@NonNull Collection<Integer> uids,
                                         @NonNull Map<Integer, CaptureMark> marks) {
        int saved = 0;
        int downloading = 0;
        int pending = 0;
        int failed = 0;
        int percentSum = 0;
        for (Integer uid : uids) {
            CaptureMark mark = marks.get(uid);
            if (mark == null || mark.state == CaptureMark.PENDING) {
                pending++;
            } else if (mark.state == CaptureMark.PROGRESS) {
                downloading++;
                percentSum += mark.indeterminate ? 0 : mark.percent;
            } else if (mark.state == CaptureMark.SAVED) {
                saved++;
                percentSum += 100;
            } else {
                failed++;
                percentSum += 100;
            }
        }
        int total = uids.size();
        int percent = total > 0 ? percentSum / total : 0;
        return new BatchSummary(total, saved, downloading, pending, failed, percent);
    }

    /** What the batch card says: "Saved 3 of 20 · 4 downloading · 13 pending". */
    public static final class BatchSummary {
        public final int total;
        public final int saved;
        public final int downloading;
        public final int pending;
        public final int failed;
        /** Overall progress for the card's bar, 0–100: each finished item
         *  (saved or failed) counts whole, each running one by its percent. */
        public final int percent;

        BatchSummary(int total, int saved, int downloading, int pending, int failed, int percent) {
            this.total = total;
            this.saved = saved;
            this.downloading = downloading;
            this.pending = pending;
            this.failed = failed;
            this.percent = percent;
        }

        public boolean isDone() {
            return downloading == 0 && pending == 0;
        }
    }
}
