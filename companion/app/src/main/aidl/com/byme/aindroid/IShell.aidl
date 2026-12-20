// SPDX-License-Identifier: GPL-3.0-or-later
package com.byme.aindroid;

interface IShell {
    // Kode 16777114 dicadangkan Shizuku untuk menghancurkan layanan pengguna.
    void destroy() = 16777114;

    // Menjalankan satu perintah (tanpa shell) sebagai uid shell. Hasil: {kode keluar, stdout, stderr}.
    String[] run(in String[] argv, int timeoutMs) = 1;
}
