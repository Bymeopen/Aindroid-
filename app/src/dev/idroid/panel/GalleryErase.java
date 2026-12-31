// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.LocalSocket;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Has iOS move the photos and videos that GallerySync copied to its Recently Deleted, where they stay for 30 days. iOS's own
 * Camera and Photos do it while they are open (guest/gallery): a file taken from under the library would leave it broken.
 * A photo is named to them only after its copy in Android's gallery was read back and is the same to the byte.
 */
final class GalleryErase {
    static final String ENABLED = "gallery_erase";
    /** In the system's folder: those iOS was done with, one a line. A photo the user takes back from there stays. */
    static final String STATE = "gallery-erased";
    /** What the guest answers. */
    static final int KEPT = 0, DELETED = 1, REFUSED = 2;
    /** So long a new photo stays to be looked at in iOS. */
    static final long LEFT_MS = 60_000;
    private static final long PERIOD_MS = 3000;
    private static final String TAG = "iDroid";
    /** For this run of the app: iOS refused, or keeps the one. */
    private static final Set<String> kept = new HashSet<>();
    private static boolean refused;
    /** Settings switch, on by default: iOS's Camera zooms to 10x where an iPhone 14 stops at 5x (guest/gallery/Zoom.m). */
    static final String FAR_ZOOM = "camera_far_zoom";
    private static volatile boolean named;
    /** iOS's Camera has its limit raised. */
    static volatile boolean far;
    /** How often in a row Camera was gone within ten seconds of it. The third time the switch is turned off. */
    private static final String FAR_ZOOM_LOST = "camera_far_zoom_lost";
    private static final int LOST = 3;

    /** What the guest says to a request without a photo. */
    private static String ask(OutputStream out, DataInputStream in, int what) throws IOException {
        out.write(what);
        in.readUnsignedByte();
        byte[] text = new byte[in.readUnsignedByte() | in.readUnsignedByte() << 8];
        in.readFully(text);
        return new String(text, StandardCharsets.UTF_8);
    }

    private GalleryErase() {}

    /** A photo's name, size and time: another photo may get the same name later. */
    static String line(String name, long size, long time) { return name + " " + size + " " + time; }

    /** The newest to be deleted, by its name in DCIM, or null. `copied`: what GalleryScan is done with; there: the sizes of Android's. */
    static String next(File home, List<String> copied, Set<String> over, Set<Long> there, long now) {
        File root = new File(home, "root"), dcim = new File(home, GalleryScan.DCIM);
        String best = null;
        long newest = 0;
        for (String name : copied) {
            File f = new File(dcim, name);
            long size = f.length(), time = f.lastModified();
            if (size == 0 || time <= newest || now - time < LEFT_MS || !there.contains(size) || over.contains(line(name, size, time))
                    || !GuestFile.plain(root, f)) continue;
            best = name;
            newest = time;
        }
        return best;
    }

    /** The sizes of what is in Android's gallery of ours. */
    private static Set<Long> sizes(Context c) {
        Set<Long> all = new HashSet<>();
        for (Uri of : new Uri[] {MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI})
            try (Cursor q = c.getContentResolver().query(of, new String[] {MediaStore.MediaColumns.SIZE},
                    MediaStore.MediaColumns.RELATIVE_PATH + " = ? AND " + MediaStore.MediaColumns.IS_PENDING + " = 0", new String[] {GallerySync.ALBUM + "/"}, null)) {
                while (q != null && q.moveToNext()) all.add(q.getLong(0));
            }
        return all;
    }

    static byte[] request(String name) {
        byte[] path = ("DCIM/" + name).getBytes(StandardCharsets.UTF_8), all = new byte[path.length + 3];
        all[0] = 1;
        all[1] = (byte) path.length;
        all[2] = (byte) (path.length >> 8);
        System.arraycopy(path, 0, all, 3, path.length);
        return all;
    }

    static boolean same(InputStream a, InputStream b) throws IOException {
        byte[] p = new byte[1 << 17], q = new byte[1 << 17];
        for (;;) {
            int n = fill(a, p), m = fill(b, q);
            if (n != m) return false;
            for (int i = 0; i < n; i++) if (p[i] != q[i]) return false;
            if (n < p.length) return true;
        }
    }

    private static int fill(InputStream in, byte[] to) throws IOException {
        int n = 0;
        for (int got; n < to.length && (got = in.read(to, n, to.length - n)) > 0; ) n += got;
        return n;
    }

