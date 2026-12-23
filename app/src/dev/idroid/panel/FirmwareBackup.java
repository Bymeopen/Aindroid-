// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.BooleanSupplier;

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
    static int run(Context c, BooleanSupplier stop) {
        if (!enabled(c)) return 0;
        SharedPreferences done = c.getSharedPreferences("firmware-backup", Context.MODE_PRIVATE);
        Device device = Device.current(c);
        int copied = 0;
        for (String member : device.members) {
            if (stop.getAsBoolean()) break;
            File src = FirmwareDownload.file(c, member);
            if (!src.isFile()) continue;
            String name = src.getName();
            if (done.getLong(name, -1) == src.length() && exists(c, done.getString("uri:" + name, null))) continue;
            long free = c.getFilesDir().getUsableSpace();
            if (!SpaceCheck.fits(free, src.length(), device.storageNeeded)) {
                Log.w(TAG, "firmware backup: skipped " + name + ", free space would fall below what the install needs");
                continue;
            }
            Log.i(TAG, "firmware backup: copying " + name + " (" + (src.length() >> 20) + " MB)");
            String uri = copyOne(c, src, name, stop);
            if (uri != null) {
                done.edit().putLong(name, src.length()).putString("uri:" + name, uri).apply();
                copied++;
                Log.i(TAG, "firmware backup: " + name + " saved in Download/" + SUBDIR);
            } else {
                Log.w(TAG, "firmware backup: " + name + (stop.getAsBoolean() ? " stopped" : " failed"));
            }
        }
        return copied;
    }

    /** Hidden from other apps until complete (IS_PENDING); a copy that fails or is stopped is removed again. */
    private static String copyOne(Context c, File src, String name, BooleanSupplier stop) {
        ContentResolver files = c.getContentResolver();
        Uri made = null;
        boolean complete = false;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            made = files.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (made == null) return null;
            try (OutputStream out = files.openOutputStream(made); InputStream in = new FileInputStream(src)) {
                if (out == null) return null;
                byte[] buf = new byte[1 << 20];
                for (int n; (n = in.read(buf)) > 0; ) {
                    if (stop.getAsBoolean()) return null;
                    out.write(buf, 0, n);
                }
            }
            ContentValues finished = new ContentValues();
            finished.put(MediaStore.MediaColumns.IS_PENDING, 0);
            files.update(made, finished, null, null);
            complete = true;
            return made.toString();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "firmware backup: " + e);
            return null;
        } finally {
            if (made != null && !complete) {
                try {
                    files.delete(made, null, null);
                } catch (RuntimeException e) {
                    Log.w(TAG, "firmware backup: cannot remove the incomplete copy: " + e);
                }
            }
        }
    }

    /** Whether the copy made before is still there: the user may have deleted it. */
    private static boolean exists(Context c, String uri) {
        if (uri == null) return false;
        try (android.os.ParcelFileDescriptor f = c.getContentResolver().openFileDescriptor(Uri.parse(uri), "r")) {
            return f != null;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
