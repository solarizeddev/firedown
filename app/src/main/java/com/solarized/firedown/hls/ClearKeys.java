package com.solarized.firedown.hls;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * ClearKey (W3C EME "org.w3.clearkey", DASH-IF system e2719d58): the keys a
 * site hands out openly, as a JWK set, a raw key or a data: URI. Pure Java,
 * no network: what the license request carries, how its answer reads, and
 * which KIDs and scheme an init section names.
 */
public final class ClearKeys {

    /** The W3C common system id: a pssh that lists KIDs and nothing else. */
    static final String COMMON_SYSTEM = "1077efecc0b24d02ace33c1e52e2fb4b";

    /** A license answer larger than this is not a JWK set. */
    static final int MAX_ANSWER_BYTES = 64 * 1024;

    private ClearKeys() {
    }

    /** What an init section says about its encryption. */
    public static final class InitInfo {
        /** The tenc default_KIDs and the common pssh's KIDs (lowercase hex), once each. */
        public final Set<String> kids = new LinkedHashSet<>();
        /** The schm scheme types (cenc, cbcs, cbc1, cens). */
        public final Set<String> schemes = new LinkedHashSet<>();
        /** pssh system ids (lowercase hex, no dashes). */
        public final Set<String> systems = new LinkedHashSet<>();
    }

    /** Walks an init section (or a moof) for tenc, schm and pssh boxes. Never throws. */
    public static InitInfo inspect(@Nullable byte[] data) {
        InitInfo info = new InitInfo();
        if (data != null) {
            walk(data, 0, data.length, info, 0);
        }
        return info;
    }

    private static void walk(byte[] d, int from, int to, InitInfo info, int depth) {
        if (depth > 12) {
            return;
        }
        int p = from;
        while (p + 8 <= to) {
            long size = u32(d, p);
            String type = new String(d, p + 4, 4, StandardCharsets.ISO_8859_1);
            int header = 8;
            if (size == 1) {
                if (p + 16 > to) {
                    return;
                }
                size = ((long) u32(d, p + 8) << 32) | u32(d, p + 12);
                header = 16;
            } else if (size == 0) {
                size = to - p;
            }
            if (size < header || p + size > to) {
                return;
            }
            int body = p + header;
            int end = (int) (p + size);
            switch (type) {
                case "moov": case "trak": case "mdia": case "minf": case "stbl":
                case "sinf": case "schi": case "moof": case "traf": case "mvex":
                    walk(d, body, end, info, depth + 1);
                    break;
                case "stsd":
                    // Full box, then an entry count.
                    walk(d, body + 8, end, info, depth + 1);
                    break;
                case "encv": case "enca": case "enct": case "encs":
                    // A sample entry: visual 78 bytes, audio 28, before its boxes.
                    int skip = type.equals("encv") ? 78 : type.equals("enca") ? 28 : 8;
                    walk(d, body + skip, end, info, depth + 1);
                    break;
                case "schm":
                    if (body + 8 <= end) {
                        info.schemes.add(new String(d, body + 4, 4, StandardCharsets.ISO_8859_1));
                    }
                    break;
                case "tenc":
                    // version/flags 4, reserved 1, pattern 1, isProtected 1, IV size 1, KID 16.
                    if (body + 24 <= end) {
                        info.kids.add(hex(d, body + 8, 16));
                    }
                    break;
                case "pssh":
                    pssh(d, body, end, info);
                    break;
                default:
                    break;
            }
            p = end;
        }
    }

    private static void pssh(byte[] d, int body, int end, InitInfo info) {
        if (body + 20 > end) {
            return;
        }
        int version = d[body] & 0xFF;
        String system = hex(d, body + 4, 16);
        info.systems.add(system);
        if (version >= 1 && system.equals(COMMON_SYSTEM) && body + 24 <= end) {
            long count = u32(d, body + 20);
            int p = body + 24;
            for (long i = 0; i < count && p + 16 <= end; i++) {
                info.kids.add(hex(d, p, 16));
                p += 16;
            }
        }
    }

