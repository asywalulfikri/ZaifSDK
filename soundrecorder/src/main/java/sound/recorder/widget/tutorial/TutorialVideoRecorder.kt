package sound.recorder.widget.tutorial

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Choreographer
import android.view.PixelCopy
import android.view.Surface
import android.view.View
import android.view.Window
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import sound.recorder.widget.recording.database.RecordedMusicSegment
import sound.recorder.widget.recording.database.RecordedTap
import sound.recorder.widget.recording.export.Mp3Renderer
import sound.recorder.widget.recording.export.RecordingExporter
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/** Judul dan deskripsi yang diisikan otomatis saat video dibagikan ke YouTube. [hint] ditampilkan sebagai toast. */
class TutorialVideoYouTube(val title: String, val description: String, val hint: String = "")

/**
 * Pengaturan export video untuk export tutorial dan export rekaman.
 *
 * @param captureView tampilan alat musik yang direkam (tanpa tombol/iklan). Null → export dibatalkan.
 * @param noteLabel label not untuk padIndex (mis. "5" atau "Sol"), ditampilkan di pojok video.
 * @param watermark nama yang tampil di watermark versi gratis. Null = memakai nama app.
 * @param onPremiumPurchased host menyimpan status premium dan mematikan iklan.
 *        Isi bila app menjual Remove Ads/premium: saat jatah gratis habis muncul dialog Premium
 *        dengan tombol beli. App tanpa pembelian (mis. Darbuka) biarkan null DAN panggil
 *        `ZaifSDKBuilder.hasPremiumPurchase(false)` agar user ditawari iklan / koin. Alur: [RecordingVideoExport].
 * @param hasPurchased true bila user membeli premium. Premium Pass tidak dihitung, karena video
 *        tanpa batas hanya untuk pembeli. Null = pembeli dianggap premium tanpa Premium Pass aktif.
 */
class TutorialVideoExport(
    val captureView: () -> View?,
    val noteLabel: (padIndex: Int) -> String = { (it + 1).toString() },
    val watermark: String? = null,
    val onPremiumPurchased: (() -> Unit)? = null,
    val hasPurchased: (() -> Boolean)? = null,
    /** True: video pengguna merekam seluruh layar, tanpa banner dan indikator REC. */
    val fullScreen: Boolean = false,
    /**
     * Jeda (ms) dari lagu mulai diputar sampai not pertama benar-benar terdengar dan terlihat. Default 0.
     * Isi bila layar menahan not (mis. tiles jatuh dulu sebelum nada dibunyikan), supaya suara hasil export
     * tidak maju dari gambar. Dibaca saat rekaman dimulai.
     */
    val playbackLeadMs: () -> Long = { 0L },
    /** True: layar sudah menampilkan judul dan nama not sendiri, jadi pil judul dan kotak not export tidak digambar lagi. */
    val screenShowsTitleAndNote: Boolean = false,
    /** Frame per detik untuk tombol VIDEO admin (hanya ada di build debug). Export user biasa tetap 30. */
    val adminFrameRate: Int = 60,
    /** True: layar ini memang tanpa banner, jadi banner tidak dimunculkan lagi setelah export selesai. */
    val keepBannerHidden: () -> Boolean = { false },
    /**
     * Isi judul/deskripsi YouTube untuk lagu bernama `songName`. Non-null memunculkan tombol YouTube di dialog
     * hasil export (hanya dipakai tombol VIDEO admin di build debug).
     */
    val youtubeShare: ((songName: String) -> TutorialVideoYouTube)? = null,
    /**
     * true saat layar akan direkam (sebelum frame pertama), false saat rekaman selesai, gagal, atau dibatalkan.
     * Host menyembunyikan tombol (Back, Tutorial) di sini supaya tidak ikut terekam. Dipanggil di main thread.
     */
    val onRecordingScreen: ((recording: Boolean) -> Unit)? = null,
    /**
     * Berapa kali lagu diputar berulang dalam satu video (hanya tombol VIDEO admin, build debug). Default 1 = sekali.
     * Dibaca saat rekaman dimulai. Suara dan gambar diulang dengan jeda singkat di antaranya, jadi video lebih panjang.
     */
    val loopCount: () -> Int = { 1 }
)

