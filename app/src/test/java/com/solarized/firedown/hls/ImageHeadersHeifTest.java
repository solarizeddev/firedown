package com.solarized.firedown.hls;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Every HEIF flavour a file name promises (.heic .heif .heics .heifs .hif .hifs .avci .avcs) is a picture. */
public class ImageHeadersHeifTest {

    private static byte[] box(String type, byte[]... parts) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            body.write(p);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(out);
        d.writeInt(8 + body.size());
        d.write(type.getBytes(StandardCharsets.US_ASCII));
        d.write(body.toByteArray());
        return out.toByteArray();
    }

    private static byte[] ints(int... v) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(out);
        for (int i : v) {
            d.writeInt(i);
        }
        return out.toByteArray();
    }

    private static byte[] shorts(int... v) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(out);
        for (int i : v) {
            d.writeShort(i);
        }
        return out.toByteArray();
    }

    private static byte[] text(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** One item of {@code itemType}, 640x480, under the major brand {@code brand}. */
    private static byte[] heif(String brand, String itemType) throws IOException {
        byte[] ftyp = box("ftyp", text(brand), ints(0), text("mif1"));
        byte[] infe = box("infe", ints(2 << 24), shorts(1, 0), text(itemType), new byte[] {0});
        byte[] meta = box("meta", ints(0),
                box("pitm", ints(0), shorts(1)),
                box("iinf", ints(0), shorts(1), infe),
                box("iprp",
                        box("ipco", box("ispe", ints(0, 640, 480))),
                        box("ipma", ints(0, 1), shorts(1), new byte[] {1, 1})));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ftyp);
        out.write(meta);
        return out.toByteArray();
    }

    private static void check(String brand, String itemType, String codec, boolean animated) throws IOException {
        byte[] b = heif(brand, itemType);
        ImageHeaders.Info info = ImageHeaders.read(b, b.length);
        assertNotNull(brand, info);
        assertEquals(brand, codec, info.codecName);
        assertEquals(brand, 640, info.width);
        assertEquals(brand, 480, info.height);
        assertEquals(brand, brand, info.majorBrand);
        assertEquals(brand, animated, info.animated);
        assertTrue(brand, ImageHeaders.isImageBrand(brand));
    }

    @Test
    public void everyFlavourIsAPicture() throws IOException {
        check("heic", "hvc1", "hevc", false);
        check("heix", "hvc1", "hevc", false);
        check("mif1", "hvc1", "hevc", false);
        check("hevc", "hvc1", "hevc", true);
        check("hevx", "hvc1", "hevc", true);
        check("msf1", "hvc1", "hevc", true);
        check("avci", "avc1", "h264", false);
        check("avcs", "avc1", "h264", true);
        check("avif", "av01", "av1", false);
    }

    /** mif1 names no codec: the primary item does. */
    @Test
    public void theItemNamesTheCodecUnderAGenericBrand() throws IOException {
        check("mif1", "avc1", "h264", false);
        check("mif1", "av01", "av1", false);
    }

    @Test
    public void aVideoBrandIsNotAPicture() throws IOException {
        for (String brand : new String[] {"isom", "mp42", "avc1", "iso5", "qt  ", "M4V "}) {
            assertFalse(brand, ImageHeaders.isImageBrand(brand));
            byte[] b = heif(brand, "avc1");
            assertNull(brand, ImageHeaders.read(b, b.length));
        }
        assertFalse(ImageHeaders.isImageBrand(null));
    }
}
