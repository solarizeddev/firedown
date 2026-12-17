package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;

import com.solarized.firedown.utils.MessageHelper;

import org.junit.Test;

/** The row's error for a hidden page that handed over no session. */
public class SabrSessionErrorTest {

    @Test
    public void signInIsALoginError() {
        assertEquals(MessageHelper.NEEDS_LOGIN,
                SabrStrategy.sessionError("LOGIN_REQUIRED: Sign in to confirm your age"));
    }

    @Test
    public void aVideoThePlayerWillNotPlayIsUnavailable() {
        for (String r : new String[]{"UNPLAYABLE: Video unavailable", "ERROR: This video is private",
                "LIVE_STREAM_OFFLINE", "AGE_CHECK_REQUIRED", "CONTENT_CHECK_REQUIRED", "no SABR stream", "NO_STREAM"}) {
            assertEquals(r, MessageHelper.YOUTUBE_UNAVAILABLE, SabrStrategy.sessionError(r));
        }
    }

    @Test
    public void closingThePrivateTabsSaysSo() {
        assertEquals(MessageHelper.PRIVATE_TABS_CLOSED, SabrStrategy.sessionError("private tabs closed"));
    }

    @Test
    public void aPageThatNeverAnsweredIsAConnectionError() {
        for (String r : new String[]{"no session in time", "the page player gave no answer",
                "the player did not start", "pool unavailable", null}) {
            assertEquals(String.valueOf(r), MessageHelper.IOEXCEPTION, SabrStrategy.sessionError(r));
        }
    }
}
