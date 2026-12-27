# Changelog — recording-sdk (`com.sound.recorder:recording-sdk`)

## Belum dirilis

- **Dialog daftar lagu lebih ringkas (berlaku untuk semua app):** judul dan koin satu baris. Di build debug, tombol
  Export/Import/Identik/Status digabung ke menu `ADMIN ▾`.
- **Tab "Lagu Nasional"** di daftar tutorial untuk pengguna berbahasa Indonesia, dinyalakan per app lewat
  `ZaifSDKBuilder.isNasional(true)` (default `false`). Field Firestore `is_nasional`
  (boolean, default `false`) ditandai admin lewat tombol `☆ NASIONAL` di build debug. String baru 19 bahasa:
  `tab_all_songs`, `tab_national_songs`.

## 1.1.187

- **Wi-Fi tidak lagi wajib di Play Store** (`<uses-feature android:name="android.hardware.wifi" android:required="false" />`
  di `soundrecorder/src/main/AndroidManifest.xml`): izin `CHANGE_WIFI_STATE` membuat Play menganggap Wi-Fi sebagai fitur
  wajib, jadi perangkat tanpa Wi-Fi tidak bisa memasang app. Dengan `required="false"` perangkat itu tetap bisa memasang
  app. Manifest SDK ikut tergabung ke app host, jadi tidak ada yang perlu diubah di host.
- Versi publikasi di `soundrecorder/build.gradle` dinaikkan dari `0.0.65` ke `1.1.187`. Isi perbaikan yang sudah ada di
  bagian bawah (mis. `SafeEditText` Magnifier, dialog `requestFeature`, Firestore `applicationContext`) ikut terbawa.

## 0.0.65

### Tracking baru (Firebase)
- Event `recording_started` (`instrument`, `mode`), `recording_saved` (`instrument`), `rewards_opened`.
- Event `share_tapped` (`method`: `system` / `whatsapp`, `format`: mis. `mpeg`, `midi`, `video`) saat user membagikan
  hasil export ke luar app.

### Berbagi hasil membawa tautan app
- Bagikan dan WhatsApp (audio, MIDI, video) kini menyertakan teks `🎵 <judul> · <nama app>` dan tautan Play Store
  app host (`https://play.google.com/store/apps/details?id=<package>`) lewat `EXTRA_TEXT`. Tanpa kata yang perlu
  diterjemahkan. Tidak ada perubahan API; app host tidak perlu berubah.
- User property `app_name` (dari `setAppName`, fallback label aplikasi) dipasang sekali; daftarkan sebagai custom
  dimension di Firebase. Detail di `docs/ANALYTICS_TRACKING.md`.

### Pengingat buka app bisa diatur host (opsional, app lain tidak berubah)
- **`ReminderCustomizer`** (interface di kelas Application) + **`ReminderOverride`**: host bisa mengganti teks pengingat,
  melewati notifikasi hari itu (`skip`), mengatur pemeriksaan berikutnya (`nextInDays`, 1–7 hari), dan jeda minimal dari
  notifikasi sebelumnya (`minGapHours`, **batas bawah 20 jam** supaya tidak membanjiri pengguna). Dipanggil di Worker
  tepat sebelum notifikasi. Pengaman SDK tetap berlaku: izin notifikasi, jam sunyi 22:00–08:00, tidak muncul bila app
  baru dibuka. Tanpa implementasi, perilaku sama persis seperti sebelumnya (tiap 2 hari, jeda 48 jam).
  Dipakai Darbuka untuk pengingat streak belajar.

### ⚠️ Wajib dibaca sebelum update app host
- **Premium Pass dimatikan secara bawaan** (`PremiumPass.isEnabled = false`). Kartu Premium Pass hilang dari
  dialog Misi dan `PremiumPass.redeem()` selalu gagal, jadi koin tidak bisa lagi ditukar dengan 2 hari tanpa iklan.
  **Alasan:** terlalu murah dibanding pendapatan iklan yang hilang. Pass yang sudah ditukar tetap berlaku sampai
  habis (kartu hanya menampilkan sisa waktu, tanpa tombol perpanjang). Untuk menyalakan lagi: `PremiumPass.isEnabled = true`.
  App yang dulu punya Premium Pass sendiri (Belira) pindah ke `PremiumPass` SDK dan memanggil
  `PremiumPass.importFrom(context, "premium_pass")` sekali di thread background: pass yang masih berjalan,
  termasuk hitungan penukaran, disalin ke SDK lalu data lama dihapus. Data SDK yang sudah ada tidak ditimpa.
- **`CoinManager.addCoins` kini `@Synchronized`** (sama dengan `spendCoins`), supaya koin yang ditambah dan dipotong
  bersamaan tidak saling menimpa saldo. Belira pindah dari `CoinManager` dan `CoinNotificationWorker` miliknya ke versi SDK
  (data saldo sama: `zaif_coins` / `balance`).
