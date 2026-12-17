package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

/**
 * File names built from page titles must stay within the 255-byte limit of a
 * file NAME after the later steps (an extension appended from the mime type,
 * a "(n)" collision counter). A long X post with a full stop in the middle
 * came out at 259 bytes and the download was named "download_<time>".
 */
public class FileUriHelperNameTest {

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** What the download engine ends with for a video: sanitize, then ".mp4"
     *  (checkFileExtension's path for a name without a real extension), then
     *  the worst collision counter the reserve allows for. */
    private static String finalName(String title) {
        return FileUriHelper.sanitizeFileName(title) + "(99999).mp4";
    }

    @Test
    public void longTitleWithAFullStop_fitsAndKeepsItsWords() {
        // The tweet's title as the X parser builds it (t.co link dropped).
        String title = "You may not understand most of what he says, that’s okay, but bookmark and"
                + " watch Andrew Poelstra’s new interview. Andrew is a developer working on"
                + " quantum-proofing Bitcoin and is one of the longest-standing and most influential"
                + " cryptographers in Bitcoin.";
        String name = FileUriHelper.sanitizeFileName(title);
        assertTrue("fits with an extension and a counter: " + bytes(finalName(title)),
                bytes(finalName(title)) <= 255);
        assertTrue("starts with the title: " + name, name.startsWith("You may not understand"));
        assertTrue("keeps the second sentence's start: " + name, name.contains("interview. Andrew"));
        assertFalse(name.startsWith("download_"));
    }

    @Test
    public void aTitleWithAFullStop_isNotSplitIntoAnExtension() {
        assertEquals("156. Valero y Juan", FileUriHelper.sanitizeFileName("156. Valero y Juan"));
        assertEquals("Ep. 5", FileUriHelper.sanitizeFileName("Ep. 5"));
    }

    @Test
    public void aRealExtension_isKept() {
        assertEquals("clip.mp4", FileUriHelper.sanitizeFileName("clip.mp4"));
        assertEquals("archive.tar.gz", FileUriHelper.sanitizeFileName("archive.tar.gz"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 300; i++) sb.append('a');
        String longWithExt = FileUriHelper.sanitizeFileName(sb + ".webm");
        assertTrue(longWithExt.endsWith(".webm"));
        assertTrue("room for a counter: " + bytes(longWithExt), bytes(longWithExt) <= 255 - 7);
    }

    @Test
    public void manyFourByteCharacters_fitAndAreNotSplitInHalf() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 120; i++) sb.append("😀");   // 😀, 4 bytes each
        sb.append(". and then some words");
        String name = FileUriHelper.sanitizeFileName(sb.toString());
        assertTrue("fits: " + bytes(name + "(99999).mp4"), bytes(name + "(99999).mp4") <= 255);
        assertFalse("no broken surrogate pair at the end",
                Character.isHighSurrogate(name.charAt(name.length() - 1)));
    }

    @Test
    public void aLongNameKeepsAReal5PlusCharacterExtension() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) sb.append('a');
        String name = FileUriHelper.sanitizeFileName(sb + ".torrent");
        assertTrue(name, name.endsWith(".torrent"));
        assertTrue("fits: " + bytes(name + "(99999).webm"), bytes(name + "(99999).webm") <= 255);
    }

    @Test
    public void baseNameOf_cutsOnlyARealExtension() {
        assertEquals("Title. More words here", FileUriHelper.baseNameOf("Title. More words here"));
        assertEquals("clip", FileUriHelper.baseNameOf("clip.mp4"));
        assertEquals("x", FileUriHelper.baseNameOf("x.torrent"));
        assertEquals("156. Valero y Juan", FileUriHelper.baseNameOf("156. Valero y Juan.mp3"));
    }

    @Test
    public void nameForMime_aContentlessMimeKeepsTheNameAsIs() {
        // HttpDownloadStrategy: octet-stream says nothing about the file, so a
        // name with a dot keeps its own tail — never doubled ("Title. More
        // words. More words"), which a long title could push past 255 bytes.
        String octet = "application/octet-stream";
        assertEquals("Title. More words", FileUriHelper.nameForMime("Title. More words", octet));
        assertEquals("app.mobileprovision", FileUriHelper.nameForMime("app.mobileprovision", octet));
        assertEquals("x.torrent", FileUriHelper.nameForMime("x.torrent", "application/force-download"));
    }
}
