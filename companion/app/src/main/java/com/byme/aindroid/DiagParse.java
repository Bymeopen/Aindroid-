// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.TreeSet;

/** Pure text helpers of the device report (no Android classes, so a plain JVM test runs them). */
final class DiagParse {
    private DiagParse() {}

    /** What a child's wait status means: a shell-style 128+n is signal n. */
    static String exitMeaning(int status) {
        if (status == 0) return "exit 0 (clean)";
        if (status > 128 && status < 128 + 65) {
            int sig = status - 128;
            String name;
            switch (sig) {
                case 1: name = "SIGHUP"; break;
                case 2: name = "SIGINT"; break;
                case 6: name = "SIGABRT"; break;
                case 7: name = "SIGBUS"; break;
                case 9: name = "SIGKILL"; break;
                case 11: name = "SIGSEGV"; break;
                case 15: name = "SIGTERM"; break;
                default: name = "signal " + sig;
            }
            String why = sig == 9
                    ? " - killed from outside (Android's low-memory killer, phantom-process limit, or the ROM's"
                    + " background manager); not a crash of the process itself"
                    : sig == 11 || sig == 7 || sig == 6 ? " - the process crashed" : "";
            return "status " + status + " = " + name + why;
        }
        return "exit status " + status;
    }

    /** "Key:   123 kB" lines of /proc/meminfo into kB values. */
    static TreeMap<String, Long> meminfo(String text) {
        TreeMap<String, Long> m = new TreeMap<>();
        if (text == null) return m;
        for (String line : text.split("\n")) {
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String[] v = line.substring(colon + 1).trim().split("\\s+");
            try {
                m.put(line.substring(0, colon).trim(), Long.parseLong(v[0]));
            } catch (NumberFormatException | ArrayIndexOutOfBoundsException ignored) {
                // Not a number: not a memory line.
            }
        }
        return m;
    }

    static String mib(long kb) {
        return String.format(Locale.ROOT, "%.0f MiB", kb / 1024.0);
    }

    static String memorySummary(String meminfoText) {
        TreeMap<String, Long> m = meminfo(meminfoText);
        Long total = m.get("MemTotal"), avail = m.get("MemAvailable");
        if (total == null || avail == null) return "unreadable";
        StringBuilder s = new StringBuilder(mib(avail) + " available of " + mib(total));
        Long st = m.get("SwapTotal"), sf = m.get("SwapFree");
        if (st != null && st > 0 && sf != null) s.append(", swap/zram ").append(mib(st - sf)).append(" used of ").append(mib(st));
        else s.append(", no swap");
        return s.toString();
    }

    /** /proc/pressure/memory: the "some" and "full" averages, or a note when the kernel hides them. */
    static String psi(String text) {
        if (text == null || text.trim().isEmpty()) return "unavailable";
        return text.trim().replace("\n", " | ");
    }

    /** One cpufreq policy: its CPUs ("0-1", "2,3") and its top frequency in kHz. */
    static final class Policy {
        final String cpus;
        final long maxKhz;

        Policy(String cpus, long maxKhz) {
            this.cpus = cpus;
            this.maxKhz = maxKhz;
        }
    }

    static int countCpus(String list) {
        int n = 0;
        for (String part : list.trim().split("[,\\s]+")) {
            if (part.isEmpty()) continue;
            try {
                int dash = part.indexOf('-');
                n += dash < 0 ? 1 : Integer.parseInt(part.substring(dash + 1)) - Integer.parseInt(part.substring(0, dash)) + 1;
            } catch (NumberFormatException ignored) {
                // Skip a malformed part.
            }
        }
        return n;
    }

