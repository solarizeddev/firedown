package com.solarized.firedown.data;

import android.util.LruCache;

import androidx.annotation.Nullable;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The pictures decoded for Captured tiles the page gave no poster (a frame of
 * the stream, taken once at capture time): JPEG bytes in memory only, keyed
 * by tab and capture. Nothing is written to disk, so a private tab needs no
 * rule of its own. A capture's {@code fileThumbnail} holds the key
 * ({@link #SCHEME}); an entry evicted or dropped with its tab leaves the
 * tile its glyph.
 */
public final class CaptureFrameStore {

    public static final String SCHEME = "capture-frame:";
    /** About 300 tiles' worth at 320 px. */
    private static final int MAX_BYTES = 6 << 20;

    private static final class Entry {
        final int tabId;
        final byte[] jpeg;

        Entry(int tabId, byte[] jpeg) {
            this.tabId = tabId;
            this.jpeg = jpeg;
        }
    }

    private static final LruCache<String, Entry> CACHE = new LruCache<String, Entry>(MAX_BYTES) {
        @Override
        protected int sizeOf(String key, Entry value) {
            return value.jpeg.length;
        }
    };

    private static final AtomicInteger NUMBER = new AtomicInteger();

    private CaptureFrameStore() {}

    public static boolean isKey(@Nullable String thumbnail) {
        return thumbnail != null && thumbnail.startsWith(SCHEME);
    }

    /** Keeps the picture; returns the key the capture's thumbnail names it by. */
    public static String put(int tabId, int uid, byte[] jpeg) {
        // Numbered: a frame read again after an eviction is a new picture to
        // the list and to Glide, or the tile would never ask for it.
        String key = SCHEME + tabId + ":" + uid + ":" + NUMBER.incrementAndGet();
        CACHE.put(key, new Entry(tabId, jpeg));
        return key;
    }

    @Nullable
    public static byte[] get(String key) {
        Entry e = CACHE.get(key);
        return e != null ? e.jpeg : null;
    }

    /** A tab closed (or its captures cleared): its pictures go with it. */
    public static void removeTab(int tabId) {
        for (Map.Entry<String, Entry> e : CACHE.snapshot().entrySet()) {
            if (e.getValue().tabId == tabId) {
                CACHE.remove(e.getKey());
            }
        }
    }

    public static void clear() {
        CACHE.evictAll();
    }
}
