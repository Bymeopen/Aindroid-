# PRD: Pendamping iDroid (companion app)

Status: draf 1, 20 Des 2026. Pemilik: pengguna repo `Nol-kosong-`. Dasar bukti: sesi uji di
Xiaomi 17 (SM8850, Android 17, iDroid beta `0.11.0-30-ge74136f`).

## 1. Ringkasan
Aplikasi Android terpisah ("pendamping") yang berjalan **berdampingan** dengan iDroid asli
tanpa mengubah, memasang ulang, atau menandatangani ulang APK iDroid. Pendamping menambah tiga
kemampuan: (1) ekspor firmware Apple asli sebagai cadangan, (2) log lengkap yang disimpan
permanen di Android, (3) pemeriksaan perangkat dan penyebab guest mati.

## 2. Masalah (terbukti di sesi uji)
| # | Masalah | Bukti |
| --- | --- | --- |
| P1 | Setelah instalasi, unduhan firmware (~11 GB) tidak tersisa. Reinstall berarti unduh ulang. | `files/firmware` hanya berisi `DeviceTree.d27ap.im4p` (56 KB). |
| P2 | Log iDroid hanya menyimpan boot terakhir dan sebelumnya (`ikernel.log`, `ikernel.previous.log`), dan logcat dalam ZIP hanya memuat log app sendiri. Pembunuh proses (lmkd, batas phantom) tidak terlihat. | ZIP log: `logcat.txt` tanpa baris `lmkd`/`kill`; guest mati status 137 tanpa sebab tercatat. |
| P3 | Batas phantom process (32) tidak bisa dibaca app, dan menyebabkan guest dibunuh. | `max_phantom_processes=32` lalu stabil >8 menit setelah dinaikkan. |

## 3. Tujuan dan non-tujuan
**Tujuan**
- G1. Firmware yang diunduh iDroid dapat disalin utuh ke penyimpanan pengguna sebelum hilang.
- G2. Setiap sesi iOS meninggalkan paket log lengkap di Android yang tidak ikut terhapus saat
  iDroid di-uninstall.
- G3. Saat guest mati, pendamping menyimpan snapshot yang menjawab "siapa yang membunuh".
- G4. iDroid asli tidak diubah sama sekali.

**Bukan tujuan**: mengubah perilaku iDroid (CPU pinning, jetsam, dll.), root, mendistribusikan
file Apple, mengganti mekanisme unduh iDroid, menjadi pengganti iDroid.

## 4. Pengguna dan asumsi
Satu pengguna teknis dengan Shizuku aktif (sudah dipakai di sesi uji). Perangkat: Xiaomi 17
dulu; perangkat lain "best effort".

## 5. Cara kerja (pendekatan)
Pendamping memakai **Shizuku** (uid 2000) untuk menjalankan perintah shell, termasuk
`run-as dev.idroid.panel ...`. Itu persis yang berhasil dilakukan manual di sesi uji
(`tar | cat > file`, `sha256sum`). Tidak ada akses ke proses iDroid selain lewat file dan perintah
sistem.

**Ketergantungan kritis (hipotesis yang harus dibuktikan di Milestone 0):**
- D1. iDroid terpasang bersifat `debuggable=true` supaya `run-as` jalan. **Terbukti** pada beta
  `0.11.0-30-ge74136f` di Xiaomi 17 (`flags=[ DEBUGGABLE ...]`, `run-as ... id` berhasil). Rilis
  resmi lain belum diperiksa.
- D2. Shizuku berjalan. Setelah reboot ia harus diaktifkan ulang (mungkin lewat Wireless
  debugging); pendamping harus menampilkan status ini dengan jelas.
- D3. Shizuku berjalan di Android 17 pada perangkat uji: `run-as`, `ps`, `pidof`, `dumpsys`, `logcat`
  dapat dipakai dari shell. ROM atau perangkat lain belum diuji.

