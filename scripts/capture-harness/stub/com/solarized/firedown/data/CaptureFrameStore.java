package com.solarized.firedown.data;

/** Inert: the harness captures carry no decoded frame. */
public final class CaptureFrameStore {
    private CaptureFrameStore() {
    }

    public static void clear() {
    }

    public static void removeTab(int tabId) {
    }

    public static String put(int tabId, int uid, byte[] jpeg) {
        return "capture-frame:" + tabId + ":" + uid + ":1";
    }
}
