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
        AppLog.Batches b = new AppLog.Batches(() -> limited(copy, room[0]));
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
        AppLog.Batches shut = new AppLog.Batches(() -> { opened[0]++; throw new IllegalStateException("no volume"); });
        both = new AppLog.Tee(new AppLog.LockedWriter(new StringWriter()), shut);
        String block = new String(new char[1 << 20]).replace('\0', 'x');
        for (int i = 0; i < 30; i++) both.write(block);
        check(opened[0] == 1, "tried " + opened[0] + " times with ever more in memory");

        // The run of this process goes on, one that never was does not.
        String self = new String(Files.readAllBytes(new File("/proc/self/cmdline").toPath()), "UTF-8").split("\0")[0];
        String pid = new File("/proc/self").getCanonicalFile().getName();
        check(AppLog.running(new File("session-20261227-010203-" + pid + ".log"), self), "this run");
        check(!AppLog.running(new File("session-20261227-010203-" + pid + ".log"), self + ".other"), "another app's");
        check(!AppLog.running(new File("session-20261227-010203-99999999.log"), self), "a run that ended");
        System.out.println("AppLogWritersTest passed");
    }
}
