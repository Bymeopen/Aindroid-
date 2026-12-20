# Pendamping (com.byme.aindroid): lingkungan build

Rancangan fitur: `docs/PRD-idroid-companion.md`. Folder ini baru kerangka Milestone 1
(satu layar yang menampilkan apakah Shizuku berjalan). Belum ada fitur.

## Alat yang terpasang di sandbox ini (diverifikasi 20 Des 2026)
| Alat | Versi |
| --- | --- |
| JDK | OpenJDK 21.0.13 |
| Gradle | 8.14.3 (`/opt/gradle`) |
| Android Gradle Plugin | 8.13.2 (rilis stabil seri 8 terbaru; AGP 9.x butuh Gradle lebih baru) |
| Android SDK platform | 36 (untuk compile), 37.0 (dipakai build iDroid asli) |
| Build-tools | 37.0.0 dan 35.0.0 (otomatis dipasang AGP) |
| NDK | 29.0.14206865 |
| Shizuku API/provider | 13.1.5 |

## Membangun
```
. companion/env.sh
cd companion && gradle --no-daemon :app:assembleDebug
```
Hasil: `app/build/outputs/apk/debug/aindroid-debug.apk` (ditandatangani kunci debug lokal, bukan kunci
rilis). Kunci tidak disimpan di repo (`.gitignore` mengecualikan `*.keystore`).

## Catatan yang ditemukan saat menyiapkan
- AGP 8.13.2 mencari platform `android-37`, tetapi SDK baru menamainya `android-37.0`; build gagal
  dengan `Failed to find target with hash string 'android-37'`. Solusi: compile dengan platform 36.
- Pustaka Shizuku bergantung pada AndroidX; `android.useAndroidX=true` wajib.

## Belum bisa dilakukan di sandbox
Memasang atau menjalankan APK (tidak ada perangkat), dan menguji Shizuku. Itu hanya di ponsel.
