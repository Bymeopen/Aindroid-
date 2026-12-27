// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Follows every text log of the iOS side and writes what is new into one stream (AppLog puts it in
 * Download/aindroid): ikernel's log (host events and the guest's stderr), the GPU host's, the firmware
 * preparation's, and the text logs and crash reports inside the iOS root. A file that shrinks (ikernel
 * truncates its log at each boot) is read again from its start. Each change of source gets a heading.
 */
final class IosLogMirror {
    /** This one is not appended to but written anew. */
    private static final String WHOLE = "exit-snapshot.txt";
    static final String[] FILES = {"ikernel.log", "gpu-host.log", "gpu-probe.log", "fwprep.log", "fwprep-job.log",
            "fwprep-registry.log", "fwprep-camera.log", "fwprep-locale.log", WHOLE};
    static final String[] DIRS = {"root/private/var/log", "root/private/var/mobile/Library/Logs",
            "root/private/var/root/Library/Logs", "root/private/var/mobile/Library/Logs/CrashReporter"};
    /** How far the logs inside the iOS root were copied, for the next run: iOS keeps them for days. */
    static final String STATE = "ios-log-offsets";
    private static final long PER_PASS = 4L << 20;
    private static final long UNKNOWN = -1;  // no check of what was copied

    private final File home, root;
    private final Writer out;
    /** A file's path: how far it was copied, and the check (mark) of what is before that. */
    private final Map<String, long[]> offsets = new HashMap<>();
    private final Map<String, long[]> remembered = new HashMap<>();
    /** Files whose last line had no end at the last look: how long they were. */
    private final Map<String, Long> cut = new HashMap<>();
    private boolean moved, movedInRoot;
    private long wholeTime;
    private String lastSource = "";
    private long bytes;
    private int files;

    IosLogMirror(File home, Writer out) {
        this.home = home;
        root = new File(home, "root");
        this.out = out;
        restore();
    }

    private void restore() {
        try {
            for (String line : java.nio.file.Files.readAllLines(new File(home, STATE).toPath(), StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                String[] at = line.substring(0, tab).split(" ");  // earlier versions wrote no check
                remembered.put(line.substring(tab + 1), new long[] {Long.parseLong(at[0]), at.length > 1 ? Long.parseLong(at[1]) : UNKNOWN});
            }
        } catch (IOException | RuntimeException e) {
            // none yet, or unreadable: the logs are read from their start
        }
    }

    private void save() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, long[]> e : offsets.entrySet()) {
            String rel = relative(e.getKey());
            if (rel.startsWith("root/")) b.append(e.getValue()[0]).append(' ').append(e.getValue()[1]).append('\t').append(rel).append('\n');
        }
        File next = new File(home, STATE + ".new");
        try {
            java.nio.file.Files.write(next.toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
            next.renameTo(new File(home, STATE));
        } catch (IOException | RuntimeException e) {
            // the next run repeats some lines
        }
    }

    private String relative(String key) {
        return key.startsWith(home.getPath()) ? key.substring(home.getPath().length() + 1) : key;
    }

    /** One look at every file. `scan` also lists the iOS folders for new files (done less often). */
    void pass(boolean scan) throws IOException {
        Set<File> files = new LinkedHashSet<>();  // crash reports can be thousands
        for (String n : FILES) {
            File f = new File(home, n);
            if (f.isFile()) files.add(f);
        }
        if (scan) for (String d : DIRS) collect(new File(home, d), 3, files);
        else for (String key : new ArrayList<>(offsets.keySet())) {
            File f = new File(key);
            if (f.isFile()) files.add(f);  // files found by an earlier scan
        }
        moved = movedInRoot = false;
        for (File f : files) follow(f);
        if (!moved) return;
        out.flush();
        if (movedInRoot) save();
    }

