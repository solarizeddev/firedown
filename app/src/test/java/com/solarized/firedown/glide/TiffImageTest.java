package com.solarized.firedown.glide;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

/** {@link TiffImage} against FFmpeg's reading of files FFmpeg wrote, and
 *  against small files built here for what FFmpeg does not write. */
public class TiffImageTest {

    private static final TiffImage.JpegDecoder NO_JPEG = (jpeg, w, h) -> null;

    private static byte[] file(String name) throws IOException {
        try (InputStream in = TiffImageTest.class.getResourceAsStream("/tiff/" + name)) {
            assertNotNull(name, in);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    private static TiffImage read(byte[] b, int w, int h) {
        return TiffImage.decode(b, b.length, w, h, NO_JPEG);
    }

    private static void same(String name, int width, int height, int tolerance) throws IOException {
        TiffImage image = read(file(name + ".tif"), 0, 0);
        assertNotNull(name, image);
        assertEquals(name, width, image.width);
        assertEquals(name, height, image.height);
        byte[] want = file(name + ".argb");
        for (int i = 0; i < image.argb.length; i++) {
            for (int c = 0; c < 4; c++) {
                int got = image.argb[i] >>> 24 - 8 * c & 0xff;
                int w = want[4 * i + c] & 0xff;
                assertTrue(name + " pixel " + i + " channel " + c + ": " + got + " for " + w,
                        Math.abs(got - w) <= tolerance);
            }
        }
    }

    @Test
    public void everyKindFfmpegWritesReadsAsFfmpegReadsIt() throws IOException {
        for (String name : new String[]{"rgb-raw", "rgb-lzw", "rgb-deflate", "rgb-packbits", "gray-lzw",
                "rgba-lzw", "bilevel-packbits", "white-raw", "palette-lzw"}) {
            same(name, 60, 42, 0);
        }
        // FFmpeg rounds 16 bits to 8, this takes the upper byte.
        same("rgb48-lzw", 60, 42, 1);
        same("gray16-deflate", 60, 42, 1);
        // Long enough to fill and clear the LZW table.
        same("noise-lzw", 150, 100, 0);
    }

    /** A small file of one 2 x 3 RGB picture; entries as {tag, type, value...}. */
    private static byte[] build(ByteOrder order, byte[][] chunks, int[][] entries, boolean tiles) {
        ByteBuffer b = ByteBuffer.allocate(8192).order(order);
        b.put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M')).put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M'));
        b.putShort((short) 42).putInt(0);
        int[] offsets = new int[chunks.length + 2];
        int[] counts = new int[chunks.length + 2];
        offsets[0] = tiles ? 324 : 273;
        counts[0] = tiles ? 325 : 279;
        offsets[1] = counts[1] = 4;
        for (int i = 0; i < chunks.length; i++) {
            offsets[i + 2] = b.position();
            counts[i + 2] = chunks[i].length;
            b.put(chunks[i]);
        }
        int[][] all = new int[entries.length + 2][];
        System.arraycopy(entries, 0, all, 0, entries.length);
        all[entries.length] = offsets;
        all[entries.length + 1] = counts;
        int[] where = new int[all.length];
        for (int i = 0; i < all.length; i++) {
            int size = all[i][1] == 4 ? 4 : all[i][1] == 3 ? 2 : 1;
            if ((all[i].length - 2) * size <= 4) continue;
            where[i] = b.position();
            for (int k = 2; k < all[i].length; k++) put(b, size, all[i][k]);
        }
        b.putInt(4, b.position());
        b.putShort((short) all.length);
        for (int i = 0; i < all.length; i++) {
            int size = all[i][1] == 4 ? 4 : all[i][1] == 3 ? 2 : 1;
            b.putShort((short) all[i][0]).putShort((short) all[i][1]).putInt(all[i].length - 2);
            int end = b.position() + 4;
            if (where[i] != 0) b.putInt(where[i]);
            else for (int k = 2; k < all[i].length; k++) put(b, size, all[i][k]);
            b.position(end);
        }
        byte[] out = new byte[b.position()];
        b.flip();
        b.get(out);
        return out;
    }