    /**
     * The clusters, fastest first, and how iDroid's rule reads them: the slowest cluster is the
     * efficiency tier (kernel/cpu_topo.h), and a performance set under four CPUs is not pinned
     * (docs/gpu/soc-cpu-placement.md). On a 2 + 6 SoC this reads the six "performance" CPUs as E.
     */
    static String clusters(List<Policy> in) {
        if (in.isEmpty()) return "no cpufreq policies readable";
        List<Policy> p = new ArrayList<>(in);
        Collections.sort(p, (a, b) -> Long.compare(b.maxKhz, a.maxKhz));
        long min = p.get(p.size() - 1).maxKhz, max = p.get(0).maxKhz;
        StringBuilder s = new StringBuilder();
        int pCpus = 0, eCpus = 0;
        for (Policy x : p) {
            int n = countCpus(x.cpus);
            boolean eff = p.size() > 1 && x.maxKhz * 20 <= min * 21;
            if (eff) eCpus += n; else pCpus += n;
            s.append("  cpu ").append(x.cpus).append(": ").append(x.maxKhz / 1000).append(" MHz")
                    .append(eff ? "  (read as E)" : "  (read as P)").append('\n');
        }
        boolean symmetric = max * 10 <= min * 11;
        if (symmetric || p.size() < 2) return "symmetric (no big.LITTLE)\n" + s;
        s.append("  => iDroid reads ").append(pCpus).append(" P + ").append(eCpus).append(" E; frame threads ")
                .append(pCpus >= 4 ? "may be pinned to the P set" : "are NOT pinned (fewer than four P CPUs)").append('\n');
        return s.toString();
    }

    /** Own-UID process names, counted: Android stops an app's children past 32 (phantom processes). */
    static String processCount(List<String> names, int limit) {
        TreeSet<String> distinct = new TreeSet<>(names);
        return names.size() + " processes of this app's UID" + (names.size() > limit ? " (over the " + limit + " limit)" : "")
                + ": " + distinct;
    }

    // ---- Pengurai keluaran perintah shell (M1) ----

    /** Nilai `max_phantom_processes=N` dari `dumpsys activity settings`, atau -1 bila tidak ada. */
    static long phantomLimit(String dumpsysOut) {
        if (dumpsysOut == null) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("max_phantom_processes=(\\d+)").matcher(dumpsysOut);
        if (!m.find()) return -1;
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** `settings get global ...`: "true", "false", "null" (belum diatur) atau kosong. */
    static String flagState(String out) {
        String v = out == null ? "" : out.trim();
        return v.isEmpty() ? "tidak terbaca" : v;
    }

    /** Apakah `dumpsys package` menandai paket DEBUGGABLE. */
    static boolean debuggable(String dumpsysPackage) {
        if (dumpsysPackage == null) return false;
        for (String line : dumpsysPackage.split("\n")) {
            String t = line.trim();
            if ((t.startsWith("flags=[") || t.startsWith("pkgFlags=[")) && t.contains("DEBUGGABLE")) return true;
        }
        return false;
    }

    static String versionName(String dumpsysPackage) {
        if (dumpsysPackage == null) return "";
        for (String line : dumpsysPackage.split("\n")) {
            String t = line.trim();
            if (t.startsWith("versionName=")) return t.substring("versionName=".length());
        }
        return "";
    }

    static int countWords(String s) {
        return s == null || s.trim().isEmpty() ? 0 : s.trim().split("\\s+").length;
    }

    /** Hasil membaca `ps -A -o PID,PPID,USER,NAME`: proses app, proses ikernel utama, dan jumlah proses. */
    static final class IdroidProcs {
        int appPid = -1;
        int mainPid = -1;
        int ikernel;
        int uidProcesses;
        String user = "";
    }

    static IdroidProcs idroidProcs(String psOut) {
        IdroidProcs r = new IdroidProcs();
        if (psOut == null) return r;
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        for (String line : psOut.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 4 || !f[0].matches("\\d+") || !f[1].matches("\\d+")) continue;
            rows.add(f);
            if (f[3].equals("dev.idroid.panel")) {
                r.appPid = Integer.parseInt(f[0]);
                r.user = f[2];
            }
        }
        if (r.appPid < 0) return r;
        for (String[] f : rows) {
            if (!f[2].equals(r.user)) continue;
            r.uidProcesses++;
            if (f[3].equals("libikernel.so")) {
                r.ikernel++;
                if (Integer.parseInt(f[1]) == r.appPid && r.mainPid < 0) r.mainPid = Integer.parseInt(f[0]);
            }
        }
        return r;
    }
}
