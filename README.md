<div align="center">

<img src="assets/hero.gif" alt="RaKeepsake — keep your precious moments" width="100%">

<br>

<a href="https://github.com/G1ts-3/RaKeepsake/releases/latest"><img src="assets/download.gif" alt="Unduh RaKeepsake" width="420"></a>

![Android](https://img.shields.io/badge/ANDROID-8.0%2B-FFC85A?style=flat-square&labelColor=18120F)
![iOS](https://img.shields.io/badge/iOS-15.0%2B%20IPA%20(KMP)-6FD6C2?style=flat-square&labelColor=18120F)
![Versi](https://img.shields.io/badge/VERSI-0.3.13-FFC85A?style=flat-square&labelColor=18120F)
![Kotlin](https://img.shields.io/badge/KOTLIN-COMPOSE%20%2F%20KMP-6FD6C2?style=flat-square&labelColor=18120F)

**Pantau live, rekam otomatis, unduh postingan baru, backup ke Google Drive. Semuanya rapi di satu pustaka.**

</div>

<img src="assets/divider.svg" alt="" width="100%">

## 📼 Apa itu RaKeepsake?

RaKeepsake adalah aplikasi untuk menyimpan momen yang kamu suka dari platform siaran langsung dan media sosial:

| Platform | Live Auto-Record | Postingan / Carousel / Video | Story 24 Jam | Sesi Akun Privat | Status |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **TikTok** | ✅ | ✅ (No-Watermark + Slideshow) | ✅ | ✅ (`sessionid`) | ✅ Aktif |
| **Twitter / X** | — | ✅ (Foto, Carousel, Video, GIF) | — | ✅ (`auth_token`) | ✅ Aktif |
| **SHOWROOM** | ✅ | — | — | Publik | ✅ Aktif |
| **IDN Live** | ✅ | — | — | Publik | ✅ Aktif |
| **Instagram** | ✅ (DASH `.mpd` / HLS) | ✅ (Foto, Carousel, Reels) | ✅ | ✅ (`sessionid`) | ✅ Aktif |

Tambahkan akun sekali (atau pilih cepat dari roster **member JKT48**), lalu biarkan aplikasi bekerja. Begitu akun mulai live, RaKeepsake merekamnya otomatis menjadi berkas **MP4** utuh. Begitu ada postingan, foto, Reels, atau story baru, RaKeepsake mengunduhnya otomatis dan dapat langsung dicadangkan ke Google Drive.

<img src="assets/flow.gif" alt="Alur kerja: platform → RaKeepsake → pustaka" width="100%">

<img src="assets/divider.svg" alt="" width="100%">

## 📲 Unduh & pasang

<div align="center">

<a href="https://github.com/G1ts-3/RaKeepsake/releases/latest"><img src="assets/download.gif" alt="Unduh Rilis RaKeepsake" width="420"></a>

</div>

| Platform | Berkas di GitHub Releases | Status & Persyaratan |
| :--- | :--- | :--- |
| **Android** | `RaKeepsake-v*.apk` | ✅ Tersedia — butuh **Android 8.0 (API 26)** atau lebih baru |
| **iPhone / iOS** | `RaKeepsake-v*-ios-unsigned.ipa` | ✅ Dibangun via GitHub Actions `macos-latest` — pasang lewat **Sideloadly / AltStore / SideStore** |

### Cara pasang di Android (`.apk`)
1. Unduh berkas `.apk` dari [Releases → Latest](https://github.com/G1ts-3/RaKeepsake/releases/latest).
2. Buka berkasnya dari HP dan izinkan *Install dari sumber ini* bila diminta.
3. Beri izin notifikasi dan penyimpanan, serta atur pengecualian optimasi baterai agar layanan pemantauan tidak dimatikan sistem.
4. Pembaruan berikutnya bisa langsung diunduh dari menu **Setelan → Pembaruan Aplikasi**.

### Cara pasang di iPhone / iOS (`.ipa`)
Karena Apple tidak mengizinkan pemasangan berkas `.ipa` langsung dari Safari seperti `.apk` di Android, berkas rilis `ios-unsigned.ipa` dirancang untuk dipasang gratis memakai Apple ID pribadi:
1. Unduh berkas `RaKeepsake-v*-ios-unsigned.ipa` dari halaman [Releases](https://github.com/G1ts-3/RaKeepsake/releases).
2. Pasang melalui **Sideloadly** (Windows/Mac via kabel USB) atau **AltStore / SideStore** ke iPhone kamu menggunakan Apple ID biasa (perlu refresh 7 hari sekali bila memakai Apple ID gratis).
3. Di iPhone, buka **Pengaturan → Umum → VPN & Manajemen Perangkat** lalu percayai (*Trust*) profil pengembang Apple ID-mu sebelum membuka aplikasi.
4. *(Catatan iOS)*: Karena batasan sistem iOS terhadap service latar belakang tak terbatas, perekaman live dan pengecekan cepat berjalan penuh saat aplikasi aktif terbuka di layar, ditambah pengecekan latar belakang berkala terjadwal oleh iOS (`BGAppRefreshTask`).

<img src="assets/divider.svg" alt="" width="100%">

## 🕹️ Fitur

**🔴 Pemantau live**
- Berjalan sebagai *foreground service* dengan notifikasi status di Android (tetap hidup saat layar mati).
- Merekam stream **HLS**, **FLV** (termasuk live TikTok audio-only / suara saja), dan **MPEG-DASH `.mpd`** (Instagram Live), lalu me-remux secara lossless ke **MP4** (`TsRemuxer`, `FlvToMp4Remuxer`, `DashToMp4Remuxer` dengan `Mp4BFrameRepairer`).
- Otomatis aktif lagi setelah HP restart (`BootReceiver` di Android).

**🎞️ Pemantau & Pengunduh Postingan (TikTok, X/Twitter, Instagram)**
- Mengambil video tanpa watermark + slideshow foto TikTok, foto/carousel/GIF/video Twitter/X, serta postingan/Reels/Carousel/Story Instagram.
- Mendukung **Share Link** / URL scheme `rakeepsake://` dan **Tempel Tautan** manual di tab Postingan.
- **Sesi Login Akun Privat:** Masukkan Session ID **TikTok**, **X/Twitter (`auth_token`)**, dan **Instagram (`sessionid`)** (atau tombol **Login Instagram** di Android serta **Tes Session IG**) di **Setelan → Lanjutan** (dilindungi masking & `FLAG_SECURE`) agar akun privat yang sudah kamu ikuti dan disetujui, Story 24 jam, serta Live tetap dapat diunduh/direkam. Peringatan otomatis juga muncul bila session IG kedaluwarsa.

**☁️ Backup Google Drive & Auto-Hapus Lokal (Android)**
- Hubungkan Google Drive (`drive.file`) di **Setelan** untuk mengunggah rekaman & unduhan secara otomatis (bisa dibatasi khusus Wi-Fi).
- Opsi **"Hapus file lokal setelah terunggah"** memverifikasi kecocokan berkas & ukuran langsung ke Drive (`VerifyOutcome.VERIFIED`) sebelum menghapus salinan lokal secara aman dan membersihkan folder kosong.

**👤 Akun & Roster JKT48**
- Tambah akun per platform, tandai favorit, pilih mode rekam live / pantau postingan / hanya notifikasi.
- **Pilih Cepat Member JKT48:** Satu ketuk memilih member JKT48 beserta akun **TikTok**, **Twitter / X**, **Instagram**, **SHOWROOM**, dan **IDN Live** dari preset bawaan [`members.json`](app/src/main/assets/members.json) maupun pembaruan online & impor/ekspor kompatibel `members.json`.

**⚙️ Setelan & Pembaruan**
- Jendela waktu aktif (mis. 18:00–23:00 atau lintas tengah malam), kuota memori (`minFreeMb`), retensi otomatis, mode audio saja, serta pembaruan aplikasi mandiri via GitHub Releases (`.apk` Android & info rilis `.ipa` iOS).

<img src="assets/divider.svg" alt="" width="100%">

## 🧱 Teknologi & Arsitektur Lintas Platform

| Komponen | Android (`:app` + `:shared`) | iPhone / iOS (`iosApp/` + `:shared`) |
| :--- | :--- | :--- |
| Bahasa & UI | Kotlin, Jetpack Compose, Material 3 | Kotlin Multiplatform, Compose Multiplatform UI (`RaSharedApp`) |
| Data | Room DB v4, DataStore Preferences | Penyimpanan JSON lokal (`Application Support`) + sandbox `Documents` |
| Jaringan | Ktor Client (`OkHttp`) & OkHttp Streaming | Ktor Client (`Darwin` / `NSURLSession`) |
| Latar Belakang | WorkManager, Foreground Service (`dataSync`) | Polling foreground aktif (keep-awake) + `BGAppRefreshTask` |
| Media & Gambar | Media3 ExoPlayer, MediaMuxer (`TS`/`FLV`/`DASH` → `MP4`), Coil | Native `AVPlayerViewController`, `AVMutableComposition`, `PHPhotoLibrary`, Coil3 |
| Target OS | Android `minSdk 26` · `targetSdk 35` | iOS `15.0+` (unsigned `.ipa` dibangun via GitHub Actions `macos-latest`) |

## 🛠️ Build dari source

### Android (Windows / Linux / macOS)
1. Clone repo ini:
   ```bash
   git clone https://github.com/G1ts-3/RaKeepsake.git
   ```
2. Jalankan Gradle Wrapper dari CLI:
   ```powershell
   ./gradlew :shared:testDebugUnitTest :app:testReleaseUnitTest :app:lintVitalFast :app:assembleFast
   ```
3. Untuk build `release`, siapkan `keystore.properties` (sudah di-`.gitignore`).

### iOS (`.ipa` via macOS / GitHub Actions)
- Karena kompilasi Xcode membutuhkan macOS, workflow GitHub Actions [`.github/workflows/release.yml`](.github/workflows/release.yml) pada runner `macos-latest` menjalankan `./gradlew :shared:embedAndSignAppleFrameworkForXcode` melalui `xcodebuild archive` (`CODE_SIGNING_ALLOWED=NO`) untuk menghasilkan `RaKeepsake-*-ios-unsigned.ipa` bersamaan dengan `.apk` Android.

<div align="center">

**RaKeepsake** · keep your precious moments

dibuat oleh [@G1ts-3](https://github.com/G1ts-3)

<sub>© 2026 G1ts-3. All rights reserved. · <a href="PRIVACY.md">Privacy Policy</a> · <a href="TERMS.md">Terms of Service</a></sub>
</div>
