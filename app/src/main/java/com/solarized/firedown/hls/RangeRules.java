package com.solarized.firedown.hls;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.HttpUrl;
import okhttp3.Response;

/**
 * What each server has said about Range, for one download. Most serve both
 * kinds of request; two kinds do not, and each is found out by one more
 * request, never more:
 * <ul>
 * <li>one that serves only ranged requests refuses a bare GET (403, 404 or
 *     416: the browser's media element always sends {@code bytes=0-}). Asked
 *     once with that range;</li>
 * <li>one that serves no range refuses it with a 416. Asked once without, and
 *     read through to the place.</li>
 * </ul>
 * The answer holds for the server's other files: a recording whose segments
 * are gone must not ask twice for each.
 *
 * <p>Not an interceptor: what comes back without the Range starts at another
 * byte, which only the reader that asked can put right.
 */
final class RangeRules {

    private enum Rule {
        /** Nothing said yet. */
        UNKNOWN,
        /** A bare GET was refused and {@code bytes=0-} served. */
        REQUIRED,
        /** A bare GET was refused and so was {@code bytes=0-}: the refusal is about something else. */
        NOT_REQUIRED,
        /** Some files are served only by Range and others only without: each is asked for itself. */
        MIXED,
        /** A Range was refused, and the bare GET served. */
        REFUSED
    }

    /** Files of a {@link Rule#MIXED} server refused both ways are remembered, the newest this many. */
    private static final int MAX_REFUSED = 256;

    private final Map<String, Rule> rules = new ConcurrentHashMap<>();
    /** A live segment asked for until it is there, or gone, is not asked twice each time. */
    private final Set<String> refusedBothWays = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<String, Boolean>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_REFUSED;
                }
            }));

    private Rule rule(HttpUrl url) {
        return rules.getOrDefault(server(url), Rule.UNKNOWN);
    }

    private static String server(HttpUrl url) {
        return url.host() + ':' + url.port();
    }

    /** A request for the whole file goes out as {@code bytes=0-}. */
    boolean needsRange(HttpUrl url) {
        return rule(url) == Rule.REQUIRED;
    }

    /** A request for a part of the file goes out without its Range. */
    boolean refusesRange(HttpUrl url) {
        return rule(url) == Rule.REFUSED;
    }

    /** Whether a bare GET answered {@code code} is worth one more try with {@code bytes=0-}. */
    boolean askRanged(HttpUrl url, int code) {
        Rule r = rule(url);
        return (code == 403 || code == 404 || code == 416) && (r == Rule.UNKNOWN
                || r == Rule.MIXED && !refusedBothWays.contains(url.toString()));
    }

    /** Whether {@code bytes=0-}, sent because of the rule, refused, is worth one more try without. */
    boolean doubtsRange(HttpUrl url, int code) {
        return code >= 400 && code < 500 && rule(url) == Rule.REQUIRED;
    }

    /** That one was served: the rule does not hold for the whole server. */
    void servedBareToo(HttpUrl url) {
        rules.put(server(url), Rule.MIXED);
    }

    /**
     * Whether a request from {@code offset} on, answered {@code r}, is worth one
     * more try without its Range. Not when the file ends before the offset.
     */
    boolean askBare(HttpUrl url, Response r, long offset) {
        long total = HttpReader.rangeTotal(r.header("Content-Range"));
        return r.code() == 416 && !(total >= 0 && total <= offset) && !refusesRange(url) && !needsRange(url);
    }

    /** What the one more try with {@code bytes=0-} came to. */
    void ranged(HttpUrl url, boolean served) {
        if (rule(url) == Rule.UNKNOWN) {
            rules.put(server(url), served ? Rule.REQUIRED : Rule.NOT_REQUIRED);
        } else if (!served) {
            refusedBothWays.add(url.toString());
        }
    }

    /** The bare GET was served where the Range was refused, and it reached the place. */
    void servedBare(HttpUrl url) {
        rules.put(server(url), Rule.REFUSED);
    }
}
