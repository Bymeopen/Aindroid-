// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

/**
 * Daftar putih perintah (PRD N7). Hanya bentuk yang dikenal yang boleh dijalankan sebagai uid shell;
 * tidak ada shell, tanda sambung, atau teks bebas dari pengguna.
 */
final class Allowlist {
    static final String PHANTOM_FLAG = "settings_enable_monitor_phantom_procs";
    static final String PHANTOM_LIMIT_MAX = "2147483647";

    private Allowlist() {}

    static boolean allowed(String[] a) {
        if (a == null || a.length == 0) return false;
        for (String s : a) if (s == null || s.indexOf('\0') >= 0) return false;
        switch (a[0]) {
            case "getprop": return a.length == 2 && a[1].matches("[A-Za-z0-9._-]+");
            case "uname": return a.length == 2 && a[1].equals("-r");
            case "pidof": return a.length == 2 && a[1].equals("libikernel.so");
            case "ps": return a.length == 4 && a[1].equals("-A") && a[2].equals("-o") && a[3].equals("PID,PPID,USER,NAME");
            case "ls": return a.length == 2 && a[1].equals("/sys/devices/system/cpu/cpufreq");
            case "cat": return a.length == 2 && okPath(a[1]);
            case "dumpsys":
                return (a.length == 3 && a[1].equals("package") && a[2].equals("dev.idroid.panel"))
                        || (a.length == 3 && a[1].equals("activity") && a[2].equals("settings"));
            case "settings":
                return (a.length == 4 && a[1].equals("get") && a[2].equals("global") && a[3].equals(PHANTOM_FLAG))
                        || (a.length == 5 && a[1].equals("put") && a[2].equals("global") && a[3].equals(PHANTOM_FLAG)
                        && a[4].equals("false"));
            case "device_config":
                return (a.length == 3 && a[1].equals("set_sync_disabled_for_tests") && a[2].equals("persistent"))
                        || (a.length == 5 && a[1].equals("put") && a[2].equals("activity_manager")
                        && a[3].equals("max_phantom_processes") && a[4].equals(PHANTOM_LIMIT_MAX));
            default: return false;
        }
    }

    private static boolean okPath(String p) {
        if (p.contains("..")) return false;
        return p.equals("/proc/meminfo") || p.equals("/proc/pressure/memory")
                || p.matches("/sys/devices/system/cpu/cpufreq/policy[0-9]+/(related_cpus|cpuinfo_max_freq)")
                || p.equals("/sys/devices/system/cpu/online");
    }
}
