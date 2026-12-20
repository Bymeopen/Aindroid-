# Milestone 0: uji asumsi PRD pendamping (jalankan di Shizuku shell, satu per kirim)

Catat hasil di kolom "Hasil" lalu perbarui bagian 9 PRD.

| # | Menguji | Perintah | Lulus bila |
| --- | --- | --- | --- |
| 1 | D1: iDroid debuggable | `dumpsys package dev.idroid.panel \| grep -iE "versionName\|flags="` | `flags=` memuat `DEBUGGABLE` |
| 2 | D1: run-as jalan | `run-as dev.idroid.panel id` | keluar `uid=...(u0_a...)` |
| 3 | Hard link diizinkan | lihat blok A | `cat` menampilkan `ok` dan inode sama |
| 4 | Deteksi proses ikernel (iOS HARUS berjalan) | `ps -A -o PID,NAME \| grep -i ikernel` | ada baris `libikernel.so` |
| 5 | Baca batas phantom | `dumpsys activity settings \| grep max_phantom_processes` | angka tampil (sudah terbukti) |

## Blok A (uji hard link, aman, hanya berkas uji)
```
run-as dev.idroid.panel sh -c 'mkdir -p files/firmware-keep && echo ok > files/firmware/zz-test && ln files/firmware/zz-test files/firmware-keep/zz-test && ls -li files/firmware/zz-test files/firmware-keep/zz-test && rm files/firmware/zz-test && cat files/firmware-keep/zz-test'
```
Bersihkan setelahnya: `run-as dev.idroid.panel rm -r files/firmware-keep`

## Uji B: kapan firmware dihapus (butuh unduhan baru, ~11 GB; lakukan saat memang reinstall)
Jalankan sebelum menekan Unduh di iDroid, biarkan sampai instalasi selesai:
```
while true; do date; run-as dev.idroid.panel ls -la files/firmware; sleep 30; done
```
Catat: kapan file anggota muncul, kapan hilang, dan tahap iDroid saat itu. Jawaban ini menentukan
apakah hard link (F1.1) cukup.

## Hasil (20 Des 2026, Xiaomi 17, beta 0.11.0-30-ge74136f)
- Uji 1: LULUS (`DEBUGGABLE`).
- Uji 2: LULUS (`uid=10545(u0_a545)`, konteks `runas_app`, grup memuat `log` dan `readproc`).
- Uji 3: GAGAL (`ln: cannot create hard link ... Permission denied`). Desain F1.1 diganti.
  Tinggalan uji: `files/firmware/zz-test` dan `files/firmware-keep/` perlu dibersihkan.
- Uji 4: LULUS lewat UID. `ps -A -o PID,USER,NAME | grep u0_a545` dengan iOS menyala memberi
  176 baris: 173 `libikernel.so`, 1 `libgpuhost.so`, 1 `libidroidrelay.so`, 1 `dev.idroid.panel`.
  Pencocokan nama `grep -i ikernel` sekali menghasilkan kosong (exit 1); penyebab belum pasti.
- Uji 5: lulus (batas phantom terbaca; setelah diangkat 2147483647).
- Pembersihan uji hard link: `zz-test` terhapus; `firmware-keep` sudah tidak ada (hilangnya tidak
  dijelaskan).
