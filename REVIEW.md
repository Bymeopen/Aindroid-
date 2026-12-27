<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Tinjauan keamanan aiDroid (27 Des 2026)

## Profil
aiDroid (`com.byme.aindroid`), fork iDroid: menjalankan iOS di Android tanpa root. Java tanpa Gradle + C/JNI,
kernel `ikernel` C++20, `tools/fwprep` Go, komponen iOS arm64e (perlu Mac). Izin: kamera, mikrofon, lokasi, Bluetooth.
Build `scripts/build-apk.sh`; tes `tests/host`, `tests/android`, `tools/fwprep/with-apfs.sh test ./...`.
Aset: data iOS pengguna, berkas pribadi aplikasi, log. Tak tepercaya: aplikasi Android lain, aplikasi di iOS,
berkas IPA/ZIP/DMG/firmware pilihan, jaringan.

## Temuan sesi ini
| ID | Tingkat | Lokasi | Masalah | Bukti | Status |
|---|---|---|---|---|---|
| S1 | Tinggi | `tools/fwprep/go.mod` | Go 1.26.0: 35 kerentanan pustaka standar terjangkau. Perbaikan lama hilang saat pindah basis | govulncheck 35 -> 0 | Diperbaiki; dijaga `tests/host/test_go_toolchain.py` |
| S2 | Sedang | `SendActivity.java` | Berkas yang dibagikan ditulis lewat tautan menggantung buatan iOS, jadi bisa membuat berkas di area pribadi aplikasi | GuestLinksTest | Diperbaiki (`GuestFile.save`) |
| S3 | Sedang | `SendActivity.java` | Penyedia berkas aplikasi lain yang melempar galat runtime menghentikan aiDroid beserta iOS; penyimpanan bisa diisi sampai habis | galat: dari kode; ruang: diuji | Diperbaiki |
| S4 | Sedang | `app/jni/display.c` | Soket tampilan utama menerima siapa saja; satu koneksi asing cukup untuk menahan gambar atau mengirim gambar palsu. SELinux mungkin sudah mencegahnya, belum diperiksa | test_display_peer.py | Diperbaiki: hanya aplikasi ini, shell, dan root |
| S5 | Sedang | `tools/fwprep/locale.go` | Berkas sementara preferensi ditulis lewat tautan buatan iOS dan menimpa berkas pribadi aplikasi | locale_link_test.go | Diperbaiki |
| S6 | Rendah | `GuestFiles.java` (2 tempat) | Pola yang sama dengan S5 | GuestLinksTest (`fresh`) | Diperbaiki |
| S7 | Rendah | `.github/workflows/test.yml` | Tiga tes keamanan dan data tidak pernah dijalankan CI | dari kode | Diperbaiki |

## Menunggu keputusan pemilik
- K1 (tinggi): aplikasi Android lain dapat memulai pemasangan IPA tanpa konfirmasi (`InstallActivity`). Saran: dialog konfirmasi.
- K2 (sedang): firmware yang dipulihkan atau dipilih sendiri tidak diperiksa keasliannya. Saran: daftar SHA-256.
- K3 (sedang): log, termasuk log iOS, otomatis masuk Download/aindroid. Saran: sakelar.
- K4 (sedang): APK debuggable. Saran: varian tanpa `--debug-mode` bila dibagikan ke orang lain.
- K5 (tinggi): kunci tanda tangan APK hanya ada di mesin build sementara; simpan salinannya.

## Diperiksa, tidak ada temuan baru
Pembaca UDIF/HFS+/decmpfs/sparse/AA/DeviceTree (fuzz acak tanpa panduan cakupan, 40 detik masing-masing) dan direktori
ZIP (172.688 berkas rusak); jalur IosFiles; unduhan Sileo (SHA-256); penyedia log dan root; penerima siaran;
soket Java dan soket kernel di `hostlink.cpp`; pola rahasia di source.

## Belum diperiksa
`kernel/` di luar soket, `gpu/`, `guest/`, riwayat git untuk rahasia, CVE pustaka Java/C, perilaku di ponsel.
`tests/android/AppLogWritersTest.java` belum masuk CI (perlu android.jar).

## Sudah selesai sebelumnya
Tautan iOS yang menyalin berkas pribadi ke galeri/log/Download, authority penyedia berbenturan dengan iDroid,
hanya URI `content:`, batas ukuran pemulihan firmware.
