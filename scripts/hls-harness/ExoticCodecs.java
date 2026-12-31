import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.extractor.DefaultExtractorInput;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;

import com.solarized.firedown.hls.HlsUnsupportedException;
import com.solarized.firedown.hls.SourceSampleEntry;

import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Codecs no writer here built before: AC-4, DTS (core, HD, Express), MPEG-H,
 * IAMF and Opus in fMP4 (the source's own sample entry), DTS and MPEG-H in TS
 * (entries built from the stream), Opus in TS (our reader), LATM and MPEG-4
 * part 2 in TS. Fixtures are Media3's own test streams (its test_data), and
 * the reference is Media3's extractor reading the source: our output, read
 * back by Media3's MP4 extractor, must hold the same samples, byte for byte,
 * at the same times, under the same MIME type.
 */
final class ExoticCodecs {

    private ExoticCodecs() {
    }

    static Path media;

    static void run() throws Exception {
        String dir = System.getenv("MEDIA3_MEDIA");
        if (dir == null || !Files.isDirectory(Path.of(dir))) {
            HlsHarness.check("exotic codecs: Media3 test media present (MEDIA3_MEDIA)", false);
            return;
        }
        media = Path.of(dir);
        // fMP4: the source's own entry.
        fmp4("AC-4 in fMP4", "mp4/sample_ac4_fragmented.mp4");
        fmp4("AC-4 level 4 in fMP4", "mp4/sample_ac4_level4_fragmented.mp4");
        fmp4("DTS-HD MA in fMP4", "mp4/sample_fragmented_dts_hd_ma.mp4");
        fmp4("DTS Express in fMP4", "mp4/sample_fragmented_dts_express.mp4");
        fmp4("MPEG-H mhm1 in fMP4", "mp4/sample_mhm1_bl_cicp1_fragmented.mp4");
        fmp4("MPEG-H mhm1 with a config change in fMP4", "mp4/sample_mhm1_bl_configchange_fragmented.mp4");
        fmp4("MPEG-H LC mhm1 in fMP4", "mp4/sample_mhm1_lcbl_cicp1_fragmented.mp4");
        fmp4("IAMF in fMP4", "mp4/sample_fragmented_iamf.mp4");
        fmp4("Opus in fMP4", "mp4/sample_opus_fragmented.mp4");
        // TS: entries built from the stream.
        ts("DTS core in TS", "ts/sample_dts.ts");
        ts("DTS-HD MA in TS", "ts/sample_dts_hd_ma.ts");
        ts("DTS Express in TS", "ts/sample_dts_express.ts");
        ts("H.264 + DTS in TS", "ts/sample_h264_dts_audio.ts");
        ts("MPEG-H in TS", "ts/sample_mpegh_bl_cicp1_single.ts");
        ts("MPEG-H in TS, one frame across PES", "ts/sample_mpegh_bl_cicp1_cont.ts");
        ts("MPEG-H with a config change in TS", "ts/sample_mpegh_lcbl_configchange_cont.ts");
        ts("AAC LATM in TS", "ts/sample_latm.ts");
        ts("MPEG-4 part 2 in TS", "ts/sample_h263.ts");
        mhaCAsInMp4("MPEG-H in TS: mhaC", "ts/sample_mpegh_bl_cicp1_single.ts", "mp4/sample_mhm1_bl_cicp1.mp4");
        // What still has no writer: an error the row names, not FFmpeg.
        refused("AC-4 in TS", "ts/sample_ac4.ts");
        refused("DTS:X (UHD profile 2) in TS", "ts/sample_dts_uhd.ts");
        opusTs();
        ambiguousStreamType();
    }

    /**
     * Stream type 0x82 is DTS on Blu-ray and SCTE-27 subtitles elsewhere: a
     * 0x82 stream that is not DTS must not take the place of the real audio
     * (E-AC-3 here, whose type 0x87 sorts after it).
     */
    static void ambiguousStreamType() throws Exception {
        String name = "exotic_0x82";
        Path d = HlsHarness.work.resolve(name);
        Files.createDirectories(d);
        HlsHarness.ff(name, "-f lavfi -i testsrc2=s=320x240:d=4 -f lavfi -i sine=f=440:d=4:sample_rate=48000"
                + " -map 0:v -map 1:a -map 1:a -c:v libx264 -g 25 -c:a:0 mp2 -c:a:1 eac3 -f mpegts " + d.resolve("seg.ts"));
        byte[] ts = Files.readAllBytes(d.resolve("seg.ts"));
        int patched = retype(ts, 0x03, 0x82) + retype(ts, 0x04, 0x82);
        Files.write(d.resolve("seg.ts"), ts);
        Files.writeString(d.resolve("index.m3u8"), "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:30\n"
                + "#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:4,\nseg.ts\n#EXT-X-ENDLIST\n");
        HlsHarness.check("0x82: the MPEG audio stream retyped as 0x82 (" + patched + " PMTs)", patched > 0);
        Path out;
        try {
            out = HlsHarness.download(name + "/index.m3u8", name + ".mp4");
        } catch (Exception e) {
            HlsHarness.check("0x82 not DTS: downloads (" + e + ")", false);
            return;
        }
        String codec = HlsHarness.probe(out, "a", "stream=codec_name").trim().split("[,\\s]+")[0];
        HlsHarness.check("0x82 not DTS: the E-AC-3 audio kept (" + codec + ")", codec.equals("eac3"));
    }

    /** Changes a stream type in every PMT of a TS file; the CRC is recomputed. */
    static int retype(byte[] ts, int from, int to) {
        int n = 0;
        for (int p = 0; p + 188 <= ts.length; p += 188) {
            if ((ts[p + 1] & 0x40) == 0) {
                continue;
            }
            int afc = (ts[p + 3] >> 4) & 3;
            int start = p + 4 + (afc >= 2 ? 1 + (ts[p + 4] & 0xFF) : 0);
            int t = start + 1 + (ts[start] & 0xFF);
            if ((ts[t] & 0xFF) != 0x02) {
                continue;
            }
            int sl = ((ts[t + 1] & 0x0F) << 8) | (ts[t + 2] & 0xFF);
            int end = t + 3 + sl - 4;
            int e = t + 12 + (((ts[t + 10] & 0x0F) << 8) | (ts[t + 11] & 0xFF));
            boolean changed = false;
            while (e + 5 <= end) {
                if ((ts[e] & 0xFF) == from) {
                    ts[e] = (byte) to;
                    changed = true;
                }
                e += 5 + (((ts[e + 3] & 0x0F) << 8) | (ts[e + 4] & 0xFF));
            }
            if (changed) {
                int crc = HlsHarness.crc32Mpeg(ts, t, end);
                ts[end] = (byte) (crc >>> 24);
                ts[end + 1] = (byte) (crc >>> 16);
                ts[end + 2] = (byte) (crc >>> 8);
                ts[end + 3] = (byte) crc;
                n++;
            }
        }
        return n;
    }

    // ---- fMP4 -----------------------------------------------------------------

    static void fmp4(String label, String fixture) throws Exception {
        byte[] src = Files.readAllBytes(media.resolve(fixture));
        int moof = topLevel(src, "moof");
        if (moof < 0) {
            HlsHarness.check(label + ": fixture has a moof", false);
            return;
        }
        String name = "exotic_" + Path.of(fixture).getFileName().toString().replace('.', '_');
        Path d = HlsHarness.work.resolve(name);
        Files.createDirectories(d);
        // One file in byte ranges: these fixtures address their samples from
        // the file's start (tfhd base data offsets), as FFmpeg writes by default.
        Files.write(d.resolve("f.mp4"), src);
        Files.writeString(d.resolve("index.m3u8"), "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:30\n"
                + "#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MAP:URI=\"f.mp4\",BYTERANGE=\"" + moof + "@0\"\n"
                + "#EXTINF:10,\n#EXT-X-BYTERANGE:" + (src.length - moof) + "@" + moof + "\nf.mp4\n#EXT-X-ENDLIST\n");
        Path out;
        try {
            out = HlsHarness.download(name + "/index.m3u8", name + ".mp4");
        } catch (Exception e) {
            HlsHarness.check(label + ": downloads (" + e + ")", false);
            return;
        }
        compare(label, read(new FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED), src),
                read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), Files.readAllBytes(out)));
        List<SourceSampleEntry.Track> s = SourceSampleEntry.tracks(Arrays.copyOfRange(src, 0, moof));
        List<SourceSampleEntry.Track> o = SourceSampleEntry.tracks(Files.readAllBytes(out));
        Map<Integer, Track> srcTracks = read(new FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED), src);
        for (SourceSampleEntry.Track t : s) {
            Track st = srcTracks.get(t.type);
            if (t.type != C.TRACK_TYPE_AUDIO || st == null || !SourceSampleEntry.handles(st.mime)) {
                continue;
            }
            byte[] got = null;
            for (SourceSampleEntry.Track u : o) {
                if (u.type == t.type) {
                    got = u.entry;
                    break;
                }
            }
            HlsHarness.check(label + ": sample entry " + fourcc(t.entry) + " as in the source ("
                    + (got == null ? "none" : t.entry.length + " bytes") + ")", got != null && Arrays.equals(got, t.entry));
        }
    }

    // ---- TS ---------------------------------------------------------------------

    static void ts(String label, String fixture) throws Exception {
        byte[] src = Files.readAllBytes(media.resolve(fixture));
        String name = serveTs(fixture, src);
        Path out;
        try {
            out = HlsHarness.download(name + "/index.m3u8", name + ".mp4");
        } catch (Exception e) {
            HlsHarness.check(label + ": downloads (" + e + ")", false);
            return;
        }
        compare(label, read(tsExtractor(), src),
                read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), Files.readAllBytes(out)));
    }

    static void refused(String label, String fixture) throws Exception {
        byte[] src = Files.readAllBytes(media.resolve(fixture));
        String name = serveTs(fixture, src);
        HlsHarness.refusedAs(label, name + "/index.m3u8", HlsUnsupportedException.Kind.UNSUPPORTED);
    }

    static String serveTs(String fixture, byte[] src) throws IOException {
        String name = "exotic_" + Path.of(fixture).getFileName().toString().replace('.', '_');
        Path d = HlsHarness.work.resolve(name);
        Files.createDirectories(d);
        Files.write(d.resolve("seg.ts"), src);
        Files.writeString(d.resolve("index.m3u8"), "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:30\n"
                + "#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:10,\nseg.ts\n#EXT-X-ENDLIST\n");
        return name;
    }

    /** The MPEG-H config of a TS stream against the mhaC an MP4 of the same content carries. */
    static void mhaCAsInMp4(String label, String ts, String mp4) throws Exception {
        Path out = HlsHarness.work.resolve("exotic_" + Path.of(ts).getFileName().toString().replace('.', '_') + ".mp4");
        if (!Files.exists(out)) {
            HlsHarness.check(label + ": output present", false);
            return;
        }
        String ours = box(Files.readAllBytes(out), "mhaC");
        String theirs = box(Files.readAllBytes(media.resolve(mp4)), "mhaC");
        HlsHarness.check(label + " " + ours + " = " + mp4 + "'s " + theirs, ours.equals(theirs) && !ours.equals("none"));
    }

    static Extractor tsExtractor() {
        return new TsExtractor(TsExtractor.MODE_SINGLE_PMT, 0, SubtitleParser.Factory.UNSUPPORTED,
                new TimestampAdjuster(0),
                new DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS),
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES);
    }

    // ---- Opus in TS ---------------------------------------------------------------

    /**
     * Made by FFmpeg's mpegts muxer (mono, stereo, 5.1; and with video), read
     * by our reader; the reference is FFmpeg's own demuxer: every packet, its
     * size and time, and the channel count.
     */
    static void opusTs() throws Exception {
        String[][] cases = {
                {"Opus mono in TS", "-f lavfi -i sine=f=440:d=6 -ac 1 -c:a libopus -b:a 48k"},
                {"Opus stereo in TS", "-f lavfi -i sine=f=440:d=6 -ac 2 -c:a libopus -b:a 96k"},
                {"Opus 5.1 in TS", "-f lavfi -i sine=f=440:d=6 -ac 6 -c:a libopus -b:a 256k"},
                {"H.264 + Opus in TS", "-f lavfi -i testsrc2=s=320x240:d=6 -f lavfi -i sine=f=440:d=6 -c:v libx264 -g 30 -ac 2 -c:a libopus -b:a 96k"},
        };
        for (String[] c : cases) {
            String name = "exotic_opus_" + c[0].hashCode();
            Path d = HlsHarness.work.resolve(name);
            Files.createDirectories(d);
            HlsHarness.ff(name, c[1] + " -f mpegts " + d.resolve("seg.ts"));
            Files.writeString(d.resolve("index.m3u8"), "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:30\n"
                    + "#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:6,\nseg.ts\n#EXT-X-ENDLIST\n");
            Path out;
            try {
                out = HlsHarness.download(name + "/index.m3u8", name + ".mp4");
            } catch (Exception e) {
                HlsHarness.check(c[0] + ": downloads (" + e + ")", false);
                continue;
            }
            Path src = d.resolve("seg.ts");
            String sp = packets(src);
            String op = packets(out);
            int n = sp.isEmpty() ? 0 : sp.split("\n").length;
            HlsHarness.check(c[0] + ": " + n + " packets, sizes and times as FFmpeg demuxes the source",
                    n > 0 && sp.equals(op));
            String sch = HlsHarness.probe(src, "a", "stream=codec_name,channels").trim().split("\\s+")[0];
            String och = HlsHarness.probe(out, "a", "stream=codec_name,channels").trim().split("\\s+")[0];
            HlsHarness.check(c[0] + ": " + och + " = source " + sch, sch.equals(och));
            List<String> errs = HlsHarness.decodeErrors(out);
            HlsHarness.check(c[0] + ": decodes cleanly" + (errs.isEmpty() ? "" : " " + errs.subList(0, Math.min(3, errs.size()))),
                    errs.isEmpty());
            if (c[0].startsWith("H.264")) {
                int sv = HlsHarness.frames(src, "v");
                int ov = HlsHarness.frames(out, "v");
                HlsHarness.check(c[0] + ": video frames " + ov + " = source " + sv, sv == ov);
            }
        }
    }

    /** The audio packets: size and duration, times relative to the first. */
    static String packets(Path f) throws Exception {
        String s = HlsHarness.exec("ffprobe", "-v", "error", "-select_streams", "a", "-show_entries",
                "packet=pts_time,size", "-of", "csv=p=0", f.toString());
        StringBuilder b = new StringBuilder();
        double first = Double.NaN;
        for (String line : s.split("\n")) {
            String[] p = line.trim().split(",");
            if (p.length < 2 || p[0].equals("N/A")) {
                continue;
            }
            double t = Double.parseDouble(p[0]);
            if (Double.isNaN(first)) {
                first = t;
            }
            b.append(String.format("%.3f", t - first)).append(',').append(p[1]).append('\n');
        }
        return b.toString().trim();
    }

    // ---- the comparison ---------------------------------------------------------

    record Sample(long timeUs, String hash) {
    }

    static final class Track {
        String mime;
        final List<Sample> samples = new ArrayList<>();
    }

    static void compare(String label, Map<Integer, Track> src, Map<Integer, Track> out) {
        for (int type : new int[]{C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO}) {
            Track s = src.get(type);
            Track o = out.get(type);
            String kind = type == C.TRACK_TYPE_VIDEO ? "video" : "audio";
            if (s == null) {
                HlsHarness.check(label + ": no " + kind + " track out either", o == null);
                continue;
            }
            if (o == null) {
                HlsHarness.check(label + ": " + kind + " track written", false);
                continue;
            }
            HlsHarness.check(label + ": " + kind + " read back as " + o.mime + " (source " + s.mime + ")",
                    s.mime != null && s.mime.equals(o.mime));
            List<String> sh = new ArrayList<>();
            List<String> oh = new ArrayList<>();
            for (Sample x : s.samples) {
                sh.add(x.hash);
            }
            for (Sample x : o.samples) {
                oh.add(x.hash);
            }
            // Decode order on both sides. H.264 / H.265 from TS are rewritten
            // (start codes, access unit delimiters): counted, not hashed.
            boolean rewritten = "video/avc".equals(s.mime) || "video/hevc".equals(s.mime);
            boolean same = rewritten ? sh.size() == oh.size() : sh.equals(oh);
            String why = "";
            if (!same && !rewritten) {
                int i = 0;
                while (i < sh.size() && i < oh.size() && sh.get(i).equals(oh.get(i))) {
                    i++;
                }
                int j = 0;
                while (j < sh.size() && j < oh.size()
                        && sh.get(sh.size() - 1 - j).equals(oh.get(oh.size() - 1 - j))) {
                    j++;
                }
                why = " (first " + i + " and last " + j + " match)";
            }
            HlsHarness.check(label + ": " + kind + " samples " + o.samples.size() + " = source " + s.samples.size()
                    + (rewritten ? "" : same ? ", byte for byte" : ", bytes differ" + why), same);
            long worst = 0;
            if (same && !s.samples.isEmpty()) {
                long s0 = s.samples.get(0).timeUs;
                long o0 = o.samples.get(0).timeUs;
                for (int i = 0; i < s.samples.size(); i++) {
                    long ds = s.samples.get(i).timeUs - s0;
                    long dout = o.samples.get(i).timeUs - o0;
                    worst = Math.max(worst, Math.abs(ds - dout));
                }
                HlsHarness.check(label + ": " + kind + " times as the source (worst " + worst + " us)", worst <= 1000);
            }
        }
    }

    /** Every sample the extractor emits, by track type (the first track of a type). */
    static Map<Integer, Track> read(Extractor e, byte[] data) throws IOException {
        Map<Integer, Track> tracks = new LinkedHashMap<>();
        e.init(new ExtractorOutput() {
            @Override
            public TrackOutput track(int id, int type) {
                Track t = tracks.containsKey(type) ? null : new Track();
                if (t != null) {
                    tracks.put(type, t);
                }
                return new Collect(t);
            }

            @Override
            public void endTracks() {
            }

            @Override
            public void seekMap(SeekMap seekMap) {
            }
        });
        ExtractorInput input = new DefaultExtractorInput(new Bytes(data, 0), 0, data.length);
        PositionHolder seek = new PositionHolder();
        try {
            while (true) {
                int r = e.read(input, seek);
                if (r == Extractor.RESULT_END_OF_INPUT) {
                    break;
                }
                if (r == Extractor.RESULT_SEEK) {
                    input = new DefaultExtractorInput(new Bytes(data, (int) seek.position), seek.position, data.length);
                }
            }
        } catch (EOFException ignored) {
            // The end.
        }
        return tracks;
    }

    static final class Collect implements TrackOutput {
        final Track track;
        byte[] buf = new byte[1 << 16];
        int length;

        Collect(Track track) {
            this.track = track;
        }

        @Override
        public void format(Format format) {
            if (track != null && track.mime == null) {
                track.mime = format.sampleMimeType;
            }
        }

        @Override
        public int sampleData(DataReader input, int len, boolean allowEndOfInput, int part) throws IOException {
            ensure(len);
            int n = input.read(buf, length, len);
            if (n == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) {
                    return C.RESULT_END_OF_INPUT;
                }
                throw new EOFException();
            }
            length += n;
            return n;
        }

        @Override
        public void sampleData(ParsableByteArray data, int len, int part) {
            ensure(len);
            data.readBytes(buf, length, len);
            length += len;
        }

        @Override
        public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData cryptoData) {
            int start = length - offset - size;
            if (track != null) {
                track.samples.add(new Sample(timeUs, hash(buf, start, size)));
            }
            System.arraycopy(buf, start + size, buf, 0, offset);
            length = offset;
        }

        private void ensure(int more) {
            if (length + more > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, length + more));
            }
        }
    }

    static final class Bytes implements DataReader {
        final byte[] d;
        int at;

        Bytes(byte[] d, int at) {
            this.d = d;
            this.at = at;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (at >= d.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int n = Math.min(length, d.length - at);
            System.arraycopy(d, at, buffer, offset, n);
            at += n;
            return n;
        }
    }

    // ---- bytes ------------------------------------------------------------------

    static String hash(byte[] b, int off, int len) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(b, off, len);
            return HexFormat.of().formatHex(md.digest()).substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static int topLevel(byte[] d, String type) {
        for (int p = 0; p + 8 <= d.length; ) {
            long s = ((long) (d[p] & 0xFF) << 24) | ((d[p + 1] & 0xFF) << 16) | ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
            String t = new String(d, p + 4, 4, StandardCharsets.ISO_8859_1);
            if (t.equals(type)) {
                return p;
            }
            if (s == 1) {
                s = ((long) (d[p + 8] & 0xFF) << 56) | ((long) (d[p + 9] & 0xFF) << 48) | ((long) (d[p + 10] & 0xFF) << 40)
                        | ((long) (d[p + 11] & 0xFF) << 32) | ((long) (d[p + 12] & 0xFF) << 24) | ((d[p + 13] & 0xFF) << 16)
                        | ((d[p + 14] & 0xFF) << 8) | (d[p + 15] & 0xFF);
            }
            if (s < 8) {
                return -1;
            }
            p += (int) s;
        }
        return -1;
    }

    static String fourcc(byte[] entry) {
        return new String(entry, 4, 4, StandardCharsets.ISO_8859_1);
    }

    /** A box's hex (header included), the first of its type anywhere in the file. */
    static String box(byte[] d, String type) {
        byte[] t = type.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 4; i + 4 <= d.length; i++) {
            if (d[i] == t[0] && d[i + 1] == t[1] && d[i + 2] == t[2] && d[i + 3] == t[3]) {
                int s = ((d[i - 4] & 0xFF) << 24) | ((d[i - 3] & 0xFF) << 16) | ((d[i - 2] & 0xFF) << 8) | (d[i - 1] & 0xFF);
                if (s >= 8 && i - 4 + s <= d.length) {
                    return HexFormat.of().formatHex(d, i - 4, i - 4 + s);
                }
            }
        }
        return "none";
    }
}
