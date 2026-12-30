// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How iOS's photo library keeps a photo that was deleted, for the log: the names of the columns and triggers that have to do
 * with it, and nothing of what is in them. Read from a copy; the library itself is not touched.
 */
final class PhotoLibrary {
    private static final String FILE = "root/private/var/mobile/Media/PhotoData/Photos.sqlite";
    private static final Pattern FUNCTION = Pattern.compile("\\b(NSCoreData\\w+|[A-Za-z_]*[pP]hoto\\w*)\\s*\\(");
    private static boolean told;

    private PhotoLibrary() {}

    /** Once in the app's life. */
    static synchronized void tell(Context context, File home) {
        File from = new File(home, FILE);
        if (told || !from.isFile() || from.length() > 200L << 20) return;
        told = true;
        File copy = new File(context.getCacheDir(), "photo-library.sqlite");
        try {
            try (InputStream in = GuestFile.open(new File(home, "root"), from); OutputStream out = new FileOutputStream(copy)) {
                byte[] buf = new byte[1 << 17];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(copy.getPath(), null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS)) {
                StringBuilder columns = new StringBuilder(), triggers = new StringBuilder();
                try (Cursor c = db.rawQuery("PRAGMA table_info(ZASSET)", null)) {
                    while (c.moveToNext()) if (c.getString(1).matches("Z_(PK|ENT|OPT)|.*(TRASH|DELET|DIRECTORY|FILENAME|SAVEDASSETTYPE|COMPLETE|HIDDEN).*"))
                        columns.append(' ').append(c.getString(1)).append(':').append(c.getString(2));
                }
                TreeSet<String> functions = new TreeSet<>();
                try (Cursor c = db.rawQuery("SELECT name, sql FROM sqlite_master WHERE type = 'trigger' AND tbl_name = 'ZASSET'", null)) {
                    while (c.moveToNext()) {
                        triggers.append(' ').append(c.getString(0));
                        Matcher m = FUNCTION.matcher(String.valueOf(c.getString(1)));
                        while (m.find()) functions.add(m.group(1));
                    }
                }
                Log.i("iDroid", "photo library: version " + db.getVersion() + ", columns" + columns);
                Log.i("iDroid", "photo library: triggers" + (triggers.length() == 0 ? " none" : triggers) + "; functions " + functions);
            }
        } catch (java.io.IOException | RuntimeException e) {
            Log.w("iDroid", "photo library: its form cannot be read", e);
        } finally {
            SQLiteDatabase.deleteDatabase(copy);
        }
    }
}
