# Ksatria Log — Non-Root TCP Traffic Recorder

Perekam lalu lintas TCP lokal berbasis Android `VpnService` tanpa akses root untuk menganalisis paket protokol game **KsatriaOnline / HSO (Knight Age Online)** dan menulisnya ke file `traffic-YYYYMMDD-HHmmss.log` sesuai format proxy laptop.

## Fitur Utama

- **Tanpa Root (`VpnService` + Userspace Forwarder)**: Menangkap paket IPv4 dari antarmuka TUN lokal (`10.0.0.2/32`), meneruskan semua trafik TCP & DNS UDP lewat soket yang dilindungi `VpnService.protect()` agar game dan aplikasi lain tetap berjalan normal.
- **Dekoder Protokol Game Akurat**: Memotong frame `[opcode:1B signed][length:2B BE][payload]`, membaca kunci sesi dari balasan server opcode `-40` (`INIT`), dan mendekode seluruh pesan berikutnya pada kedua arah (`C->S` dan `S->C`) menggunakan *rolling XOR key stream* secara terpisah per arah.
- **Format Log Identik**: Menghasilkan log dua baris per paket dengan zona waktu `Asia/Jakarta` (`WIB`) yang cocok langsung dengan regex parser Python:
  `^\[(.+?)\]\[(C->S|S->C)\] type : (-?\d+), msg:(.*)$`
- **Privasi Lokal**: Tidak mengirim data ke server mana pun dan tidak memerlukan izin penyimpanan luas.

## Cara Build APK di Android Studio

1. Buka folder proyek ini di **Android Studio** (Jellyfish / Koala atau lebih baru).
2. Tunggu proses Gradle sync selesai.
3. Pilih menu **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
4. Setelah selesai, klik **locate** pada notifikasi untuk mengambil file `app-debug.apk` dan pasang di ponsel Android (minimal Android 8.0 / API 26).

## Cara Build APK via GitHub Actions (Tanpa PC)

Proyek ini sudah menyertakan workflow `.github/workflows/build-apk.yml`.
1. Tekan **Push to GitHub** dari menu pengaturan AI Studio ke repositori GitHub Anda.
2. Buka repositori tersebut di browser HP, masuk ke tab **Actions**.
3. Pilih workflow **Build Debug APK** (otomatis berjalan saat push, atau tekan **Run workflow**).
4. Setelah selesai (centang hijau), buka hasil run tersebut lalu unduh artifact **`KsatriaLog-debug-apk`**, ekstrak file `.zip`-nya, dan pasang `app-debug.apk` di HP Anda.

## Cara Menggunakan Aplikasi

1. Buka **Ksatria Log**.
2. Pastikan **IP Server Game** (`54.151.177.35`) dan **Port TCP** (`19129`) sudah sesuai (tersedia chip preset untuk *Indo Naga*, *Alternatif*, atau *Port 19130*).
3. Tekan tombol **MULAI REKAM**, lalu setujui dialog izin notifikasi dan izin **VPN** sistem Android.
4. Buka dan mainkan game **KsatriaOnline / HSO** seperti biasa; paket yang terdekode akan tampil langsung di daftar paket terakhir.
5. Setelah selesai, tekan **HENTIKAN REKAMAN** (dari aplikasi atau tombol *Hentikan* di notifikasi).
6. Gunakan tombol **Bagikan** atau **Salin ke Downloads** pada daftar file log untuk memindahkan file `traffic-*.log` ke laptop analisis Anda.

> **Peringatan Keamanan**: File log berisi email dan kata sandi login game dalam bentuk hex terbaca (opcode `1` `LOGIN`). Jangan pernah membagikan file log mentah kepada orang lain.

## Keterbatasan Diketahui

- Pada ponsel dengan spesifikasi rendah atau saat trafik sangat padat (banyak paket per detik dari game maupun aplikasi latar belakang lain), pemrosesan paket userspace di Kotlin dapat menyebabkan sedikit *lag* atau kenaikan penggunaan CPU. Aktifkan opsi **Hanya catat trafik server game** (default aktif) agar proses penulisan log tetap ringan.