Kalau D1 gagal (iDroid tidak debuggable), fitur F1 dan F2 hilang dan PRD ini harus direvisi.

## 6. Kebutuhan fungsional

### F1. Ekspor firmware Apple asli
- F1.1 Pendamping memantau `files/firmware/` milik iDroid (via `run-as`). Begitu file anggota
  firmware selesai diunduh, pendamping **segera membukanya dan menyalinnya** ke folder tujuan.
  Hard link **tidak dipakai**: diuji di Xiaomi 17 dan ditolak (`ln: Permission denied`,
  M0 uji 3). Dasar desain pengganti (hipotesis, belum diuji): di Linux, file yang sudah dibuka tetap
  terbaca meski namanya dihapus, jadi salinan yang sudah dimulai tidak terputus bila iDroid
  menghapus file itu di tengah jalan. Syaratnya penyalinan dimulai sebelum penghapusan. Laju
  baca-tulis terukur sekitar 80 MB/s (arsip tar 24 GB ke penyimpanan bersama dalam sekitar 5 menit), jadi 11 GB perlu sekitar 2-3 menit.
- F1.2 Pengguna memilih folder tujuan lewat Storage Access Framework. Pendamping menyalin
  anggota firmware ke sana, dengan progres, jeda/lanjut, dan **verifikasi hash** (SHA-256 sumber
  dibanding salinan).
- F1.3 Manifest (JSON): nama file, ukuran, SHA-256, tanggal, versi iOS, model perangkat.
- F1.4 Impor balik: menaruh anggota firmware kembali ke `files/firmware/` sebelum Setup. Apakah
  iDroid menerimanya sebagai unduhan lengkap **belum diketahui** (unduhannya diverifikasi CRC dan
  dapat dilanjutkan); harus diuji di Milestone 2.
- F1.5 Cadangan opsional `files/root` (24 GB; arsip tar via pipa `| cat`, 555.033 entri). Hanya
  sebagai opsi, dengan peringatan bahwa pemulihannya belum teruji.
- F1.6 Peringatan jelas: ini berkas Apple untuk pemakaian pribadi di perangkat sendiri.
  Pendamping tidak mengunggah atau membagikannya.

### F2. Log lengkap tersimpan di Android
- F2.1 Layanan latar belakang (foreground service) mengumpulkan, per sesi, ke folder pilihan
  pengguna (`iDroidLogs/<tanggal-jam>/`):
  `ikernel.log`, `ikernel.previous.log`, `gpu-host.log`, `gpu-probe.log`, `fwprep*.log`,
  laporan crash iOS (`CrashReporter`), semuanya disalin via `run-as` **setiap kali sesi
  berakhir dan secara berkala selama berjalan**, supaya tidak tertimpa boot berikutnya.
- F2.2 `logcat -b all` sistem lengkap (bukan hanya app) yang disaring: `ikernel|libikernel|
  Killing|lmkd|phantom|dev.idroid|am_kill|am_proc_died`.
- F2.3 Rotasi dan batas ruang (default 2 GB, bisa diubah), hapus sesi tertua dulu.
- F2.4 Ekspor satu ZIP (berbagi lewat share sheet atau lampirkan manual).
- F2.5 Tidak menyimpan data pribadi di luar yang ada di log asli. Tampilkan ringkasan isi ZIP
  sebelum dibagikan.

### F3. Cek perangkat dan penyebab guest mati
- F3.1 Laporan perangkat: SoC, kernel, ROM, RAM, CPU cluster dan cara iDroid membacanya
  (mis. SM8850 = 2 P + 6 E, frame thread tidak di-pin), tekanan memori (`/proc/pressure/memory`),
  swap/zram, properti HyperOS. Logika ini sudah ada dan teruji unit di repo
  (`DeviceReport`/`DiagParse`, `tests/host/DiagParseTest.java`).
