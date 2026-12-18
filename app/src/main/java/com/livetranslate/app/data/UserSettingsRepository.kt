package com.livetranslate.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "user_settings")

class UserSettingsRepository(private val context: Context) {
    private object Keys {
        val provider = stringPreferencesKey("translation_provider")
        val endpoint = stringPreferencesKey("endpoint")
        val modelId = stringPreferencesKey("model_id")
        val targetLanguage = stringPreferencesKey("target_language")
        val fontSizeSp = floatPreferencesKey("font_size_sp")
        val backgroundAlpha = floatPreferencesKey("background_alpha")
        val bilingual = booleanPreferencesKey("bilingual")
        val playTranslatedAudio = booleanPreferencesKey("play_translated_audio")
        val translatedVolume = floatPreferencesKey("translated_volume")
        val overlayX = intPreferencesKey("overlay_x")
        val overlayY = intPreferencesKey("overlay_y")
        val overlayWidthDp = intPreferencesKey("overlay_width_dp")
        val overlayHeightDp = intPreferencesKey("overlay_height_dp")
        val audioSourceMode = stringPreferencesKey("audio_source_mode")
        val geminiFlashTestMode = booleanPreferencesKey("gemini_flash_test_mode")
        val geminiFlashSourceLanguage = stringPreferencesKey("gemini_flash_source_language")
        val geminiFlashSystemInstructions = stringPreferencesKey("gemini_flash_system_instructions")
        val customPrompt = stringPreferencesKey("custom_prompt")
        val independentAiPipelineEnabled = booleanPreferencesKey("independent_ai_pipeline_enabled")
        val asrProvider = stringPreferencesKey("asr_provider")
        val textTranslationProvider = stringPreferencesKey("text_translation_provider")
        val customBaseUrl = stringPreferencesKey("custom_base_url")
        val customAsrModel = stringPreferencesKey("custom_asr_model")
        val customTranslationModel = stringPreferencesKey("custom_translation_model")
        val customTranscriptionPath = stringPreferencesKey("custom_transcription_path")
        val customChatPath = stringPreferencesKey("custom_chat_path")
        val asrSystemMemory = stringPreferencesKey("asr_system_memory")
        val asrSystemPrompt = stringPreferencesKey("asr_system_prompt")
        val translationSystemMemory = stringPreferencesKey("translation_system_memory")
        val translationSystemPrompt = stringPreferencesKey("translation_system_prompt")
    }

