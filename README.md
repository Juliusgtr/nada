# Nada♪ — Pemutar Musik Ringan Airis-chan

Pemutar musik lokal untuk Android yang sangat ringan, hanya **186 KB** (versi terbaru **v1.52**), dengan tampilan pastel anime Airis-chan.

- **Android 7.0 ke atas**, HP 32-bit maupun 64-bit bisa
- Musik dibaca dari **folder yang kamu pilih sendiri**; pilihan **Pindai Semua Lagu di HP** tersedia di Pengaturan, bawaan mati, izin hanya diminta saat kamu menyalakannya
- Tanpa iklan, tanpa akun, berfungsi penuh tanpa internet (internet hanya untuk cek update dan lirik online bila kamu memintanya)


## Tampilan

| Airis Kawaii | Black Devil | Cover Vibes | Playlist |
|---|---|---|---|
| ![Tema Airis Kawaii Nada](docs/screenshots/airis-kawaii.jpg) | ![Tema Black Devil Nada](docs/screenshots/black-devil.jpg) | ![Tema Cover Vibes Nada](docs/screenshots/cover-vibes.jpg) | ![Menu Playlist Nada](docs/screenshots/playlist.jpg) |

| Statistik | Pengaturan | Equalizer |
|---|---|---|
| ![Menu Statistik Nada](docs/screenshots/statistik.jpg) | ![Menu Pengaturan Nada](docs/screenshots/pengaturan.jpg) | ![Equalizer Nada](docs/screenshots/equalizer.jpg) |


## Fitur

- Playlist dengan pencarian, favorit ♥, pengelompokan album, dan **sort** (Judul A–Z/Z–A, Terbaru, Terlama, Paling Sering Diputar, Terakhir Diputar)
- **Tab 📁 Folder** folder aslimu tampil seperti di file manager (mis. A7x, Anime Musik), ketuk folder untuk isi lagunya saja, Putar Semua/Acak/Jadikan Playlist satu ketuk
- **Playlistku** 🎧 buat playlist sendiri, tambah banyak lagu sekaligus pakai centang/Pilih Semua dengan **saringan Folder/Album/Artis** (pilih satu folder, semua lagunya langsung tercentang), putar semua atau acak; ikut Backup Data
- Judul, artis, dan album dibaca dari **tag file** (MP3/Opus/FLAC/M4A/OGG), bukan nama file; lagu tanpa tag memakai nama file
- **Lirik karaoke** 🎤 file `.lrc` senama lagu tampil sinkron seperti karaoke (ketuk baris untuk lompat), `.txt` dan lirik tertanam di tag juga dibaca
- **Lirik online** 🔎 bila lagu belum punya lirik, cari otomatis ke LRCLIB dari judul/artis/durasi, tampil besar layar penuh dengan mini player, tersimpan di cache untuk offline, bisa disimpan jadi file `.lrc` di folder musik
- **Queue Putar Berikutnya** ⏭ antrekan lagu menyela tanpa mengubah playlist, **impor/ekspor playlist M3U/M3U8**, **A-B repeat**, dan **kecepatan putar 0,5-2x**
- **Notifikasi media resmi Android** (tombol Sebelumnya/Jeda/Berikutnya di tampilan ringkas + layar kunci), **resume lagu terakhir** di posisi detiknya setelah aplikasi ditutup, dan pengaturan **filter lagu pendek tersimpan permanen**
- **ReplayGain** dari tag agar volume antarlagu rata, **smart playlist** Terakhir Diputar/Paling Sering, **filter lagu pendek** 30/60 detik, dan strip **Berikutnya** + format/bitrate + favorit satu ketuk di menu Putar
- Acak, ulang (mati/semua/satu), dan geser posisi lagu
- Timer tidur 15/30/60 menit
- Tema terang/gelap dan 4 tema warna (pink, biru, ungu, mint)
- **Tema Black Devil** 🦇 tengkorak bersayap kelelawar besar keluar lingkaran, sayap mengepak, mata merah berkedip, taring berdarah, hujan darah, kelelawar beterbangan, status bar gelap — notifikasi dan widget ikut tema
- **Tema Cover Vibes** 💿 warna pemutar mengikuti cover lagu yang diputar, cover tampil di lingkaran tengah; lagu tanpa cover memakai piringan vinyl hitam berputar
- **Menu ⚙️ Pengaturan** ringkas satu layar: Tema, Suara, Kinerja, Data, dan Aplikasi
- **Equalizer** 🎚️ 6 preset (Datar, Bass, Vokal, Treble, Pop, Rock) plus slider manual 5 band, pilihan tersimpan
- **Backup Data** 💾 ekspor/impor favorit, statistik, dan pengaturan ke satu file
- **Cek update dari dalam aplikasi** 🔔 pemberitahuan bila ada versi baru (maksimal 1x sehari) plus tombol manual Cek Update
- **Mode Ringan** 🍃 otomatis aktif di Android lama dan HP RAM kecil agar tetap smooth, bisa juga dinyalakan manual
- Playlist langsung tampil dari cache, pindai ulang di latar belakang; banner jelas bila izin folder dicabut atau SD dilepas
- Gambar WebP ringan: ukuran aplikasi turun dari 250 KB ke 142 KB (v1.52: 186 KB dengan Queue, M3U, ReplayGain, Pindai Semua, saringan Folder/Album/Artis, dan tab Folder) tanpa memangkas fitur
- Notifikasi pemutaran beranimasi Airis-chan dan widget layar utama
- Statistik dengar dan lencana
- Menu utama terkunci rapi, playlist bisa di-scroll, tampilan pas di layar pendek maupun panjang
- Di Android 7.1 ke bawah, tombol pilih folder otomatis memakai pemilih file yang aman

## Cara instal

1. Unduh `Nada-v1.52.apk` dari halaman **Releases** repositori ini (https://github.com/Juliusgtr/nada/releases/tag/v1.52), atau dari Gofile: https://gofile.io/d/TYbrkKce
2. Ketuk file APK untuk menginstal.
3. Bila muncul peringatan Play Protect (wajar untuk aplikasi di luar Play Store), ketuk **Detail selengkapnya > Tetap instal**. Jangan matikan Play Protect.
4. Buka Nada, masuk menu **Playlist**, ketuk **📁 Pilih Folder Musik**, lalu pilih folder yang berisi lagu-lagumu.

Untuk memperbarui, unduh versi terbaru dari link yang sama dan instal menimpa versi lama — playlist dan favorit tetap tersimpan. Mulai v1.22, Nada juga memberi tahu dari dalam aplikasi bila ada versi baru.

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
