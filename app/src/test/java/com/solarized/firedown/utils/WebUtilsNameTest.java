package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** The file name built from a capture's name and description. */
public class WebUtilsNameTest {

    @Test
    public void aTextThatRepeatsTheNameIsNotAppended() {
        assertEquals("Headhunters", WebUtils.joinNameAndText("Headhunters", "Headhunters"));
        assertEquals("Headhunters", WebUtils.joinNameAndText("Headhunters", " headhunters\n"));
    }

    @Test
    public void aDifferentTextIsAppendedCutAtFifty() {
        assertEquals("user - A clip", WebUtils.joinNameAndText("user", "A\nclip https://t.co/x"));
        assertEquals("user - " + "a".repeat(50), WebUtils.joinNameAndText("user", "a".repeat(60)));
    }

    @Test
    public void eitherAlone() {
        assertEquals("user", WebUtils.joinNameAndText("user", null));
        assertEquals("user", WebUtils.joinNameAndText("user", "https://t.co/x"));
        assertEquals("A clip", WebUtils.joinNameAndText("", "A clip"));
        assertEquals("A clip", WebUtils.joinNameAndText(null, "A clip"));
        assertNull(WebUtils.joinNameAndText(null, null));
    }
}