/**
 * Merekam [view] secara real-time ke MP4 selama lagu diputar, lalu menambahkan suara yang
 * dirender offline dari not yang sama (bersih, tanpa mic).
 *
 * Alur: [start] → (host memutar lagu, [markPlaybackStart] tepat sebelum not pertama dijadwalkan)
 * → [stop] → [finish] di background menghasilkan file MP4 di cache export.
 *
 * Main thread tidak boleh menunggu encoder: encoder yang lambat atau macet akan menahan
 * sentuhan user sampai ANR. view.draw tetap di main thread, sedangkan pengiriman frame,
 * akhir stream, dan pelepasan encoder berjalan di background. Frame dilewati bila encoder sibuk.
 */
@RequiresApi(Build.VERSION_CODES.M)
internal class TutorialVideoRecorder(
    private val context: Context,
    private val view: View,
    private val title: String,
    private val taps: List<RecordedTap>,
    private val setName: String,
    private val noteLabel: (Int) -> String,
    private val style: TutorialVideoStyle,
    private val micPath: String? = null,
    private val renderTaps: Boolean = true,
    private val music: List<RecordedMusicSegment> = emptyList(),
    /** Rekaman user memakai durasi aslinya; null = dihitung dari ketukan terakhir. */
    private val audioDurationMs: Long? = null,
    /** Frame per detik rekaman. Bitrate ikut naik sebanding (acuan 4 Mbps di 30 fps). */
    private val fps: Int = 30
) {
    private companion object {
        const val TAG = "TutorialVideo"
        const val MAX_SIDE = 1280
        const val BASE_FPS = 30
        const val VIDEO_BITRATE = 4_000_000
        const val AUDIO_RATE = 44_100
        const val AUDIO_CHANNELS = 2
        const val AUDIO_BITRATE = 128_000
        const val TIMEOUT_US = 10_000L
        const val TEMP_PREFIX = "tutorial_video_tmp"
        const val TEMP_MAX_AGE_MS = 60 * 60 * 1_000L
        /** Lebih lama dari ini setelah akhir stream berarti encoder macet. */
        const val FINISH_WAIT_MS = 10_000L
        const val CANCEL_WAIT_MS = 2_000L
        const val THREAD_EXIT_WAIT_MS = 1_000L
        /** Audio yang melewati akhir gambar dipudarkan, supaya tidak terpotong tiba-tiba. */
        const val AUDIO_FADE_MS = 150L
    }

    private val width: Int
    private val height: Int
    private val scale: Float
    private val frameIntervalNs = 1_000_000_000L / fps.coerceIn(1, 120)

    init {
        val vw = max(view.width, 1)
        val vh = max(view.height, 1)
        scale = min(1f, MAX_SIDE.toFloat() / max(vw, vh))
        // Kelipatan 16: encoder H.264 sebagian HP menolak ukuran ganjil/tidak rata.
        width = max(16, (vw * scale).toInt() / 16 * 16)
        height = max(16, (vh * scale).toInt() / 16 * 16)
    }

    // Nama unik: pembersihan batal berjalan di background dan tidak boleh mengenai rekaman baru.
    private val tempVideo = File(context.cacheDir, "${TEMP_PREFIX}_${System.nanoTime()}.mp4")
    private val encoder: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val inputSurface: Surface
    private val muxer: MediaMuxer
    private val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val frameCanvas = Canvas(frame)

    @Volatile private var running = false
    private val released = AtomicBoolean(false)
    @Volatile private var failure: Throwable? = null
    @Volatile private var abortDrain = false
    private var drainThread: Thread? = null
    private var frameThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    /** True selama [frame] menunggu dikirim ke encoder; main thread tidak boleh menimpanya. */
    private val frameBusy = AtomicBoolean(false)
    private val inputEnded = AtomicBoolean(false)
    private var lastFrameNs = 0L
    private var firstVideoPtsUs = -1L
    private var lastVideoPtsUs = 0L
    @Volatile private var playStartNs = 0L

    /**
     * Rekaman seluruh layar disalin langsung dari layar lewat GPU, di luar main thread.
     * Null = digambar lewat canvas software (Android 7 ke bawah, atau PixelCopy gagal).
     */
    @Volatile private var copyWindow: Window? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            findActivity(context)?.window?.takeIf { it.decorView === view }
        } else null
    private val copySource = Rect()
    private val viewLocation = IntArray(2)

    // Not yang sedang tampil: tap terakhir yang sudah lewat (dicari maju, tap sudah urut).
    private val sortedTaps = taps.filterNot { RecordingExporter.isOffMetadata(it.metadata) }.sortedBy { it.timestamp }
    private var tapCursor = 0

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD; textSize = height * titleSizeFactor(width, height)
    }
    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2B2340"); typeface = Typeface.DEFAULT_BOLD; textSize = height * noteSizeFactor(width, height)
        textAlign = Paint.Align.CENTER
    }
    private val watermarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 255, 255); typeface = Typeface.DEFAULT_BOLD; textSize = height * 0.05f
        textAlign = Paint.Align.RIGHT
        setShadowLayer(height * 0.006f, 0f, height * 0.003f, Color.argb(160, 0, 0, 0))
    }
    private val centerWatermarkPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
    private val noteBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = this@TutorialVideoRecorder.style.noteColor }
    private val rect = RectF()

    init {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (VIDEO_BITRATE.toLong() * fps / BASE_FPS).toInt())
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = encoder.createInputSurface()
        muxer = MediaMuxer(tempVideo.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    private val submitFrame = Runnable {
        try {
            val c = inputSurface.lockHardwareCanvas()
            try {
                c.drawBitmap(frame, 0f, 0f, null)
            } finally {
                inputSurface.unlockCanvasAndPost(c)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "submit frame failed", t)
            failure = failure ?: t
            running = false
        } finally {
            frameBusy.set(false)
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (frameTimeNanos - lastFrameNs >= frameIntervalNs - 2_000_000L) {
                lastFrameNs = frameTimeNanos
                try {
                    drawFrame()
                } catch (t: Throwable) {
                    // Mis. view memakai hardware bitmap yang tidak bisa digambar ke canvas software.
                    Log.e(TAG, "draw frame failed", t)
                    failure = t
                    running = false
                    return
                }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Mulai merekam. Dipanggil di main thread. */
    fun start() {
        try {
            val thread = HandlerThread("TutorialVideoFrames").apply { start() }
            frameThread = thread
            frameHandler = Handler(thread.looper).apply { post { deleteOldTempVideos() } }
            encoder.start()
            running = true
            drainThread = Thread({ drainVideo() }, "TutorialVideoDrain").apply { start() }
            drawFrame()
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } catch (t: Throwable) {
            cancel()
            throw t
        }
    }

    /** Dipanggil tepat sebelum host menjadwalkan not pertama: titik nol suara. */
    fun markPlaybackStart(leadMs: Long = 0L) {
        playStartNs = System.nanoTime() + max(0L, leadMs) * 1_000_000L
    }

    /** Berhenti merekam gambar. Dipanggil di main thread. */
    fun stop() {
        if (!running && drainThread == null) return
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        endInput()
    }

    /** Menyelesaikan video + suara. Mengembalikan file di cache export, siap disimpan atau dibagikan. */
    suspend fun finish(): File = withContext(Dispatchers.IO) {
        try {
            drainThread?.join(FINISH_WAIT_MS)
            check(drainThread?.isAlive != true) { "video encoder stalled" }
            failure?.let { throw it }
            check(firstVideoPtsUs >= 0) { "no video frames" }
            val audio = encodeAudio()
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val name = title.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "video" }
            val out = File(dir, "${name}_${System.currentTimeMillis()}.mp4")
            try {
                muxFinal(audio, out)
            } catch (t: Throwable) {
                out.delete()
                throw t
            }
            out
        } finally {
            release()
        }
    }

    /** Membatalkan tanpa menyimpan. Pembersihan berjalan di background. */
    fun cancel() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        endInput()
        Thread({
            drainThread?.join(CANCEL_WAIT_MS)
            release()
        }, "TutorialVideoCancel").start()
    }

    /** Lewat thread frame, supaya akhir stream tiba setelah frame terakhir. */
    private fun endInput() {
        if (!inputEnded.compareAndSet(false, true)) return
        frameHandler?.post {
            try { encoder.signalEndOfInputStream() } catch (t: Throwable) { failure = failure ?: t }
        }
    }

    /** Sisa file dari proses yang mati di tengah rekaman. */
    private fun deleteOldTempVideos() {
        val oldest = System.currentTimeMillis() - TEMP_MAX_AGE_MS
        context.cacheDir.listFiles { file -> file.name.startsWith(TEMP_PREFIX) && file.lastModified() < oldest }
            ?.forEach { it.delete() }
    }

    // ─── Gambar ──────────────────────────────────────────────────────────────

    private fun drawFrame() {
        if (!frameBusy.compareAndSet(false, true)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && requestCopy()) return
        try {
            renderFrame()
        } catch (t: Throwable) {
            frameBusy.set(false)
            throw t
        }
        frameHandler?.post(submitFrame) ?: frameBusy.set(false)
    }

    /** True bila salinan sudah diminta; frame dikirim dari callback di thread frame. */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun requestCopy(): Boolean {
        val window = copyWindow ?: return false
        val handler = frameHandler ?: return false
        return try {
            view.getLocationInWindow(viewLocation)
            copySource.set(
                viewLocation[0], viewLocation[1],
                viewLocation[0] + view.width, viewLocation[1] + view.height
            )
            PixelCopy.request(window, copySource, frame, ::onFrameCopied, handler)
            true
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "pixel copy unavailable", e)
            copyWindow = null
            false
        }
    }

    private fun onFrameCopied(result: Int) {
        if (inputEnded.get()) {
            frameBusy.set(false)
            return
        }
        if (result != PixelCopy.SUCCESS) {
            Log.w(TAG, "pixel copy failed: $result")
            copyWindow = null
            frameBusy.set(false)
            return
        }
        try {
            drawOverlay(frameCanvas)
        } catch (t: Throwable) {
            frameBusy.set(false)
            throw t
        }
        submitFrame.run()
    }

    private fun renderFrame() {
        frameCanvas.drawColor(Color.BLACK)
        frameCanvas.save()
        frameCanvas.scale(width / view.width.toFloat(), height / view.height.toFloat())
        view.draw(frameCanvas)
        frameCanvas.restore()
        drawOverlay(frameCanvas)
    }

    private fun drawOverlay(c: Canvas) {
        val pad = height * 0.03f

        // Judul lagu: pil gelap di kiri atas.
        if (style.showTitle) {
            val tw = titlePaint.measureText(title)
            val th = titlePaint.textSize
            rect.set(pad, pad, pad + tw + th * 1.2f, pad + th * 1.7f)
            c.drawRoundRect(rect, rect.height() / 2, rect.height() / 2, pillPaint)
            c.drawText(title, rect.left + th * 0.6f, rect.centerY() + th * 0.35f, titlePaint)
        }

        // Not yang sedang dimainkan: kotak kuning di kanan atas.
        if (style.showNote) currentNote()?.let { label ->
            val nh = notePaint.textSize
            val boxW = max(nh * 1.8f, notePaint.measureText(label) + nh)
            rect.set(width - pad - boxW, pad, width - pad, pad + nh * 1.5f)
            c.drawRoundRect(rect, nh * 0.35f, nh * 0.35f, noteBoxPaint)
            c.drawText(label, rect.centerX(), rect.centerY() + nh * 0.35f, notePaint)
        }

        if (style.showWatermark) {
            style.watermark?.takeIf { it.isNotBlank() }?.let {
                c.drawText(it, width - pad, height - pad, watermarkPaint)
            }
        }
        style.forcedWatermark?.let { drawCenterWatermark(c, it, width, height, centerWatermarkPaint) }
    }

    private fun currentNote(): String? {
        if (playStartNs == 0L) return null
        val elapsedMs = (System.nanoTime() - playStartNs) / 1_000_000
        while (tapCursor < sortedTaps.size && sortedTaps[tapCursor].timestamp <= elapsedMs) tapCursor++
        if (tapCursor == 0) return null
        return noteLabel(sortedTaps[tapCursor - 1].padIndex).ifEmpty { null }
    }

    // ─── Encode video (thread sendiri) ──────────────────────────────────────

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        var track = -1
        try {
            while (!abortDrain) {
                val index = encoder.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                    }
                    index >= 0 -> {
                        val buf = encoder.getOutputBuffer(index)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (buf != null && info.size > 0 && !isConfig && track >= 0) {
                            if (firstVideoPtsUs < 0) firstVideoPtsUs = info.presentationTimeUs
                            info.presentationTimeUs -= firstVideoPtsUs
                            lastVideoPtsUs = info.presentationTimeUs
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                        }
                        encoder.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            if (track >= 0 && !abortDrain) muxer.stop()
        } catch (t: Throwable) {
            Log.e(TAG, "video drain failed", t)
            failure = failure ?: t
        }
    }

    // ─── Suara: render offline → AAC di memori ───────────────────────────────

    private class EncodedAudio(val format: MediaFormat, val samples: List<Pair<ByteArray, MediaCodec.BufferInfo>>)

    private suspend fun encodeAudio(): EncodedAudio {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, AUDIO_CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aac.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aac.start()
        val samples = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outFormat: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        var framesQueued = 0L

        fun drain(untilEos: Boolean) {
            while (true) {
                val index = aac.dequeueOutputBuffer(info, if (untilEos) TIMEOUT_US else 0L)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) { if (untilEos) continue else return }
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { outFormat = aac.outputFormat; continue }
                if (index < 0) continue
                val buf = aac.getOutputBuffer(index)
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (buf != null && info.size > 0 && !isConfig) {
                    val bytes = ByteArray(info.size)
                    buf.position(info.offset); buf.get(bytes)
                    samples.add(bytes to MediaCodec.BufferInfo().apply {
                        set(0, info.size, info.presentationTimeUs, info.flags)
                    })
                }
                aac.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }

        fun queue(bytes: ByteBuffer?, size: Int, frames: Int, eos: Boolean) {
            while (true) {
                val index = aac.dequeueInputBuffer(TIMEOUT_US)
                if (index < 0) { drain(false); continue }
                val input = aac.getInputBuffer(index)!!
                input.clear()
                if (bytes != null) input.put(bytes.array(), 0, size)
                val ptsUs = framesQueued * 1_000_000L / AUDIO_RATE
                aac.queueInputBuffer(index, 0, size, ptsUs, if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                framesQueued += frames
                return
            }
        }

        try {
            val chunkFrames = 1024
            val byteBuf = ByteBuffer.allocate(chunkFrames * AUDIO_CHANNELS * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val durationMs = audioDurationMs ?: ((taps.maxOfOrNull { it.timestamp } ?: 0L) + 1_500L)
            // Gaung suara bisa melewati akhir gambar; video berakhir bersama gambarnya.
            val maxFrames = (lastVideoPtsUs - audioOffsetUs()) * AUDIO_RATE / 1_000_000L
            val fadeFrames = AUDIO_FADE_MS * AUDIO_RATE / 1_000L
            var framesRendered = 0L
            Mp3Renderer(context.applicationContext).renderPcm(
                setName = setName,
                taps = taps,
                micPath = micPath,
                renderTaps = renderTaps,
                resolver = RecordingExporter.resolver,
                durationMs = durationMs,
                maxPolyphony = RecordingExporter.maxPolyphony,
                music = music,
                onProgress = {}
            ) { pcm, rendered ->
                val frames = if (maxFrames > 0) min(rendered.toLong(), max(0L, maxFrames - framesRendered)).toInt() else rendered
                if (maxFrames > 0) fadeOut(pcm, frames, framesRendered, maxFrames, fadeFrames)
                framesRendered += frames
                var offset = 0
                while (offset < frames) {
                    val n = min(chunkFrames, frames - offset)
                    byteBuf.clear()
                    byteBuf.asShortBuffer().put(pcm, offset * AUDIO_CHANNELS, n * AUDIO_CHANNELS)
                    queue(byteBuf, n * AUDIO_CHANNELS * 2, n, eos = false)
                    drain(false)
                    offset += n
                }
            }
            queue(null, 0, 0, eos = true)
            drain(true)
        } finally {
            try { aac.stop() } catch (_: Throwable) { }
            aac.release()
        }
        return EncodedAudio(checkNotNull(outFormat) { "no audio format" }, samples)
    }

    /** Suara mulai saat not pertama dijadwalkan, relatif terhadap frame video pertama. */
    private fun audioOffsetUs(): Long = max(0L, playStartNs / 1_000 - firstVideoPtsUs)

    private fun fadeOut(pcm: ShortArray, frames: Int, startFrame: Long, endFrame: Long, fadeFrames: Long) {
        val fadeStart = endFrame - fadeFrames
        for (i in 0 until frames) {
            val position = startFrame + i
            if (position < fadeStart) continue
            val gain = (endFrame - position).toFloat() / fadeFrames
            for (channel in 0 until AUDIO_CHANNELS) {
                val sample = i * AUDIO_CHANNELS + channel
                pcm[sample] = (pcm[sample] * gain).toInt().toShort()
            }
        }
    }

    // ─── Gabung video + suara ────────────────────────────────────────────────

    private fun muxFinal(audio: EncodedAudio, out: File) {
        val extractor = MediaExtractor()
        val mux = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            extractor.setDataSource(tempVideo.absolutePath)
            extractor.selectTrack(0)
            val videoTrack = mux.addTrack(extractor.getTrackFormat(0))
            val audioTrack = mux.addTrack(audio.format)
            mux.start()

            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                info.set(0, size, extractor.sampleTime, extractor.sampleFlags)
                mux.writeSampleData(videoTrack, buf, info)
                extractor.advance()
            }

            val offsetUs = audioOffsetUs()
            for ((bytes, sampleInfo) in audio.samples) {
                info.set(0, bytes.size, sampleInfo.presentationTimeUs + offsetUs, sampleInfo.flags)
                mux.writeSampleData(audioTrack, ByteBuffer.wrap(bytes), info)
            }
            mux.stop()
        } finally {
            extractor.release()
            mux.release()
        }
    }

    private fun release() {
        if (!released.compareAndSet(false, true)) return
        abortDrain = true
        drainThread?.join(THREAD_EXIT_WAIT_MS)
        frameThread?.quitSafely()
        try { encoder.stop() } catch (_: Throwable) { }
        try { encoder.release() } catch (_: Throwable) { }
        // Thread frame bisa masih menunggu encoder; melepas encoder di atas yang membebaskannya.
        frameThread?.join(THREAD_EXIT_WAIT_MS)
        if (frameThread?.isAlive != true) {
            try { inputSurface.release() } catch (_: Throwable) { }
            // Salinan yang masih berjalan tetap menulis ke bitmap ini.
            if (!frameBusy.get()) frame.recycle()
        }
        if (drainThread?.isAlive != true) {
            try { muxer.release() } catch (_: Throwable) { }
        }
        tempVideo.delete()
    }

    private tailrec fun findActivity(context: Context?): Activity? = when (context) {
        is Activity -> context
        is ContextWrapper -> findActivity(context.baseContext)
        else -> null
    }
}
