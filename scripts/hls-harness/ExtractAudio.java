import androidx.media3.common.C;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.flac.FlacExtractor;
import androidx.media3.extractor.mp3.Mp3Extractor;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.ogg.OggExtractor;
import androidx.media3.extractor.text.SubtitleParser;

import com.solarized.firedown.hls.AudioExtractor;
import com.solarized.firedown.hls.MatroskaDelays;
import com.solarized.firedown.hls.OggWriterCheck;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The audio extraction (AudioExtractor): a download's audio copied out with
 * no FFmpeg. Each fixture is extracted, and the output compared with FFmpeg's
 * own {@code -vn -c:a copy} of the same file: the same packets (size and
 * MD5, by ffprobe, so the Ogg page layout may differ), the same duration,
 * the tags, and Media3 reading every output back.
 */
final class ExtractAudio {

    private ExtractAudio() {
    }

    static final String AAC = "-c:a aac -b:a 96k";
    static final String VIDEO = "-f lavfi -i testsrc2=size=160x120:rate=25";
    static final String TONE = "-f lavfi -i sine=frequency=440:sample_rate=44100";
    static final String TONE48 = "-f lavfi -i sine=frequency=440:sample_rate=48000";
    static final Map<String, String> TAGS = new LinkedHashMap<>();

    static {
        TAGS.put("title", "Ünïcode title — ✓ 🎵");
        TAGS.put("artist", "@someone");
    }

    /** Matroska CodecDelay, Cues and DiscardPadding read from crafted bytes. */
    static void matroskaUnits() {
        byte[] ebml = hex("1A45DFA3 84 4286 8101");
        // Segment of unknown size: SeekHead (Cues at segment data + 0x1234), Tracks (track 2, delay 0x0457D2).
        byte[] seek = cat(hex("53AB 84 1C53BB6B"), hex("53AC 82 1234"));
        byte[] seekHead = cat(hex("114D9B74"), size(2 + 1 + seek.length), hex("4DBB"), size(seek.length), seek);
        byte[] entry = cat(hex("D7 81 02"), hex("56AA 83 0457D2"));
        byte[] tracks = cat(hex("1654AE6B"), size(2 + entry.length), hex("AE"), size(entry.length), entry);
        byte[] segHead = cat(hex("18538067 01FFFFFFFFFFFFFF"));
        byte[] file = cat(ebml, segHead, seekHead, tracks);
        Map<Long, Long> d = MatroskaDelays.parse(file, file.length);
        HlsHarness.check("extract: Matroska CodecDelay read by track (" + d + ")",
                d.size() == 1 && d.get(2L) == 0x0457D2L);
        long cues = MatroskaDelays.cuesOffset(file, file.length);
        long segmentData = ebml.length + segHead.length;
        HlsHarness.check("extract: Matroska Cues found through the SeekHead (" + cues + ")",
                cues == segmentData + 0x1234);
        // An element of unknown size before the Tracks: no delay, no crash.
        byte[] odd = cat(ebml, segHead, hex("EC 01FFFFFFFFFFFFFF"), tracks);
        boolean threw = false;
        try {
            Map<Long, Long> o = MatroskaDelays.parse(odd, odd.length);
            threw = !o.isEmpty();
        } catch (RuntimeException e) {
            threw = true;
        }
        HlsHarness.check("extract: an unknown-size element before Tracks reads nothing, no crash", !threw);
        byte[] unknownEntry = cat(ebml, segHead, hex("1654AE6B 01FFFFFFFFFFFFFF AE 01FFFFFFFFFFFFFF D7 81 02"));
        threw = false;
        try {
            MatroskaDelays.parse(unknownEntry, unknownEntry.length);
        } catch (RuntimeException e) {
            threw = true;
        }
        HlsHarness.check("extract: an unknown-size TrackEntry, no crash", !threw);
        // The track's last BlockGroup and its DiscardPadding; a stray 0xA0 after it is not a group.
        byte[] block = hex("81 0000 80 A0A0A0");
        byte[] group = cat(hex("A1"), size(block.length), block, hex("75A2 83 05F5E1"));
        byte[] tail = cat(hex("A3 85 82 0000 80 FF"), hex("A0"), size(group.length), group, hex("A0 FF 00"));
        HlsHarness.check("extract: the last block's DiscardPadding, of the track named",
                MatroskaDelays.lastDiscardPaddingNs(tail, tail.length, 1) == 0x05F5E1
                        && MatroskaDelays.lastDiscardPaddingNs(tail, tail.length, 2) == -1);
    }

