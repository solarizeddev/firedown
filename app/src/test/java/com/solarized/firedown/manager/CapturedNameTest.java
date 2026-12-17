package com.solarized.firedown.manager;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.solarized.firedown.data.entity.BrowserDownloadEntity;

import org.junit.Test;

/** A capture's own name (a parser's title) is kept: a server's
 *  Content-Disposition or a redirect's URL never replaces it. */
public class CapturedNameTest {

    private static BrowserDownloadEntity entity(boolean forced, boolean namedByPage, boolean pageTitled) {
        BrowserDownloadEntity e = new BrowserDownloadEntity();
        e.setFileNameForced(forced);
        e.setNamedByPage(namedByPage);
        e.setPageTitled(pageTitled);
        return e;
    }

    @Test
    public void aParsersTitle_isKept() {
        // An X post's text, a video's own title: named by the page, not the page's title.
        assertTrue(DownloadRequest.keepsCapturedName(entity(false, true, false)));
    }

    @Test
    public void aUserSetName_isKept() {
        assertTrue(DownloadRequest.keepsCapturedName(entity(true, false, false)));
    }

    @Test
    public void aGenericPageTitle_orNoName_letsTheServerNameIt() {
        assertFalse(DownloadRequest.keepsCapturedName(entity(false, true, true)));
        assertFalse(DownloadRequest.keepsCapturedName(entity(false, false, false)));
    }
}