- **Kartu "Koin untuk apa?"** (`CoinUses.list(context)`, data `CoinUse`): buka lagu (`CoinManager.UNLOCK_COST`),
  export lagu (`RecordingExporter.exportCoinCost`), dan video tanpa watermark (30–50, hanya app tanpa pembelian dengan
  `isVideo`). Harga dibaca dari pengaturan SDK. Menggantikan kartu "Export pakai koin" di dialog Misi SDK; panel Misi
  buatan host (Belira, Compose) memakai daftar yang sama. Teks baru 19 bahasa: `coin_uses_title`, `coin_use_unlock_song`,
  `coin_use_export`, `coin_use_video`.
- **Database rekaman naik ke versi 6** (sebelumnya 5). Migration otomatis dan aman:
  - **v5 → v6:** hanya menambah kolom `musicJson` (nullable), data lama tidak disentuh.
  - **v1–v4 → v5:** tabel dibangun ulang dan rekaman lama disalin, tidak dihapus lagi seperti versi SDK sebelumnya.
  - Sudah diuji di device: update dari v5 → semua rekaman identik.
  - **Downgrade** (APK lama dipasang di atas versi baru) tetap me-reset database, sama seperti sebelumnya. Lewat Play Store hal ini tidak terjadi.
- **App host wajib dikompilasi ulang:** `RecordingEntity` mendapat field baru `musicJson` (default `null`). Kode sumber host tidak perlu diubah.
- **Sebelum build SDK, commit file-file ini:**
  - `soundrecorder/consumer-rules.pro` (dirujuk `build.gradle`; tanpa file ini build gagal);
  - skema Room `soundrecorder/schemas/sound.recorder.widget.recording.database.AppDatabase/5.json` dan `6.json`.
- Dependency baru: `de.sciss:jump3r:1.0.5` (encoder MP3, LGPL).
- Permission baru: `WRITE_EXTERNAL_STORAGE` dengan `maxSdkVersion=28`, untuk menyimpan hasil export di Android 9 ke bawah.

### 🎁 Jatah export gratis & premium
- **Export gratis naik dari 1x jadi 3x per hari**, untuk export suara (`RecordingExporter.freeExportsPerDay = 3`)
  dan video (`TutorialVideoQuota.freePerDay = 3`, sebelumnya angka 1 ditulis langsung di kode).
  - **Alasan:** sampai SDK 1.1.136 export suara gratis tanpa batas. Setelah export diberi iklan reward
    (gratis hanya 1x sehari), pendapatan turun ±20% padahal eCPM dan rate iklan tetap bagus. Artinya
    jumlah tayangan yang turun, kemungkinan karena user kesal lalu lebih jarang main. Rekaman pertama
    sering belum bagus, jadi 1x sehari terlalu sedikit. Video tutorial memakai watermark nama app,
    jadi tiap video yang dibagikan sekaligus jadi promosi gratis.
  - Awalnya direncanakan 2, lalu diputuskan pemilik app jadi 3 (2026-11-04). Pantau event
    `reward_ad_result` dan retensi 1–2 minggu; kalau pendapatan iklan reward turun banyak, turunkan per app.
  - Tiap app tetap bisa mengatur sendiri, misalnya `freeExportsPerDay = 1`. 0 = selalu wajib iklan.
  - Baru: `RecordingExporter.freeExportsLeft(context)` untuk sisa jatah hari ini. Dialog export SDK
    sekarang menampilkan sisanya.
  - Jatah video yang sudah dipakai hari ini dengan SDK lama dihitung 1 (data lama tetap terbaca).
- **Teks:** `export_first_free` kini tanpa angka ("Export gratis hari ini, tanpa iklan") karena dipakai
  langsung oleh Dholak dan Gendang Elektronik. Teks baru `export_free_left` (dengan angka sisa).
  `tutorial_video_free_hint` sekarang berisi `%1$d`, jadi panggil dengan angka jatah. Semua di 19 bahasa.
- **Notif klaim koin tidak muncul lagi untuk pembeli premium (Remove Ads).** Baru: `PremiumPurchase`
  (`sound.recorder.widget.rewards`).
  - **Alasan:** pembeli premium tidak memakai misi/koin, jadi notif "klaim koin" hanya mengganggu.
    Pengingat buka app (`AppReminderWorker`) **tetap muncul** untuk semua user.
  - **App host wajib memanggil** `PremiumPurchase.setPurchased(context, true)` saat pembelian terbaca
    (saat app dibuka, di callback `BillingManager`, setelah `checkHistory()`). SDK tidak tahu status beli
    karena disimpan di prefs milik app. Tanpa panggilan ini perilakunya sama seperti sebelumnya.
  - Cukup memanggil `CoinNotificationWorker.cancel()` tidak cukup: SDK menjadwalkannya lagi tiap app dibuka.
  - Premium Pass (tukar koin) tidak dihitung sebagai pembelian.
