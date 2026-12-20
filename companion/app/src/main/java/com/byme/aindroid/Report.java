// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;

/** Laporan perangkat (F3.1) dan status batas phantom (F3.2). Hanya membaca; tidak mengubah apa pun. */
final class Report {
    /** Batas dianggap sudah diangkat bila setidaknya sebesar ini (iOS memakai sekitar 176 proses, M0). */
    static final long LIFTED_MIN = 1000;

    final String text;
    final long phantomLimit;

    private Report(String text, long phantomLimit) {
        this.text = text;
        this.phantomLimit = phantomLimit;
    }

    boolean phantomLifted() {
        return phantomLimit >= LIFTED_MIN;
    }

    static Report build(Shell sh) {
        StringBuilder s = new StringBuilder("Pemeriksaan perangkat ").append(new Date()).append("\n");
        s.append("\n## Perangkat\n");
        for (String k : new String[] {"ro.product.manufacturer", "ro.product.model", "ro.product.device",
                "ro.soc.manufacturer", "ro.soc.model", "ro.board.platform", "ro.build.version.release",
                "ro.build.version.sdk", "ro.build.display.id", "ro.mi.os.version.name"}) {
            String v = run(sh, "getprop", k).trim();
            if (!v.isEmpty()) s.append(k).append(" = ").append(v).append('\n');
        }
        s.append("kernel = ").append(run(sh, "uname", "-r").trim()).append('\n');

        s.append("\n## Memori\n");
        s.append(DiagParse.memorySummary(run(sh, "cat", "/proc/meminfo"))).append('\n');
        s.append("tekanan: ").append(DiagParse.psi(run(sh, "cat", "/proc/pressure/memory"))).append('\n');

        s.append("\n## CPU\n");
        s.append(DiagParse.clusters(cpuPolicies(sh)));

        s.append("\n## Batas phantom process\n");
        long limit = DiagParse.phantomLimit(run(sh, "dumpsys", "activity", "settings"));
        s.append("max_phantom_processes = ").append(limit < 0 ? "tidak terbaca" : Long.toString(limit)).append('\n');
        s.append(Allowlist.PHANTOM_FLAG).append(" = ")
                .append(DiagParse.flagState(run(sh, "settings", "get", "global", Allowlist.PHANTOM_FLAG))).append('\n');
        if (limit < 0) {
            s.append("STATUS: tidak diketahui\n");
        } else if (limit >= LIFTED_MIN) {
            s.append("STATUS: OK, batas sudah diangkat\n");
        } else {
            s.append("STATUS: PERLU TINDAKAN, batas ").append(limit)
                    .append(" terlalu rendah untuk iOS (puluhan hingga ratusan proses); guest dapat dibunuh Android (status 137)\n");
        }

        s.append("\n## iDroid\n");
        String pkg = run(sh, "dumpsys", "package", "dev.idroid.panel");
        if (pkg.trim().isEmpty() || !pkg.contains("versionName")) {
            s.append("dev.idroid.panel tidak terbaca atau tidak terpasang\n");
        } else {
            s.append("versi = ").append(DiagParse.versionName(pkg)).append('\n');
            s.append("debuggable = ").append(DiagParse.debuggable(pkg)).append('\n');
            DiagParse.IdroidProcs p = DiagParse.idroidProcs(run(sh, "ps", "-A", "-o", "PID,PPID,USER,NAME"));
            if (p.appPid < 0) {
                s.append("app tidak berjalan\n");
            } else {
                s.append("app berjalan (pid ").append(p.appPid).append(")\n");
                s.append("proses ikernel = ").append(p.ikernel).append(", proses pada UID yang sama = ")
                        .append(p.uidProcesses).append('\n');
                s.append(p.mainPid < 0 ? "guest tidak berjalan (tidak ada ikernel utama)\n"
                        : "guest berjalan (ikernel utama pid " + p.mainPid + ")\n");
            }
        }
        return new Report(s.toString(), limit);
    }

    private static List<DiagParse.Policy> cpuPolicies(Shell sh) {
        List<DiagParse.Policy> out = new ArrayList<>();
        String dir = run(sh, "ls", "/sys/devices/system/cpu/cpufreq");
        List<String> names = new ArrayList<>();
        for (String n : dir.split("\\s+")) if (n.matches("policy[0-9]+")) names.add(n);
        Collections.sort(names);
        for (String n : names) {
            String base = "/sys/devices/system/cpu/cpufreq/" + n + "/";
            String cpus = run(sh, "cat", base + "related_cpus").trim();
            String khz = run(sh, "cat", base + "cpuinfo_max_freq").trim();
            try {
                out.add(new DiagParse.Policy(cpus, Long.parseLong(khz)));
            } catch (NumberFormatException ignored) {
                // Klaster yang frekuensinya tidak terbaca dilewati.
            }
        }
        return out;
    }

    private static String run(Shell sh, String... argv) {
        try {
            Shell.Result r = sh.run(argv);
            return r.ok() ? r.out : "";
        } catch (IOException e) {
            return "";
        }
    }
}
