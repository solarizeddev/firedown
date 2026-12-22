package com.solarized.firedown.glide;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

public class FrameSearchTest {

    private static final long S = 1_000_000L;

    private final List<Long> mAsked = new ArrayList<>();
    private final List<String> mDiscarded = new ArrayList<>();

    /** A clip: blank until {@code pictureAt}, over at {@code end} (µs). */
    private String find(long from, long pictureAt, long end) throws IOException {
        return FrameSearch.find(from, position -> {
            mAsked.add(position);
            if (position >= end) return null;
            return (position >= pictureAt ? "picture@" : "blank@") + position / S;
        }, frame -> frame.startsWith("blank"), mDiscarded::add);
    }

    @Test
    public void aFrameWithAPicture_isTheOneAskedFor_inOneDecode() throws IOException {
        assertEquals("picture@2", find(2 * S, 0, 600 * S));
        assertEquals(List.of(2 * S), mAsked);
        assertTrue(mDiscarded.isEmpty());
    }

    @Test
    public void aBlankFrame_givesWayToTheFirstPicture() throws IOException {
        assertEquals("picture@32", find(2 * S, 20 * S, 600 * S));
        assertEquals(List.of(2 * S, 5 * S, 12 * S, 32 * S), mAsked);
        assertEquals(List.of("blank@5", "blank@12", "blank@2"), mDiscarded);
    }

    @Test
    public void nativesOwnPosition_isSearchedFromWhereItLands() throws IOException {
        assertEquals("picture@13", find(-1, 12 * S, 600 * S));
        assertEquals(List.of(-1L, 6 * S, 13 * S), mAsked);
    }

    @Test
    public void allBlank_orTheClipOver_keepsTheFrameAskedFor() throws IOException {
        assertEquals("blank@2", find(2 * S, Long.MAX_VALUE, 600 * S));
        assertEquals(FrameSearch.STEPS_US.length, mAsked.size());
        assertFalse("the frame returned is not discarded", mDiscarded.contains("blank@2"));
        mAsked.clear();
        assertEquals("blank@2", find(2 * S, 20 * S, 4 * S));
        assertEquals(2, mAsked.size());
        assertNull(find(9 * S, 0, 4 * S));
    }

    @Test
    public void aVideoThatCannotBeRead_failsAsBefore_aLaterFrameThatCannotDoesNot() throws IOException {
        assertThrows(IOException.class, () -> FrameSearch.<String>find(2 * S, p -> { throw new IOException(); },
                f -> true, mDiscarded::add));
        assertEquals("first", FrameSearch.<String>find(2 * S, p -> {
            if (p > 2 * S) throw new IllegalStateException();
            return "first";
        }, f -> true, mDiscarded::add));
        assertTrue(mDiscarded.isEmpty());
    }

    @Test
    public void aFrameOnItsSide_isNotTakenForAnUprightOne() {
        assertTrue(FrameSearch.sameWay(1920, 1080, 512, 288));
        assertTrue(FrameSearch.sameWay(1080, 1920, 180, 320));
        assertFalse(FrameSearch.sameWay(1080, 1920, 512, 288));
        assertFalse(FrameSearch.sameWay(1920, 1080, 180, 320));
        assertTrue("a square has no side", FrameSearch.sameWay(720, 720, 512, 288));
    }

    private static int[] frame(int color) {
        int[] out = new int[48 * 27];
        Arrays.fill(out, color);
        return out;
    }

    @Test
    public void oneFlatColour_isBlank_whateverTheColour() {
        for (int c : new int[]{0xff000000, 0xff010101, 0xff004800, 0xffffffff, 0xff3060a0}) {
            assertTrue(Integer.toHexString(c), FrameSearch.isFlat(frame(c)));
        }
        int[] noisy = frame(0xff000000);
        Random rnd = new Random(3);
        for (int i = 0; i < noisy.length; i++) noisy[i] += rnd.nextInt(8) * 0x010101;
        assertTrue("compression noise", FrameSearch.isFlat(noisy));
        int[] speck = frame(0xff000000);
        for (int i = 0; i < speck.length / 100; i++) speck[i] = 0xffffffff;
        assertTrue("a channel logo in a corner", FrameSearch.isFlat(speck));
    }

    @Test
    public void aCard_aDarkScene_andAGradient_areNot() {
        int[] card = frame(0xff000000);   // white text on black: a twentieth of it
        for (int i = 0; i < card.length; i += 20) card[i] = 0xffffffff;
        assertFalse(FrameSearch.isFlat(card));
        int[] dark = frame(0xff080808);
        for (int i = 0; i < dark.length / 5; i++) dark[i] = 0xff283038;
        assertFalse(FrameSearch.isFlat(dark));
        int[] gradient = new int[48 * 27];
        for (int i = 0; i < gradient.length; i++) gradient[i] = 0xff000000 | (i % 48 * 2) * 0x010101;
        assertFalse(FrameSearch.isFlat(gradient));
    }
}
