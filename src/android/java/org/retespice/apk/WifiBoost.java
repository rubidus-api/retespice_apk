/* SPDX-License-Identifier: MIT */
package org.retespice.apk;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;

import org.retespice.core.diag.LogRing;

/**
 * Keeps the Wi-Fi radio awake while the guest screen is visible. Otherwise it sleeps between packets,
 * and each answer to a click or key waits for the next beacon of the access point, often 100 ms.
 * A connection works without it, so failures are only logged.
 */
final class WifiBoost {

    private static final int MODE_HIGH_PERF = 3;   /* API 12 */
    private static final int MODE_LOW_LATENCY = 4; /* API 29 */

    private WifiManager.WifiLock lock;

    void start(Context ctx, LogRing log) {
        if (lock != null || Build.VERSION.SDK_INT < 12) return;
        try {
            WifiManager wifi = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            WifiManager.WifiLock l = wifi.createWifiLock(
                    Build.VERSION.SDK_INT >= 29 ? MODE_LOW_LATENCY : MODE_HIGH_PERF, "retespice:viewer");
            l.setReferenceCounted(false);
            l.acquire();
            lock = l;
        } catch (RuntimeException refused) {
            log.append("Wi-Fi stays in power saving: " + refused);
        }
    }

    void stop() {
        WifiManager.WifiLock l = lock;
        lock = null;
        if (l != null && l.isHeld()) l.release();
    }
}
