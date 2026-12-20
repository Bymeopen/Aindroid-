// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Build;
import android.os.Process;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * The app's own log from the moment its process starts: one file per run under files/applog/, the
 * last KEEP runs kept. It records this process's logcat lines (what the app writes with Log.*)
 * after a header with the version and device. AppLogActivity shows, copies and saves it.
 */
final class AppLog {
    static final int KEEP = 10;
    /** No size limit per run; recording stops only when free storage falls below this. */
    static final long MIN_FREE = 1L << 30;
    private static volatile File current;

    private AppLog() {}

    static File dir(Context c) {
        return new File(c.getFilesDir(), "applog");
    }

    static File currentFile() {
        return current;
    }

    /** Starts recording this run. Never throws: a log that cannot start must not stop the app. */
    static void start(Context c) {
        try {
            File dir = dir(c);
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            prune(dir, KEEP - 1);
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
            File f = new File(dir, "session-" + stamp + "-" + Process.myPid() + ".log");
            current = f;
            String header = "aiDroid " + UpdateCheck.currentVersion(c) + " | " + Build.MANUFACTURER + " " + Build.MODEL
                    + " (" + Build.DEVICE + ") | Android " + Build.VERSION.RELEASE + " API " + Build.VERSION.SDK_INT
                    + " | pid " + Process.myPid() + " | started " + new Date() + "\n";
            Thread t = new Thread(() -> record(f, header), "applog");
            t.setDaemon(true);
            t.start();
        } catch (RuntimeException e) {
            // no log this run
        }
    }

    private static void record(File f, String header) {
        java.lang.Process p = null;
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8))) {
            w.write(header);
            w.flush();
            p = new ProcessBuilder("logcat", "-v", "threadtime", "--pid=" + Process.myPid())
                    .redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                long lines = 0;
                for (String line; (line = r.readLine()) != null; ) {
                    if (++lines % 1000 == 0 && f.getUsableSpace() < MIN_FREE) {
                        w.write("[log dihentikan: ruang kosong kurang dari " + (MIN_FREE >> 20) + " MB]\n");
                        w.flush();
                        break;
                    }
                    w.write(line);
                    w.write('\n');
                    w.flush();
                }
            }
        } catch (IOException e) {
            // the file keeps what was written
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** Deletes the oldest session files so that at most `keep` remain (names sort by time). */
    static void prune(File dir, int keep) {
        File[] files = sessions(dir);
        for (int i = keep; i < files.length; i++) files[i].delete();
    }

    /** Session files of a folder, newest first. */
    static File[] sessions(File dir) {
        File[] files = dir.listFiles((d, n) -> n.startsWith("session-") && n.endsWith(".log"));
        if (files == null) return new File[0];
        Arrays.sort(files, (a, b) -> b.getName().compareTo(a.getName()));
        return files;
    }

    /** The last `max` bytes of a file as text (cut at a line start). */
    static String tail(File f, int max) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length(), start = Math.max(0, len - max);
            byte[] b = new byte[(int) (len - start)];
            r.seek(start);
            r.readFully(b);
            String s = new String(b, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = s.indexOf('\n');
                if (nl >= 0) s = s.substring(nl + 1);
            }
            return s;
        } catch (IOException e) {
            return "";
        }
    }
}
