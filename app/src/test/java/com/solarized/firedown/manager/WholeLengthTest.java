package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** {@link HttpDownloadStrategy#wholeLength}: a fresh 206 is a piece of a file. */
public class WholeLengthTest {

    @Test
    public void aPieceIsNotTheFile() {
        assertEquals(129241752, HttpDownloadStrategy.wholeLength("bytes 0-123187/129241752", 123188));
        assertEquals(1000, HttpDownloadStrategy.wholeLength("bytes 0-999/1000", 1000));
        assertEquals(1000, HttpDownloadStrategy.wholeLength("Bytes 0-999/*", 1000));
        assertEquals(HttpDownloadStrategy.NOT_FROM_THE_START, HttpDownloadStrategy.wholeLength("bytes 500-999/1000", 500));
        assertEquals(HttpDownloadStrategy.NOT_FROM_THE_START, HttpDownloadStrategy.wholeLength("bytes 500-999/*", -1));
        assertEquals(1000, HttpDownloadStrategy.wholeLength(null, 1000));
        assertEquals(1000, HttpDownloadStrategy.wholeLength("nonsense", 1000));
        // A chunked answer that names no total is read to its end, as ever.
        assertEquals(-1, HttpDownloadStrategy.wholeLength("bytes 0-999/*", -1));
        assertEquals(-1, HttpDownloadStrategy.wholeLength(null, -1));
        assertEquals("length unknown, total known", 1000, HttpDownloadStrategy.wholeLength("bytes 0-999/1000", -1));
    }
}
