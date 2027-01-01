package com.solarized.firedown.okhttp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import okhttp3.Headers;

public class SafeHeadersTest {

    @Test
    public void aWholeFileIsAskedForWithoutThePlayersRange() {
        for (String range : new String[]{"Range", "range", "RANGE"}) {
            Map<String, String> h = new HashMap<>();
            h.put(range, "bytes=0-123187");
            h.put("if-range", "\"tag\"");
            h.put("If-None-Match", "\"tag\"");
            h.put("Referer", "https://webtorrent.io/");
            h.put("accept-ranges", "bytes");
            Headers whole = SafeHeaders.ofWhole(h);
            assertNull(range, whole.get("Range"));
            assertNull(whole.get("If-Range"));
            assertEquals("https://webtorrent.io/", whole.get("referer"));
            assertEquals(2, whole.size());
            assertEquals("bytes=0-123187", SafeHeaders.of(h).get("range"));
        }
    }
}