- Aturan lengkap (termasuk menyembunyikan tombol Misi untuk pembeli): `docs/MISSIONS_PREMIUM_RULE.md`.
- **Video saat jatah gratis habis — HANYA untuk app tanpa pembelian Remove Ads/premium.** Flag baru
  `ZaifSDKBuilder.hasPremiumPurchase(false)` (default `true`, jadi app lain tidak perlu diubah). Darbuka memanggilnya.
  App dengan pembelian yang lupa mengisi `onPremiumPurchased` hanya melihat "coba lagi besok", bukan iklan/koin.
  Detail:
  dialog kini menawarkan **tonton iklan** dan **bayar koin** (`RecordingExporter.exportCoinCost`, bila
  `isCoin`). Hasilnya tetap versi gratis (watermark). Tanpa iklan dan koin, dialog bilang "coba lagi besok".
  - **Alasan:** sebelumnya dialog "Premium" muncul tanpa tombol beli, jadi user mentok.
  - App yang punya pembelian tidak berubah (tetap dialog Premium + tombol beli).
  - Baru: parameter `onRequestReward` di `RecordingVideoExport.option`; diisi otomatis oleh
    `InstrumentControlPanel` (lewat `adRequestListener`, tipe `"export"`) dan `InstrumentTutorialDialog`.
    User Premium Pass juga boleh menonton iklan untuk video, karena pass tidak membuka video.
  - Teks baru di 19 bahasa: `tutorial_video_limit_title`, `tutorial_video_limit_message`, `tutorial_video_limit_tomorrow`.
  - **Pilihan tanpa watermark: 50 koin** (`TutorialVideoQuota.noWatermarkCoinCost`, 0 = disembunyikan), di dialog yang
    sama dan hanya untuk app tanpa pembelian. **Alasan:** koin dari misi jadi lebih berharga, sementara pilihan
    10 koin / iklan tetap memakai watermark (promosi gratis). Video berbayar ini tidak memakai jatah gratis.
    Teks baru: `tutorial_video_no_watermark` (19 bahasa).
  - **Switch "Hapus watermark" di dialog custom video** (app tanpa pembelian + `isCoin`). Selama jatah gratis
    masih ada: `TutorialVideoQuota.removeWatermarkCoinCost` (default 30, 0 = disembunyikan). Setelah jatah habis
    (video dibuka lewat iklan): harga `noWatermarkCoinCost` (50); sudah bayar 10 koin → switch tinggal 40,
    jadi total tanpa watermark selalu 50. Koin switch baru dipotong saat tombol Mulai (tombol menampilkan
    harganya); saldo kurang → toast dan switch kembali mati. Switch tidak diingat, selalu mati saat dialog dibuka.
    **Video 30 koin tetap memakai satu jatah gratis** (`TutorialVideoStyle.usesFreeSlot`): koin hanya membayar
    hapus watermark. Tanpa ini user yang selalu bayar 30 tidak pernah menghabiskan jatah, jadi harga 50 tidak berlaku.
  - **Koin video dikembalikan bila batal / gagal** (10, 50, maupun switch): dialog custom video ditutup tanpa
    Mulai, rekaman dibatalkan, atau gagal dimulai / disimpan. Analytics: `coin_earned` dengan source `refund`.
    Teks baru: `tutorial_video_remove_watermark_coins` (19 bahasa).
  - **Teks petunjuk dialog custom video tidak lagi menyebut Premium di app tanpa pembelian**:
    `tutorial_video_free_hint_coins` ("…Hapus pakai koin") bila switch tampil, `tutorial_video_free_hint_basic`
    bila koin mati. App dengan pembelian tetap `tutorial_video_free_hint`. 19 bahasa.

### ✨ Fitur baru
- **`HostRecordingVideo.option(...)`**: pilihan VIDEO di dialog export untuk layar host yang bukan panel instrumen
  (dipakai Gamelan Studio). Membungkus alur video panel (jatah gratis per hari, iklan / koin / beli premium,
  `videoAdWithPurchase`, watermark) tanpa mengubah aturannya. Host membuat `RecordingEntity` sendiri, memutarnya di
  layarnya lewat callback `play`, lalu memasang hasilnya ke `RecordingExportDialog.show(..., video = ...)`.
- **`ZaifSDKBuilder.videoAdWithPurchase(true)`** (bawaan false): untuk app yang PUNYA pembelian. Saat jatah
  video gratis habis, dialog Premium tetap ada tombol beli dan ditambah tombol "Tonton iklan" yang membuka satu
  video berwatermark. Butuh `onRequestAd` terisi di `InstrumentTutorialDialog`. App tanpa pembelian tidak terpengaruh.
