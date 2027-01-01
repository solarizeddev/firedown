package com.solarized.firedown.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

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

    /** Brightcove's shape (Fox News): two audio groups, a subtitle rendition,
     *  I-frame playlists, addresses on another host. */
    private static final String BRIGHTCOVE = "#EXTM3U\n#EXT-X-VERSION:4\n"
            + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio-0\",NAME=\"en (Main)\",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE=\"en\",URI=\"https://m.example/a0/rendition.m3u8?t=1\"\n"
            + "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subtitles-0\",NAME=\"English\",DEFAULT=YES,LANGUAGE=\"en\",URI=\"https://m.example/s0/rendition.m3u8?t=1\"\n"
            + "#EXT-X-STREAM-INF:PROGRAM-ID=0,BANDWIDTH=1002100,CODECS=\"mp4a.40.2,avc1.4d401e\",RESOLUTION=768x432,AUDIO=\"audio-0\",CLOSED-CAPTIONS=NONE,SUBTITLES=\"subtitles-0\"\n"
            + "https://m.example/v432/rendition.m3u8?t=1\n"
            + "#EXT-X-I-FRAME-STREAM-INF:PROGRAM-ID=0,BANDWIDTH=1002100,RESOLUTION=768x432,URI=\"https://m.example/i432/iframes.m3u8?t=1\"\n"
            + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio-1\",NAME=\"en (Main)\",DEFAULT=YES,LANGUAGE=\"en\",URI=\"https://m.example/a1/rendition.m3u8?t=1\"\n"
            + "#EXT-X-STREAM-INF:PROGRAM-ID=0,BANDWIDTH=326700,CODECS=\"mp4a.40.2,avc1.42c00d\",RESOLUTION=320x180,AUDIO=\"audio-1\",SUBTITLES=\"subtitles-0\"\n"
            + "https://m.example/v180/rendition.m3u8?t=1\n"
            + "#EXT-X-STREAM-INF:PROGRAM-ID=0,BANDWIDTH=1819400,CODECS=\"mp4a.40.2,avc1.4d401f\",RESOLUTION=1280x720,AUDIO=\"audio-0\",SUBTITLES=\"subtitles-0\"\n"
            + "https://m.example/v720/rendition.m3u8?t=1\n";

    @Test
    public void subtitleRenditionDoesNotCostTheSound() throws Exception {
        JSONArray v = M3U8Parser.parseMaster(BRIGHTCOVE, BASE);
        assertEquals(3, v.length());
        assertEquals(720, v.getJSONObject(0).getInt("height"));
        assertEquals("https://m.example/v720/rendition.m3u8?t=1", v.getJSONObject(0).getString("url"));
        assertEquals("https://m.example/a0/rendition.m3u8?t=1", v.getJSONObject(0).getString("audioUrl"));
        for (int i = 0; i < v.length(); i++) {
            assertTrue(v.getJSONObject(i).getString("audioUrl").contains("/a"));
        }
    }

    @Test
    public void playlistsAreEveryPartButTheIframes() {
        List<String> all = M3U8Parser.playlists(BRIGHTCOVE, BASE);
        assertEquals(6, all.size());
        for (String part : new String[]{"a0", "a1", "s0", "v180", "v432", "v720"}) {
            assertTrue(part, all.contains("https://m.example/" + part + "/rendition.m3u8?t=1"));
        }
        assertEquals(List.of("https://stitch.example/hls/episode/64/x/v.m3u8"),
                M3U8Parser.playlists("#EXTM3U\r\n#EXT-X-STREAM-INF:BANDWIDTH=1\r\nx/v.m3u8\r\n", BASE));
        assertTrue(M3U8Parser.playlists("#EXTM3U\n#EXTINF:4,\na.ts\n", BASE).isEmpty());
        assertTrue(M3U8Parser.playlists(null, BASE).isEmpty());
    }

    private static String audioOf(String... media) throws Exception {
        StringBuilder text = new StringBuilder("#EXTM3U\n");
        for (String m : media) text.append("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",").append(m).append('\n');
        text.append("#EXT-X-STREAM-INF:BANDWIDTH=9,RESOLUTION=640x360,AUDIO=\"a\"\nv.m3u8\n");
        String url = M3U8Parser.parseMaster(text.toString(), BASE).getJSONObject(0).optString("audioUrl", "");
        return url.substring(url.lastIndexOf('/') + 1);
    }

    @Test
    public void aGroupsDefaultLanguageIsTaken() throws Exception {
        String describes = "CHARACTERISTICS=\"public.accessibility.describes-video\"";
        assertEquals("en.m3u8", audioOf("NAME=\"en\",DEFAULT=YES,URI=\"en.m3u8\"", "NAME=\"es\",DEFAULT=NO,URI=\"es.m3u8\""));
        assertEquals("es.m3u8", audioOf("NAME=\"en\",DEFAULT=NO,URI=\"en.m3u8\"", "NAME=\"es\",URI=\"es.m3u8\",DEFAULT=YES"));
        assertEquals("en.m3u8", audioOf("NAME=\"en\",URI=\"en.m3u8\"", "NAME=\"es\",URI=\"es.m3u8\""));
        assertEquals("en.m3u8", audioOf("NAME=\"ad\",DEFAULT=YES," + describes + ",URI=\"ad.m3u8\"", "NAME=\"en\",URI=\"en.m3u8\""));
        assertEquals("ad.m3u8", audioOf("NAME=\"ad\"," + describes + ",URI=\"ad.m3u8\""));
    }

    @Test
    public void soundInTheVideoIsNotReplacedByAnotherLanguage() throws Exception {
        assertEquals("", audioOf("NAME=\"en\",DEFAULT=YES", "NAME=\"es\",URI=\"es.m3u8\""));
        assertEquals("", audioOf("NAME=\"en\"", "NAME=\"es\",URI=\"es.m3u8\""));
        assertEquals("es.m3u8", audioOf("NAME=\"en\"", "NAME=\"es\",DEFAULT=YES,URI=\"es.m3u8\""));
        // Nor by another group's, where one variant has its own.
        JSONArray v = M3U8Parser.parseMaster("#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"in\",NAME=\"en\",DEFAULT=YES\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"out\",NAME=\"en\",DEFAULT=YES,URI=\"en.m3u8\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=9,RESOLUTION=1280x720,AUDIO=\"in\"\nhi.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=5,RESOLUTION=640x360,AUDIO=\"out\"\nlo.m3u8\n", BASE);
        assertFalse(v.getJSONObject(0).has("audioUrl"));
        assertTrue(v.getJSONObject(1).getString("audioUrl").endsWith("/en.m3u8"));
    }

    private static String subtitlesOf(String... media) {
        StringBuilder text = new StringBuilder("#EXTM3U\n");
        for (String m : media) text.append("#EXT-X-MEDIA:").append(m).append("\r\n");
        StringBuilder out = new StringBuilder();
        for (M3U8Parser.Subtitle s : M3U8Parser.subtitles(text + "#EXT-X-STREAM-INF:BANDWIDTH=9\nv.m3u8\n", BASE)) {
            out.append(s.language).append(' ').append(s.url.substring(s.url.lastIndexOf('/') + 1)).append('|');
        }
        return out.toString();
    }

    /** niconico: one file, signed anew for each sound it is listed with. */
    @Test
    public void aVideoListedOncePerSoundIsOneQuality() throws Exception {
        StringBuilder m = new StringBuilder("#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a192\",NAME=\"Main\",DEFAULT=YES,URI=\"a192.m3u8?s=1\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a64\",NAME=\"Main\",DEFAULT=YES,URI=\"a64.m3u8?s=2\"\n");
        int[][] sizes = {{406, 720, 3345172}, {270, 480, 2734761}, {202, 360, 1054563}, {82, 144, 293986}};
        int signature = 10;
        for (int[] z : sizes) {
            for (String group : new String[]{"a64", "a192"}) {
                m.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(z[2] + (group.equals("a192") ? 177673 : 0))
                        .append(",RESOLUTION=").append(z[0]).append('x').append(z[1])
                        .append(",CODECS=\"avc1.4d401f,mp4a.40.2\",AUDIO=\"").append(group).append("\"\n")
                        .append("v").append(z[1]).append(".m3u8?s=").append(signature++).append('\n');
            }
        }
        JSONArray v = M3U8Parser.parseMaster(m.toString(), "https://x.example/master.m3u8");
        assertEquals(4, v.length());
        String[] sound = {"a192", "a192", "a64", "a64"};
        for (int i = 0; i < 4; i++) {
            assertEquals(sizes[i][1], v.getJSONObject(i).getInt("height"));
            assertEquals(sizes[i][2] + 177673, v.getJSONObject(i).getInt("bitrate"));
            assertTrue(v.getJSONObject(i).getString("audioUrl").contains(sound[i] + ".m3u8"));
        }
    }

    /** One path, told apart by its query: several files, all kept. */
    @Test
    public void onePathWithSeveralFilesKeepsThem() throws Exception {
        String head = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Main\",URI=\"a.m3u8\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"b\",NAME=\"Main\",URI=\"b.m3u8\"\n";
        String sizes = head + "#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720,AUDIO=\"a\"\nx.tar?r=1\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360,AUDIO=\"b\"\nx.tar?r=2\n";
        assertEquals(2, M3U8Parser.parseMaster(sizes, "https://x.example/m.m3u8").length());
        String group = head + "#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720,AUDIO=\"a\"\nx.tar?r=1\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720,AUDIO=\"a\"\nx.tar?r=2\n";
        assertEquals(2, M3U8Parser.parseMaster(group, "https://x.example/m.m3u8").length());
        // 30 and 60 frames by query alone, each with both sounds.
        StringBuilder rates = new StringBuilder(head);
        int bandwidth = 1;
        for (String g : new String[]{"a", "b"}) {
            for (String fps : new String[]{"30", "60"}) {
                rates.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(bandwidth++)
                        .append(",RESOLUTION=1280x720,AUDIO=\"").append(g).append("\"\nx?f=").append(fps).append(g).append('\n');
            }
        }
        assertEquals(4, M3U8Parser.parseMaster(rates.toString(), "https://x.example/m.m3u8").length());
        String codecs = head + "#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720,CODECS=\"avc1.4d401f\",AUDIO=\"a\"\nx?c=1\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720,CODECS=\"hvc1.1.6.L93\",AUDIO=\"b\"\nx?c=2\n";
        assertEquals(2, M3U8Parser.parseMaster(codecs, "https://x.example/m.m3u8").length());
        String unknown = head + "#EXT-X-STREAM-INF:BANDWIDTH=2,CODECS=\"avc1.4d401f\",AUDIO=\"a\"\nx.tar?r=1\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS=\"avc1.4d401f\",AUDIO=\"b\"\nx.tar?r=2\n";
        assertEquals(2, M3U8Parser.parseMaster(unknown, "https://x.example/m.m3u8").length());
    }

    @Test
    public void subtitlesOnePerLanguage() {
        assertEquals("en rendition.m3u8?t=1|", subtitlesOf("TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"English\",DEFAULT=YES,LANGUAGE=\"en\",URI=\"https://m.example/s0/rendition.m3u8?t=1\""));
        assertEquals("de de.m3u8|es-419 es.m3u8|und x.m3u8|", subtitlesOf(
                "TYPE=SUBTITLES,NAME=\"German\",FORCED=NO,URI=\"subtitles/de.m3u8\",LANGUAGE=\"de\"",
                "TYPE=AUDIO,NAME=\"a\",LANGUAGE=\"en\",URI=\"a.m3u8\"",
                "TYPE=CLOSED-CAPTIONS,NAME=\"cc\",LANGUAGE=\"en\",INSTREAM-ID=\"CC1\"",
                "TYPE=SUBTITLES,LANGUAGE=\"es-419\",URI=\"es.m3u8\"", "TYPE=SUBTITLES,NAME=\"?\",URI=\"x.m3u8\"",
                "TYPE=SUBTITLES,LANGUAGE=\"it\""));
        // Forced lines are not the film's subtitles; alone they are what there is.
        assertEquals("en full.m3u8|fr f.m3u8|", subtitlesOf(
                "TYPE=SUBTITLES,LANGUAGE=\"en\",FORCED=YES,URI=\"forced.m3u8\"", "TYPE=SUBTITLES,LANGUAGE=\"en\",URI=\"full.m3u8\"",
                "TYPE=SUBTITLES,LANGUAGE=\"en\",URI=\"sdh.m3u8\"", "TYPE=SUBTITLES,LANGUAGE=\"fr\",URI=\"f.m3u8\",FORCED=YES"));
        assertTrue(M3U8Parser.subtitles(null, BASE).isEmpty());
        assertEquals("en", M3U8Parser.subtitles(BRIGHTCOVE, BASE).get(0).language);
    }
}
