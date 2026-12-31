package com.solarized.firedown.ffmpegutils;
/** The libraries "load"; FFmpegEncoder reads this once, in
 *  its static initialiser, exactly like the app. */
public final class FFmpegLoader {
    public static volatile boolean supported = true;
    private FFmpegLoader() {}
    public static synchronized boolean ensureLoaded() { return supported; }
    public static boolean isSupported() { return supported; }
}
