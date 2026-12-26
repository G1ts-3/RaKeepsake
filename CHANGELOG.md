# Catatan Rilis RaKeepsake

## v0.3.13

### Ditambahkan
- Pemilih akun Google Drive (`AccountPicker`) saat menekan *Hubungkan Google Drive*, sehingga selalu muncul pilihan akun Google tanpa langsung masuk kembali ke akun lama.
- Dokumen Kebijakan Privasi (`PRIVACY.md`) dan Ketentuan Layanan (`TERMS.md`) beserta situs statis siap GitHub Pages (`docs/`).

### Diubah & Diperbaiki
- Memperbaiki *Putuskan* koneksi Google Drive agar membersihkan cache token lokal (`clearToken`) dan mencabut izin (`revokeAccess`) untuk email tersimpan maupun yang terdeteksi dari token.
- Menyimpan email akun terpilih sebagai cadangan bila Play Services tidak mengembalikannya, serta mereset ID folder Drive saat berpindah ke akun Google berbeda.

## v0.3.12

### Ditambahkan
- Auto-retry otomatis setiap 30 detik untuk unduhan postingan atau story yang gagal akibat gangguan sementara (maksimal 15 kali percobaan per item, otomatis berhenti jika berhasil atau error permanen).
- Layanan latar depan unduhan (`DATA_SYNC`) dengan notifikasi progres senyap serta pemulihan otomatis antrean WorkManager saat jaringan aktif kembali.
- Daftar fitur baru dan perubahan ("Apa yang Baru") ditampilkan langsung pada popup Cek Update agar rapi dan relevan dengan versi terbaru.

### Diubah & Diperbaiki
- Memperkuat unduhan latar belakang agar tetap stabil saat keluar dari aplikasi, membuka aplikasi lain, atau berganti jaringan Wi-Fi/seluler.
- Memperbaiki pemformatan catatan rilis dan alur publikasi GitHub Release agar tidak lagi menampilkan panduan instalasi umum di popup pembaruan.
- Menjaga kesetaraan perilaku auto-retry 30 detik pada modul bersama Android & iOS.

## v0.3.11

### Ditambahkan
- Pengaturan "Hapus file lokal setelah terunggah ke Drive" kini bisa diatur per akun (Detail Akun, Tambah Akun, dan pilih massal).

### Diubah & Diperbaiki
- Menyempurnakan pencocokan berkas unggahan ke akun pemiliknya serta memperbaiki konfigurasi rilis CI.
