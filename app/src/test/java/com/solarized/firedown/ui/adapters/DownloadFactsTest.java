package com.solarized.firedown.ui.adapters;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.utils.Utils;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.text.Bidi;
import java.util.Locale;

/** The facts on a finished download, for every sort, filter and type. */
public class DownloadFactsTest {

    private static final long MB = 1 << 20;
    private Locale mLocale;

    @Before
    public void usLocale() {
        mLocale = Locale.getDefault();
        Locale.setDefault(Locale.US);
    }

    @After
    public void restoreLocale() {
        Locale.setDefault(mLocale);
    }

    @Test
    public void grid_theSizeStaysUnderAFilter() {
        assertEquals("3:40 · 25 MB", DownloadFacts.grid("3:40", 25 * MB, false, false));
        assertEquals("3:40 · 25 MB", DownloadFacts.grid("3:40", 25 * MB, false, true));
        assertEquals("25 MB", DownloadFacts.grid(null, 25 * MB, false, true));
    }

    @Test
    public void grid_sizeSort_dropsTheSizeOnlyBesideTheTypeLabel() {
        assertEquals("3:40", DownloadFacts.grid("3:40", 25 * MB, true, false));
        assertEquals("", DownloadFacts.grid(null, 25 * MB, true, false));
        assertEquals("3:40 · 25 MB", DownloadFacts.grid("3:40", 25 * MB, true, true));
        assertEquals("25 MB", DownloadFacts.grid("", 25 * MB, true, true));
    }

    @Test
    public void list_dropsWhatTheHeaderStates() {
        assertEquals("3:40 · 25 MB · Dec 22", DownloadFacts.list("3:40", 25 * MB, false, "Dec 22"));
        assertEquals("3:40 · 25 MB", DownloadFacts.list("3:40", 25 * MB, false, null));
        assertEquals("3:40 · Dec 22", DownloadFacts.list("3:40", 25 * MB, true, "Dec 22"));
    }

    @Test
    public void anUnknownSize_isLeftOut_neverZero() {
        for (long size : new long[]{0, -1}) {
            assertEquals("3:40", DownloadFacts.grid("3:40", size, false, true));
            assertEquals("", DownloadFacts.grid(null, size, false, true));
            assertEquals("Dec 22", DownloadFacts.list(null, size, false, "Dec 22"));
            assertEquals("", DownloadFacts.list(null, size, false, null));
        }
    }

    /** Every combination: a known size shows once or not at all, and no
     *  separator dangles or doubles. */
    @Test
    public void everyCombination_isWellFormed() {
        for (String secondary : new String[]{null, "", "3:40", "1920x1080", "es"}) {
            for (long size : new long[]{0, 1, 1023, 1024, 5 * MB, 3L << 30}) {
                for (boolean sizeSorted : new boolean[]{false, true}) {
                    for (boolean typeHidden : new boolean[]{false, true}) {
                        wellFormed(DownloadFacts.grid(secondary, size, sizeSorted, typeHidden),
                                size, !sizeSorted || typeHidden);
                    }
                    wellFormed(DownloadFacts.list(secondary, size, sizeSorted, null), size, !sizeSorted);
                    wellFormed(DownloadFacts.list(secondary, size, sizeSorted, "Dec 22"), size, !sizeSorted);
                }
            }
        }
    }

    private static void wellFormed(String text, long size, boolean stated) {
        assertFalse(text, text.startsWith(" ") || text.endsWith(" ") || text.contains("·  ·") || text.contains("· ·"));
        assertFalse(text, text.startsWith("·") || text.endsWith("·"));
        int count = 0;
        for (String fact : text.split(" · ")) {
            assertFalse("a bare zero in " + text, fact.equals("0"));
            if (size > 0 && fact.equals(Utils.getFileSize(size))) count++;
        }
        assertEquals(text, size > 0 && stated ? 1 : 0, count);
    }

    /** The unit changes exactly at its power of 1024, as the size sort's
     *  buckets do: nothing under "> 1 GB" may read as megabytes. */
    @Test
    public void theUnitChangesWhereTheSizeBucketsDo() {
        assertEquals("1 KB", Utils.getFileSize(1024));
        assertEquals("1 MB", Utils.getFileSize(MB));
        assertEquals("1 GB", Utils.getFileSize(1024 * MB));
        assertEquals("1 TB", Utils.getFileSize(1024L * 1024 * MB));
        for (long unit : new long[]{1024, MB, 1024 * MB}) {
            String below = Utils.getFileSize(unit - 1), at = Utils.getFileSize(unit);
            assertFalse("just under " + at + " reads " + below, below.startsWith("1,024"));
            assertTrue(at, at.startsWith("1 "));
        }
    }

    /** What the eye meets, from the right end of the line leftwards. */
    @Test
    public void rightToLeftTheFactsFollowTheTypeInOrder() {
        String line = " · 1080p · 0:40 · 45 MB · CC ES";
        assertEquals(line, DownloadFacts.inReadingOrder(line, false));
        assertEquals("", DownloadFacts.inReadingOrder("", true));
        assertEquals("CC ES · 45 MB · 0:40 · 1080p · ", onScreen(DownloadFacts.inReadingOrder(line, true)));
        assertEquals("0:40 · 1080p", onScreen(DownloadFacts.inReadingOrder("1080p · 0:40", true)));
    }

    /** The characters as drawn, left to right, the direction marks left out. */
    private static String onScreen(String line) {
        Bidi bidi = new Bidi(line, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT);
        byte[] levels = new byte[line.length()];
        Character[] drawn = new Character[line.length()];
        for (int i = 0; i < drawn.length; i++) {
            levels[i] = (byte) bidi.getLevelAt(i);
            drawn[i] = line.charAt(i);
        }
        Bidi.reorderVisually(levels, 0, drawn, 0, drawn.length);
        StringBuilder text = new StringBuilder();
        for (char c : drawn) if (c < '\u2000') text.append(c);
        return text.toString();
    }
}
