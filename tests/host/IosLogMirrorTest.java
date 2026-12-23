// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.StringWriter;
import java.nio.file.Files;

public class IosLogMirrorTest {
    static int fails;

    static void has(String what, String text, String part, boolean want) {
        if (text.contains(part) != want) {
            fails++;
            System.out.println("FAIL " + what + ": " + (want ? "lacks" : "has") + " <" + part + "> in <" + text + ">");
        }
    }

    public static void main(String[] a) throws Exception {
        File home = Files.createTempDirectory("ioslog").toFile();
        File ik = new File(home, "ikernel.log");
        Files.write(ik.toPath(), "boot one\n".getBytes());
        File crashDir = new File(home, "root/private/var/mobile/Library/Logs/CrashReporter");
        crashDir.mkdirs();
        StringWriter sw = new StringWriter();
        IosLogMirror m = new IosLogMirror(home, sw);
        m.pass(true);
        has("first read", sw.toString(), "boot one", true);
        has("heading", sw.toString(), "=== iOS: ikernel.log", true);
        int len = sw.toString().length();
        m.pass(false);
        eq("nothing new, nothing written", len, sw.toString().length());
        Files.write(ik.toPath(), "boot one\nline two\n".getBytes());
        m.pass(false);
        has("appended", sw.toString(), "line two", true);
        has("no repeat", sw.toString().replaceFirst("boot one", ""), "boot one", false);
        Files.write(new File(crashDir, "Camera-2026.ips").toPath(), "{\"crash\":1}".getBytes());
        m.pass(true);
        has("crash report found", sw.toString(), "Camera-2026.ips", true);
        has("crash text", sw.toString(), "{\"crash\":1}", true);
        Files.write(ik.toPath(), "next boot\n".getBytes());  // truncated and rewritten
        m.pass(false);
        has("truncation noted", sw.toString(), "dibaca dari awal", true);
        has("new boot text", sw.toString(), "next boot", true);
        Files.write(new File(crashDir, "data.bin").toPath(), "x".getBytes());
        m.pass(true);
        has("other extensions skipped", sw.toString(), "data.bin", false);
        byte[] split = "whole\nhalf \u00e9 done\n".getBytes("UTF-8");
        int inside = "whole\nhalf ".length() + 1;  // between the two bytes of the accented letter
        File part = new File(crashDir, "part.log");
        Files.write(part.toPath(), java.util.Arrays.copyOf(split, inside));
        m.pass(true);
        has("half a line waits", sw.toString(), "half", false);
        Files.write(part.toPath(), split);
        m.pass(false);
        has("then comes whole", sw.toString(), "half \u00e9 done", true);
        System.out.println(fails == 0 ? "IosLogMirrorTest: all passed" : "IosLogMirrorTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }
}
