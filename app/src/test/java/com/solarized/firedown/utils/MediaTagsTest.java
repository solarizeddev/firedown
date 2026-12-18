package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.Map;

/** What a download's file is tagged with (MediaTags). */
public class MediaTagsTest {

    @Test
    public void aCaptureTitle_andAnAuthor_areTheTags() {
        Map<String, String> tags = MediaTags.of("A full title. With more", "@DocumentingBTC", "/x/a.mp4");
        assertEquals("A full title. With more", tags.get("title"));
        assertEquals("@DocumentingBTC", tags.get("artist"));
        assertEquals(2, tags.size());
    }

    @Test
    public void noCaptureTitle_noTags() {
        assertNull(MediaTags.of(null, "@someone", "/x/a.mp4"));
        assertNull(MediaTags.of("  ", "@someone", "/x/a.mp4"));
    }

    @Test
    public void aLongOrMultiLineDescription_isNotAnArtist() {
        assertFalse(MediaTags.of("Title", "line one\nline two", "/x/a.mp4").containsKey("artist"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 81; i++) sb.append('a');
        assertFalse(MediaTags.of("Title", sb.toString(), "/x/a.mp4").containsKey("artist"));
        assertFalse(MediaTags.of("Same", "Same", "/x/a.mp4").containsKey("artist"));
    }

    @Test
    public void mpegTs_getsNoTags() {
        assertNull(MediaTags.of("Title", "@someone", "/x/a.ts"));
        assertNull(MediaTags.of("Title", "@someone", "/x/A.TS"));
    }

    @Test
    public void theAuthorRule_atItsEdges() {
        assertFalse(MediaTags.isAuthor(null));
        assertFalse(MediaTags.isAuthor("   "));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 80; i++) sb.append('a');
        assertEquals(sb.toString(), MediaTags.of("Title", "  " + sb + "  ", "/x/a.mp4").get("artist"));
        assertEquals("Title", MediaTags.of("  Title  ", null, null).get("title"));
    }

    @Test
    public void aVeryLongTitle_isCapped() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) sb.append(i % 10 == 9 ? ' ' : 'w');
        String title = MediaTags.of(sb.toString(), null, "/x/a.mp4").get("title");
        org.junit.Assert.assertTrue(title.length() <= MediaTags.MAX_TITLE_CHARS);
    }
}
