package com.solarized.firedown.hls;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * ClearKey keys a page gave its own player (the page-state bridge found them
 * in page state), kept in process memory by tab and KID. A download takes a
 * copy of its tab's keys when it is queued ({@link #forTab}), so a tab that
 * closes, a tab id reused, or another tab posting the same KID cannot change
 * what a queued download decrypts with. Nothing is written anywhere; a tab's
 * keys go when the tab is removed.
 */
public final class PageClearKeys {

    static final int MAX_TABS = 64;
    static final int MAX_KEYS_PER_TAB = 256;

    private static final class KeyEntry {
        final String key;
        final boolean topFrame;

        KeyEntry(String key, boolean topFrame) {
            this.key = key;
            this.topFrame = topFrame;
        }
    }

    private static final LinkedHashMap<Integer, LinkedHashMap<String, KeyEntry>> TABS =
            new LinkedHashMap<Integer, LinkedHashMap<String, KeyEntry>>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, LinkedHashMap<String, KeyEntry>> e) {
                    return size() > MAX_TABS;
                }
            };

    private PageClearKeys() {
    }

    /**
     * Keys posted by a frame of {@code tabId}: 32-hex KID to 32-hex key. A key
     * the top frame gave is not replaced by a sub-frame's (an ad frame in the
     * same tab).
     */
    public static void put(int tabId, boolean topFrame, Map<String, String> keys) {
        if (tabId < 0 || keys.isEmpty()) {
            return;
        }
        synchronized (TABS) {
            LinkedHashMap<String, KeyEntry> tab = TABS.get(tabId);
            if (tab == null) {
                tab = new LinkedHashMap<String, KeyEntry>(16, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, KeyEntry> e) {
                        return size() > MAX_KEYS_PER_TAB;
                    }
                };
                TABS.put(tabId, tab);
            }
            for (Map.Entry<String, String> e : keys.entrySet()) {
                String kid = e.getKey();
                String key = e.getValue();
                if (kid == null || key == null || !kid.matches("[0-9a-f]{32}") || !key.matches("[0-9a-f]{32}")) {
                    continue;
                }
                KeyEntry was = tab.get(kid);
                if (was != null && was.topFrame && !topFrame) {
                    continue;
                }
                tab.put(kid, new KeyEntry(key, topFrame));
            }
        }
    }

    /** A copy of {@code tabId}'s keys (KID hex to key hex); empty when it has none. */
    public static HashMap<String, String> forTab(int tabId) {
        HashMap<String, String> out = new HashMap<>();
        synchronized (TABS) {
            LinkedHashMap<String, KeyEntry> tab = TABS.get(tabId);
            if (tab != null) {
                for (Map.Entry<String, KeyEntry> e : tab.entrySet()) {
                    out.put(e.getKey(), e.getValue().key);
                }
            }
        }
        return out;
    }

    /** Forgets a tab's keys (the tab was removed). */
    public static void dropTab(int tabId) {
        synchronized (TABS) {
            TABS.remove(tabId);
        }
    }

    /** Hex KID to key map as bytes, the shape SampleAes takes. */
    static Map<String, byte[]> bytes(Map<String, String> hex) {
        if (hex == null || hex.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, byte[]> out = new HashMap<>();
        for (Map.Entry<String, String> e : hex.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && e.getValue().matches("[0-9a-fA-F]{32}")) {
                out.put(e.getKey().toLowerCase(Locale.ROOT), ClearKeys.fromHex(e.getValue()));
            }
        }
        return out;
    }
}