    val settings: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        prefs.toSettings()
    }

    suspend fun update(transform: (UserSettings) -> UserSettings) {
        context.dataStore.edit { prefs ->
            val next = transform(prefs.toSettings())
            prefs[Keys.provider] = next.translationProvider.name
            prefs[Keys.endpoint] = next.endpoint
            prefs[Keys.modelId] = next.modelId
            prefs[Keys.targetLanguage] = next.targetLanguageCode
            prefs[Keys.fontSizeSp] = next.fontSizeSp
            prefs[Keys.backgroundAlpha] = next.backgroundAlpha
            prefs[Keys.bilingual] = next.bilingual
            prefs[Keys.playTranslatedAudio] = next.playTranslatedAudio
            prefs[Keys.translatedVolume] = next.translatedVolume
            prefs[Keys.overlayX] = next.overlayX
            prefs[Keys.overlayY] = next.overlayY
            prefs[Keys.overlayWidthDp] = next.overlayWidthDp
            prefs[Keys.overlayHeightDp] = next.overlayHeightDp
            prefs[Keys.audioSourceMode] = next.audioSourceMode.name
            prefs[Keys.geminiFlashTestMode] = next.geminiFlashTestMode
            prefs[Keys.geminiFlashSourceLanguage] = next.geminiFlashSourceLanguage
            prefs[Keys.geminiFlashSystemInstructions] = next.geminiFlashSystemInstructions
            prefs[Keys.customPrompt] = next.customPrompt
            prefs[Keys.independentAiPipelineEnabled] = next.independentAiPipelineEnabled
            prefs[Keys.asrProvider] = next.asrProvider
            prefs[Keys.textTranslationProvider] = next.textTranslationProvider
            prefs[Keys.customBaseUrl] = next.customBaseUrl
            prefs[Keys.customAsrModel] = next.customAsrModel
            prefs[Keys.customTranslationModel] = next.customTranslationModel
            prefs[Keys.customTranscriptionPath] = next.customTranscriptionPath
            prefs[Keys.customChatPath] = next.customChatPath
            prefs[Keys.asrSystemMemory] = next.asrSystemMemory
            prefs[Keys.asrSystemPrompt] = next.asrSystemPrompt
            prefs[Keys.translationSystemMemory] = next.translationSystemMemory
            prefs[Keys.translationSystemPrompt] = next.translationSystemPrompt
        }
    }

    suspend fun resetSubtitleAppearance() {
        update {
            it.copy(
                fontSizeSp = UserSettings.Defaults.FONT_SIZE_SP,
                backgroundAlpha = UserSettings.Defaults.BACKGROUND_ALPHA,
                bilingual = UserSettings.Defaults.BILINGUAL,
            )
        }
    }

    private fun Preferences.toSettings(): UserSettings = UserSettings(
        translationProvider = TranslationProvider.fromStorage(this[Keys.provider]),
        endpoint = this[Keys.endpoint] ?: UserSettings.Defaults.ENDPOINT,
        modelId = this[Keys.modelId] ?: UserSettings.Defaults.MODEL_ID,
        targetLanguageCode = SupportedLanguages.canonicalOrDefault(
            this[Keys.targetLanguage] ?: UserSettings.Defaults.TARGET_LANGUAGE,
        ),
        fontSizeSp = this[Keys.fontSizeSp] ?: UserSettings.Defaults.FONT_SIZE_SP,
        backgroundAlpha = this[Keys.backgroundAlpha] ?: UserSettings.Defaults.BACKGROUND_ALPHA,
        bilingual = this[Keys.bilingual] ?: UserSettings.Defaults.BILINGUAL,
        playTranslatedAudio = this[Keys.playTranslatedAudio]
            ?: UserSettings.Defaults.PLAY_TRANSLATED_AUDIO,
        translatedVolume = this[Keys.translatedVolume] ?: UserSettings.Defaults.TRANSLATED_VOLUME,
        overlayX = this[Keys.overlayX] ?: UserSettings.Defaults.OVERLAY_X,
        overlayY = this[Keys.overlayY] ?: UserSettings.Defaults.OVERLAY_Y,
        overlayWidthDp = this[Keys.overlayWidthDp] ?: UserSettings.Defaults.OVERLAY_WIDTH_DP,
        overlayHeightDp = this[Keys.overlayHeightDp] ?: UserSettings.Defaults.OVERLAY_HEIGHT_DP,
        audioSourceMode = AudioSourceMode.fromStorage(this[Keys.audioSourceMode]),
        geminiFlashTestMode = this[Keys.geminiFlashTestMode]
            ?: UserSettings.Defaults.GEMINI_FLASH_TEST_MODE,
        geminiFlashSourceLanguage = when (this[Keys.geminiFlashSourceLanguage]) {
            UserSettings.Defaults.GEMINI_FLASH_SOURCE_LANGUAGE_CHINESE ->
                UserSettings.Defaults.GEMINI_FLASH_SOURCE_LANGUAGE_CHINESE
            else -> UserSettings.Defaults.GEMINI_FLASH_SOURCE_LANGUAGE_JAPANESE
        },
        geminiFlashSystemInstructions = this[Keys.geminiFlashSystemInstructions]
            ?: UserSettings.Defaults.GEMINI_FLASH_SYSTEM_INSTRUCTIONS,
        customPrompt = this[Keys.customPrompt] ?: UserSettings.Defaults.CUSTOM_PROMPT,
        independentAiPipelineEnabled = this[Keys.independentAiPipelineEnabled] ?: false,
        asrProvider = this[Keys.asrProvider] ?: UserSettings.Defaults.ASR_PROVIDER,
        textTranslationProvider = this[Keys.textTranslationProvider] ?: UserSettings.Defaults.TEXT_TRANSLATION_PROVIDER,
        customBaseUrl = this[Keys.customBaseUrl] ?: UserSettings.Defaults.CUSTOM_BASE_URL,
        customAsrModel = this[Keys.customAsrModel] ?: UserSettings.Defaults.CUSTOM_ASR_MODEL,
        customTranslationModel = this[Keys.customTranslationModel] ?: UserSettings.Defaults.CUSTOM_TRANSLATION_MODEL,
        customTranscriptionPath = this[Keys.customTranscriptionPath] ?: UserSettings.Defaults.CUSTOM_TRANSCRIPTION_PATH,
        customChatPath = this[Keys.customChatPath] ?: UserSettings.Defaults.CUSTOM_CHAT_PATH,
        asrSystemMemory = this[Keys.asrSystemMemory] ?: "",
        asrSystemPrompt = this[Keys.asrSystemPrompt] ?: "",
        translationSystemMemory = this[Keys.translationSystemMemory] ?: "",
        translationSystemPrompt = this[Keys.translationSystemPrompt] ?: (this[Keys.customPrompt] ?: ""),
    )
}