- **Lagu (MP3) ikut terekam.** Saat merekam sambil memutar lagu dari daftar musik, yang dicatat adalah lagu, posisi, volume, serta kapan lagu diputar, dijeda, digeser, atau diganti.
  - **Saat rekaman diputar ulang:** lagu berbunyi sinkron dengan ketukan. Lagu di daftar musik dijeda otomatis supaya tidak bertabrakan.
  - **Saat export MP3:** lagu di-mix langsung dari file aslinya, sehingga jernih.
  - **Mode yang menyimpan lagu:** *alat musik saja* dan *mic + earphone*. Mic lewat speaker tidak menyimpan lagu karena mic sudah menangkapnya (supaya tidak dobel).
  - **Lagu bawaan app** disimpan dengan nama resource, bukan ID, karena ID berubah tiap build. Lagu yang sudah tidak ada atau izinnya dicabut dilewati, dan rekaman tetap diputar.
- **Potong rekaman (trim):** di daftar rekaman ada tombol *Potong*. Geser dua pegangan untuk memilih bagian yang disimpan; posisi ketukan dan lagu terlihat di penggesernya.
  - Hasilnya disimpan sebagai **rekaman baru** "<nama> (potongan)". Rekaman asli tidak berubah.
  - Audio mic dipotong dengan remux (tanpa encode ulang): cepat, kualitas tetap, dan file 3GP lama ikut menjadi `.m4a`.
  - Ketukan dan lagu ikut dipangkas serta digeser.
  - **Tombol "▶ Putar bagian ini"** di dialog Potong: hanya bagian yang dipilih yang diputar (ketukan, audio mic, dan lagu), dengan garis posisi yang bergerak di penggeser. Pratinjau berhenti sendiri di titik akhir, dan juga berhenti saat pegangan digeser, Simpan ditekan, atau dialog ditutup. Panel memasangnya lewat parameter opsional baru `onPreview` / `onStopPreview` di `RecordingListDialogHelper.show()`. Kalau `null`, tombol tidak ditampilkan, jadi pemanggil lama tidak berubah.
- **Rekam lapis (overdub):** di daftar rekaman ada tombol *Rekam lapis*. Rekaman dasar diputar (ketukan, audio mic, dan lagu), lalu ketukan baru direkam di atasnya.
  - Hasilnya disimpan sebagai **rekaman baru** "<nama> + lapis". Rekaman dasar tidak berubah.
  - Audio mic rekaman dasar **disalin** ke file sendiri, sehingga menghapus salah satu rekaman tidak merusak yang lain. BATAL tidak pernah menghapus audio rekaman dasar.
  - Ketukan dari pemutaran ulang tidak ikut terekam, walaupun host memanggil `recordEvent` dari `onPlaybackEvent`.
  - **Rekaman dasar lewat speaker:** suara pad sudah ada di audio mic, jadi hanya ketukan baru yang disimpan dan pad tidak di-mute.
  - Versi ini baru mendukung lapisan berupa ketukan alat musik; rekam lapis dengan mic belum didukung.
  - `RecordingListDialogHelper.show()` mendapat parameter opsional `onOverdub`. Kalau `null`, tombolnya disembunyikan. Overload lama tetap ada.
- **Nada panjang (pianika, suling, dan instrumen lain yang memakai `OFF`)** tidak lagi hilang atau menggantung:
  - **potong:** nada yang ditahan melewati titik awal dibunyikan ulang di awal potongan, dan nada yang masih ditahan di titik akhir diberi `OFF`;
  - **stop rekam saat nada masih ditahan:** diberi `OFF` otomatis (termasuk rekaman yang dipulihkan dari draft);
  - **Stop saat putar ulang / akhir rekam lapis / akhir pemutaran rekaman lama:** host dikirimi `OFF` untuk nada yang masih berbunyi. Saat layar ditutup tidak ada callback ke host;
  - **perkusi (tanpa `OFF`) tidak berubah sama sekali.**
- **Ikon lagu di daftar rekaman:** rekaman yang berisi lagu menampilkan "🎵 judul lagu".
- **Autosave rekaman:**
  - draft ditulis tiap 5 detik selama merekam; kalau app mati mendadak, rekaman dipulihkan saat layar instrumen dibuka lagi (dengan toast);
  - dialog simpan yang ditutup lewat Back atau tap di luar, atau keluar dari layar saat merekam, sekarang **disimpan otomatis** dengan nama "Simpan otomatis <tanggal>";
  - tombol **BATAL** tetap membuang rekaman.
