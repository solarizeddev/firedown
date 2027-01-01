package com.solarized.firedown.hls;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

/**
 * The {@code udta} box that carries a file's title and author, the iTunes
 * layout every player reads: {@code udta → meta → hdlr 'mdir' + ilst →
 * ©nam / ©ART → data} (type 1, UTF-8), as FFmpeg's mov muxer writes it.
 * Values come from {@link com.solarized.firedown.utils.MediaTags}. Shared by
 * the SABR muxer and {@link Mp4FileWriter}, so both write the same bytes.
 */
public final class Mp4Tags {

    private Mp4Tags() {}

    /** The {@code udta} box for {@code tags}' title and artist; empty when there is neither. */
    public static byte[] udta(Map<String, String> tags) {
        return udta(tags, null);
    }

    /**
     * The same, plus {@code cover} (a JPEG or PNG) as {@code covr}: the
     * picture an audio file shows in players and the Downloads list.
     */
    public static byte[] udta(Map<String, String> tags, byte[] cover) {
        if ((tags == null || tags.isEmpty()) && (cover == null || cover.length == 0)) {
            return new byte[0];
        }
        if (tags == null) {
            tags = Collections.emptyMap();
        }
        // write(b, 0, len): ByteArrayOutputStream.writeBytes is API 33.
        ByteArrayOutputStream items = new ByteArrayOutputStream();
        String title = tags.get("title");
        String artist = tags.get("artist");
        if (title != null && !title.isEmpty()) {
            byte[] b = item("\u00A9nam", title);
            items.write(b, 0, b.length);
        }
        if (artist != null && !artist.isEmpty()) {
            byte[] b = item("\u00A9ART", artist);
            items.write(b, 0, b.length);
        }
        int coverType = cover != null ? imageType(cover) : 0;
        if (coverType != 0) {
            byte[] data = new byte[8 + cover.length];
            data[3] = (byte) coverType;                  // 13 JPEG, 14 PNG
            System.arraycopy(cover, 0, data, 8, cover.length);
            byte[] b = box("covr", box("data", data));
            items.write(b, 0, b.length);
        }
        if (items.size() == 0) {
            return new byte[0];
        }
        byte[] hdlrBody = new byte[4 + 4 + 4 + 4 + 8 + 1];
        put(hdlrBody, 8, "mdir");                        // handler_type
        put(hdlrBody, 12, "appl");                       // reserved[0], as FFmpeg
        byte[] hdlr = box("hdlr", hdlrBody);
        byte[] ilst = box("ilst", items.toByteArray());
        byte[] metaBody = new byte[4 + hdlr.length + ilst.length];
        System.arraycopy(hdlr, 0, metaBody, 4, hdlr.length);
        System.arraycopy(ilst, 0, metaBody, 4 + hdlr.length, ilst.length);
        return box("udta", box("meta", metaBody));
    }

    /** The iTunes data type of a picture: 13 JPEG, 14 PNG, 0 for anything else. */
    static int imageType(byte[] b) {
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return 13;
        }
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return 14;
        }
        return 0;
    }

    private static byte[] item(String type, String value) {
        byte[] text = value.getBytes(StandardCharsets.UTF_8);
        byte[] data = new byte[8 + text.length];
        data[3] = 1;                                     // well-known type 1: UTF-8; locale 0
        System.arraycopy(text, 0, data, 8, text.length);
        return box(type, box("data", data));
    }

    private static byte[] box(String type, byte[] payload) {
        byte[] b = new byte[8 + payload.length];
        int size = b.length;
        b[0] = (byte) (size >>> 24);
        b[1] = (byte) (size >>> 16);
        b[2] = (byte) (size >>> 8);
        b[3] = (byte) size;
        put(b, 4, type);
        System.arraycopy(payload, 0, b, 8, payload.length);
        return b;
    }

    /** A four-character type; ISO-8859-1, so {@code ©} is the one byte 0xA9. */
    private static void put(byte[] b, int at, String fourcc) {
        byte[] t = fourcc.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(t, 0, b, at, 4);
    }
}
