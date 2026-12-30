package com.solarized.firedown.utils;

import androidx.annotation.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import okhttp3.HttpUrl;

/**
 * Which stored request headers carry a credential, and where they may go.
 *
 * <p>A capture's headers ({@code fileHeaders}) are the ones its MEDIA needs: a
 * parser attaches the tab's cookies for the media host when a download needs
 * the session (a Google Drive file that is not shared publicly, a Niconico
 * stream). Other requests made for the same capture reuse that header set,
 * the thumbnail above all, and a thumbnail usually lives on another host
 * (Drive's on lh3.googleusercontent.com). A credential goes only to the host
 * it was read for: the Cookie of {@code rr4---sn-….c.drive.google.com} is the
 * Google account session and must not reach any other host.
 */
public final class CredentialHeaders {

    private CredentialHeaders() {
    }

    /** {@code Cookie}, {@code Authorization} or {@code Proxy-Authorization}, any case. */
    public static boolean isCredential(@Nullable String name) {
        if (name == null) {
            return false;
        }
        String n = name.trim().toLowerCase(Locale.ROOT);
        return n.equals("cookie") || n.equals("authorization") || n.equals("proxy-authorization");
    }

    /**
     * True when both are http(s) URLs on the same host (case-insensitive).
     * Parsed the lenient way a browser does ({@link HttpUrl}: an underscore
     * host, a {@code |} or a space in the query, an IDN), so a URL the
     * browser fetched with its cookie keeps it. Anything unparseable is NOT
     * the same host, so a credential is withheld.
     */
    public static boolean sameHost(@Nullable String a, @Nullable String b) {
        String ha = host(a);
        String hb = host(b);
        return ha != null && ha.equals(hb);
    }

    /** Internal, never sent: the host FFmpeg's {@code Authorization} belongs to. */
    private static final String BOUND_TO = "X-Firedown-Authorization-Host";

    private static boolean isAuthorization(@Nullable String name) {
        return isCredential(name) && !name.trim().equalsIgnoreCase("cookie");
    }

    /**
     * The headers for one FFmpeg input, noting which host its
     * {@code Authorization} is for ({@code owner}, the URL it was captured
     * with). FFmpeg hands one header set to every request an input makes: a
     * playlist's segments, keys and stitched ads live on other hosts, and a
     * browser sends the header only where the page set it. The same map when
     * there is nothing to bind (none carried, or no owner given); an owner
     * with no host (unparseable) drops the header.
     */
    public static Map<String, String> bind(Map<String, String> headers, @Nullable String owner) {
        String host = host(owner);
        boolean carries = false;
        for (String name : headers.keySet()) carries |= isAuthorization(name);
        if (!carries || owner == null) return headers;
        Map<String, String> bound = new HashMap<>(headers);
        if (host != null) {
            bound.put(BOUND_TO, host);
        } else {
            dropAuthorization(bound);   // an owner nothing can match: to nobody
        }
        return bound;
    }

    /** Before a request to {@code url}: drops the note, and an
     *  {@code Authorization} noted for another host. */
    public static void apply(Map<String, String> headers, @Nullable String url) {
        String owner = headers.remove(BOUND_TO);
        if (owner != null && !owner.equals(host(url))) dropAuthorization(headers);
    }

    /** Removes {@code Authorization} and {@code Proxy-Authorization}. */
    public static void dropAuthorization(Map<String, String> headers) {
        headers.keySet().removeIf(CredentialHeaders::isAuthorization);
    }

    @Nullable
    private static String host(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        HttpUrl parsed = HttpUrl.parse(url);   // http(s) only; null otherwise
        if (parsed == null) {
            return null;
        }
        String host = parsed.host();
        return host.isEmpty() ? null : host.toLowerCase(Locale.ROOT);
    }
}
