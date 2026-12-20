// SPDX-License-Identifier: GPL-3.0-or-later

package com.byme.aindroid;

import java.io.IOException;

/** Mengangkat batas phantom process (F3.2): tiga perintah, lalu membaca ulang nilainya. */
final class PhantomFix {
    private PhantomFix() {}

    /** Hasil: kalimat untuk pengguna. `lifted[0]` diisi true bila nilai baru terbaca sudah cukup besar. */
    static String apply(Shell sh, boolean[] lifted) {
        lifted[0] = false;
        String[][] steps = {
            {"device_config", "set_sync_disabled_for_tests", "persistent"},
            {"device_config", "put", "activity_manager", "max_phantom_processes", Allowlist.PHANTOM_LIMIT_MAX},
            {"settings", "put", "global", Allowlist.PHANTOM_FLAG, "false"},
        };
        StringBuilder log = new StringBuilder();
        try {
            for (String[] step : steps) {
                Shell.Result r = sh.run(step);
                if (!r.ok()) {
                    return log.append("Gagal pada: ").append(String.join(" ", step)).append(" (kode ").append(r.exit)
                            .append(") ").append(r.err.trim()).append(
                            "\nPada Xiaomi/Redmi/POCO aktifkan dulu 'USB debugging (Pengaturan keamanan)' di Opsi Pengembang.")
                            .toString();
                }
            }
            long now = DiagParse.phantomLimit(sh.run("dumpsys", "activity", "settings").out);
            lifted[0] = now >= Report.LIFTED_MIN;
            return log.append(lifted[0] ? "Berhasil: max_phantom_processes = " + now
                    : "Perintah berjalan tetapi nilai terbaca " + (now < 0 ? "tidak diketahui" : Long.toString(now)))
                    .append("\nNilai ini dapat kembali ke 32 setelah ponsel di-restart; periksa lagi sesudahnya.").toString();
        } catch (IOException e) {
            return "Gagal menjalankan perintah: " + e.getMessage();
        }
    }
}
