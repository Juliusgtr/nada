# Nada♪ — Pemutar Musik Ringan Airis-chan

Pemutar musik lokal untuk Android yang sangat ringan, hanya **226 KB**, dengan tampilan pastel anime Airis-chan.

- **Android 7.0 ke atas**, HP 32-bit maupun 64-bit bisa
- Musik hanya dibaca dari **folder yang kamu pilih sendiri** — tanpa izin akses semua file
- Tanpa iklan, tanpa akun, berfungsi penuh tanpa internet


## Tampilan

| Pemutar | Playlist Album | Statistik | Black Devil | Pilih Tema |
|---|---|---|---|---|
| ![Pemutar Nada](docs/screenshots/pemutar.jpg) | ![Playlist Album Nada](docs/screenshots/playlist-album.jpg) | ![Statistik Dengar Nada](docs/screenshots/statistik.jpg) | ![Tema Black Devil Nada](docs/screenshots/black-devil.jpg) | ![Pilih Tema Nada](docs/screenshots/pilih-tema.jpg) |


## Fitur

- Playlist dengan pencarian, favorit ♥, dan pengelompokan album
- Acak, ulang (mati/semua/satu), dan geser posisi lagu
- Timer tidur 15/30/60 menit
- Tema terang/gelap dan 4 tema warna (pink, biru, ungu, mint)
- **Tema Black Devil** 🦇 tengkorak bersayap kelelawar besar keluar lingkaran, sayap mengepak, mata merah berkedip, taring berdarah, hujan darah, kelelawar beterbangan, status bar gelap — notifikasi dan widget ikut tema
- **Tema Cover Vibes** 💿 warna pemutar mengikuti cover lagu yang diputar, cover tampil di lingkaran tengah; lagu tanpa cover memakai piringan vinyl hitam berputar
- Notifikasi pemutaran beranimasi Airis-chan dan widget layar utama
- Statistik dengar dan lencana
- Menu utama terkunci rapi, playlist bisa di-scroll, tampilan pas di layar pendek maupun panjang
- Di Android 7.1 ke bawah, tombol pilih folder otomatis memakai pemilih file yang aman

## Cara instal

1. Unduh `Nada-vX.Y.apk` (nama file mencantumkan versi, contoh `Nada-v1.20.apk`) dari halaman **Releases** repositori ini, atau dari Gofile: https://gofile.io/d/TYbrkKce
2. Ketuk file APK untuk menginstal.
3. Bila muncul peringatan Play Protect (wajar untuk aplikasi di luar Play Store), ketuk **Detail selengkapnya > Tetap instal**. Jangan matikan Play Protect.
4. Buka Nada, masuk menu **Playlist**, ketuk **📁 Pilih Folder Musik**, lalu pilih folder yang berisi lagu-lagumu.

Untuk memperbarui, unduh versi terbaru dari link yang sama dan instal menimpa versi lama — playlist dan favorit tetap tersimpan.

## Izin

Nada hanya meminta izin yang benar-benar perlu: notifikasi pemutaran dan layanan latar depan agar musik tetap jalan saat layar mati. Lagu hanya dibaca dari folder pilihanmu, tidak ada akses ke SMS, kontak, lokasi, kamera, atau mikrofon.

## Melaporkan error

Tulis di Issues atau komentar dengan format:

- Merek dan tipe HP
- Versi Android
- Versi Nada (lihat di pengaturan aplikasi, ada tombol **📋 Salin laporan** yang menyalin info ini otomatis)
- Langkah yang dilakukan sampai error muncul, beserta screenshot bila bisa

## Membangun sendiri

Kode sumber ada di `index.html` (tampilan) dan folder `android/` (pembungkus native). Skrip `android/build.sh` membangun APK secara manual dengan aapt2/javac/d8/apksigner; kamu perlu keystore milikmu sendiri dan mengatur variabel lingkungan `KEYSTORE_PASSWORD`.

## Lisensi

MIT © 2026 Julius. Lihat berkas [LICENSE](LICENSE).
