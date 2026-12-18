package com.solarized.firedown.manager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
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

    /** Only a name the page gave may be shortened by the engine
     *  (FileUriHelper.shortenTitle); one the person chose is theirs. */
    @Test
    public void onlyACapturesTitle_mayBeShortened() {
        BrowserDownloadEntity page = entity(false, true, false);
        page.setFileUrl("https://video.example/a.m3u8");
        page.setFileName("A long post title");
        assertTrue(DownloadRequest.from(page).isTitleFromCapture());
        BrowserDownloadEntity chosen = entity(true, false, false);
        chosen.setFileUrl("https://video.example/a.m3u8");
        chosen.setFileName("My name");
        assertFalse(DownloadRequest.from(chosen).isTitleFromCapture());
        assertFalse(DownloadRequest.from(chosen).toBuilder().build().isTitleFromCapture());
        assertTrue(DownloadRequest.from(page).toBuilder().build().isTitleFromCapture());
    }

    /** A name from a server or the URL, and a subtitle's "title [lang]", are
     *  not shortened (the 150 safety cap only; the tag is never cut). */
    @Test
    public void aServerOrUrlName_andASubtitle_areNotShortened() {
        BrowserDownloadEntity fromUrl = entity(false, false, false);
        fromUrl.setFileUrl("https://files.example/a1b2c3.mp4");
        fromUrl.setFileName("a1b2c3.mp4");
        assertFalse(DownloadRequest.from(fromUrl).isTitleFromCapture());
        BrowserDownloadEntity subtitle = entity(false, true, false);
        subtitle.setFileUrl("https://video.example/a.vtt");
        subtitle.setFileName("A long title [English]");
        subtitle.setType(UrlType.SUBTITLE.getValue());
        assertFalse(DownloadRequest.from(subtitle).isTitleFromCapture());
    }

    /** The full title rides apart from the name: a typed name or a copy of
     *  the request keeps it (file_title). */
    @Test
    public void theCapturesTitle_ridesApartFromTheName() {
        BrowserDownloadEntity page = entity(false, true, false);
        page.setFileUrl("https://video.example/a.m3u8");
        page.setFileName("A long post title. With more words");
        DownloadRequest request = DownloadRequest.from(page);
        assertEquals("A long post title. With more words", request.getTitle());
        DownloadRequest typed = request.toBuilder().name("My name").fileNameForced(true)
                .titleFromCapture(false).build();
        assertEquals("A long post title. With more words", typed.getTitle());
        BrowserDownloadEntity fromUrl = entity(false, false, false);
        fromUrl.setFileUrl("https://files.example/a1b2c3.mp4");
        fromUrl.setFileName("a1b2c3.mp4");
        assertNull(DownloadRequest.from(fromUrl).getTitle());
    }
}