    private static void put(ByteBuffer b, int size, int v) {
        if (size == 4) b.putInt(v);
        else if (size == 2) b.putShort((short) v);
        else b.put((byte) v);
    }

    private static byte[] b(int... v) {
        byte[] out = new byte[v.length];
        for (int i = 0; i < v.length; i++) out[i] = (byte) v[i];
        return out;
    }

    private static int[][] header(int w, int h, int bits, int compression, int photometric, int samples, int[]... more) {
        int[][] out = new int[6 + more.length][];
        out[0] = new int[]{256, 3, w};
        out[1] = new int[]{257, 3, h};
        out[2] = new int[]{258, 3, bits};
        out[3] = new int[]{259, 3, compression};
        out[4] = new int[]{262, 3, photometric};
        out[5] = new int[]{277, 3, samples};
        System.arraycopy(more, 0, out, 6, more.length);
        return out;
    }

    private static final int A = 0xff010203, B = 0xff040506, C = 0xff070809, D = 0xff0a0b0c, E = 0xff0d0e0f, F = 0xff101112;
    private static final byte[] SIX = b(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18);

    private static void pixels(byte[] file, int width, int height, int... want) {
        TiffImage image = read(file, 0, 0);
        assertNotNull(image);
        assertEquals(width, image.width);
        assertEquals(height, image.height);
        assertArrayEquals(want, image.argb);
    }

