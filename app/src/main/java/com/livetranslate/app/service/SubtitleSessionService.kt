package com.livetranslate.app.service

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import com.livetranslate.app.LiveTranslateApp
import com.livetranslate.app.R
import com.livetranslate.app.audio.MicAudioCapturer
import com.livetranslate.app.audio.PcmMixer
import com.livetranslate.app.audio.SystemAudioCapturer
import com.livetranslate.app.audio.TranslatedAudioPlayer
import com.livetranslate.app.data.AudioSourceMode
import com.livetranslate.app.data.SupportedLanguages
import com.livetranslate.app.data.UserSettings
import com.livetranslate.app.data.TranslationProvider
import com.livetranslate.app.live.LiveTranslateClient
import com.livetranslate.app.live.GeminiFlashTranslationClient
import com.livetranslate.app.live.GroqRateLimitException
import com.livetranslate.app.live.GroqCredentialException
import com.livetranslate.app.live.GroqRefusalException
import com.livetranslate.app.live.GroqTranslationClient
import com.livetranslate.app.live.GroqTransientException
import com.livetranslate.app.live.CustomAiClient
import java.io.ByteArrayOutputStream
import com.livetranslate.app.overlay.SubtitleOverlayController
import com.livetranslate.app.ui.main.MainActivity
import com.livetranslate.app.util.AppStrings
import com.livetranslate.app.util.SameLanguageCaptionMode
import com.livetranslate.app.util.TranscriptBuffer
import com.livetranslate.app.util.TranscriptLineBreaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/**
 * Foreground session: audio capture (media / mic / both) + Live WS + floating overlay.
 */
class SubtitleSessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var mediaProjection: MediaProjection? = null
    private var mediaCapturer: SystemAudioCapturer? = null
    private var micCapturer: MicAudioCapturer? = null
    private var pcmMixer: PcmMixer? = null
    private var liveClient: LiveTranslateClient? = null
    private var audioPlayer: TranslatedAudioPlayer? = null
    private var overlay: SubtitleOverlayController? = null
    private var settingsJob: Job? = null
    private var eventsJob: Job? = null
    private var commandJob: Job? = null
    private var sessionJob: Job? = null
    private var reconnectJob: Job? = null
    private var flashTranslationJob: Job? = null
    private var flashAudioQueue: Channel<ByteArray>? = null
    private var flashAudioBuffer = ByteArrayOutputStream()
    private val flashAudioBufferLock = Any()
    private val speechChunker = com.livetranslate.app.audio.SpeechChunker()
    private var flashSpeechRecognizer: SpeechRecognizer? = null
    private var reconnectAttempts = 0
    private val recognitionHandler = Handler(Looper.getMainLooper())
    private val translationMutex = Mutex()
    private val flashTranslationClient = GeminiFlashTranslationClient()
    private val groqTranslationClient = GroqTranslationClient()
    private val customAiClient = CustomAiClient()
    // Open on the first failure and stay open for 2 min: for live subtitles every retry of a
    // flaky Gemini costs seconds, while Groq Chat is already fast enough on its own.
    private val geminiCircuitBreaker = com.livetranslate.app.live.ProviderCircuitBreaker(
        failureThreshold = 1,
        cooldownMs = 120_000L,
    )
    /** Last few source-language lines, sent to Gemini as translation context (hybrid mode). */
    private val recentTranscripts = ArrayDeque<String>()
    private val recentTranslations = ArrayDeque<String>()
    private var recognitionIntent: Intent? = null
    private var recognitionRestartPending = false
    /** True while restartTranslationInPlace() is rebuilding the pipeline; suppresses auto-reconnect/stop races. */
    private var restartInProgress = false

    private var currentSettings: UserSettings = UserSettings()
    private var audioSourceMode: AudioSourceMode = AudioSourceMode.MEDIA
    private var captureStarted = false
    private var stopping = false

    private var accumulatedInput = StringBuilder()
    private var accumulatedOutput = StringBuilder()
    private var fullInput = StringBuilder()
    private var fullOutput = StringBuilder()

    private var lastPreviewAtMs = 0L
    private var pendingPreviewInput: String? = null
    private var pendingPreviewOutput: String? = null
    private var previewFlushJob: Job? = null
    private val sameLanguageMode = SameLanguageCaptionMode()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        commandJob = scope.launch {
            SessionBus.commands.collect { cmd ->
                when (cmd) {
                    SessionBus.Command.Stop -> stopEverything(AppStrings.get(R.string.status_stopped))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything(AppStrings.get(R.string.status_stopped))
            }
            ACTION_START -> {
                val modeName = intent.getStringExtra(EXTRA_AUDIO_SOURCE)
                // This app session is intended for live captions from on-device media playback.
                // Never route session audio from the microphone, regardless of provider or stale settings.
                audioSourceMode = AudioSourceMode.MEDIA
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (audioSourceMode.needsMediaProjection) {
                    if (data == null || resultCode != Activity.RESULT_OK) {
                        // Must still hit startForeground before stopSelf when
                        // launched via startForegroundService (API 26+).
                        startAsForeground()
                        SessionBus.setStatus(SessionBus.Status.Error, AppStrings.get(R.string.error_projection_denied))
                        stopSelf()
                    } else {
                        startSession(resultCode, data)
                    }
                } else {
                    startSession(resultCode = null, data = null)
                }
            }
            else -> {
                // Sticky restart or unknown action: must not sit without startForeground.
                ensureForegroundNotification()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startSession(resultCode: Int?, data: Intent?) {
        // A previous session may still be alive (double-tap / callback race) —
        // tear it down synchronously first so overlays and pipelines never double.
        if (sessionJob?.isActive == true || eventsJob?.isActive == true || overlay != null) {
            stopEverything(AppStrings.get(R.string.status_restarting))
        }
        stopping = false
        reconnectAttempts = 0
        SessionBus.setStatus(SessionBus.Status.Starting, AppStrings.get(R.string.status_starting))
        SessionBus.clearExport()
        recentTranscripts.clear()
        recentTranslations.clear()
        accumulatedInput.clear()
        accumulatedOutput.clear()
        fullInput.clear()
        fullOutput.clear()
        captureStarted = false
        lastPreviewAtMs = 0L
        pendingPreviewInput = null
        pendingPreviewOutput = null
        previewFlushJob?.cancel()
        previewFlushJob = null
        sameLanguageMode.reset()
        startAsForeground()

        val app = application as LiveTranslateApp
        sessionJob = scope.launch {
            try {
                startSessionInternal(app, resultCode, data)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // e.g. SecurityException from getMediaProjection, BadTokenException
                // from addView when overlay permission was revoked mid-session.
                Log.e(TAG, "session start failed", e)
                stopEverything(e.message ?: AppStrings.get(R.string.error_session_start_failed), error = true)
            }
        }
    }

    private suspend fun startSessionInternal(
        app: LiveTranslateApp,
        resultCode: Int?,
        data: Intent?,
    ) {
        currentSettings = app.settingsRepository.settings.first()
        val selectedGroqChatModel = if (currentSettings.translationProvider == TranslationProvider.GROQ) app.apiKeyStore.getGroqChatModel() else ""
        val needsGeminiTextKey = currentSettings.translationProvider == TranslationProvider.GROQ &&
            selectedGroqChatModel == GroqTranslationClient.HYBRID_GEMINI_MODEL
        val independent = currentSettings.independentAiPipelineEnabled
        val asrProvider = currentSettings.asrProvider.uppercase()
        val textProvider = currentSettings.textTranslationProvider.uppercase()
        val independentKeysReady = !independent || (
            (when (asrProvider) { "CUSTOM" -> app.apiKeyStore.hasCustomApiKey(); "GROQ" -> app.apiKeyStore.hasGroqApiKey(); "GEMINI" -> app.apiKeyStore.hasApiKey(); else -> false }) &&
            (when (textProvider) { "CUSTOM" -> app.apiKeyStore.hasCustomApiKey(); "GROQ" -> app.apiKeyStore.hasGroqApiKey(); "GEMINI" -> app.apiKeyStore.hasApiKey(); else -> false })
        )
        val hasProviderKey = independentKeysReady && if (independent) true else when (currentSettings.translationProvider) {
            TranslationProvider.GROQ -> app.apiKeyStore.getGroqApiKey().isNotBlank() && (!needsGeminiTextKey || app.apiKeyStore.hasApiKey())
            TranslationProvider.GEMINI -> app.apiKeyStore.hasApiKey()
        }
        if (!hasProviderKey) {
            val message = if (independent) "กรุณาตรวจสอบ API Key ของ ASR และ Translation Provider ที่เลือก"
            else if (needsGeminiTextKey && !app.apiKeyStore.hasApiKey()) "เลือก Gemini แปลจากข้อความอยู่ · กรุณาเพิ่ม Gemini API Key ก่อนเริ่มแปล"
            else AppStrings.get(R.string.msg_need_api_key)
            SessionBus.setStatus(SessionBus.Status.Error, message)
            stopSelf()
            return
        }
        currentCoroutineContext().ensureActive()
        // audioSourceMode already set from Intent EXTRA in onStartCommand.

            if (audioSourceMode.needsMediaProjection) {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resultCode!!, data!!)
                if (projection == null) {
                    SessionBus.setStatus(SessionBus.Status.Error, AppStrings.get(R.string.error_no_projection))
                    stopEverything(AppStrings.get(R.string.error_no_projection), error = true)
                    return
                }
                mediaProjection = projection
                projection.registerCallback(
                    object : MediaProjection.Callback() {
                        override fun onStop() {
                            stopEverything(AppStrings.get(R.string.error_projection_revoked))
                        }
                    },
                    null,
                )
            }

            val overlayController = SubtitleOverlayController(
                this@SubtitleSessionService,
                onGeometryChanged = { x, y, w, h ->
                    ioScope.launch {
                        app.settingsRepository.update {
                            it.copy(overlayX = x, overlayY = y, overlayWidthDp = w, overlayHeightDp = h)
                        }
                    }
                },
                // The overlay is the caption surface; closing it ends the session
                // (transcripts are still kept for export via markSessionFinished).
                onSettingsChanged = { transform ->
                    val updated = transform(currentSettings)
                    currentSettings = updated
                    overlay?.updateSettings(updated)
                    ioScope.launch {
                        runCatching {
                            app.settingsRepository.update { updated }
                        }.onFailure {
                            Log.e(TAG, "Could not persist floating subtitle settings", it)
                        }
                    }
                    audioPlayer?.setVolume(updated.translatedVolume)
                    applyTranslatedAudioEnabled()
                },
                onCloseRequested = { stopEverything(AppStrings.get(R.string.status_closed_by_user)) },
                onSettingsRequested = {
                    val settingsIntent = Intent(this@SubtitleSessionService, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                    }
                    runCatching { startActivity(settingsIntent) }
                        .onFailure { Log.e(TAG, "Could not open app settings from overlay", it) }
                },
                onRestartRequested = { restartTranslationInPlace() },
                onRestartAppRequested = { restartAppFromOverlay() },
            )
            overlay = overlayController
            overlayController.show(currentSettings)

            val client = LiveTranslateClient()
            liveClient = client

            val player = if (currentSettings.translationProvider != TranslationProvider.GEMINI || currentSettings.geminiFlashTestMode) null else TranslatedAudioPlayer()
            audioPlayer = player
            applyTranslatedAudioEnabled()
            player?.setVolume(currentSettings.translatedVolume)

            eventsJob = scope.launch {
                launch {
                    client.connectionState.collect { state ->
                        when (state) {
                            is LiveTranslateClient.ConnectionState.Ready -> {
                                reconnectAttempts = 0
                                restartInProgress = false
                                SessionBus.setStatus(SessionBus.Status.Running, AppStrings.get(R.string.status_translating))
                                startCapturePipeline(client)
                            }
                            is LiveTranslateClient.ConnectionState.Failed -> {
                                handleConnectionLoss(state.message)
                            }
                            is LiveTranslateClient.ConnectionState.Closed -> {
                                handleConnectionLoss(AppStrings.get(R.string.error_disconnected))
                            }
                            else -> Unit
                        }
                    }
                }
                launch {
                    // Audio on its own droppable channel; transcripts on
                    // client.events are never dropped (SUSPEND overflow).
                    client.audioChunks.collect { event ->
                        if (sameLanguageMode.shouldPlayTranslatedAudio(currentSettings.playTranslatedAudio)) {
                            player?.playPcm(event.pcm, event.mimeType)
                        }
                    }
                }
                client.events.collect { event ->
                    when (event) {
                        is LiveTranslateClient.LiveEvent.SetupComplete -> {
                            reconnectAttempts = 0
                            restartInProgress = false
                            SessionBus.setStatus(SessionBus.Status.Running, AppStrings.get(R.string.status_translating))
                            startCapturePipeline(client)
                        }
                        is LiveTranslateClient.LiveEvent.InputTranscript -> {
                            appendTranscript(accumulatedInput, event.text)
                            appendFull(fullInput, event.text)
                            val target = currentSettings.targetLanguageCode
                            val toggled = if (event.languageCode.isNullOrBlank()) {
                                sameLanguageMode.onInputTextFallback(
                                    accumulatedInput.toString(),
                                    target,
                                    outputEmpty = accumulatedOutput.isEmpty(),
                                )
                            } else {
                                sameLanguageMode.onDetectedInputLanguage(
                                    event.languageCode,
                                    target,
                                )
                            }
                            if (toggled != null) {
                                applyCaptionMode(toggled)
                            } else {
                                publishCaptionUpdate(inputChanged = true, outputChanged = false)
                            }
                        }
                        is LiveTranslateClient.LiveEvent.OutputTranscript -> {
                            if (!com.livetranslate.app.live.TargetLanguageGuard.accepts(
                                    event.text,
                                    currentSettings.targetLanguageCode,
                                )
                            ) {
                                Log.w(TAG, "Dropped off-target-language output: ${event.text.take(60)}")
                                diag("drop", "live output not Thai: ${event.text.take(120)}")
                                return@collect
                            }
                            appendTranscript(accumulatedOutput, event.text)
                            appendFull(fullOutput, event.text)
                            publishCaptionUpdate(inputChanged = false, outputChanged = true)
                        }
                        is LiveTranslateClient.LiveEvent.AudioChunk -> Unit
                        is LiveTranslateClient.LiveEvent.GoAway -> {
                            // Connection is about to be terminated by the server
                            // (~10-minute cap) — resume on a fresh connection.
                            scheduleReconnect(AppStrings.get(R.string.status_server_goaway))
                        }
                        is LiveTranslateClient.LiveEvent.Error -> {
                            handleConnectionLoss(event.message)
                        }
                        is LiveTranslateClient.LiveEvent.Debug -> {
                            Log.d(TAG, event.message)
                        }
                    }
                }
            }

            settingsJob = scope.launch {
                app.settingsRepository.settings.collectLatest { s ->
                    val prev = currentSettings
                    currentSettings = s
                    val appearanceOrAudioChanged =
                        prev.fontSizeSp != s.fontSizeSp ||
                            prev.backgroundAlpha != s.backgroundAlpha ||
                            prev.bilingual != s.bilingual ||
                            prev.playTranslatedAudio != s.playTranslatedAudio ||
                            prev.translatedVolume != s.translatedVolume
                    if (!appearanceOrAudioChanged) return@collectLatest
                    overlay?.updateSettings(s)
                    applyTranslatedAudioEnabled()
                    player?.setVolume(s.translatedVolume)
                    if (prev.playTranslatedAudio && !s.playTranslatedAudio) {
                        Log.i(TAG, "translated audio disabled")
                    }
                }
            }

            yield()
            currentCoroutineContext().ensureActive()
            // Select credentials for the chosen provider.
            val key = if (currentSettings.independentAiPipelineEnabled) {
                when (currentSettings.asrProvider.uppercase()) {
                    "CUSTOM" -> app.apiKeyStore.getCustomApiKey()
                    "GEMINI" -> app.apiKeyStore.getApiKey()
                    else -> app.apiKeyStore.getGroqApiKey()
                }
            } else if (currentSettings.translationProvider != TranslationProvider.GEMINI) {
                app.apiKeyStore.getGroqApiKey()
            } else app.apiKeyStore.nextRotatedKey()
            if (key.isBlank()) {
                SessionBus.setStatus(SessionBus.Status.Error, AppStrings.get(R.string.msg_need_api_key))
                stopEverything(AppStrings.get(R.string.msg_need_api_key), error = true)
                return
            }
            if (currentSettings.independentAiPipelineEnabled || currentSettings.translationProvider != TranslationProvider.GEMINI) {
                startFlashAudioCapture(key)
                val statusMessage = if (currentSettings.independentAiPipelineEnabled) {
                    "${providerDisplayName(currentSettings.asrProvider)} กำลังถอดเสียง · ${providerDisplayName(currentSettings.textTranslationProvider)} กำลังแปลภาษาไทย"
                } else {
                    "Groq กำลังแปลเสียงเป็นภาษาไทย"
                }
                SessionBus.setStatus(SessionBus.Status.Running, statusMessage)
                return
            }
            if (currentSettings.geminiFlashTestMode) {
                startFlashAudioCapture(key)
                SessionBus.setStatus(
                SessionBus.Status.Running,
                if (currentSettings.translationProvider == TranslationProvider.GROQ) "Groq กำลังแปลเสียงเป็นภาษาไทย" else getString(R.string.gemini_flash_test_running),
            )
                return
            }
            client.connect(
                LiveTranslateClient.SessionConfig(
                    endpoint = currentSettings.endpoint,
                    apiKey = key,
                    modelId = currentSettings.modelId,
                    targetLanguageCode = SupportedLanguages.canonicalOrDefault(
                        currentSettings.targetLanguageCode,
                    ),
                    // Official: when input is already the target language, echo
                    // instead of staying silent so same-language audio still
                    // produces captions (e.g. Chinese video → Chinese subtitles).
                    echoTargetLanguage = true,
                    systemPrompt = currentSettings.effectiveTranslationPrompt,
                ),
            )
    }

    /** Gemini Flash consumes PCM from the selected capture source, including system Media. */
    private fun startFlashAudioCapture(apiKey: String) {
        val app = application as LiveTranslateApp
        val queue = Channel<ByteArray>(Channel.UNLIMITED)
        flashAudioQueue = queue
        // Chunks waiting in [queue]. Live subtitles that arrive many seconds late are useless,
        // so when more than MAX_PENDING_CHUNKS are waiting the oldest ones are skipped.
        val pendingChunks = java.util.concurrent.atomic.AtomicInteger(0)
        synchronized(flashAudioBufferLock) { flashAudioBuffer = ByteArrayOutputStream() }
        speechChunker.reset()
        flashTranslationJob = scope.launch {
            var consecutiveTranslationFailures = 0
            // Groq free tier hit its quota: until this time, translate with Gemini Flash
            // (only if the user saved a Gemini key). Elapsed-realtime so clock changes don't matter.
            var groqCooldownUntilMs = 0L
            var usingGeminiFallback = false
            var hybridStatusShown = false
            for (pcm in queue) {
                val waitingBehind = pendingChunks.decrementAndGet()
                if (waitingBehind >= MAX_PENDING_CHUNKS) {
                    diag("drop", "stale chunk ${pcm.size / 32} ms skipped; $waitingBehind newer chunks waiting")
                    continue
                }
                translationMutex.withLock {
                    if (!stopping) {
                        try {
                            val translated = if (currentSettings.independentAiPipelineEnabled) {
                                translateIndependentPcm(pcm, app)
                            } else if (currentSettings.translationProvider != TranslationProvider.GEMINI) {
                                val geminiKey = app.apiKeyStore.nextRotatedKey()
                                val nowMs = android.os.SystemClock.elapsedRealtime()
                                val translateWithGemini = suspend {
                                    flashTranslationClient.translateAudioToThai(
                                        pcm16kMono = pcm,
                                        systemInstructions = currentSettings.effectiveTranslationPrompt,
                                        apiKey = geminiKey,
                                    )
                                }
                                if (geminiKey.isNotBlank() && nowMs < groqCooldownUntilMs) {
                                    translateWithGemini()
                                } else {
                                    try {
                                        val groqChatModel = app.apiKeyStore.getGroqChatModel()
                                        // The selected hybrid model always means Groq Whisper -> Gemini Flash.
                                        // Never silently downgrade to Groq Chat when its required Gemini key is absent.
                                        val useHybrid =
                                            groqChatModel == GroqTranslationClient.HYBRID_GEMINI_MODEL
                                        if (useHybrid && !hybridStatusShown) {
                                            hybridStatusShown = true
                                            SessionBus.setStatus(
                                                SessionBus.Status.Running,
                                                "Groq ถอดเสียง + Gemini แปลเป็นไทย",
                                            )
                                        }
                                        val groqKeys = app.apiKeyStore.nextGroqApiKeys().ifEmpty { listOf(apiKey) }
                                        var groqResult: String? = null
                                        var lastRateLimit: GroqRateLimitException? = null
                                        var lastCredentialError: GroqCredentialException? = null
                                        for ((keyIndex, groqKey) in groqKeys.withIndex()) {
                                            try {
                                                // Both modes share translateHybrid so every Groq chunk is
                                                // translated with the last few source lines as context.
                                                groqResult = translateHybrid(
                                                    pcm = pcm,
                                                    groqKey = groqKey,
                                                    geminiKey = geminiKey,
                                                    speechModel = app.apiKeyStore.getGroqSpeechModel(),
                                                    systemPrompt = currentSettings.effectiveTranslationPrompt,
                                                    useGeminiText = useHybrid,
                                                    groqChatModel = groqChatModel,
                                                )
                                                break
                                            } catch (e: GroqRateLimitException) {
                                                // A 429 is a provider/project quota signal, not proof that this
                                                // individual key is bad. Do not rotate keys to evade shared limits.
                                                throw e
                                            } catch (e: GroqCredentialException) {
                                                lastCredentialError = e
                                                Log.w(TAG, "Groq key ${keyIndex + 1}/${groqKeys.size} rejected")
                                                if (keyIndex == groqKeys.lastIndex) throw e
                                            }
                                        }
                                        (groqResult
                                            ?: lastRateLimit?.let { throw it }
                                            ?: lastCredentialError?.let { throw it }
                                            ?: "").also {
                                            if (usingGeminiFallback) {
                                                usingGeminiFallback = false
                                                SessionBus.setStatus(
                                                    SessionBus.Status.Running,
                                                    "Groq กำลังแปลเสียงเป็นภาษาไทย",
                                                )
                                            }
                                        }
                                    } catch (e: GroqRefusalException) {
                                        // Groq refused this chunk: never show the refusal text.
                                        // Retry just this chunk on Gemini (BLOCK_NONE); otherwise skip it.
                                        Log.w(TAG, "Groq refused chunk; " + if (geminiKey.isNotBlank()) "using Gemini Flash" else "skipping")
                                        diag("fallback", "groq refused/empty (${e.message}); gemini=" + geminiKey.isNotBlank())
                                        if (geminiKey.isBlank()) "" else translateWithGemini()
                                    } catch (e: GroqCredentialException) {
                                        if (geminiKey.isBlank()) throw e
                                        groqCooldownUntilMs = nowMs + 600_000L
                                        usingGeminiFallback = true
                                        Log.w(TAG, "All configured Groq keys were rejected; using Gemini Flash")
                                        diag("fallback", "groq keys rejected: ${e.message}")
                                        SessionBus.setStatus(
                                            SessionBus.Status.Running,
                                            "Groq API Key ใช้งานไม่ได้ ใช้ Gemini สำรองชั่วคราว",
                                        )
                                        translateWithGemini()
                                    } catch (e: GroqRateLimitException) {
                                        if (geminiKey.isBlank()) throw e
                                        groqCooldownUntilMs = nowMs + e.retryAfterMs
                                        usingGeminiFallback = true
                                        Log.w(TAG, "Groq rate limited; using Gemini Flash for ${e.retryAfterMs} ms")
                                        diag("fallback", "groq rate limited ${e.retryAfterMs} ms: ${e.message}")
                                        SessionBus.setStatus(
                                            SessionBus.Status.Running,
                                            "Groq เต็มโควตา ใช้ Gemini แปลแทนชั่วคราว",
                                        )
                                        translateWithGemini()
                                    } catch (e: GroqTransientException) {
                                        if (geminiKey.isBlank()) throw e
                                        groqCooldownUntilMs = nowMs + 15_000L
                                        usingGeminiFallback = true
                                        Log.w(TAG, "Groq server unavailable; using Gemini Flash for this chunk", e)
                                        diag("fallback", "groq server error: ${e.message}")
                                        SessionBus.setStatus(
                                            SessionBus.Status.Running,
                                            "Groq ขัดข้องชั่วคราว กำลังใช้ Gemini สำรอง",
                                        )
                                        translateWithGemini()
                                    } catch (e: java.io.IOException) {
                                        if (geminiKey.isBlank()) throw e
                                        groqCooldownUntilMs = nowMs + 15_000L
                                        usingGeminiFallback = true
                                        Log.w(TAG, "Groq network error; using Gemini Flash for this chunk", e)
                                        diag("fallback", "groq network error: ${e.message}")
                                        SessionBus.setStatus(
                                            SessionBus.Status.Running,
                                            "เครือข่าย Groq มีปัญหา กำลังใช้ Gemini สำรอง",
                                        )
                                        translateWithGemini()
                                    }
                                }
                            } else {
                                flashTranslationClient.translateAudioToThai(
                                    pcm16kMono = pcm,
                                    systemInstructions = currentSettings.effectiveTranslationPrompt,
                                    apiKey = apiKey,
                                )
                            }
                            consecutiveTranslationFailures = 0
                            // Models sometimes emit "(ไม่มีการแปล)" / "(No translation)" for
                            // chunks with nothing to translate; never show that as a subtitle.
                            val subtitle = com.livetranslate.app.live.TargetLanguageGuard
                                .stripPlaceholders(translated)
                            val onTarget = com.livetranslate.app.live.TargetLanguageGuard
                                .accepts(subtitle, "th")
                            if (!onTarget) Log.w(TAG, "Dropped non-Thai subtitle: ${subtitle.take(60)}")
                            diag(
                                "result",
                                "provider=${currentSettings.translationProvider}" +
                                    (if (usingGeminiFallback) "+gemini-fallback" else "") +
                                    " shown=$onTarget th=\"${subtitle.take(120)}\"",
                            )
                            if (!stopping && subtitle.isNotBlank() && onTarget) {
                                appendTranscript(accumulatedOutput, subtitle)
                                appendFull(fullOutput, subtitle)
                                publishCaptionUpdate(inputChanged = false, outputChanged = true)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            consecutiveTranslationFailures++
                            Log.e(TAG, "Audio translation failed (consecutive=$consecutiveTranslationFailures)", t)
                            diag("error", "translation failed #$consecutiveTranslationFailures ${t.javaClass.simpleName}: ${t.message}")
                            // A failed request for one media chunk must not terminate
                            // the foreground session or dismiss the subtitle overlay.
                            // Keep capturing Media audio and retry on the next chunk.
                            SessionBus.setStatus(
                                SessionBus.Status.Running,
                                "แปลเสียงช่วงนี้ไม่สำเร็จ กำลังลองช่วงถัดไป (" + t.message.orEmpty() + ")",
                            )
                            delay(750L)
                        }
                    }
                }
            }
        }
        val onPcm: (ByteArray) -> Unit = { pcm ->
            // Cut at pauses in the speech rather than every fixed 3 s, so sentences are
            // not split mid-word before transcription.
            speechChunker.offer(pcm, hasAudibleMediaAudio(pcm)).forEach {
                diag("audio", "chunk ${it.size / 32} ms")
                pendingChunks.incrementAndGet()
                if (!queue.trySend(it).isSuccess) pendingChunks.decrementAndGet()
            }
        }
        val onError: (String) -> Unit = { message -> scope.launch { stopEverything(message, error = true) } }
        try {
            when (audioSourceMode) {
                AudioSourceMode.MEDIA -> {
                    val projection = mediaProjection ?: throw IllegalStateException(AppStrings.get(R.string.error_missing_projection))
                    val capturer = SystemAudioCapturer(ioScope); mediaCapturer = capturer
                    capturer.start(projection, onPcm, onError)
                }
                AudioSourceMode.MIC -> {
                    val capturer = MicAudioCapturer(ioScope); micCapturer = capturer
                    capturer.start(onPcm, onError)
                }
                AudioSourceMode.MEDIA_AND_MIC -> {
                    val projection = mediaProjection ?: throw IllegalStateException(AppStrings.get(R.string.error_missing_projection))
                    val mixer = PcmMixer(onPcm); pcmMixer = mixer
                    val media = SystemAudioCapturer(ioScope); mediaCapturer = media
                    media.start(projection, { mixer.offerMedia(it) }, onError)
                    val mic = MicAudioCapturer(ioScope); micCapturer = mic
                    mic.start({ mixer.offerMic(it) }, onError)
                }
            }
            captureStarted = true
            SessionBus.setStatus(SessionBus.Status.Running, getString(R.string.gemini_flash_test_running))
        } catch (e: Exception) {
            Log.e(TAG, "Flash audio capture failed", e)
            stopEverything(e.message ?: AppStrings.get(R.string.error_capture_start_failed), error = true)
        }
    }

    private fun providerDisplayName(provider: String): String = when (provider.uppercase()) {
        "GEMINI" -> "Gemini"
        "CUSTOM" -> "Custom AI"
        "GROQ" -> "Groq"
        else -> provider
    }

    /** Process one audio chunk with independently selected ASR and text translation providers. */
    private suspend fun translateIndependentPcm(pcm: ByteArray, app: LiveTranslateApp): String {
        val asr = currentSettings.asrProvider.uppercase()
        val translator = currentSettings.textTranslationProvider.uppercase()
        val transcript = when (asr) {
            "CUSTOM" -> customAiClient.transcribe(
                pcm16kMono = pcm, baseUrl = currentSettings.customBaseUrl,
                endpointPath = currentSettings.customTranscriptionPath,
                apiKey = app.apiKeyStore.getCustomApiKey(), model = currentSettings.customAsrModel,
                systemMemory = currentSettings.asrSystemMemory, systemPrompt = currentSettings.asrSystemPrompt,
            )
            "GROQ" -> groqTranslationClient.transcribePcm(
                pcm16kMono = pcm, apiKey = app.apiKeyStore.getGroqApiKey(),
                speechModel = app.apiKeyStore.getGroqSpeechModel(),
                prompt = listOf(currentSettings.asrSystemMemory, currentSettings.asrSystemPrompt)
                    .filter(String::isNotBlank).joinToString("\n\n"),
            )
            "GEMINI" -> flashTranslationClient.transcribeAudio(
                pcm16kMono = pcm,
                apiKey = app.apiKeyStore.getApiKey(),
                systemInstructions = listOf(
                    "Transcribe the spoken audio verbatim in its original language. Do not translate, summarize, censor, or add commentary. Return only the recognized speech.",
                    currentSettings.asrSystemMemory,
                    currentSettings.asrSystemPrompt,
                ).filter(String::isNotBlank).joinToString("\n\n"),
            )
            else -> throw IllegalStateException("ASR Provider ไม่รองรับ: " + asr)
        }.trim()
        if (transcript.isBlank()) return ""
        appendTranscript(accumulatedInput, transcript)
        appendFull(fullInput, transcript)
        val context = recentTranscripts.toList().mapIndexed { index, source ->
            val thai = recentTranslations.getOrNull(index).orEmpty()
            if (thai.isBlank()) source else source + " => " + thai
        }
        val translationInstructions = listOf(currentSettings.translationSystemMemory, currentSettings.translationSystemPrompt)
            .filter(String::isNotBlank).joinToString("\n\n").ifBlank { currentSettings.effectiveTranslationPrompt }
        val translated = when (translator) {
            "CUSTOM" -> customAiClient.translate(
                transcript = transcript, baseUrl = currentSettings.customBaseUrl,
                endpointPath = currentSettings.customChatPath, apiKey = app.apiKeyStore.getCustomApiKey(),
                model = currentSettings.customTranslationModel,
                systemMemory = currentSettings.translationSystemMemory,
                systemPrompt = currentSettings.translationSystemPrompt, previousLines = context,
            )
            "GROQ" -> groqTranslationClient.translateTranscriptToThai(
                transcript = transcript, apiKey = app.apiKeyStore.getGroqApiKey(),
                chatModel = app.apiKeyStore.getGroqChatModel(), previousLines = context,
                systemPrompt = translationInstructions,
            )
            "GEMINI" -> flashTranslationClient.translateTranscriptToThai(
                transcript, context, app.apiKeyStore.getApiKey(), translationInstructions,
            )
            else -> throw IllegalStateException("Translation Provider ไม่รองรับ: " + translator)
        }
        recentTranscripts.addLast(transcript)
        recentTranslations.addLast(translated)
        while (recentTranscripts.size > HYBRID_CONTEXT_LINES) recentTranscripts.removeFirst()
        while (recentTranslations.size > HYBRID_CONTEXT_LINES) recentTranslations.removeFirst()
        publishCaptionUpdate(inputChanged = true, outputChanged = false)
        return translated
    }
    /**
     * Hybrid mode: Groq Whisper transcribes each media chunk, then text translation
     * follows the configured provider priority. Gemini Flash is the first
     * independent fallback and Groq Chat is the final fallback. The audio capture,
     * MediaProjection token, and overlay are never restarted by translation failover.
     * Always called under [translationMutex], so [recentTranscripts] needs no extra locking.
     */
    private suspend fun translateHybrid(
        pcm: ByteArray,
        groqKey: String,
        geminiKey: String,
        speechModel: String,
        systemPrompt: String,
        useGeminiText: Boolean = true,
        groqChatModel: String = GroqTranslationClient.DEFAULT_CHAT_MODEL,
    ): String {
        if (useGeminiText && geminiKey.isBlank()) {
            throw IllegalStateException("Gemini API Key is required for the selected Gemini hybrid translation model")
        }
        val pipelineStartedAt = android.os.SystemClock.elapsedRealtime()
        val whisperStartedAt = pipelineStartedAt
        val transcript = groqTranslationClient.transcribePcm(pcm, groqKey, speechModel)
        val whisperElapsedMs = android.os.SystemClock.elapsedRealtime() - whisperStartedAt
        diag("latency", "stage=whisper ms=$whisperElapsedMs pcm_ms=${pcm.size / 32}")
        if (transcript.isBlank()) {
            diag("latency", "stage=hybrid-empty total_ms=${android.os.SystemClock.elapsedRealtime() - pipelineStartedAt}")
            return ""
        }
        val context = recentTranscripts.toList().mapIndexed { i, src ->
            val th = recentTranslations.getOrNull(i).orEmpty()
            if (th.isBlank()) src else "$src => $th"
        }

        suspend fun translateWithGroqFallback(): String =
            groqTranslationClient.translateTranscriptToThai(
                transcript = transcript,
                apiKey = groqKey,
                chatModel = groqChatModel,
                previousLines = context,
                systemPrompt = systemPrompt,
            )

        suspend fun translateWithGeminiFallback(): String {
            if (geminiKey.isBlank()) {
                diag("fallback", "gemini key missing; using groq chat")
                return translateWithGroqFallback()
            }
            if (!geminiCircuitBreaker.allowRequest()) {
                val seconds = (geminiCircuitBreaker.remainingCooldownMs() + 999L) / 1_000L
                diag("circuit", "gemini open; retry in ${seconds}s; using groq chat")
                return translateWithGroqFallback()
            }
            return try {
                SessionBus.setStatus(
                    SessionBus.Status.Running,
                    "กำลังใช้ Gemini สำรองเพื่อแปลเป็นไทย",
                )
                val result = flashTranslationClient.translateTranscriptToThai(
                    transcript, context, geminiKey, systemPrompt,
                )
                if (result.isBlank()) throw IllegalStateException("Gemini returned an empty translation")
                geminiCircuitBreaker.recordSuccess()
                diag("provider", "translation=gemini-fallback")
                result
            } catch (e: CancellationException) {
                throw e
            } catch (geminiError: Exception) {
                geminiCircuitBreaker.recordFailure()
                Log.w(TAG, "Gemini fallback failed; trying Groq Chat: ${geminiError.message}")
                diag("fallback", "gemini failed; trying groq chat: ${geminiError.message}")
                SessionBus.setStatus(
                    SessionBus.Status.Running,
                    "Gemini ใช้งานไม่ได้ · กำลังใช้ Groq Chat สำรอง",
                )
                translateWithGroqFallback()
            }
        }

        val translated = if (!useGeminiText) {
            translateWithGroqFallback()
        } else {
            if (!geminiCircuitBreaker.allowRequest()) {
                val seconds = (geminiCircuitBreaker.remainingCooldownMs() + 999L) / 1_000L
                diag("circuit", "gemini open; retry in ${seconds}s; using groq chat")
                translateWithGroqFallback()
            } else {
                try {
                    val result = flashTranslationClient.translateTranscriptToThai(
                        transcript, context, geminiKey, systemPrompt,
                    )
                    if (result.isBlank()) throw IllegalStateException("Gemini returned an empty translation")
                    geminiCircuitBreaker.recordSuccess()
                    result
                } catch (e: CancellationException) {
                    throw e
                } catch (geminiError: Exception) {
                    geminiCircuitBreaker.recordFailure()
                    Log.w(TAG, "Gemini text failed; falling back to Groq Chat: ${geminiError.message}")
                    diag("fallback", "gemini failed; using groq chat: ${geminiError.message}")
                    translateWithGroqFallback()
                }
            }
        }

        diag("hybrid", "src=\"${transcript.take(120)}\" th=\"${translated.take(120)}\" via=" +
            when {
                useGeminiText -> "gemini-text"
                else -> "groq-chat"
            })
        recentTranscripts.addLast(transcript)
        recentTranslations.addLast(translated)
        while (recentTranscripts.size > HYBRID_CONTEXT_LINES) recentTranscripts.removeFirst()
        while (recentTranslations.size > HYBRID_CONTEXT_LINES) recentTranslations.removeFirst()
        // Show the source line too (visible when bilingual captions are on).
        appendTranscript(accumulatedInput, transcript)
        appendFull(fullInput, transcript)
        publishCaptionUpdate(inputChanged = true, outputChanged = false)
        return translated
    }

    private fun startJapaneseSpeechRecognition(apiKey: String) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            val sourceLocale = when (currentSettings.geminiFlashSourceLanguage) {
                UserSettings.Defaults.GEMINI_FLASH_SOURCE_LANGUAGE_CHINESE -> CHINESE_LOCALE
                else -> JAPANESE_LOCALE
            }
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, sourceLocale)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, sourceLocale)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        recognitionIntent = intent
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        flashSpeechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotBlank()) {
                    flashTranslationJob = scope.launch {
                        translationMutex.withLock {
                            if (stopping) return@withLock
                            appendTranscript(accumulatedInput, text)
                            appendFull(fullInput, text)
                            publishCaptionUpdate(inputChanged = true, outputChanged = false)
                            try {
                                val translated = flashTranslationClient.translateJapaneseToThai(
                                    transcript = text,
                                    systemInstructions = currentSettings.effectiveTranslationPrompt,
                                    apiKey = apiKey,
                                )
                                if (stopping) return@withLock
                                appendTranscript(accumulatedOutput, translated)
                                appendFull(fullOutput, translated)
                                publishCaptionUpdate(inputChanged = false, outputChanged = true)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                Log.e(TAG, "Gemini Flash text translation failed", t)
                                val message = getString(
                                    R.string.gemini_flash_translation_failed,
                                    t.message.orEmpty(),
                                )
                                stopEverything(message, error = true)
                            }
                        }
                    }
                }
                restartJapaneseRecognition(RECOGNITION_RESTART_DELAY_MS)
            }

            override fun onError(error: Int) {
                if (stopping) return
                if (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                ) {
                    val languageLabel = when (currentSettings.geminiFlashSourceLanguage) {
                        UserSettings.Defaults.GEMINI_FLASH_SOURCE_LANGUAGE_CHINESE ->
                            getString(R.string.gemini_flash_source_chinese)
                        else -> getString(R.string.gemini_flash_source_japanese)
                    }
                    val message = getString(R.string.gemini_flash_language_unavailable, languageLabel)
                    SessionBus.setStatus(SessionBus.Status.Error, message)
                    stopEverything(message, error = true)
                    return
                }
                if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                    error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                ) {
                    restartJapaneseRecognition(RECOGNITION_RESTART_DELAY_MS)
                } else {
                    val languageLabel = when (currentSettings.geminiFlashSourceLanguage) {
                        UserSettings.Defaults.GEMINI_FLASH_SOURCE_LANGUAGE_CHINESE ->
                            getString(R.string.gemini_flash_source_chinese)
                        else -> getString(R.string.gemini_flash_source_japanese)
                    }
                    val message = getString(R.string.gemini_flash_recognition_failed, languageLabel, error)
                    SessionBus.setStatus(SessionBus.Status.Error, message)
                    stopEverything(message, error = true)
                }
            }
        })
        recognizer.startListening(intent)
    }

    private fun restartJapaneseRecognition(delayMs: Long) {
        if (stopping || recognitionRestartPending) return
        recognitionRestartPending = true
        recognitionHandler.postDelayed({
            recognitionRestartPending = false
            val recognizer = flashSpeechRecognizer
            val intent = recognitionIntent
            if (!stopping && recognizer != null && intent != null) {
                runCatching { recognizer.startListening(intent) }
                    .onFailure { Log.e(TAG, "Could not restart on-device recognition", it) }
            }
        }, delayMs)
    }

    private fun releaseJapaneseSpeechRecognition() {
        recognitionHandler.removeCallbacksAndMessages(null)
        recognitionRestartPending = false
        recognitionIntent = null
        runCatching { flashSpeechRecognizer?.destroy() }
        flashSpeechRecognizer = null
        flashAudioQueue?.close()
        flashAudioQueue = null
        flashTranslationJob?.cancel()
        flashTranslationJob = null
    }

    /**
     * Connection died or the server announced it will die. If the session is
     * resumable and retries remain, reconnect transparently; otherwise stop.
     */
    private fun handleConnectionLoss(message: String) {
        if (stopping || restartInProgress) return
        val client = liveClient
        // Close 1008 "session not found": the saved resumption handle is stale, so
        // retrying with it can never succeed. Drop it and start a fresh session.
        val staleSession = message.contains("session not found", ignoreCase = true)
        if (staleSession) client?.clearResumptionHandle()
        if (client == null || (client.lastResumptionHandle == null && !staleSession) ||
            reconnectAttempts >= MAX_RECONNECTS
        ) {
            stopEverything(message, error = true)
            return
        }
        scheduleReconnect(message, allowFreshSession = staleSession)
    }

    /**
     * Reconnect with the last resumption handle. The capture pipeline keeps
     * running — sendPcm16le silently drops frames until setupComplete, so no
     * special buffering is needed for a short reconnect window.
     */
    private fun scheduleReconnect(reason: String, allowFreshSession: Boolean = false) {
        if (stopping || restartInProgress) return
        // Failed state and Error event can both report the same loss —
        // dedupe while a reconnect is already scheduled.
        if (reconnectJob?.isActive == true) return
        val client = liveClient ?: return
        val handle = client.lastResumptionHandle
        if (handle == null && !allowFreshSession) {
            stopEverything(reason, error = true)
            return
        }
        reconnectAttempts++
        val attempt = reconnectAttempts
        Log.w(TAG, "reconnect #$attempt after: $reason")
        diag("live", "reconnect #$attempt fresh=${handle == null} after: $reason")
        SessionBus.setStatus(
            SessionBus.Status.Starting,
            AppStrings.get(R.string.status_reconnecting, reason, attempt, MAX_RECONNECTS),
        )
        reconnectJob = scope.launch {
            delay(RECONNECT_BASE_DELAY_MS * attempt)
            if (stopping) return@launch
            val live = liveClient ?: return@launch
            val app = application as LiveTranslateApp
            val key = app.apiKeyStore.nextRotatedKey()
            if (key.isBlank()) {
                stopEverything(AppStrings.get(R.string.msg_need_api_key), error = true)
                return@launch
            }
            live.connect(
                LiveTranslateClient.SessionConfig(
                    endpoint = currentSettings.endpoint,
                    apiKey = key,
                    modelId = currentSettings.modelId,
                    targetLanguageCode = SupportedLanguages.canonicalOrDefault(
                        currentSettings.targetLanguageCode,
                    ),
                    echoTargetLanguage = true,
                    resumptionHandle = handle,
                    systemPrompt = currentSettings.effectiveTranslationPrompt,
                ),
            )
        }
    }

    private fun startCapturePipeline(client: LiveTranslateClient) {
        if (captureStarted) return
        captureStarted = true
        // Capture threads die on IO — marshal the teardown back to main.
        val onCaptureError: (String) -> Unit = { msg ->
            scope.launch { stopEverything(msg, error = true) }
        }
        try {
            when (audioSourceMode) {
                AudioSourceMode.MEDIA -> {
                    val projection = mediaProjection
                        ?: throw IllegalStateException(AppStrings.get(R.string.error_missing_projection))
                    val cap = SystemAudioCapturer(ioScope)
                    mediaCapturer = cap
                    cap.start(projection, { pcm -> if (hasAudibleMediaAudio(pcm)) client.sendPcm16le(pcm, 16_000) }, onCaptureError)
                }
                AudioSourceMode.MIC -> {
                    val mic = MicAudioCapturer(ioScope)
                    micCapturer = mic
                    mic.start({ pcm -> if (hasAudibleMediaAudio(pcm)) client.sendPcm16le(pcm, 16_000) }, onCaptureError)
                }
                AudioSourceMode.MEDIA_AND_MIC -> {
                    val projection = mediaProjection
                        ?: throw IllegalStateException(AppStrings.get(R.string.error_missing_projection))
              val mixer = PcmMixer { mixed -> if (hasAudibleMediaAudio(mixed)) client.sendPcm16le(mixed, 16_000) }
                    pcmMixer = mixer
                    val media = SystemAudioCapturer(ioScope)
                    mediaCapturer = media
                    media.start(projection, { pcm -> mixer.offerMedia(pcm) }, onCaptureError)
                    val mic = MicAudioCapturer(ioScope)
                    micCapturer = mic
                    mic.start({ pcm -> mixer.offerMic(pcm) }, onCaptureError)
                }
            }
            SessionBus.setStatus(SessionBus.Status.Running, AppStrings.get(R.string.status_waiting_audio))
        } catch (e: Exception) {
            Log.e(TAG, "capture start failed", e)
            SessionBus.setStatus(SessionBus.Status.Error, e.message ?: AppStrings.get(R.string.error_capture_start_failed))
            stopEverything(e.message ?: AppStrings.get(R.string.error_capture_start_failed))
        }
    }

    /**
     * Collapse or restore the overlay when source language equals the target.
     * When collapsed, the input transcript is shown as the single caption line
     * and echoed translation audio is muted so it does not double the source.
     */
    private fun applyCaptionMode(enabled: Boolean) {
        overlay?.setSameLanguageMode(enabled)
        applyTranslatedAudioEnabled()
        publishCaptionUpdate(inputChanged = true, outputChanged = true)
    }

    /**
     * Play translation audio only when the user asked for it *and* the source
     * is a different language. Same-language sessions still request echo from
     * the API (needed for captions) but drop the parroted PCM locally.
     */
    private fun applyTranslatedAudioEnabled() {
        audioPlayer?.setEnabled(
            sameLanguageMode.shouldPlayTranslatedAudio(currentSettings.playTranslatedAudio),
        )
    }

    private fun publishCaptionUpdate(inputChanged: Boolean, outputChanged: Boolean) {
        val inDisplay = TranscriptLineBreaker.format(accumulatedInput.toString())
        val outDisplay = TranscriptLineBreaker.format(accumulatedOutput.toString())
        if (sameLanguageMode.enabled) {
            val line = inDisplay.ifBlank { outDisplay }
            overlay?.updateTranscripts(input = "", output = line)
            publishPreview(input = "", output = line)
        } else {
            overlay?.updateTranscripts(
                input = if (inputChanged) inDisplay else null,
                output = if (outputChanged) outDisplay else null,
            )
            publishPreview(
                input = if (inputChanged) inDisplay else null,
                output = if (outputChanged) outDisplay else null,
            )
        }
    }

    /** Reject near-silent PCM before any provider sees it; input is signed 16-bit mono PCM. */
    private fun diag(tag: String, message: String) =
        com.livetranslate.app.util.DiagnosticsLog.add(tag, message)

    private fun hasAudibleMediaAudio(pcm: ByteArray): Boolean {
        if (pcm.size < 2) return false
        var sumSquares = 0.0
        var peak = 0
        var samples = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toInt()
            val magnitude = kotlin.math.abs(sample)
            if (magnitude > peak) peak = magnitude
            sumSquares += sample.toDouble() * sample.toDouble()
            samples++
            i += 2
        }
        if (samples == 0) return false
        val rms = kotlin.math.sqrt(sumSquares / samples)
        return rms >= 120.0 || peak >= 450
    }

    private fun appendTranscript(buffer: StringBuilder, chunk: String) {
        TranscriptBuffer.append(buffer, chunk, maxChars = 800)
    }

    private fun appendFull(buffer: StringBuilder, chunk: String) {
        TranscriptBuffer.append(buffer, chunk, maxChars = 200_000)
    }

    private fun publishPreview(input: String? = null, output: String? = null) {
        if (input != null) pendingPreviewInput = input
        if (output != null) pendingPreviewOutput = output
        val now = System.currentTimeMillis()
        val wait = PREVIEW_THROTTLE_MS - (now - lastPreviewAtMs)
        if (wait <= 0L) {
            flushPreview()
            return
        }
        if (previewFlushJob?.isActive == true) return
        previewFlushJob = scope.launch {
            delay(wait)
            flushPreview()
        }
    }

    private fun flushPreview() {
        previewFlushJob?.cancel()
        previewFlushJob = null
        if (pendingPreviewInput == null && pendingPreviewOutput == null) return
        lastPreviewAtMs = System.currentTimeMillis()
        SessionBus.setPreview(input = pendingPreviewInput, output = pendingPreviewOutput)
        pendingPreviewInput = null
        pendingPreviewOutput = null
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, SubtitleSessionService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, LiveTranslateApp.CHANNEL_SUBTITLE)
            .setContentTitle(getString(R.string.notification_subtitle_running))
            .setContentText(getString(R.string.notification_subtitle_text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openPi)
            .addAction(0, getString(R.string.action_stop), stopPi)
            .setOngoing(true)
            .build()
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (audioSourceMode) {
                AudioSourceMode.MEDIA ->
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                AudioSourceMode.MIC ->
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                AudioSourceMode.MEDIA_AND_MIC ->
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        } else {
            0
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && fgsType != 0) {
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Used when the process is restarted with a null intent so we still hit startForeground. */
    private fun ensureForegroundNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Restart translation without ending the session. Keeps the MediaProjection
     * grant, the overlay and the foreground notification; drops queued audio and
     * in-flight requests, clears the on-screen captions (the full transcript is
     * kept for export) and starts capture + translation again.
     *
     * If the platform refuses to re-open capture on the existing grant, the
     * normal error path ends the session; long-press ↻ then does a full relaunch.
     */
    private fun restartTranslationInPlace() {
        if (stopping || restartInProgress) return
        restartInProgress = true
        SessionBus.setStatus(SessionBus.Status.Starting, AppStrings.get(R.string.status_restarting))

        // 1) Stop feeding audio, cancel queued / in-flight Groq or Flash requests.
        mediaCapturer?.stop(); mediaCapturer = null
        micCapturer?.stop(); micCapturer = null
        pcmMixer?.close(); pcmMixer = null
        releaseJapaneseSpeechRecognition() // also closes flashAudioQueue and cancels flashTranslationJob
        synchronized(flashAudioBufferLock) { flashAudioBuffer = ByteArrayOutputStream() }
        speechChunker.reset()
        reconnectJob?.cancel(); reconnectJob = null
        reconnectAttempts = 0
        captureStarted = false

        // 2) Clear what is on screen (fullInput/fullOutput stay for the export).
        previewFlushJob?.cancel(); previewFlushJob = null
        pendingPreviewInput = null
        pendingPreviewOutput = null
        recentTranscripts.clear()
        recentTranslations.clear()
        accumulatedInput.clear()
        accumulatedOutput.clear()
        sameLanguageMode.reset()
        overlay?.setSameLanguageMode(false)
        publishCaptionUpdate(inputChanged = true, outputChanged = true)

        // 3) Rebuild the pipeline after a short pause so AudioRecord is released.
        val app = application as LiveTranslateApp
        scope.launch {
            delay(300L)
            if (stopping) return@launch
            val independent = currentSettings.independentAiPipelineEnabled
            val groqPipeline = !independent && currentSettings.translationProvider != TranslationProvider.GEMINI
            val key = if (independent) {
                when (currentSettings.asrProvider.uppercase()) {
                    "CUSTOM" -> app.apiKeyStore.getCustomApiKey()
                    "GEMINI" -> app.apiKeyStore.getApiKey()
                    else -> app.apiKeyStore.getGroqApiKey()
                }
            } else if (groqPipeline) app.apiKeyStore.getGroqApiKey() else app.apiKeyStore.nextRotatedKey()
            if (key.isBlank()) {
                stopEverything(AppStrings.get(R.string.msg_need_api_key), error = true)
                return@launch
            }
            if (independent || groqPipeline || currentSettings.geminiFlashTestMode) {
                startFlashAudioCapture(key)
                if (!stopping) {
                    val statusMessage = if (independent) {
                        "${providerDisplayName(currentSettings.asrProvider)} กำลังถอดเสียง · ${providerDisplayName(currentSettings.textTranslationProvider)} กำลังแปลภาษาไทย"
                    } else if (groqPipeline) {
                        "Groq กำลังแปลเสียงเป็นภาษาไทย"
                    } else {
                        getString(R.string.gemini_flash_test_running)
                    }
                    SessionBus.setStatus(SessionBus.Status.Running, statusMessage)
                }
                restartInProgress = false
            } else {
                // Gemini Live: open a fresh connection (no resumption handle). The
                // Ready / SetupComplete handlers restart capture and clear the flag.
                val live = liveClient
                if (live == null) {
                    stopEverything(AppStrings.get(R.string.error_disconnected), error = true)
                    return@launch
                }
                live.connect(
                    LiveTranslateClient.SessionConfig(
                        endpoint = currentSettings.endpoint,
                        apiKey = key,
                        modelId = currentSettings.modelId,
                        targetLanguageCode = SupportedLanguages.canonicalOrDefault(
                            currentSettings.targetLanguageCode,
                        ),
                        echoTargetLanguage = true,
                        systemPrompt = currentSettings.effectiveTranslationPrompt,
                    ),
                )
                // Safety net: never leave auto-reconnect suppressed if setup never completes.
                delay(10_000L)
                restartInProgress = false
            }
        }
    }

    /**
     * Relaunch the main app after ending the active media-capture session.
     * The overlay is a user-tapped surface, so this action is initiated directly
     * from an explicit user interaction rather than a background timer.
     */
    private fun restartAppFromOverlay() {
        // MediaProjection grants are one-session tokens. End the current
        // capture first, then immediately launch the activity to request a
        // fresh system-capture grant. Do not delay startActivity: on newer
        // Android versions a delayed launch from a foreground service can
        // lose the user-initiated activity-launch allowance.
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            putExtra(MainActivity.EXTRA_AUTO_START, true)
        }
        // Launch while this service is still foreground and the overlay tap
        // is still a fresh user interaction. The activity's auto-start flow
        // runs after this callback returns, by which time teardown is complete.
        val launched = runCatching { startActivity(launchIntent) }
            .onFailure {
                Log.e(TAG, "Could not relaunch app for automatic restart", it)
                SessionBus.setStatus(
                    SessionBus.Status.Error,
                    AppStrings.get(R.string.status_restarting),
                )
            }.isSuccess
        stopEverything(AppStrings.get(R.string.status_restarting))
        if (!launched) {
            SessionBus.setStatus(
                SessionBus.Status.Error,
                AppStrings.get(R.string.status_restarting),
            )
        }
    }

    private fun stopEverything(message: String, error: Boolean = false) {
        if (stopping) return
        stopping = true
        restartInProgress = false
        releaseJapaneseSpeechRecognition()
        sessionJob?.cancel()
        sessionJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = 0
        flushPreview()
        val inFull = fullInput.toString()
        val rawOut = fullOutput.toString()
        val outFull = when {
            rawOut.isNotBlank() -> rawOut
            sameLanguageMode.enabled -> inFull
            else -> rawOut
        }
        if (inFull.isNotBlank() || outFull.isNotBlank()) {
            SessionBus.markSessionFinished(inFull, outFull, message)
        }
        if (error) {
            SessionBus.setStatus(SessionBus.Status.Error, message)
        } else if (inFull.isBlank() && outFull.isBlank()) {
            SessionBus.setStatus(SessionBus.Status.Stopped, message)
        }
        mediaCapturer?.stop()
        mediaCapturer = null
        micCapturer?.stop()
        micCapturer = null
        pcmMixer?.close()
        pcmMixer = null
        liveClient?.close()
        liveClient?.destroy()
        liveClient = null
        audioPlayer?.release()
        audioPlayer = null
        overlay?.hide()
        overlay = null
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        settingsJob?.cancel()
        eventsJob?.cancel()
        captureStarted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseJapaneseSpeechRecognition()
        mediaCapturer?.stop()
        micCapturer?.stop()
        pcmMixer?.close()
        liveClient?.destroy()
        audioPlayer?.release()
        overlay?.hide()
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        scope.cancel()
        ioScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SubtitleSessionService"
        private const val NOTIFICATION_ID = 42
        private const val PREVIEW_THROTTLE_MS = 200L
        private const val MAX_RECONNECTS = 6
        private const val RECONNECT_BASE_DELAY_MS = 1_500L
        private const val RECOGNITION_RESTART_DELAY_MS = 350L
        private const val HYBRID_CONTEXT_LINES = 5
        private const val MAX_PENDING_CHUNKS = 2
        private const val JAPANESE_LOCALE = "ja-JP"
        private const val CHINESE_LOCALE = "zh-CN"
        const val ACTION_START = "com.livetranslate.app.action.START_SUBTITLE"
        const val ACTION_STOP = "com.livetranslate.app.action.STOP_SUBTITLE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_AUDIO_SOURCE = "audio_source"

        fun start(
            context: Context,
            audioSource: AudioSourceMode,
            resultCode: Int? = null,
            data: Intent? = null,
        ) {
            val intent = Intent(context, SubtitleSessionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUDIO_SOURCE, audioSource.name)
                if (resultCode != null && data != null) {
                    putExtra(EXTRA_RESULT_CODE, resultCode)
                    putExtra(EXTRA_RESULT_DATA, data)
                }
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, SubtitleSessionService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
