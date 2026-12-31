package com.solarized.firedown.hls;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * Whether an MP4 a killed process left behind plays, and the one repair it may
 * need. A live recording's index is checkpointed while it runs
 * ({@link Mp4FileWriter#enableCheckpoints}): each checkpoint is a complete
 * {@code moov} after the media written so far. A checkpoint is written as a
 * {@code free} box, made durable, the previous one renamed to {@code free},
 * and only then is the new one named {@code moov}; a kill in that last window
 * leaves no {@code moov}, but the marker box after {@code ftyp} names the
 * newest complete one, which is named here.
 *
 * <p>Pure Java over a file: the JDK harness runs the real class.
 */
public final class Mp4Recovery {

    /** The marker box: {@code free}, then this tag and the newest checkpoint's offset. */
    static final String MARKER_TAG = "FDCK";
    static final int MARKER_SIZE = 24;

    private Mp4Recovery() {
    }

    /**
     * Whether the file has an index a player can read, naming the newest
     * checkpoint {@code moov} when the kill left it a {@code free} box.
     */
    public static boolean inspect(File f) {
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            long length = raf.length();
            if (hasMoov(raf, length)) {
                return true;
            }
            long at = markedCheckpoint(raf, length);
            if (at < 0) {
                return false;
            }
            raf.seek(at + 4);
            raf.write("moov".getBytes(StandardCharsets.ISO_8859_1));
            raf.getFD().sync();
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** A whole {@code moov} among the top-level boxes, read until the first one that does not fit. */
    private static boolean hasMoov(RandomAccessFile raf, long length) throws IOException {
        long p = 0;
        byte[] h = new byte[16];
        while (p + 8 <= length) {
            raf.seek(p);
            raf.readFully(h, 0, 8);
            long size = u32(h, 0);
            String type = new String(h, 4, 4, StandardCharsets.ISO_8859_1);
            int header = 8;
            if (size == 1) {
                if (p + 16 > length) {
                    return false;
                }
                raf.readFully(h, 8, 8);
                size = (u32(h, 8) << 32) | u32(h, 12);
                header = 16;
            } else if (size == 0) {
                size = length - p;
            }
            if (size < header || p + size > length) {
                return false;
            }
            if (type.equals("moov")) {
                return true;
            }
            p += size;
        }
        return false;
    }

    /** The newest checkpoint the marker names, when it is a whole box that holds an mvhd first; else -1. */
    private static long markedCheckpoint(RandomAccessFile raf, long length) throws IOException {
        // ftyp first: the marker follows it.
        if (length < 8) {
            return -1;
        }
        byte[] h = new byte[MARKER_SIZE];
        raf.seek(0);
        raf.readFully(h, 0, 8);
        long ftyp = u32(h, 0);
        if (!new String(h, 4, 4, StandardCharsets.ISO_8859_1).equals("ftyp") || ftyp < 8
                || ftyp + MARKER_SIZE > length) {
            return -1;
        }
        raf.seek(ftyp);
        raf.readFully(h, 0, MARKER_SIZE);
        if (u32(h, 0) != MARKER_SIZE || !new String(h, 4, 4, StandardCharsets.ISO_8859_1).equals("free")
                || !new String(h, 8, 4, StandardCharsets.ISO_8859_1).equals(MARKER_TAG)) {
            return -1;
        }
        long at = (u32(h, 12) << 32) | u32(h, 16);
        if (at <= 0 || at + 16 > length) {
            return -1;
        }
        byte[] b = new byte[16];
        raf.seek(at);
        raf.readFully(b, 0, 16);
        long size = u32(b, 0);
        if (size < 16 || at + size > length
                || !new String(b, 4, 4, StandardCharsets.ISO_8859_1).equals("free")
                || !new String(b, 12, 4, StandardCharsets.ISO_8859_1).equals("mvhd")) {
            return -1;
        }
        return at;
    }

    private static long u32(byte[] b, int at) {
        return ((b[at] & 0xFFL) << 24) | ((b[at + 1] & 0xFFL) << 16)
                | ((b[at + 2] & 0xFFL) << 8) | (b[at + 3] & 0xFFL);
    }
}
