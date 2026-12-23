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
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Follows every text log of the iOS side and writes what is new into one stream (AppLog puts it in
 * Download/aindroid): ikernel's log (host events and the guest's stderr), the GPU host's, the firmware
 * preparation's, and the text logs and crash reports inside the iOS root. A file that shrinks (ikernel
 * truncates its log at each boot) is read again from its start. Each change of source gets a heading.
 */
final class IosLogMirror {
    static final String[] FILES = {"ikernel.log", "gpu-host.log", "gpu-probe.log", "fwprep.log", "fwprep-job.log",
            "fwprep-registry.log", "fwprep-camera.log", "fwprep-locale.log"};
    static final String[] DIRS = {"root/private/var/log", "root/private/var/mobile/Library/Logs",
            "root/private/var/root/Library/Logs", "root/private/var/mobile/Library/Logs/CrashReporter"};
    private static final long PER_PASS = 4L << 20;

    private final File home;
    private final Writer out;
    private final Map<String, Long> offsets = new HashMap<>();
    private String lastSource = "";
    private long bytes;
    private int files;

    IosLogMirror(File home, Writer out) {
        this.home = home;
        this.out = out;
    }

    /** One look at every file. `scan` also lists the iOS folders for new files (done less often). */
    void pass(boolean scan) throws IOException {
        List<File> files = new ArrayList<>();
        for (String n : FILES) {
            File f = new File(home, n);
            if (f.isFile()) files.add(f);
        }
        if (scan) for (String d : DIRS) collect(new File(home, d), 3, files);
        else for (String key : new ArrayList<>(offsets.keySet())) {
            File f = new File(key);
            if (f.isFile() && !files.contains(f)) files.add(f);  // files found by an earlier scan
        }
        for (File f : files) follow(f);
        out.flush();
    }

    private static void collect(File dir, int depth, List<File> into) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                if (depth > 0) collect(f, depth - 1, into);
            } else if (wanted(f.getName()) && !into.contains(f)) {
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
        long len = f.length();
        Long known = offsets.get(key);
        long off = known == null ? 0 : known;
        String rel = key.startsWith(home.getPath()) ? key.substring(home.getPath().length() + 1) : key;
        StringBuilder block = new StringBuilder();
        if (len < off) {
            block.append(heading(rel, key));
            block.append("[").append(rel).append(" ditulis ulang atau dipotong; dibaca dari awal]\n");
            off = 0;
        }
        if (len == off) {
            offsets.put(key, off);
            if (block.length() > 0) out.write(block.toString());
            return;
        }
        long n = Math.min(len - off, PER_PASS);
        byte[] buf = new byte[(int) n];
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            r.seek(off);
            r.readFully(buf);
        } catch (IOException e) {
            return;  // gone or unreadable now; try again next pass
        }
        // Up to the last whole line: a line, or a character of several bytes, still being written is read next time.
        for (int i = buf.length - 1; i >= 0; i--) {
            if (buf[i] != '\n') continue;
            if (i + 1 < buf.length) buf = java.util.Arrays.copyOf(buf, i + 1);
            break;
        }
        n = buf.length;
        block.append(heading(rel, key));
        block.append(new String(buf, StandardCharsets.UTF_8));
        if (buf[buf.length - 1] != '\n') block.append('\n');
        out.write(block.toString());  // one write, so a line of another writer cannot land inside it
        if (known == null) files++;
        bytes += n;
        offsets.put(key, off + n);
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
                pass(i % 5 == 0);
                if (++i % 60 == 0) note.accept("ios log mirror: " + files + " files, " + bytes + " bytes so far");
                if (home.getUsableSpace() < minFree) {
                    out.write("\n[penyalinan log iOS dihentikan: ruang kosong hampir habis]\n");
                    out.flush();
                    note.accept("ios log mirror: stopped, free space below the limit");
                    return;
                }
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
