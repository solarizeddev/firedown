package com.solarized.firedown.hls;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The AES-128 keys other readers fetched, by their full URL: the first copy
 * of each, the last {@link #MAX} URLs. The page's own player's above all (the
 * extension copies them as they pass), and a thumbnail's. A single-use key
 * (niconico) answers the real key once and a decoy after: a segment that will
 * not decrypt with the key a download fetched is tried with this one.
 * Only a recovery: a key is always fetched first, so a live stream that
 * rotates the bytes behind one URL is read with the bytes it serves now.
 */
public final class KeyCache {
    static final int MAX = 128;

    private static final Map<String, byte[]> KEYS = new LinkedHashMap<String, byte[]>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            if (size() <= MAX) {
                return false;
            }
            PROVEN.remove(eldest.getKey());
            return true;
        }
    };
    /** URLs whose key opened a segment here. */
    private static final Set<String> PROVEN = new HashSet<>();

    private KeyCache() {
    }

    /** Records a 16-byte body read from {@code url}; a URL already recorded keeps its first copy. */
    public static void record(String url, byte[] key) {
        if (url == null || key == null || key.length != 16) {
            return;
        }
        synchronized (KEYS) {
            if (!KEYS.containsKey(url)) {
                KEYS.put(url, key.clone());
            }
        }
    }

    /**
     * A key that opened a segment: it takes the place of a copy no one tried
     * (a player whose key was spent already was served a decoy).
     */
    static void recordProven(String url, byte[] key) {
        if (url == null || key == null || key.length != 16) {
            return;
        }
        synchronized (KEYS) {
            if (PROVEN.add(url)) {
                KEYS.put(url, key.clone());
            }
        }
    }

    /** As {@link #record(String, byte[])}, the key as 32 hex digits; anything else is no key. */
    public static void record(String url, String hex) {
        if (url != null && !url.isEmpty() && hex != null && hex.matches("[0-9a-f]{32}")) {
            record(url, ClearKeys.fromHex(hex));
        }
    }

    /** The first key recorded for {@code url}, or null. */
    public static byte[] get(String url) {
        synchronized (KEYS) {
            byte[] k = KEYS.get(url);
            return k != null ? k.clone() : null;
        }
    }

    /** The recorded key for {@code url} when it differs from {@code current}, else null. */
    static byte[] other(String url, byte[] current) {
        byte[] k = get(url);
        return k != null && !Arrays.equals(k, current) ? k : null;
    }

    /** Tests only. */
    public static void clear() {
        synchronized (KEYS) {
            KEYS.clear();
            PROVEN.clear();
        }
    }
}
