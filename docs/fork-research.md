# Riset fork iDroid (19 Des 2026) untuk Xiaomi 17 (SM8850)

Metode: pencarian repositori GitHub (`search/repositories`) dan clone dangkal (60 commit,
tanpa blob) untuk membaca riwayat. Daftar fork resmi (`/forks`) tidak bisa diakses dari sesi
ini, jadi **jumlah total fork tidak diketahui**; pencarian "idroid fork:true" memberi 2.389
repo, termasuk yang tidak terkait (iDroidik, touch4-idroid, dll.). Yang diperiksa hanya
sampel yang relevan. Isi kode tiap fork tidak diaudit baris demi baris.

## Tidak ditemukan
Tidak ada fork yang menyebut SM8850, Adreno 840, Snapdragon 8 Elite Gen 5, HyperOS, atau
"Xiaomi 17" (pencarian nama/deskripsi, bukan pencarian kode).

## Fork yang relevan
| Fork | Isi (dari riwayat/README) | Relevansi |
| --- | --- | --- |
| hetianming/iDroid-Android | "Mode performa big-core": mem-patch 2 immediate di `libgpuhost` (`cmp #4->#2`, `cmp #2->#1`) agar frame thread di-pin pada SoC 2P+6E. Klaim: OnePlus 2P+6E naik dari median ~42 fps ke 60-100 fps (klaim README, tidak diverifikasi). Default mati, ada peringatan. | Sama dengan temuan kita: log Xiaomi 17 menulis "P set is 2 of 8 CPUs: fewer than four". |
| nako-arkrin/idroid-fuxi | Adreno 740 (Xiaomi 13): gating alamat 64-bit, output shader per kapabilitas. | Xiaomi, tapi Adreno lama. |
| xhaozhuo-eng/fk-iPhoneDuo, jaredwang/iDroid | Xiaomi 18 Fold, profil guest iPhone Duo (V68AP). | Porting guest, bukan perbaikan SM8850. |
| crisazas/DarwinKMS (57 bintang) | macOS 27.2.1 + mode DRM/KMS di Galaxy S25; mem-merge banyak commit upstream. | Tidak terkait bug Anda. |
| 0xkabeno2/iDroid-Lite, wangzi5151/iDroid-Lite | Untuk chip Armv8.2 tanpa PAuth; "shed guest processes earlier"; Share logs. | Gagasan log/shed memori. |
| Fiki-io/iDroid-MT6878 | "jetsam backoff", adaptive audio. 1 commit. | Gagasan jetsam. |
| hmascs/iDroid-plus | Mengganti package name menjadi `com.antutu.ABenchMark` agar ROM Tiongkok memberi performa lebih. | **Tidak disarankan**: meniru package app lain, soal merek dan keamanan; efeknya tidak terverifikasi. |
| CodeByArnob/iDroid, lqy20111226pm-arch/iDroid-Plus, NikOneQ/iDroid-Duo | Fork rebrand dengan banyak merge upstream; hardening DNS/IPC, diagnostik GPU. | Tidak ada perbaikan khusus Xiaomi 17. |

## Temuan yang mengoreksi analisis sebelumnya
- Baris `jetsam: ... shed at memory level 20` lalu `ended without notice: host signal 9`
  adalah **perilaku sengaja ikernel** (commit upstream `fe1fea6`, #508: guest process dilepas
  saat tekanan memori host). Itu bukan kill dari Android. Di log Anda yang dilepas hanya
  widget/poster extension, dengan tersedia 3,5 GB dari 11,3 GB.
- Crash Camera.app (`setAlphaTestReferenceValue:`) sudah diperbaiki di main upstream
  (patch 17 Des) dan ada di APK beta, bukan di v0.10.
- Status 137 pada ikernel itu sendiri (guest keluar setelah 165 dtk) masih belum terjelaskan.

## Klasifikasi CPU
`kernel/cpu_topo.h`: klaster paling lambat otomatis dibaca E (dalam 5% dari frekuensi
minimum). Pada SM8850 (2 core ~4,6 GHz + 6 core ~3,6 GHz) hasilnya 2P + 6E, jadi iOS melihat
2 core performa saja dan frame thread GPU tidak di-pin (`< 4`). Ini disengaja untuk 2P+6E,
dan menurut fork hetianming bisa merugikan pada chip yang 6 core "E"-nya sebenarnya cepat.
