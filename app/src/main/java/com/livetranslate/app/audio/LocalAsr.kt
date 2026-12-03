package com.livetranslate.app.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.livetranslate.app.util.DiagnosticsLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * On-device speech-to-text with SenseVoice (sherpa-onnx; the zh/en/ja/ko/yue "CJK" model),
 * used instead of Groq Whisper while it is enabled in Settings (on by default). Input is the same 16 kHz mono 16-bit PCM chunk that
 * [SpeechChunker] already produces, so nothing upstream changes.
 *
 * - The model (~230 MB) is downloaded once from Hugging Face (with a mirror as backup) into
 *   app-private storage, with resume support, and never bundled in the APK. When the model is
 *   missing and the phone is on an unmetered network (Wi-Fi) the download starts by itself.
 * - [transcribeIfEnabled] returns null whenever it cannot do the job (off, model missing,
 *   native error) so the caller falls back to Groq Whisper instead of losing subtitles.
 * - Every call writes its timing to [DiagnosticsLog] (tag `local-asr`): look at `decode_ms`
 *   against `pcm_ms` (rtf < 1 means faster than real time).
 */
object LocalAsr {
    private const val TAG = "LocalAsr"

    private const val MODEL_REPO = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09"

    /** Tried in order; the second is a public mirror of the same repository. */
    private val MODEL_HOSTS = listOf("https://huggingface.co", "https://hf-mirror.com")
    private const val PREFS = "local_asr"
    private const val PREF_AUTO_DOWNLOAD_OFF = "auto_download_off"
    private const val MODEL_FILE = "model.int8.onnx"
    private const val TOKENS_FILE = "tokens.txt"
    private const val MODEL_DIR_NAME = "sense-voice-int8-2025-09-09"

    /** The real file is 237 MB; anything smaller than this is a truncated download. */
    private const val MIN_MODEL_BYTES = 200L * 1024 * 1024
    private const val SAMPLE_RATE = 16_000
    private const val NUM_THREADS = 4

    val SUPPORTED_LANGUAGES = listOf("auto", "ja", "en", "zh", "ko", "yue")

    sealed interface ModelState {
        object NotDownloaded : ModelState

        /** [totalBytes] is -1 while unknown. */
        data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : ModelState

        object Ready : ModelState

        data class Error(val message: String) : ModelState
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _modelState = MutableStateFlow<ModelState>(ModelState.NotDownloaded)
    val modelState: StateFlow<ModelState> = _modelState.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var enabled = false
    @Volatile private var language = "auto"
    @Volatile private var warnedNoModel = false

    private var downloadJob: Job? = null
    private val recognizerLock = Mutex()
    private var recognizer: OfflineRecognizer? = null
    private var recognizerLanguage: String? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // ------------------------------------------------------------------ setup / settings

    fun init(context: Context) {
        appContext = context.applicationContext
        refreshState()
    }

    /** True when the model files are on disk, so [transcribeIfEnabled] can run offline. */
    fun isModelReady(): Boolean = appContext?.let(::isModelOnDisk) == true

    /** Called whenever the "local transcription" settings change (and once at app start). */
    fun configure(enabled: Boolean, language: String) {
        val lang = if (language in SUPPORTED_LANGUAGES) language else "auto"
        val changed = enabled != this.enabled || lang != this.language
        val wasEnabled = this.enabled
        this.enabled = enabled
        this.language = lang
        if (!changed) return
        warnedNoModel = false
        if (enabled) {
            scope.launch { preload() }
            autoDownloadIfNeeded()
        } else if (wasEnabled) {
            scope.launch { releaseRecognizer() }
        }
    }

    // ------------------------------------------------------------------ model files

    private fun modelDir(ctx: Context) = File(ctx.filesDir, "models/$MODEL_DIR_NAME")

    private fun isModelOnDisk(ctx: Context): Boolean {
        val dir = modelDir(ctx)
        return File(dir, MODEL_FILE).length() >= MIN_MODEL_BYTES && File(dir, TOKENS_FILE).length() > 0L
    }