- **Export rekaman ke MP3 dan MIDI**, lalu bisa dibagikan (chooser atau WhatsApp) atau disimpan ke perangkat.
  - **1x export gratis per hari tanpa iklan**; export berikutnya di hari yang sama meminta rewarded ad. Jatah di-reset setiap ganti tanggal (waktu lokal HP) dan baru terpakai kalau export berhasil (export yang gagal atau dibatalkan tetap gratis). Atur dengan `RecordingExporter.freeExportsPerDay` (default `1`, `0` = selalu pakai iklan).
  - Untuk merender suara pad ke MP3, host memasang `RecordingExporter.resolver` (lihat `RecordingExportResolver`).
  - Set `resolver` ke `null` di `onDestroyView` supaya tidak terjadi leak.
  - **Tanpa `resolver`, MP3 tidak bisa berisi suara pad.** Rekaman *alat musik saja* hanya bisa diekspor ke MIDI (dibunyikan synth HP, jadi suaranya beda); rekaman *mic + earphone* hanya berisi suara mic.
  - `ExportSample.rate` (default `1`): untuk host yang menggeser pitch sampel (`rate` di `SoundPool.play()` atau engine native), isi dengan `2^(semitone/12)` dikali pitch global.
  - Samakan `RecordingExporter.maxPolyphony` dengan batas suara di engine host.
- **Notifikasi pengingat buka app** tiap 2 hari, pukul 20:30–21:30.
  - Teks ucapan mengikuti bahasa HP (17 bahasa) dan jam.
  - Tidak muncul di jam tenang (22:00–08:00).
- Komponen `EqualizerBarsView` untuk dialog volume dan daftar musik.

### 🎙️ Peningkatan fitur rekam
- **Kualitas mic:** AAC 44,1 kHz / 128 kbps `.m4a` (sebelumnya 3GP sekitar 8 kHz). Device yang tidak mendukung otomatis kembali ke setelan lama.
- **Sinkron mic dan ketukan:** ketukan disejajarkan dengan saat mic benar-benar mulai, dan saat diputar ulang ketukan menunggu audio siap. Jam rekaman memakai `elapsedRealtime`, jadi tidak lompat walau jam HP berubah.
- **Durasi rekaman mic** memakai panjang audio aslinya, bukan hanya ketukan terakhir.
- **File mic dari rekaman yang dibatalkan** (atau rekaman tanpa ketukan) dihapus, supaya penyimpanan tidak menumpuk.

### 🎨 Tampilan
- **Dialog daftar musik muat di layar landscape** (1.1.179): di Xiaomi Mi Max 2 saat lagu diputar
  hanya satu lagu yang terlihat penuh, karena header, tab, kolom cari, dan kartu pemutar dua baris (±28% tinggi layar) memakan
  ±75% tinggi. Di layar landscape (`MusicListDialogHelper.isCompact`, dibaca dari piksel layar, tanpa angka dp; semua ukuran tetap sdp): kartu pemutar jadi **satu baris**
  (tile, judul, seekbar, volume, stop, play), header/tab/kolom cari dan baris lagu dirampingkan. Di landscape kartu pemutar kini **di bawah daftar** (bagian dari kolom), tidak melayang
  menutupi baris terbawah. `MusicSeekBar`: track dan thumb di 40% tinggi (dulu tengah) dan thumb sedikit lebih kecil, supaya tidak
  menimpa label waktu (berlaku di semua layar). Terukur di Mi Max 2: 3 lagu penuh terlihat saat memutar. Portrait tidak
  berubah. Hanya tampilan, id view dan listener sama.
- **Dialog volume** lebih hidup: tile ikon bergradasi dan equalizer yang bergerak saat slider digeser.
- **Dialog daftar MP3** didesain ulang (header, tab, pencarian, kartu player) dan tampil immersive, tanpa nav bar. Logika tidak berubah.
- **Dialog daftar rekaman** dan **bottom sheet catatan** mendapat tampilan baru.
- **Dialog di mode portrait** dirapikan, landscape tidak berubah (1.1.175): "Atur tampilan video" (pratinjau lebih sempit,
  kolom opsi lebih lebar, label warna di baris sendiri), "Simpan rekaman" (lebar 86%, sebelumnya dikunci 50%), dan
  "Jadi Premium" video (dua tombol utama sama lebar, "Tutup" di bawahnya; tiga tombol sebaris dulu melebihi lebar dialog).
- **Overlay video di portrait lebih kecil, landscape tidak berubah** (1.1.176): pil judul lagu 5,5% → 3,2% tinggi video
  dan kotak nomor not 9% → 5,5% (`titleSizeFactor` / `noteSizeFactor`). Dulu di video portrait (misalnya 576×1280)
  judul setinggi ±70 px menimpa judul milik app. Pratinjau "Atur tampilan video" memakai fungsi yang sama.
