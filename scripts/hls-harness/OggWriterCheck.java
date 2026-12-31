package com.solarized.firedown.hls;

import androidx.media3.common.Metadata;
import androidx.media3.extractor.metadata.id3.TextInformationFrame;
import androidx.media3.extractor.metadata.vorbis.VorbisComment;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * OggWriter's page rules on packets the encoders rarely make (RFC 3533):
 * empty, a multiple of 255 (closed by a 0 lacing value), longer than one
 * page's lacing table (continued pages, granule -1 on a page where no packet
 * ends), BOS on the first page only, EOS on the last, the final granule
 * replacing the last page's, sequence numbers, CRCs. The pages are parsed
 * back here, independently, and the packets reassembled.
 */
public final class OggWriterCheck {

    private OggWriterCheck() {
    }

    /**
     * AudioExtractor.withSourceTags on built metadata: two ARTIST comments
     * joined, an ID3v2.4 list joined, the last TIT2 taken, a title over 2000
     * characters cut, an artist over 80 or on two lines dropped, the
     * capture's values kept.
     */
    public static List<String> sourceTags() {
        List<String> fails = new ArrayList<>();
        Map<String, String> t = AudioExtractor.withSourceTags(null, new Metadata(
                new VorbisComment("TITLE", "T"), new VorbisComment("ARTIST", "A"),
                new VorbisComment("ARTIST", "B")));
        expect(fails, "two ARTIST comments", t, "T", "A, B");
        t = AudioExtractor.withSourceTags(null, new Metadata(
                new TextInformationFrame("TIT2", null, Arrays.asList("Track")),
                new TextInformationFrame("TIT2", null, Arrays.asList("Name")),
                new TextInformationFrame("TPE1", null, Arrays.asList("A", "B"))));
        expect(fails, "the last TIT2, a TPE1 list", t, "Name", "A, B");
        String longTitle = "x".repeat(3000);
        t = AudioExtractor.withSourceTags(null, new Metadata(
                new VorbisComment("TITLE", longTitle), new VorbisComment("ARTIST", "y".repeat(81))));
        expect(fails, "a long title cut, a long artist dropped", t, "x".repeat(2000), null);
        t = AudioExtractor.withSourceTags(null, new Metadata(
                new VorbisComment("TITLE", "T"), new VorbisComment("ARTIST", "line\nbreak")));
        expect(fails, "an artist on two lines dropped", t, "T", null);
        Map<String, String> capture = new HashMap<>();
        capture.put("title", "Capture");
        capture.put("artist", "@capture");
        t = AudioExtractor.withSourceTags(capture, new Metadata(
                new VorbisComment("TITLE", "T"), new VorbisComment("ARTIST", "A")));
        expect(fails, "the capture's values kept", t, "Capture", "@capture");
        if (AudioExtractor.withSourceTags(null, null) != null) {
            fails.add("no metadata, no capture: tags made up");
        }
        return fails;
    }

    private static void expect(List<String> fails, String what, Map<String, String> t,
                               String title, String artist) {
        String gotTitle = t != null ? t.get("title") : null;
        String gotArtist = t != null ? t.get("artist") : null;
        if (!Objects.equals(gotTitle, title) || !Objects.equals(gotArtist, artist)) {
            fails.add(what + ": " + gotTitle + " / " + gotArtist);
        }
    }

