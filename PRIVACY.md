# Privacy Policy — RaKeepsake

**Last Updated / Terakhir Diperbarui:** December 26, 2026  
**Repository / Maintainer:** [G1ts-3/RaKeepsake](https://github.com/G1ts-3/RaKeepsake)

---

## English

### 1. Overview
**RaKeepsake** is a personal archive utility (Android & iOS) for monitoring livestreams, downloading media posts, and optionally backing up your local archives to your own Google Drive account. There is **no developer-operated backend server**, no advertising SDK, and no analytics or tracking service.

### 2. Data Processed Locally on Your Device
All application preferences, monitored creator handles, local archive records, and optional platform session credentials you enter are stored **strictly locally on your device**:
- **Android:** Stored inside Room Database and Android DataStore (`noBackupFilesDir` protection enabled so private session credentials are excluded from Android cloud auto-backup, plus `FLAG_SECURE` on sensitive settings screens).
- **iOS:** Stored in the app sandbox (`Application Support` and `Documents`).
- Optional cookies or tokens you voluntarily enter for third-party platforms remain on your device and are sent only directly to those platforms when fetching media you requested.

### 3. Google Drive Integration & Google API Limited Use Policy
If you choose to connect your Google account to enable cloud backup:
- **Scope Requested:** RaKeepsake requests **only** the `https://www.googleapis.com/auth/drive.file` scope (non-sensitive per-app file access). RaKeepsake **only creates, uploads, verifies, and manages files/folders that RaKeepsake itself creates** (such as your `RaKeepsake` backup folder) and cannot read or modify unrelated files in your Google Drive.
- **Account Email & Access Tokens:** If you authorize Google Drive, only your Google account email address may be stored locally in app preferences (`cloud_settings`) solely to display connection status and streamline re-authorization. OAuth access tokens are obtained ephemerally in memory via Google Play Services Identity (`AuthorizationClient`) and are never logged, shared, or written to external servers.
- **Direct Upload:** Files are uploaded directly over HTTPS from your device to Google Drive REST API v3 (`www.googleapis.com`).
- **Limited Use Disclosure:** *RaKeepsake's use and transfer to any other app of information received from Google APIs will adhere to the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy), including the Limited Use requirements.*
- **No Sale or Advertising:** RaKeepsake does not sell, rent, share, or use Google user data for advertising, profiling, or third-party AI training.

### 4. Other Network Connections
Depending on the features you enable, the app communicates directly from your device with:
- Public media/live stream endpoints you explicitly choose to monitor or download.
- `api.github.com` / `github.com/G1ts-3/RaKeepsake` when checking for application updates.

### 5. Data Retention & Deletion
- You can disconnect Google Drive anytime in **Setelan → Cloud / Google Drive** (revokes access token scope and stops upload workers) or through [Google Account Permissions](https://myaccount.google.com/permissions).
- You can delete local files or clear all app data directly inside the app (**Pustaka** / **Setelan**), via system App Info settings, or by uninstalling RaKeepsake.

### 6. Contact
For privacy questions or support, please open an issue at:  
https://github.com/G1ts-3/RaKeepsake/issues

---

## Bahasa Indonesia

### 1. Ringkasan
**RaKeepsake** adalah aplikasi arsip pribadi (Android & iOS) untuk memantau siaran langsung, mengunduh media postingan, dan mencadangkan arsip secara opsional ke akun Google Drive milikmu sendiri. RaKeepsake **tidak memiliki server pengembang**, tidak memuat iklan, dan tidak menggunakan SDK pelacakan/analitik.

### 2. Data yang Diproses Secara Lokal di Perangkat
Seluruh preferensi aplikasi, daftar akun yang dipantau, riwayat unduhan, serta kredensial sesi opsional yang kamu masukkan disimpan **hanya di perangkatmu**:
- **Android:** Room Database & DataStore lokal (dilindungi dari auto-backup cloud Android serta `FLAG_SECURE` di layar sensitif).
- **iOS:** Sandbox aplikasi (`Application Support` & `Documents`).

### 3. Integrasi Google Drive & Kebijakan Limited Use Google
Jika kamu menghubungkan Google Drive untuk fitur cadangan (*backup*):
- **Izin (Scope):** RaKeepsake hanya meminta izin **`https://www.googleapis.com/auth/drive.file`**, yaitu akses terbatas khusus untuk berkas dan folder yang dibuat oleh RaKeepsake sendiri (folder `RaKeepsake`), bukan berkas lain di Drive-mu.
- **Email & Token:** Alamat email akun Google hanya disimpan secara lokal untuk menampilkan status koneksi pada antarmuka Setelan. Access token hanya diperoleh sementara di memori melalui Google Play Services dan tidak pernah dicatat ke log atau dikirim ke server pihak ketiga.
- **Kepatuhan Limited Use:** Penggunaan dan pemindahan informasi dari Google API oleh RaKeepsake mematuhi *Google API Services User Data Policy*, termasuk ketentuan *Limited Use*. Data tidak dijual atau dipakai untuk iklan.

### 4. Penghapusan & Pencabutan Izin
- Putuskan koneksi Google Drive kapan saja lewat menu **Setelan** di aplikasi atau melalui halaman [Izin Akun Google](https://myaccount.google.com/permissions).
- Hapus data lokal langsung dari aplikasi, Setelan Sistem (*Clear Storage*), atau dengan menghapus instalasi aplikasi.

### 5. Kontak
Pertanyaan terkait privasi dapat disampaikan melalui GitHub Issues:  
https://github.com/G1ts-3/RaKeepsake/issues
