import androidx.annotation.Nullable;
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

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Codecs no writer here built before: AC-4, DTS (core, HD, Express), MPEG-H,
 * IAMF and Opus in fMP4 (the source's own sample entry), DTS, MPEG-H and AC-4
 * in TS (entries built from the stream), Opus in TS (our reader), LATM and
 * MPEG-4 part 2 in TS. Fixtures are Media3's own test streams (its test_data), and
 * the reference is Media3's extractor reading the source: our output, read
 * back by Media3's MP4 extractor, must hold the same samples, byte for byte,
 * at the same times, under the same MIME type.
 */
final class ExoticCodecs {

    private ExoticCodecs() {
    }

    static Path media;

    static void run() throws Exception {
        hdr10("ts");
        hdr10("fmp4");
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
        // Fragmented by FFmpeg (-c copy; "unofficial" keeps dvvC) from Media3's plain MP4s.
        fragmented("Dolby Vision 9 (avc1 + dvvC) in fMP4", "mp4/video_dovi_1920x1080_60fps_dvav_09.mp4");
        fragmented("Dolby Vision 8 (hvc1 + dvvC) in fMP4", "mp4/dolbyVision-hdr.MOV");
        fragmented("AV1 HDR10 in fMP4", "mp4/hdr10-av1.mp4");
        fragmented("PCM ipcm 16-bit in fMP4", "mp4/sample_ipcm_16be.mp4");
        fragmented("PCM ipcm 24-bit in fMP4", "mp4/sample_ipcm_24le.mp4");
        fragmented("PCM fpcm 32-bit float in fMP4", "mp4/sample_fpcm_32le.mp4");
        fragmented("PCM twos in fMP4", "mp4/sample_twos_pcm.mp4");
        // Fragmented here: FFmpeg 6.1 has no tag for these.
        ownFragmented("VVC in fMP4", "mp4/sample_vvc.mp4");
        ownFragmented("APV in fMP4", "mp4/sample_with_apvc.mp4");
        ownFragmented("Dolby Vision 10 (av01 + dvvC) in fMP4", "mp4/video_dovi_3840x2160_30fps_dav1_10.mp4");
        ownFragmented("Dolby Vision 9, fragmented here", "mp4/video_dovi_1920x1080_60fps_dvav_09.mp4");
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
        ac4Ts();
        refused("AC-4 Immersive Stereo (presentation version 2) in TS", "ts/sample_ac4.ts");
        refused("DTS:X (UHD profile 2) in TS", "ts/sample_dts_uhd.ts");
        opusTs();
        ambiguousStreamType();
        merged();
    }

    /**
     * HDR10 HEVC from x265 (mastering display and content light level in SEI),
     * as TS or fMP4 HLS: the output's hvc1 entry carries both as mdcv and clli
     * with the encoder's values, and colr says BT.2020 / PQ.
     */
    static void hdr10(String kind) throws Exception {
        String name = "exotic_hdr10_" + kind;
        Path d = HlsHarness.work.resolve(name);
        if (!Files.exists(d.resolve("index.m3u8"))) {
            HlsHarness.ff(name, "-f lavfi -i testsrc2=s=640x360:d=4:r=25 -pix_fmt yuv420p10le -c:v libx265"
                    + " -tag:v hvc1 -x265-params log-level=error:keyint=25:hdr10=1:repeat-headers=1:colorprim=bt2020"
                    + ":transfer=smpte2084:colormatrix=bt2020nc"
                    + ":master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1)"
                    + ":max-cll=1000,400 -f hls -hls_time 2 -hls_playlist_type vod"
                    + (kind.equals("fmp4") ? " -hls_segment_type fmp4" : "")
                    + " " + d.resolve("index.m3u8"));
        }
        String label = "HDR10 HEVC in " + (kind.equals("fmp4") ? "fMP4" : "TS");
        Path out;
        try {
            out = HlsHarness.download(name + "/index.m3u8", name + ".mp4");
        } catch (Exception e) {
            HlsHarness.check(label + ": downloads (" + e + ")", false);
            return;
        }
        byte[] entry = null;
        for (SourceSampleEntry.Track t : SourceSampleEntry.tracks(Files.readAllBytes(out))) {
            if (t.type == C.TRACK_TYPE_VIDEO) {
                entry = t.entry;
            }
        }
        byte[] hdr = entry == null ? new byte[0] : SourceSampleEntry.hdrBoxes(entry);
        String want = "000000206d646376" // mdcv
                // G, B, R primaries, white point, max and min luminance (0.0001 cd/m2).
                + "33c286c41d4c0bb884d03e803d134042" + "0098968000000001"
                + "0000000c636c6c69" + "03e80190";
        HlsHarness.check(label + ": mdcv and clli carry the encoder's values ("
                + HexFormat.of().formatHex(hdr) + ")", HexFormat.of().formatHex(hdr).equals(want));
        String colr = HlsHarness.probe(out, "v", "stream=color_primaries,color_transfer").trim();
        HlsHarness.check(label + ": colour is BT.2020 / PQ (" + colr + ")",
                colr.contains("bt2020") && colr.contains("smpte2084"));
    }

    /**
     * Two track files merged (TrackMerger): a codec no writer here builds is
     * written with the source's own entry, and HDR static metadata survives,
     * from an MP4 entry (moov at the start or at the end) or from Matroska's
     * MasteringMetadata.
     */
    static void merged() throws Exception {
        String name = "exotic_merge";
        Path d = HlsHarness.work.resolve(name);
        Files.createDirectories(d);
        HlsHarness.ff(name, "-f lavfi -i sine=f=440:d=4:sample_rate=48000 -c:a aac -movflags +faststart " + d.resolve("aac.m4a"));
        HlsHarness.ff(name, "-f lavfi -i testsrc2=s=320x240:d=4:r=25 -c:v libx264 -pix_fmt yuv420p -g 25 "
                + "-movflags +faststart " + d.resolve("h264.mp4"));
        for (String f : new String[]{"video_dovi_3840x2160_30fps_dav1_10.mp4", "dolbyVision-hdr.MOV",
                "video_dovi_1920x1080_60fps_dvav_09.mp4", "sample_ipcm_24le.mp4", "sample_dts_hd_ma.mp4"}) {
            Files.copy(media.resolve("mp4/" + f), d.resolve(f), StandardCopyOption.REPLACE_EXISTING);
        }
        mergedEntry("merge: Dolby Vision 10 (dav1, moov at the end)", "video_dovi_3840x2160_30fps_dav1_10.mp4", "aac.m4a", C.TRACK_TYPE_VIDEO);
        mergedEntry("merge: Dolby Vision 8 (hvc1 + dvcC)", "dolbyVision-hdr.MOV", "aac.m4a", C.TRACK_TYPE_VIDEO);
        mergedEntry("merge: Dolby Vision 9 (moov at the start)", "video_dovi_1920x1080_60fps_dvav_09.mp4", "aac.m4a", C.TRACK_TYPE_VIDEO);
        mergedEntry("merge: PCM 24-bit audio", "h264.mp4", "sample_ipcm_24le.mp4", C.TRACK_TYPE_AUDIO);
        mergedEntry("merge: DTS-HD MA audio", "h264.mp4", "sample_dts_hd_ma.mp4", C.TRACK_TYPE_AUDIO);

        // HDR10 HEVC with no SEI: only the container says what the mastering display was.
        Path hdr = HlsHarness.work.resolve("exotic_hdr10_fmp4.mp4");
        if (!Files.exists(hdr)) {
            HlsHarness.check("merge HDR: the HDR10 download exists", false);
            return;
        }
        HlsHarness.exec("ffmpeg", "-v", "error", "-y", "-i", hdr.toString(), "-c", "copy", "-bsf:v", "filter_units=remove_types=39",
                "-movflags", "+faststart", d.resolve("nosei_start.mp4").toString());
        HlsHarness.exec("ffmpeg", "-v", "error", "-y", "-i", d.resolve("nosei_start.mp4").toString(), "-c", "copy", d.resolve("nosei_end.mp4").toString());
        HlsHarness.exec("ffmpeg", "-v", "error", "-y", "-i", d.resolve("nosei_start.mp4").toString(), "-c", "copy", d.resolve("nosei.mkv").toString());
        String mdcv = "000000206d646376" + "33c286c41d4c0bb884d03e803d134042";
        String clli = "0000000c636c6c69" + "03e80190";
        String fixture = HexFormat.of().formatHex(SourceSampleEntry.hdrBoxes(videoEntry(d.resolve("nosei_end.mp4"))));
        // The SEI left is x265's copy in hvcC, which the writer does not scan:
        // the Matroska case (minimum 0, not the SEI's 1) shows nothing in-band remains.
        HlsHarness.check("merge HDR: the fixture's mdcv and clli (" + fixture + ")",
                fixture.equals(mdcv + "0098968000000001" + clli));
        mergedHdr("merge HDR: HEVC from an MP4 (moov at the start)", "nosei_start.mp4", mdcv + "0098968000000001" + clli);
        mergedHdr("merge HDR: HEVC from an MP4 (moov at the end)", "nosei_end.mp4", mdcv + "0098968000000001" + clli);
        // Media3 keeps Matroska's luminance in whole cd/m2: the minimum is 0.
        mergedHdr("merge HDR: HEVC from Matroska (MasteringMetadata)", "nosei.mkv", mdcv + "0098968000000000" + clli);
    }

    static void mergedEntry(String label, String video, String audio, int copiedType) throws Exception {
        String base = "exotic_merge/";
        Path out = HlsHarness.work.resolve("exotic_merge_" + video.replace('.', '_') + "_" + audio.replace('.', '_') + ".mp4");
        try {
            HlsHarness.merger().merge(HlsHarness.base + base + video, HlsHarness.base + base + audio, out.toFile(), null);
        } catch (Exception e) {
            HlsHarness.check(label + ": merges (" + e + ")", false);
            return;
        }
        Path src = HlsHarness.work.resolve(base + (copiedType == C.TRACK_TYPE_VIDEO ? video : audio));
        byte[] want = entryOfType(Files.readAllBytes(src), copiedType);
        byte[] got = entryOfType(Files.readAllBytes(out), copiedType);
        HlsHarness.check(label + ": the source's own sample entry (" + fourccOrNone(got) + ")",
                want != null && got != null && Arrays.equals(want, got));
        Map<Integer, Track> s = new LinkedHashMap<>();
        s.put(C.TRACK_TYPE_VIDEO, read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
                Files.readAllBytes(HlsHarness.work.resolve(base + video))).get(C.TRACK_TYPE_VIDEO));
        s.put(C.TRACK_TYPE_AUDIO, read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
                Files.readAllBytes(HlsHarness.work.resolve(base + audio))).get(C.TRACK_TYPE_AUDIO));
        compare(label, s, read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), Files.readAllBytes(out)));
    }

    static void mergedHdr(String label, String video, String want) throws Exception {
        Path out = HlsHarness.work.resolve("exotic_merge_hdr_" + video.replace('.', '_') + ".mp4");
        try {
            HlsHarness.merger().merge(HlsHarness.base + "exotic_merge/" + video, HlsHarness.base + "exotic_merge/aac.m4a",
                    out.toFile(), null);
        } catch (Exception e) {
            HlsHarness.check(label + ": merges (" + e + ")", false);
            return;
        }
        String got = HexFormat.of().formatHex(SourceSampleEntry.hdrBoxes(videoEntry(out)));
        HlsHarness.check(label + ": mdcv and clli (" + got + ")", got.equals(want));
    }

    @Nullable
    static byte[] videoEntry(Path f) throws IOException {
        return entryOfType(Files.readAllBytes(f), C.TRACK_TYPE_VIDEO);
    }

    @Nullable
    static byte[] entryOfType(byte[] file, int type) {
        for (SourceSampleEntry.Track t : SourceSampleEntry.tracks(file)) {
            if (t.type == type) {
                return t.entry;
            }
        }
        return null;
    }

    static String fourccOrNone(@Nullable byte[] entry) {
        return entry == null || entry.length < 8 ? "none" : fourcc(entry);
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

    /** A plain MP4 fragmented by FFmpeg, then downloaded as {@link #fmp4} does. */
    static void fragmented(String label, String fixture) throws Exception {
        Path f = HlsHarness.work.resolve("frag_" + Path.of(fixture).getFileName() + ".mp4");
        try {
            HlsHarness.exec("ffmpeg", "-v", "error", "-y", "-i", media.resolve(fixture).toString(), "-c", "copy",
                    "-map", "0:v?", "-map", "0:a?", "-strict", "unofficial", "-movflags", "+frag_keyframe+empty_moov+default_base_moof", f.toString());
        } catch (IOException e) {
            HlsHarness.check(label + ": FFmpeg fragments the fixture (" + e.getMessage().split("\n")[0] + ")", false);
            return;
        }
        fmp4(label, f.toString());
    }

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
            byte[] hdr = SourceSampleEntry.hdrBoxes(t.entry);
            if (t.type == C.TRACK_TYPE_VIDEO && hdr.length > 0) {
                byte[] got = null;
                for (SourceSampleEntry.Track u : o) {
                    if (u.type == t.type) {
                        got = u.entry;
                    }
                }
                HlsHarness.check(label + ": HDR static metadata (mdcv/clli) as in the source",
                        got != null && Arrays.equals(SourceSampleEntry.hdrBoxes(got), hdr));
            }
            Track st = srcTracks.get(t.type);
            if (st == null || !SourceSampleEntry.handles(st.mime)) {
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

    // ---- AC-4 in TS --------------------------------------------------------------

    /**
     * AC-4 in TS gets its dac4 built from the frame's TOC (Ac4Dsi). No TS of a
     * version-1 presentation is in Media3's test data, so one is muxed here
     * from sample_ac4_level4.mp4's frames (as Media3's MP4 extractor hands
     * them, sync header included), registration descriptor "AC-4". The box
     * must equal that MP4's own dac4 except the two fields no TOC holds: the
     * bit rate mode (written "not specified") and the trailing byte with
     * de_indicator (left out, which reads as not stated).
     */
    static void ac4Ts() throws Exception {
        String fixture = "mp4/sample_ac4_level4.mp4";
        byte[] mp4 = Files.readAllBytes(media.resolve(fixture));
        Track src = read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), mp4).get(C.TRACK_TYPE_AUDIO);
        if (src == null || src.samples.isEmpty()) {
            HlsHarness.check("AC-4 v1 in TS: fixture frames", false);
            return;
        }
        ByteArrayOutputStream ts = new ByteArrayOutputStream();
        int pmtPid = 0x1000;
        int pid = 0x101;
        ts.write(psiPacket(0, section(0x00, 1, new byte[]{0, 1, (byte) (0xE0 | (pmtPid >> 8)), (byte) pmtPid})));
        byte[] es = {0x06, (byte) (0xE0 | (pid >> 8)), (byte) pid, (byte) 0xF0, 6, 0x05, 4, 'A', 'C', '-', '4'};
        byte[] pmt = new byte[4 + es.length];
        pmt[0] = (byte) (0xE0 | (pid >> 8));
        pmt[1] = (byte) pid;
        pmt[2] = (byte) 0xF0;
        pmt[3] = 0;
        System.arraycopy(es, 0, pmt, 4, es.length);
        ts.write(psiPacket(pmtPid, section(0x02, 1, pmt)));
        Map<Integer, Integer> cc = new LinkedHashMap<>();
        for (int i = 0; i < src.samples.size(); i++) {
            byte[] frame = src.data.get(i);
            long pts = 10 * 90_000L + src.samples.get(i).timeUs * 9 / 100;
            byte[] pes = new byte[14 + frame.length];
            pes[2] = 1;
            pes[3] = (byte) 0xBD; // private_stream_1
            int len = 8 + frame.length;
            pes[4] = (byte) (len >> 8);
            pes[5] = (byte) len;
            pes[6] = (byte) 0x80;
            pes[7] = (byte) 0x80; // PTS only
            pes[8] = 5;
            pes[9] = (byte) (0x21 | ((pts >> 29) & 0x0E));
            pes[10] = (byte) (pts >> 22);
            pes[11] = (byte) (((pts >> 14) & 0xFE) | 1);
            pes[12] = (byte) (pts >> 7);
            pes[13] = (byte) (((pts << 1) & 0xFE) | 1);
            System.arraycopy(frame, 0, pes, 14, frame.length);
            HlsHarness.packetize(ts, pid, pes, cc);
        }
        String name = serveTs("ac4_v1.ts", ts.toByteArray());
        Path out;
        try {
            out = HlsHarness.download(name + "/index.m3u8", name + ".mp4");
        } catch (Exception e) {
            HlsHarness.check("AC-4 v1 in TS: downloads (" + e + ")", false);
            return;
        }
        compare("AC-4 v1 in TS", read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), mp4),
                read(new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED), Files.readAllBytes(out)));
        byte[] ref = HexFormat.of().parseHex(box(mp4, "dac4").substring(16));
        byte[] expected = Arrays.copyOf(ref, ref.length - 1);
        expected[3] &= (byte) ~0x60; // bit_rate_mode
        expected[13] -= 1; // pres_bytes, without the de_indicator byte
        String ours = box(Files.readAllBytes(out), "dac4");
        ours = ours.equals("none") ? ours : ours.substring(16);
        HlsHarness.check("AC-4 v1 in TS: dac4 " + ours + " = the MP4's " + HexFormat.of().formatHex(ref)
                + " but bit rate mode and de_indicator", ours.equals(HexFormat.of().formatHex(expected)));
    }

    static byte[] psiPacket(int pid, byte[] section) {
        byte[] p = new byte[188];
        Arrays.fill(p, (byte) 0xFF);
        p[0] = 0x47;
        p[1] = (byte) (0x40 | (pid >> 8));
        p[2] = (byte) pid;
        p[3] = 0x10;
        p[4] = 0; // pointer field
        System.arraycopy(section, 0, p, 5, section.length);
        return p;
    }

    static byte[] section(int tableId, int id, byte[] body) {
        int len = 5 + body.length + 4;
        byte[] s = new byte[3 + len];
        s[0] = (byte) tableId;
        s[1] = (byte) (0xB0 | (len >> 8));
        s[2] = (byte) len;
        s[3] = (byte) (id >> 8);
        s[4] = (byte) id;
        s[5] = (byte) 0xC1;
        System.arraycopy(body, 0, s, 8, body.length);
        int crc = HlsHarness.crc32Mpeg(s, 0, s.length - 4);
        s[s.length - 4] = (byte) (crc >>> 24);
        s[s.length - 3] = (byte) (crc >>> 16);
        s[s.length - 2] = (byte) (crc >>> 8);
        s[s.length - 1] = (byte) crc;
        return s;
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
        final List<byte[]> data = new ArrayList<>();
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
                track.data.add(Arrays.copyOfRange(buf, start, start + size));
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

    // ---- a plain MP4 made fragmented (for codecs FFmpeg 6.1 cannot copy) ----

    /** A plain MP4 rewritten as one moov (empty tables + mvex) and one moof per track. */
    static void ownFragmented(String label, String fixture) throws Exception {
        byte[] plain = Files.readAllBytes(media.resolve(fixture));
        byte[] frag;
        try {
            frag = Fragmenter.fragment(plain);
        } catch (RuntimeException e) {
            HlsHarness.check(label + ": the fixture fragments (" + e + ")", false);
            return;
        }
        Path f = HlsHarness.work.resolve("own_" + Path.of(fixture).getFileName() + ".mp4");
        Files.write(f, frag);
        fmp4(label, f.toString());
    }

    /** ISO/IEC 14496-12: the sample tables of each trak turned into a trun. */
    static final class Fragmenter {
        static final class Box {
            final String type;
            final int start;
            final int end;

            Box(String type, int start, int end) {
                this.type = type;
                this.start = start;
                this.end = end;
            }
        }

        static final class Sample {
            long offset;
            int size;
            int duration;
            int cto;
            boolean sync = true;
        }

        static List<Box> children(byte[] d, int from, int to) {
            List<Box> out = new ArrayList<>();
            for (int p = from; p + 8 <= to; ) {
                long big = u32(d, p) & 0xFFFFFFFFL;
                if (big == 1) {
                    big = u64(d, p + 8);
                }
                if (big < 8 || p + big > to) {
                    throw new IllegalArgumentException("bad box at " + p);
                }
                int s = (int) big;
                out.add(new Box(new String(d, p + 4, 4, StandardCharsets.ISO_8859_1), p, p + s));
                p += s;
            }
            return out;
        }

        static Box child(byte[] d, Box parent, String type, int skip) {
            for (Box b : children(d, parent.start + 8 + skip, parent.end)) {
                if (b.type.equals(type)) {
                    return b;
                }
            }
            return null;
        }

        static int u32(byte[] d, int p) {
            return ((d[p] & 0xFF) << 24) | ((d[p + 1] & 0xFF) << 16) | ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
        }

        static long u64(byte[] d, int p) {
            return ((long) u32(d, p) << 32) | (u32(d, p + 4) & 0xFFFFFFFFL);
        }

        static byte[] fragment(byte[] d) throws IOException {
            List<Box> top = children(d, 0, d.length);
            Box ftyp = null;
            Box moov = null;
            for (Box b : top) {
                if (b.type.equals("ftyp")) {
                    ftyp = b;
                } else if (b.type.equals("moov")) {
                    moov = b;
                }
            }
            if (moov == null) {
                throw new IllegalArgumentException("no moov");
            }
            ByteArrayOutputStream moovKids = new ByteArrayOutputStream();
            ByteArrayOutputStream trex = new ByteArrayOutputStream();
            List<Integer> ids = new ArrayList<>();
            List<List<Sample>> samples = new ArrayList<>();
            for (Box b : children(d, moov.start + 8, moov.end)) {
                if (b.type.equals("mvex") || b.type.equals("udta") || b.type.equals("meta")) {
                    continue;
                }
                if (!b.type.equals("trak")) {
                    moovKids.write(d, b.start, b.end - b.start);
                    continue;
                }
                Box tkhd = child(d, b, "tkhd", 0);
                int id = u32(d, tkhd.start + (d[tkhd.start + 8] == 1 ? 28 : 20));
                Box mdia = child(d, b, "mdia", 0);
                Box minf = child(d, mdia, "minf", 0);
                Box stbl = child(d, minf, "stbl", 0);
                ids.add(id);
                samples.add(samples(d, stbl));
                trex.write(box("trex", cat(new byte[4], int32(id), int32(1), int32(0), int32(0), int32(0))));
                moovKids.write(rebuild(d, b, new String[]{"mdia", "minf", "stbl"}, 0, stbl));
            }
            moovKids.write(box("mvex", trex.toByteArray()));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (ftyp != null) {
                out.write(d, ftyp.start, ftyp.end - ftyp.start);
            }
            out.write(box("moov", moovKids.toByteArray()));
            int seq = 1;
            for (int t = 0; t < ids.size(); t++) {
                List<Sample> ss = samples.get(t);
                if (ss.isEmpty()) {
                    continue;
                }
                byte[] moof = moof(seq++, ids.get(t), ss, 0);
                moof = moof(seq - 1, ids.get(t), ss, moof.length + 8);
                ByteArrayOutputStream mdat = new ByteArrayOutputStream();
                for (Sample s : ss) {
                    mdat.write(d, (int) s.offset, s.size);
                }
                out.write(moof);
                out.write(box("mdat", mdat.toByteArray()));
            }
            return out.toByteArray();
        }

        /** The trak with stbl replaced by stsd + empty stts/stsc/stsz/stco. */
        static byte[] rebuild(byte[] d, Box b, String[] path, int depth, Box stbl) throws IOException {
            if (b == stbl) {
                Box stsd = child(d, stbl, "stsd", 0);
                return box("stbl", cat(Arrays.copyOfRange(d, stsd.start, stsd.end),
                        box("stts", new byte[8]), box("stsc", new byte[8]),
                        box("stsz", new byte[12]), box("stco", new byte[8])));
            }
            ByteArrayOutputStream kids = new ByteArrayOutputStream();
            for (Box c : children(d, b.start + 8, b.end)) {
                if (c.type.equals("edts") && depth == 0) {
                    kids.write(d, c.start, c.end - c.start);
                } else if (depth < path.length && c.type.equals(path[depth])) {
                    kids.write(rebuild(d, c, path, depth + 1, stbl));
                } else {
                    kids.write(d, c.start, c.end - c.start);
                }
            }
            return box(b.type, kids.toByteArray());
        }

        static List<Sample> samples(byte[] d, Box stbl) {
            Box stsz = child(d, stbl, "stsz", 0);
            int fixed = u32(d, stsz.start + 12);
            int count = u32(d, stsz.start + 16);
            List<Sample> out = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Sample s = new Sample();
                s.size = fixed != 0 ? fixed : u32(d, stsz.start + 20 + 4 * i);
                out.add(s);
            }
            List<Long> chunks = new ArrayList<>();
            Box stco = child(d, stbl, "stco", 0);
            Box co64 = child(d, stbl, "co64", 0);
            if (stco != null) {
                for (int i = 0, n = u32(d, stco.start + 12); i < n; i++) {
                    chunks.add(u32(d, stco.start + 16 + 4 * i) & 0xFFFFFFFFL);
                }
            } else {
                for (int i = 0, n = u32(d, co64.start + 12); i < n; i++) {
                    chunks.add(u64(d, co64.start + 16 + 8 * i));
                }
            }
            Box stsc = child(d, stbl, "stsc", 0);
            int entries = u32(d, stsc.start + 12);
            int sample = 0;
            for (int e = 0; e < entries; e++) {
                int first = u32(d, stsc.start + 16 + 12 * e) - 1;
                int per = u32(d, stsc.start + 20 + 12 * e);
                int last = e + 1 < entries ? u32(d, stsc.start + 16 + 12 * (e + 1)) - 1 : chunks.size();
                for (int c = first; c < last && sample < count; c++) {
                    long off = chunks.get(c);
                    for (int k = 0; k < per && sample < count; k++) {
                        out.get(sample).offset = off;
                        off += out.get(sample).size;
                        sample++;
                    }
                }
            }
            Box stts = child(d, stbl, "stts", 0);
            int i = 0;
            for (int e = 0, n = u32(d, stts.start + 12); e < n; e++) {
                int c = u32(d, stts.start + 16 + 8 * e);
                int delta = u32(d, stts.start + 20 + 8 * e);
                for (int k = 0; k < c && i < count; k++) {
                    out.get(i++).duration = delta;
                }
            }
            Box ctts = child(d, stbl, "ctts", 0);
            if (ctts != null) {
                i = 0;
                for (int e = 0, n = u32(d, ctts.start + 12); e < n; e++) {
                    int c = u32(d, ctts.start + 16 + 8 * e);
                    int off = u32(d, ctts.start + 20 + 8 * e);
                    for (int k = 0; k < c && i < count; k++) {
                        out.get(i++).cto = off;
                    }
                }
            }
            Box stss = child(d, stbl, "stss", 0);
            if (stss != null) {
                for (Sample s : out) {
                    s.sync = false;
                }
                for (int e = 0, n = u32(d, stss.start + 12); e < n; e++) {
                    out.get(u32(d, stss.start + 16 + 4 * e) - 1).sync = true;
                }
            }
            return out;
        }

        static byte[] moof(int seq, int trackId, List<Sample> ss, int dataOffset) throws IOException {
            byte[] mfhd = box("mfhd", cat(new byte[4], int32(seq)));
            byte[] tfhd = box("tfhd", cat(int32(0x020000), int32(trackId)));
            byte[] tfdt = box("tfdt", cat(int32(0x01000000), int32(0), int32(0)));
            ByteArrayOutputStream rows = new ByteArrayOutputStream();
            for (Sample s : ss) {
                rows.write(int32(s.duration));
                rows.write(int32(s.size));
                rows.write(int32(s.sync ? 0x02000000 : 0x01010000));
                rows.write(int32(s.cto));
            }
            byte[] trun = box("trun", cat(int32(0x01000F01), int32(ss.size()), int32(dataOffset), rows.toByteArray()));
            return box("moof", cat(mfhd, box("traf", cat(tfhd, tfdt, trun))));
        }

        static byte[] box(String type, byte[] body) {
            byte[] out = new byte[8 + body.length];
            System.arraycopy(int32(out.length), 0, out, 0, 4);
            System.arraycopy(type.getBytes(StandardCharsets.ISO_8859_1), 0, out, 4, 4);
            System.arraycopy(body, 0, out, 8, body.length);
            return out;
        }

        static byte[] int32(int v) {
            return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
        }

        static byte[] cat(byte[]... parts) throws IOException {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (byte[] p : parts) {
                o.write(p);
            }
            return o.toByteArray();
        }
    }
}