    /** The failures, empty when every rule holds. */
    public static List<String> run() throws IOException {
        List<String> fails = new ArrayList<>();
        int[] sizes = {0, 1, 254, 255, 256, 510, 255 * 255, 255 * 255 + 5, 100_000, 3};
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        OggWriter w = new OggWriter(out, 0x1234);
        List<byte[]> sent = new ArrayList<>();
        long granule = 0;
        long[] granules = new long[sizes.length];
        for (int i = 0; i < sizes.length; i++) {
            byte[] p = new byte[sizes[i]];
            for (int k = 0; k < p.length; k++) {
                p[k] = (byte) (k * 7 + i);
            }
            sent.add(p);
            granule += 960;
            granules[i] = granule;
            w.packet(p, 0, p.length, granule);
            if (i == 1 || i == 5) {
                w.flush();
            }
        }
        w.finish(granule - 100);
        byte[] d = out.toByteArray();

        List<byte[]> got = new ArrayList<>();
        ByteArrayOutputStream partial = new ByteArrayOutputStream();
        int pos = 0;
        int seq = 0;
        int pages = 0;
        boolean open = false;
        long lastGranule = -2;
        int lastType = 0;
        while (pos < d.length) {
            if (pos + 27 > d.length || d[pos] != 'O' || d[pos + 1] != 'g' || d[pos + 2] != 'g' || d[pos + 3] != 'S') {
                fails.add("page " + pages + ": no OggS at " + pos);
                return fails;
            }
            int type = d[pos + 5] & 0xFF;
            long g = 0;
            for (int k = 7; k >= 0; k--) {
                g = (g << 8) | (d[pos + 6 + k] & 0xFFL);
            }
            int serial = le32(d, pos + 14);
            int s = le32(d, pos + 18);
            int crc = le32(d, pos + 22);
            int segs = d[pos + 26] & 0xFF;
            int bodyAt = pos + 27 + segs;
            int len = 0;
            for (int k = 0; k < segs; k++) {
                len += d[pos + 27 + k] & 0xFF;
            }
            byte[] page = Arrays.copyOfRange(d, pos, bodyAt + len);
            page[22] = page[23] = page[24] = page[25] = 0;
            if (crc(page) != crc) {
                fails.add("page " + pages + ": CRC");
            }
            if (serial != 0x1234) {
                fails.add("page " + pages + ": serial");
            }
            if (s != seq++) {
                fails.add("page " + pages + ": sequence " + s);
            }
            if (((type & 0x02) != 0) != (pages == 0)) {
                fails.add("page " + pages + ": BOS flag");
            }
            if (((type & 0x01) != 0) != open) {
                fails.add("page " + pages + ": continued flag " + type + " while " + (open ? "in" : "between") + " packets");
            }
            int at = bodyAt;
            boolean ended = false;
            for (int k = 0; k < segs; k++) {
                int lace = d[pos + 27 + k] & 0xFF;
                partial.write(d, at, lace);
                at += lace;
                if (lace < 255) {
                    got.add(partial.toByteArray());
                    partial.reset();
                    ended = true;
                    open = false;
                } else {
                    open = true;
                }
            }
            if (!ended && g != -1) {
                fails.add("page " + pages + ": granule " + g + " on a page where no packet ends");
            }
            if (ended && g != granules[got.size() - 1] && !(bodyAt + len == d.length)) {
                fails.add("page " + pages + ": granule " + g + " not the last packet's " + granules[got.size() - 1]);
            }
            lastGranule = g;
            lastType = type;
            pos = bodyAt + len;
            pages++;
        }
        if ((lastType & 0x04) == 0) {
            fails.add("last page not marked EOS");
        }
        if (lastGranule != granule - 100) {
            fails.add("last granule " + lastGranule + ", not the final " + (granule - 100));
        }
        if (got.size() != sent.size()) {
            fails.add(got.size() + " packets back, " + sent.size() + " sent");
        } else {
            for (int i = 0; i < sent.size(); i++) {
                if (!Arrays.equals(got.get(i), sent.get(i))) {
                    fails.add("packet " + i + " (" + sizes[i] + " bytes) not the same");
                }
            }
        }
        if (pages < 5) {
            fails.add("only " + pages + " pages");
        }
        return fails;
    }

    private static int le32(byte[] b, int at) {
        return (b[at] & 0xFF) | ((b[at + 1] & 0xFF) << 8) | ((b[at + 2] & 0xFF) << 16) | ((b[at + 3] & 0xFF) << 24);
    }

    private static int crc(byte[] b) {
        int c = 0;
        for (byte x : b) {
            c ^= (x & 0xFF) << 24;
            for (int k = 0; k < 8; k++) {
                c = (c & 0x80000000) != 0 ? (c << 1) ^ 0x04C11DB7 : c << 1;
            }
        }
        return c;
    }
}
