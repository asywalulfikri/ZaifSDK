package sound.recorder.widget.tutorial

import sound.recorder.widget.ui.makeTouchSafe
import sound.recorder.widget.util.immersive

import sound.recorder.widget.listener.MyAdsListener

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.core.widget.TextViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import sound.recorder.widget.R
import sound.recorder.widget.builder.ZaifSDKBuilder
import sound.recorder.widget.builder.ZaifSDKConfig
import sound.recorder.widget.databinding.DialogTutorialSongListBinding
import sound.recorder.widget.recording.database.RecordedTap
import sound.recorder.widget.recording.database.RecordingEntity
import sound.recorder.widget.recording.export.RecordingExportDialog
import sound.recorder.widget.recording.export.RecordingExporter
import sound.recorder.widget.recording.export.RecordingVideoOption
import com.google.gson.Gson
import androidx.annotation.RequiresApi
import com.google.gson.reflect.TypeToken
import android.util.Log
import sound.recorder.widget.util.CoinManager
import sound.recorder.widget.util.ZaifAnalytics
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale
import com.intuit.sdp.R as SdpR

class InstrumentTutorialDialog(
    private val lifecycleScope: LifecycleCoroutineScope? = null,
    private val onTabSelect: (metadata: String) -> Unit = {},
    private val onTriggerAnim: (padIndex: Int) -> Unit = {},
    private val onHighlight: (padIndex: Int) -> Unit = {},
    private val onUnhighlight: (padIndex: Int) -> Unit = {},
    private val onClearHighlight: () -> Unit = {},
    private val onLearnStepUpdate: (step: Int, total: Int) -> Unit = { _, _ -> },
    private val onLearnVisible: (visible: Boolean) -> Unit = {},
    private val onPlaybackStatusChanged: (isPlaying: Boolean) -> Unit = {},
    private val onToast: (message: String) -> Unit = {},
    private val onRequestAd: (onComplete: () -> Unit) -> Unit = { it() },
    // Host app handles sound playback — padIndex and metadata from the recorded event
    private val onPlayNote: (padIndex: Int, metadata: String) -> Unit = { _, _ -> },
    private val onStopNote: (padIndex: Int, metadata: String) -> Unit = { _, _ -> },
    private val onStopAllNotes: () -> Unit = {},
) {

    private var mContext: Context? = null
    private var instrumentType: String = ""
    private var instrumentPrefix: String = ""
    private var isSustained: Boolean = false

    var zaifSDKConfig: ZaifSDKConfig? = null

    data class NoteItem(
        val docId: String,
        val recordName: String,
        val senderName: String,
        val submittedAt: Long,
        val status: String,
        val jsonNote: String,
        val isFree: Boolean = false,
        val language: List<String> = emptyList(),
        /** Ditandai admin sebagai lagu nasional Indonesia (field Firestore `is_nasional`). */
        val isNasional: Boolean = false
    )

    sealed class SongItem {
        data class Local(val song: InstrumentSong, val bestScore: Int) : SongItem()
        data class Remote(val note: NoteItem) : SongItem()
    }

    companion object {
        /** Rekaman video diteruskan sebentar setelah not terakhir agar dengung bel ikut terekam. */
        private const val VIDEO_TAIL_MS = 1_500L
        /** Jeda antar putaran saat lagu diulang dalam satu video. */
        private const val VIDEO_LOOP_GAP_MS = 1_500L
        private const val MAX_VIDEO_LOOPS = 4
        private const val CACHE_TTL_MS = 24 * 60 * 60 * 1000L // 1 hari
        private const val UNLOCK_TTL_MS = 24 * 60 * 60 * 1000L   // 1 hari
        private const val PREFS_UNLOCKED = "zaif_note_unlocks"
        private const val PREFS_DISK_CACHE = "zaif_tutorial_disk_cache"
        private const val MAX_MEMORY_CACHE = 5

        private data class CachedResult(val notes: List<NoteItem>, val fetchedAt: Long)
        private val cache = object : LinkedHashMap<String, CachedResult>(MAX_MEMORY_CACHE, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedResult>?): Boolean {
                return size > MAX_MEMORY_CACHE
            }
        }

        private const val FIELD_NASIONAL = "is_nasional"
        private const val NATIONAL_CACHE_SUFFIX = "_nasional"
        private const val NATIONAL_LIMIT = 500L

        private fun isAppDebuggable(context: Context?): Boolean {
            return context?.applicationInfo?.let {
                (it.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            } ?: false
        }

        private suspend fun getCache(context: Context?, key: String): CachedResult? = withContext(Dispatchers.IO) {
            // 1. Cek Memory Cache
            cache[key]?.let { return@withContext it }

            // 2. Cek Disk Cache (SharedPreferences)
            if (context == null) return@withContext null
            val json = context.getSharedPreferences(PREFS_DISK_CACHE, Context.MODE_PRIVATE).getString(key, null)
            if (json != null) {
                try {
                    val obj = JSONObject(json)
                    val fetchedAt = obj.getLong("fetchedAt")
                    val arr = obj.getJSONArray("notes")
                    val notes = mutableListOf<NoteItem>()
                    for (i in 0 until arr.length()) {
                        val n = arr.getJSONObject(i)
                        notes.add(NoteItem(
                            docId = n.getString("docId"),
                            recordName = n.getString("recordName"),
                            senderName = n.getString("senderName"),
                            submittedAt = n.getLong("submittedAt"),
                            status = n.getString("status"),
                            jsonNote = n.getString("jsonNote"),
                            isFree = n.optBoolean("isFree", false),
                            language = (0 until n.getJSONArray("language").length()).map { n.getJSONArray("language").getString(it) },
                            isNasional = n.optBoolean("isNasional", false)
                        ))
                    }
                    val result = CachedResult(notes, fetchedAt)
                    cache[key] = result
                    return@withContext result
                } catch (e: Exception) { }
            }
            null
        }

        private suspend fun saveCacheToDisk(context: Context?, key: String, result: CachedResult) = withContext(Dispatchers.IO) {
            if (context == null) return@withContext
            try {
                val obj = JSONObject()
                obj.put("fetchedAt", result.fetchedAt)
                val arr = JSONArray()
                result.notes.forEach { n ->
                    val item = JSONObject()
                    item.put("docId", n.docId)
                    item.put("recordName", n.recordName)
                    item.put("senderName", n.senderName)
                    item.put("submittedAt", n.submittedAt)
                    item.put("status", n.status)
                    item.put("jsonNote", n.jsonNote)
                    item.put("isFree", n.isFree)
                    val langArr = JSONArray()
                    n.language.forEach { langArr.put(it) }
                    item.put("language", langArr)
                    item.put("isNasional", n.isNasional)
                    arr.put(item)
                }
                obj.put("notes", arr)
                context.getSharedPreferences(PREFS_DISK_CACHE, Context.MODE_PRIVATE).edit {
                    putString(key, obj.toString())
                }
            } catch (e: Exception) { }
        }

        private fun isCacheValid(context: Context?, key: String): Boolean {
            // Run in background and block if necessary, but better make it suspend
            // For simplicity in this caller, I'll use a runBlocking or just change callers
            return false // Default to invalid if not suspend-safe
        }

        private fun unlockKey(key: String) = "unlock_$key"

        private fun isUnlockedByKey(context: Context, key: String): Boolean {
            val ts = context.getSharedPreferences(PREFS_UNLOCKED, Context.MODE_PRIVATE)
                .getLong(unlockKey(key), -1L)
            return ts != -1L && System.currentTimeMillis() - ts < UNLOCK_TTL_MS
        }

        private fun markUnlocked(context: Context, key: String) {
            context.getSharedPreferences(PREFS_UNLOCKED, Context.MODE_PRIVATE).edit {
                putLong(unlockKey(key), System.currentTimeMillis())
            }
        }

        private fun keyForLocal(song: InstrumentSong) = "local_${song.name}"
        private fun keyForRemote(note: NoteItem) = "remote_${note.submittedAt}"

        fun clearCache() = cache.clear()
        fun clearCache(context: Context?, instrumentType: String) {
            cache.remove(instrumentType)
            cache.remove(instrumentType + NATIONAL_CACHE_SUFFIX)
            context?.getSharedPreferences(PREFS_DISK_CACHE, Context.MODE_PRIVATE)?.edit {
                remove(instrumentType)
                remove(instrumentType + NATIONAL_CACHE_SUFFIX)
            }
        }
    }

    private var playJob: Job? = null
    private val activeNotes = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val playHandler = Handler(Looper.getMainLooper())

    /** Admin: export video per lagu. Tombol VIDEO hanya tampil di build debug (Android 6+) bila diisi host. */
    var videoExport: TutorialVideoExport? = null
    private val videoHandler = Handler(Looper.getMainLooper())
    private var activeVideoRecorder: TutorialVideoRecorder? = null
    /** View game selama video seluruh layar direkam; banner disembunyikan selama itu. */
    private var fullScreenVideoView: View? = null
    private var activeVideoIndicator: VideoRecordingIndicator? = null
    /** Untuk analytics saat video dibatalkan; application context agar tidak menahan Activity. */
    private var activeVideoContext: Context? = null
    /** Koin yang dibayar untuk video yang sedang disiapkan / direkam; dikembalikan bila batal. */
    private var activeVideoPaidCoins = 0
    private var currentDialog: BottomSheetDialog? = null
    private var currentAdapter: SongListAdapter? = null
    private var mBinding: DialogTutorialSongListBinding? = null
    private val allItems = mutableListOf<SongItem>()
    private var lastDocument: DocumentSnapshot? = null
    private var isLoadingMore = false
    private var isLastPage = false
    private var isFetchingRemote = false
    private var isOfflinePagination = false
    private val PAGE_SIZE = 100L

    private var currentSearchQuery = ""
    private var adminStatusFilter = "ALL" // "ALL", "PUBLISHED", "DRAFT"

    // Tab "Lagu Nasional" (hanya bahasa Indonesia): diambil terpisah supaya lagu di luar halaman pertama ikut muncul.
    private var showNationalOnly = false
    private var languageFilterButton: View? = null
    private val nationalItems = mutableListOf<SongItem.Remote>()
    private var isLoadingNational = false
    private var isNationalLoaded = false

    private fun refreshList() {
        val adapter = currentAdapter ?: return
        val binding = mBinding ?: return
        val q = currentSearchQuery.lowercase().trim()
        val national = showNationalOnly
        val source: List<SongItem> = if (!national) allItems else nationalItems.filter {
            // Filter status admin diterapkan di sini; untuk user biasa semua sudah published.
            when (adminStatusFilter) {
                "PUBLISHED" -> it.note.status == "published"
                "DRAFT" -> it.note.status != "published"
                else -> true
            }
        }
        val filtered = if (q.isEmpty()) {
            source.toList()
        } else {
            source.filter { item ->
                when (item) {
                    is SongItem.Local -> item.song.name.lowercase().contains(q)
                    is SongItem.Remote -> item.note.recordName.lowercase().contains(q) ||
                            item.note.senderName.lowercase().contains(q)
                }
            }
        }
        lifecycleScope?.launch(Dispatchers.Main) {
            adapter.updateItems(filtered, isOfflinePagination && !national)

            val stillLoading = if (national) isLoadingNational else isFetchingRemote
            if (stillLoading && filtered.isEmpty()) {
                binding.progressContainer.visibility = View.VISIBLE
                binding.progressBar.visibility = View.VISIBLE
                binding.tvLoading.visibility = View.VISIBLE
                binding.tvLoading.text = mContext?.getString(R.string.loading)
            } else if (filtered.isEmpty()) {
                binding.progressContainer.visibility = View.VISIBLE
                binding.progressBar.visibility = View.GONE
                val tvLoading = binding.progressContainer.findViewById<TextView>(R.id.tvLoading)
                tvLoading?.visibility = View.VISIBLE
                if (q.isNotEmpty()) {
                    tvLoading?.text = mContext?.getString(R.string.search_not_found, q)
                } else if (national && !isNationalLoaded && !isNetworkAvailable(mContext)) {
                    tvLoading?.text = mContext?.getString(R.string.no_internet_connection)
                } else {
                    tvLoading?.text = mContext?.getString(R.string.data_empty) ?: "Data Kosong"
                }
            } else {
                if (!stillLoading) {
                    binding.progressContainer.visibility = View.GONE
                }
            }
        }
    }

    private var filterAllLanguages = false

    var isLearning = false
        private set
    private var learnEvents = listOf<RecordedTap>()
    private var learnStep = 0
    private var learnTypeKey = ""
    private var dismissShouldStop = true

    // ─── Show LOCAL + FIREBASE notes (merged) ────────────────────

    @SuppressLint("SetTextI18n")
    fun showLocal(
        context: Context,
        instrumentType: String,
        instrumentPrefix: String = "",
        /** true untuk instrumen yang nadanya ditahan (pianika, suling): export memberi OFF sesuai durasi not. */
        isSustained: Boolean = false,
        isPremium: Boolean = false,
        showLearn: Boolean = true,
        showExport: Boolean = true,
        playRemoteAsSong: Boolean = false,
        freeSongKeys: Set<String> = setOf("local_DORAEMON INTRO", "local_HAPPY BIRTHDAY","Gundul Gundul Pacul",""),
        localSongsProvider: (Context) -> List<InstrumentSong>,
        onPlay: (InstrumentSong) -> Unit,
        onLearn: (InstrumentSong) -> Unit = {}
    ) {
        this.mContext = context
        this.instrumentType = instrumentType
        this.instrumentPrefix = if (instrumentPrefix.isNotBlank()) instrumentPrefix else instrumentType.uppercase()
        this.isSustained = isSustained
        val (dialog, binding) = createBottomSheet(context)

        val config = ZaifSDKBuilder.load(context)
        zaifSDKConfig = config

        val appId = config?.applicationId?.takeIf { it.isNotEmpty() } ?: zaifSDKConfig?.applicationId
        if (appId.isNullOrEmpty()) {
            binding.progressContainer.visibility = View.GONE
            // If appId is null, we can still show local songs
        }

        binding.etSearch.visibility = View.VISIBLE
        binding.dividerSearch.visibility = View.VISIBLE
        binding.progressContainer.visibility = View.VISIBLE

        if (zaifSDKConfig?.isCoin == true) {
            binding.tvSubtitle.visibility = View.VISIBLE
            binding.tvSubtitle.text = "${CoinManager.icon} ${CoinManager.getBalance(context)} " + context.getString(R.string.coin)
        } else {
            binding.tvSubtitle.visibility = View.GONE
        }

        // Memutar lagu tanpa cek kunci (dipanggil setelah lolos unlock, atau oleh export video admin).
        fun playItem(item: SongItem) {
            when (item) {
                is SongItem.Local -> onPlay(item.song)
                is SongItem.Remote -> {
                    val note = item.note
                    if (playRemoteAsSong) {
                        val song = remoteNoteToSong(note)
                        if (song != null) {
                            val endMs = song.notes.maxOfOrNull { it.timeMs + it.durationMs } ?: 0L
                            onPlaybackStatusChanged(true)
                            onPlay(song)
                            playHandler.postDelayed({ onPlaybackStatusChanged(false) }, endMs + 300L)
                        }
                    } else {
                        playUserNote(note.jsonNote)
                    }
                }
            }
        }

        val videoConfig = videoExport
        val canExportVideo = videoConfig != null && isAppDebuggable(context) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

        val adapter = SongListAdapter(
            context = context,
            showLearn = showLearn,
            showExport = showExport,
            onVideo = if (canExportVideo) { item ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    startVideoExport(context, item, videoConfig!!, dialog, TutorialVideoStyle(
                        watermark = videoConfig.watermark,
                        // Tombol VIDEO hanya ada di build debug (admin): tanpa watermark.
                        showWatermark = false,
                        showTitle = !videoConfig.screenShowsTitleAndNote,
                        showNote = !videoConfig.screenShowsTitleAndNote
                    ), fullScreen = true, fps = videoConfig.adminFrameRate,
                        loops = videoConfig.loopCount().coerceIn(1, MAX_VIDEO_LOOPS)) { playItem(it) }
                }
            } else null,
            isUnlocked = { item ->
                when (item) {
                    is SongItem.Local -> isPremium || keyForLocal(item.song) in freeSongKeys || isUnlockedByKey(context, keyForLocal(item.song))
                    is SongItem.Remote -> item.note.isFree || isPremium || isUnlockedByKey(context, keyForRemote(item.note))
                }
            },
            onPlay = { item ->
                when (item) {
                    is SongItem.Local -> {
                        val key = keyForLocal(item.song)
                        val doPlay = { dismissShouldStop = false; dialog.dismiss(); playItem(item) }
                        if (isPremium || key in freeSongKeys || isUnlockedByKey(context, key)) doPlay()
                        else showUnlockDialog(context, key, onCoinUnlock = { doPlay() }) { onRequestAd { markUnlocked(context, key); doPlay() } }
                    }
                    is SongItem.Remote -> {
                        val note = item.note
                        val key = keyForRemote(note)
                        val doPlay = {
                            dismissShouldStop = false
                            dialog.dismiss()
                            playItem(item)
                        }
                        if (note.isFree || isPremium || isUnlockedByKey(context, key)) doPlay()
                        else showUnlockDialog(context, key, onCoinUnlock = { doPlay() }) { onRequestAd { markUnlocked(context, key); doPlay() } }
                    }
                }
            },
            onLearn = { item ->
                when (item) {
                    is SongItem.Local -> {
                        val key = keyForLocal(item.song)
                        val doLearn = { dismissShouldStop = false; dialog.dismiss(); onLearn(item.song) }
                        if (isPremium || key in freeSongKeys || isUnlockedByKey(context, key)) doLearn()
                        else showUnlockDialog(context, key, onCoinUnlock = { doLearn() }) { onRequestAd { markUnlocked(context, key); doLearn() } }
                    }
                    is SongItem.Remote -> {
                        val note = item.note
                        val key = keyForRemote(note)
                        val doLearn = { dismissShouldStop = false; dialog.dismiss(); startLearnMode(note.jsonNote) }
                        if (note.isFree || isPremium || isUnlockedByKey(context, key)) doLearn()
                        else showUnlockDialog(context, key, onCoinUnlock = { doLearn() }) { onRequestAd { markUnlocked(context, key); doLearn() } }
                    }
                }
            },
            onExport = { item ->
                // Premium tanpa iklan. Lagu yang baru dibuka (iklan / koin) tidak diminta iklan lagi saat export.
                fun openExport(rec: RecordingEntity?, skipAd: Boolean) {
                    if (rec == null) { onToast(context.getString(R.string.export_failed)); return }
                    val video = RecordingVideoExport.option(context, videoExport, isPremium, rec.name, onRequestReward = { onRewarded -> onRequestAd { onRewarded() } }) { style ->
                        val config = videoExport
                        if (config != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            startVideoExport(context, item, config, dialog, style, fullScreen = config.fullScreen) { playItem(it) }
                        }
                    }
                    RecordingExportDialog.show(
                        context, rec,
                        onRequestReward = if (isPremium || skipAd) null else { onRewarded -> onRequestAd { onRewarded() } },
                        video = video
                    )
                }
                when (item) {
                    is SongItem.Local -> {
                        val key = keyForLocal(item.song)
                        val doExport = { skipAd: Boolean -> openExport(songToRecordingEntity(item.song), skipAd) }
                        if (isPremium || key in freeSongKeys || isUnlockedByKey(context, key)) doExport(false)
                        else showUnlockDialog(context, key, onCoinUnlock = { doExport(true) }) { onRequestAd { markUnlocked(context, key); doExport(true) } }
                    }
                    is SongItem.Remote -> {
                        val note = item.note
                        val key = keyForRemote(note)
                        val doExport = { skipAd: Boolean -> openExport(remoteNoteToRecordingEntity(note), skipAd) }
                        if (note.isFree || isPremium || isUnlockedByKey(context, key)) doExport(false)
                        else showUnlockDialog(context, key, onCoinUnlock = { doExport(true) }) { onRequestAd { markUnlocked(context, key); doExport(true) } }
                    }
                }
            }
        )

        languageFilterButton = null
        // Setup Language Filter UI if enabled
        if (zaifSDKConfig?.isFilterTutorial == true) {
            setupLanguageFilterUI(context, binding, appId, instrumentType, adapter)
        } else if (isAppDebuggable(context)) {
            // Filter UI mati -> tetap sediakan tombol EXPORT di mode debug
            setupDebugExportToolbar(context, binding, appId)
        }
        val layoutManager = LinearLayoutManager(context)
        binding.rvSongs.layoutManager = layoutManager
        binding.rvSongs.adapter = adapter
        this.currentAdapter = adapter

        allItems.clear()
        currentSearchQuery = ""
        showNationalOnly = false
        nationalItems.clear()
        isLoadingNational = false
        isNationalLoaded = false
        if (config?.isNasional == true && !appId.isNullOrEmpty() && isIndonesian()) setupNationalTabs(context, binding, appId)
        lifecycleScope?.launch {
            val localSongs = withContext(Dispatchers.IO) { localSongsProvider(context) }
            val processedLocal = withContext(Dispatchers.IO) {
                localSongs.map { song ->
                    SongItem.Local(song, HighScoreManager.getHighScore(context, song.name))
                }
            }

            withContext(Dispatchers.Main) {
                allItems.addAll(processedLocal)
                refreshList()
            }

            binding.rvSongs.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0 || showNationalOnly || isLoadingMore || isLastPage || currentSearchQuery.isNotEmpty()) return
                    val visibleItemCount = layoutManager.childCount
                    val totalItemCount = layoutManager.itemCount
                    val firstVisibleItemPosition = layoutManager.findFirstVisibleItemPosition()
                    if (visibleItemCount + firstVisibleItemPosition >= totalItemCount && firstVisibleItemPosition >= 0) {
                        appId?.let { loadMoreRemote(it, instrumentType, binding, allItems) }
                    }
                }
            })

            var searchJob: Job? = null
            binding.etSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    currentSearchQuery = s?.toString() ?: ""
                    searchJob?.cancel()
                    searchJob = lifecycleScope?.launch {
                        delay(300)
                        refreshList()
                    }
                }
            })

            if (!isAppDebuggable(context)) {
                lifecycleScope?.launch {
                    val cachedResult = getCache(context, instrumentType)
                    if (cachedResult != null && (System.currentTimeMillis() - cachedResult.fetchedAt < CACHE_TTL_MS)) {
                        binding.progressContainer.visibility = View.GONE
                        val cachedNotes = cachedResult.notes
                        allItems.addAll(cachedNotes.map { SongItem.Remote(it) })
                        refreshList()
                        isLastPage = cachedNotes.size < PAGE_SIZE
                    } else if (!appId.isNullOrEmpty()) {
                        lastDocument = null
                        isLoadingMore = false
                        isLastPage = false
                        fetchFirstPageRemote(appId, instrumentType, binding, allItems)
                    } else {
                        binding.progressContainer.visibility = View.GONE
                    }
                }
            } else if (!appId.isNullOrEmpty()) {
                lastDocument = null
                isLoadingMore = false
                isLastPage = false
                fetchFirstPageRemote(appId, instrumentType, binding, allItems)
            } else {
                binding.progressContainer.visibility = View.GONE
            }
        }
    }

    private fun isNetworkAvailable(context: Context?): Boolean {
        if (context == null) return false
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            return connectivityManager.activeNetworkInfo?.isConnected ?: false
        }
    }

    private fun setupLanguageFilterUI(
        context: Context,
        binding: DialogTutorialSongListBinding,
        appId: String?,
        instrumentType: String,
        adapter: SongListAdapter
    ) {
        val root = binding.root
        val etSearch = binding.etSearch

        // Cari posisi etSearch di layout
        val index = root.indexOfChild(etSearch)
        if (index == -1) return

        // Hapus etSearch sementara untuk dibungkus
        root.removeView(etSearch)

        // Baris horizontal baru untuk Search + Filter
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            setPadding(context.sdp(SdpR.dimen._12sdp), 0, context.sdp(SdpR.dimen._12sdp), 0)
        }

        // Sesuaikan etSearch agar lebih menarik (Pill style background)
        etSearch.apply {
            layoutParams = LinearLayout.LayoutParams(0, context.sdp(SdpR.dimen._32sdp), 1f).apply {
                marginEnd = context.sdp(SdpR.dimen._8sdp)
            }

            // Tambahkan frame/background modern
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1F3A")) // Latar belakang gelap
                cornerRadius = context.sdpF(SdpR.dimen._20sdp) // Rounded penuh (Pill)
                setStroke(context.sdp(SdpR.dimen._1sdp), Color.parseColor("#252B47")) // Garis tepi halus
            }

            // Tambahkan icon search di dalam
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            compoundDrawablePadding = context.sdp(SdpR.dimen._8sdp)

            // Beri warna pada icon search
            TextViewCompat.setCompoundDrawableTintList(
                this,
                ColorStateList.valueOf(Color.parseColor("#8B93B8"))
            )

            // Logic Clear Icon: Muncul saat ada teks, hilang saat kosong
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    val clearIcon = if (s.isNullOrEmpty()) 0 else R.drawable.ic_close
                    setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, clearIcon, 0)
                }
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            })

            // Click listener untuk icon clear (kanan)
            @SuppressLint("ClickableViewAccessibility")
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    val drawableRight = compoundDrawables[2]
                    if (drawableRight != null) {
                        // Beri area klik yang sedikit lebih luas agar mudah ditekan
                        val extraArea = context.sdp(SdpR.dimen._8sdp)
                        if (event.x >= (width - paddingRight - drawableRight.bounds.width() - extraArea)) {
                            setText("")
                            return@setOnTouchListener true
                        }
                    }
                }
                false
            }

            // Sesuaikan padding agar tidak terlalu mepet ke kiri/kanan
            setPadding(
                context.sdp(SdpR.dimen._12sdp),
                0,
                context.sdp(SdpR.dimen._12sdp),
                0
            )

            textSize = 12f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#5C637F"))
        }

        // Tombol Filter (Button style)
        val filterBtn = TextView(context).apply {
            textSize = 9f
            setPadding(context.sdp(SdpR.dimen._10sdp), 0, context.sdp(SdpR.dimen._10sdp), 0)
            height = context.sdp(SdpR.dimen._32sdp) // Samakan tinggi dengan search bar
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER

            layoutParams = LinearLayout.LayoutParams(-2, context.sdp(SdpR.dimen._32sdp))
        }

        // Semua alat admin dalam satu menu supaya baris pencarian tidak penuh (hanya build debug).
        val adminBtn = if (isAppDebuggable(context)) {
            TextView(context).apply {
                textSize = 9f
                setPadding(context.sdp(SdpR.dimen._10sdp), 0, context.sdp(SdpR.dimen._10sdp), 0)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(-2, context.sdp(SdpR.dimen._32sdp)).apply {
                    marginStart = context.sdp(SdpR.dimen._6sdp)
                }
            }
        } else null

        fun updateAdminUI() {
            adminBtn?.let { btn ->
                btn.text = if (adminStatusFilter == "ALL") "ADMIN ▾" else "$adminStatusFilter ▾"
                btn.background = GradientDrawable().apply {
                    val color = when (adminStatusFilter) {
                        "PUBLISHED" -> "#2E7D32"
                        "DRAFT" -> "#C62828"
                        else -> "#455A64"
                    }
                    setColor(Color.parseColor(color))
                    cornerRadius = context.sdpF(SdpR.dimen._20sdp)
                }
            }
        }

        adminBtn?.setOnClickListener { view ->
            val popup = PopupMenu(context, view)
            listOf("ALL", "PUBLISHED", "DRAFT").forEach { status ->
                popup.menu.add(if (status == adminStatusFilter) "✓ Status: $status" else "Status: $status")
            }
            popup.menu.add("Export data")
            popup.menu.add("Import data")
            popup.menu.add("Cek judul identik")
            popup.setOnMenuItemClickListener { item ->
                val title = item.title.toString()
                when {
                    title == "Export data" -> exportAllData(context, appId)
                    title == "Import data" -> pickImportFile(context, appId)
                    title == "Cek judul identik" -> checkIdenticalTitles(context)
                    else -> {
                        val newStatus = title.substringAfter("Status: ")
                        if (adminStatusFilter != newStatus) {
                            adminStatusFilter = newStatus
                            updateAdminUI()

                            // Reload data
                            if (!appId.isNullOrEmpty()) {
                                lastDocument = null
                                isLastPage = false
                                allItems.removeAll { it is SongItem.Remote }
                                refreshList()
                                fetchFirstPageRemote(appId, instrumentType, binding, allItems)
                            }
                        }
                    }
                }
                true
            }
            popup.show()
        }

        fun updateFilterUI() {
            val colorAccent = Color.parseColor("#6C63FF")
            val colorBg = Color.parseColor("#1A1F3A")

            if (filterAllLanguages) {
                filterBtn.text = context.getString(R.string.filter_all_languages_label)
                filterBtn.setTextColor(Color.WHITE)
                filterBtn.background = RippleDrawable(
                    ColorStateList.valueOf(Color.parseColor("#40FFFFFF")),
                    GradientDrawable().apply {
                        setColor(colorAccent)
                        cornerRadius = context.sdpF(SdpR.dimen._6sdp)
                    }, null
                )
            } else {
                val langCode = Locale.getDefault().language.uppercase()
                filterBtn.text = context.getString(R.string.filter_recommended_label, langCode)
                filterBtn.setTextColor(Color.parseColor("#8B93B8"))
                filterBtn.background = RippleDrawable(
                    ColorStateList.valueOf(Color.parseColor("#40FFFFFF")),
                    GradientDrawable().apply {
                        setColor(colorBg)
                        cornerRadius = context.sdpF(SdpR.dimen._6sdp)
                        setStroke(context.sdp(SdpR.dimen._1sdp), Color.parseColor("#336C63FF")) // Ungu tipis
                    }, null
                )
            }
        }

        filterBtn.setOnClickListener {
            if (isLoadingMore) return@setOnClickListener // Cegah klik saat sedang loading

            filterAllLanguages = !filterAllLanguages
            updateFilterUI()

            val msg = if (filterAllLanguages) context.getString(R.string.showing_all_tutorials)
            else context.getString(R.string.showing_recommended_tutorials)
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

            // Reload data
            if (!appId.isNullOrEmpty()) {
                lastDocument = null
                isLastPage = false
                // Langsung beritahu adapter agar tidak crash saat list berkurang ukurannya
                allItems.removeAll { it is SongItem.Remote }
                refreshList()

                fetchFirstPageRemote(appId, instrumentType, binding, allItems)
            }
        }

        updateFilterUI()
        updateAdminUI()
        languageFilterButton = filterBtn

        if (context.resources.configuration.screenWidthDp < 600) {
            // Layar sempit (portrait HP): search selebar penuh di atas, tombol filter/admin di bawahnya
            // dan bisa digeser, supaya kolom search tidak terjepit sampai hilang.
            searchRow.orientation = LinearLayout.VERTICAL
            searchRow.gravity = Gravity.START
            etSearch.layoutParams = LinearLayout.LayoutParams(-1, context.sdp(SdpR.dimen._32sdp)).apply {
                bottomMargin = context.sdp(SdpR.dimen._6sdp)
            }
            val buttons = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            buttons.addView(filterBtn)
            adminBtn?.let { buttons.addView(it) }
            val scroller = android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                addView(buttons)
            }
            searchRow.addView(etSearch)
            searchRow.addView(scroller)
        } else {
            searchRow.addView(etSearch)
            searchRow.addView(filterBtn)
            adminBtn?.let { searchRow.addView(it) }
        }

        // Masukkan kembali ke root layout
        root.addView(searchRow, index)
    }

    private fun checkIdenticalTitles(context: Context) {
        val duplicates = allItems.groupBy { item ->
            when (item) {
                is SongItem.Local -> item.song.name.trim().lowercase()
                is SongItem.Remote -> item.note.recordName.trim().lowercase()
            }
        }.filter { it.value.size > 1 }

        val msg = if (duplicates.isEmpty()) {
            "Tidak ada judul identik ditemukan."
        } else {
            val sb = StringBuilder("Daftar Judul Identik:\n\n")
            duplicates.forEach { (title, list) ->
                sb.append("• ${title.uppercase()} (${list.size}x)\n")
            }
            sb.toString()
        }

        AlertDialog.Builder(context)
            .setTitle("Identical Titles Report")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    // Tombol EXPORT dipakai di 2 tempat: baris filter (setupLanguageFilterUI) & toolbar debug ringkas.
    private fun buildExportButton(context: Context, appId: String?): TextView = TextView(context).apply {
        text = "EXPORT"
        textSize = 9f
        setPadding(context.sdp(SdpR.dimen._8sdp), 0, context.sdp(SdpR.dimen._8sdp), 0)
        height = context.sdp(SdpR.dimen._32sdp)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#00695C")) // Teal Tua
            cornerRadius = context.sdpF(SdpR.dimen._6sdp)
        }
        layoutParams = LinearLayout.LayoutParams(-2, context.sdp(SdpR.dimen._32sdp)).apply {
            marginEnd = context.sdp(SdpR.dimen._6sdp)
        }
        setOnClickListener { exportAllData(context, appId) }
    }

    // Tombol IMPORT: pilih file JSON hasil export -> tulis balik ke Firestore.
    private fun buildImportButton(context: Context, appId: String?): TextView = TextView(context).apply {
        text = "IMPORT"
        textSize = 9f
        setPadding(context.sdp(SdpR.dimen._8sdp), 0, context.sdp(SdpR.dimen._8sdp), 0)
        height = context.sdp(SdpR.dimen._32sdp)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#4527A0")) // Ungu Tua
            cornerRadius = context.sdpF(SdpR.dimen._6sdp)
        }
        layoutParams = LinearLayout.LayoutParams(-2, context.sdp(SdpR.dimen._32sdp)).apply {
            marginEnd = context.sdp(SdpR.dimen._6sdp)
        }
        setOnClickListener { pickImportFile(context, appId) }
    }

    // Filter UI mati tapi app debuggable -> sisipkan baris kecil berisi tombol EXPORT di atas kolom search.
    private fun setupDebugExportToolbar(
        context: Context,
        binding: DialogTutorialSongListBinding,
        appId: String?
    ) {
        val root = binding.root
        val index = root.indexOfChild(binding.etSearch)
        if (index == -1) return

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            setPadding(context.sdp(SdpR.dimen._12sdp), context.sdp(SdpR.dimen._6sdp), context.sdp(SdpR.dimen._12sdp), 0)
        }
        row.addView(buildExportButton(context, appId))
        row.addView(buildImportButton(context, appId))
        root.addView(row, index)
    }

    // ─── Export SEMUA dokumen collection ke satu file JSON ────────────────────
    // Format: { collection, exportedAt, count, docs:[ { id, data:{...raw firestore fields...} } ] }
    // File bisa diimport di app lain -> loop docs -> collection(appId).document(id).set(data)
    private fun exportAllData(ctx: Context, appId: String?) {
        if (appId.isNullOrEmpty()) {
            Toast.makeText(ctx, "applicationId kosong, tidak bisa export", Toast.LENGTH_SHORT).show()
            return
        }
        val scope = lifecycleScope
        if (scope == null) {
            Toast.makeText(ctx, "Scope tidak tersedia", Toast.LENGTH_SHORT).show()
            return
        }

        // Safety check for Firebase initialization
        if (FirebaseApp.getApps(ctx).isEmpty()) {
            try { FirebaseApp.initializeApp(ctx) } catch (e: Exception) {}
            if (FirebaseApp.getApps(ctx).isEmpty()) {
                Toast.makeText(ctx, "Firebase belum siap", Toast.LENGTH_SHORT).show()
                return
            }
        }

        val binding = mBinding
        val tvLoading = binding?.progressContainer?.findViewById<TextView>(R.id.tvLoading)
        binding?.progressContainer?.visibility = View.VISIBLE
        binding?.progressBar?.visibility = View.VISIBLE
        tvLoading?.visibility = View.VISIBLE
        tvLoading?.text = "Exporting… 0"

        scope.launch {
            try {
                val db = FirebaseFirestore.getInstance()
                val pageSize = 500L
                val docsArr = JSONArray()
                var count = 0
                var lastId: String? = null

                while (true) {
                    var q: Query = db.collection(appId)
                        .orderBy(FieldPath.documentId())
                        .limit(pageSize)
                    if (lastId != null) q = q.startAfter(lastId)

                    val snap = withContext(Dispatchers.IO) { q.get().await() }
                    if (snap.isEmpty) break

                    for (doc in snap.documents) {
                        val entry = JSONObject()
                        entry.put("id", doc.id)
                        entry.put("data", mapToJson(doc.data ?: emptyMap()))
                        docsArr.put(entry)
                        count++
                    }
                    lastId = snap.documents.lastOrNull()?.id

                    val progress = count
                    withContext(Dispatchers.Main) { tvLoading?.text = "Exporting… $progress" }

                    if (snap.size() < pageSize || lastId == null) break
                }

                val root = JSONObject().apply {
                    put("collection", appId)
                    put("exportedAt", System.currentTimeMillis())
                    put("count", count)
                    put("docs", docsArr)
                }

                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "tutorial_export_${appId}_${count}_$stamp.json"
                val file = withContext(Dispatchers.IO) {
                    File(ctx.cacheDir, fileName).apply { writeText(root.toString()) }
                }

                withContext(Dispatchers.Main) {
                    binding?.progressContainer?.visibility = View.GONE
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.provider", file)
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(shareIntent, "Export $count data via…")
                    val activity = getActivity(ctx)
                    if (activity != null) {
                        activity.startActivity(chooser)
                    } else {
                        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ctx.startActivity(chooser)
                    }
                    Toast.makeText(ctx, "Berhasil export $count data", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding?.progressContainer?.visibility = View.GONE
                    Toast.makeText(ctx, "Gagal export: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun mapToJson(map: Map<String, Any?>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, anyToJson(v))
        return obj
    }

    private fun anyToJson(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().apply {
            for ((k, vv) in v) put(k.toString(), anyToJson(vv))
        }
        is List<*> -> JSONArray().apply { v.forEach { put(anyToJson(it)) } }
        is com.google.firebase.Timestamp -> JSONObject().apply {
            put("__type__", "timestamp")
            put("seconds", v.seconds)
            put("nanoseconds", v.nanoseconds)
        }
        is Double -> if (v.isFinite()) v else JSONObject.NULL
        is Float -> if (v.isFinite()) v.toDouble() else JSONObject.NULL
        else -> v // String, Long, Int, Boolean, dll
    }

    // ─── IMPORT: baca file JSON hasil export -> tulis balik ke Firestore ─────────
    // document(id).set(data) -> IDEMPOTENT (dokumen id sama akan ditimpa, tidak menggandakan).
    private fun pickImportFile(ctx: Context, appId: String?) {
        if (appId.isNullOrEmpty()) {
            Toast.makeText(ctx, "applicationId kosong, tidak bisa import", Toast.LENGTH_SHORT).show()
            return
        }
        val activity = getActivity(ctx) as? ComponentActivity
        if (activity == null) {
            Toast.makeText(ctx, "Import butuh Activity berbasis androidx (AppCompat)", Toast.LENGTH_LONG).show()
            return
        }
        val key = "zaif_tutorial_import_" + System.currentTimeMillis()
        var launcher: ActivityResultLauncher<Array<String>>? = null
        launcher = activity.activityResultRegistry.register(
            key,
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            launcher?.unregister()
            if (uri != null) confirmAndImport(ctx, appId, uri)
        }
        try {
            launcher.launch(arrayOf("application/json", "text/json", "text/plain", "*/*"))
        } catch (e: Exception) {
            launcher.unregister()
            Toast.makeText(ctx, "Tidak bisa membuka file picker: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmAndImport(ctx: Context, appId: String, uri: Uri) {
        val scope = lifecycleScope ?: return

        if (FirebaseApp.getApps(ctx).isEmpty()) {
            try { FirebaseApp.initializeApp(ctx) } catch (e: Exception) {}
            if (FirebaseApp.getApps(ctx).isEmpty()) {
                Toast.makeText(ctx, "Firebase belum siap", Toast.LENGTH_SHORT).show()
                return
            }
        }

        val binding = mBinding
        val tvLoading = binding?.progressContainer?.findViewById<TextView>(R.id.tvLoading)
        binding?.progressContainer?.visibility = View.VISIBLE
        binding?.progressBar?.visibility = View.VISIBLE
        tvLoading?.visibility = View.VISIBLE
        tvLoading?.text = "Membaca file…"

        scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                } ?: throw IllegalStateException("File tidak terbaca")

                val root = JSONObject(raw)
                val docs = root.optJSONArray("docs") ?: throw IllegalStateException("Field \"docs\" tidak ditemukan")
                val fileCollection = root.optString("collection").takeIf { it.isNotBlank() }
                val total = docs.length()

                withContext(Dispatchers.Main) {
                    binding?.progressContainer?.visibility = View.GONE
                    if (total == 0) {
                        Toast.makeText(ctx, "File tidak berisi dokumen", Toast.LENGTH_LONG).show()
                        return@withContext
                    }
                    val srcInfo = if (fileCollection != null && fileCollection != appId)
                        "\n\nSumber file: $fileCollection\nDitulis ke: $appId"
                    else "\n\nCollection: $appId"
                    AlertDialog.Builder(ctx)
                        .setTitle("Import $total dokumen?")
                        .setMessage("Dokumen dengan ID yang sama akan DITIMPA di Firestore.$srcInfo")
                        .setPositiveButton("Import") { _, _ -> runImport(ctx, appId, docs) }
                        .setNegativeButton("Batal", null)
                        .show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding?.progressContainer?.visibility = View.GONE
                    Toast.makeText(ctx, "Gagal baca file: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun runImport(ctx: Context, targetCollection: String, docs: JSONArray) {
        val scope = lifecycleScope ?: return
        val binding = mBinding
        val tvLoading = binding?.progressContainer?.findViewById<TextView>(R.id.tvLoading)
        val total = docs.length()

        binding?.progressContainer?.visibility = View.VISIBLE
        binding?.progressBar?.visibility = View.VISIBLE
        tvLoading?.visibility = View.VISIBLE
        tvLoading?.text = "Importing… 0 / $total"

        scope.launch {
            var written = 0
            var failed = 0
            try {
                val db = FirebaseFirestore.getInstance()
                val batchSize = 500
                var i = 0
                while (i < total) {
                    val end = minOf(i + batchSize, total)
                    val batch = db.batch()
                    var inBatch = 0
                    for (j in i until end) {
                        val entry = docs.optJSONObject(j) ?: continue
                        val id = entry.optString("id").takeIf { it.isNotBlank() } ?: continue
                        val dataObj = entry.optJSONObject("data") ?: continue
                        batch.set(db.collection(targetCollection).document(id), jsonToMap(dataObj))
                        inBatch++
                    }
                    if (inBatch > 0) {
                        try {
                            withContext(Dispatchers.IO) { batch.commit().await() }
                            written += inBatch
                        } catch (e: Exception) {
                            failed += inBatch
                        }
                    }
                    val done = end
                    withContext(Dispatchers.Main) { tvLoading?.text = "Importing… $done / $total" }
                    i = end
                }

                withContext(Dispatchers.Main) {
                    binding?.progressContainer?.visibility = View.GONE
                    clearCache()
                    clearCache(ctx, instrumentType)
                    Toast.makeText(ctx, "Import selesai: $written berhasil, $failed gagal", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    binding?.progressContainer?.visibility = View.GONE
                    Toast.makeText(ctx, "Import error: ${e.message} (tertulis $written)", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun jsonToMap(obj: JSONObject): Map<String, Any?> {
        val map = HashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = jsonToFirestore(obj.get(k))
        }
        return map
    }

    private fun jsonToFirestore(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> {
            if (v.optString("__type__") == "timestamp" && v.has("seconds")) {
                com.google.firebase.Timestamp(v.getLong("seconds"), v.optInt("nanoseconds", 0))
            } else {
                jsonToMap(v)
            }
        }
        is JSONArray -> (0 until v.length()).map { jsonToFirestore(v.get(it)) }
        is Int -> v.toLong()          // samakan dengan Firestore (integer = Long)
        is Long, is Double, is Boolean, is String -> v
        else -> v.toString()
    }

    private fun fetchFirstPageRemote(appId: String, instrumentType: String, binding: DialogTutorialSongListBinding, allItems: MutableList<SongItem>) {
        isOfflinePagination = false
        if (!isNetworkAvailable(mContext)) {
            lifecycleScope?.launch {
                val cachedResult = getCache(mContext, instrumentType)
                if (cachedResult != null && cachedResult.notes.isNotEmpty()) {
                    // Offline fallback: use cache even if expired
                    binding.progressContainer.visibility = View.GONE
                    val cachedNotes = cachedResult.notes
                    allItems.addAll(cachedNotes.map { SongItem.Remote(it) })
                    refreshList()
                    isLastPage = cachedNotes.size < PAGE_SIZE
                    return@launch
                }

                binding.progressContainer.visibility = View.VISIBLE
                binding.progressBar.visibility = View.GONE
                val tvLoading = binding.progressContainer.findViewById<TextView>(R.id.tvLoading)
                tvLoading?.visibility = View.VISIBLE
                tvLoading?.text = (mContext?.getString(R.string.no_internet_connection) ?: "") + "\n" + (mContext?.getString(R.string.turn_on_internet_for_more_tutorial) ?: "Turn on the internet to view more tutorials!")
            }
            return
        }

        isFetchingRemote = true
        val languageCode = Locale.getDefault().language
        binding.progressContainer.visibility = View.VISIBLE
        binding.progressBar.visibility = View.VISIBLE
        val tvLoading = binding.progressContainer.findViewById<TextView>(R.id.tvLoading)
        tvLoading?.visibility = View.VISIBLE
        tvLoading?.text = mContext?.getString(R.string.loading) ?: "Loading..."

        // Safety check for Firebase initialization
        if (mContext != null && FirebaseApp.getApps(mContext!!).isEmpty()) {
            try {
                FirebaseApp.initializeApp(mContext!!)
            } catch (e: Exception) {
                binding.progressContainer.visibility = View.GONE
                return
            }
            if (FirebaseApp.getApps(mContext!!).isEmpty()) {
                binding.progressContainer.visibility = View.GONE
                return
            }
        }

        var query = FirebaseFirestore.getInstance()
            .collection(appId)
            .whereEqualTo("category", instrumentType)

        if (!isAppDebuggable(mContext)) {
            query = query.whereEqualTo("status", "published")
            if (!filterAllLanguages) {
                query = query.whereArrayContainsAny("language", listOf("en", languageCode))
            }
        } else {
            // Admin Filter logic in Debug Mode
            if (adminStatusFilter == "PUBLISHED") {
                query = query.whereEqualTo("status", "published")
            } else if (adminStatusFilter == "DRAFT") {
                // Use whereIn to avoid the requirement of having status as the first orderBy
                // and to include various possible draft/pending values.
                query = query.whereIn("status", listOf("DRAFT", "draft", "-", "pending"))
            }
        }

        query
            .orderBy("submitted_at", Query.Direction.DESCENDING)
            .limit(PAGE_SIZE)
            .get()
            .addOnSuccessListener { snapshot ->
                isFetchingRemote = false
                binding.progressContainer.visibility = View.GONE
                if (snapshot.isEmpty) {
                    isLastPage = true
                    val remoteOnly = allItems.count { it is SongItem.Remote } == 0
                    if (remoteOnly && allItems.size > 0 && allItems.all { it is SongItem.Local }) {
                        // We have local songs, so don't show full empty state, but maybe just log
                    } else if (allItems.isEmpty()) {
                        binding.progressContainer.visibility = View.VISIBLE
                        binding.progressBar.visibility = View.GONE
                        val tvLoading = binding.progressContainer.findViewById<TextView>(R.id.tvLoading)
                        tvLoading?.visibility = View.VISIBLE
                        tvLoading?.text = mContext?.getString(R.string.data_empty)
                    }
                    currentAdapter?.updateItems(emptyList<SongItem>()) // Ensure UI updates even if empty
                    refreshList()
                    return@addOnSuccessListener
                }
                lastDocument = snapshot.documents.lastOrNull()
                isLastPage = snapshot.size() < PAGE_SIZE
                val notes = snapshot.documents.mapNotNull { toNoteItem(it) }

                // Only cache if we're in default "My Language" mode and NOT in debug mode
                if (!filterAllLanguages && !isAppDebuggable(mContext)) {
                    val result = CachedResult(notes, System.currentTimeMillis())
                    cache[instrumentType] = result
                    lifecycleScope?.launch {
                        saveCacheToDisk(mContext, instrumentType, result)
                    }
                }

                allItems.addAll(notes.map { SongItem.Remote(it) })
                refreshList()
            }
            .addOnFailureListener {
                isFetchingRemote = false
                binding.progressContainer.visibility = View.GONE
                reportQueryFailure(it)
            }
    }

    private fun toNoteItem(doc: DocumentSnapshot): NoteItem? {
        val d = doc.data ?: return null
        val jsonNote = d["json_note"] as? String ?: ""
        if (jsonNote.isBlank()) return null
        return NoteItem(
            docId = doc.id,
            recordName = d["record_name"] as? String ?: "-",
            senderName = d["sender_name"] as? String ?: "-",
            submittedAt = d["submitted_at"] as? Long ?: 0L,
            status = d["status"] as? String ?: "-",
            jsonNote = jsonNote,
            isFree = d["is_free"] as? Boolean ?: false,
            language = (d["language"] as? List<*>)?.filterIsInstance<String>() ?: emptyList(),
            isNasional = d[FIELD_NASIONAL] as? Boolean ?: false
        )
    }

    // ─── Tab Lagu Nasional ───────────────────────────────────────

    /** "in" adalah kode lama bahasa Indonesia yang masih dikembalikan sebagian versi Android. */
    private fun isIndonesian() = Locale.getDefault().language.let { it == "id" || it == "in" }

    private fun setupNationalTabs(context: Context, binding: DialogTutorialSongListBinding, appId: String) {
        val pill = context.sdpF(SdpR.dimen._20sdp)
        val inset = context.sdp(SdpR.dimen._2sdp)
        val switch = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(inset, inset, inset, inset)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A1F3A"))
                cornerRadius = pill
                setStroke(context.sdp(SdpR.dimen._1sdp), Color.parseColor("#252B47"))
            }
        }
        val labels = listOf(
            context.getString(R.string.tab_all_songs),
            "🇮🇩 " + context.getString(R.string.tab_national_songs)
        )
        val tabs = labels.map { label ->
            TextView(context).apply {
                text = label
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(context.sdp(SdpR.dimen._12sdp), 0, context.sdp(SdpR.dimen._12sdp), 0)
                switch.addView(this, LinearLayout.LayoutParams(-2, -1))
            }
        }

        fun updateTabs() {
            tabs.forEachIndexed { index, tab ->
                val selected = (index == 1) == showNationalOnly
                tab.setTextColor(if (selected) Color.WHITE else Color.parseColor("#8B93B8"))
                tab.background = GradientDrawable().apply {
                    setColor(if (selected) Color.parseColor("#6C63FF") else Color.TRANSPARENT)
                    cornerRadius = pill
                }
            }
            // Filter bahasa tidak berlaku untuk daftar nasional.
            languageFilterButton?.visibility = if (showNationalOnly) View.GONE else View.VISIBLE
        }

        tabs.forEachIndexed { index, tab ->
            tab.setOnClickListener {
                val national = index == 1
                if (national == showNationalOnly) return@setOnClickListener
                showNationalOnly = national
                updateTabs()
                binding.progressContainer.visibility = View.GONE
                binding.rvSongs.scrollToPosition(0)
                if (national && !isNationalLoaded && !isLoadingNational) fetchNationalSongs(appId)
                else refreshList()
            }
        }
        updateTabs()

        val height = context.sdp(SdpR.dimen._32sdp)
        val gap = context.sdp(SdpR.dimen._8sdp)
        val searchRow = binding.etSearch.parent as? LinearLayout
        if (searchRow != null && searchRow !== binding.root) {
            // Layar sempit: baris tombol di bawah kolom cari (di dalam HorizontalScrollView).
            val buttons = (searchRow.getChildAt(1) as? android.widget.HorizontalScrollView)?.getChildAt(0) as? LinearLayout
            (buttons ?: searchRow).addView(switch, 0, LinearLayout.LayoutParams(-2, height).apply { marginEnd = gap })
        } else {
            // Tanpa baris filter: saklar berdiri sendiri di tengah, di atas daftar.
            binding.root.addView(switch, binding.root.indexOfChild(binding.progressContainer),
                LinearLayout.LayoutParams(-2, height).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = context.sdp(SdpR.dimen._6sdp)
                })
        }
    }

    /**
     * Semua lagu bertanda nasional untuk instrumen ini. Hanya filter sama-dengan tanpa orderBy, jadi tidak perlu
     * composite index baru; urutan diatur di device. Filter bahasa tidak dipakai (tab ini khusus bahasa Indonesia).
     */
    private fun fetchNationalSongs(appId: String) {
        val context = mContext ?: return
        val type = instrumentType
        val dialog = currentDialog
        val cacheKey = type + NATIONAL_CACHE_SUFFIX
        val isDebug = isAppDebuggable(context)
        isLoadingNational = true
        refreshList()

        fun finish(notes: List<NoteItem>?) {
            if (dialog !== currentDialog) return // Dialog sudah ditutup / dibuka ulang.
            isLoadingNational = false
            if (notes != null) {
                isNationalLoaded = true
                nationalItems.clear()
                nationalItems.addAll(notes.sortedByDescending { it.submittedAt }.map { SongItem.Remote(it) })
            }
            refreshList()
        }

        lifecycleScope?.launch(Dispatchers.Main) {
            val online = isNetworkAvailable(context)
            val cached = getCache(context, cacheKey)
            val fresh = cached != null && System.currentTimeMillis() - cached.fetchedAt < CACHE_TTL_MS
            if (!online || (!isDebug && fresh)) {
                // Offline tanpa cache: tidak ditandai "sudah dimuat" supaya dicoba lagi saat tab dibuka ulang.
                finish(cached?.notes)
                return@launch
            }
            try {
                if (FirebaseApp.getApps(context).isEmpty()) FirebaseApp.initializeApp(context)
                var query = FirebaseFirestore.getInstance()
                    .collection(appId)
                    .whereEqualTo("category", type)
                    .whereEqualTo(FIELD_NASIONAL, true)
                if (!isDebug) query = query.whereEqualTo("status", "published")
                query.limit(NATIONAL_LIMIT)
                    .get()
                    .addOnSuccessListener { snapshot ->
                        val notes = snapshot.documents.mapNotNull { toNoteItem(it) }
                        if (!isDebug) {
                            val result = CachedResult(notes, System.currentTimeMillis())
                            cache[cacheKey] = result
                            lifecycleScope?.launch { saveCacheToDisk(context, cacheKey, result) }
                        }
                        finish(notes)
                    }
                    .addOnFailureListener {
                        reportQueryFailure(it)
                        finish(cached?.notes)
                    }
            } catch (e: Exception) {
                Log.e("TutorialList", "National songs query failed", e)
                finish(cached?.notes)
            }
        }
    }

    /** Terapkan perubahan admin ke daftar utama dan daftar nasional. [transform] mengembalikan null = hapus. */
    private fun updateRemoteNote(docId: String, transform: (NoteItem) -> NoteItem?) {
        val index = allItems.indexOfFirst { it is SongItem.Remote && it.note.docId == docId }
        val current = (allItems.getOrNull(index) as? SongItem.Remote)?.note
            ?: nationalItems.firstOrNull { it.note.docId == docId }?.note
            ?: return
        val updated = transform(current)
        if (index != -1) {
            if (updated == null) allItems.removeAt(index) else allItems[index] = SongItem.Remote(updated)
        }
        val nationalIndex = nationalItems.indexOfFirst { it.note.docId == docId }
        if (updated == null || !updated.isNasional) {
            if (nationalIndex != -1) nationalItems.removeAt(nationalIndex)
        } else if (nationalIndex != -1) {
            nationalItems[nationalIndex] = SongItem.Remote(updated)
        } else if (isNationalLoaded) {
            nationalItems.add(SongItem.Remote(updated))
            nationalItems.sortByDescending { it.note.submittedAt }
        }
        refreshList()
    }

    private fun loadMoreRemote(
        appId: String,
        instrumentType: String,
        binding: DialogTutorialSongListBinding,
        allItems: MutableList<SongItem>
    ) {
        if (isLoadingMore || isLastPage) return

        if (!isNetworkAvailable(mContext)) {
            isOfflinePagination = true
            refreshList()
            return
        }
        isOfflinePagination = false

        // Safety check for Firebase initialization
        if (mContext != null && FirebaseApp.getApps(mContext!!).isEmpty()) {
            try {
                FirebaseApp.initializeApp(mContext!!)
            } catch (e: Exception) {
                return
            }
            if (FirebaseApp.getApps(mContext!!).isEmpty()) return
        }

        isLoadingMore = true

        val languageCode = Locale.getDefault().language
        var query = FirebaseFirestore.getInstance()
            .collection(appId)
            .whereEqualTo("category", instrumentType)

        if (!isAppDebuggable(mContext)) {
            query = query.whereEqualTo("status", "published")
            if (!filterAllLanguages) {
                query = query.whereArrayContainsAny("language", listOf("en", languageCode))
            }
        } else {
            // Admin Filter logic in Debug Mode
            if (adminStatusFilter == "PUBLISHED") {
                query = query.whereEqualTo("status", "published")
            } else if (adminStatusFilter == "DRAFT") {
                // Use whereIn to avoid the requirement of having status as the first orderBy
                // and to include various possible draft/pending values.
                query = query.whereIn("status", listOf("DRAFT", "draft", "-", "pending"))
            }
        }

        val baseQuery = query.orderBy("submitted_at", Query.Direction.DESCENDING)

        // Pagination Resume Logic: Use lastDocument if available,
        // fallback to last item's timestamp if reopened from cache.
        val paginatedQuery = when {
            lastDocument != null -> baseQuery.startAfter(lastDocument!!)
            else -> {
                val lastRemote = allItems.filterIsInstance<SongItem.Remote>().lastOrNull()
                if (lastRemote != null) {
                    baseQuery.startAfter(lastRemote.note.submittedAt)
                } else {
                    // No remote items to start after, treat as first page or stop
                    isLoadingMore = false
                    binding.progressContainer.visibility = View.GONE
                    return
                }
            }
        }

        // Spinner di ujung bawah daftar (tempat pengguna sedang menggulir), bukan di atas yang tidak terlihat.
        currentAdapter?.setLoadingMore(true)
        paginatedQuery
            .limit(PAGE_SIZE)
            .get()
            .addOnSuccessListener { snapshot ->
                isLoadingMore = false
                currentAdapter?.setLoadingMore(false)
                if (snapshot.isEmpty) {
                    isLastPage = true
                    return@addOnSuccessListener
                }
                lastDocument = snapshot.documents.lastOrNull()
                isLastPage = snapshot.size() < PAGE_SIZE
                val newNotes = snapshot.documents.mapNotNull { toNoteItem(it) }

                // Only update cache if in default mode and NOT in debug mode
                if (!filterAllLanguages && !isAppDebuggable(mContext)) {
                    lifecycleScope?.launch {
                        val currentCached = getCache(mContext, instrumentType)
                        val notes = currentCached?.notes ?: emptyList()
                        val fetchedAt = currentCached?.fetchedAt ?: System.currentTimeMillis()
                        val result = CachedResult(notes + newNotes, fetchedAt)
                        cache[instrumentType] = result
                        saveCacheToDisk(mContext, instrumentType, result)
                    }
                }

                allItems.addAll(newNotes.map { SongItem.Remote(it) })
                refreshList()
            }
            .addOnFailureListener {
                isLoadingMore = false
                currentAdapter?.setLoadingMore(false)
                reportQueryFailure(it)
            }
    }

    /**
     * Query Firestore gagal (paling sering: kombinasi filter belum punya composite index). Sebelumnya error ditelan
     * dan daftar terlihat macet. Di build debug pesannya ditampilkan, termasuk tautan pembuat index dari Firestore.
     */
    private fun reportQueryFailure(t: Exception) {
        Log.e("TutorialList", "Firestore query failed", t)
        val ctx = mContext ?: return
        if (isAppDebuggable(ctx)) {
            Toast.makeText(ctx, "Query gagal: ${t.message.orEmpty().take(300)}", Toast.LENGTH_LONG).show()
        }
    }

    fun dismiss() {
        currentDialog?.dismiss()
        currentDialog = null
    }

    private fun createBottomSheet(context: Context): Pair<BottomSheetDialog, DialogTutorialSongListBinding> {
        val dialog = BottomSheetDialog(context).immersive()
        currentDialog = dialog
        val binding = DialogTutorialSongListBinding.inflate(LayoutInflater.from(context))
        mBinding = binding
        dialog.setContentView(binding.root)
        dialog.setCanceledOnTouchOutside(false)

        // 1. Setup window flags BEFORE show() to minimize layout cycles
        dialog.window?.let { window ->
            window.setFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                            View.SYSTEM_UI_FLAG_FULLSCREEN
                    )
        }

        // 2. Setup BottomSheet layout and behavior BEFORE show() if possible
        val bottomSheet = dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
        bottomSheet?.let {
            it.layoutParams = it.layoutParams?.apply { height = ViewGroup.LayoutParams.MATCH_PARENT }
            val behavior = BottomSheetBehavior.from(it)
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            behavior.skipCollapsed = true
            behavior.isDraggable = false
            behavior.peekHeight = context.resources.displayMetrics.heightPixels
        }

        dialog.setOnDismissListener {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.root.windowToken, 0)
            currentDialog = null
            mBinding = null
            if (dismissShouldStop) stopAll()
            else dismissShouldStop = true
            mContext = null
        }

        binding.btnClose.setOnClickListener { dialog.dismiss() }

        // 3. Finally show the dialog
        dialog.show()

        // 4. Clear NOT_FOCUSABLE after show to allow interaction
        dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)

        return Pair(dialog, binding)
    }

    /**
     * Lagu lokal → rekaman sementara untuk export (tidak disimpan ke database).
     * Metadata kosong = sama dengan saat lagu dimainkan, jadi resolver host memakai set suara default.
     * OFF di akhir not hanya untuk instrumen yang nadanya ditahan ([isSustained]); bilah/perkusi dibiarkan berdengung.
     */
    private fun songToRecordingEntity(song: InstrumentSong): RecordingEntity? {
        if (song.notes.isEmpty()) return null
        val taps = mutableListOf<RecordedTap>()
        for (note in song.notes) {
            taps.add(RecordedTap(padIndex = note.padIndex, timestamp = note.timeMs, metadata = ""))
            if (isSustained && note.durationMs > 0) {
                taps.add(RecordedTap(padIndex = note.padIndex, timestamp = note.timeMs + note.durationMs, metadata = RecordingExporter.OFF_METADATA))
            }
        }
        return RecordingEntity(
            name = song.name,
            setName = instrumentType,
            eventsJson = Gson().toJson(taps.sortedBy { it.timestamp }),
            durationMs = song.notes.maxOf { it.timeMs + it.durationMs }
        )
    }

    /** Catatan online → rekaman sementara untuk export. Null jika isi catatan tidak bisa dibaca. */
    private fun remoteNoteToRecordingEntity(note: NoteItem): RecordingEntity? {
        val (events, category) = parseEvents(note.jsonNote)
        if (events.isEmpty()) return null
        val sorted = events.sortedBy { it.timestamp }
        return RecordingEntity(
            name = note.recordName,
            setName = category.ifEmpty { instrumentType },
            eventsJson = Gson().toJson(sorted),
            durationMs = sorted.last().timestamp
        )
    }

    private inner class SongListAdapter(
        private val context: Context,
        private val showLearn: Boolean = true,
        private val showExport: Boolean = true,
        /** Null = tombol VIDEO disembunyikan (bukan build debug / host tidak memasang videoExport). */
        private val onVideo: ((SongItem) -> Unit)? = null,
        private val isUnlocked: (SongItem) -> Boolean,
        private val onPlay: (SongItem) -> Unit,
        private val onLearn: (SongItem) -> Unit,
        private val onExport: (SongItem) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val items = mutableListOf<SongItem>()
        private var isOffline = false
        private var loadingMore = false

        private val VIEW_TYPE_ITEM = 0
        private val VIEW_TYPE_OFFLINE = 1
        private val VIEW_TYPE_LOADING = 2

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tvNumber: TextView = view.findViewById(R.id.tvNumber)
            val tvName: TextView = view.findViewById(R.id.tvSongName)
            val tvInfo: TextView = view.findViewById(R.id.tvSongInfo)
            val btnPlay: TextView = view.findViewById(R.id.btnPlay)
            val btnLearn: TextView = view.findViewById(R.id.btnLearn)
            val btnExport: TextView = view.findViewById(R.id.btnExport)
            val btnVideo: TextView = view.findViewById(R.id.btnVideo)
            val layoutAdmin: LinearLayout = view.findViewById(R.id.layoutAdmin)
            val btnPublish: TextView = view.findViewById(R.id.btnPublish)
            val btnEdit: TextView = view.findViewById(R.id.btnEdit)
            val btnDelete: TextView = view.findViewById(R.id.btnDelete)
            val btnNasional: TextView = view.findViewById(R.id.btnNasional)

            // Placeholder for admin play/stop
            var btnPlayAdmin: TextView? = null
            var btnStopAdmin: TextView? = null
        }

        inner class OfflineViewHolder(view: View) : RecyclerView.ViewHolder(view)

        override fun getItemViewType(position: Int): Int {
            return when {
                position == items.size && isOffline -> VIEW_TYPE_OFFLINE
                position == items.size && loadingMore -> VIEW_TYPE_LOADING
                else -> VIEW_TYPE_ITEM
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == VIEW_TYPE_LOADING) {
                // Footer "memuat lagi": spinner + teks supaya pengguna tahu daftar tidak macet.
                val row = LinearLayout(parent.context).apply {
                    layoutParams = ViewGroup.LayoutParams(-1, -2)
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    val pad = context.sdp(SdpR.dimen._12sdp)
                    setPadding(pad, pad, pad, pad)
                    val size = context.sdp(SdpR.dimen._18sdp)
                    addView(ProgressBar(context).apply {
                        isIndeterminate = true
                        indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#B3FFFFFF"))
                    }, LinearLayout.LayoutParams(size, size))
                    addView(TextView(context).apply {
                        setTextColor(Color.parseColor("#B3FFFFFF"))
                        textSize = 12f
                        text = context.getString(R.string.loading)
                        setPadding(context.sdp(SdpR.dimen._8sdp), 0, 0, 0)
                    })
                }
                OfflineViewHolder(row)
            } else if (viewType == VIEW_TYPE_OFFLINE) {
                val tv = TextView(parent.context).apply {
                    layoutParams = ViewGroup.LayoutParams(-1, -2)
                    gravity = Gravity.CENTER
                    val pad = context.sdp(SdpR.dimen._16sdp)
                    setPadding(pad, pad, pad, pad)
                    setTextColor(Color.parseColor("#80FFFFFF"))
                    textSize = 12f
                    text = context.getString(R.string.no_internet_connection)
                }
                OfflineViewHolder(tv)
            } else {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_song_tutorial, parent, false)
                ViewHolder(view)
            }
        }

        @SuppressLint("SetTextI18n", "NotifyDataSetChanged")
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is OfflineViewHolder) return

            val item = items[position]
            val unlocked = isUnlocked(item)
            val lockSuffix = if (unlocked) "" else " 🔒"
            val isDebug = isAppDebuggable(context)
            val vh = holder as ViewHolder

            vh.tvNumber.text = "${position + 1}."

            when (item) {
                is SongItem.Local -> {
                    vh.tvName.text = item.song.name
                    val best = item.bestScore
                    val total = item.song.notes.size
                    val length = formatSongLength(item.song.notes.maxOfOrNull { it.timeMs + it.durationMs } ?: 0L)
                    vh.tvInfo.visibility = View.VISIBLE
                    vh.tvInfo.text = if (best > 0) {
                        context.getString(R.string.best) + ": $best / $total  ·  ⏱\u00A0$length"
                    } else {
                        "⏱\u00A0$length"
                    }
                    vh.btnPlay.text = "${context.getString(R.string.play).uppercase()}$lockSuffix"
                    vh.btnLearn.text = "${context.getString(R.string.learn).uppercase()}$lockSuffix"
                    vh.btnExport.text = "${context.getString(R.string.export_title).uppercase()}$lockSuffix"
                    vh.layoutAdmin.visibility = View.GONE
                }
                is SongItem.Remote -> {
                    val sdf = SimpleDateFormat("dd/MM  HH:mm", Locale.getDefault())
                    if (!isDebug) {
                        vh.tvName.text = item.note.recordName.uppercase()
                    } else {
                        vh.tvName.text = item.note.recordName.uppercase() + "---" + item.note.status
                    }
                    if (item.note.isNasional && zaifSDKConfig?.isNasional == true && isIndonesian()) {
                        vh.tvName.text = "🇮🇩 ${vh.tvName.text}"
                    }
                    vh.tvInfo.visibility = View.VISIBLE
                    vh.tvInfo.text = "👤 ${item.note.senderName}  ·  🕐 ${sdf.format(Date(item.note.submittedAt))}  ·  ⏱\u00A0${formatSongLength(remoteSongLengthMs(item.note))}"
                    vh.btnPlay.text = "${context.getString(R.string.play).uppercase()}$lockSuffix"
                    vh.btnLearn.text = "${context.getString(R.string.learn).uppercase()}$lockSuffix"
                    vh.btnExport.text = "${context.getString(R.string.export_title).uppercase()}$lockSuffix"

                    if (isDebug) {
                        vh.layoutAdmin.visibility = View.VISIBLE
                        vh.btnEdit.setOnClickListener { showEditChoiceDialog(vh.itemView.context, item.note) }
                        vh.btnPublish.visibility = if (item.note.status == "published") View.GONE else View.VISIBLE
                        vh.btnPublish.setOnClickListener { publishNote(vh.itemView.context, item.note) }
                        vh.btnDelete.setOnClickListener { deleteNote(vh.itemView.context, item.note) }
                        vh.btnNasional.visibility = if (zaifSDKConfig?.isNasional == true) View.VISIBLE else View.GONE
                        vh.btnNasional.text = if (item.note.isNasional) "★ NASIONAL" else "☆ NASIONAL"
                        vh.btnNasional.setTextColor(Color.parseColor(if (item.note.isNasional) "#FFD54F" else "#8B93B8"))
                        vh.btnNasional.setOnClickListener {
                            updateNoteField(item.note, FIELD_NASIONAL, !item.note.isNasional)
                        }

                        // Add Admin Play/Stop buttons if not already added
                        if (vh.btnPlayAdmin == null) {
                            val btnPlayAdmin = buildAdminButton(context, "PLAY ADMIN", "#BBDEFB", "#1976D2")
                            val btnStopAdmin = buildAdminButton(context, "STOP ADMIN", "#FFCDD2", "#D32F2F")

                            vh.layoutAdmin.addView(btnPlayAdmin, 0)
                            vh.layoutAdmin.addView(btnStopAdmin, 1)

                            vh.btnPlayAdmin = btnPlayAdmin
                            vh.btnStopAdmin = btnStopAdmin
                        }

                        vh.btnPlayAdmin?.setOnClickListener { playUserNote(item.note.jsonNote) }
                        vh.btnStopAdmin?.setOnClickListener { stopAll() }
                    } else {
                        vh.layoutAdmin.visibility = View.GONE
                    }
                }
            }
            vh.btnPlay.visibility = View.VISIBLE
            vh.btnLearn.visibility = if (showLearn) View.VISIBLE else View.GONE
            vh.btnExport.visibility = if (showExport) View.VISIBLE else View.GONE
            vh.btnPlay.setOnClickListener { onPlay(item) }
            vh.btnLearn.setOnClickListener { onLearn(item) }
            vh.btnExport.setOnClickListener { onExport(item) }
            val video = onVideo
            vh.btnVideo.visibility = if (video != null) View.VISIBLE else View.GONE
            vh.btnVideo.setOnClickListener { video?.invoke(item) }
        }

        override fun getItemCount() = if (isOffline || loadingMore) items.size + 1 else items.size

        /** Tampilkan/sembunyikan spinner di akhir daftar saat memuat halaman berikutnya. */
        fun setLoadingMore(on: Boolean) {
            if (on == loadingMore) return
            loadingMore = on
            if (isOffline) return
            if (on) notifyItemInserted(items.size) else notifyItemRemoved(items.size)
        }

        @SuppressLint("NotifyDataSetChanged")
        fun updateItems(newItems: List<SongItem>, offline: Boolean = false) {
            items.clear()
            items.addAll(newItems)
            isOffline = offline
            notifyDataSetChanged()
        }
    }

    /** Durasi lagu (m:ss) untuk daftar tutorial. */
    private fun formatSongLength(ms: Long): String {
        if (ms <= 0L) return "-"
        val totalSec = (ms + 500L) / 1000L
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
    }

    private val songLengthCache = HashMap<String, Long>()

    /** Waktu event terakhir di JSON rekaman. Dihitung sekali per lagu lalu disimpan agar scroll tetap ringan. */
    private fun remoteSongLengthMs(note: NoteItem): Long = songLengthCache.getOrPut(note.docId) {
        try {
            val arr = JSONObject(note.jsonNote).getJSONArray("events")
            var max = 0L
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val t = if (o.has("timestamp")) o.optLong("timestamp", 0L) else o.optLong("b", 0L)
                if (t > max) max = t
            }
            max
        } catch (e: Exception) {
            0L
        }
    }

    private fun remoteNoteToSong(note: NoteItem): InstrumentSong? {
        return try {
            val arr = JSONObject(note.jsonNote).getJSONArray("events")
            val allEvents = (0 until arr.length()).map { arr.getJSONObject(it) }
            val notes = mutableListOf<InstrumentNote>()

            // Dynamic sustain detection: check if any event has "OFF" metadata
            val hasSustain = allEvents.any {
                val meta = if (it.has("metadata")) it.optString("metadata", "") else it.optString("c", "")
                RecordingExporter.isOffMetadata(meta)
            }

            if (hasSustain) {
                val activeNotes = mutableMapOf<Int, Long>()
                for (o in allEvents) {
                    val padIndex = if (o.has("padIndex")) o.getInt("padIndex") else o.optInt("a", -1)
                    val timestamp = if (o.has("timestamp")) o.getLong("timestamp") else o.optLong("b", 0L)
                    val metadata = if (o.has("metadata")) o.optString("metadata", "") else o.optString("c", "")

                    if (RecordingExporter.isOffMetadata(metadata)) {
                        val startTime = activeNotes.remove(padIndex)
                        if (startTime != null) {
                            notes.add(InstrumentNote(padIndex, startTime, timestamp - startTime))
                        }
                    } else {
                        // Filter by prefix if provided and metadata starts with something else
                        if (instrumentPrefix.isEmpty() || metadata.isEmpty() || metadata.startsWith(instrumentPrefix) || !metadata.contains("_")) {
                            activeNotes[padIndex] = timestamp
                        }
                    }
                }
                // Sustain notes without a matching OFF get a default duration
                activeNotes.forEach { (pad, start) ->
                    notes.add(InstrumentNote(pad, start, 400L))
                }
            } else {
                // Tap/percussion: each event is an independent note
                for (o in allEvents) {
                    val padIndex = if (o.has("padIndex")) o.getInt("padIndex") else o.optInt("a", -1)
                    val timestamp = if (o.has("timestamp")) o.getLong("timestamp") else o.optLong("b", 0L)
                    val metadata = if (o.has("metadata")) o.optString("metadata", "") else o.optString("c", "")

                    if (instrumentPrefix.isEmpty() || metadata.isEmpty() || metadata.startsWith(instrumentPrefix) || !metadata.contains("_")) {
                        notes.add(InstrumentNote(padIndex, timestamp, 400L))
                    }
                }
            }

            InstrumentSong(name = note.recordName, notes = notes.sortedBy { it.timeMs })
        } catch (e: Exception) {
            null
        }
    }

    private fun parseEvents(json: String): Pair<List<RecordedTap>, String> {
        val events = mutableListOf<RecordedTap>()
        try {
            val obj = JSONObject(json)
            val arr = obj.getJSONArray("events")
            val instrumentTypeFromNote = obj.optString("category", "")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val padIndex = if (o.has("padIndex")) o.getInt("padIndex") else o.optInt("a", -1)
                val timestamp = if (o.has("timestamp")) o.getLong("timestamp") else o.optLong("b", 0L)
                val metadata = when {
                    o.has("metadata") -> o.optString("metadata", "")
                    o.has("c") -> o.optString("c", "")
                    else -> ""
                }
                if (padIndex == -1) continue
                events.add(RecordedTap(padIndex, timestamp, metadata))
            }
            return Pair(events, instrumentTypeFromNote)
        } catch (e: Exception) {
            return Pair(emptyList(), "")
        }
    }

    private fun stopActiveNotes() {
        if (activeNotes.isNotEmpty()) {
            val activeSnapshot = java.util.HashMap(activeNotes)
            activeNotes.clear()
            activeSnapshot.forEach { (padIndex, savedMetadata) ->
                onStopNote(padIndex, savedMetadata)
                onStopNote(padIndex, "OFF")
                onUnhighlight(padIndex)
            }
        }
    }

    private fun playUserNote(jsonNote: String) {
        if (lifecycleScope == null) return
        stopAll()
        playJob = lifecycleScope.launch {
            try {
                val eventsResult = withContext(Dispatchers.Default) {
                    try {
                        val res = parseEvents(jsonNote)
                        // Sorting critical for sustained instruments (Pianika) to ensure OFF follows ON
                        Pair(res.first.sortedBy { it.timestamp }, res.second)
                    } catch (e: Exception) {
                        null
                    }
                }
                val events = eventsResult?.first
                if (events.isNullOrEmpty()) {
                    onToast(mContext?.getString(R.string.invalid_note_format) ?: "Invalid format")
                    return@launch
                }
                onPlaybackStatusChanged(true)

                var lastTimestamp = 0L
                events.forEach { event ->
                    val wait = event.timestamp - lastTimestamp
                    if (wait > 0) delay(wait)
                    lastTimestamp = event.timestamp

                    val metadata = event.metadata.orEmpty()
                    val isOff = RecordingExporter.isOffMetadata(metadata)

                    // Filter by prefix if provided
                    val isCurrentInstrument = instrumentPrefix.isEmpty() || metadata.isEmpty() || metadata.startsWith(instrumentPrefix) || !metadata.contains("_")

                    if (isOff) {
                        val originalMeta = activeNotes.remove(event.padIndex)
                        onStopNote(event.padIndex, metadata)
                        if (originalMeta != null && originalMeta != metadata) {
                            onStopNote(event.padIndex, originalMeta)
                        }
                        onUnhighlight(event.padIndex)
                    } else if (isCurrentInstrument) {
                        activeNotes[event.padIndex] = metadata
                        onTriggerAnim(event.padIndex)
                        onPlayNote(event.padIndex, metadata)
                    }
                }
                delay(200L)
            } catch (e: Exception) {
                // Handle or log
            } finally {
                stopActiveNotes()
                onClearHighlight()
                onPlaybackStatusChanged(false)
                onStopAllNotes()
            }
        }
    }

    private fun startLearnMode(jsonNote: String) {
        if (lifecycleScope == null) return
        stopAll()
        lifecycleScope.launch {
            val eventsResult = withContext(Dispatchers.Default) { try { parseEvents(jsonNote) } catch (e: Exception) { null } }
            val allEvents = eventsResult?.first
            val typeKey = eventsResult?.second ?: instrumentType
            if (allEvents.isNullOrEmpty()) {
                onToast(mContext?.getString(R.string.invalid_note_format) ?: "Invalid format")
                return@launch
            }
            val events = allEvents.filterNot { RecordingExporter.isOffMetadata(it.metadata) }
            if (events.isEmpty()) {
                onToast(mContext?.getString(R.string.invalid_note_format) ?: "Invalid format")
                return@launch
            }
            isLearning = true
            learnEvents = events
            learnStep = 0
            learnTypeKey = typeKey
            onLearnVisible(true)
            showLearnStep()
        }
    }

    private fun showLearnStep() {
        if (learnStep >= learnEvents.size) {
            onToast(mContext?.getString(R.string.learn_complete) ?: "Complete!")
            stopAll()
            return
        }
        val event = learnEvents[learnStep]
        val key = event.metadata?.takeIf { it.isNotBlank() } ?: learnTypeKey
        onTabSelect(key)
        onHighlight(event.padIndex)
        onLearnStepUpdate(learnStep + 1, learnEvents.size)
    }

    fun onBilahHit(index: Int) {
        if (!isLearning) return
        val expected = learnEvents.getOrNull(learnStep) ?: return
        if (index == expected.padIndex) {
            onUnhighlight(expected.padIndex)
            learnStep++
            showLearnStep()
        }
    }

    fun startLearnFromSong(song: InstrumentSong) {
        stopAll()
        val events = song.notes.map { RecordedTap(it.padIndex, it.timeMs, "") }
        if (events.isEmpty()) return
        isLearning = true
        learnEvents = events
        learnStep = 0
        learnTypeKey = instrumentType
        onLearnVisible(true)
        showLearnStep()
    }

    /** True hanya saat putaran ulang video memutar lagu lagi: stopAll() tidak boleh membatalkan rekaman. */
    private var keepVideoOnStopAll = false

    fun stopAll() {
        if (!keepVideoOnStopAll) cancelVideoExport()
        stopPlayback()
    }

    /** Menghentikan lagu/latihan yang sedang berbunyi tanpa menyentuh export video. */
    private fun stopPlayback() {
        playHandler.removeCallbacksAndMessages(null)
        playJob?.cancel()
        playJob = null
        isLearning = false
        learnEvents = emptyList()
        learnStep = 0
        stopActiveNotes()
        onClearHighlight()
        onLearnVisible(false)
        onPlaybackStatusChanged(false)
        onStopAllNotes()
    }

    // ─── Export video (admin, debug) ───────────────────────────────────────────

    @RequiresApi(Build.VERSION_CODES.M)
    private fun startVideoExport(
        context: Context,
        item: SongItem,
        config: TutorialVideoExport,
        dialog: BottomSheetDialog,
        style: TutorialVideoStyle,
        /** Seluruh layar, tanpa banner dan tanpa indikator REC. */
        fullScreen: Boolean = false,
        /** Frame per detik rekaman; hanya tombol VIDEO admin yang menaikkannya. */
        fps: Int = 30,
        /** Lagu diputar berulang sebanyak ini dalam satu video (tombol VIDEO admin). */
        loops: Int = 1,
        play: (SongItem) -> Unit
    ) {
        val scope = lifecycleScope ?: return
        val rec = when (item) {
            is SongItem.Local -> songToRecordingEntity(item.song)
            is SongItem.Remote -> remoteNoteToRecordingEntity(item.note)
        }
        val taps = rec?.let {
            runCatching {
                Gson().fromJson<List<RecordedTap>>(it.eventsJson, object : TypeToken<List<RecordedTap>>() {}.type)
            }.getOrNull()
        }
        if (rec == null || taps.isNullOrEmpty()) {
            TutorialVideoQuota.refund(context, style.paidCoins)
            onToast(context.getString(R.string.tutorial_video_failed))
            return
        }
        dismissShouldStop = false
        dialog.dismiss()
        cancelVideoExport()
        // Lagu yang sedang diputar dihentikan dulu supaya suaranya tidak bentrok dengan lagu yang akan direkam.
        stopPlayback()
        // Disembunyikan sekarang; jeda 400 ms di bawah memberi waktu layar digambar ulang sebelum frame pertama.
        hideRecordingChrome(config)
        // Setelah cancelVideoExport: batal sebelum / selama rekaman → koin kembali di sana.
        activeVideoPaidCoins = style.paidCoins
        activeVideoContext = context.applicationContext
        if (fullScreen) MyAdsListener.setBanner(false)
        fun refundPaid() {
            TutorialVideoQuota.refund(context, activeVideoPaidCoins)
            activeVideoPaidCoins = 0
        }

        // Tunggu bottom sheet tertutup agar tidak ikut terekam.
        videoHandler.postDelayed({
            val view = config.captureView()
            if (view == null || view.width == 0 || view.height == 0 || !view.isAttachedToWindow) {
                if (fullScreen) MyAdsListener.setBanner(true)
                restoreRecordingChrome()
                refundPaid()
                onToast(context.getString(R.string.tutorial_video_failed))
                return@postDelayed
            }
            val leadMs = maxOf(0L, config.playbackLeadMs())
            // Putaran ke-2 dst: not diulang setelah putaran sebelumnya selesai ditambah jeda, untuk suara dan gambar.
            val loopStepMs = rec.durationMs + leadMs + VIDEO_LOOP_GAP_MS
            val allTaps = if (loops <= 1) taps else (0 until loops).flatMap { i ->
                taps.map { it.copy(timestamp = it.timestamp + i * loopStepMs) }
            }
            val totalSongMs = rec.durationMs + (loops - 1) * loopStepMs
            val recorder = try {
                TutorialVideoRecorder(context, if (fullScreen) view.rootView else view, rec.name, allTaps, rec.setName, config.noteLabel, style, fps = fps)
                    .also { it.start() }
            } catch (t: Throwable) {
                Log.e("TutorialVideo", "start failed", t)
                ZaifAnalytics.exportFailed(context, ZaifAnalytics.FORMAT_VIDEO, ZaifAnalytics.SOURCE_TUTORIAL, t.javaClass.simpleName)
                if (fullScreen) MyAdsListener.setBanner(true)
                restoreRecordingChrome()
                refundPaid()
                onToast(context.getString(R.string.tutorial_video_failed))
                return@postDelayed
            }
            ZaifAnalytics.exportStarted(context, ZaifAnalytics.FORMAT_VIDEO, ZaifAnalytics.SOURCE_TUTORIAL)
            onToast(context.getString(R.string.tutorial_video_recording))
            val indicator = VideoRecordingIndicator(view, totalSongMs + leadMs + VIDEO_TAIL_MS) {
                onToast(context.getString(R.string.export_cancelled))
                stopAll()
            }.also {
                it.hiddenWhileRecording = fullScreen
                it.show()
            }
            recorder.markPlaybackStart(leadMs)
            play(item)
            // Diset setelah play: playUserNote memanggil stopAll() yang membatalkan rekaman aktif.
            activeVideoRecorder = recorder
            activeVideoIndicator = indicator
            activeVideoContext = context.applicationContext
            fullScreenVideoView = view.takeIf { fullScreen }
            for (i in 1 until loops) {
                videoHandler.postDelayed({
                    // play() bisa memanggil stopAll(); jangan sampai itu membatalkan rekaman yang sedang jalan.
                    keepVideoOnStopAll = true
                    try { play(item) } finally { keepVideoOnStopAll = false }
                }, i * loopStepMs)
            }

            videoHandler.postDelayed({
                activeVideoRecorder = null
                activeVideoIndicator = null
                activeVideoContext = null
                // Rekaman selesai: koin hanya dikembalikan bila penyimpanan gagal.
                val paid = activeVideoPaidCoins
                activeVideoPaidCoins = 0
                restoreBannerAfterVideo()
                recorder.stop()
                indicator.showSaving()
                scope.launch {
                    try {
                        val file = recorder.finish()
                        ZaifAnalytics.exportFinished(context, ZaifAnalytics.FORMAT_VIDEO, ZaifAnalytics.SOURCE_TUTORIAL)
                        if (style.usesFreeSlot) TutorialVideoQuota.consume(context)
                        indicator.dismiss()
                        val youtube = if (isAppDebuggable(context)) config.youtubeShare?.invoke(rec.name) else null
                        RecordingVideoResultDialog.show(context, file, rec.name, youtube)
                    } catch (t: Throwable) {
                        Log.e("TutorialVideo", "finish failed", t)
                        ZaifAnalytics.exportFailed(context, ZaifAnalytics.FORMAT_VIDEO, ZaifAnalytics.SOURCE_TUTORIAL, t.javaClass.simpleName)
                        TutorialVideoQuota.refund(context, paid)
                        onToast(context.getString(R.string.tutorial_video_failed))
                    } finally {
                        indicator.dismiss()
                    }
                }
            }, totalSongMs + leadMs + VIDEO_TAIL_MS)
        }, 400L)
    }

    private var recordingChromeConfig: TutorialVideoExport? = null

    private fun hideRecordingChrome(config: TutorialVideoExport) {
        recordingChromeConfig = config
        config.onRecordingScreen?.invoke(true)
    }

    private fun restoreRecordingChrome() {
        val config = recordingChromeConfig ?: return
        recordingChromeConfig = null
        config.onRecordingScreen?.invoke(false)
    }

    private fun restoreBannerAfterVideo() {
        restoreRecordingChrome()
        val view = fullScreenVideoView ?: return
        fullScreenVideoView = null
        if (videoExport?.keepBannerHidden?.invoke() == true) return
        // View sudah lepas: user pindah layar, banner mengikuti layar yang baru.
        if (view.isAttachedToWindow) MyAdsListener.setBanner(true)
    }

    private fun cancelVideoExport() {
        videoHandler.removeCallbacksAndMessages(null)
        restoreBannerAfterVideo()
        activeVideoIndicator?.dismiss()
        activeVideoIndicator = null
        activeVideoRecorder?.let {
            activeVideoRecorder = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) it.cancel()
            activeVideoContext?.let { ctx ->
                ZaifAnalytics.exportFailed(ctx, ZaifAnalytics.FORMAT_VIDEO, ZaifAnalytics.SOURCE_TUTORIAL, ZaifAnalytics.REASON_CANCELLED)
            }
        }
        // Batal sebelum rekaman mulai (jeda 400 ms) atau saat merekam: koin kembali.
        activeVideoContext?.let { TutorialVideoQuota.refund(it, activeVideoPaidCoins) }
        activeVideoPaidCoins = 0
        activeVideoContext = null
    }

    private fun publishNote(ctx: Context, note: NoteItem) {
        val appId = zaifSDKConfig?.applicationId ?: return

        // Safety check for Firebase initialization
        if (FirebaseApp.getApps(ctx).isEmpty()) {
            try { FirebaseApp.initializeApp(ctx) } catch (e: Exception) {}
            if (FirebaseApp.getApps(ctx).isEmpty()) return
        }

        AlertDialog.Builder(ctx).apply {
            setTitle("Publish Data?")
            setMessage("Data ini akan ditampilkan ke publik (semua user).")
            setPositiveButton("Publish") { _, _ ->
                FirebaseFirestore.getInstance().collection(appId).document(note.docId)
                    .update("status", "published")
                    .addOnSuccessListener {
                        onToast("Berhasil di-publish!")
                        clearCache(ctx, instrumentType)

                        updateRemoteNote(note.docId) { it.copy(status = "published") }
                    }
                    .addOnFailureListener { e -> onToast("Gagal publish: ${e.message}") }
            }
            setNegativeButton("Batal", null)
            show()
        }
    }

    private fun showEditChoiceDialog(ctx: Context, note: NoteItem) {
        val dialog = AlertDialog.Builder(ctx).create().immersive()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1A0F09"))
                cornerRadius = ctx.sdpF(SdpR.dimen._14sdp)
                setStroke(ctx.sdp(SdpR.dimen._1sdp), Color.parseColor("#22D2B48C"))
            }
            val pad = ctx.sdp(SdpR.dimen._16sdp)
            setPadding(pad, pad, pad, pad)
        }

        root.addView(TextView(ctx).apply {
            text = "Pilih yang ingin diedit"
            setTextColor(Color.parseColor("#F5F5DC"))
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = ctx.sdp(SdpR.dimen._12sdp)
            }
        })

        val options = listOf(
            "Nama Rekaman" to "7BAFD4",
            "JSON Note"    to "D2B48C",
            "Language"     to "A8D8A8",
            "Sender Name"  to "FFB347",
            "isFree"       to "C792EA"
        )

        options.forEach { (label, color) ->
            root.addView(TextView(ctx).apply {
                text = label
                setTextColor(Color.parseColor("#$color"))
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL
                val padH = ctx.sdp(SdpR.dimen._12sdp)
                val padV = ctx.sdp(SdpR.dimen._10sdp)
                setPadding(padH, padV, padH, padV)
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.parseColor("#40FFFFFF")),
                    GradientDrawable().apply {
                        setColor(Color.parseColor("#20$color"))
                        cornerRadius = ctx.sdpF(SdpR.dimen._8sdp)
                        setStroke(ctx.sdp(SdpR.dimen._1sdp), Color.parseColor("#$color"))
                    }, null
                )
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = ctx.sdp(SdpR.dimen._8sdp)
                }
                setOnClickListener {
                    dialog.dismiss()
                    when (label) {
                        "Nama Rekaman" -> showEditNameDialog(ctx, note)
                        "JSON Note"    -> showEditJsonNoteDialog(ctx, note)
                        "Language"     -> showEditLanguageDialog(ctx, note)
                        "Sender Name"  -> showEditSenderNameDialog(ctx, note)
                        "isFree"       -> showEditIsFreeDialog(ctx, note)
                    }
                }
            })
        }
        dialog.setView(root)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((ctx.resources.displayMetrics.widthPixels * 0.85).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun showEditNameDialog(ctx: Context, note: NoteItem) {
        val dialog = AlertDialog.Builder(ctx).create().immersive()
        val root = buildEditRoot(ctx, "Edit Nama Rekaman")
        val input = buildEditText(ctx, note.recordName, "Nama rekaman")
        root.addView(input)
        root.addView(buildEditActionRow(ctx, dialog, "Simpan", "D2B48C") {
            val newName = input.text.toString().trim()
            if (newName.isNotEmpty()) {
                updateNoteField(note, "record_name", newName)
                dialog.dismiss()
            }
        })
        dialog.setView(root)
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    private fun showEditJsonNoteDialog(ctx: Context, note: NoteItem) {
        val dialog = AlertDialog.Builder(ctx).create().immersive()
        val root = buildEditRoot(ctx, "Edit JSON Note")

        // Bungkus EditText dalam ScrollView agar tombol tidak terdorong keluar layar
        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f).apply {
                topMargin = ctx.sdp(SdpR.dimen._8sdp)
            }
            isFillViewport = true
        }

        val input = buildEditText(ctx, note.jsonNote, "JSON...", isMultiLine = true).apply {
            val lp = layoutParams as LinearLayout.LayoutParams
            lp.topMargin = 0
            layoutParams = lp
        }

        scroll.addView(input)
        root.addView(scroll)

        root.addView(buildEditJsonActionRow(ctx, dialog, input) {
            updateNoteField(note, "json_note", input.text.toString().trim())
            dialog.dismiss()
        })
        dialog.setView(root)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val dm = ctx.resources.displayMetrics
            setLayout((dm.widthPixels * 0.9).toInt(), (dm.heightPixels * 0.85).toInt())
        }
    }

    private fun showEditLanguageDialog(ctx: Context, note: NoteItem) {
        val dialog = AlertDialog.Builder(ctx).create().immersive()
        val root = buildEditRoot(ctx, "Edit Language (comma separated)")
        val input = buildEditText(ctx, note.language.joinToString(","), "id,en...")
        root.addView(input)
        root.addView(buildEditActionRow(ctx, dialog, "Simpan", "A8D8A8") {
            val list = input.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
            updateNoteField(note, "language", list)
            dialog.dismiss()
        })
        dialog.setView(root)
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    private fun showEditSenderNameDialog(ctx: Context, note: NoteItem) {
        val dialog = AlertDialog.Builder(ctx).create().immersive()
        val root = buildEditRoot(ctx, "Edit Sender Name")
        val input = buildEditText(ctx, note.senderName, "Nama pengirim")
        root.addView(input)
        root.addView(buildEditActionRow(ctx, dialog, "Simpan", "FFB347") {
            updateNoteField(note, "sender_name", input.text.toString().trim())
            dialog.dismiss()
        })
        dialog.setView(root)
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    private fun showEditIsFreeDialog(ctx: Context, note: NoteItem) {
        val dialog = AlertDialog.Builder(ctx).create().immersive()
        val root = buildEditRoot(ctx, "Edit isFree")
        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, ctx.sdp(SdpR.dimen._12sdp), 0, 0)
        }
        btnRow.addView(buildDialogBtn(ctx, "TRUE", "4CAF50") { updateNoteField(note, "is_free", true); dialog.dismiss() })
        btnRow.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(ctx.sdp(SdpR.dimen._8sdp), 1) })
        btnRow.addView(buildDialogBtn(ctx, "FALSE", "FF5252") { updateNoteField(note, "is_free", false); dialog.dismiss() })
        root.addView(btnRow)
        dialog.setView(root)
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    private fun updateNoteField(note: NoteItem, field: String, value: Any) {
        val appId = zaifSDKConfig?.applicationId ?: return

        // Safety check for Firebase initialization
        val ctx = mContext
        if (ctx != null && FirebaseApp.getApps(ctx).isEmpty()) {
            try { FirebaseApp.initializeApp(ctx) } catch (e: Exception) {}
            if (FirebaseApp.getApps(ctx).isEmpty()) return
        }

        FirebaseFirestore.getInstance().collection(appId).document(note.docId)
            .update(field, value)
            .addOnSuccessListener {
                onToast("Update $field berhasil!")
                clearCache(ctx, instrumentType)
                // Update local model
                updateRemoteNote(note.docId) {
                    when(field) {
                        "record_name" -> it.copy(recordName = value as String)
                        "sender_name" -> it.copy(senderName = value as String)
                        "json_note"   -> it.copy(jsonNote = value as String)
                        "is_free"     -> it.copy(isFree = value as Boolean)
                        FIELD_NASIONAL -> it.copy(isNasional = value as Boolean)
                        else -> it
                    }
                }
            }
    }

    private fun applySyncTime(ctx: Context, input: EditText, targetMs: Long) {
        try {
            val jsonStr = input.text.toString()
            val obj = JSONObject(jsonStr)
            val arr = obj.getJSONArray("events")
            if (arr.length() > 0) {
                // Cari timestamp terkecil
                var minTs = Long.MAX_VALUE
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val ts = if (item.has("timestamp")) item.getLong("timestamp") else item.optLong("b", Long.MAX_VALUE)
                    if (ts < minTs) minTs = ts
                }

                if (minTs != Long.MAX_VALUE) {
                    // Geser agar mulai di targetMs
                    val offset = targetMs - minTs
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        if (item.has("timestamp")) {
                            item.put("timestamp", item.getLong("timestamp") + offset)
                        } else if (item.has("b")) {
                            item.put("b", item.getLong("b") + offset)
                        }
                    }
                    input.setText(obj.toString(2))
                    Toast.makeText(ctx, "Waktu disesuaikan ke ${targetMs}ms!", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(ctx, "Gagal memproses JSON: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun tryFixJson(ctx: Context, input: EditText) {
        var json = input.text.toString().trim()
        if (json.isEmpty()) return

        try {
            // 1. Perbaikan dasar: Tambahkan tanda kutip pada key yang lupa (e.g. record_name: -> "record_name":)
            json = json.replace("(?m)^(\\s*)([a-zA-Z0-9_]+)(\\s*):".toRegex(), "$1\"$2\"$3:")

            // 2. Hapus koma berlebih di akhir list/object (trailing comma)
            json = json.replace(",(\\s*[}\\]])".toRegex(), "$1")

            // 3. Lengkapi tanda kurung yang hilang di akhir
            val openBraces = json.count { it == '{' }
            val closeBraces = json.count { it == '}' }
            val openBrackets = json.count { it == '[' }
            val closeBrackets = json.count { it == ']' }

            if (openBrackets > closeBrackets) {
                repeat(openBrackets - closeBrackets) { json += "]" }
            }
            if (openBraces > closeBraces) {
                repeat(openBraces - closeBraces) { json += "}" }
            }

            // 4. Coba parsing untuk Prettify
            if (json.startsWith("{")) {
                val obj = JSONObject(json)
                input.setText(obj.toString(2))
            } else if (json.startsWith("[")) {
                val arr = JSONArray(json)
                input.setText(arr.toString(2))
            } else {
                input.setText(json)
            }
            Toast.makeText(ctx, "JSON Fixed!", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            // Jika parsing gagal, setidaknya struktur dasar sudah diperbaiki
            input.setText(json)
            Toast.makeText(ctx, "Fixed structure, but check content: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun buildEditRoot(ctx: Context, title: String) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#1A0F09"))
            cornerRadius = ctx.sdpF(SdpR.dimen._14sdp)
        }
        setPadding(ctx.sdp(SdpR.dimen._16sdp), ctx.sdp(SdpR.dimen._16sdp), ctx.sdp(SdpR.dimen._16sdp), ctx.sdp(SdpR.dimen._16sdp))
        addView(TextView(ctx).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        })
    }

    private fun buildEditText(ctx: Context, initial: String, hintText: String, isMultiLine: Boolean = false) = EditText(ctx).apply { makeTouchSafe();
        setText(initial)
        hint = hintText
        setTextColor(Color.WHITE)
        setHintTextColor(Color.GRAY)
        textSize = 13f
        if (isMultiLine) {
            minLines = 3
            gravity = Gravity.TOP
        }
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#2D1B10"))
            cornerRadius = ctx.sdpF(SdpR.dimen._8sdp)
        }
        setPadding(ctx.sdp(SdpR.dimen._10sdp), ctx.sdp(SdpR.dimen._10sdp), ctx.sdp(SdpR.dimen._10sdp), ctx.sdp(SdpR.dimen._10sdp))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.sdp(SdpR.dimen._12sdp) }
    }

    private fun buildEditActionRow(ctx: Context, d: AlertDialog, btnLabel: String, btnColor: String, onSave: () -> Unit) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(0, ctx.sdp(SdpR.dimen._12sdp), 0, 0)
        addView(buildDialogBtn(ctx, "Batal", "777777") { d.dismiss() })
        addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(ctx.sdp(SdpR.dimen._8sdp), 1) })
        addView(buildDialogBtn(ctx, btnLabel, btnColor) { onSave() })
    }

    private fun buildEditJsonActionRow(ctx: Context, d: AlertDialog, input: EditText, onSave: () -> Unit) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(0, ctx.sdp(SdpR.dimen._12sdp), 0, 0)

        // Tombol Fix JSON
        addView(buildDialogBtn(ctx, "FIX JSON", "A8D8A8") {
            tryFixJson(ctx, input)
        })
        addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(ctx.sdp(SdpR.dimen._8sdp), 1) })

        // Tombol Sync Time dengan Pilihan Menu
        val syncBtn = buildDialogBtn(ctx, "SYNC TIME ▼", "00C9FF") { view ->
            val popup = PopupMenu(ctx, view)
            for (ms in 100..600 step 100) {
                popup.menu.add("${ms}ms")
            }
            popup.setOnMenuItemClickListener { item ->
                val msValue = item.title.toString().replace("ms", "").toLong()
                applySyncTime(ctx, input, msValue)
                true
            }
            popup.show()
        }
        addView(syncBtn)

        addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(ctx.sdp(SdpR.dimen._8sdp), 1) })
        addView(buildDialogBtn(ctx, "Batal", "777777") { d.dismiss() })
        addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(ctx.sdp(SdpR.dimen._8sdp), 1) })
        addView(buildDialogBtn(ctx, "Simpan", "D2B48C") { onSave() })
    }

    private fun deleteNote(ctx: Context, note: NoteItem) {
        val activity = getActivity(ctx) ?: return
        if (activity.isFinishing || activity.isDestroyed) return

        val appId = zaifSDKConfig?.applicationId ?: return

        // Safety check for Firebase initialization
        if (FirebaseApp.getApps(activity).isEmpty()) {
            try { FirebaseApp.initializeApp(activity) } catch (e: Exception) {}
            if (FirebaseApp.getApps(activity).isEmpty()) return
        }

        AlertDialog.Builder(activity).apply {
            setTitle("Hapus Data?")
            setMessage("Data ini akan dihapus permanen dari server.")
            setPositiveButton("Hapus") { _, _ ->
                FirebaseFirestore.getInstance().collection(appId).document(note.docId)
                    .delete()
                    .addOnSuccessListener {
                        onToast("Data berhasil dihapus.")
                        clearCache(activity, instrumentType)

                        updateRemoteNote(note.docId) { null }
                    }
                    .addOnFailureListener { e -> onToast("Gagal hapus: ${e.message}") }
            }
            setNegativeButton("Batal", null)
            show()
        }
    }

    @SuppressLint("UseKtx", "SetTextI18n")
    private fun showUnlockDialog(context: Context, key: String, onCoinUnlock: () -> Unit, onAdConfirm: () -> Unit) {
        val activity = getActivity(context) ?: return
        if (activity.isFinishing || activity.isDestroyed) return

        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread

            val balance = CoinManager.getBalance(activity)
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1A0803"))
                    cornerRadius = activity.sdpF(SdpR.dimen._14sdp)
                    setStroke(activity.sdp(SdpR.dimen._1sdp), Color.parseColor("#33F0B429"))
                }
                val p = activity.sdp(SdpR.dimen._16sdp)
                setPadding(p, p, p, p)
            }

            val d = AlertDialog.Builder(activity).create().immersive()

            root.addView(TextView(activity).apply {
                text = "🔒  ${activity.getString(R.string.note_locked)}"
                setTextColor(Color.parseColor("#F0B429"))
                textSize = 14f
                typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            })

            if (zaifSDKConfig?.isCoin == true) {
                root.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, activity.sdp(SdpR.dimen._8sdp))
                })
                root.addView(TextView(activity).apply {
                    text = "${CoinManager.icon} " + activity.getString(R.string.your_coin) + ": $balance"
                    setTextColor(Color.parseColor("#D2B48C"))
                    textSize = 11f
                    setLineSpacing(0f, 1.4f)
                })
            }

            root.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, activity.sdp(SdpR.dimen._12sdp))
            })
            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            btnRow.addView(buildDialogBtn(activity, activity.getString(R.string.cancel), "777777") { d.dismiss() })
            btnRow.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(activity.sdp(SdpR.dimen._8sdp), 1)
            })
            btnRow.addView(buildDialogBtn(activity, activity.getString(R.string.watch_ad_label), "F0B429") {
                d.dismiss()
                onAdConfirm()
            })
            if (zaifSDKConfig?.isCoin == true && balance > 0) {
                btnRow.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(activity.sdp(SdpR.dimen._8sdp), 1)
                })
                btnRow.addView(buildDialogBtn(activity, "${CoinManager.icon} ${CoinManager.UNLOCK_COST} " + activity.getString(R.string.coin), "4CAF50") {
                    d.dismiss()
                    if (CoinManager.spendCoin(activity)) {
                        markUnlocked(activity, key)
                        onCoinUnlock()
                    } else {
                        Toast.makeText(activity, activity.getString(R.string.coin_not_enough), Toast.LENGTH_SHORT).show()
                    }
                })
            }
            root.addView(btnRow)
            d.setView(root)

            d.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            }

            try {
                d.show()
                val width = (activity.resources.displayMetrics.widthPixels * 0.85f).toInt()
                d.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun buildDialogBtn(context: Context, label: String, colorHex: String, onClick: (View) -> Unit): TextView {
        val color = Color.parseColor("#$colorHex")
        return TextView(context).apply {
            text = label
            setTextColor(color)
            textSize = 12f
            setPadding(context.sdp(SdpR.dimen._12sdp), context.sdp(SdpR.dimen._6sdp), context.sdp(SdpR.dimen._12sdp), context.sdp(SdpR.dimen._6sdp))
            typeface = Typeface.DEFAULT_BOLD
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(40, Color.red(color), Color.green(color), Color.blue(color))), null, null)
            setOnClickListener { onClick(it) }
        }
    }

    private fun Context.sdp(id: Int): Int = resources.getDimensionPixelSize(id)
    private fun Context.sdpF(id: Int): Float = resources.getDimension(id)

    private fun getActivity(context: Context): Activity? {
        var ctx = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    private fun buildAdminButton(context: Context, label: String, bgColor: String, textColor: String): TextView {
        return TextView(context).apply {
            text = label
            this.setTextColor(Color.parseColor(textColor))
            textSize = 8f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(context.sdp(SdpR.dimen._8sdp), context.sdp(SdpR.dimen._4sdp), context.sdp(SdpR.dimen._8sdp), context.sdp(SdpR.dimen._4sdp))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgColor))
                cornerRadius = context.sdpF(SdpR.dimen._4sdp)
            }
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                marginEnd = context.sdp(SdpR.dimen._8sdp)
            }
        }
    }
}
