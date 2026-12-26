// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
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
 * after a header with the version and device, what LogShare's archive says of the device, and everything new in the iOS side's
 * logs and crash reports. The same goes by itself to Download/aindroid. AppLogActivity shows, copies and saves it.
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
            installCrashRecorder(dir);
            String crash = takeCrash(dir);
            String header = (crash.isEmpty() ? "" : "[RUN SEBELUMNYA BERAKHIR KARENA CRASH APLIKASI]\n" + crash + "\n")
                    + "aiDroid " + UpdateCheck.currentVersion(c) + " | " + Build.MANUFACTURER + " " + Build.MODEL
                    + " (" + Build.DEVICE + ") | Android " + Build.VERSION.RELEASE + " API " + Build.VERSION.SDK_INT
                    + " | pid " + Process.myPid() + " | started " + new Date() + "\n";
            Context app = c.getApplicationContext();
            // Every copy of a run's log is whole: the app's lines and the iOS side's, whichever file is sent.
            File last = newest(dir, f);
            Uri copy = newDownload(app, DOWNLOAD_DIR, f.getName(), "text/plain");
            Batches shared = copy == null ? null : new Batches(() -> app.getContentResolver().openOutputStream(copy, "wa"));
            Tee both = new Tee(writer(new FileOutputStream(f)), shared);
            both.write(header);
            both.flush();
            android.util.Log.i("iDroid", "app log: " + f.getName() + ", copy in Download/" + DOWNLOAD_DIR + ": "
                    + (shared != null ? "opened" : "UNAVAILABLE"));
            batches = shared;
            Thread keep = new Thread(() -> keep(app, last), "applog-copy");
            keep.setDaemon(true);
            keep.start();
            Thread t = new Thread(() -> record(f, both), "applog");
            t.setDaemon(true);
            t.start();
            Thread about = new Thread(() -> {
                try {
                    both.write(LogShare.about(app));  // as one write: no other line lands inside
                    both.flush();
                } catch (IOException | RuntimeException e) {
                    android.util.Log.w("iDroid", "app log: device details not written", e);
                }
            }, "applog-about");
            about.setDaemon(true);
            about.start();
            Thread mirror = new Thread(() -> mirrorIos(app, both), "applog-ios");
            mirror.setDaemon(true);
            mirror.start();
        } catch (IOException | RuntimeException e) {
            // no log this run
        }
    }

    private static java.io.Writer writer(OutputStream out) {
        return out == null ? null : new LockedWriter(new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8)));
    }

    private static void record(File f, java.io.Writer w) {
        java.lang.Process p = null;
        try {
            p = new ProcessBuilder("logcat", "-v", "threadtime")
                    .redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                long lines = 0;
                for (String line; (line = r.readLine()) != null; ) {
                    if (++lines % 1000 == 0 && f.getUsableSpace() < MIN_FREE) {
                        w.write("[log dihentikan: ruang kosong kurang dari " + (MIN_FREE >> 20) + " MB]\n");
                        w.flush();
                        break;
                    }
                    w.write(line + "\n");
                    if (!r.ready()) w.flush();  // a burst of lines goes out at once
                }
            }
        } catch (IOException e) {
            // the file keeps what was written
        } finally {
            if (p != null) p.destroy();
        }
    }

    /** Writes every iOS-side text log into the run's files as it grows (IosLogMirror). */
    private static void mirrorIos(Context c, java.io.Writer shared) {
        new IosLogMirror(Kernel.home(c), shared).run(MIN_FREE, m -> android.util.Log.i("iDroid", m));
    }

    /** Writes to several files; one that fails is left out from then on, and only the last one's failure is an error. */
    static final class Tee extends java.io.Writer {
        private final java.util.List<java.io.Writer> to = new java.util.concurrent.CopyOnWriteArrayList<>();

        Tee(java.io.Writer... writers) {
            for (java.io.Writer w : writers) if (w != null) to.add(w);
        }

        private interface Action { void on(java.io.Writer w) throws IOException; }

        /** In one order in all the files: complete() goes by that. */
        private synchronized void each(Action action) throws IOException {
            IOException last = null;
            for (java.io.Writer w : to) {
                try {
                    action.on(w);
                } catch (IOException e) {
                    to.remove(w);
                    last = e;
                }
            }
            if (to.isEmpty()) throw last != null ? last : new IOException("no file left");
        }

        @Override public void write(char[] b, int off, int len) throws IOException { write(new String(b, off, len)); }
        @Override public void write(String s) throws IOException { each(w -> w.write(s)); }
        @Override public void flush() throws IOException { each(java.io.Writer::flush); }
        @Override public void close() throws IOException { each(java.io.Writer::close); }
    }

    /**
     * The copy in Download, written in batches and closed after each: Android learns a file's size when it is closed, and one
     * that stays open for the whole run cannot be sent from another app while its size is unknown or changes.
     */
    static final class Batches extends java.io.Writer {
        interface Opener { OutputStream open() throws IOException; }
        private static final int MOST = 1 << 20;
        private final Opener opener;
        private final StringBuilder waiting = new StringBuilder();
        private int failures;

        Batches(Opener opener) { this.opener = opener; }

        @Override public void write(char[] b, int off, int len) throws IOException { write(new String(b, off, len)); }

        @Override public synchronized void write(String s) throws IOException {
            waiting.append(s);
            if (waiting.length() > MOST) publish();
        }

        /** Lines wait for the next batch. */
        @Override public void flush() { }

        @Override public void close() throws IOException { publish(); }

        /** Puts what waits into the file. What could not be written stays for the next time, unless it goes on failing. */
        synchronized void publish() throws IOException {
            if (waiting.length() == 0) return;
            OutputStream out;
            try {
                out = opener.open();
                if (out == null) throw new IOException("not to be opened");
            } catch (IOException | RuntimeException e) {
                if (++failures < 20) return;
                waiting.setLength(0);
                throw new IOException(e);
            }
            byte[] all = waiting.toString().getBytes(StandardCharsets.UTF_8);
            waiting.setLength(0);  // before writing: half a batch must not come twice
            failures = 0;
            try (OutputStream o = out) { o.write(all); }
        }
    }

    private static volatile Batches batches;
    private static volatile boolean away;
    private static final Object turn = new Object();

    /** The user left the app, perhaps to send the log: it is complete at once, and then left alone for longer. */
    static void away(boolean gone) {
        away = gone;
        synchronized (turn) { turn.notifyAll(); }
    }

    private static void keep(Context c, File last) {
        try { complete(c, last); } catch (IOException | RuntimeException e) {
            android.util.Log.w("iDroid", "app log: the previous run's copy not completed", e);
        }
        long told = 0;
        while (true) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - told > 30_000) {
                told = now;
                android.util.Log.i("iDroid", "load: " + PhoneLoad.now(c));
            }
            try {
                Batches b = batches;
                if (b != null) b.publish();
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("iDroid", "app log: the copy in Download is not written", e);
            }
            synchronized (turn) {
                try { turn.wait(away ? 120_000 : 5000); } catch (InterruptedException e) { return; }
            }
        }
    }

    /** The newest session file but this one, or null. */
    private static File newest(File dir, File but) {
        File best = null;
        File[] files = dir.listFiles((d, name) -> name.startsWith("session-") && name.endsWith(".log"));
        if (files != null) for (File x : files) if (!x.equals(but) && (best == null || x.getName().compareTo(best.getName()) > 0)) best = x;
        return best;
    }

    /** A run that was killed leaves its copy in Download without the last lines: both files are alike up to there. */
    private static void complete(Context c, File last) throws IOException {
        if (last == null || Build.VERSION.SDK_INT < 29) return;  // no MediaStore.Downloads before Android 10
        Uri uri = null;
        try (android.database.Cursor q = c.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, new String[] {MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + " IN (?, ?)", new String[] {last.getName(), last.getName() + ".txt"}, MediaStore.MediaColumns._ID)) {
            if (q != null && q.moveToFirst()) uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, q.getLong(0));
        }
        if (uri == null) return;
        long have;
        try (android.os.ParcelFileDescriptor d = c.getContentResolver().openFileDescriptor(uri, "r")) {
            have = d == null ? -1 : d.getStatSize();
        } catch (java.io.FileNotFoundException gone) {
            // Listed, but the file is no longer there: deleted or moved outside the app. It is not made again.
            android.util.Log.i("iDroid", "app log: " + last.getName() + " is no longer in Download, left as it is");
            return;
        }
        if (have < 0 || have >= last.length()) return;
        try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(last, "r"); OutputStream out = c.getContentResolver().openOutputStream(uri, "wa")) {
            if (out == null) return;
            in.seek(have);
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        android.util.Log.i("iDroid", "app log: completed " + last.getName() + " in Download, " + (last.length() - have) + " bytes");
    }

    /** A writer whose calls are serialized, so the app's lines and the iOS blocks share one file. */
    static final class LockedWriter extends java.io.Writer {
        private final java.io.Writer w;

        LockedWriter(java.io.Writer w) {
            this.w = w;
        }

        @Override public synchronized void write(char[] b, int off, int len) throws IOException {
            w.write(b, off, len);
        }

        @Override public synchronized void write(String s) throws IOException {
            w.write(s);
        }

        @Override public synchronized void flush() throws IOException {
            w.flush();
        }

        @Override public synchronized void close() throws IOException {
            w.close();
        }
    }

    static final String DOWNLOAD_DIR = "aindroid";

    /** A new text file Download/aindroid/NAME (no permission is needed for files the app creates). */
    static OutputStream openDownload(Context c, String name) {
        return openDownload(c, name, "text/plain");
    }

    static OutputStream openDownload(Context c, String name, String mime) {
        return openDownload(c, DOWNLOAD_DIR, name, mime);
    }

    /** As above in Download/SUBDIR (for example "aindroid/firmware"). */
    static OutputStream openDownload(Context c, String subdir, String name, String mime) {
        try {
            Uri u = newDownload(c, subdir, name, mime);
            return u == null ? null : c.getContentResolver().openOutputStream(u);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static Uri newDownload(Context c, String subdir, String name, String mime) {
        if (Build.VERSION.SDK_INT < 29) return null;  // no MediaStore.Downloads: the log stays in the app's files
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + subdir);
            return c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Copies any file to Download/aindroid under `name`; false if that failed. */
    static boolean exportAs(Context c, File f, String name, String mime) {
        try (OutputStream out = openDownload(c, name, mime); java.io.InputStream in = new java.io.FileInputStream(f)) {
            if (out == null) return false;
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Copies a whole session file to Download/aindroid; false if that failed. */
    static boolean exportToDownloads(Context c, File f) {
        try (OutputStream out = openDownload(c, f.getName()); java.io.InputStream in = new java.io.FileInputStream(f)) {
            if (out == null) return false;
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static final String LAST_CRASH = "last-crash.txt";

    /** Writes an uncaught exception to files/applog/last-crash.txt (kept until the next run reports it). */
    static void saveCrash(File dir, String thread, Throwable e) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            sw.write("thread " + thread + " | " + new Date() + "\n");
            e.printStackTrace(new java.io.PrintWriter(sw));
            try (FileOutputStream o = new FileOutputStream(new File(dir, LAST_CRASH))) {
                o.write(sw.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignored) {
            // the crash itself must not be hidden by a failure to record it
        }
    }

    /** The crash left by the previous run, removed once taken; "" if there was none. */
    static String takeCrash(File dir) {
        File f = new File(dir, LAST_CRASH);
        if (!f.isFile()) return "";
        String text = tail(f, 64 << 10);
        f.delete();
        return text;
    }

    private static void installCrashRecorder(File dir) {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            saveCrash(dir, t.getName(), e);
            if (previous != null) previous.uncaughtException(t, e);
            else System.exit(10);
        });
    }

    /** Of the app's own copies; those in Download/aindroid are the user's and all stay. */
    static final long KEEP_BYTES = 400L << 20;

    /** Deletes the oldest session files so that at most `keep` remain (names sort by time), and of those but the newest no more than KEEP_BYTES. */
    static void prune(File dir, int keep) {
        File[] files = sessions(dir);
        long bytes = 0;
        for (int i = 0; i < files.length; i++) {
            bytes += files[i].length();
            if (i >= keep || i > 0 && bytes > KEEP_BYTES) files[i].delete();
        }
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
