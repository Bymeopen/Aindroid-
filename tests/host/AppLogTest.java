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
        java.io.StringWriter one = new java.io.StringWriter(), two = new java.io.StringWriter();
        boolean[] full = {false};
        java.io.Writer breaks = new java.io.FilterWriter(two) {
            @Override public void write(String t) throws java.io.IOException {
                if (full[0]) throw new java.io.IOException("full");
                super.write(t);
            }
        };
        AppLog.Tee tee = new AppLog.Tee(one, null, breaks);
        tee.write("a\n");
        full[0] = true;
        tee.write("b\n");
        tee.flush();
        eq("the other file goes on", "a\nb\n", one.toString());
        eq("both had the first line", "a\n", two.toString());
        boolean threw = false;
        try { new AppLog.Tee(breaks).write("c"); } catch (java.io.IOException e) { threw = true; }
        eq("no file left is an error", true, threw);
        java.io.ByteArrayOutputStream file = new java.io.ByteArrayOutputStream();
        int[] opened = {0}, closed = {0};
        boolean[] shut = {false};
        AppLog.Batches b = new AppLog.Batches(() -> {
            if (shut[0]) throw new java.io.IOException("busy");
            opened[0]++;
            return new java.io.FilterOutputStream(file) { @Override public void close() { closed[0]++; } };
        });
        b.publish();
        eq("nothing to write opens nothing", 0, opened[0]);
        b.write("satu\n");
        b.flush();
        b.write("dua \u00e9\n");
        eq("lines wait", 0, file.size());
        b.publish();
        eq("then come together", "satu\ndua \u00e9\n", file.toString("UTF-8"));
        eq("and the file is closed", "1 1", opened[0] + " " + closed[0]);
        shut[0] = true;
        b.write("tiga\n");
        b.publish();
        shut[0] = false;
        b.publish();
        eq("a busy file loses nothing", "satu\ndua \u00e9\ntiga\n", file.toString("UTF-8"));
        shut[0] = true;
        threw = false;
        b.write("empat\n");
        try { for (int i = 0; i < 30; i++) b.publish(); } catch (java.io.IOException e) { threw = true; }
        eq("one that is gone is an error", true, threw);
        System.out.println(fails == 0 ? "AppLogTest: all passed" : "AppLogTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
