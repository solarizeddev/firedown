import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * H.264 coded as field pairs in MPEG-TS, as broadcast sends 1080i: every
 * picture is two access units. In one layout a PES holds both and only the
 * first has a time; in the other each field has a PES of its own. x264 codes
 * no field pictures: fixtures/paff/make.py made these from the JM reference
 * encoder's output (50 frames, 25 per second, B-frames, an IDR every 5).
 */
final class Interlaced {

    static void run() throws Exception {
        for (String layout : new String[] {"frame", "field"}) {
            byte[] ts = Files.readAllBytes(Path.of(System.getenv("PROBE_FIXTURES")).resolve("paff").resolve(layout + ".ts"));
            Path dir = HlsHarness.work.resolve("paff_" + layout);
            Files.createDirectories(dir);
            // Cut at the sixth PAT (an IDR every 5 frames): two segments of a second.
            int cut = 0;
            int pats = 0;
            for (int p = 0; p < ts.length; p += 188) {
                if ((ts[p + 1] & 0x1F) == 0 && ts[p + 2] == 0 && ++pats == 6) {
                    cut = p;
                }
            }
            Files.write(dir.resolve("whole.ts"), ts);
            Files.write(dir.resolve("s0.ts"), Arrays.copyOf(ts, cut));
            Files.write(dir.resolve("s1.ts"), Arrays.copyOfRange(ts, cut, ts.length));
            Files.writeString(dir.resolve("index.m3u8"), "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                    + "#EXTINF:1.0,\ns0.ts\n#EXTINF:1.0,\ns1.ts\n#EXT-X-ENDLIST\n");
            Path out = HlsHarness.download("paff_" + layout + "/index.m3u8", "paff_" + layout + ".mp4");
            List<String> want = decoded(dir.resolve("whole.ts"));
            List<String> got = decoded(out);
            String name = "interlaced, a PES per " + layout;
            HlsHarness.check(name + ": every picture, in order (" + got.size() + " of " + want.size() + ")",
                    want.size() == 50 && hashes(want).equals(hashes(got)));
            HlsHarness.check(name + ": 25 a second, evenly (" + steps(got) + ")", steps(got).equals("[40]"));
            HlsHarness.check(name + ": 2 s (" + HlsHarness.duration(out) + ")", Math.abs(HlsHarness.duration(out) - 2.0) < 0.045);
            HlsHarness.check(name + ": decodes clean " + HlsHarness.decodeErrors(out), HlsHarness.decodeErrors(out).isEmpty());
            List<Double> dts = new ArrayList<>();
            for (String l : HlsHarness.probe(out, "v:0", "packet=dts_time").split("\n")) {
                if (!l.isBlank()) dts.add(Double.parseDouble(l.trim().replace(",", "")));
            }
            boolean up = true;
            for (int i = 1; i < dts.size(); i++) up &= dts.get(i) > dts.get(i - 1);
            HlsHarness.check(name + ": decode times rise (" + dts.size() + " samples)", up);
        }
    }

    /** "ms md5" per decoded picture. */
    private static List<String> decoded(Path f) throws Exception {
        List<String> out = new ArrayList<>();
        for (String l : HlsHarness.exec("ffmpeg", "-v", "error", "-i", f.toString(), "-map", "0:v:0", "-fps_mode",
                "passthrough", "-enc_time_base", "1/1000", "-f", "framemd5", "-").split("\n")) {
            if (l.isBlank() || l.startsWith("#")) continue;
            String[] c = l.split(",");
            if (c.length < 6) continue;
            out.add(c[2].trim() + " " + c[5].trim());
        }
        return out;
    }

    private static List<String> hashes(List<String> frames) {
        List<String> out = new ArrayList<>();
        for (String f : frames) out.add(f.split(" ")[1]);
        return out;
    }

    /** The distinct steps between pictures, ms. */
    private static String steps(List<String> frames) {
        java.util.TreeSet<Long> s = new java.util.TreeSet<>();
        for (int i = 1; i < frames.size(); i++) {
            s.add(Long.parseLong(frames.get(i).split(" ")[0]) - Long.parseLong(frames.get(i - 1).split(" ")[0]));
        }
        return s.toString();
    }
}
