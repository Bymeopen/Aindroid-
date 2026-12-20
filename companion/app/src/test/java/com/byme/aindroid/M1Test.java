// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

public class M1Test {
    // Cuplikan nyata dari Xiaomi 17 (20 Des 2026): `ps -A -o PID,PPID,USER,NAME` dengan iOS menyala.
    static final String PS = "  PID  PPID USER         NAME\n"
            + " 1000     1 root         init\n"
            + "19648  2631 u0_a545      dev.idroid.panel\n"
            + "19742 19648 u0_a545      libgpuhost.so\n"
            + "19767 19648 u0_a545      libidroidrelay.so\n"
            + "19819 19648 u0_a545      libikernel.so\n"
            + "19938 19819 u0_a545      libikernel.so\n"
            + "19941 19819 u0_a545      libikernel.so\n"
            + "20000  2631 u0_a100      com.other.app\n";
    static final String PKG = "    versionName=0.11.0-30-ge74136f\n"
            + "    flags=[ DEBUGGABLE HAS_CODE ALLOW_CLEAR_USER_DATA ]\n"
            + "    pkgFlags=[ DEBUGGABLE HAS_CODE ALLOW_CLEAR_USER_DATA ]\n";

    static final class Fake implements Shell {
        final Map<String, String> out = new HashMap<>();
        final java.util.List<String> calls = new java.util.ArrayList<>();
        String failOn;

        Fake with(String cmd, String text) {
            out.put(cmd, text);
            return this;
        }

        @Override
        public Result run(String... argv) throws IOException {
            String key = String.join(" ", argv);
            calls.add(key);
            if (!Allowlist.allowed(argv)) throw new IOException("tidak diizinkan: " + key);
            if (key.equals(failOn)) return new Result(1, "", "ditolak");
            String t = out.get(key);
            return t == null ? new Result(1, "", "tidak ada") : new Result(0, t, "");
        }
    }

    static Fake device(String limit) {
        return new Fake()
                .with("getprop ro.product.model", "25113PN0EG\n")
                .with("getprop ro.board.platform", "canoe\n")
                .with("uname -r", "6.12.69-android16-6\n")
                .with("cat /proc/meminfo", "MemTotal: 11348984 kB\nMemAvailable: 3568056 kB\nSwapTotal: 0 kB\nSwapFree: 0 kB\n")
                .with("cat /proc/pressure/memory", "some avg10=0.00\nfull avg10=0.00\n")
                .with("ls /sys/devices/system/cpu/cpufreq", "policy0\npolicy6\n")
                .with("cat /sys/devices/system/cpu/cpufreq/policy0/related_cpus", "0 1 2 3 4 5\n")
                .with("cat /sys/devices/system/cpu/cpufreq/policy0/cpuinfo_max_freq", "3630000\n")
                .with("cat /sys/devices/system/cpu/cpufreq/policy6/related_cpus", "6 7\n")
                .with("cat /sys/devices/system/cpu/cpufreq/policy6/cpuinfo_max_freq", "4608000\n")
                .with("dumpsys activity settings", "  max_phantom_processes=" + limit + "\n")
                .with("settings get global settings_enable_monitor_phantom_procs", "null\n")
                .with("dumpsys package dev.idroid.panel", PKG)
                .with("ps -A -o PID,PPID,USER,NAME", PS);
    }

    @Test
    public void parsePhantomAndPackage() {
        assertEquals(32, DiagParse.phantomLimit("x\n  max_phantom_processes=32\ny"));
        assertEquals(2147483647L, DiagParse.phantomLimit("  max_phantom_processes=2147483647"));
        assertEquals(-1, DiagParse.phantomLimit("nothing"));
        assertEquals(-1, DiagParse.phantomLimit(null));
        assertTrue(DiagParse.debuggable(PKG));
        assertFalse(DiagParse.debuggable("    flags=[ HAS_CODE ]\n"));
        assertEquals("0.11.0-30-ge74136f", DiagParse.versionName(PKG));
    }

    @Test
    public void findsMainIkernelByParent() {
        DiagParse.IdroidProcs p = DiagParse.idroidProcs(PS);
        assertEquals(19648, p.appPid);
        assertEquals(19819, p.mainPid);
        assertEquals(3, p.ikernel);
        assertEquals(6, p.uidProcesses);  // app, gpuhost, relay, 3 ikernel; proses UID lain tidak dihitung
        assertEquals(-1, DiagParse.idroidProcs("19648 1 u0_a545 other\n").appPid);
        assertEquals(-1, DiagParse.idroidProcs("19648 1 u0_a545 dev.idroid.panel\n").mainPid);
    }

