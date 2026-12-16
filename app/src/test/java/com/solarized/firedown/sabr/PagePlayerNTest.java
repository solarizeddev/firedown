package com.solarized.firedown.sabr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

/** The page player's n replaces the solved one only for the same stream (ei). */
public class PagePlayerNTest {

    private static final String URL = "https://rr5---sn-x.googlevideo.com/videoplayback?expire=1&ei=EI_ONE"
            + "&ip=2001%3Aac8%3A23&id=o-A&c=MWEB&n=RAWorWRONG&sparams=expire%2Cei&sig=AB";

    @Before
    public void setUp() {
        PagePlayerN.clearForTest();
    }

    @Test
    public void noPageN_urlUnchanged() {
        assertEquals(URL, PagePlayerN.apply(URL));
    }

    @Test
    public void sameEi_nReplacedInPlace_restByteForByte() {
        PagePlayerN.remember("EI_ONE", "pageSolved_N1");
        String out = PagePlayerN.apply(URL);
        assertEquals(URL.replace("n=RAWorWRONG", "n=pageSolved_N1"), out);
    }

    @Test
    public void otherEi_notApplied() {
        PagePlayerN.remember("EI_TWO", "pageSolved_N1");
        assertEquals(URL, PagePlayerN.apply(URL));
    }

    @Test
    public void newestWins() {
        PagePlayerN.remember("EI_ONE", "first");
        PagePlayerN.remember("EI_ONE", "second");
        assertTrue(PagePlayerN.apply(URL).contains("&n=second&"));
    }

    @Test
    public void await_returnsAtOnceWhenKnown_andStopsWhenStopped() throws InterruptedException {
        PagePlayerN.remember("EI_ONE", "x");
        assertTrue(PagePlayerN.await(URL, 5000, () -> false));
        PagePlayerN.clearForTest();
        long t0 = System.currentTimeMillis();
        assertFalse(PagePlayerN.await(URL, 5000, () -> true));
        assertTrue(System.currentTimeMillis() - t0 < 1000);
    }

    @Test
    public void requestPrime_asksOnceUnknown_notWhenKnownOrUnavailable() {
        java.util.List<String> asked = new java.util.ArrayList<>();
        PagePlayerN.setPrimer(asked::add);
        PagePlayerN.requestPrime(URL);
        assertEquals(java.util.Collections.singletonList("EI_ONE"), asked);
        PagePlayerN.markUnavailable("EI_ONE");
        PagePlayerN.requestPrime(URL);
        assertEquals(1, asked.size());
        PagePlayerN.remember("EI_ONE", "n1");
        PagePlayerN.requestPrime(URL);
        assertEquals(1, asked.size());
    }

    @Test
    public void await_endsAtOnceWhenUnavailable() throws InterruptedException {
        new Thread(() -> {
            try { Thread.sleep(150); } catch (InterruptedException ignored) { }
            PagePlayerN.markUnavailable("EI_ONE");
        }).start();
        long t0 = System.currentTimeMillis();
        assertFalse(PagePlayerN.await(URL, 5000, () -> false));
        assertTrue(System.currentTimeMillis() - t0 < 1500);
    }

    @Test
    public void await_wakesWhenTheNArrives() throws InterruptedException {
        new Thread(() -> {
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
            PagePlayerN.remember("EI_ONE", "late");
        }).start();
        assertTrue(PagePlayerN.await(URL, 5000, () -> false));
    }
}