- **Banner AdMob tidak lagi tertutup status bar di Android 10 ke bawah** (1.1.177): `setupHideStatusBar` dulu hanya memasang
  `LAYOUT_*`, sehingga isi digambar di bawah status bar tetapi status bar tidak disembunyikan (terlihat di Xiaomi Mi Max 2 /
  MIUI landscape). Sekarang juga memasang `FULLSCREEN` (+ `HIDE_NAVIGATION` dan `IMMERSIVE_STICKY` bila `hide = true`) dan
  memasangnya ulang di `onWindowFocusChanged`, karena iklan layar penuh dan dialog sistem mengembalikan flag itu.
  `BaseGameActivity` juga menggeser `bannerContainer` turun setinggi status bar bila status bar masih tampil (margin 0 saat tersembunyi).
  Belum dites di Mi Max 2; baru dikompilasi dan dibangun di app Real Santoor.
- **Navigation bar tidak lagi muncul tiap dialog terbuka** (1.1.177): jendela dialog tidak mewarisi mode fullscreen Activity,
  jadi bar muncul di semua app (terlihat di Realme C21Y, Android 11: diukur lewat `dumpsys window`, `nav visible=true`
  saat dialog Volume/List Rec terbuka, `false` sesudah perbaikan). Ditambahkan `Window.hideSystemBars()` dan
  `Dialog.immersive()` (`util/DialogSystemBars.kt`), dipasang di semua `Dialog(...)`, `BottomSheetDialog(...)` dan
  `AlertDialog.Builder(...).create()` milik SDK, plus callback di `BaseActivityWidget` yang menerapkannya ke setiap
  `DialogFragment` (termasuk milik app host). Belum tercakup: dialog berantai `AlertDialog.Builder(...).show()` di layar admin,
  dialog izin sistem Android, dan layar iklan layar penuh milik Google (`AdActivity`) yang memang menampilkan bar.
- **Navigation bar muncul lagi begitu layar disentuh** (1.1.177): di Realme C21Y (Android 11) app yang temanya tidak
  `windowFullscreen` (mis. app host di repo SDK) menampilkan navigation bar setelah satu ketukan di area kosong, dan bar
  bertahan walau sudah di-hide lewat `insetsController`. `setupHideStatusBar` sekarang juga memasang `FLAG_FULLSCREEN`, jadi
  tidak bergantung pada tema app. Pemasangan ulang saat fokus kembali (`onWindowFocusChanged`) berlaku di semua versi Android
  (dulu hanya Android 10 ke bawah). Terukur lewat `dumpsys window`: sebelum `visible=true` setelah ketukan, sesudah
  `visible=false` di layar game, saat dialog Volume dibuka dan sesudah ditutup.
- **Interstitial menunggu layar tenang sebelum tampil** (1.1.177): CTR interstitial Darbuka 11% (normal sekitar 3 sampai 7%)
  dicurigai klik tidak sengaja, karena iklan yang sudah dimuat muncul seketika di bawah jari pemain (setelah menekan tombol
  mode di Home atau tombol Kembali di layar main). `showInterstitialIfAllowed` sekarang menunggu tanpa sentuhan selama 0,8 detik
  (`TOUCH_QUIET_MS`), maksimal 2,5 detik. Bila pemain terus menyentuh sampai batas itu, iklan dilewati dan `onFinished` tetap jalan
  (iklan tetap termuat). Ketukan ganda saat menunggu tidak menavigasi dua kali. Aturan jeda 90 detik antar iklan tidak berubah.
  Terukur di Realme C21Y (Real Santoor, satu ketukan Mainkan): iklan muncul sekitar 1,7 detik setelah ketukan, termasuk
  latensi adb sekitar 0,8 detik. Kasus pemain terus menyentuh belum diuji di HP.

### ⚠️ Catatan versi 1.1.178 / 1.1.179
- **1.1.178 gagal build di JitPack** (tidak bisa dipakai): `distributionSha256Sum` di `gradle-wrapper.properties` masih milik Gradle
  9.4.1 padahal URL sudah 9.7.1, jadi unduhan bersih gagal verifikasi (di komputer lokal tidak ketahuan karena Gradle sudah ter-cache).
  Diperbaiki di commit `6703d09`. **Pakai 1.1.179**; semua perubahan yang tadinya untuk 1.1.178 ada di 1.1.179.
  Pelajaran: setiap naik versi Gradle wrapper, ganti URL **dan** checksum (`https://services.gradle.org/distributions/gradle-<versi>-bin.zip.sha256`),
  lalu coba `GRADLE_USER_HOME=<folder kosong> ./gradlew --version` agar unduhan bersih ikut terverifikasi.

### 🐛 Perbaikan
- **Crash `requestFeature() must be called before adding content` saat menekan REC** (Crashlytics Darbuka, `InstrumentDialogHelper.showRecordChooseDialog`):
  sejak 1.1.177 dialog memanggil `.immersive()` (menyentuh `decorView`) SEBELUM `requestWindowFeature(FEATURE_NO_TITLE)`; jendela sudah mulai
  dibangun sehingga permintaan fitur ditolak di sebagian HP (terlihat di Android 6). Urutan dibalik di 12 tempat (`InstrumentDialogHelper` x7,
  `FragmentSettings`, `BaseActivityWidget` x2, `BaseFragmentWidget` x2): `requestWindowFeature` dulu, baru `immersive()`. Tanpa perubahan API.
