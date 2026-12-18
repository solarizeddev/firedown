package com.solarized.firedown.phone.dialogs;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.data.entity.DownloadEntity;

import org.junit.Test;

/** The Info sheet's Description row leads with the capture's full title,
 *  only when it says more than the file name (file_title); no separate row. */
public class InfoTitleRowTest {

    private static DownloadEntity row(String name, String title) {
        DownloadEntity e = new DownloadEntity();
        e.setFileName(name);
        e.setFileTitle(title);
        return e;
    }

    @Test
    public void aTitleCutToMakeTheName_isShown() {
        assertTrue(InfoBottomSheetDialogFragment.hasFullTitle(row(
                "You may not understand most of what he says, that’s okay.mp4",
                "You may not understand most of what he says, that’s okay, but bookmark and watch")));
    }

    @Test
    public void noTitle_orOneEqualToTheName_isNotShown() {
        assertFalse(InfoBottomSheetDialogFragment.hasFullTitle(row("clip.mp4", null)));
        assertFalse(InfoBottomSheetDialogFragment.hasFullTitle(row("A short title.mp4", "A short title")));
    }

    @Test
    public void theDescriptionRow_isTheFullTitleThenTheAuthor() {
        DownloadEntity cut = row("You may not understand.mp4", "You may not understand most of it");
        assertEquals("You may not understand most of it\n@DocumentingBTC",
                InfoBottomSheetDialogFragment.describe(cut, "@DocumentingBTC"));
        assertEquals("You may not understand most of it", InfoBottomSheetDialogFragment.describe(cut, null));
        assertEquals("@DocumentingBTC",
                InfoBottomSheetDialogFragment.describe(row("A short title.mp4", "A short title"), "@DocumentingBTC"));
    }

    @Test
    public void aTitleTheNameOnlyRespelled_isNotShown() {
        // Illegal characters became spaces, a collision counter was added:
        // nothing was cut, so the Description row does not repeat the name.
        String title = "What? A: B";
        String base = com.solarized.firedown.utils.FileUriHelper.sanitizeFileName(title);
        assertFalse(InfoBottomSheetDialogFragment.hasFullTitle(row(base + ".mp4", title)));
        assertFalse(InfoBottomSheetDialogFragment.hasFullTitle(row(base + "(1).mp4", title)));
        assertFalse(InfoBottomSheetDialogFragment.hasFullTitle(row("Movie (2024).mp4", "Movie (2024)")));
    }

    @Test
    public void aDescriptionThatStartsWithTheTitle_isNotRepeated() {
        DownloadEntity cut = row("Long title.mp4", "Long title with more words");
        assertEquals("Long title with more words, and the rest of the description",
                InfoBottomSheetDialogFragment.describe(cut, "Long title with more words, and the rest of the description"));
    }
}
