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

    public static void main(String[] args) throws Exception {
        // The storage fills in the middle of a batch and has room again for the next one.
        ByteArrayOutputStream copy = new ByteArrayOutputStream();
        int[] room = {25};
        AppLog.Batches b = new AppLog.Batches((part, fresh) -> limited(copy, room[0]));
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
        AppLog.Batches shut = new AppLog.Batches((part, fresh) -> { opened[0]++; throw new IllegalStateException("no volume"); });
        both = new AppLog.Tee(new AppLog.LockedWriter(new StringWriter()), shut);
        String block = new String(new char[1 << 20]).replace('\0', 'x');
        for (int i = 0; i < 30; i++) both.write(block);
        check(opened[0] == 1, "tried " + opened[0] + " times with ever more in memory");

        // A long log goes on in the next file, each at most its size, and together they are the log.
        java.util.List<ByteArrayOutputStream> parts = new java.util.ArrayList<>();
        AppLog.Batches split = new AppLog.Batches((part, fresh) -> {
            check(fresh == (part == parts.size()), "part " + part + " fresh " + fresh);
            if (fresh) parts.add(new ByteArrayOutputStream());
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

        // The run of this process goes on, one that never was does not.
        String self = new String(Files.readAllBytes(new File("/proc/self/cmdline").toPath()), "UTF-8").split("\0")[0];
        String pid = new File("/proc/self").getCanonicalFile().getName();
        check(AppLog.running(new File("session-20261227-010203-" + pid + ".log"), self), "this run");
        check(!AppLog.running(new File("session-20261227-010203-" + pid + ".log"), self + ".other"), "another app's");
        check(!AppLog.running(new File("session-20261227-010203-99999999.log"), self), "a run that ended");
        System.out.println("AppLogWritersTest passed");
    }
}
