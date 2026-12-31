package com.solarized.firedown.hls;

import androidx.annotation.OptIn;
import androidx.media3.common.DataReader;
import androidx.media3.common.util.UnstableApi;

import java.io.Closeable;
import java.io.IOException;

/**
 * The bytes of one whole file, read from a position: a URL over OkHttp
 * ({@link HttpReader}) or a file on the phone ({@link LocalBytes}).
 * {@link TrackFileSource} reads either through this.
 */
@OptIn(markerClass = UnstableApi.class)
interface TrackBytes extends DataReader, Closeable {

    /** Reads from {@code offset} on. */
    void open(long offset) throws IOException;

    /** Positions the reader at {@code offset} (the end of the file) without reading. */
    void parkAt(long offset);

    long position();

    /** The file's length, or {@code C.LENGTH_UNSET} while unknown. */
    long length();

    long bytesRead();

    /** A sample has been written: an outage is now waited out ({@link Patience}). */
    void waitOutages();

    /** Ends a read in progress; any thread. */
    void stop();

    /** A second reader of the same bytes, for reads beside the main one. */
    TrackBytes another();

    @Override
    void close();
}
