package com.solarized.firedown.manager;

import androidx.annotation.Nullable;

import com.solarized.firedown.hls.Mp4Recovery;

import java.io.File;
import java.util.Locale;

/**
 * Whether a live recording's file is worth keeping. A recording cannot be
 * fetched again (the live window has moved on), so a Retry never writes over
 * one that holds media, and a recording a killed process left behind is
 * finished as it is.
 */
public final class RecordingFiles {

    private RecordingFiles() {
    }

    /**
     * An MP4 holds media once it has an index ({@link Mp4Recovery#inspect}
     * names a checkpointed one a kill left unnamed); any other container
     * (MPEG-TS, an ICY stream's MP3 or AAC, Matroska) as soon as it holds a
     * byte: those play up to where they were cut. A fragmented MP4 with its
     * header and no fragment yet counts too; that errs toward keeping a file.
     */
    public static boolean holdsMedia(@Nullable String path) {
        if (path == null) {
            return false;
        }
        File f = new File(path);
        if (!f.isFile() || f.length() == 0) {
            return false;
        }
        String name = f.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".mp4") || name.endsWith(".m4a") || name.endsWith(".mov")) {
            return Mp4Recovery.inspect(f);
        }
        return true;
    }
}
