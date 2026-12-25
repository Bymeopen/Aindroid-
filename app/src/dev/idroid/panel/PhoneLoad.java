// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Build;
import java.util.Locale;

/** For the log. */
final class PhoneLoad {
    private PhoneLoad() {}

    /** How hard the phone is at it: what else explains that everything is slow. */
    static String now(Context c) {
        try {
            android.os.PowerManager p = c.getSystemService(android.os.PowerManager.class);
            android.content.Intent b = c.registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            android.app.ActivityManager.MemoryInfo m = new android.app.ActivityManager.MemoryInfo();
            c.getSystemService(android.app.ActivityManager.class).getMemoryInfo(m);
            return "thermal status " + (Build.VERSION.SDK_INT >= 29 ? p.getCurrentThermalStatus() : -1)
                    + (Build.VERSION.SDK_INT >= 30 ? String.format(Locale.ROOT, ", headroom %.2f (1 = throttled)", p.getThermalHeadroom(0)) : "")
                    + ", battery " + (b == null ? "?" : b.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0) + " C"
                    + (p.isPowerSaveMode() ? ", power saving" : "") + ", memory free " + (m.availMem >> 20) + " MB";
        } catch (RuntimeException e) {
            return "load unknown (" + e + ")";
        }
    }
}