- **Crash `NullPointerException: Magnifier.getPosition()` saat menyentuh EditText** (Crashlytics Pianika, Samsung Android 15; bug framework di
  `Editor$InsertionHandleView`): di API 29+ handle kursor (teardrop) pada EditText SDK diganti drawable transparan lewat
  `makeTouchSafe()` / `SafeEditText`, sehingga Magnifier tidak terpakai. `SafeEditText`, `SafeTextInputEditText` dan
  `SafeArrowKeyMovementMethod` juga menangkap NPE (dicatat sekali sebagai non-fatal). Kursor tetap bisa dipindah dengan mengetuk
  teks; handle pilihan teks tidak berubah. Tanpa perubahan API.
- **Crash `InflateException ... Error inflating class android.webkit.WebView` di layar Video** (Crashlytics Pianika, `activity_list_video`):
  layout itu memuat `WebView` pemutar YouTube di dalam `playerContainer` yang disembunyikan, padahal tidak ada kode yang memakainya
  (video dibuka lewat Intent ke app YouTube). Di HP yang WebView-nya hilang, sedang diperbarui, atau rusak, meng-inflate WebView
  gagal dan seluruh layar Video crash. `playerContainer`, `youtube_webview` dan `btnClosePlayer` dihapus dari layout (`FragmentVideo`,
  `BottomSheetVideo`); tampilan dan perilaku tidak berubah. Tanpa perubahan API.
- **Kebocoran Activity di callback Firestore** (ditemukan LeakCanary di Pianika): saran, laporan bug, request lagu dan kirim catatan
  memakai `applicationContext` di callback `add().addOnSuccessListener`. Sebelumnya callback yang tertunda (HP offline) menahan
  Activity yang sudah ditutup lewat antrean tulis Firestore. Tanpa perubahan API; app host tidak perlu berubah.
- **Retry banner game kini naik bertahap, tidak lagi ±2 permintaan per menit selamanya** (1.1.181): setelah retry cepat habis, dulu
  tiap 60 dtk banner mengulang retry cepat (3 dtk) dari awal, jadi saat no-fill berkepanjangan ada ±2 permintaan iklan per menit
  sampai Activity ditutup. Sekarang tiap retry lambat hanya SATU percobaan dengan jeda naik: 60 dtk, 2 mnt, 5 mnt (maks), dan
  kembali ke awal setelah banner berhasil dimuat. Terukur di Mi Max 2 (no-fill): gagal 23:14:12, retry +60 dtk, lalu +120 dtk.
  Komentar "backoff 3s, 6s, 12s" diluruskan: dengan `maxBannerRetry = 2` hanya jeda 3 dtk yang terjadi sebelum retry lambat.
  Berlaku untuk semua app yang memakai `BaseGameActivity`. Tidak ada yang perlu diubah di host.
  **Belum dikerjakan:** mencoba banner segera saat internet pulih di tengah sesi (sempat dicoba, tidak terbukti jalan di HP, dibuang).
- **Crash `IndexOutOfBoundsException: setSpan (-1 ... -1) starts before 0` saat menyentuh EditText di dialog** (1.1.180): Crashlytics
  Darbuka 1.95 (SDK 1.1.171), OPPO CPH1803 Android 8.1, 12 Nov 2026. Stack: `ArrowKeyMovementMethod.onTouchEvent` ->
  `Selection.setSelection`, tanpa frame app. Android menghitung posisi karakter yang disentuh = -1; penyebabnya di sistem
  (Android 8.x/ColorOS), tidak bisa dihilangkan dari sisi kita, jadi ini **jaring pengaman**, bukan perbaikan akar: file baru
  `ui/SafeEditText.kt` berisi `SafeArrowKeyMovementMethod` (menelan `IndexOutOfBoundsException` dari `onTouchEvent`, sentuhan
  itu diabaikan, dicatat SEKALI per proses ke Crashlytics sebagai non-fatal), `SafeEditText`, `SafeTextInputEditText`, dan
  `EditText.makeTouchSafe()`. Dipasang di semua EditText SDK (±30 tempat: dialog musik, rekaman, tutorial, kritik/saran,
  laporan bug, catatan, simpan rekaman, bottom sheet, layout XML). Tampilan sama; di XML hanya nama tag. **Belum bisa direproduksi**
  (EditText biasa tidak crash di Android 6 dan 7.1), jadi efeknya baru terbukti dari Crashlytics setelah rilis.
  **Host:** EditText buatan app sendiri tidak ikut terlindungi; pakai `SafeEditText` di XML atau `makeTouchSafe()` di kode
  (Darbuka: `pad/SoundPickerDialogHelper.kt`, 4 EditText).