    /** Re-reads the disk state; ignored while a download is running. */
    fun refreshState() {
        val ctx = appContext ?: return
        if (downloadJob?.isActive == true) return
        _modelState.value = if (isModelOnDisk(ctx)) ModelState.Ready else ModelState.NotDownloaded
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun isOnUnmeteredNetwork(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    /**
     * Local transcription is on but the model is missing: fetch it without asking, but only on
     * Wi-Fi/unmetered data, and not again after the user cancelled or deleted it themselves.
     */
    private fun autoDownloadIfNeeded() {
        val ctx = appContext ?: return
        if (isModelOnDisk(ctx) || downloadJob?.isActive == true) return
        if (prefs(ctx).getBoolean(PREF_AUTO_DOWNLOAD_OFF, false)) return
        if (!isOnUnmeteredNetwork(ctx)) {
            DiagnosticsLog.add("local-asr", "model missing; waiting for Wi-Fi or a manual download")
            return
        }
        DiagnosticsLog.add("local-asr", "model missing; auto-downloading on unmetered network")
        startDownload(auto = true)
    }

    /** Starts (or resumes) the model download. Safe to call repeatedly. */
    fun startDownload(auto: Boolean = false) {
        val ctx = appContext ?: return
        if (downloadJob?.isActive == true) return
        if (!auto) prefs(ctx).edit().putBoolean(PREF_AUTO_DOWNLOAD_OFF, false).apply()
        _modelState.value = ModelState.Downloading(0L, -1L)
        downloadJob = scope.launch {
            try {
                val dir = modelDir(ctx)
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("สร้างโฟลเดอร์เก็บโมเดลไม่ได้")
                // The tiny tokens file first, then the big model (which reports progress).
                downloadFile(TOKENS_FILE, File(dir, TOKENS_FILE), reportProgress = false)
                downloadFile(MODEL_FILE, File(dir, MODEL_FILE), reportProgress = true)
                _modelState.value = ModelState.Ready
                DiagnosticsLog.add("local-asr", "model downloaded")
                if (enabled) preload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "model download failed", e)
                DiagnosticsLog.add("local-asr", "download failed: ${e.javaClass.simpleName}: ${e.message}")
                _modelState.value = ModelState.Error(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Stops a running download; the partial file is kept so the next start resumes. */
    fun cancelDownload() {
        appContext?.let { prefs(it).edit().putBoolean(PREF_AUTO_DOWNLOAD_OFF, true).apply() }
        downloadJob?.cancel()
        downloadJob = null
        refreshState()
    }

    fun deleteModel() {
        val ctx = appContext ?: return
        prefs(ctx).edit().putBoolean(PREF_AUTO_DOWNLOAD_OFF, true).apply()
        downloadJob?.cancel()
        downloadJob = null
        scope.launch {
            releaseRecognizer()
            modelDir(ctx).deleteRecursively()
            _modelState.value = ModelState.NotDownloaded
            DiagnosticsLog.add("local-asr", "model deleted")
        }
    }

    private suspend fun downloadFile(name: String, dest: File, reportProgress: Boolean) {
        // A file at its final path was only ever renamed there after a complete download.
        if (dest.isFile && dest.length() > 0L && (name != MODEL_FILE || dest.length() >= MIN_MODEL_BYTES)) return

        var lastError: IOException? = null
        for ((index, host) in MODEL_HOSTS.withIndex()) {
            try {
                downloadFileFrom(host, name, dest, reportProgress)
                return
            } catch (e: IOException) {
                lastError = e
                DiagnosticsLog.add("local-asr", "download from $host failed: ${e.message}")
                val part = File(dest.parentFile, "$name.part")
                // Bytes already arrived: keep them and let the next attempt resume from the same
                // host instead of restarting a 230 MB download on a mirror.
                if (part.isFile && part.length() > 0L) throw e
                if (index == MODEL_HOSTS.lastIndex) throw e
            }
        }
        throw lastError ?: IOException("ดาวน์โหลดไม่สำเร็จ")
    }

    private suspend fun downloadFileFrom(host: String, name: String, dest: File, reportProgress: Boolean) {
        withContext(Dispatchers.IO) {
            val part = File(dest.parentFile, "$name.part")
            var attempt = 0
            while (true) {
                val resumeFrom = if (part.isFile) part.length() else 0L
                val request = Request.Builder()
                    .url("$host/$MODEL_REPO/resolve/main/$name")
                    .header("User-Agent", "live-translate-android")
                    .apply { if (resumeFrom > 0L) header("Range", "bytes=$resumeFrom-") }
                    .build()
                val finished = httpClient.newCall(request).execute().use { response ->
                    if (response.code == 416 && attempt == 0) {
                        // The .part file is stale or already complete: start over once.
                        part.delete()
                        return@use false
                    }
                    if (!response.isSuccessful) {
                        throw IOException("ดาวน์โหลดไม่สำเร็จ (HTTP ${response.code})")
                    }
                    val body = response.body ?: throw IOException("เซิร์ฟเวอร์ไม่ส่งข้อมูลกลับมา")
                    val append = response.code == 206 && resumeFrom > 0L
                    val startAt = if (append) resumeFrom else 0L
                    val expectedTotal = body.contentLength().takeIf { it >= 0L }?.let { startAt + it } ?: -1L
                    RandomAccessFile(part, "rw").use { out ->
                        if (append) out.seek(startAt) else out.setLength(0L)
                        val buffer = ByteArray(64 * 1024)
                        var written = startAt
                        var lastReportAt = 0L
                        body.byteStream().use { input ->
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                written += n
                                ensureActive()
                                val now = SystemClock.elapsedRealtime()
                                if (reportProgress && now - lastReportAt >= 250L) {
                                    lastReportAt = now
                                    _modelState.value = ModelState.Downloading(written, expectedTotal)
                                }
                            }
                        }
                        if (expectedTotal >= 0L && written != expectedTotal) {
                            throw IOException("ดาวน์โหลดไม่ครบ ($written จาก $expectedTotal ไบต์) · กดดาวน์โหลดอีกครั้งเพื่อทำต่อ")
                        }
                    }
                    true
                }
                if (finished) break
                attempt++
            }
            if (name == MODEL_FILE && part.length() < MIN_MODEL_BYTES) {
                part.delete()
                throw IOException("ไฟล์โมเดลที่ได้เล็กผิดปกติ · ลองดาวน์โหลดใหม่")
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) throw IOException("ย้ายไฟล์โมเดลเข้าที่ไม่สำเร็จ")
        }
    }

    // ------------------------------------------------------------------ recognition

    /**
     * Transcript of one PCM chunk ("" when there is no speech), or null when local
     * transcription is off, unavailable or failed, in which case the caller uses Groq Whisper.
     */
    suspend fun transcribeIfEnabled(pcm16kMono: ByteArray): String? {
        if (!enabled) return null
        val ctx = appContext ?: return null
        if (!isModelOnDisk(ctx)) {
            if (!warnedNoModel) {
                warnedNoModel = true
                DiagnosticsLog.add("local-asr", "enabled but the model is not downloaded; using Groq Whisper")
            }
            return null
        }
        return try {
            withContext(Dispatchers.Default) {
                recognizerLock.withLock {
                    val t0 = SystemClock.elapsedRealtime()
                    val rec = ensureRecognizerLocked(ctx)
                    val t1 = SystemClock.elapsedRealtime()
                    val stream = rec.createStream()
                    val raw = try {
                        stream.acceptWaveform(pcm16leToFloat(pcm16kMono), SAMPLE_RATE)
                        rec.decode(stream)
                        rec.getResult(stream).text.trim()
                    } finally {
                        stream.release()
                    }
                    val t2 = SystemClock.elapsedRealtime()
                    // Punctuation-only output means "no speech".
                    val text = if (raw.any { it.isLetterOrDigit() }) raw else ""
                    val pcmMs = pcm16kMono.size / 32L
                    val rtf = (t2 - t1).toDouble() / pcmMs.coerceAtLeast(1L)
                    DiagnosticsLog.add(
                        "local-asr",
                        "load_ms=${t1 - t0} decode_ms=${t2 - t1} pcm_ms=$pcmMs " +
                            "rtf=${String.format(Locale.US, "%.2f", rtf)} src=\"${text.take(80)}\"",
                    )
                    text
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // Includes UnsatisfiedLinkError when the native library cannot be loaded.
            Log.e(TAG, "local transcription failed; falling back to Groq Whisper", t)
            DiagnosticsLog.add("local-asr", "failed: ${t.javaClass.simpleName}: ${t.message}; falling back to Groq Whisper")
            null
        }
    }

    /** Loads the model ahead of the first chunk so the first subtitle is not delayed. */
    private suspend fun preload() {
        val ctx = appContext ?: return
        if (!isModelOnDisk(ctx)) return
        try {
            withContext(Dispatchers.Default) {
                val started = SystemClock.elapsedRealtime()
                recognizerLock.withLock { ensureRecognizerLocked(ctx) }
                DiagnosticsLog.add("local-asr", "model loaded in ${SystemClock.elapsedRealtime() - started} ms")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "preload failed", t)
            DiagnosticsLog.add("local-asr", "model load failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Must be called with [recognizerLock] held. Rebuilds the recognizer if the language changed. */
    private fun ensureRecognizerLocked(ctx: Context): OfflineRecognizer {
        val lang = language
        val existing = recognizer
        if (existing != null && recognizerLanguage == lang) return existing
        existing?.release()
        recognizer = null
        recognizerLanguage = null

        val dir = modelDir(ctx)
        val config = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = File(dir, MODEL_FILE).absolutePath,
                    language = if (lang == "auto") "" else lang,
                    useInverseTextNormalization = true,
                ),
                tokens = File(dir, TOKENS_FILE).absolutePath,
                numThreads = NUM_THREADS,
                provider = "cpu",
                debug = false,
            ),
        )
        val created = OfflineRecognizer(assetManager = null, config = config)
        recognizer = created
        recognizerLanguage = lang
        return created
    }

    private suspend fun releaseRecognizer() {
        recognizerLock.withLock {
            recognizer?.release()
            recognizer = null
            recognizerLanguage = null
        }
    }

    private fun pcm16leToFloat(pcm: ByteArray): FloatArray {
        val count = pcm.size / 2
        val out = FloatArray(count)
        var i = 0
        for (s in 0 until count) {
            val lo = pcm[i].toInt() and 0xff
            val hi = pcm[i + 1].toInt() // sign-extended on purpose
            out[s] = ((hi shl 8) or lo).toShort() / 32768f
            i += 2
        }
        return out
    }
}
