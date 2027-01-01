package com.solarized.firedown.media;

import com.solarized.firedown.BuildConfig;

/**
 * Who reads and writes media: the app's own Java (the capture probe, HLS,
 * DASH, track pairs, single files) or FFmpeg. ONE switch for all of it: the
 * probe and the downloads are written against each other. Java in debug
 * builds; a release build takes it with {@code -Pfiredown.javaMedia=true}.
 */
public final class MediaEngine {

    /** Debug builds change it with a broadcast (ProbeEngineSwitch); it lasts until the process ends. */
    public static volatile boolean JAVA = BuildConfig.JAVA_MEDIA;

    private MediaEngine() {
    }
}
