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
            prune(dir, KEEP - 1, c.getPackageName());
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
            File[] earlier = sessions(dir);
            Uri[] copy = {null};  // the last part; made with the first batch, on that thread: the app's start does not wait for it
            java.io.Writer own = writer(new FileOutputStream(f));
            Batches shared = Build.VERSION.SDK_INT < 29 ? null : new Batches((part, at) -> {
                if (at > 0) own.flush();  // it may have to give the copy its beginning again
                return open(new Place() {
                    @Override public long size() {
                        return copy[0] == null ? -1 : sizeOf(app, copy[0]);
                    }

                    @Override public OutputStream add() throws IOException {
                        if (at == 0) make();
                        return app.getContentResolver().openOutputStream(copy[0], "wa");
                    }

                    @Override public OutputStream anew() throws IOException {
                        android.util.Log.w("iDroid", "app log: the copy in Download lost its beginning, written again from the app's own");
                        try {
                            OutputStream o = app.getContentResolver().openOutputStream(copy[0], "wt");
                            if (o != null) return o;
                        } catch (IOException | RuntimeException gone) {
                            // its entry is gone as well
                        }
                        make();
                        return app.getContentResolver().openOutputStream(copy[0], "wt");
                    }

                    private void make() throws IOException {
                        copy[0] = newDownload(app, DOWNLOAD_DIR, partName(f.getName(), part), "text/plain");
                        if (copy[0] == null) throw new IOException("no new file in Download/" + DOWNLOAD_DIR);
                    }
                }, f, part * PART, at);
            });
            Tee both = new Tee(own, shared);
            both.write(header);
            both.flush();
            android.util.Log.i("iDroid", "app log: " + f.getName() + (shared != null ? ", copy in Download/" + DOWNLOAD_DIR : ""));
            batches = shared;
            Thread keep = new Thread(() -> keep(app, f, earlier), "applog-copy");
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

    /** The GPU host's threads may not look into /sys/fs/cgroup, which Android writes down thousands of times: a third of a log. */
    static boolean noise(String line) {
        return line.contains("denied  { search } for  name=\"/\" dev=\"cgroup");
    }

    /** logcat can end before the app does (Android ends children of an app past a number): it is started again then. */
    private static void record(File f, java.io.Writer w) {
        String since = null;  // the time of the last line
        for (long wait = 5000; ; wait = Math.min(wait * 2, 300_000)) {
            java.lang.Process p = null;
            try {
                ProcessBuilder b = new ProcessBuilder("logcat", "-v", "threadtime");
                if (since != null) java.util.Collections.addAll(b.command(), "-T", since);
                p = b.redirectErrorStream(true).start();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    long lines = 0;
                    for (String line; (line = r.readLine()) != null; ) {
                        if (lines++ % 1000 == 0 && f.getUsableSpace() < MIN_FREE) {
                            w.write("[log dihentikan: ruang kosong kurang dari " + (MIN_FREE >> 20) + " MB]\n");
                            w.flush();
                            return;
                        }
                        if (!noise(line)) w.write(line + "\n");
                        if (!r.ready()) w.flush();  // a burst of lines goes out at once
                        if (line.length() > 18 && line.charAt(2) == '-' && line.charAt(14) == '.') since = line.substring(0, 18);
                    }
                }
            } catch (IOException | RuntimeException e) {
                // logcat's, or the file's: that one fails below as well
            } finally {
                if (p != null) p.destroy();
            }
            try {
                w.write("[logcat berakhir; dimulai lagi]\n");
                w.flush();
                Thread.sleep(wait);
            } catch (IOException | InterruptedException e) {
                return;  // the file keeps what was written
            }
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
     * A part takes PART bytes, and the next file goes on from there: a chat or mail refuses a file of 30 MB.
     * After a failure it takes no more, or a part would be missing in the middle: complete() goes on from the run's own file.
     */
    static final class Batches extends java.io.Writer {
        /** at: the bytes the part has already; at none its file is to be made. */
        interface Opener { OutputStream open(int part, long at) throws IOException; }
        private static final int MOST = 1 << 20;
        private final Opener opener;
        private final StringBuilder waiting = new StringBuilder();
        private final long size;
        private long at;  // bytes in all the parts
        private boolean failed;

        Batches(Opener opener) { this(opener, PART); }
        Batches(Opener opener, long size) { this.opener = opener; this.size = size; }

        @Override public void write(char[] b, int off, int len) throws IOException { write(new String(b, off, len)); }

        @Override public synchronized void write(String s) throws IOException {
            if (failed) throw new IOException("the copy failed earlier");
            waiting.append(s);
            if (waiting.length() > MOST) publish();
        }

        /** Lines wait for the next batch. */
        @Override public void flush() { }

        @Override public void close() throws IOException { publish(); }

        /** Puts what waits into the file. */
        synchronized void publish() throws IOException {
            if (failed) throw new IOException("the copy failed earlier");
            if (waiting.length() == 0) return;
            byte[] all = waiting.toString().getBytes(StandardCharsets.UTF_8);
            waiting.setLength(0);
            failed = true;
            for (int off = 0; off < all.length; ) {
                int n = (int) Math.min(all.length - off, size - at % size);
                try (OutputStream o = opener.open((int) (at / size), at % size)) {
                    if (o == null) throw new IOException("not to be opened");
                    o.write(all, off, n);
                } catch (RuntimeException e) {
                    throw new IOException(e);
                }
                off += n;
                at += n;
            }
            failed = false;
        }
    }

    /** Where a part of the copy is. */
    interface Place {
        long size();  // -1: not there
        OutputStream add() throws IOException;
        OutputStream anew() throws IOException;
    }

    /**
     * To write on where a part has `at` bytes. Android makes a file that was moved or deleted meanwhile again, empty, when it is
     * opened to be added to: the log went on in it without its header and all that was before. It gets that back from the
     * run's own file, where the part begins at `start`.
     */
    static OutputStream open(Place place, File own, long start, long at) throws IOException {
        if (at == 0 || place.size() == at) return place.add();
        OutputStream out = place.anew();
        if (out == null) throw new IOException("not to be opened");
        try {
            if (copy(own, start, at, out) != at) throw new IOException("the app's own log is shorter than its copy was");
        } catch (IOException e) {
            out.close();
            throw e;
        }
        return out;
    }

    /** Copies `length` bytes of a file from `start`, or as many as there are: how many. */
    private static long copy(File from, long start, long length, OutputStream out) throws IOException {
        long done = 0;
        try (RandomAccessFile in = new RandomAccessFile(from, "r")) {
            in.seek(start);
            byte[] buf = new byte[64 << 10];
            for (int n; done < length && (n = in.read(buf, 0, (int) Math.min(buf.length, length - done))) > 0; done += n) out.write(buf, 0, n);
        }
        return done;
    }

    /** Whether a copy begins as the run's own file does at `start`; one that lost its beginning does not. */
    static boolean begins(java.io.InputStream copy, File own, long start) throws IOException {
        byte[] a = new byte[4096];
        int n = 0;
        for (int r; n < a.length && (r = copy.read(a, n, a.length - n)) > 0; ) n += r;
        byte[] b = new byte[n];
        try (RandomAccessFile in = new RandomAccessFile(own, "r")) {
            if (in.length() < start + n) return false;
            in.seek(start);
            in.readFully(b);
        }
        return Arrays.equals(Arrays.copyOf(a, n), b);
    }

    private static long sizeOf(Context c, Uri uri) {
        try (android.os.ParcelFileDescriptor d = c.getContentResolver().openFileDescriptor(uri, "r")) {
            return d == null ? -1 : d.getStatSize();
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    /** Of each file of a run's copy in Download. */
    static final long PART = 20L << 20;

    /** session-X.log, session-X-part2.log, ... */
    static String partName(String name, int part) {
        return part == 0 ? name : name.substring(0, name.length() - ".log".length()) + "-part" + (part + 1) + ".log";
    }

    private static volatile Batches batches;
    private static volatile boolean away;
    /** iOS's camera is in use: each writing to Download takes the phone up to 0.4 s, and the film and the viewfinder need those. */
    static volatile boolean camera;
    private static boolean turned;  // since the last batch began; guarded by turn
    private static final Object turn = new Object();

    /** The user left the app, perhaps to send the log: it is complete at once, and then left alone for longer. */
    static void away(boolean gone) {
        away = gone;
        synchronized (turn) {
            turned = true;
            turn.notifyAll();
        }
    }

    private static void keep(Context c, File now, File[] earlier) {
        for (int i = 0; i < Math.min(2, earlier.length); i++) {  // two: the watch beside the phone has a log of its own
            try {
                if (!running(earlier[i], c.getPackageName())) complete(c, earlier[i]);
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("iDroid", "app log: the previous run's copy not completed", e);
            }
        }
        String version = UpdateCheck.currentVersion(c);  // with each of these lines: a log is often seen from its middle
        long told = 0;
        boolean mend = false;
        while (true) {
            long time = android.os.SystemClock.elapsedRealtime();
            if (time - told > 30_000) {
                told = time;
                android.util.Log.i("iDroid", "load: " + PhoneLoad.now(c) + "; aiDroid " + version);
            }
            Batches b = batches;
            try {
                if (b != null) b.publish();
                else if (mend) mend = complete(c, now);
            } catch (IOException | RuntimeException e) {
                if (b != null) android.util.Log.w("iDroid", "app log: the copy in Download is not written, tried again from the app's own", e);
                if (b != null) mend = true;
                batches = null;
            }
            synchronized (turn) {
                try { if (!turned) turn.wait(away ? 120_000 : camera ? 60_000 : 15_000); } catch (InterruptedException e) { return; }
                turned = false;
            }
        }
    }

    /** Whether the run a session file is of still goes on: it completes its own copy. */
    static boolean running(File session, String app) {
        String name = session.getName();
        String pid = name.substring(name.lastIndexOf('-') + 1, name.length() - ".log".length());
        try (java.io.InputStream in = new java.io.FileInputStream("/proc/" + pid + "/cmdline")) {
            byte[] b = new byte[app.length()];
            return in.read(b) == b.length && new String(b, StandardCharsets.UTF_8).equals(app);
        } catch (IOException e) {
            return false;
        }
    }

    /** A run that was killed leaves its copy in Download without the last lines: both are alike up to there. False: there is none to complete. */
    private static boolean complete(Context c, File last) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return false;  // no MediaStore.Downloads before Android 10
        long length = last.length(), added = 0;
        boolean goesOn = last.equals(current);  // a part that is missing was not made yet, rather than deleted
        for (int part = 0; part * PART < length; part++) {
            String name = partName(last.getName(), part);
            long want = Math.min(PART, length - part * PART);
            Uri uri = null;
            try (android.database.Cursor q = c.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, new String[] {MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.DISPLAY_NAME + " IN (?, ?)", new String[] {name, name + ".txt"}, MediaStore.MediaColumns._ID)) {
                if (q != null && q.moveToFirst()) uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, q.getLong(0));
            }
            if (uri == null && (part == 0 || !goesOn)) return false;
            if (last.getUsableSpace() < MIN_FREE) return true;
            if (uri == null) uri = newDownload(c, DOWNLOAD_DIR, name, "text/plain");
            if (uri == null) return true;
            long have;
            boolean whole;
            try (android.os.ParcelFileDescriptor d = c.getContentResolver().openFileDescriptor(uri, "r")) {
                have = d == null ? -1 : d.getStatSize();
                whole = have <= 0;
                if (have > 0) try (java.io.InputStream in = new java.io.FileInputStream(d.getFileDescriptor())) { whole = begins(in, last, part * PART); }
            } catch (java.io.FileNotFoundException gone) {
                // Listed, but the file is no longer there: deleted or moved outside the app. It is not made again.
                android.util.Log.i("iDroid", "app log: " + name + " is no longer in Download, left as it is");
                return false;
            }
            if (have < 0 || have > PART) return true;  // over: an earlier version's, in one file
            if (!whole) have = 0;  // its beginning is missing: written anew
            if (whole && have >= want) continue;
            try (OutputStream out = c.getContentResolver().openOutputStream(uri, whole ? "wa" : "wt")) {
                if (out == null) return true;
                added += copy(last, part * PART + have, want - have, out);
            }
            goesOn = true;  // the run ended inside this part
        }
        if (added > 0 && !last.equals(current))
            android.util.Log.i("iDroid", "app log: completed " + last.getName() + " in Download, " + added + " bytes");
        return true;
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

    /** A new file in Download/SUBDIR (no permission is needed for files the app creates). */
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

    /** Copies any file to Download/aindroid under `name`; false if that failed, and then nothing of it stays there. */
    static boolean exportAs(Context c, File f, String name, String mime) {
        Uri made = newDownload(c, DOWNLOAD_DIR, name, mime);
        if (made == null) return false;
        try (OutputStream out = c.getContentResolver().openOutputStream(made); java.io.InputStream in = new java.io.FileInputStream(f)) {
            if (out == null) throw new IOException("no stream");
            byte[] buf = new byte[64 << 10];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return true;
        } catch (IOException | RuntimeException e) {
            android.util.Log.w("iDroid", "cannot save " + name + " in Download/" + DOWNLOAD_DIR, e);
            try {
                c.getContentResolver().delete(made, null, null);
            } catch (RuntimeException gone) {
                android.util.Log.w("iDroid", "cannot remove the incomplete " + name, gone);
            }
            return false;
        }
    }

    /** Copies a whole session file to Download/aindroid; false if that failed. */
    static boolean exportToDownloads(Context c, File f) {
        return exportAs(c, f, f.getName(), "text/plain");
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
    static void prune(File dir, int keep, String app) {
        File[] files = sessions(dir);
        long bytes = 0;
        for (int i = 0; i < files.length; i++) {
            bytes += files[i].length();
            // The watch has a process of its own: its start must not take the log of a run that goes on.
            if ((i >= keep || i > 0 && bytes > KEEP_BYTES) && !running(files[i], app)) files[i].delete();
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
