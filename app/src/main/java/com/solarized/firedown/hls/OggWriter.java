package com.solarized.firedown.hls;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Writes one logical Ogg bitstream (RFC 3533): packets laced into pages,
 * each page with its CRC. The last page is held until the next one starts,
 * so {@link #finish} can mark it end of stream and give it the stream's
 * final granule position (an Opus stream's end trim).
 *
 * <p>Not thread-safe; one writer per file.
 */
final class OggWriter {

    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int k = 0; k < 8; k++) {
                r = (r & 0x80000000) != 0 ? (r << 1) ^ 0x04C11DB7 : r << 1;
            }
            CRC[i] = r;
        }
    }

    private static final int HEADER_CONTINUED = 0x01;
    private static final int HEADER_BOS = 0x02;
    private static final int HEADER_EOS = 0x04;
    private static final int MAX_SEGMENTS = 255;

    private final OutputStream out;
    private final int serial;
    private int sequence;
    private boolean first = true;

    // The page being filled.
    private final int[] lacing = new int[MAX_SEGMENTS];
    private int segments;
    private byte[] body = new byte[8192];
    private int bodyLength;
    private long pageGranule = -1;
    private boolean pageContinued;

    // The page completed last, not written yet.
    private byte[] held;

    OggWriter(OutputStream out, int serial) {
        this.out = out;
        this.serial = serial;
    }

    /** Bytes in the page being filled. */
    int pageBytes() {
        return bodyLength;
    }

    /** Segments in the page being filled. */
    int pageSegments() {
        return segments;
    }

    /**
     * Adds a packet; {@code granuleAfter} is the stream's granule position
     * once it is decoded. A packet too long for the page's lacing table goes on
     * over continued pages.
     */
    void packet(byte[] data, int off, int len, long granuleAfter) throws IOException {
        int left = len;
        int at = off;
        while (true) {
            if (segments == MAX_SEGMENTS) {
                // The lacing table is full: the next page starts, continuing
                // this packet when part of it is already written.
                completePage();
                pageContinued = at != off;
            }
            int chunk = Math.min(left, 255);
            lacing[segments++] = chunk;
            append(data, at, chunk);
            at += chunk;
            left -= chunk;
            if (chunk < 255) {
                // A lacing value under 255 ends the packet (0 after an exact multiple).
                pageGranule = granuleAfter;
                return;
            }
        }
    }

    /** Ends the page being filled (a header packet's own page, a size or time limit). */
    void flush() throws IOException {
        if (segments > 0) {
            completePage();
        }
    }

    /**
     * Writes what is left, the last page marked end of stream with
     * {@code finalGranule} when that is not negative.
     */
    void finish(long finalGranule) throws IOException {
        flush();
        if (held != null) {
            held[5] |= HEADER_EOS;
            if (finalGranule >= 0 && granuleOf(held) >= 0) {
                putLong(held, 6, finalGranule);
            }
            writePage(held);
            held = null;
        }
        out.flush();
    }

    private void append(byte[] data, int off, int len) {
        if (bodyLength + len > body.length) {
            body = Arrays.copyOf(body, Math.max(body.length * 2, bodyLength + len));
        }
        System.arraycopy(data, off, body, bodyLength, len);
        bodyLength += len;
    }

    private void completePage() throws IOException {
        byte[] page = new byte[27 + segments + bodyLength];
        page[0] = 'O';
        page[1] = 'g';
        page[2] = 'g';
        page[3] = 'S';
        page[4] = 0;
        int type = 0;
        if (pageContinued) {
            type |= HEADER_CONTINUED;
        }
        if (first) {
            type |= HEADER_BOS;
            first = false;
        }
        page[5] = (byte) type;
        putLong(page, 6, pageGranule);
        putInt(page, 14, serial);
        putInt(page, 18, sequence++);
        page[26] = (byte) segments;
        for (int i = 0; i < segments; i++) {
            page[27 + i] = (byte) lacing[i];
        }
        System.arraycopy(body, 0, page, 27 + segments, bodyLength);
        if (held != null) {
            writePage(held);
        }
        held = page;
        segments = 0;
        bodyLength = 0;
        pageGranule = -1;
        pageContinued = false;
    }

    private void writePage(byte[] page) throws IOException {
        putInt(page, 22, 0);
        putInt(page, 22, crc(page));
        out.write(page);
    }

    static int crc(byte[] page) {
        int c = 0;
        for (byte b : page) {
            c = (c << 8) ^ CRC[((c >>> 24) ^ b) & 0xFF];
        }
        return c;
    }

    private static long granuleOf(byte[] page) {
        long g = 0;
        for (int i = 7; i >= 0; i--) {
            g = (g << 8) | (page[6 + i] & 0xFFL);
        }
        return g;
    }

    private static void putLong(byte[] b, int at, long v) {
        for (int i = 0; i < 8; i++) {
            b[at + i] = (byte) (v >>> (8 * i));
        }
    }

    private static void putInt(byte[] b, int at, int v) {
        for (int i = 0; i < 4; i++) {
            b[at + i] = (byte) (v >>> (8 * i));
        }
    }
}
