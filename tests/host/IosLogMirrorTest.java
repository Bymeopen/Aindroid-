// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

/** The iOS side's logs, copied once and whole although they are truncated, replaced or cut in a character meanwhile. */
public class IosLogMirrorTest {
    private static File home;

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    private static void put(String name, String text) throws IOException {
        File f = new File(home, name);
        f.getParentFile().mkdirs();
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {  // truncates, as a boot does
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void add(String name, byte[] b) throws IOException {
        Files.write(new File(home, name).toPath(), b, StandardOpenOption.APPEND);
    }

    private static int count(String text, String part) {
        int n = 0;
        for (int at = 0; (at = text.indexOf(part, at)) >= 0; at += part.length()) n++;
        return n;
    }

    private static void fresh() throws IOException {
        home = Files.createTempDirectory("mirror").toFile();
    }

    public static void main(String[] args) throws Exception {
        // A boot truncates ikernel.log and writes more than the last look saw before the next one.
        fresh();
        StringWriter out = new StringWriter();
        IosLogMirror m = new IosLogMirror(home, out);
        put("ikernel.log", "first boot failed\n");
        m.pass(true);
        put("ikernel.log", "second boot begins\nand goes on for longer than the first one\n");
        m.pass(false);
        check(out.toString().contains("second boot begins\n"), "the start of a truncated and regrown log is lost: " + out);

        // The same while the app was not running, for a log inside the iOS root.
        fresh();
        String sys = "root/private/var/log/launchd.log";
        put(sys, "old line one\n");
        new IosLogMirror(home, new StringWriter()).pass(true);
        add(sys, "added later\n".getBytes(StandardCharsets.UTF_8));
        out = new StringWriter();
        new IosLogMirror(home, out).pass(true);
        check(out.toString().contains("added later\n") && !out.toString().contains("old line one"), "not resumed: " + out);
        put(sys, "a new file begins\nwhich is longer than the one before it was at the end\n");
        out = new StringWriter();
        new IosLogMirror(home, out).pass(true);
        check(out.toString().contains("a new file begins\n"), "the start of a replaced log is lost: " + out);
        // An offset kept by an earlier version has no check beside it, and still counts.
        Files.write(new File(home, IosLogMirror.STATE).toPath(), ("18\t" + sys + "\n").getBytes(StandardCharsets.UTF_8));
        out = new StringWriter();
        new IosLogMirror(home, out).pass(true);
        check(!out.toString().contains("a new file begins") && out.toString().contains("which is longer"), "old state: " + out);

        // A line cut inside a character is read when it is whole.
        fresh();
        out = new StringWriter();
        m = new IosLogMirror(home, out);
        byte[] line = "héllo wörld\n".getBytes(StandardCharsets.UTF_8);
        put("ikernel.log", "start\n");
        m.pass(true);
        add("ikernel.log", java.util.Arrays.copyOf(line, 2));
        m.pass(false);
        add("ikernel.log", java.util.Arrays.copyOfRange(line, 2, line.length));
        m.pass(false);
        check(out.toString().contains("héllo wörld\n") && out.toString().indexOf('\ufffd') < 0, "a cut line: " + out);
        // One that stays without an end is not kept back for ever.
        add("ikernel.log", "no newline".getBytes(StandardCharsets.UTF_8));
        m.pass(false);
        m.pass(false);
        m.pass(false);
        check(count(out.toString(), "no newline") == 1, "the last line: " + out);

        // Bytes that are no UTF-8, and one line longer than a pass, do not stop it.
        fresh();
        out = new StringWriter();
        m = new IosLogMirror(home, out);
        put("gpu-host.log", "");
        byte[] big = new byte[(4 << 20) + 100];
        java.util.Arrays.fill(big, (byte) 'x');
        big[7] = (byte) 0xff;
        add("gpu-host.log", big);
        add("gpu-host.log", "\nend\n".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 4; i++) m.pass(i == 0);
        check(count(out.toString(), "x") == big.length - 1 && out.toString().endsWith("end\n"), "a very long line");

        // Nothing is written when free space is already below the limit.
        fresh();
        put("ikernel.log", "secret line\n");
        out = new StringWriter();
        new IosLogMirror(home, out).run(Long.MAX_VALUE);
        check(!out.toString().contains("secret line"), "copied although the storage is full");

        // The state is not written again while nothing in the iOS root changes.
        fresh();
        put(sys, "line\n");
        m = new IosLogMirror(home, new StringWriter());
        m.pass(true);
        File state = new File(home, IosLogMirror.STATE);
        check(state.setLastModified(1_000_000_000_000L), "mtime");
        put("ikernel.log", "more\n");
        m.pass(true);
        check(state.lastModified() == 1_000_000_000_000L, "the state is written at every pass");

        // Thousands of crash reports, each looked at every second.
        fresh();
        for (int i = 0; i < 3000; i++) put("root/private/var/mobile/Library/Logs/CrashReporter/app-" + i + ".ips", "crash " + i + "\n");
        m = new IosLogMirror(home, new StringWriter());
        m.pass(true);
        long began = System.nanoTime();
        for (int i = 0; i < 20; i++) m.pass(i % 5 == 0);
        System.out.println("  3000 reports: " + (System.nanoTime() - began) / 20_000_000.0 + " ms a pass");
        System.out.println("IosLogMirrorTest passed");
    }
}
