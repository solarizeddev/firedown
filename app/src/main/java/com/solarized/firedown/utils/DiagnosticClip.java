package com.solarized.firedown.utils;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.solarized.firedown.App;
import com.solarized.firedown.BuildConfig;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.regex.Pattern;

/**
 * DIAGNOSTIC builds only: copies this process's recent YouTube/SABR log lines
 * to the clipboard when a download fails, so a tester without adb can paste
 * them. Never in a published build (BuildConfig.DIAGNOSTIC is false there).
 */
public final class DiagnosticClip {

    private static final Pattern KEEP = Pattern.compile(
            "Sabr|PoToken|GeckoInspect|BrowserDownload|STREAM_REFUSED|HTTP [45]\\d\\d"
            + "|\\[(Process|Solver|TVSession|Cipher|WEB|Player|PlayerToken|Session|Transform|Cache|Init|Intercept|Facade|Auth|BG-robots|Port|Replace)\\]");
    private static final int MAX_LINES = 600;

    private DiagnosticClip() {}

    public static void capture(String reason) {
        if (!BuildConfig.DIAGNOSTIC) return;
        new Thread(() -> {
            StringBuilder out = new StringBuilder("Firedown diagnostic: ").append(reason)
                    .append(" (").append(BuildConfig.VERSION_NAME).append(")\n");
            ArrayDeque<String> lines = new ArrayDeque<>();
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-v", "time", "-t", "6000"});
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (!KEEP.matcher(line).find()) continue;
                        if (line.length() > 400) line = line.substring(0, 400) + "…";
                        lines.addLast(line);
                        if (lines.size() > MAX_LINES) lines.removeFirst();
                    }
                }
            } catch (Exception e) {
                out.append("logcat failed: ").append(e).append('\n');
            }
            for (String l : lines) out.append(l).append('\n');
            String text = out.toString();
            new Handler(Looper.getMainLooper()).post(() -> {
                Context c = App.getAppContext();
                ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Firedown diagnostic", text));
                Toast.makeText(c, "Diagnostic log copied (" + lines.size() + " lines)", Toast.LENGTH_LONG).show();
            });
        }, "DiagnosticClip").start();
    }
}
