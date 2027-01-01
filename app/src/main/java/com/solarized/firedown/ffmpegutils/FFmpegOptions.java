package com.solarized.firedown.ffmpegutils;

import android.text.TextUtils;
import android.util.Log;

import com.google.common.base.Joiner;
import com.solarized.firedown.BuildConfig;
import com.solarized.firedown.utils.BrowserHeaders;
import com.solarized.firedown.utils.CredentialHeaders;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The option dictionary FFmpeg's readers and downloader are opened with: the request's headers. */
public final class FFmpegOptions {

    private static final String TAG = "FFmpegOptions";

    private static final String DICT_HEADERS = "headers";

    private static final String SEPARATOR = "\r\n";

    private static final Comparator<String> KEY_SIZE = (s, t) -> Integer.compare(s.length(), t.length());

    private FFmpegOptions() {
    }

    public static Map<String, String> build(Map<String, String> headers) {
        return build(headers, null);
    }

    /** @param url the capture's own URL, the only host its Authorization goes
     *             to (CredentialHeaders.bind); null leaves the headers alone */
    public static Map<String, String> build(Map<String, String> headers, String url) {
        if (headers == null) {
            headers = new HashMap<>();
        }
        if (!headers.containsKey(BrowserHeaders.USER_AGENT)) {
            headers.put(BrowserHeaders.USER_AGENT, BrowserHeaders.getDefaultUserAgentString());
        }
        Map<String, String> dict = new HashMap<>();
        dict.put(DICT_HEADERS, headersString(CredentialHeaders.bind(headers, url)));
        return dict;
    }

    private static String headersString(Map<String, String> map) {
        List<String> lines = new ArrayList<>();
        for (String key : map.keySet()) {
            String value = map.get(key);
            if (value != null) {
                value = value.replaceAll(SEPARATOR, "");
            }
            if (!TextUtils.isEmpty(key) && !TextUtils.isEmpty(value)) {
                lines.add(key.trim() + "=" + value.trim());
            }
        }
        lines.sort(KEY_SIZE);
        String headers = Joiner.on(SEPARATOR).join(lines);
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "headers: " + headers.length() + " chars, " + lines.size() + " lines");
        }
        return headers.trim();
    }
}
