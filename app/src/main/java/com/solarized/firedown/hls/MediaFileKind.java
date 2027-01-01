package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * What a URL that serves no HLS playlist serves, from the first bytes of its
 * body (pure Java, no I/O). Decides the route of a media download that is not
 * a playlist:
 * <ul>
 *   <li>{@link Route#DASH}: a DASH manifest (FFmpeg's, until a DASH reader exists);</li>
 *   <li>{@link Route#REMUX}: MPEG-TS, or fragmented MP4 (a {@code moof}, or a
 *       {@code moov} holding {@code mvex}), remuxed to MP4 like a segment of
 *       HLS ({@link HlsDownloader#downloadFile});</li>
 *   <li>{@link Route#RAW}: every other media file, saved as served: a classic
 *       MP4, Matroska/WebM, FLV, Ogg, FLAC, WAV, MP3, AAC, an MPEG program
 *       stream (players read them as they are; an audio file keeps its own
 *       container and its tags, as FFmpeg's path kept them);</li>
 *   <li>{@link Route#NOT_MEDIA}: an HTML or JSON answer (an error page, a
 *       login wall) — no file to save.</li>
 * </ul>
 * A body wrapped like an obfuscated segment (a PNG before it, junk before the
 * TS sync) is unwrapped first ({@link SegmentBytes#unwrap}).
 */
public final class MediaFileKind {

    public enum Route { DASH, REMUX, RAW, NOT_MEDIA }

    public final Route route;
    /** The container's mime for a RAW file, null when the bytes do not say. */
    @Nullable public final String mime;
    /**
     * The bytes do not name the codec, only a family (an ID3 tag past the
     * head is MP3 or AAC behind it): an audio mime the answer or the capture
     * states wins.
     */
    final boolean weakMime;
    /** Why, for the log. */
    public final String why;

    private MediaFileKind(Route route, @Nullable String mime, String why) {
        this(route, mime, why, false);
    }

    private MediaFileKind(Route route, @Nullable String mime, String why, boolean weakMime) {
        this.route = route;
        this.mime = mime;
        this.why = why;
        this.weakMime = weakMime;
    }

    private static final int TS_PACKET = 188;

    public static MediaFileKind of(byte[] head) {
        String text = leadingText(head);
        if (text != null) {
            String t = text.toLowerCase(Locale.ROOT);
            // The root element can come after a long comment: the whole head is looked through.
            if (t.startsWith("<") && new String(head, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT)
                    .contains("<mpd")) {
                return new MediaFileKind(Route.DASH, null, "DASH manifest");
            }
            if (t.startsWith("<!doctype") || t.startsWith("<html") || t.startsWith("<?xml")
                    || t.startsWith("<head") || t.startsWith("<body")) {
                return new MediaFileKind(Route.NOT_MEDIA, null, "HTML or XML page");
            }
            if (t.startsWith("{") || t.startsWith("[")) {
                return new MediaFileKind(Route.NOT_MEDIA, null, "JSON");
            }
        }
        byte[] b = SegmentBytes.unwrap(head);
        boolean wrapped = b.length != head.length;
        if (isTs(b)) {
            return new MediaFileKind(Route.REMUX, null, wrapped ? "MPEG-TS after a prefix" : "MPEG-TS");
        }
        if (isBmff(b)) {
            if (fragmented(b)) {
                return new MediaFileKind(Route.REMUX, null, "fragmented MP4");
            }
            return new MediaFileKind(Route.RAW, mp4Mime(b), "MP4");
        }
        // The rest is saved as served: from the original bytes, not an
        // unwrapped copy (a prefix the page put there is the file as served).
        String mime = containerMime(head);
        if (mime != null) {
            return new MediaFileKind(Route.RAW, mime, mime, isLongId3(head));
        }
        if (wrapped) {
            String inner = containerMime(b);
            if (inner != null) {
                return new MediaFileKind(Route.RAW, inner, inner + " after a prefix", isLongId3(b));
            }
        }
        if (text != null) {
            return new MediaFileKind(Route.NOT_MEDIA, null, "text");
        }
        return new MediaFileKind(Route.RAW, null, "unknown bytes");
    }

    /** What a file of unknown container is saved as. */
    public static final String OCTET = "binary/octet-stream";

    /**
     * The mime a {@link Route#RAW} file is saved under: its container's, else
     * the answer's Content-Type, else the capture's, skipping any that names a
     * playlist, a manifest or a page (a MEDIA row's mime is a playlist's). An
     * MP4 an audio capture names stays audio (an {@code isom} m4a looks like a
     * video by its brand), and an ID3 tag past the head takes a stated audio
     * mime (AAC behind the tag, not MP3).
     */
    public String rawMime(@Nullable String contentType, @Nullable String captured) {
        if ("video/mp4".equals(mime) && usableFileMime(captured)
                && cleanMime(captured).startsWith("audio/")) {
            return "audio/mp4";
        }
        if (weakMime) {
            if (usableFileMime(contentType) && cleanMime(contentType).startsWith("audio/")) {
                return cleanMime(contentType);
            }
            if (usableFileMime(captured) && cleanMime(captured).startsWith("audio/")) {
                return cleanMime(captured);
            }
        }
        if (mime != null) {
            return mime;
        }
        if (usableFileMime(contentType)) {
            return cleanMime(contentType);
        }
        if (usableFileMime(captured)) {
            return cleanMime(captured);
        }
        return OCTET;
    }

    private static boolean usableFileMime(@Nullable String mime) {
        if (mime == null || mime.trim().isEmpty()) {
            return false;
        }
        String m = mime.toLowerCase(Locale.ROOT);
        return !m.contains("mpegurl") && !m.contains("dash") && !m.contains("html")
                && !m.contains("xml") && !m.contains("json") && !m.startsWith("text/");
    }

    private static String cleanMime(String mime) {
        int semi = mime.indexOf(';');
        return (semi >= 0 ? mime.substring(0, semi) : mime).trim().toLowerCase(Locale.ROOT);
    }

    /** An ID3 tag that runs past the head: what follows it is not seen. */
    private static boolean isLongId3(byte[] b) {
        return b.length >= 3 && b[0] == 'I' && b[1] == 'D' && b[2] == '3'
                && PackedAudio.kind(b) == PackedAudio.NONE;
    }

    /** Three TS packets in a row, or a body shorter than that starting with sync bytes 188 apart. */
    static boolean isTs(byte[] b) {
        if (b.length == 0 || b[0] != 0x47) {
            return false;
        }
        for (int n = 1; n < 3; n++) {
            int p = n * TS_PACKET;
            if (p >= b.length) {
                return b.length >= TS_PACKET;
            }
            if (b[p] != 0x47) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBmff(byte[] b) {
        if (b.length < 8) {
            return false;
        }
        String t = fourcc(b, 4);
        return t.equals("ftyp") || t.equals("styp") || t.equals("moof") || t.equals("moov")
                || t.equals("sidx") || t.equals("emsg") || t.equals("free") || t.equals("skip");
    }

    /**
     * A fragmented MP4: a top-level {@code moof}, or a {@code moov} whose
     * children include {@code mvex}, within the head. A classic MP4 (a moov
     * with no mvex, or one past the head) is not.
     */
    static boolean fragmented(byte[] b) {
        long p = 0;
        while (p + 8 <= b.length) {
            int at = (int) p;
            long size = u32(b, at);
            String type = fourcc(b, at + 4);
            int header = 8;
            if (size == 1) {
                if (p + 16 > b.length) {
                    return false;
                }
                size = (u32(b, at + 8) << 32) | u32(b, at + 12);
                header = 16;
            } else if (size == 0) {
                size = b.length - p;
            }
            if (size < header) {
                return false;
            }
            if (type.equals("moof") || type.equals("styp")) {
                return true;
            }
            if (type.equals("moov")) {
                long end = Math.min(b.length, p + size);
                long c = p + header;
                while (c + 8 <= end) {
                    long cs = u32(b, (int) c);
                    if (fourcc(b, (int) c + 4).equals("mvex")) {
                        return true;
                    }
                    if (cs < 8) {
                        return false;
                    }
                    c += cs;
                }
                return false;
            }
            if (type.equals("mdat")) {
                // The samples come first: a classic file whose moov is at the end.
                return false;
            }
            p += size;
        }
        return false;
    }

    private static String mp4Mime(byte[] b) {
        if (fourcc(b, 4).equals("ftyp") && b.length >= 12) {
            String brand = fourcc(b, 8);
            if (brand.startsWith("M4A") || brand.startsWith("M4B")) {
                return "audio/mp4";
            }
            if (brand.startsWith("qt")) {
                return "video/quicktime";
            }
            if (brand.startsWith("3gp")) {
                return "video/3gpp";
            }
        }
        return "video/mp4";
    }

    /** A container's mime from its magic number at the start, or null. */
    @Nullable
    static String containerMime(byte[] b) {
        if (b.length >= 4 && (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF
                && (b[3] & 0xFF) == 0xA3) {
            // EBML: the DocType names WebM or Matroska.
            String head = new String(b, 0, Math.min(b.length, 64), StandardCharsets.ISO_8859_1);
            return head.contains("webm") ? "video/webm" : "video/x-matroska";
        }
        if (b.length >= 3 && b[0] == 'F' && b[1] == 'L' && b[2] == 'V') {
            return "video/x-flv";
        }
        if (b.length >= 4 && b[0] == 'O' && b[1] == 'g' && b[2] == 'g' && b[3] == 'S') {
            String head = new String(b, 0, Math.min(b.length, 128), StandardCharsets.ISO_8859_1);
            return head.contains("theora") ? "video/ogg" : "audio/ogg";
        }
        if (b.length >= 4 && b[0] == 'f' && b[1] == 'L' && b[2] == 'a' && b[3] == 'C') {
            return "audio/flac";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F') {
            String form = fourcc(b, 8);
            if (form.equals("WAVE")) {
                return "audio/wav";
            }
            if (form.equals("AVI ")) {
                return "video/x-msvideo";
            }
            if (form.equals("WEBP")) {
                return "image/webp";
            }
            return null;
        }
        String old = OldContainers.mime(b);
        if (old != null) {
            return old;
        }
        if (SegmentBytes.isProgramStream(b, 0)) {
            return "video/mpeg";
        }
        switch (PackedAudio.kind(b)) {
            case PackedAudio.AAC:
                return "audio/aac";
            case PackedAudio.MP3:
                return "audio/mpeg";
            case PackedAudio.AC3:
                // AC-3 or E-AC-3: the same sync word.
                return "audio/ac3";
            default:
                break;
        }
        if (b.length >= 3 && b[0] == 'I' && b[1] == 'D' && b[2] == '3') {
            // An ID3 tag before audio this head does not reach.
            return "audio/mpeg";
        }
        return null;
    }

    /** The body's start as text when it is printable ASCII/UTF-8 text (after a BOM and whitespace), else null. */
    @Nullable
    static String leadingText(byte[] head) {
        int p = 0;
        if (head.length >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB
                && (head[2] & 0xFF) == 0xBF) {
            p = 3;
        }
        while (p < head.length && (head[p] == ' ' || head[p] == '\t' || head[p] == '\r' || head[p] == '\n')) {
            p++;
        }
        int end = Math.min(head.length, p + 512);
        if (p >= end) {
            return null;
        }
        for (int i = p; i < end; i++) {
            int c = head[i] & 0xFF;
            if (c < 0x09 || (c > 0x0D && c < 0x20) || c == 0x7F) {
                return null;
            }
        }
        return new String(head, p, end - p, StandardCharsets.UTF_8);
    }

    private static String fourcc(byte[] b, int p) {
        if (p + 4 > b.length) {
            return "";
        }
        return new String(b, p, 4, StandardCharsets.ISO_8859_1);
    }

    private static long u32(byte[] b, int p) {
        return ((b[p] & 0xFFL) << 24) | ((b[p + 1] & 0xFFL) << 16) | ((b[p + 2] & 0xFFL) << 8) | (b[p + 3] & 0xFFL);
    }

    @Override
    public String toString() {
        return route + " (" + why + (mime != null ? ", " + mime : "") + ")";
    }
}