    /** Whether Android's gallery has this very file, whole. */
    private static boolean copied(Context c, File root, File f) {
        Uri all = GalleryScan.movie(f.getName()) ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        try (Cursor q = c.getContentResolver().query(all, new String[] {MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.SIZE + " = ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " = ? AND " + MediaStore.MediaColumns.IS_PENDING + " = 0",
                new String[] {String.valueOf(f.length()), GallerySync.ALBUM + "/"}, null)) {
            while (q != null && q.moveToNext()) {
                try (InputStream there = c.getContentResolver().openInputStream(ContentUris.withAppendedId(all, q.getLong(0)));
                     InputStream here = GuestFile.open(root, f)) {
                    if (there != null && same(there, here)) return true;
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "gallery: the copy of " + f.getName() + " cannot be checked", e);
        }
        return false;
    }

    private static List<String> lines(File f) throws IOException {
        return f.isFile() ? Files.readAllLines(f.toPath(), StandardCharsets.UTF_8) : java.util.Collections.emptyList();
    }

    /** For as long as iOS's Camera or Photos is connected. pause: how long to wait after each, in ms; below 0, none is deleted now. */
    static void serve(Context c, LocalSocket socket, LongSupplier pause) throws IOException {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        OutputStream out = socket.getOutputStream();
        DataInputStream in = new DataInputStream(new LocalSocketInput(socket.getInputStream()));
        socket.setSoTimeout(90_000);  // iOS may ask the user first
        android.content.SharedPreferences prefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
        long raised = 0;
        if (prefs.getBoolean(FAR_ZOOM, true)) {
            int lost = prefs.getInt(FAR_ZOOM_LOST, 0);
            if (lost >= LOST) {
                prefs.edit().putBoolean(FAR_ZOOM, false).remove(FAR_ZOOM_LOST).apply();
                Log.w(TAG, "camera zoom: Camera closed soon after it " + lost + " times, left at iOS's own from now on");
            } else {
                prefs.edit().putInt(FAR_ZOOM_LOST, lost + 1).apply();  // before it: Camera may go at once
                String what = ask(out, in, 3);
                if (what.isEmpty()) prefs.edit().putInt(FAR_ZOOM_LOST, lost).apply();  // Photos has none, or Camera has it already
                else {
                    Log.i(TAG, "camera zoom: raised " + what);
                    far = true;
                    raised = SystemClock.elapsedRealtime();
                }
            }
        }
        if (!named) {
            String[] names = ask(out, in, 2).split("\n");
            named = names.length > 1;  // Photos has none
            if (named) for (String name : names) Log.i(TAG, "camera zoom: " + name);
        }
        boolean told = false;
        long wait = PERIOD_MS;
        for (long heard = SystemClock.elapsedRealtime(); ; SystemClock.sleep(wait)) {
            wait = PERIOD_MS;
            if (SystemClock.elapsedRealtime() - heard > (raised != 0 ? 10_000 : 15_000)) {
                out.write(0);  // fails once Camera is gone
                heard = SystemClock.elapsedRealtime();
                if (raised != 0) prefs.edit().remove(FAR_ZOOM_LOST).apply();
                raised = 0;
            }
            Device device = Device.current(c);
            if (!device.ios() || pause.getAsLong() < 0 || !prefs.getBoolean(GallerySync.ENABLED, true) || !prefs.getBoolean(ENABLED, true)) continue;
            File home = device.home(c), root = new File(home, "root"), state = new File(home, STATE);
            synchronized (GalleryErase.class) {
                if (refused) continue;
                Set<String> over = new HashSet<>(lines(state));
                over.addAll(kept);
                List<String> copied = lines(new File(home, GalleryScan.STATE));
                Set<Long> there = sizes(c);
                String name = next(home, copied, over, there, System.currentTimeMillis());
                if (!told) Log.i(TAG, "gallery: iOS is asked to delete what is copied; " + copied.size() + " of its photos and videos looked at, " + there.size()
                        + " sizes in Android's, " + over.size() + " done with, first " + name);
                told = true;
                if (name == null) continue;
                wait = Math.max(300, pause.getAsLong());
                File f = new File(new File(home, GalleryScan.DCIM), name);
                String line = line(name, f.length(), f.lastModified());
                if (!copied(c, root, f)) {
                    kept.add(line);
                    Log.i(TAG, "gallery: " + name + " stays in iOS, Android has no copy of it");
                    continue;
                }
                if (!line.equals(line(name, f.length(), f.lastModified()))) continue;
                out.write(request(name));
                heard = SystemClock.elapsedRealtime();
                int what = in.readUnsignedByte(), length = in.readUnsignedByte() | in.readUnsignedByte() << 8;
                byte[] why = new byte[length];
                in.readFully(why);
                Log.i(TAG, "gallery: " + name + (what == DELETED ? " deleted in iOS: " : " stays in iOS: ") + new String(why, StandardCharsets.UTF_8));
                if (what == DELETED)
                    Files.write(state.toPath(), (line + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                else kept.add(line);
                refused = what == REFUSED;
            }
        }
    }
}