    /** The license request body: {"kids":[base64url, no padding],"type":"temporary"}. */
    public static String requestBody(Collection<String> kids) {
        JSONArray a = new JSONArray();
        for (String k : kids) {
            a.put(Base64.getUrlEncoder().withoutPadding().encodeToString(fromHex(k)));
        }
        JSONObject o = new JSONObject();
        try {
            o.put("kids", a);
            o.put("type", "temporary");
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o.toString();
    }

    /**
     * The keys of a JWK set ({"keys":[{"kty":"oct","kid":...,"k":...}]}) by
     * KID, lowercase hex. With {@code asked} non-empty only those KIDs are
     * taken (a key for a KID nobody asked for is no answer); empty takes
     * every key. kid and k are base64url (padding tolerated) or 32 hex.
     *
     * @return the keys, empty when the body is no JWK set
     */
    public static Map<String, byte[]> parseJwkSet(String json, Collection<String> asked) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        JSONObject o;
        try {
            o = new JSONObject(json.trim());
        } catch (JSONException e) {
            return out;
        }
        JSONArray keys = o.optJSONArray("keys");
        if (keys == null) {
            return out;
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String a : asked) {
            wanted.add(a.toLowerCase(Locale.ROOT));
        }
        for (int i = 0; i < keys.length() && i < 256; i++) {
            JSONObject k = keys.optJSONObject(i);
            if (k == null) {
                continue;
            }
            String kty = k.optString("kty", "oct");
            if (!kty.isEmpty() && !"oct".equals(kty)) {
                continue;
            }
            byte[] kid = value16(k.optString("kid", null));
            byte[] key = value16(k.optString("k", null));
            if (kid == null || key == null) {
                continue;
            }
            String hex = hex(kid, 0, 16);
            if (!wanted.isEmpty() && !wanted.contains(hex)) {
                continue;
            }
            out.put(hex, key);
        }
        return out;
    }

    /** 16 bytes from base64url or base64 (padding tolerated) or 32 hex digits; null otherwise. */
    @Nullable
    static byte[] value16(@Nullable String v) {
        if (v == null) {
            return null;
        }
        String s = v.trim();
        if (s.matches("[0-9a-fA-F]{32}")) {
            return fromHex(s);
        }
        String b = s.replace('+', '-').replace('/', '_');
        while (b.endsWith("=")) {
            b = b.substring(0, b.length() - 1);
        }
        try {
            byte[] out = Base64.getUrlDecoder().decode(b);
            return out.length == 16 ? out : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The bytes of a data: URI (RFC 2397: base64 or percent-encoded), or null
     * when it is none. At most {@link #MAX_ANSWER_BYTES}.
     */
    @Nullable
    public static byte[] dataUri(@Nullable String uri) {
        if (uri == null || !uri.regionMatches(true, 0, "data:", 0, 5)) {
            return null;
        }
        int comma = uri.indexOf(',');
        if (comma < 0) {
            return null;
        }
        String meta = uri.substring(5, comma).toLowerCase(Locale.ROOT);
        String payload = uri.substring(comma + 1);
        if (payload.length() > MAX_ANSWER_BYTES * 2) {
            return null;
        }
        try {
            if (meta.endsWith(";base64")) {
                String b = payload.trim().replace('-', '+').replace('_', '/');
                while (b.length() % 4 != 0) {
                    b += "=";
                }
                return Base64.getMimeDecoder().decode(b);
            }
            return percentDecode(payload);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] percentDecode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(b, 0, b.length);
            }
        }
        return out.toByteArray();
    }

    /**
     * The key material a ClearKey key URI's bytes hold: a 16-byte raw key
     * (under {@code ""}), or a JWK set's keys by KID.
     */
    public static Map<String, byte[]> keysFrom(byte[] bytes, Collection<String> asked) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (bytes.length == 16) {
            out.put("", bytes.clone());
            return out;
        }
        String text = new String(bytes, StandardCharsets.UTF_8).trim();
        if (text.startsWith("{")) {
            return parseJwkSet(text, asked);
        }
        byte[] one = value16(text);
        if (one != null) {
            out.put("", one);
        }
        return out;
    }

    static String hex(byte[] d, int off, int len) {
        StringBuilder sb = new StringBuilder(len * 2);
        for (int i = off; i < off + len; i++) {
            sb.append(Character.forDigit((d[i] >> 4) & 0xF, 16)).append(Character.forDigit(d[i] & 0xF, 16));
        }
        return sb.toString();
    }

    static byte[] fromHex(String h) {
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static long u32(byte[] d, int p) {
        return ((d[p] & 0xFFL) << 24) | ((d[p + 1] & 0xFFL) << 16) | ((d[p + 2] & 0xFFL) << 8) | (d[p + 3] & 0xFFL);
    }

    /** The KIDs to ask for: the stated ones then the init's, once each. */
    public static List<String> union(Collection<String> a, Collection<String> b) {
        Set<String> s = new LinkedHashSet<>(a);
        s.addAll(b);
        return new ArrayList<>(s);
    }
}
