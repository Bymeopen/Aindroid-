# Triase issue tiann/iDroid (19 Des 2026)

Sumber: pencarian GitHub (`search/issues`, `repo:tiann/iDroid is:issue is:open`). Hanya isi issue
yang dibaca, bukan seluruh komentar. 377 issue terbuka: 355 berlabel `bug`, 165 `triage:bug`,
71 `triage:needs-info`, 24 `triage:error`, 6 `enhancement`. Sebagian besar laporan GPU/boot
per perangkat. Satu issue terbuka belum tentu masih bug; periksa kode sebelum mengerjakannya.

## Yang menyentuh perangkat/ROM pengguna (Xiaomi 17, SM8850, HyperOS 3, Android 17)
| Issue | Ringkasan | Status yang diperiksa |
| --- | --- | --- |
| #2181 | Haptic RichTap meng-crash app di HyperOS 3 (NPE di system_server). | **Sudah diperbaiki** di source dasar: `RichTapHaptics.create` memakai haptic Android untuk kasus ini (komit upstream #2341). Terbuka tapi usang. |
| #3461 | Tanpa suara Siri/Maps/Speak Screen. | **Sebagian sudah.** `corespeechd` sudah dikembalikan (daftar `launchdReenabledLabels`, #2861); `sirittsd` masih dimatikan di `launchdDisabledLabels`. Pelapor sendiri minta opsi opt-in, default mati (biaya memori ratusan MB), dan belum menguji. |
| #2345 | SIGSEGV saat launch di SM8850 (v0.8). | Isi minim, versi lama. Tidak dianalisis. |
| #255 | Adreno 840: MercuryPosterExtension trap berulang (v0.3). | Versi lama. Tidak dianalisis. |
| #1380 | Adreno 840: notifikasi lag, Mercury 34 ms GPU. | Hanya judul dibaca. |

## Kandidat sisi iOS lain (belum diperiksa kodenya)
#2273 (`-[CAEAGLLayer pixelFormat]` tidak dikenal; perbaikan di bundle guest, butuh Xcode),
#2073 (Keychain -25293 di Bitwarden), #2377/#2470 (login Apple Account gagal),
#2983 (SIGILL berulang di widget NetEase), #2555 (video Safari), #210 (getaddrinfo; tercantum di
`KNOWN-ISSUES.md`).

## Yang bisa diuji di sandbox ini
- `tools/fwprep` (Go): `./with-apfs.sh test -run 'Launchd|Disabled|Reenabled' .` lulus (diverifikasi).
- Java app: compile dengan `scripts/build-apk.sh`.
- Tidak bisa: menjalankan iOS, guest Xcode, GPU, atau tes `tests/host` (butuh arm64 + firmware).
