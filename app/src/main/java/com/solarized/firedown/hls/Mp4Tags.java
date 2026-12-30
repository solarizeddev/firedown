package com.solarized.firedown.hls;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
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
        if (tags == null || tags.isEmpty()) {
            return new byte[0];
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
