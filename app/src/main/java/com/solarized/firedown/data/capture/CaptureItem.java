package com.solarized.firedown.data.capture;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.solarized.firedown.data.entity.BrowserDownloadEntity;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * One item of the Captured sheet. What the page shown now has is the big part:
 * every capture but an image is a TILE, the Downloads grid tile itself (same
 * layout file, title and "VIDEO · 2:01 · CC 1" over the picture), images are
 * SQUARES under an "Images / N files" HEADER. What the tab's earlier pages
 * have is a quiet list below it: the EARLIER heading, then a ROW each (the
 * Downloads list's shape), and their images as squares; a long one shows its
 * first few until the heading's "Show all" or the last square's "+27". The
 * view model builds this list
 * ({@link CaptureSections#build}) so the section structure, the per-item
 * presentation flags and the download marks land in ONE submit. There are no
 * filter chips: the list's own order (video, audio, other, then the images
 * under their header) does what they did, and selecting a whole section is
 * the Images header's check.
 */
public final class CaptureItem {

    public static final int TYPE_SQUARE = 1;
    public static final int TYPE_HEADER = 2;
    public static final int TYPE_EARLIER = 3;
    public static final int TYPE_TILE = 4;
    public static final int TYPE_ROW = 5;

    /** Captures from the page the tab shows now. */
    public static final int GROUP_CURRENT = 0;
    /** Captures from earlier pages of the same tab (every capture, when the
     *  tab shows no page). */
    public static final int GROUP_EARLIER = 1;

    public final int type;
    public final int group;
    /** The capture; null for a heading. */
    @Nullable public final BrowserDownloadEntity entity;
    /** Name the capture's site on its row: only when the earlier pages span
     *  more than one (with one, their heading names it). */
    public final boolean showDomain;
    /** The page shown now caught this one video and no other: on a
     *  two-column grid the tile spans the row (BrowserOptionAdapter#spanSize),
     *  so a single-video page doesn't leave half a row empty beside it. False
     *  for a page with several videos (none is "the" video) and for every other
     *  kind of tile. */
    public final boolean onlyVideo;
    /** A square that stands for this many pictures, its own included: the last
     *  of the line a short list shows. Covered with "+27", a tap shows them
     *  all; it is never downloaded or selected. 0 for any other square. */
    public final int more;
    /** A heading's count: the earlier group's captures, or an images header's. */
    public final int count;
    /** A video's label is its play mark alone: some video of the list has
     *  options or states its captions and needs the room the word takes, and
     *  a page's videos are labelled alike. */
    public final boolean markOnly;
    /** What a tap on the capture saves, and whether it has options. */
    @NonNull public final CaptureChoice choice;
    /** What the download table says about this capture, or null. */
    @Nullable public final CaptureMark mark;
    /** Every earlier capture is listed, not only the first few. */
    public final boolean open;
    /** There are more earlier captures than a short list shows. */
    public final boolean many;
    /** The heading has "Show all" / "Show less": there are many, and something
     *  of the page shown now sits above them. Without that they are all the
     *  list holds, always shown (see {@link CaptureSections#earlierOpen}). */
    public final boolean toggles;
    /** The earlier pages' sites, in order of first appearance. */
    @NonNull public final List<String> domains;

    private CaptureItem(int type, int group, @Nullable BrowserDownloadEntity entity,
                        boolean showDomain, boolean onlyVideo, int more, boolean markOnly,
                        int count, @NonNull CaptureChoice choice,
                        @Nullable CaptureMark mark, boolean open, boolean many, boolean toggles,
                        @NonNull List<String> domains) {
        this.type = type;
        this.group = group;
        this.entity = entity;
        this.showDomain = showDomain;
        this.onlyVideo = onlyVideo;
        this.more = more;
        this.markOnly = markOnly;
        this.count = count;
        this.choice = choice;
        this.mark = mark;
        this.open = open;
        this.many = many;
        this.toggles = toggles;
        this.domains = domains;
    }

    private static CaptureItem capture(int type, @NonNull BrowserDownloadEntity entity, int group,
                                       boolean showDomain, boolean onlyVideo, int more, boolean markOnly,
                                       @NonNull CaptureChoice choice, @Nullable CaptureMark mark) {
        return new CaptureItem(type, group, entity, showDomain, onlyVideo, more, markOnly, 0,
                choice, mark, false, false, false, Collections.emptyList());
    }

    /** Anything but an image on the page shown now: a video, its audio, a
     *  subtitle track, a file. */
    public static CaptureItem tile(@NonNull BrowserDownloadEntity entity, boolean onlyVideo, boolean markOnly,
                                   @NonNull CaptureChoice choice, @Nullable CaptureMark mark) {
        return capture(TYPE_TILE, entity, GROUP_CURRENT, false, onlyVideo, 0, markOnly, choice, mark);
    }

    /** The same on an earlier page. */
    public static CaptureItem row(@NonNull BrowserDownloadEntity entity, boolean showDomain,
                                  @NonNull CaptureChoice choice, @Nullable CaptureMark mark) {
        return capture(TYPE_ROW, entity, GROUP_EARLIER, showDomain, false, 0, false, choice, mark);
    }

    public static CaptureItem square(@NonNull BrowserDownloadEntity entity, int group, int more,
                                     @Nullable CaptureMark mark) {
        return capture(TYPE_SQUARE, entity, group, false, false, more, false, CaptureChoice.NONE, mark);
    }

    public static CaptureItem header(int group, int count) {
        return new CaptureItem(TYPE_HEADER, group, null, false, false, 0, false, count, CaptureChoice.NONE, null,
                false, false, false, Collections.emptyList());
    }

    /** "Earlier in this tab". */
    public static CaptureItem earlier(int count, boolean open, boolean many, boolean toggles,
                                      @NonNull List<String> domains) {
        return new CaptureItem(TYPE_EARLIER, GROUP_EARLIER, null, false, false, 0, false, count, CaptureChoice.NONE,
                null, open, many, toggles, domains);
    }

    public boolean isCapture() {
        return entity != null;
    }

    /** The capture's uid, or -1 for a heading. */
    public int uid() {
        return entity != null ? entity.getUid() : -1;
    }

    /** Identity for the differ: a capture is itself across emissions; a
     *  header is its group's header; there is one earlier heading. */
    public boolean sameItemAs(@NonNull CaptureItem other) {
        if (type != other.type) return false;
        if (entity != null && other.entity != null) {
            return entity.getUid() == other.entity.getUid();
        }
        return group == other.group;
    }

    /** Everything but the entity's own fields (the entity differ compares
     *  those) and the mark. */
    public boolean samePresentationAs(@NonNull CaptureItem other) {
        return showDomain == other.showDomain
                && onlyVideo == other.onlyVideo
                && more == other.more
                && markOnly == other.markOnly
                && count == other.count
                && choice.sameAs(other.choice)
                && group == other.group
                && open == other.open
                && many == other.many
                && toggles == other.toggles
                && domains.equals(other.domains);
    }

    public boolean sameMarkAs(@NonNull CaptureItem other) {
        return Objects.equals(mark, other.mark);
    }
}
