package com.solarized.firedown.ffmpegutils;

public class FFmpegErrors {

    public static final int NO_ERROR = 0;

    public static final int ENOENT = -2;

    public static final int UNSUPPORTED = -7;

    /** downloader.c ERROR_COULD_NOT_OPEN_STREAM (the name is historical). */
    public static final int MUX_HEADER_ERROR = -25;

    /** downloader.c ERROR_COULD_NOT_WRITE_HEADER: the output's header failed
     *  (jni_downloader_start reports it apart from a read error). With tags
     *  set, the strategy runs again without them (MediaTags). */
    public static final int HEADER_ERROR = -11;

}
