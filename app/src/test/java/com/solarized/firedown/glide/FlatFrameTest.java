package com.solarized.firedown.glide;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

public class FlatFrameTest {

    @Test
    public void aFrameOnItsSide_isNotTakenForAnUprightOne() {
        assertTrue(FlatFrame.sameWay(1920, 1080, 512, 288));
        assertTrue(FlatFrame.sameWay(1080, 1920, 180, 320));
        assertFalse(FlatFrame.sameWay(1080, 1920, 512, 288));
        assertFalse(FlatFrame.sameWay(1920, 1080, 180, 320));
        assertTrue("a square has no side", FlatFrame.sameWay(720, 720, 512, 288));
    }

    private static int[] frame(int color) {
        int[] out = new int[48 * 27];
        Arrays.fill(out, color);
        return out;
    }

    @Test
    public void oneFlatColour_isBlank_whateverTheColour() {
        for (int c : new int[]{0xff000000, 0xff010101, 0xff004800, 0xffffffff, 0xff3060a0}) {
            assertTrue(Integer.toHexString(c), FlatFrame.isFlat(frame(c)));
        }
        int[] noisy = frame(0xff000000);
        Random rnd = new Random(3);
        for (int i = 0; i < noisy.length; i++) noisy[i] += rnd.nextInt(8) * 0x010101;
        assertTrue("compression noise", FlatFrame.isFlat(noisy));
        int[] speck = frame(0xff000000);
        for (int i = 0; i < speck.length / 100; i++) speck[i] = 0xffffffff;
        assertTrue("a channel logo in a corner", FlatFrame.isFlat(speck));
    }

    @Test
    public void aCard_aDarkScene_andAGradient_areNot() {
        int[] card = frame(0xff000000);   // white text on black: a twentieth of it
        for (int i = 0; i < card.length; i += 20) card[i] = 0xffffffff;
        assertFalse(FlatFrame.isFlat(card));
        int[] dark = frame(0xff080808);
        for (int i = 0; i < dark.length / 5; i++) dark[i] = 0xff283038;
        assertFalse(FlatFrame.isFlat(dark));
        int[] gradient = new int[48 * 27];
        for (int i = 0; i < gradient.length; i++) gradient[i] = 0xff000000 | (i % 48 * 2) * 0x010101;
        assertFalse(FlatFrame.isFlat(gradient));
    }
}