    @Test
    public void bothByteOrders() {
        pixels(build(ByteOrder.BIG_ENDIAN, new byte[][]{SIX}, header(2, 3, 8, 1, 2, 3), false), 2, 3, A, B, C, D, E, F);
        pixels(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX}, header(2, 3, 8, 1, 2, 3), false), 2, 3, A, B, C, D, E, F);
        // 16 bits, big end first
        pixels(build(ByteOrder.BIG_ENDIAN, new byte[][]{b(0x12, 0x34, 0xfe, 1)}, header(2, 1, 16, 1, 1, 1), false),
                2, 1, 0xff121212, 0xfffefefe);
    }

    @Test
    public void everyOrientation() {
        int[][] want = {{A, B, C, D, E, F}, {B, A, D, C, F, E}, {F, E, D, C, B, A}, {E, F, C, D, A, B},
                {A, C, E, B, D, F}, {E, C, A, F, D, B}, {F, D, B, E, C, A}, {B, D, F, A, C, E}};
        for (int o = 1; o <= 8; o++) {
            pixels(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX}, header(2, 3, 8, 1, 2, 3, new int[]{274, 3, o}), false),
                    o < 5 ? 2 : 3, o < 5 ? 3 : 2, want[o - 1]);
        }
    }

    @Test
    public void planesAndTiles() {
        pixels(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{b(1, 4, 7, 10, 13, 16), b(2, 5, 8, 11, 14, 17), b(3, 6, 9, 12, 15, 18)},
                header(2, 3, 8, 1, 2, 3, new int[]{284, 3, 2}), false), 2, 3, A, B, C, D, E, F);
        // 3 x 3 grey in 2 x 2 tiles: what lies past the picture is not shown.
        pixels(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{b(1, 2, 4, 5), b(3, 99, 6, 99), b(7, 8, 99, 99), b(9, 99, 99, 99)},
                header(3, 3, 8, 1, 1, 1, new int[]{322, 3, 2}, new int[]{323, 3, 2}), true), 3, 3,
                0xff010101, 0xff020202, 0xff030303, 0xff040404, 0xff050505, 0xff060606, 0xff070707, 0xff080808, 0xff090909);
    }

    @Test
    public void thePredictorIsUndone() {
        pixels(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{b(1, 2, 3, 3, 3, 3, 7, 8, 9, 3, 3, 3, 13, 14, 15, 3, 3, 3)},
                header(2, 3, 8, 1, 2, 3, new int[]{317, 3, 2}), false), 2, 3, A, B, C, D, E, F);
        // 16 bits with a carry between the bytes: 0x10ff + 0x0001
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            byte[] d = order == ByteOrder.LITTLE_ENDIAN ? b(0xff, 0x10, 1, 0) : b(0x10, 0xff, 0, 1);
            pixels(build(order, new byte[][]{d}, header(2, 1, 16, 1, 1, 1, new int[]{317, 3, 2}), false), 2, 1,
                    0xff101010, 0xff111111);
        }
    }

    @Test
    public void inkAndAlpha() {
        pixels(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{b(0, 0, 0, 0, 255, 0, 0, 0, 0, 0, 0, 255)}, header(3, 1, 8, 1, 5, 4), false),
                3, 1, 0xffffffff, 0xff00ffff, 0xff000000);
        byte[][] half = {b(64, 32, 16, 128)};
        pixels(build(ByteOrder.LITTLE_ENDIAN, half, header(1, 1, 8, 1, 2, 4, new int[]{338, 3, 1}), false), 1, 1, 0x807f3f1f);
        pixels(build(ByteOrder.LITTLE_ENDIAN, half, header(1, 1, 8, 1, 2, 4, new int[]{338, 3, 2}), false), 1, 1, 0x80402010);
        pixels(build(ByteOrder.LITTLE_ENDIAN, half, header(1, 1, 8, 1, 2, 4), false), 1, 1, 0xff402010);
    }

    @Test
    public void jpegStripsGetTheSharedTables() {
        int[][] h = header(1, 2, 8, 7, 6, 3, new int[]{278, 3, 1}, new int[]{347, 7, 0xff, 0xd8, 0x11, 0x22, 0x33, 0xff, 0xd9});
        byte[] file = build(ByteOrder.LITTLE_ENDIAN, new byte[][]{b(0xff, 0xd8, 1, 0xff, 0xd9), b(0xff, 0xd8, 2, 0xff, 0xd9)}, h, false);
        int[] calls = {0};
        TiffImage image = TiffImage.decode(file, file.length, 0, 0, (jpeg, w, hh) -> {
            assertEquals(1, w);
            assertEquals(1, hh);
            assertArrayEquals(b(0xff, 0xd8, 0x11, 0x22, 0x33, calls[0] + 1, 0xff, 0xd9), jpeg);
            return new TiffImage(new int[]{0xff000000 | ++calls[0]}, 1, 1);
        });
        assertNotNull(image);
        assertArrayEquals(new int[]{0xff000001, 0xff000002}, image.argb);
        assertNull("one strip fails", read(file, 0, 0));
        int[][] rgb = header(1, 1, 8, 7, 2, 3);
        byte[] unsaid = build(ByteOrder.LITTLE_ENDIAN, new byte[][]{b(0xff, 0xd8, 1, 2, 3)}, rgb, false);
        assertNull("RGB in a JPEG", TiffImage.decode(unsaid, unsaid.length, 0, 0, (j, w, hh) -> new TiffImage(new int[1], 1, 1)));
    }

    @Test
    public void aLargePictureIsThinnedToNoLessThanTwiceTheSize() throws IOException {
        TiffImage image = read(file("noise-lzw.tif"), 20, 10);
        assertNotNull(image);
        assertEquals(50, image.width);
        assertEquals(34, image.height);
        TiffImage whole = read(file("noise-lzw.tif"), 0, 0);
        assertEquals(whole.argb[9 * 150 + 12], image.argb[3 * 50 + 4]);
        assertEquals(whole.argb[99 * 150 + 147], image.argb[33 * 50 + 49]);
    }

    @Test
    public void whatItCannotReadIsNull() {
        byte[] good = build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX}, header(2, 3, 8, 1, 2, 3), false);
        assertFalse(TiffImage.isTiff(b(0x89, 'P', 'N', 'G', 1, 2, 3, 4), 8));
        assertFalse(TiffImage.isTiff(good, 4));
        assertNull("fax", read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX}, header(8, 1, 1, 4, 0, 1), false), 0, 0));
        assertNull("floating point", read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX},
                header(2, 1, 16, 1, 1, 1, new int[]{339, 3, 3}), false), 0, 0));
        assertNull("claims more strips than it has", read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX},
                header(2, 30, 8, 1, 2, 3, new int[]{278, 3, 3}), false), 0, 0));
        assertNull("60000 x 60000", read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX},
                header(60000, 60000, 8, 1, 2, 3), false), 0, 0));
        assertNull("a strip of 100 MB", read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX},
                header(10000, 10000, 8, 1, 1, 1), false), 0, 0));
    }

    private static int[] repeat(int tag, int type, int count, int value) {
        int[] out = new int[count + 2];
        java.util.Arrays.fill(out, value);
        out[0] = tag;
        out[1] = type;
        return out;
    }

    private static byte[] raw(int length, int[]... entries) {
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) entries.length);
        for (int[] e : entries) b.putShort((short) e[0]).putShort((short) e[1]).putInt(e[2]).putInt(e[3]);
        return b.array();
    }

    /** Files made to keep a phone busy: an answer at once, and little memory. */
    @Test(timeout = 10_000)
    public void hostileFilesEndAtOnce() {
        int size = 8 * 1024 * 1024;
        // 60000 entries, each naming the whole file as its numbers.
        int[][] many = new int[60_000][];
        for (int i = 0; i < many.length; i++) many[i] = new int[]{i % 2 == 0 ? 273 : 256, 1, 7_000_000, 1000};
        for (int i = 0; i < 20; i++) assertNull(read(raw(size, many), 0, 0));
        // A width whose entry claims millions of numbers: the first counts.
        TiffImage one = read(raw(size, new int[]{256, 4, 2, 200}, new int[]{257, 3, 1, 1}, new int[]{258, 3, 1, 8},
                new int[]{262, 3, 1, 1}, new int[]{273, 4, 1, 0}, new int[]{279, 4, 1, 1}), 0, 0);
        assertNull("the number at 200 is 0", one);
        // 90000 strips that all name the same 7 MB of LZW clear codes.
        int[][] strips = header(8, 90_000, 8, 5, 1, 1);
        ByteBuffer b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 9);
        for (int[] e : strips) b.putShort((short) e[0]).putShort((short) (e[0] == 257 ? 4 : 3)).putInt(1).putInt(e[2]);
        b.putShort((short) 278).putShort((short) 3).putInt(1).putInt(1);
        b.putShort((short) 273).putShort((short) 4).putInt(90_000).putInt(1000);
        b.putShort((short) 279).putShort((short) 4).putInt(90_000).putInt(400_000);
        for (int i = 0; i < 90_000; i++) b.putInt(1000 + 4 * i, 800_000).putInt(400_000 + 4 * i, 7_000_000);
        byte[] clears = b.array();
        for (int bit = 0; bit + 9 <= (size - 800_000) * 8L && bit < 56_000_000; bit += 9) clears[800_000 + (bit >> 3)] |= (byte) (0x80 >> (bit & 7));
        assertNull("the same strip again and again", read(clears, 0, 0));
        // A million JPEG tiles of one pixel, and tiles wider than any picture.
        int[][] tiny = header(1000, 1000, 8, 7, 6, 3, new int[]{322, 3, 1}, new int[]{323, 3, 1});
        assertNull(read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX}, tiny, true), 0, 0));
        int[][] wide = header(2, 3, 8, 1, 2, 3, new int[]{322, 4, Integer.MAX_VALUE}, new int[]{323, 4, 1});
        assertNull(read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX}, wide, true), 0, 0));
        assertNull("nine numbers where eight is the most", read(build(ByteOrder.LITTLE_ENDIAN, new byte[][]{SIX},
                header(2, 3, 8, 1, 2, 3, repeat(339, 3, 9, 1)), false), 0, 0));
    }

    /** A damaged file ends, in a picture or in null, never in an exception. */
    @Test(timeout = 60_000)
    public void damagedFilesNeverThrow() throws IOException {
        Random random = new Random(7);
        for (String name : new String[]{"rgb-lzw", "rgb-deflate", "rgb-packbits", "palette-lzw", "rgb48-lzw", "bilevel-packbits"}) {
            byte[] file = file(name + ".tif");
            for (int i = 0; i < 3000; i++) {
                byte[] bad = file.clone();
                for (int k = random.nextInt(4); k >= 0; k--) bad[8 + random.nextInt(bad.length - 8)] = (byte) random.nextInt();
                int length = random.nextInt(3) == 0 ? 8 + random.nextInt(bad.length - 8) : bad.length;
                TiffImage image = TiffImage.decode(bad, length, 64, 64, NO_JPEG);
                if (image != null) assertEquals(image.width * image.height, image.argb.length);
            }
        }
    }
}
