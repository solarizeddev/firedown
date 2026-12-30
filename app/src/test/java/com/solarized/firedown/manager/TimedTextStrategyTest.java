package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** The video a YouTube caption URL is for: its token is minted over it. */
public class TimedTextStrategyTest {

    @Test
    public void theVideoIsReadOffTheCaptionUrl() {
        assertEquals("aqz-KE-bpKQ", TimedTextStrategy.videoIdOf(
                "https://m.youtube.com/api/timedtext?v=aqz-KE-bpKQ&ei=x&caps=asr&lang=en&fmt=json3"));
        assertEquals("a_B-4567890", TimedTextStrategy.videoIdOf("https://www.youtube.com/api/timedtext?lang=en&v=a_B-4567890"));
    }

    @Test
    public void anythingElseNamesNone() {
        assertNull(TimedTextStrategy.videoIdOf(null));
        assertNull(TimedTextStrategy.videoIdOf("https://www.youtube.com/api/timedtext?lang=en&cv=aqz-KE-bpKQ"));
        assertNull(TimedTextStrategy.videoIdOf("https://www.youtube.com/api/timedtext?v=short&lang=en"));
        assertNull(TimedTextStrategy.videoIdOf("https://www.youtube.com/api/timedtext?v=waytoolongforanid"));
    }
}