- F3.2 Status batas phantom: baca `dumpsys activity settings | grep max_phantom_processes` dan flag
  `settings_enable_monitor_phantom_procs`. Tampilkan hijau/merah. Tombol "angkat batas"
  menjalankan tiga perintah (`device_config set_sync_disabled_for_tests persistent`,
  `device_config put activity_manager max_phantom_processes 2147483647`,
  `settings put global settings_enable_monitor_phantom_procs false`) dengan konfirmasi, lalu
  verifikasi hasilnya. Ingatkan lagi setelah reboot.
- F3.3 Deteksi guest mati: pantau **proses ikernel utama**, yaitu anak langsung dari proses app
  (PPID = PID app) yang `Name:` di `/proc/PID/status` adalah `launchd` dan baris perintahnya
  berakhir `/sbin/launchd` (terukur di M0). Cara menemukannya yang terbukti jalan:
  `pidof libikernel.so` atau `ps -A -o PID,PPID,USER,NAME`, disaring ke UID app. Saat iOS menyala
  ada sekitar 172-173 proses `libikernel.so` plus `libgpuhost.so`, `libidroidrelay.so`, dan proses
  app (total 176 pada satu pengukuran); pada satu uji awal `grep -i ikernel` menghasilkan kosong,
  kemungkinan karena iOS belum menyala (tidak terbukti). Kematian proses utama itu = guest mati.
  Saat itu terjadi simpan snapshot: arti status keluar (137 = SIGKILL), memori, PSI,
  `logcat -b all` 2 menit terakhir, `dumpsys activity exit-info dev.idroid.panel`, jumlah proses
  UID iDroid, dan nilai batas phantom yang dibaca dari `dumpsys`.
- F3.4 Satu halaman "Kenapa guest mati?" dengan kesimpulan berlabel (terverifikasi / dugaan).

## 7. Kebutuhan non-fungsional
- N1. Tidak mengubah apa pun di `/data/data/dev.idroid.panel`. Hanya membaca; satu-satunya
  pengecualian adalah hasil impor firmware (F1.4), atas permintaan eksplisit pengguna.
- N2. Nama paket Android pendamping: **`com.byme.aindroid`** (pilihan pemilik, 20 Des 2026; menggantikan
  `com.idroid.x`). Bukan `dev.idroid.panel` dan tidak boleh sama dengan paket iDroid mana pun. Nama
  paket memakai ruang nama milik pemilik, bukan "idroid", sehingga selaras dengan `TRADEMARKS.md`
  (boleh menyebut "works with iDroid"; tidak boleh memakai nama atau gambar iDroid sebagai merek
  atau menyiratkan dukungan resmi). Nama tampilan jangan "iDroid"; ikon harus milik sendiri, bukan
  robot-apel iDroid. Bukan nasihat hukum.
- N3. Lisensi GPL-3.0-or-later bila memakai kode dari repo iDroid; header SPDX di tiap file;
  komit dengan `Signed-off-by` (aturan `AGENTS.md`).
- N4. Tidak ada kode, kunci, atau berkas Apple di repo atau APK pendamping.
- N5. Penyalinan 11-24 GB harus tahan layar mati (foreground service, wake lock), dapat
  dilanjutkan, dan tidak memenuhi penyimpanan tanpa peringatan (cek ruang sebelum mulai).
- N6. Tanpa akses jaringan untuk F1-F3 (izin INTERNET tidak diperlukan).
- N7. Semua perintah shell lewat daftar putih; tidak menjalankan teks bebas dari pengguna.

## 8. Metrik keberhasilan (dapat diuji)
| Kode | Kriteria lulus |
| --- | --- |
| A1 | Setelah satu unduhan penuh, folder tujuan berisi seluruh anggota firmware dan hash cocok dengan sumber. |
| A2 | Bila iDroid menghapus file aslinya saat salinan sedang berjalan, salinan tetap utuh (uji balapan salin-vs-hapus). |
| A3 | Setelah dua boot berturut-turut, log boot pertama masih ada utuh di `iDroidLogs/`. |
| A4 | Saat guest dimatikan paksa (`kill -9` pada ikernel via shell), snapshot muncul dalam 10 detik dan memuat status 137. |
| A5 | Tombol angkat batas phantom mengubah nilai ke 2147483647 dan laporan menunjukkan hijau. |
| A6 | `sha256sum` arsip sampel cocok dengan sumber (sudah dibuktikan manual untuk 1 file di sesi uji). |

