// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.nio.file.Files;

/** A run's log and its copy: whatever fails, the copy is always the log's beginning, so that it can be completed. */
public class AppLogWritersTest {
    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    /** Takes `room` bytes, then fails as a full storage does. */
    private static OutputStream limited(ByteArrayOutputStream to, int room) {
        return new OutputStream() {
            @Override public void write(int b) throws IOException {
                if (to.size() >= room) throw new IOException("ENOSPC");
                to.write(b);
            }
        };
    }

    /** The copy is deleted, or emptied, in the middle of a run: what is written next brings back all that was before. */
    private static void lost() throws Exception {
        File dir = Files.createTempDirectory("applog").toFile(), own = new File(dir, "own.log");
        java.io.Writer kept = new AppLog.LockedWriter(new java.io.BufferedWriter(new java.io.FileWriter(own)));
        int[] again = {0};
        AppLog.Batches b = new AppLog.Batches((part, at) -> {
            kept.flush();
            File f = new File(dir, "copy" + part);
            return AppLog.open(new AppLog.Place() {
                @Override public long size() { return f.isFile() ? f.length() : -1; }
                @Override public OutputStream add() throws IOException { return new java.io.FileOutputStream(f, true); }
                @Override public OutputStream anew() throws IOException { again[0]++; return new java.io.FileOutputStream(f); }
            }, own, part * 1000L, at);
        }, 1000);
        AppLog.Tee both = new AppLog.Tee(kept, b);
        both.write("aiDroid 1.2 | the header\n");
        for (int i = 0; i < 100; i++) {
            both.write("line " + i + " of a run\n");
            b.publish();
            if (i == 3 || i == 80) check(new File(dir, "copy" + (i == 3 ? 0 : 1)).delete(), "deleted");
            if (i == 20) new java.io.FileOutputStream(new File(dir, "copy0")).close();
        }
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (int i = 0; new File(dir, "copy" + i).isFile(); i++) Files.copy(new File(dir, "copy" + i).toPath(), all);
        check(again[0] == 3 && all.toString("UTF-8").equals(new String(Files.readAllBytes(own.toPath()), "UTF-8")), "the copy is not whole again, " + again[0]);
        check(AppLog.begins(new java.io.ByteArrayInputStream("line".getBytes()), own, 25), "begins the same");
        check(!AppLog.begins(new java.io.ByteArrayInputStream("line".getBytes()), own, 0), "a copy without its header");
        for (File f : dir.listFiles()) f.delete();
        dir.delete();
    }

    public static void main(String[] args) throws Exception {
        // The storage fills in the middle of a batch and has room again for the next one.
        ByteArrayOutputStream copy = new ByteArrayOutputStream();
        int[] room = {25};
        AppLog.Batches b = new AppLog.Batches((part, at) -> limited(copy, room[0]));
        StringWriter own = new StringWriter();
        AppLog.Tee both = new AppLog.Tee(new AppLog.LockedWriter(own), b);
        for (int i = 0; i < 6; i++) {
            both.write("line " + i + " of the log\n");
            try { b.publish(); } catch (IOException e) { room[0] = 1 << 20; }
        }
        check(own.toString().contains("line 5"), "the app's own file stops with the copy");
        check(own.toString().startsWith(copy.toString("UTF-8")), "a part is missing in the middle of the copy:\n" + copy);

        // A copy that cannot be opened takes no memory.
        int[] opened = {0};
        AppLog.Batches shut = new AppLog.Batches((part, at) -> { opened[0]++; throw new IllegalStateException("no volume"); });
        both = new AppLog.Tee(new AppLog.LockedWriter(new StringWriter()), shut);
        String block = new String(new char[1 << 20]).replace('\0', 'x');
        for (int i = 0; i < 30; i++) both.write(block);
        check(opened[0] == 1, "tried " + opened[0] + " times with ever more in memory");

        // A long log goes on in the next file, each at most its size, and together they are the log.
        java.util.List<ByteArrayOutputStream> parts = new java.util.ArrayList<>();
        AppLog.Batches split = new AppLog.Batches((part, at) -> {
            check(at == (part == parts.size() ? 0 : parts.get(part).size()), "part " + part + " at " + at);
            if (at == 0) parts.add(new ByteArrayOutputStream());
            return parts.get(part);
        }, 1000);
        own = new StringWriter();
        both = new AppLog.Tee(new AppLog.LockedWriter(own), split);
        for (int i = 0; i < 40; i++) {
            both.write(new String(new char[i * 7]).replace('\0', 'é') + i + "\n");
            if (i % 3 == 0) split.publish();
        }
        both.write(new String(new char[5000]).replace('\0', 'z'));  // over several parts at once
        split.publish();
        ByteArrayOutputStream whole = new ByteArrayOutputStream();
        for (int i = 0; i < parts.size(); i++) {
            check(i == parts.size() - 1 ? parts.get(i).size() <= 1000 : parts.get(i).size() == 1000, "part " + i + ": " + parts.get(i).size());
            parts.get(i).writeTo(whole);
        }
        check(parts.size() > 10 && whole.toString("UTF-8").equals(own.toString()), "the parts together are not the log");
        check(AppLog.partName("session-1-2.log", 0).equals("session-1-2.log"), "first part");
        check(AppLog.partName("session-1-2.log", 1).equals("session-1-2-part2.log"), "second part");

        lost();

        // The run of this process goes on, one that never was does not.
        String self = new String(Files.readAllBytes(new File("/proc/self/cmdline").toPath()), "UTF-8").split("\0")[0];
        String pid = new File("/proc/self").getCanonicalFile().getName();
        check(AppLog.running(new File("session-20261227-010203-" + pid + ".log"), self), "this run");
        check(!AppLog.running(new File("session-20261227-010203-" + pid + ".log"), self + ".other"), "another app's");
        check(!AppLog.running(new File("session-20261227-010203-99999999.log"), self), "a run that ended");
        // Only the newest are kept, and the log of a run that goes on however old.
        File dir = Files.createTempDirectory("applog").toFile();
        File old = new File(dir, "session-20200101-000000-" + pid + ".log");
        Files.write(old.toPath(), new byte[] {'x'});
        for (int i = 0; i < 6; i++) Files.write(new File(dir, "session-2026122" + i + "-000000-99999999.log").toPath(), new byte[] {'x'});
        AppLog.prune(dir, 3, self);
        check(old.isFile() && AppLog.sessions(dir).length == 4, "pruned to " + java.util.Arrays.toString(dir.list()));
        AppLog.prune(dir, 3, self + ".other");
        check(!old.isFile() && AppLog.sessions(dir).length == 3, "a run that ended is pruned");
        for (File f : dir.listFiles()) f.delete();
        dir.delete();
        System.out.println("AppLogWritersTest passed");
    }
}
