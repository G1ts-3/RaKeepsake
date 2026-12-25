# Catatan Rilis RaKeepsake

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
