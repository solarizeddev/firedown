package com.solarized.firedown.sabr;


import androidx.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The n the page's OWN player sent for a stream, keyed by the stream's
 * session ({@code ei}). The player transforms n with its own code, so its
 * value is right for any player build and locale, where our solver can miss
 * a build. The YouTube extension reports it from the player's first stream
 * request (a muted start, so no press of play); every SABR request of a
 * stream with the same {@code ei} then carries it. Bounded, newest wins.
 */
public final class PagePlayerN {

    private static final int MAX = 64;
    /** How long a refused request waits for the page player's n to arrive. */
    static final long WAIT_MS = 10_000;
    /** How long a download's start waits for it when none is known yet. */
    static final long START_WAIT_MS = 6_000;

    /** Asks the YouTube extension to have the stream's tab player send its n
     *  (set by the browser runtime; null in tests). */
    private static volatile java.util.function.Consumer<String> sPrimer;
    /** Streams whose tab cannot deliver an n (closed, moved on, no player). */
    private static final java.util.Set<String> UNAVAILABLE = java.util.Collections.newSetFromMap(
            new LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX;
                }
            });

    public static void setPrimer(@Nullable java.util.function.Consumer<String> primer) {
        sPrimer = primer;
    }

    /** Asks for the page player's n for {@code url}'s stream, unless known or unavailable. */
    static void requestPrime(@Nullable String url) {
        String ei = param(url, "ei");
        java.util.function.Consumer<String> primer = sPrimer;
        if (ei == null) return;
        if (primer == null) {
            // Nothing to ask (no browser runtime): no n can come, don't wait.
            markUnavailable(ei);
            return;
        }
        synchronized (BY_EI) {
            if (BY_EI.containsKey(ei) || UNAVAILABLE.contains(ei)) return;
        }
        primer.accept(ei);
    }

    /** A new download of the stream may find its tab ready now (the page
     *  loaded, the user came back): an earlier "no n will come" is dropped. */
    static void clearUnavailable(@Nullable String url) {
        String ei = param(url, "ei");
        if (ei == null) return;
        synchronized (BY_EI) {
            UNAVAILABLE.remove(ei);
        }
    }

    /** The extension answered that no n will come for this stream. */
    public static void markUnavailable(@Nullable String ei) {
        if (ei == null || ei.isEmpty()) return;
        synchronized (BY_EI) {
            UNAVAILABLE.add(ei);
            BY_EI.notifyAll();
        }
    }

    private static final Map<String, String> BY_EI = new LinkedHashMap<String, String>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX;
        }
    };

    private PagePlayerN() {}

    public static void remember(@Nullable String ei, @Nullable String n) {
        if (ei == null || ei.isEmpty() || n == null || n.isEmpty() || n.length() > 200) return;
        synchronized (BY_EI) {
            BY_EI.put(ei, n);
            UNAVAILABLE.remove(ei);
            BY_EI.notifyAll();
        }
    }

    @Nullable
    static String forUrl(@Nullable String url) {
        String ei = param(url, "ei");
        if (ei == null) return null;
        synchronized (BY_EI) {
            return BY_EI.get(ei);
        }
    }

    /** {@code url} with the page player's n, when it sent one for this stream. */
    static String apply(String url) {
        String n = forUrl(url);
        if (n == null) return url;
        String current = param(url, "n");
        if (n.equals(current)) return url;
        return replaceParam(url, "n", n);
    }

    /** Waits up to {@code ms} for the page player's n for {@code url}'s stream;
     *  gives up early once {@code stop} says the download was stopped. */
    static boolean await(String url, long ms, java.util.function.BooleanSupplier stop)
            throws InterruptedException {
        String ei = param(url, "ei");
        if (ei == null) return false;
        long end = System.currentTimeMillis() + ms;
        synchronized (BY_EI) {
            while (!BY_EI.containsKey(ei)) {
                long left = end - System.currentTimeMillis();
                if (left <= 0 || stop.getAsBoolean() || UNAVAILABLE.contains(ei)) return false;
                BY_EI.wait(Math.min(left, 250));
            }
            return true;
        }
    }

    @Nullable
    private static String param(@Nullable String url, String name) {
        if (url == null) return null;
        int q = url.indexOf('?');
        if (q < 0) return null;
        int end = url.indexOf('#', q);
        String query = url.substring(q + 1, end < 0 ? url.length() : end);
        String key = name + "=";
        for (String part : query.split("&")) {
            if (part.startsWith(key)) {
                String v = part.substring(key.length());
                try {
                    v = java.net.URLDecoder.decode(v, "UTF-8");
                } catch (Exception e) {
                    return null;
                }
                return v.isEmpty() ? null : v;
            }
        }
        return null;
    }

    // Replaces the first `name=` query parameter's value in place, leaving
    // every other byte of the URL as YouTube wrote it (the signature covers
    // the parameter order).
    private static String replaceParam(String url, String name, String value) {
        int q = url.indexOf('?');
        if (q < 0) return url;
        String key = name + "=";
        int i = q + 1;
        while (i < url.length()) {
            int amp = url.indexOf('&', i);
            int end = amp < 0 ? url.length() : amp;
            if (url.startsWith(key, i)) {
                return url.substring(0, i + key.length()) + encode(value) + url.substring(end);
            }
            if (amp < 0) break;
            i = amp + 1;
        }
        return url;
    }

    private static String encode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    /** Test hook. */
    static void clearForTest() {
        synchronized (BY_EI) {
            BY_EI.clear();
            UNAVAILABLE.clear();
        }
        sPrimer = null;
    }
}
