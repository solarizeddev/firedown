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

    @Test
    public void aFileInAnArchiveKeepsItsPlace() {
        // Rumble: the playlist of one quality, inside that quality's .tar.
        String playlist = "https://hugh.cdn.rumble.example/v/kjIaB.haa.tar?r_file=chunklist.m3u8&r_type=application%2Fvnd.apple.mpegurl&r_range=328225792-328232217";
        org.junit.Assert.assertEquals(playlist, WebUtils.deParameterize(playlist));
        org.junit.Assert.assertEquals("https://h.example/v.tar?r_file=a.ts&r_range=5-9", WebUtils.deParameterize("https://h.example/v.tar?r_range=5-9&r_file=a.ts&range=1-2".replace("r_range=5-9&r_file=a.ts", "r_file=a.ts&r_range=5-9")));
        // A range of one plain file, and the other directives, still go.
        org.junit.Assert.assertEquals("https://h.example/v.mp4?t=1", WebUtils.deParameterize("https://h.example/v.mp4?r_range=5-9&t=1&bytestart=0"));
        org.junit.Assert.assertEquals("https://h.example/v.m3u8", WebUtils.deParameterize("https://h.example/v.m3u8?_HLS_skip=YES&_HLS_msn=4"));
    }
}
