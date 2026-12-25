// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * "Check the device": what Android and the ROM say about memory, killing, background limits and
 * CPUs, for a report on why the guest was killed (status 137 is SIGKILL from outside). Every
 * probe is guarded: a field that cannot be read says so and the report goes on.
 */
final class DeviceReport {
    private static final String[] PROPS = {
        "ro.build.version.incremental", "ro.build.fingerprint", "ro.miui.ui.version.name", "ro.mi.os.version.name",
        "ro.mi.os.version.code", "ro.product.marketname", "ro.boot.hardware.sku", "ro.board.platform",
        "ro.hardware.vulkan", "ro.hardware.egl", "ro.vendor.qti.va_aosp.support", "persist.sys.miui_optimization",
    };

    private DeviceReport() {}

    static String build(Context c) {
        StringBuilder s = new StringBuilder("# Device check ").append(new Date()).append("\n\n");
        s.append(SettingsActivity.device(c)).append('\n');
        section(s, "System properties");
        for (String p : PROPS) {
            String v = prop(p);
            if (!v.isEmpty()) s.append(p).append(" = ").append(v).append('\n');
        }
        section(s, "Memory");
        s.append("/proc/meminfo: ").append(DiagParse.memorySummary(read("/proc/meminfo", 8192))).append('\n');
        s.append("/proc/pressure/memory: ").append(DiagParse.psi(read("/proc/pressure/memory", 512))).append('\n');
        try {
            ActivityManager am = c.getSystemService(ActivityManager.class);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            s.append("ActivityManager: avail ").append(mi.availMem >> 20).append(" MiB, low-memory threshold ")
                    .append(mi.threshold >> 20).append(" MiB, lowMemory=").append(mi.lowMemory).append('\n');
            s.append("memory class ").append(am.getMemoryClass()).append(" MB, large ").append(am.getLargeMemoryClass())
                    .append(" MB, backgroundRestricted=").append(android.os.Build.VERSION.SDK_INT >= 28 ? am.isBackgroundRestricted() : "n/a").append('\n');
        } catch (RuntimeException e) {
            s.append("ActivityManager: ").append(e).append('\n');
        }
        section(s, "Background limits");
        try {
            s.append("ignoring battery optimizations: ")
                    .append(c.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(c.getPackageName())).append('\n');
        } catch (RuntimeException e) {
            s.append("battery optimizations: ").append(e).append('\n');
        }
        try {
            s.append("standby bucket: ").append(android.os.Build.VERSION.SDK_INT >= 28 ? c.getSystemService(UsageStatsManager.class).getAppStandbyBucket() : -1)
                    .append(" (5 exempted, 10 active, 20 working set, 30 frequent, 40 rare, 45 restricted)\n");
        } catch (RuntimeException e) {
            s.append("standby bucket: ").append(e).append('\n');
        }
        s.append("phantom monitor flag settings_enable_monitor_phantom_procs = ")
                .append(Settings.Global.getString(c.getContentResolver(), "settings_enable_monitor_phantom_procs")).append('\n');
        s.append("phantom state (Setup): ").append(Setup.phantom(c)).append('\n');
        // The 32-process limit only applies while Android's phantom monitor is on.
        String monitorFlag = Settings.Global.getString(c.getContentResolver(), "settings_enable_monitor_phantom_procs");
        boolean monitored = !"false".equalsIgnoreCase(monitorFlag);
        s.append(ownProcesses(monitored)).append(monitored ? "" : " (monitor phantom dimatikan: batas 32 tidak berlaku)").append('\n');
        section(s, "Why the app's processes ended (ApplicationExitInfo, newest first)");
        exits(c, s);
        section(s, "CPU clusters");
        s.append(DiagParse.clusters(policies())).append('\n');
        s.append("online: ").append(read("/sys/devices/system/cpu/online", 64).trim()).append('\n');
        return s.toString();
    }

    private static void section(StringBuilder s, String name) {
        s.append("\n## ").append(name).append('\n');
    }

    private static void exits(Context c, StringBuilder s) {
        if (android.os.Build.VERSION.SDK_INT < 30) return;  // ApplicationExitInfo: Android 11
        try {
            List<ApplicationExitInfo> list = c.getSystemService(ActivityManager.class)
                    .getHistoricalProcessExitReasons(c.getPackageName(), 0, 12);
            if (list.isEmpty()) s.append("none recorded\n");
            for (ApplicationExitInfo e : list) {
                s.append(new Date(e.getTimestamp())).append("  ").append(e.getProcessName()).append("  pid ").append(e.getPid())
                        .append("  reason ").append(reason(e.getReason())).append("  status ").append(e.getStatus())
                        .append("  importance ").append(e.getImportance()).append("  pss ").append(e.getPss())
                        .append(" kB  rss ").append(e.getRss()).append(" kB  ").append(e.getDescription()).append('\n');
            }
        } catch (RuntimeException e) {
            s.append("unavailable: ").append(e).append('\n');
        }
    }

    static String reason(int r) {
        switch (r) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_ANR: return "ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INITIALIZATION_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER";
            case ApplicationExitInfo.REASON_FREEZER: return "FREEZER";
            case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "PACKAGE_STATE_CHANGE";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "PACKAGE_UPDATED";
            default: return "reason " + r;
        }
    }

    private static List<DiagParse.Policy> policies() {
        List<DiagParse.Policy> out = new ArrayList<>();
        File[] dirs = new File("/sys/devices/system/cpu/cpufreq").listFiles((d, n) -> n.startsWith("policy"));
        if (dirs == null) return out;
        for (File d : dirs) {
            String cpus = read(new File(d, "related_cpus").getPath(), 128).trim();
            String khz = read(new File(d, "cpuinfo_max_freq").getPath(), 32).trim();
            try {
                out.add(new DiagParse.Policy(cpus, Long.parseLong(khz)));
            } catch (NumberFormatException ignored) {
                // A policy whose top frequency cannot be read (offline CPU) is left out.
            }
        }
        return out;
    }

    /** Own-UID processes by `ps -u` (a walk of all of /proc takes seconds as an app user, AGENTS.md). */
    private static String ownProcesses(boolean monitored) {
        List<String> names = new ArrayList<>();
        try {
            Process p = new ProcessBuilder("ps", "-o", "pid=,name=", "-u", String.valueOf(android.os.Process.myUid()))
                    .redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) {
                    String[] f = line.trim().split("\\s+", 2);
                    if (f.length == 2 && Character.isDigit(f[0].charAt(0)) && !f[1].equals("ps")) {
                        names.add(f[1].substring(f[1].lastIndexOf('/') + 1));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return "processes of this app's UID: unavailable (" + e + ")";
        }
        return DiagParse.processCount(names, monitored ? 32 : Integer.MAX_VALUE);
    }

    private static String prop(String key) {
        try {
            Process p = new ProcessBuilder("getprop", key).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = r.readLine();
                return line == null ? "" : line.trim();
            }
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private static String read(String path, int max) {
        try (FileInputStream in = new FileInputStream(path)) {
            byte[] b = new byte[max];
            int n = in.read(b);
            return n <= 0 ? "" : new String(b, 0, n, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}
