// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Copies each new photo and video of the iOS library to Android's gallery, album DCIM/aiDroid, unchanged. The
 * original stays in iOS, and a copy stays when iOS deletes the original. A look every few seconds, for the life of
 * the app's process, on a thread of its own: a long video takes a while.
 */
final class GallerySync {
    static final String ENABLED = "gallery_sync";
    private static final String TAG = "iDroid", ALBUM = "DCIM/aiDroid";
    private static final long PERIOD_MS = 3000, SPARE = 200L << 20;
    private static GallerySync instance;

    private final Context context;
    private final Handler handler;
    private File home;
    private GalleryScan scan;
    private String lastError;

    private GallerySync(Context c, Handler h) {
        context = c;
        handler = h;
    }

    static synchronized void start(Context c) {
        // Placing files in DCIM without a storage permission needs Android 10.
        if (instance != null || Build.VERSION.SDK_INT < 29) return;
        HandlerThread t = new HandlerThread("gallery-sync", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        t.start();
        instance = new GallerySync(c.getApplicationContext(), new Handler(t.getLooper()));
        instance.handler.post(() -> FirmwareBackup.discardUnfinished(instance.context, instance.copies()));
        instance.handler.post(instance::look);
    }

    private android.content.SharedPreferences copies() {
        return context.getSharedPreferences("gallery-sync", Context.MODE_PRIVATE);
    }

    private void look() {
        try {
            Device device = Device.current(context);
            if (device.ios()) {
                File now = device.home(context);
                if (!now.equals(home)) {
                    home = now;
                    scan = new GalleryScan(now);
                }
                if (context.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(ENABLED, true))
                    scan.look(System.currentTimeMillis(), this::copy);
                else scan.forget();
            }
            if (device.ios()) PhotoLibrary.tell(context, home);
            lastError = null;
        } catch (IOException | RuntimeException e) {
            if (!e.toString().equals(lastError)) Log.w(TAG, "gallery: look failed", e);
            lastError = e.toString();
        }
        handler.postDelayed(this::look, PERIOD_MS);
    }

    private boolean copy(File f) {
        String mime = SendToAndroid.mime(f.getName());
        boolean movie = GalleryScan.movie(f.getName());
        if (!mime.startsWith(movie ? "video/" : "image/")) {
            Log.w(TAG, "gallery: " + f.getName() + " left out, Android has no type for it (" + mime + ")");
            return true;
        }
        long size = f.length(), time = f.lastModified(), began = SystemClock.elapsedRealtime();
        String key = f.getPath() + " " + size + " " + time;
        if (FirmwareBackup.published(context, copies(), key) != null) return true;
        if (f.getUsableSpace() < size + SPARE) {
            Log.w(TAG, "gallery: no room to copy " + f.getName());
            return false;
        }
        ContentResolver cr = context.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, f.getName());
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, ALBUM);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);  // not shown until it is whole
        Uri item = null;
        try {
            item = cr.insert(movie ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (item == null) throw new IOException("no item");
            FirmwareBackup.begun(copies(), key, item);
            long written = 0;
            try (InputStream in = GuestFile.open(new File(home, "root"), f); OutputStream out = cr.openOutputStream(item)) {
                if (out == null) throw new IOException("no stream");
                byte[] buf = new byte[1 << 18];
                for (int n; (n = in.read(buf)) > 0; written += n) out.write(buf, 0, n);
            }
            if (written != size || f.length() != size || f.lastModified() != time) throw new IOException("changed while copied");
            ContentValues whole = new ContentValues();
            whole.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (cr.update(item, whole, null, null) != 1) throw new IOException("not published");
            if (movie && !pictures(f)) Log.w(TAG, "gallery: " + f.getName() + " has sound but no picture: iOS recorded none");
            Log.i(TAG, "gallery: " + f.getName() + ", " + (size >> 10) + " KB in "
                    + (SystemClock.elapsedRealtime() - began) + " ms");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "gallery: cannot copy " + f.getName(), e);
            if (item != null) {
                try {
                    cr.delete(item, null, null);
                } catch (RuntimeException gone) {
                    Log.w(TAG, "gallery: cannot discard a partial copy", gone);
                }
            }
            return false;
        }
    }

    /**
     * A photo iOS did not wait for, straight to the gallery: iOS has no more use for it, but the shutter was pressed. `mount`:
     * how far the camera's picture is turned against an upright phone, in degrees. Off the caller's camera threads.
     */
    static boolean rescue(Context context, byte[] jpeg, int mount) {
        if (Build.VERSION.SDK_INT < 29 || !context.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(ENABLED, true)) return false;
        ContentResolver cr = context.getContentResolver();
        File made = null;
        Uri item = null;
        try {
            made = File.createTempFile("photo", ".jpg", context.getCacheDir());
            java.nio.file.Files.write(made.toPath(), jpeg);
            try {
                android.media.ExifInterface exif = new android.media.ExifInterface(made.getPath());
                exif.setAttribute(android.media.ExifInterface.TAG_ORIENTATION, String.valueOf(
                        mount == 90 ? android.media.ExifInterface.ORIENTATION_ROTATE_90
                        : mount == 180 ? android.media.ExifInterface.ORIENTATION_ROTATE_180
                        : mount == 270 ? android.media.ExifInterface.ORIENTATION_ROTATE_270 : android.media.ExifInterface.ORIENTATION_NORMAL));
                exif.saveAttributes();
            } catch (IOException | RuntimeException e) { Log.w(TAG, "gallery: a photo kept without its orientation", e); }
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, "aiDroid_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS",
                    java.util.Locale.ROOT).format(new java.util.Date()) + ".jpg");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, ALBUM);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            item = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (item == null) throw new IOException("no item");
            try (OutputStream out = cr.openOutputStream(item)) {
                if (out == null) throw new IOException("no stream");
                java.nio.file.Files.copy(made.toPath(), out);
            }
            ContentValues whole = new ContentValues();
            whole.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (cr.update(item, whole, null, null) != 1) throw new IOException("not published");
            Log.i(TAG, "gallery: a photo iOS did not wait for, " + (made.length() >> 10) + " KB");
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "gallery: a photo iOS did not wait for is lost", e);
            if (item != null) {
                try { cr.delete(item, null, null); }
                catch (RuntimeException gone) { Log.w(TAG, "gallery: cannot discard a partial copy", gone); }
            }
            return false;
        } finally {
            if (made != null) made.delete();
        }
    }

    /** Whether a film has a picture track at all; true where that cannot be told. */
    private static boolean pictures(File f) {
        android.media.MediaExtractor e = new android.media.MediaExtractor();
        try {
            e.setDataSource(f.getPath());
            for (int i = 0; i < e.getTrackCount(); i++) {
                String mime = e.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) return true;
            }
            return e.getTrackCount() == 0;
        } catch (IOException | RuntimeException unreadable) {
            return true;
        } finally {
            e.release();
        }
    }
}
