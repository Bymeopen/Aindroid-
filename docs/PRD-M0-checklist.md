# Milestone 0: uji asumsi PRD pendamping

Jalankan di Shizuku shell, satu perintah per kirim. Perintah ada di blok kode (bukan di tabel)
supaya bisa disalin apa adanya.

## Uji 1: iDroid debuggable
```
dumpsys package dev.idroid.panel | grep -iE "versionName|flags="
```
Lulus bila `flags=` memuat `DEBUGGABLE`.

## Uji 2: run-as jalan
```
run-as dev.idroid.panel id
```
Lulus bila keluar `uid=...(u0_a...)`.

## Uji 3: hard link (MENGUBAH data iDroid; jalankan hanya bila perlu)
Rantai `&&` berhenti di langkah yang gagal dan **tidak** membersihkan sisa. Versi ini selalu
membersihkan, apa pun hasilnya:
```
run-as dev.idroid.panel sh -c 'mkdir -p files/firmware-keep; echo ok > files/firmware/zz-test; ln files/firmware/zz-test files/firmware-keep/zz-test && ls -li files/firmware/zz-test files/firmware-keep/zz-test; rm -f files/firmware/zz-test; rm -rf files/firmware-keep'
```
Lulus bila `ls -li` menampilkan dua baris dengan nomor inode yang sama.

## Uji 4: deteksi proses ikernel (iOS HARUS berjalan)
```
pidof libikernel.so
```
```
ps -A -o PID,PPID,USER,NAME | grep -E "dev.idroid|libikernel" | head -5
```
Lulus bila `pidof` mencetak PID dan proses `libikernel.so` pertama berinduk proses `dev.idroid.panel`.

## Uji 5: batas phantom
```
dumpsys activity settings | grep max_phantom_processes
```

## Uji B: kapan firmware dihapus (butuh unduhan ~11 GB baru)
Jalankan sebelum menekan Unduh dan biarkan sampai instalasi selesai:
```
while true; do date; run-as dev.idroid.panel ls -la files/firmware; sleep 30; done
```

## Hasil (20 Des 2026, Xiaomi 17, beta 0.11.0-30-ge74136f)
- Uji 1: LULUS (`DEBUGGABLE`).
- Uji 2: LULUS (`uid=10545(u0_a545)`, konteks `runas_app`, grup memuat `log` dan `readproc`).
- Uji 3: GAGAL (`ln: ... Permission denied`; penyebab pasti tidak diketahui). Desain hard link
  dibuang. Skrip lama meninggalkan `zz-test`; sudah dibersihkan. `firmware-keep` hilang sendiri
  (sebabnya tidak diketahui).
- Uji 4: LULUS. `pidof libikernel.so` mengembalikan 172 PID. Pohon: `dev.idroid.panel` (19648) ->
  `libikernel.so` (19819, `Name: launchd`) -> proses iOS lain. `cmdline` terbaca lewat `run-as`
  dan berakhir `/sbin/launchd`. Satu `grep -i ikernel` awal kosong (kemungkinan iOS belum menyala).
- Uji 5: LULUS (nilai 32 sebelum diangkat, 2147483647 sesudahnya).
- RSS gabungan semua proses (9469 MB) bukan pemakaian memori: halaman bersama terhitung berulang.
- Uji B: belum dilakukan.

## Keputusan
- F2 (log) dan F3 (penyebab guest mati): GO ke Milestone 1.
- F1 (ekspor firmware): TUNDA sampai Uji B menjawab kapan firmware dihapus.
