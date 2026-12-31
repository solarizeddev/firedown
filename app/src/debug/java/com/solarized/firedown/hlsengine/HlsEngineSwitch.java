package com.solarized.firedown.hlsengine;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.solarized.firedown.manager.JavaHlsStrategy;

/**
 * Debug builds: picks which engine the next HLS and track-pair downloads use, so
 * one build can download the same stream both ways for a comparison.
 * {@code am broadcast -n com.solarized.firedown/.hlsengine.HlsEngineSwitch --es engine ffmpeg}
 * (or {@code java}); with no extra it only logs the engine in use. Lasts until the
 * process ends; a new process starts on the Java path again.
 */
public class HlsEngineSwitch extends BroadcastReceiver {
    private static final String TAG = "HlsEngine";

    @Override
    public void onReceive(Context context, Intent intent) {
        String engine = intent.getStringExtra("engine");
        if ("ffmpeg".equals(engine)) {
            JavaHlsStrategy.ENABLED = false;
        } else if ("java".equals(engine)) {
            JavaHlsStrategy.ENABLED = true;
        }
        String now = JavaHlsStrategy.ENABLED ? "java" : "ffmpeg";
        Log.i(TAG, "HLS engine: " + now);
        setResultData(now);
    }
}
