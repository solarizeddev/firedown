package com.solarized.firedown.data.capture;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a subtitle file's address says when nothing else does: its language
 * ("Film.pt-BR.srt", "subs/en.vtt") and the video file it lies beside
 * ("Film.de.srt" next to "Film.mp4").
 *
 * <p>The language is read only after a dot, or when it is the whole name:
 * after a hyphen it may be a word of a title ("as-it-is.vtt").
 *
 * <p>Pure: no Android, so the capture harness runs it.
 */
public final class SubtitleNames {

    private SubtitleNames() {
    }

    private static final Pattern EXTENSION = Pattern.compile("\\.[A-Za-z0-9]{2,4}$");

    /** "Film.en", "Film.pt_br": a name, then a language with an optional script or region. */
    private static final Pattern AFTER_NAME = Pattern.compile(
            "(.+)\\.([A-Za-z]{2,3})(?:[-_]([A-Za-z]{4}|[A-Za-z]{2}|\\d{3}))?");

    /** "en", "pt-BR" and nothing else. Stricter: "cat" and "my-film" are words. */
    private static final Pattern WHOLE_NAME = Pattern.compile(
            "()([A-Za-z]{2})(?:[-_]([A-Z][a-z]{3}|[A-Z]{2}|\\d{3}))?");

    /** Two-letter codes by themselves and by their three-letter ones. */
    private static final Map<String, String> LANGUAGES = languages();

    private static Map<String, String> languages() {
        Map<String, String> out = new HashMap<>();
        for (String two : Locale.getISOLanguages()) {
            out.put(two, two);
            try {
                out.put(new Locale(two).getISO3Language(), two);
            } catch (MissingResourceException ignored) {
                // No three-letter code on this phone.
            }
        }
        return out;
    }

    /** The language the file's name ends in, as BCP 47 ("pt-BR"); null without one. */
    @Nullable
    public static String language(@Nullable String url) {
        Matcher m = named(url);
        if (m == null) return null;
        String code = LANGUAGES.get(m.group(2).toLowerCase(Locale.ROOT));
        return Locale.forLanguageTag(m.group(3) == null ? code : code + "-" + m.group(3)).toLanguageTag();
    }

    /** The file's name without its language and extension ("Film"); null when
     *  it names no language or nothing but one. */
    @Nullable
    public static String title(@Nullable String url) {
        Matcher m = named(url);
        return m != null && !m.group(1).isEmpty() ? m.group(1) : null;
    }

    /** Whether the subtitle lies beside the video under the video's own name. */
    public static boolean isBeside(@Nullable String subtitleUrl, @Nullable String videoUrl) {
        String title = title(subtitleUrl);
        return title != null && title.equals(baseName(videoUrl))
                && folder(subtitleUrl).equals(folder(videoUrl));
    }

    @Nullable
    private static Matcher named(@Nullable String url) {
        String name = baseName(url);
        if (name == null) return null;
        Matcher m = (name.indexOf('.') < 0 ? WHOLE_NAME : AFTER_NAME).matcher(name);
        return m.matches() && LANGUAGES.containsKey(m.group(2).toLowerCase(Locale.ROOT)) ? m : null;
    }

    /** The decoded last segment without its extension; null when it has none. */
    @Nullable
    private static String baseName(@Nullable String url) {
        String path = path(url);
        if (path == null) return null;
        String name = decode(path.substring(path.lastIndexOf('/') + 1));
        Matcher extension = EXTENSION.matcher(name);
        return extension.find() && extension.start() > 0 ? name.substring(0, extension.start()) : null;
    }

    /** Host and directory, scheme left out. */
    @NonNull
    private static String folder(@Nullable String url) {
        String path = path(url);
        if (path == null) return "";
        int scheme = path.indexOf("://");
        int from = scheme < 0 ? 0 : scheme + 3;
        int slash = path.indexOf('/', from);
        if (slash < 0) return path.substring(from);
        return path.substring(from, slash).toLowerCase(Locale.ROOT)
                + decode(path.substring(slash, path.lastIndexOf('/') + 1));
    }

    @Nullable
    private static String path(@Nullable String url) {
        return url == null ? null : url.split("[?#]", 2)[0];
    }

    @NonNull
    private static String decode(@NonNull String s) {
        try {
            return s.indexOf('%') < 0 ? s
                    : URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8.name());
        } catch (IllegalArgumentException | UnsupportedEncodingException e) {
            return s;
        }
    }
}
