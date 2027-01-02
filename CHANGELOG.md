# Catatan Rilis RaKeepsake

## v0.3.20

### Ditambahkan
- **Kebijakan Unduh Wi-Fi & Saklar Data Seluler:** Secara bawaan pengunduhan hanya berjalan lewat Wi-Fi dan otomatis dijeda saat koneksi beralih ke data seluler tanpa menghapus progres parsial; tersedia saklar **Izinkan unduh lewat data seluler** di Setelan bila ingin mengizinkan unduhan seluler.
- **Pengaturan Daftar Preset Member:** Menambahkan saklar **Daftar preset member** di Setelan (nonaktif secara bawaan) untuk mengatur visibilitas pilihan cepat preset beserta filter dan label terkait di tab Akun, Live, dan Tentang.
- Opsi pembaruan komponen pengunduh di Setelan serta penanganan batas waktu layanan latar belakang (`onTimeout`) pada pemantau siaran langsung untuk Android 14/15+.

### Diubah & Diperbaiki
- **Proteksi & Remux Berkas Video Besar:** Melewati pemindaian perbaikan timestamp pada MP4 berukuran besar agar berkas tetap aman saat diputar, serta memakai muxer native hemat memori secara otomatis saat memproses video adaptif berukuran besar.
- **Kompatibilitas Format MP4:** Menstandarkan keluaran unduhan media video ke kontainer `.mp4` (H.264 + AAC) dengan tipe MIME `video/mp4`.
- Merapikan tampilan informasi pembaruan aplikasi serta stabilitas antrean unduhan latar depan/belakang.

## v0.3.19

### Ditambahkan
- **Animasi Peluncuran Aplikasi Pertama Kali** lintas platform Android & iOS (`SharedLaunchSplashOverlay`): selotip merah bergaris terangkat, tiga kartu Polaroid mengembang menampilkan ikon api, bintang biru, dan hati merah muda, teks merek dwi-warna **RaKeepsake** (`#FFC85A` & `#FAF3E6`) muncul, lalu kartu tersusun kembali terkunci sebelum memudar halus masuk ke layar utama gelap `#18120F`.
- Konfigurasi tema splash sistem Android 12+ (`values-v31/themes.xml`) pada `#18120F` serta melewati animasi pembuka saat aplikasi dibuka langsung lewat tautan berbagi (*Share Intent* / *Deep Link*).

### Diubah & Diperbaiki
- Pra-kalkulasi cache path vektor (`LaunchVectorCache`) dan penjedaan singkat komposisi layar utama di balik tirai pembuka agar animasi launch tetap ringan dan mulus tanpa crash atau jeda awal berlebih.

## v0.3.18

### Ditambahkan
- Material **iOS Liquid Glass** pada navbar kapsul melayang & tombol orb saat menyusut (`drawLiquidGlassCapsule` lintas Android & iOS): efek kaca smoked tembus pandang tanpa blur berat, kilau tepi halus menyatu dengan tema gelap, serta animasi **scroll-collapse** pegas iOS (`NavCollapseSpring`).
- Indikator pindah tab **Elastic Morphing Lens** berpegas ganda (`NavLensLeadSpring` & `NavLensTrailSpring`): pil meregang elastis layaknya tetesan kaca saat tap antartab, *scrub* langsung, maupun *swipe* halaman, lengkap dengan pembesaran ringan ikon di bawah lensa.
- Pembaruan antarmuka bersama iOS mencakup desain Setelan ala iOS UI Kit (kartu inset bersih tanpa ikon baris) serta popup melayang pilihan (*SharedLibraryAndSettingsTabs*).

### Diubah & Diperbaiki
- Menipiskan intensitas pantulan dan garis putih pada kaca navbar agar tetap halus dan selaras dengan aksen emas `#FFC85A` serta mempertahankan kelancaran 60fps di perangkat kelas menengah.

## v0.3.17

### Ditambahkan
- Popup melayang ala iOS pada Setelan (Interval Cek Live, Kualitas Rekaman, Jadwal Rekam Otomatis, Batas Retensi Penyimpanan, Cek Pembaruan, Tentang, dan Info) serta dialog *Hubungkan Google Drive* bergaya iOS UI Kit.
- Foto profil dan nama tampilan akun Google pada kartu Cloud serta dialog pemilih akun Google Drive (dengan fallback avatar inisial).
- Ikon logo Polaroid RaKeepsake dengan warna aksen `#FFC85A` pada seluruh notifikasi Android (`DownloadWorker`, `PlatformArchiveWorker`, `UploadWorker`, `LiveMonitorService`, dan `Notifier`).

### Diubah & Diperbaiki
- Memperbarui tampilan dan interaksi navbar bawah (`SharedNavBar`): ikon aktif filled vs nonaktif outline, indikator pil horizontal konsentris saat diam yang mengembang halus saat ditahan/digeser, serta jeda pergantian halaman saat scrub agar geser kiri-kanan tetap mulus 60fps.
- Merombak tampilan Setelan memakai kartu grup inset ala iOS tanpa ikon baris maupun efek blur berat agar scrolling tetap ringan dan bebas patah-patah.

## v0.3.16

### Ditambahkan & Diubah
- Menyematkan kalimat caption postingan di bagian akhir nama berkas unduhan (bila tersedia dan valid) pada penamaan file lintas platform Android & iOS (`StorageNaming.buildFileName` / `Storage.resolveUniqueFileName`).
- Membersihkan otomatis tautan URL, karakter tidak valid sistem berkas, garis bawah internal, placeholder bawaan (`Postingan @...` / `Story @...`), serta membatasi panjang teks aman UTF-8 dan surrogate pair.
- Menjaga kompatibilitas penguraian judul & status hapus lokal di `HumanizerCore` serta `CloudLocalDeletePolicy` ketika nama berkas memuat akhiran caption.

## v0.3.15

### Diubah & Diperbaiki
- Mencegah pembuatan banyak folder `RaKeepsake` sekaligus di Google Drive ketika banyak berkas lokal diunggah bersamaan (menambahkan `folderMutex` dan cache ID folder terverifikasi per akun).
- Mengurutkan pencarian folder utama di `My Drive` (`createdTime`) dan membersihkan otomatis folder duplikat `RaKeepsake` lain yang kosong tanpa menyentuh berkas yang sudah terunggah.
- Membatalkan antrean worker Google Drive lama sebelum menjadwalkan ulang berkas ke akun Drive baru serta memakai `ExistingWorkPolicy.REPLACE`.

## v0.3.14

### Ditambahkan
- Tampilan baru `GoogleAccountChooserDialog` bergaya kartu gelap bertumpuk (avatar inisial, badge status aktif/terakhir dipakai, daftar akun tersimpan, opsi pilih/tambah akun dari perangkat, dan tombol putuskan terpisah) untuk menggantikan dialog radio lama.
- Tombol **Ganti Akun** langsung di **Setelan → Cloud** saat Google Drive sedang terhubung.
- Pelacakan kepemilikan akun pada setiap entri unggahan (`CloudUpload.accountEmail`) beserta `lastConnectedEmail` & `knownGoogleAccounts` di penyimpanan lokal.

### Diubah & Diperbaiki
- Ketika menghubungkan atau berpindah ke akun Google Drive yang berbeda, status `DONE` dari akun lama dibersihkan otomatis dari basis data (berkas lokal tetap aman) dan seluruh berkas yang masih tersimpan di perangkat langsung diantrekan ulang untuk diunggah ke Google Drive akun baru.
- Memperbaiki tampilan lencana status Google Drive pada tab Pustaka agar selalu menyesuaikan akun Drive yang sedang aktif.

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