    static byte[] hex(String s) {
        String t = s.replace(" ", "");
        byte[] b = new byte[t.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(t.substring(2 * i, 2 * i + 2), 16);
        }
        return b;
    }

    static byte[] size(int n) {
        return n < 0x7F ? new byte[] {(byte) (0x80 | n)} : new byte[] {(byte) (0x40 | (n >> 8)), (byte) n};
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.write(p, 0, p.length);
        }
        return o.toByteArray();
    }

    static void run() throws Exception {
        matroskaUnits();
        List<String> ogg = OggWriterCheck.run();
        HlsHarness.check("extract: Ogg pages hold empty, 255-multiple and multi-page packets "
                + (ogg.isEmpty() ? "" : ogg.toString()), ogg.isEmpty());
        String d = "ex";
        String h264 = "-c:v libx264 -preset ultrafast -g 25";
        // MP4, moov at the start; and moov at the end.
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " " + AAC + " -movflags +faststart ex/aac.mp4");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " " + AAC + " ex/aac_end.mp4");
        // Fragmented, the SABR / DASH shape: the AAC priming is an edit list.
        // delay_moov: the moov written once the first fragment is known, so it
        // carries the edit list (media_time 1024) an empty moov cannot.
        HlsHarness.ff(d, "-i ex/aac.mp4 -vn -c copy -movflags frag_keyframe+empty_moov+delay_moov+default_base_moof ex/frag.m4a");
        HlsHarness.ff(d, VIDEO + " " + TONE48 + " -t 5 -c:v libvpx-vp9 -deadline realtime -c:a libopus -b:a 64k ex/opus.webm");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 -c:v libvpx-vp9 -deadline realtime -c:a libvorbis ex/vorbis.webm");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " -c:a flac ex/flac.mkv");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " -c:a libmp3lame -b:a 128k ex/mp3.mp4");
        HlsHarness.ff(d, VIDEO + " " + TONE48 + " -t 5 " + h264 + " -c:a ac3 ex/ac3.mp4");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " " + AAC + " ex/aac.ts");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " -c:a alac ex/alac.mp4");
        // Two audio tracks, the second the default; 440 Hz then 880 Hz.
        HlsHarness.ff(d, VIDEO + " " + TONE + " -f lavfi -i sine=frequency=880:sample_rate=44100 -t 5 "
                + "-map 0:v -map 1:a -map 2:a " + h264 + " " + AAC
                + " -disposition:a:0 0 -disposition:a:1 default ex/two.mkv");
        HlsHarness.ff(d, VIDEO + " -t 3 " + h264 + " -an ex/video_only.mp4");
        // Opus in MP4: Media3 hands its dOps as a version-0, big-endian OpusHead.
        HlsHarness.ff(d, VIDEO + " " + TONE48 + " -t 5 " + h264 + " -c:a libopus -b:a 64k ex/opus.mp4");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " -c:a libmp3lame -b:a 128k ex/mp3.mkv");
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5 " + h264 + " -c:a flac -strict -2 ex/flac.mp4");
        HlsHarness.ff(d, TONE + " -t 5 -c:a libvorbis ex/vorbis.ogg");
        // The picture 0.4 s longer than the sound: the sound's own edit length counts.
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 5.4 -map 0:v -map 1:a " + h264 + " " + AAC
                + " -af atrim=end=5 -movflags +faststart ex/longvideo.mp4");
        // Files with tags of their own (no capture title on the row).
        String own = "-metadata title=Own_title -metadata artist=Own_artist";
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 3 " + h264 + " " + AAC + " " + own + " ex/tagged.mp4");
        HlsHarness.ff(d, TONE + " -t 3 -c:a libmp3lame -b:a 128k " + own + " ex/tagged.mp3");
        HlsHarness.ff(d, TONE + " -t 3 -c:a libvorbis " + own + " ex/tagged.ogg");
        HlsHarness.ff(d, TONE + " -t 3 -c:a flac " + own + " ex/tagged.flac");
        // The sound starts 2 s after the picture.
        HlsHarness.ff(d, VIDEO + " -t 6 -itsoffset 2 " + TONE + " -t 4 " + h264 + " " + AAC
                + " -map 0:v -map 1:a ex/late.mkv");

        same("MP4 AAC, moov first", "aac.mp4", "m4a", AudioExtractor.Kind.M4A);
        same("MP4 AAC, moov at the end", "aac_end.mp4", "m4a", AudioExtractor.Kind.M4A);
        same("fragmented MP4 AAC with an edit list", "frag.m4a", "m4a", AudioExtractor.Kind.M4A);
        same("WebM Opus", "opus.webm", "opus", AudioExtractor.Kind.OPUS);
        same("WebM Vorbis", "vorbis.webm", "ogg", AudioExtractor.Kind.OGG);
        same("Matroska FLAC", "flac.mkv", "flac", AudioExtractor.Kind.FLAC);
        same("MP4 MP3", "mp3.mp4", "mp3", AudioExtractor.Kind.MP3);
        same("MP4 AC-3", "ac3.mp4", "m4a", AudioExtractor.Kind.M4A);
        same("MPEG-TS AAC", "aac.ts", "m4a", AudioExtractor.Kind.M4A);
        same("MP4 ALAC", "alac.mp4", "m4a", AudioExtractor.Kind.M4A);
        same("MP4 Opus", "opus.mp4", "opus", AudioExtractor.Kind.OPUS);
        // Matroska states the MP3 encoder delay as CodecDelay, which Media3
        // reads only for Opus: the output keeps it (under one frame).
        same("Matroska MP3", "mp3.mkv", "mp3", AudioExtractor.Kind.MP3, 1152);
        same("MP4 FLAC", "flac.mp4", "flac", AudioExtractor.Kind.FLAC);
        // An Ogg source's end trim is its last granule, which Media3 does not
        // expose: the output keeps the last packet whole (an audio-only file
        // is not a video to extract from; the reading is what is checked).
        same("Ogg Vorbis", "vorbis.ogg", "ogg", AudioExtractor.Kind.OGG, 2048);
        same("MP4 AAC, the picture longer", "longvideo.mp4", "m4a", AudioExtractor.Kind.M4A);
        Path lv = HlsHarness.work.resolve("ex/out_longvideo.mp4.m4a");
        if (Files.exists(lv)) {
            double a = streamDuration(lv);
            double b = streamDuration(HlsHarness.work.resolve("ex/ref_longvideo.mp4.m4a"));
            HlsHarness.check("extract: the sound's own edit length, not the picture's (" + a + " vs " + b + ")",
                    Math.abs(a - b) < 0.002);
        }

        // The fragmented file's priming (its edit list's media_time, 1024) is
        // kept out of the presentation, as in FFmpeg's copy; its end padding
        // is in no box of a fragmented file, so it stays in both.
        Path frag = HlsHarness.work.resolve("ex/out_frag.m4a.m4a");
        Path fragRef = HlsHarness.work.resolve("ex/ref_frag.m4a.m4a");
        if (Files.exists(frag) && Files.exists(fragRef)) {
            HlsHarness.check("extract: fMP4 priming as the edit's media time (" + elstMediaTime(frag) + ")",
                    elstMediaTime(frag) == 1024);
        }
        Path classic = HlsHarness.work.resolve("ex/out_aac.mp4.m4a");
        if (Files.exists(classic)) {
            double a = streamDuration(classic);
            HlsHarness.check("extract: an MP4's edit length kept, priming and padding out (" + a + ")",
                    Math.abs(a - 5.0) < 0.001);
        }

        // Opus: pre-skip and the end trim carried into the Ogg stream.
        Path opus = HlsHarness.work.resolve("ex/out_opus.webm.opus");
        Path opusRef = HlsHarness.work.resolve("ex/ref_opus.webm.opus");
        if (Files.exists(opus) && Files.exists(opusRef)) {
            HlsHarness.check("extract: Opus pre-skip as in FFmpeg's copy",
                    preSkip(opus) == preSkip(opusRef) && preSkip(opus) > 0);
            // FFmpeg's own copy drops the end trim; the source's decoded length is the reference.
            long want = preSkip(opus) + decodedSamples(HlsHarness.work.resolve("ex/opus.webm"));
            HlsHarness.check("extract: Opus final granule = pre-skip + the source's samples ("
                            + lastGranule(opus) + " vs " + want + ")",
                    lastGranule(opus) == want);
            HlsHarness.check("extract: every Ogg page's CRC right", oggCrcsOk(opus));
        }
        Path vorbis = HlsHarness.work.resolve("ex/out_vorbis.webm.ogg");
        if (Files.exists(vorbis)) {
            HlsHarness.check("extract: Vorbis pages' CRCs right", oggCrcsOk(vorbis));
            double a = HlsHarness.duration(vorbis);
            double b = HlsHarness.duration(HlsHarness.work.resolve("ex/ref_vorbis.webm.ogg"));
            HlsHarness.check("extract: Vorbis duration as FFmpeg's (" + a + " vs " + b + ")", Math.abs(a - b) < 0.03);
        }
        Path flac = HlsHarness.work.resolve("ex/out_flac.mkv.flac");
        if (Files.exists(flac)) {
            HlsHarness.check("extract: FLAC decodes to the same PCM as the source",
                    pcmMd5(flac).equals(pcmMd5(HlsHarness.work.resolve("ex/flac.mkv"))));
        }

        // The default track, not the first.
        Path two = extract("two.mkv", "m4a");
        if (two != null) {
            HlsHarness.exec("ffmpeg", "-v", "error", "-y", "-i", "ex/two.mkv", "-map", "0:a:1", "-c:a", "copy", "ex/ref_two1.m4a");
            HlsHarness.check("extract: the default audio track taken, not the first",
                    packets(two).equals(packets(HlsHarness.work.resolve("ex/ref_two1.m4a"))));
        }

        // A late start: the output starts at 0 with the sound.
        Path late = extract("late.mkv", "m4a");
        if (late != null) {
            double first = HlsHarness.firstPts(late, "a");
            HlsHarness.check("extract: a late sound starts the file at 0 (" + first + ")", Math.abs(first) < 0.03);
            long a = decodedSamples(late);
            long b = decodedSamples(HlsHarness.work.resolve("ex/late.mkv"));
            HlsHarness.check("extract: the late sound's own length (" + a + " vs " + b + ")", a == b && a > 44_100);
        }

        // A file's own tags are kept when the capture has none, and a
        // capture's title wins over the file's.
        String[][] owned = {{"tagged.mp4", "m4a"}, {"tagged.mp3", "mp3"}, {"tagged.ogg", "ogg"}, {"tagged.flac", "flac"}};
        for (String[] t : owned) {
            Path o = extract(t[0], t[1]);
            if (o != null) {
                String got = tagsOf(o);
                HlsHarness.check("extract " + t[0] + ": the file's own title and artist kept (" + got + ")",
                        got.contains("title=own_title") && got.contains("artist=own_artist"));
            }
        }
        Path rawFlac = HlsHarness.work.resolve("ex/out_tagged.flac.flac");
        if (rawFlac.toFile().exists()) {
            HlsHarness.check("extract: a raw FLAC decodes to the same PCM as the source",
                    pcmMd5(rawFlac).equals(pcmMd5(HlsHarness.work.resolve("ex/tagged.flac"))));
        }
        List<String> st = OggWriterCheck.sourceTags();
        HlsHarness.check("extract: a file's own tags capped, artists joined, the last title "
                + (st.isEmpty() ? "" : st.toString()), st.isEmpty());
        Map<String, String> capture = new LinkedHashMap<>();
        capture.put("title", "Capture title");
        Path won = extract("tagged.mp4", "m4a", capture);
        if (won != null) {
            String got = tagsOf(won);
            HlsHarness.check("extract: the capture's title wins, the file's artist fills in (" + got + ")",
                    got.contains("title=capture title") && got.contains("artist=own_artist"));
        }

        // No audio: refused as such, without reading the whole file.
        try (RandomAccessFile f = new RandomAccessFile(HlsHarness.work.resolve("ex/video_only.mp4").toFile(), "r");
             AudioExtractor x = new AudioExtractor(f.getChannel())) {
            x.open();
            HlsHarness.check("extract: a video with no sound refused", false);
        } catch (AudioExtractor.Refused e) {
            HlsHarness.check("extract: a video with no sound refused as having none",
                    e.reason == AudioExtractor.Refused.NO_AUDIO);
        }

        // An audio track the header names and no fragment carries: refused, no file.
        HlsHarness.ff(d, VIDEO + " " + TONE + " -t 2 -map 0:v -map 1:a " + h264 + " " + AAC
                + " -movflags frag_keyframe+empty_moov+separate_moof+default_base_moof ex/twotracks.mp4");
        Files.write(HlsHarness.work.resolve("ex/emptyaudio.mp4"),
                dropTrackFragments(Files.readAllBytes(HlsHarness.work.resolve("ex/twotracks.mp4")), 2));
        Path emptyOut = HlsHarness.work.resolve("ex/out_emptyaudio.m4a");
        try (RandomAccessFile f = new RandomAccessFile(HlsHarness.work.resolve("ex/emptyaudio.mp4").toFile(), "r");
             AudioExtractor x = new AudioExtractor(f.getChannel())) {
            x.open();
            x.extract(emptyOut.toFile(), HlsHarness.work.resolve("ex").toFile(), null, null);
            HlsHarness.check("extract: an audio track with no samples refused", false);
        } catch (AudioExtractor.Refused e) {
            HlsHarness.check("extract: an audio track with no samples refused as no audio, no file",
                    e.reason == AudioExtractor.Refused.NO_AUDIO && !Files.exists(emptyOut));
        }

        // A file cut short: the audio up to there, and the failure.
        byte[] whole = Files.readAllBytes(HlsHarness.work.resolve("ex/opus.webm"));
        Files.write(HlsHarness.work.resolve("ex/cut.webm"), Arrays.copyOf(whole, whole.length * 2 / 3));
        Path cutOut = HlsHarness.work.resolve("ex/out_cut.webm.opus");
        try (RandomAccessFile f = new RandomAccessFile(HlsHarness.work.resolve("ex/cut.webm").toFile(), "r");
             AudioExtractor x = new AudioExtractor(f.getChannel())) {
            x.open();
            x.extract(cutOut.toFile(), HlsHarness.work.resolve("ex").toFile(), null, null);
            HlsHarness.check("extract: a cut file reported as cut short", false);
        } catch (AudioExtractor.CutShort e) {
            HlsHarness.check("extract: a cut file reported as cut short", true);
            HlsHarness.check("extract: what was read before the cut plays",
                    Files.exists(cutOut) && HlsHarness.framesQuiet(cutOut, "a") > 50
                            && HlsHarness.decodeErrors(cutOut).isEmpty());
        }

        // A stop: nothing left behind.
        Path stopped = HlsHarness.work.resolve("ex/out_stopped.m4a");
        try (RandomAccessFile f = new RandomAccessFile(HlsHarness.work.resolve("ex/aac.mp4").toFile(), "r");
             AudioExtractor x = new AudioExtractor(f.getChannel())) {
            x.open();
            final AudioExtractor fx = x;
            x.extract(stopped.toFile(), HlsHarness.work.resolve("ex").toFile(), null,
                    (doneUs, totalUs) -> {
                        if (doneUs > 1_000_000) {
                            fx.stop();
                        }
                    });
            HlsHarness.check("extract: a stop ends the extraction", false);
        } catch (IOException e) {
            HlsHarness.check("extract: a stop leaves no file", !Files.exists(stopped));
        }

        // Progress counts to the source's length.
        long[] lastProgress = {0, 0};
        try (RandomAccessFile f = new RandomAccessFile(HlsHarness.work.resolve("ex/aac.mp4").toFile(), "r");
             AudioExtractor x = new AudioExtractor(f.getChannel())) {
            x.open();
            x.extract(HlsHarness.work.resolve("ex/out_progress.m4a").toFile(), HlsHarness.work.resolve("ex").toFile(),
                    null, (doneUs, totalUs) -> {
                        lastProgress[0] = doneUs;
                        lastProgress[1] = totalUs;
                    });
        }
        HlsHarness.check("extract: progress reaches the source's length (" + lastProgress[0] + " of " + lastProgress[1] + ")",
                lastProgress[1] > 4_900_000 && lastProgress[0] > lastProgress[1] - 100_000);
    }

    /**
     * Extracts {@code name}, checks the kind, then compares it with FFmpeg's
     * copy: packets, duration, tags, Media3 reading it back.
     */
    static void same(String label, String name, String ext, AudioExtractor.Kind kind) throws Exception {
        same(label, name, ext, kind, 0);
    }

    /**
     * @param slack decoded samples the output may differ by: a trim Media3
     *              does not expose (Matroska's CodecDelay for MP3, an Ogg
     *              source's end trim), at most one frame
     */
    static void same(String label, String name, String ext, AudioExtractor.Kind kind, long slack) throws Exception {
        Path src = HlsHarness.work.resolve("ex/" + name);
        Path ref = HlsHarness.work.resolve("ex/ref_" + name + "." + ext);
        HlsHarness.exec("ffmpeg", "-v", "error", "-y", "-i", src.toString(), "-vn", "-map", "0:a:0", "-c:a", "copy", ref.toString());
        Path out = HlsHarness.work.resolve("ex/out_" + name + "." + ext);
        AudioExtractor.Kind got;
        try (RandomAccessFile f = new RandomAccessFile(src.toFile(), "r");
             AudioExtractor x = new AudioExtractor(f.getChannel())) {
            got = x.open();
            x.extract(out.toFile(), HlsHarness.work.resolve("ex").toFile(), TAGS, null);
        } catch (AudioExtractor.Refused | IOException | RuntimeException e) {
            HlsHarness.check("extract " + label + ": " + e, false);
            return;
        }
        HlsHarness.check("extract " + label + ": written as " + kind, got == kind);
        List<String> a = packets(out);
        List<String> b = packets(ref);
        HlsHarness.check("extract " + label + ": the same packets as FFmpeg's copy (" + a.size() + " vs " + b.size() + ")",
                !a.isEmpty() && a.equals(b));
        double da = streamDuration(out);
        double db = streamDuration(ref);
        HlsHarness.check("extract " + label + ": duration as FFmpeg's copy (" + da + " vs " + db + ")",
                Math.abs(da - db) < 0.03);
        HlsHarness.check("extract " + label + ": decodes clean", HlsHarness.decodeErrors(out).isEmpty());
        long sa = decodedSamples(out);
        long ss = decodedSamples(src);
        HlsHarness.check("extract " + label + ": decodes to the source's length, trims kept (" + sa + " vs " + ss
                        + (slack > 0 ? ", within " + slack : "") + ")",
                Math.abs(sa - ss) <= slack);
        String tags = HlsHarness.exec("ffprobe", "-v", "error", "-show_entries",
                "format_tags=title,artist:stream_tags=title,artist", "-of", "default=nw=1", out.toString());
        HlsHarness.check("extract " + label + ": title and artist tags (" + tags.trim().replace('\n', '|') + ")",
                tags.toLowerCase().contains("title=" + TAGS.get("title").toLowerCase())
                        && tags.toLowerCase().contains("artist=" + TAGS.get("artist")));
        Extractor reader = readerFor(kind);
        Map<Integer, ExoticCodecs.Track> back = ExoticCodecs.read(reader, Files.readAllBytes(out));
        ExoticCodecs.Track t = back.get(C.TRACK_TYPE_AUDIO);
        HlsHarness.check("extract " + label + ": Media3 reads it back", t != null && t.samples.size() > 10);
    }

    static Path extract(String name, String ext) {
        return extract(name, ext, null);
    }

    static Path extract(String name, String ext, Map<String, String> tags) {
        Path out = HlsHarness.work.resolve("ex/out_" + name + "." + ext);
        try (RandomAccessFile f = new RandomAccessFile(HlsHarness.work.resolve("ex/" + name).toFile(), "r");
             AudioExtractor x = new AudioExtractor(f.getChannel())) {
            x.open();
            x.extract(out.toFile(), HlsHarness.work.resolve("ex").toFile(), tags, null);
            return out;
        } catch (Exception e) {
            HlsHarness.check("extract " + name + ": " + e, false);
            return null;
        }
    }

    /** The output's title and artist, lower case, as ffprobe reads them. */
    static String tagsOf(Path p) throws Exception {
        return HlsHarness.exec("ffprobe", "-v", "error", "-show_entries",
                "format_tags=title,artist:stream_tags=title,artist", "-of", "default=nw=1", p.toString())
                .toLowerCase().replace('\n', '|');
    }

    static Extractor readerFor(AudioExtractor.Kind kind) {
        switch (kind) {
            case MP3:
                return new Mp3Extractor();
            case FLAC:
                return new FlacExtractor();
            case OPUS:
            case OGG:
                return new OggExtractor();
            default:
                return new Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED);
        }
    }

    /** A fragmented MP4 without the moof + mdat pairs of one track (separate_moof). */
    static byte[] dropTrackFragments(byte[] d, int trackId) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int p = 0;
        boolean skip = false;
        while (p + 8 <= d.length) {
            int size = ((d[p] & 0xFF) << 24) | ((d[p + 1] & 0xFF) << 16) | ((d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
            String type = new String(d, p + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("moof")) {
                int t = indexOf(Arrays.copyOfRange(d, p, p + size), "tfhd".getBytes()) + p;
                int id = ((d[t + 8] & 0xFF) << 24) | ((d[t + 9] & 0xFF) << 16) | ((d[t + 10] & 0xFF) << 8) | (d[t + 11] & 0xFF);
                skip = id == trackId;
            }
            boolean drop = skip && (type.equals("moof") || type.equals("mdat"));
            if (!drop) {
                out.write(d, p, size);
            }
            p += size;
        }
        return out.toByteArray();
    }

    /** "size md5" per audio packet. */
    static List<String> packets(Path f) throws Exception {
        String s = HlsHarness.exec("ffprobe", "-v", "error", "-select_streams", "a:0", "-show_packets",
                "-show_data_hash", "MD5", "-show_entries", "packet=size,data_hash", "-of", "csv=p=0", f.toString());
        List<String> out = new ArrayList<>();
        for (String l : s.split("\n")) {
            if (!l.isBlank()) {
                // size,MD5 only: side data (skip samples) is the container's, compared apart.
                String[] cols = l.trim().split(",");
                out.add(cols[0] + "," + (cols.length > 1 ? cols[1] : ""));
            }
        }
        return out;
    }

    /** Samples a decoder gives, trims applied (one channel, the source's rate). */
    static long decodedSamples(Path f) throws Exception {
        Process p = new ProcessBuilder("ffmpeg", "-v", "error", "-i", f.toString(), "-map", "0:a:0",
                "-ac", "1", "-f", "s16le", "-").directory(HlsHarness.work.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        long n = 0;
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = p.getInputStream().read(buf)) > 0) {
            n += r;
        }
        p.waitFor();
        return n / 2;
    }

    static double streamDuration(Path f) throws Exception {
        String s = HlsHarness.exec("ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries",
                "stream=duration", "-of", "csv=p=0", f.toString()).trim();
        if (s.isEmpty() || s.startsWith("N/A")) {
            return HlsHarness.duration(f);
        }
        return Double.parseDouble(s.split("\n")[0].trim().split(",")[0]);
    }

    static String pcmMd5(Path f) throws Exception {
        return HlsHarness.exec("ffmpeg", "-v", "error", "-i", f.toString(), "-map", "0:a:0", "-f", "md5", "-").trim();
    }

    static int preSkip(Path ogg) throws IOException {
        byte[] d = Files.readAllBytes(ogg);
        int at = indexOf(d, "OpusHead".getBytes());
        return at < 0 ? -1 : (d[at + 10] & 0xFF) | ((d[at + 11] & 0xFF) << 8);
    }

    static long lastGranule(Path ogg) throws IOException {
        byte[] d = Files.readAllBytes(ogg);
        long g = -1;
        int p = 0;
        while (p + 27 <= d.length && d[p] == 'O' && d[p + 1] == 'g' && d[p + 2] == 'g' && d[p + 3] == 'S') {
            int segs = d[p + 26] & 0xFF;
            int len = 0;
            for (int i = 0; i < segs; i++) {
                len += d[p + 27 + i] & 0xFF;
            }
            long gp = 0;
            for (int i = 7; i >= 0; i--) {
                gp = (gp << 8) | (d[p + 6 + i] & 0xFFL);
            }
            if (gp != -1) {
                g = gp;
            }
            p += 27 + segs + len;
        }
        return g;
    }

    static boolean oggCrcsOk(Path ogg) throws IOException {
        byte[] d = Files.readAllBytes(ogg);
        int p = 0;
        int pages = 0;
        while (p + 27 <= d.length) {
            if (d[p] != 'O' || d[p + 1] != 'g' || d[p + 2] != 'g' || d[p + 3] != 'S') {
                return false;
            }
            int segs = d[p + 26] & 0xFF;
            int len = 0;
            for (int i = 0; i < segs; i++) {
                len += d[p + 27 + i] & 0xFF;
            }
            byte[] page = Arrays.copyOfRange(d, p, p + 27 + segs + len);
            int want = (page[22] & 0xFF) | ((page[23] & 0xFF) << 8) | ((page[24] & 0xFF) << 16) | ((page[25] & 0xFF) << 24);
            page[22] = page[23] = page[24] = page[25] = 0;
            if (crc(page) != want) {
                return false;
            }
            p += page.length;
            pages++;
        }
        return p == d.length && pages > 2;
    }

    /** The Ogg CRC (poly 0x04C11DB7, not reflected), written here independently of OggWriter. */
    static int crc(byte[] b) {
        int c = 0;
        for (byte x : b) {
            c ^= (x & 0xFF) << 24;
            for (int k = 0; k < 8; k++) {
                c = (c & 0x80000000) != 0 ? (c << 1) ^ 0x04C11DB7 : c << 1;
            }
        }
        return c;
    }

    /** The first edit's media_time of the first track (version-0 elst), or -1. */
    static long elstMediaTime(Path mp4) throws IOException {
        byte[] d = Files.readAllBytes(mp4);
        int at = indexOf(d, "elst".getBytes());
        if (at < 0 || d[at + 4] != 0) {
            return -1;
        }
        int p = at + 4 + 4 + 4 + 4;
        return ((d[p] & 0xFFL) << 24) | ((d[p + 1] & 0xFFL) << 16) | ((d[p + 2] & 0xFFL) << 8) | (d[p + 3] & 0xFFL);
    }

    static int indexOf(byte[] d, byte[] pat) {
        outer:
        for (int i = 0; i + pat.length <= d.length; i++) {
            for (int k = 0; k < pat.length; k++) {
                if (d[i + k] != pat[k]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
