package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

/** M3U8Parser on a master that states no RESOLUTION (Pluto TV's shape). */
public class M3U8ParserTest {

    private static final String BASE = "https://stitch.example/hls/episode/64/master.m3u8?a=1";

    @Test
    public void videoWithoutResolutionIsVideo() throws Exception {
        JSONArray v = M3U8Parser.parseMaster("#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",LANGUAGE=\"es\",URI=\"audio/es.m3u8?sid=1\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1042180,CODECS=\"avc1.64001F,mp4a.40.2\",AUDIO=\"audio\"\n"
                + "h(576)bw(1042180)/playlist.m3u8?sid=1\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=3321280,CODECS=\"avc1.64001F,mp4a.40.2\",AUDIO=\"audio\"\n"
                + "h(720)bw(3321280)/playlist.m3u8?sid=1\n", BASE);
        assertEquals(2, v.length());
        JSONObject best = v.getJSONObject(0);
        assertEquals("https://stitch.example/hls/episode/64/h(720)bw(3321280)/playlist.m3u8?sid=1", best.getString("url"));
        assertEquals("https://stitch.example/hls/episode/64/audio/es.m3u8?sid=1", best.getString("audioUrl"));
        assertEquals(0, best.getInt("height"));
        assertEquals("h264", best.getString("videoCodec"));
        assertFalse(best.optBoolean("audioOnly"));
    }

    @Test
    public void audioWithoutResolutionStaysAudioOnly() throws Exception {
        JSONArray v = M3U8Parser.parseMaster("#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=900000,CODECS=\"avc1.64001F,mp4a.40.2\",RESOLUTION=640x360\nv.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.5\"\na.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=65000\nunknown.m3u8\n", BASE);
        assertEquals(3, v.length());
        assertEquals(360, v.getJSONObject(0).getInt("height"));
        assertTrue(v.getJSONObject(1).getBoolean("audioOnly"));
        assertTrue(v.getJSONObject(2).getBoolean("audioOnly"));
    }

    @Test
    public void onlyVideoCodecsCount() {
        for (String c : new String[]{"avc1.4d401f,mp4a.40.2", "mp4a.40.2, hvc1.1.6", "av01.0.05M.08", "vp09.00.10.08", "dvh1.05.01"}) {
            assertTrue(c, M3U8Parser.hasVideoCodec(c));
        }
        for (String c : new String[]{"", "mp4a.40.2", "ec-3", "opus", null}) {
            assertFalse(String.valueOf(c), M3U8Parser.hasVideoCodec(c));
        }
    }
}
