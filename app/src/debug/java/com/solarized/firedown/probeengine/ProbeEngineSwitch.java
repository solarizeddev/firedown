package com.solarized.firedown.probeengine;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.solarized.firedown.media.MediaEngine;
import com.solarized.firedown.media.MetadataReaders;

/**
 * Debug builds: which engine reads and writes media (the probe AND the downloads, {@link MediaEngine}).
 * {@code am broadcast -n com.solarized.firedown/.probeengine.ProbeEngineSwitch --es probe X}
 * with X = {@code java}, {@code ffmpeg}, {@code shadow} (FFmpeg answers, the Java
 * probe reads the same input after it and {@code ProbeShadow} logs what differs;
 * every probe's requests are made twice) or {@code off} (shadow off); with
 * {@code dump}, or no extra, it logs the engine and the shadow counts. Lasts until
 * the process ends.
 */
public class ProbeEngineSwitch extends BroadcastReceiver {
    private static final String TAG = "ProbeShadow";

    @Override
    public void onReceive(Context context, Intent intent) {
        String probe = intent.getStringExtra("probe");
        if ("java".equals(probe)) {
            MediaEngine.JAVA = true;
        } else if ("ffmpeg".equals(probe)) {
            MediaEngine.JAVA = false;
        } else if ("shadow".equals(probe)) {
            MetadataReaders.SHADOW = true;
        } else if ("off".equals(probe)) {
            MetadataReaders.SHADOW = false;
        }
        String now = (MediaEngine.JAVA ? "java" : "ffmpeg") + (MetadataReaders.SHADOW ? " shadow" : "");
        String counts = MetadataReaders.summary();
        Log.i(TAG, "probe: " + now + " | " + counts);
        setResultData(now + " | " + counts);
    }
}