    @Test
    public void reportFlagsLowLimitAsNeedingAction() {
        Report r = Report.build(device("32"));
        assertEquals(32, r.phantomLimit);
        assertFalse(r.phantomLifted());
        assertTrue(r.text, r.text.contains("PERLU TINDAKAN"));
        assertTrue(r.text, r.text.contains("guest berjalan (ikernel utama pid 19819)"));
        assertTrue(r.text, r.text.contains("debuggable = true"));
        assertTrue(r.text, r.text.contains("2 P + 6 E"));
    }

    @Test
    public void reportOkWhenLimitLifted() {
        Report r = Report.build(device("2147483647"));
        assertTrue(r.phantomLifted());
        assertTrue(r.text, r.text.contains("STATUS: OK"));
    }

    @Test
    public void reportSurvivesMissingData() {
        Report r = Report.build(new Fake());
        assertEquals(-1, r.phantomLimit);
        assertTrue(r.text, r.text.contains("tidak diketahui"));
        assertTrue(r.text, r.text.contains("tidak terbaca atau tidak terpasang"));
    }

    @Test
    public void allowlistAcceptsOnlyKnownCommands() {
        assertTrue(Allowlist.allowed(new String[] {"pidof", "libikernel.so"}));
        assertTrue(Allowlist.allowed(new String[] {"cat", "/proc/meminfo"}));
        assertTrue(Allowlist.allowed(new String[] {"device_config", "put", "activity_manager", "max_phantom_processes", "2147483647"}));
        assertFalse(Allowlist.allowed(new String[] {"device_config", "put", "activity_manager", "max_phantom_processes", "5"}));
        assertFalse(Allowlist.allowed(new String[] {"cat", "/data/data/dev.idroid.panel/files/root/x"}));
        assertFalse(Allowlist.allowed(new String[] {"cat", "/proc/../data/x"}));
        assertFalse(Allowlist.allowed(new String[] {"sh", "-c", "id"}));
        assertFalse(Allowlist.allowed(new String[] {"rm", "-rf", "/"}));
        assertFalse(Allowlist.allowed(new String[] {"settings", "put", "global", "adb_enabled", "0"}));
        assertFalse(Allowlist.allowed(new String[] {"getprop", "a b"}));
        assertFalse(Allowlist.allowed(new String[] {}));
        assertFalse(Allowlist.allowed(null));
    }

    @Test
    public void phantomFixRunsThreeCommandsThenVerifies() {
        Fake f = device("2147483647");
        f.with("device_config set_sync_disabled_for_tests persistent", "")
                .with("device_config put activity_manager max_phantom_processes 2147483647", "")
                .with("settings put global settings_enable_monitor_phantom_procs false", "");
        boolean[] lifted = new boolean[1];
        String msg = PhantomFix.apply(f, lifted);
        assertTrue(msg, lifted[0]);
        assertEquals(4, f.calls.size());
        assertEquals("dumpsys activity settings", f.calls.get(3));
        assertTrue(msg, msg.contains("Berhasil"));
    }

    @Test
    public void phantomFixStopsAtFirstFailureWithXiaomiHint() {
        Fake f = device("32");
        f.with("device_config set_sync_disabled_for_tests persistent", "")
                .with("device_config put activity_manager max_phantom_processes 2147483647", "")
                .with("settings put global settings_enable_monitor_phantom_procs false", "");
        f.failOn = "device_config put activity_manager max_phantom_processes 2147483647";
        boolean[] lifted = new boolean[1];
        String msg = PhantomFix.apply(f, lifted);
        assertFalse(lifted[0]);
        assertEquals(2, f.calls.size());
        assertTrue(msg, msg.contains("USB debugging"));
    }

    @Test
    public void phantomFixReportsValueNotChanged() {
        Fake f = device("32");
        f.with("device_config set_sync_disabled_for_tests persistent", "")
                .with("device_config put activity_manager max_phantom_processes 2147483647", "")
                .with("settings put global settings_enable_monitor_phantom_procs false", "");
        boolean[] lifted = new boolean[1];
        String msg = PhantomFix.apply(f, lifted);
        assertFalse(lifted[0]);
        assertTrue(msg, msg.contains("nilai terbaca 32"));
    }
}
