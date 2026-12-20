// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.nio.file.Files;

public class AppLogTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }

    public static void main(String[] a) throws Exception {
        File d = Files.createTempDirectory("applog").toFile();
        for (String n : new String[] {"session-20261220-100000-1.log", "session-20261220-110000-2.log",
                "session-20261219-090000-3.log", "other.txt"}) Files.write(new File(d, n).toPath(), "x\n".getBytes());
        eq("order", "session-20261220-110000-2.log", AppLog.sessions(d)[0].getName());
        eq("count", 3, AppLog.sessions(d).length);
        AppLog.prune(d, 2);
        eq("kept", 2, AppLog.sessions(d).length);
        eq("oldest removed", false, new File(d, "session-20261219-090000-3.log").exists());
        eq("other kept", true, new File(d, "other.txt").exists());
        File f = new File(d, "t.log");
        Files.write(f.toPath(), "aaaa\nbbbb\ncccc\n".getBytes());
        eq("tail whole", "aaaa\nbbbb\ncccc\n", AppLog.tail(f, 100));
        eq("tail cut at line start", "cccc\n", AppLog.tail(f, 7));
        eq("tail missing", "", AppLog.tail(new File(d, "none"), 10));
        File cd = Files.createTempDirectory("crash").toFile();
        eq("no crash yet", "", AppLog.takeCrash(cd));
        AppLog.saveCrash(cd, "pool-1-thread-1", new IllegalStateException("boom"));
        String got = AppLog.takeCrash(cd);
        eq("crash has thread", true, got.contains("pool-1-thread-1"));
        eq("crash has stack", true, got.contains("IllegalStateException: boom"));
        eq("crash taken once", "", AppLog.takeCrash(cd));
        System.out.println(fails == 0 ? "AppLogTest: all passed" : "AppLogTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
