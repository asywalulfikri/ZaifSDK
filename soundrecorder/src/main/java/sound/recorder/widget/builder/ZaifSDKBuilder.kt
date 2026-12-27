package sound.recorder.widget.builder

import android.content.Context

class ZaifSDKBuilder private constructor(
    private val context: Context
) {
    var appName: String = ""
    var versionCode: Int = 1
    var versionName: String = "1.0"
    var applicationId: String = ""
    var developerName: String = ""
    var showNote = false
    var showChangeColor = false
    var backgroundWidgetColor = "#FFFFFF"
    var showListSong = true
    var showVolume = true
    var showTooltip = false
    var fcmKey = ""
    var isPromotNot = false
    var isPromotNote = false

    var isDownload = false

    var isLockRec = false

    var isLockMusic = false

    var isCoin = false

    var isFilterTutorial = false

    var isVideo = false

    /** Tab "Lagu Nasional" di daftar tutorial (hanya muncul di HP berbahasa Indonesia). */
    var isNasional = false

    /**
     * True bila app TIDAK menjual Remove Ads/premium (mis. Darbuka). Disimpan terbalik agar data lama
     * (Gson mengisi field yang hilang dengan false) aman: default = app dianggap punya pembelian.
     */
    var noPremiumPurchase = false

    /**
     * App PUNYA pembelian, tapi saat jatah video gratis habis dialog Premium juga menawarkan
     * "Tonton iklan" (satu video berwatermark). Tidak berlaku di app tanpa pembelian (sudah dapat).
     */
    var videoAdWithPurchase = false

    fun setAppName(value: String) = apply { appName = value }
    fun setVersionCode(value: Int) = apply { versionCode = value }
    fun setVersionName(value: String) = apply { versionName = value }
    fun setApplicationId(value: String) = apply { applicationId = value }
    fun setDeveloperName(value: String) = apply { developerName = value }
    fun showNote(value: Boolean) = apply { showNote = value }
    fun showChangeColor(value: Boolean) = apply { showChangeColor = value }
    fun setBackgroundWidgetColor(value: String) = apply { backgroundWidgetColor = value }
    fun showListSong(value: Boolean) = apply { showListSong = value }
    fun showVolume(value: Boolean) = apply { showVolume = value }
    fun showTooltip(value: Boolean) = apply { showTooltip = value }
    fun setFcmKey(value: String) = apply { fcmKey = value }
    fun isPromotNot(value: Boolean) = apply { isPromotNot = value }
    fun isPromotNote(value: Boolean) = apply { isPromotNote = value }

    fun isDownload(value: Boolean) = apply { isDownload = value }
    fun isLockRec(value: Boolean) = apply { isLockRec = value }
    fun isLockMusic(value: Boolean) = apply { isLockMusic = value }

    fun isFilterTutorial(value: Boolean) = apply { isFilterTutorial = value }

    fun isCoin(value: Boolean) = apply { isCoin = value }

    fun isVideo(value: Boolean) = apply { isVideo = value }

    fun isNasional(value: Boolean) = apply { isNasional = value }

    /**
     * Apakah app menjual Remove Ads/premium. Default true (tidak perlu dipanggil).
     * Panggil `hasPremiumPurchase(false)` HANYA di app tanpa pembelian: saat jatah video gratis
     * habis, user ditawari tonton iklan / bayar koin. App dengan pembelian tetap dialog Premium.
     */
    fun hasPremiumPurchase(value: Boolean) = apply { noPremiumPurchase = !value }

    /**
     * Untuk app dengan pembelian: dialog Premium video ikut menampilkan tombol "Tonton iklan".
     * Host harus mengisi `onRequestAd` di InstrumentTutorialDialog. Default false.
     */
    fun videoAdWithPurchase(value: Boolean) = apply { videoAdWithPurchase = value }

    fun build(): ZaifSDKConfig {
        val config = ZaifSDKConfig(
            appName = appName,
            versionCode = versionCode,
            versionName = versionName,
            applicationId = applicationId,
            developerName = developerName,
            showNote = showNote,
            showChangeColor = showChangeColor,
            backgroundWidgetColor = backgroundWidgetColor,
            showListSong = showListSong,
            showVolume = showVolume,
            showTooltip = showTooltip,
            fcmKey = fcmKey,
            isPromotNot = isPromotNot,
            isPromotNote = isPromotNote,
            isDownload = isDownload,
            isLockRec = isLockRec,
            isLockMusic = isLockMusic,
            isCoin = isCoin,
            isFilterTutorial = isFilterTutorial,
            isVideo = isVideo,
            isNasional = isNasional,
            noPremiumPurchase = noPremiumPurchase,
            videoAdWithPurchase = videoAdWithPurchase
        )
        instance = config // ✅ langsung simpan di memory
        ZaifSDKStorage.save(context, config)
        return config
    }

    companion object {

        @Volatile
        private var instance: ZaifSDKConfig? = null

        fun builder(context: Context) = ZaifSDKBuilder(context.applicationContext)

        fun load(context: Context): ZaifSDKConfig? {
            return instance ?: ZaifSDKStorage.load(context)?.also { instance = it }
        }
    }
}