- **App tidak crash lagi saat WorkManager tidak bisa membuka databasenya** (1.1.179): Crashlytics Darbuka melaporkan
  `SQLiteCantOpenDatabaseException: unable to open database file (code 14)` dari `ForceStopRunnable`, lalu
  "The file system on the device is in a bad state. WorkManager cannot access the app's internal data store."
  Error ini dilempar di thread internal WorkManager, di luar `try/catch` di `MyApp`, sehingga app crash. Penyebabnya di perangkat
  (penyimpanan penuh atau rusak, data app terhapus saat berjalan, ruang kedua), bukan di kode kita. `MyApp.workManagerConfiguration`
  kini memasang `setInitializationExceptionHandler`: error dicatat ke log dan ke Crashlytics sebagai non-fatal. Di HP seperti itu
  pengingat/notifikasi terjadwal tidak jalan, fitur lain normal. Berlaku untuk semua app yang memakai `MyApp`.
- **Layar admin Bug Report** (`BugReportAdminFragment`) tidak lagi memakai layout Song Request: judulnya
  salah ("Song Request Admin") dan teks kosongnya "Belum ada request lagu". Sekarang punya layout sendiri
  (`fragment_bug_report_admin`, `item_bug_report`) dengan judul "Bug Report Admin", deskripsi sampai 6 baris,
  dan baris info perangkat di tiap laporan. Logika data tidak berubah.
- **Iklan reward tidak perlu ditekan ulang.** Kalau iklan belum siap, muncul dialog "Iklan sedang disiapkan…" (dengan tombol Batal), lalu iklan tampil otomatis begitu selesai dimuat. Kalau AdMob gagal dimuat atau lebih dari 8 detik padahal internet hidup, reward tetap diberikan. Kalau internet mati atau terjadi error jaringan (termasuk karena pemblokir iklan), **tidak ada reward** dan muncul pesan "tidak ada koneksi internet". Batal, Back, atau meninggalkan app membatalkan tanpa reward. Berlaku untuk semua pemakai `showRewardedAd` (export, buka lagu, dan lain-lain); API tidak berubah.
- **Export di daftar tutorial** (lagu lokal dan online), memakai dialog export yang sama:
  - premium tanpa iklan;
  - lagu yang baru dibuka dengan iklan atau koin tidak diminta iklan lagi;
  - metadata lagu lokal kosong, sama seperti saat lagu dimainkan;
  - `OFF` di akhir not hanya untuk `isSustained = true`. Default `showLocal(isSustained)` kini `false`; sebelumnya parameter ini tidak dipakai.
- **Terjemahan:** toast "Recording failed" dan label sumber lagu (ASSET / STORAGE) di daftar musik kini mengikuti bahasa HP (19 folder bahasa).
- **Notifikasi koin:**
  - tidak lagi gagal saat dijadwalkan tanpa data input;
  - hanya muncul kalau bonus harian memang bisa diklaim dan notifikasi diizinkan;
  - dijadwalkan ulang setelah klaim;
  - hanya aktif untuk app dengan `isCoin = true`.
- **Iklan:** callback interstitial dan rewarded tidak lagi menahan referensi kuat ke Activity (memory leak).
- **Catatan lokal:** `DatabaseHelper` kini singleton (`getInstance`), memperbaiki error "attempt to re-open an already-closed object". Konstruktor lama tetap ada, tapi deprecated.

### 🧪 Pengujian
- **Unit test:** 24 test lolos (`MidiFileWriterTest`, `StreamResamplerTest`, `MusicRecordTrackerTest`, `RecordingTrimTest`, `SustainNotesTest`).
- **Diuji di device (Android 16):**
  - migration database;
  - autosave dan pemulihan setelah app dimatikan (force-stop);
  - Batal dan Simpan;
  - rekam dengan lagu, putar ulang, dan export MP3 dengan lagu;
  - mic HQ, termasuk fallback ke rekaman lama;
  - potong rekaman (ketukan + lagu, m4a, 3GP) dan pemutaran hasilnya;
  - rekam lapis di atas rekaman ketukan + lagu, mic + earphone, dan mic lewat speaker; BATAL; pemulihan setelah app mati di tengah rekam lapis.
- **Diuji di HP low-end Realme C21Y (2,8 GB, Android 11):**
  - update dari build lama (DB v5 → v6);
  - lagu dari penyimpanan HP (content URI);
  - mic HQ, potong, rekam lapis;
  - frame tersendat < 0,6%, p99 ≤ 13 ms;
  - memori stabil.
- **Belum diuji:**
  - nada panjang di app pianika/suling sungguhan;
  - device Android 5–8;
  - update dari versi Play Store pada app host.
