package com.solarized.firedown.leakcheck;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.solarized.firedown.geckoview.HiddenPlayerSessions;

/**
 * Debug builds: the hidden-player leak check. {@code am broadcast -n
 * com.solarized.firedown/.leakcheck.HiddenPlayersLeakCheck} logs the pages open now and
 * the pool's counts (open, opened, closed, leases, queued).
 */
public class HiddenPlayersLeakCheck extends BroadcastReceiver {
    public static volatile HiddenPlayerSessions sPlayers;

    @Override
    public void onReceive(Context context, Intent intent) {
        HiddenPlayerSessions p = sPlayers;
        if (p == null) { Log.i("HiddenPlayers", "LEAKCHECK no pool yet"); return; }
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            long[] c = p.pool().counts();
            Log.i("HiddenPlayers", "LEAKCHECK pages=" + p.openCount() + " open=" + c[0] + " opened=" + c[1]
                    + " closed=" + c[2] + " leases=" + c[3] + " queued=" + c[4]);
        });
    }
}
