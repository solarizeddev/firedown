package com.solarized.firedown;

import static org.junit.Assert.assertEquals;

import com.bumptech.glide.load.Options;

import org.junit.Test;

/** The position the FFmpeg Glide decoders ask the native thumbnailer for. */
public class GlideRequestOptionsTest {

    @Test
    public void nothingSet_isAuto_notTheHeadFrame() {
        // LENGTH and FRAME default to 0 (never null): "not set" must mean
        // auto (-1, a few seconds in), not position 0 (the black head frame).
        assertEquals(GlideRequestOptions.AUTO_POSITION, GlideRequestOptions.streamPosition(new Options()));
    }

    @Test
    public void zeroOrNegative_isNotSet() {
        Options o = new Options().set(GlideRequestOptions.LENGTH, 0L).set(GlideRequestOptions.FRAME, -5L);
        assertEquals(GlideRequestOptions.AUTO_POSITION, GlideRequestOptions.streamPosition(o));
    }

    @Test
    public void theViewersLength_isPassedThrough() {
        Options o = new Options().set(GlideRequestOptions.LENGTH, 59_000_000L);
        assertEquals(59_000_000L, GlideRequestOptions.streamPosition(o));
    }

    @Test
    public void theListsFrame_winsOverLength() {
        // A Regenerate position must reach the Uri fallback too.
        Options o = new Options().set(GlideRequestOptions.FRAME, 7_000_000L)
                .set(GlideRequestOptions.LENGTH, 59_000_000L);
        assertEquals(7_000_000L, GlideRequestOptions.streamPosition(o));
    }
}
