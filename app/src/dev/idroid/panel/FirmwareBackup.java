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

    /** What there was no room to copy in the last run. */
    static volatile int skipped;

    /** Copies every downloaded member not yet backed up (same name and size). Never throws; returns how many. */
    static int run(Context c, BooleanSupplier stop) {
        if (android.os.Build.VERSION.SDK_INT < 29) return 0;  // MediaStore.Downloads: Android 10
        SharedPreferences done = c.getSharedPreferences("firmware-backup", Context.MODE_PRIVATE);
        discardUnfinished(c, done);
        skipped = 0;
        if (!enabled(c)) return 0;
        Device device = Device.current(c);
        int copied = 0;
        for (String member : device.members) {
            if (stop.getAsBoolean()) break;
            File src = FirmwareDownload.file(c, member);
            if (!src.isFile()) continue;
            String name = src.getName();
            if (done.getLong(name, -1) == src.length() && exists(c, done.getString("uri:" + name, null))) continue;
            String there = published(c, done, key(src));
            if (there != null) {
                done.edit().putLong(name, src.length()).putString("uri:" + name, there).apply();
                continue;
            }
            long free = c.getFilesDir().getUsableSpace();
            if (!SpaceCheck.fits(free, src.length(), Setup.storageNeededLocal(c))) {
                Log.w(TAG, "firmware backup: skipped " + name + ", free space would fall below what the install needs");
                skipped++;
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

    /**
     * The sizes on the storage of the members that are compressed in the archive (Device.sizes are the archive's),
     * as tools/fwprep/install.go has them; the others are stored, the same size in both.
     */
    private static long diskSize(String name, long inArchive) {
        switch (name) {
            case "DeviceTree.d27ap.im4p": return 51568;
            case "DeviceTree.n207sap.im4p": return 39613;
            case "DeviceTree.j313ap.im4p": return 43208;
            case "DeviceTree.j310ap.im4p": return 40079;
            case "DeviceTree.j490ap.im4p": return 48817;
            case "141-08824-252.dmg": return 16777216;
            case "141-12233-179.dmg": return 54525952;
            default: return inArchive;
        }
    }

    /**
     * Copies the members back from a folder the user picked (Download/aindroid/firmware): a reinstalled app
     * owns none of its earlier copies, so it reads them only through that pick. Only a file of exactly the
     * member's size is taken. Returns how many of the members are now there.
     */
    static int restore(Context c, Uri tree, BooleanSupplier stop) {
        Device device = Device.current(c);
        ContentResolver files = c.getContentResolver();
        java.util.Map<String, java.util.List<Uri>> found = new java.util.HashMap<>();
        java.util.Map<Uri, Long> sizes = new java.util.HashMap<>(), times = new java.util.HashMap<>();
        try (android.database.Cursor q = files.query(android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree,
                android.provider.DocumentsContract.getTreeDocumentId(tree)), new String[] {
                android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_SIZE,
                android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
            while (q != null && q.moveToNext()) {
                Uri u = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, q.getString(0));
                // A second copy of a name is stored as "name (1).ext".
                found.computeIfAbsent(q.getString(1).replaceFirst(" \\(\\d+\\)", ""), k -> new java.util.ArrayList<>()).add(u);
                sizes.put(u, q.getLong(2));
                times.put(u, q.getColumnCount() > 3 ? q.getLong(3) : 0);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "firmware restore: cannot list the folder", e);
            return 0;
        }
        SharedPreferences done = c.getSharedPreferences("firmware-backup", Context.MODE_PRIVATE);
        java.util.Set<String> damaged = done.getStringSet(DAMAGED, java.util.Collections.emptySet());
        int there = 0;
        for (int i = 0; i < device.members.length; i++) {
            if (stop.getAsBoolean()) break;
            File to = FirmwareDownload.file(c, device.members[i]);
            if (to.isFile()) {
                there++;
                continue;
            }
            long size = diskSize(to.getName(), device.sizes[i]);
            Uri from = null;
            for (Uri u : found.getOrDefault(to.getName(), java.util.Collections.emptyList()))
                if (sizes.get(u) == size && !damaged.contains(times.get(u) + " " + u)) from = u;
            if (from == null) continue;
            File dir = to.getParentFile(), part = new File(to.getPath() + ".restore");
            if (!dir.isDirectory() && !dir.mkdirs()) break;
            part.delete();  // one left by an earlier try
            if (dir.getUsableSpace() < size) {
                Log.w(TAG, "firmware restore: no room for " + to.getName());
                continue;
            }
            boolean whole = false;
            try (InputStream in = files.openInputStream(from); OutputStream out = new java.io.FileOutputStream(part)) {
                if (in == null) throw new IOException("no stream");
                byte[] buf = new byte[1 << 20];
                int n = 0;
                long left = size;  // the folder's app may send more than the size it told
                while (!stop.getAsBoolean() && (n = in.read(buf)) > 0 && (left -= n) >= 0) out.write(buf, 0, n);
                whole = n <= 0;
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "firmware restore: " + to.getName(), e);
            }
            if (whole && part.length() == size && part.renameTo(to)) {
                there++;
                // What an earlier download left of it is not needed any more.
                for (String left : new String[] {".part", ".part.chunks", ".part.chunks.new", ".part.inflated"})
                    new File(to.getPath() + left).delete();
                // It is in the backup already: run() must not copy it there a second time.
                done.edit().putLong(to.getName(), size).putString("uri:" + to.getName(), from.toString()).apply();
            } else part.delete();
        }
        Log.i(TAG, "firmware restore: " + there + " of " + device.members.length + " members there");
        return there;
    }

    static final String UNFINISHED = "unfinished";

    /**
     * Removes the copy under way when the app's process was ended: gigabytes no app shows, which Android itself would keep
     * for a week. Only while it is still pending: a complete one stays.
     */
    static void discardUnfinished(Context c, SharedPreferences of) {
        String left = of.getString(UNFINISHED, null);
        if (left == null) return;
        try {
            if (c.getContentResolver().delete(Uri.parse(left), MediaStore.MediaColumns.IS_PENDING + " = 1", null) > 0)
                Log.i(TAG, "removed an unfinished copy of an earlier run");
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot remove an unfinished copy", e);
        }
        of.edit().remove(UNFINISHED).apply();
    }

    private static String key(File src) { return src.getPath() + " " + src.length() + " " + src.lastModified(); }

    /** The copy `item` of the file `key` stands for (its name, size and time) is under way. */
    static void begun(SharedPreferences of, String key, Uri item) {
        of.edit().putString(UNFINISHED, item.toString()).putString("last", item.toString()).putString("last of", key).commit();
    }

    /** The last copy made, when it is a complete one of this file: the process was ended before it could be noted as done. */
    static String published(Context c, SharedPreferences of, String key) {
        String last = of.getString("last", null);
        if (last == null || !key.equals(of.getString("last of", null))) return null;
        try (android.database.Cursor q = c.getContentResolver().query(Uri.parse(last),
                new String[] {MediaStore.MediaColumns.IS_PENDING}, null, null, null)) {
            return q != null && q.moveToFirst() && q.getInt(0) == 0 ? last : null;
        } catch (RuntimeException e) {
            return null;
        }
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
            begun(c.getSharedPreferences("firmware-backup", Context.MODE_PRIVATE), key(src), made);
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
            if (files.update(made, finished, null, null) != 1) throw new IOException("not published");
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

    private static final String DAMAGED = "damaged";

    /**
     * The install found this member damaged: its copy in Download is no good either, and a new one is made. A copy of the
     * app's own is removed; one that came from the user's folder stays theirs, but is not restored again
     * until the file there is another one.
     */
    static void forget(Context c, String member) {
        String name = member.substring(member.lastIndexOf('/') + 1);
        SharedPreferences done = c.getSharedPreferences("firmware-backup", Context.MODE_PRIVATE);
        String uri = done.getString("uri:" + name, null);
        SharedPreferences.Editor to = done.edit().remove(name).remove("uri:" + name);
        if (uri != null && MediaStore.AUTHORITY.equals(Uri.parse(uri).getAuthority())) {
            try {
                c.getContentResolver().delete(Uri.parse(uri), null, null);
            } catch (RuntimeException e) {
                Log.w(TAG, "firmware backup: cannot remove the damaged copy: " + e);
            }
        } else if (uri != null) {
            java.util.Set<String> damaged = new java.util.HashSet<>(done.getStringSet(DAMAGED, java.util.Collections.emptySet()));
            damaged.add(changed(c, Uri.parse(uri)) + " " + uri);
            to.putStringSet(DAMAGED, damaged);
        }
        to.apply();
    }

    /** When the document was last changed; 0 where that is not told. */
    private static long changed(Context c, Uri document) {
        try (android.database.Cursor q = c.getContentResolver().query(document, new String[] {
                android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
            return q != null && q.moveToFirst() ? q.getLong(0) : 0;
        } catch (RuntimeException e) {
            return 0;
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