## 9. Risiko dan pertanyaan terbuka
1. **D1**: apakah v0.10 resmi debuggable? Jika tidak, `run-as` gagal. (Milestone 0)
2. Kapan tepatnya iDroid menghapus anggota firmware (setelah install selesai, atau oleh `fwprep`)?
   Menentukan apakah F1.1 cukup. Kode `FirmwareDownload.delete` hanya dipanggil dari tombol
   pengguna; penghapusan otomatis belum ditemukan.
3. ~~Apakah hard link diizinkan?~~ **Tidak** (M0 uji 3, Xiaomi 17). F1.1 diganti dengan salin-segera; perlu diuji balapan antara salinan dan penghapusan oleh iDroid.
4. Apakah iDroid menerima anggota firmware hasil impor (F1.4)?
5. Cadangan `files/root` (F1.5): pemulihan belum teruji (label SELinux tidak disimpan `tar`
   Android; status hard link belum diperiksa).
6. Ketergantungan pada Shizuku: tidak jalan otomatis setelah reboot tanpa adb nirkabel.
7. Alternatif bila D1 gagal: pengunduh mandiri dari server Apple. Belum diteliti (URL dan API
   resmi tidak diverifikasi); anggap di luar lingkup sampai terbukti perlu.
8. Kapasitas: log dan firmware memakai ruang bersama; perlu batas dan peringatan.

## 10. Milestone
| M | Isi | Keluaran |
| --- | --- | --- |
| M0 | Validasi D1-D3 dan pertanyaan 2-3 di perangkat uji (skrip shell manual). | Catatan hasil; go/no-go. |
| M1 | Kerangka app + Shizuku + F3.1/F3.2 (cek perangkat, status dan angkat batas phantom). | APK debug, tes unit. |
| M2 | F1: pemantau, salin-segera ke SAF, manifest, verifikasi hash; uji impor balik. | Kriteria A1, A2. |
| M3 | F2: pengumpul log berkala, rotasi, ekspor ZIP. | Kriteria A3. |
| M4 | F3.3/F3.4: deteksi guest mati dan halaman penyebab. | Kriteria A4, A5. |

## 11. Hal yang tidak diubah
iDroid asli: APK, kode, tanda tangan, data (kecuali yang tertulis di N1).
Repo ini hanya berisi dokumen dan, bila disetujui, kode pendamping. Tidak ada push ke GitHub
tanpa izin eksplisit.

## Keputusan arah (20 Des 2026): fork lengkap, lokasi keluaran
- `com.byme.aindroid` adalah **klon fork lengkap iDroid** (bukan pendamping terpisah). Bagian PRD
  tentang aplikasi pendamping (folder `companion/`) tidak dilanjutkan; fitur F1 (ekspor firmware),
  F2 (log), dan F3 (penyebab guest mati) dibangun di dalam fork.
- **Semua keluaran pengguna masuk ke `Download/aindroid/`** (Unduhan/aindroid di Xiaomi): log aplikasi
  (sudah), ZIP log, dan **file cadangan** (firmware, arsip root) ke depan. Dibuat lewat MediaStore
  (tanpa izin tambahan). Untuk cadangan 11-24 GB perlu pemeriksaan ruang kosong dan penulisan
  bertahap. Belum diuji: apakah file di Download tetap dapat diakses setelah aplikasi dihapus dan
  dipasang ulang (kemungkinan terlihat di Unduhan, tetapi aplikasi baru belum tentu boleh menulis ulang).
