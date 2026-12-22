// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Keeps a copy of the firmware iDroid downloaded in Download/aindroid/firmware, made right after the download
 * finishes and before the installation uses (and later removes) the files, so a reinstall needs no new download.
 * Copied only if the free space left still covers the installation.
 */
final class FirmwareBackup {
    static final String ENABLED = "firmware_backup";
    static final String SUBDIR = "aindroid/firmware";
    private static final String TAG = "iDroid";

    private FirmwareBackup() {}

    static boolean enabled(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(ENABLED, true);
    }

    /** Copies every downloaded member not yet backed up (same name and size). Never throws; returns how many. */
    static int run(Context c) {
        if (!enabled(c)) return 0;
        SharedPreferences done = c.getSharedPreferences("firmware-backup", Context.MODE_PRIVATE);
        Device device = Device.current(c);
        int copied = 0;
        for (String member : device.members) {
            File src = FirmwareDownload.file(c, member);
            if (!src.isFile()) continue;
            String name = src.getName();
            if (done.getLong(name, -1) == src.length()) continue;
            long free = c.getFilesDir().getUsableSpace();
            if (!SpaceCheck.fits(free, src.length(), device.storageNeeded)) {
                Log.w(TAG, "firmware backup: skipped " + name + ", free space would fall below what the install needs");
                continue;
            }
            Log.i(TAG, "firmware backup: copying " + name + " (" + (src.length() >> 20) + " MB)");
            if (copyOne(c, src, name)) {
                done.edit().putLong(name, src.length()).apply();
                copied++;
                Log.i(TAG, "firmware backup: " + name + " saved in Download/" + SUBDIR);
            } else {
                Log.w(TAG, "firmware backup: " + name + " failed");
            }
        }
        return copied;
    }

    private static boolean copyOne(Context c, File src, String name) {
        try (OutputStream out = AppLog.openDownload(c, SUBDIR, name, "application/octet-stream");
             InputStream in = new FileInputStream(src)) {
            if (out == null) return false;
            byte[] buf = new byte[1 << 20];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return true;
        } catch (IOException e) {
            Log.w(TAG, "firmware backup: " + e);
            return false;
        }
    }
}