    private static void collect(File dir, int depth, Set<File> into) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                if (depth > 0) collect(f, depth - 1, into);
            } else if (wanted(f.getName())) {
                into.add(f);
            }
        }
    }

    static boolean wanted(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".log") || n.endsWith(".txt") || n.endsWith(".ips") || n.endsWith(".crash")
                || n.endsWith(".diag") || n.endsWith(".panic");
    }

    private void follow(File f) throws IOException {
        String key = f.getPath();
        // Nothing of the app's own by a link: the copy goes to Download.
        boolean guest = key.startsWith(root.getPath() + File.separator);
        if (guest && !GuestFile.plain(root, f)) return;
        long len = f.length();
        long[] known = offsets.get(key);
        String rel = relative(key);
        StringBuilder block = new StringBuilder();
        long[] before = known == null ? remembered.get(rel) : null;
        if (before != null && before[0] > len) before = null;  // another file by now
        long off = known != null ? known[0] : before != null ? before[0] : 0;
        if (f.getName().equals(WHOLE) && f.lastModified() != wholeTime) {
            wholeTime = f.lastModified();
            off = 0;
        }
        if (len < off) {
            block.append(heading(rel, key));
            block.append("[").append(rel).append(" ditulis ulang atau dipotong; dibaca dari awal]\n");
            off = 0;
        }
        if (len == off) {
            if (known == null || known[0] != off) offsets.put(key, before != null ? before : new long[] {off, UNKNOWN});
            if (block.length() > 0) out.write(block.toString());
            return;
        }
        byte[] buf;
        long mark;
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long[] at = known != null ? known : before;
            if (off > 0 && at[1] != UNKNOWN && mark(r, off) != at[1]) {
                // Truncated or replaced, and already longer than it was at the last look.
                block.append(heading(rel, key)).append("[").append(rel).append(" ditulis ulang atau dipotong; dibaca dari awal]\n");
                off = 0;
                before = null;
            }
            buf = new byte[(int) Math.min(len - off, PER_PASS)];
            r.seek(off);
            r.readFully(buf);
            if (guest && !GuestFile.plain(root, f)) return;  // replaced while it was read
            buf = lines(buf);
            if (buf[buf.length - 1] != '\n' && buf.length < PER_PASS) {
                Long was = cut.put(key, len);
                if (was == null || was != len) {  // read when its line is whole, or once it grows no more
                    if (block.length() > 0) lastSource = "";  // what it was to say comes with the line
                    return;
                }
            }
            mark = mark(r, off + buf.length);
        } catch (IOException e) {
            return;  // gone or unreadable now; try again next pass
        }
        cut.remove(key);
        int n = buf.length;
        block.append(heading(rel, key));
        if (before != null && off > 0) block.append("[").append(off).append(" byte pertama ada di log sesi sebelumnya]\n");
        block.append(new String(buf, StandardCharsets.UTF_8));
        if (buf[buf.length - 1] != '\n') block.append('\n');
        out.write(block.toString());  // one write, so a line of another writer cannot land inside it
        if (known == null) files++;
        bytes += n;
        offsets.put(key, new long[] {off + n, mark});
        moved = true;
        movedInRoot |= rel.startsWith("root/");
    }

    /** Up to the last whole line: a line, or a character of several bytes, still being written is read next time. */
    private static byte[] lines(byte[] buf) {
        for (int i = buf.length - 1; i >= 0; i--)
            if (buf[i] == '\n') return i + 1 < buf.length ? java.util.Arrays.copyOf(buf, i + 1) : buf;
        return buf;
    }

    /** A check of the bytes just before `off`: whether what was copied is still what the file holds there. */
    private static long mark(RandomAccessFile r, long off) throws IOException {
        byte[] b = new byte[(int) Math.min(off, 256)];
        r.seek(off - b.length);
        r.readFully(b);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(b);
        return crc.getValue();
    }

    private String heading(String rel, String key) {
        if (key.equals(lastSource)) return "";
        lastSource = key;
        return "\n=== iOS: " + rel + " | " + new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + " ===\n";
    }

    /** Runs passes every second until the writer fails or free space is low. */
    void run(long minFree) {
        run(minFree, m -> { });
    }

    /** As run(minFree), reporting its start, a count every minute, and why it ended to `note` (AppLog logs them). */
    void run(long minFree, java.util.function.Consumer<String> note) {
        int i = 0;
        note.accept("ios log mirror: started");
        try {
            while (true) {
                if (home.getUsableSpace() < minFree) {
                    out.write("\n[penyalinan log iOS dihentikan: ruang kosong hampir habis]\n");
                    out.flush();
                    note.accept("ios log mirror: stopped, free space below the limit");
                    return;
                }
                pass(i % 5 == 0);
                if (++i % 60 == 0) note.accept("ios log mirror: " + files + " files, " + bytes + " bytes so far");
                Thread.sleep(1000);
            }
        } catch (IOException e) {
            note.accept("ios log mirror: ended, write failed: " + e);
        } catch (InterruptedException e) {
            note.accept("ios log mirror: interrupted");
        } catch (RuntimeException e) {
            note.accept("ios log mirror: ended by " + e);
        }
    }
}
