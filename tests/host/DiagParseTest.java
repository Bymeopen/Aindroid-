// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;

public class DiagParseTest {
    static int fails;

    static void eq(String what, Object want, Object got) {
        if (!want.equals(got)) {
            fails++;
            System.out.println("FAIL " + what + ": want <" + want + "> got <" + got + ">");
        }
    }

    static void has(String what, String text, String part) {
        if (!text.contains(part)) {
            fails++;
            System.out.println("FAIL " + what + ": <" + text + "> lacks <" + part + ">");
        }
    }

    public static void main(String[] a) {
        has("137", DiagParse.exitMeaning(137), "SIGKILL");
        has("137 outside", DiagParse.exitMeaning(137), "killed from outside");
        has("139", DiagParse.exitMeaning(139), "crashed");
        eq("0", "exit 0 (clean)", DiagParse.exitMeaning(0));
        eq("small", "exit status 3", DiagParse.exitMeaning(3));

        String mem = "MemTotal:       11348984 kB\nMemFree: 100 kB\nMemAvailable:    3568056 kB\nSwapTotal: 8388604 kB\nSwapFree: 4194300 kB\n";
        eq("mem", "3484 MiB available of 11083 MiB, swap/zram 4096 MiB used of 8192 MiB", DiagParse.memorySummary(mem));
        eq("noswap", "1 MiB available of 2 MiB, no swap", DiagParse.memorySummary("MemTotal: 2048 kB\nMemAvailable: 1024 kB\n"));
        eq("bad", "unreadable", DiagParse.memorySummary("garbage"));
        eq("psi", "some avg10=0.00 | full avg10=0.00", DiagParse.psi("some avg10=0.00\nfull avg10=0.00\n"));
        eq("psi none", "unavailable", DiagParse.psi(""));

        eq("cpus", 8, DiagParse.countCpus("0-7"));
        eq("cpus2", 3, DiagParse.countCpus("0,2-3"));

        // Snapdragon 8 Elite Gen 5 (SM8850): the log says "2 P, 6 E".
        String sm8850 = DiagParse.clusters(Arrays.asList(
                new DiagParse.Policy("0-5", 3630000), new DiagParse.Policy("6-7", 4608000)));
        has("sm8850 P", sm8850, "iDroid reads 2 P + 6 E");
        has("sm8850 pin", sm8850, "NOT pinned");
        // SM8735: six P, two E.
        String sm8735 = DiagParse.clusters(Arrays.asList(
                new DiagParse.Policy("0-1", 2035000), new DiagParse.Policy("2-3", 2800000),
                new DiagParse.Policy("4-6", 3000000), new DiagParse.Policy("7", 3210000)));
        has("sm8735", sm8735, "may be pinned");
        has("sym", DiagParse.clusters(Arrays.asList(new DiagParse.Policy("0-3", 2000000), new DiagParse.Policy("4-7", 2050000))), "symmetric");
        has("empty", DiagParse.clusters(java.util.Collections.emptyList()), "no cpufreq");

        has("procs", DiagParse.processCount(Arrays.asList("a", "b"), 32), "2 processes");
        System.out.println(fails == 0 ? "DiagParseTest: all passed" : "DiagParseTest: " + fails + " failed");
        System.exit(fails == 0 ? 0 : 1);
    }
}
