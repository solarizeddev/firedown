package com.solarized.firedown.utils;

import androidx.annotation.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The tags a download's file carries (FFmpeg's output metadata dictionary,
 * downloader.c, the SABR muxer's udta (Fmp4Muxer.tagsBox) and the Java
 * writers: Mp4FileWriter, the audio extraction's ID3 and Vorbis comments):
 * {@code title}, the capture's full title (the row's file_title: the file
 * name may be cut, this keeps up to {@link #MAX_TITLE_CHARS}), and
 * {@code artist}, its author (an X post's "@handle", a YouTube channel).
 *
 * Only for a capture a page or parser titled: a URL slug or a page's generic
 * text never becomes a title or an artist. Never the page URL — the file
 * travels (share, P2P, backup) and a status URL names an account. Nothing
 * for MPEG-TS, where the title becomes the stream's service name: 255 bytes
 * at most, and a longer one fails the muxer's header.
 */
public final class MediaTags {

    /** Longest description taken as an author: one line, a name, not a text. */
    public static final int AUTHOR_MAX_CHARS = 80;

    /** Longest title written as a tag. */
    public static final int MAX_TITLE_CHARS = 2000;

    private MediaTags() {}

    /** Whether a description reads as an author: one short line. */
    public static boolean isAuthor(@Nullable String description) {
        if (description == null) return false;
        String t = description.trim();
        return !t.isEmpty() && t.length() <= AUTHOR_MAX_CHARS && t.indexOf('\n') < 0;
    }

    /**
     * @param title       the capture's full title, null when the name was not
     *                    a page's or a parser's (then nothing is written)
     * @param description the capture's description (written as the artist
     *                    only when it reads as an author)
     * @param outputPath  the output file (MPEG-TS gets no tags)
     * @return the tags, or null for none
     */
    @Nullable
    public static Map<String, String> of(@Nullable String title, @Nullable String description,
                                         @Nullable String outputPath) {
        if (outputPath != null && outputPath.toLowerCase(Locale.ROOT).endsWith(".ts")) return null;
        String t = title != null ? title.trim() : "";
        if (t.isEmpty()) return null;
        // The same cap as the row's file_title (DownloadTask.MAX_TITLE_CHARS).
        t = FileUriHelper.shortenAtWord(t, MAX_TITLE_CHARS);
        Map<String, String> tags = new HashMap<>();
        tags.put("title", t);
        if (isAuthor(description) && !description.trim().equals(t)) {
            tags.put("artist", description.trim());
        }
        return tags;
    }
}
