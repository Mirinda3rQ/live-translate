package com.livetranslate.app.data

/**
 * All user-facing settings that are safe to put in DataStore (not the API key).
 *
 * Live API auto-detects source language; the optional text test mode can pin its on-device ASR locale.
 */
data class UserSettings(
    val translationProvider: TranslationProvider = TranslationProvider.GEMINI,
    val endpoint: String = Defaults.ENDPOINT,
    val modelId: String = Defaults.MODEL_ID,
    val targetLanguageCode: String = Defaults.TARGET_LANGUAGE,
    val fontSizeSp: Float = Defaults.FONT_SIZE_SP,
    val backgroundAlpha: Float = Defaults.BACKGROUND_ALPHA,
    val bilingual: Boolean = Defaults.BILINGUAL,
    val playTranslatedAudio: Boolean = Defaults.PLAY_TRANSLATED_AUDIO,
    val translatedVolume: Float = Defaults.TRANSLATED_VOLUME,
    val overlayX: Int = Defaults.OVERLAY_X,
    val overlayY: Int = Defaults.OVERLAY_Y,
    val overlayWidthDp: Int = Defaults.OVERLAY_WIDTH_DP,
    val overlayHeightDp: Int = Defaults.OVERLAY_HEIGHT_DP,
    val audioSourceMode: AudioSourceMode = Defaults.AUDIO_SOURCE,
    val geminiFlashTestMode: Boolean = Defaults.GEMINI_FLASH_TEST_MODE,
    val geminiFlashSourceLanguage: String = Defaults.GEMINI_FLASH_SOURCE_LANGUAGE,
    val geminiFlashSystemInstructions: String = Defaults.GEMINI_FLASH_SYSTEM_INSTRUCTIONS,
    val independentAiPipelineEnabled: Boolean = false,
    val asrProvider: String = Defaults.ASR_PROVIDER,
    val textTranslationProvider: String = Defaults.TEXT_TRANSLATION_PROVIDER,
    val customBaseUrl: String = Defaults.CUSTOM_BASE_URL,
    val customAsrModel: String = Defaults.CUSTOM_ASR_MODEL,
    val customTranslationModel: String = Defaults.CUSTOM_TRANSLATION_MODEL,
    val customTranscriptionPath: String = Defaults.CUSTOM_TRANSCRIPTION_PATH,
    val customChatPath: String = Defaults.CUSTOM_CHAT_PATH,
    val asrSystemMemory: String = "",
    val asrSystemPrompt: String = "",
    val translationSystemMemory: String = "",
    val translationSystemPrompt: String = "",
) {
    /** Combined translation memory and instructions for integrated providers. */
    val effectiveTranslationPrompt: String
        get() = listOf(translationSystemMemory.trim(), translationSystemPrompt.trim())
            .filter(String::isNotBlank).joinToString("\n\n")
            .ifBlank { Defaults.DEFAULT_SYSTEM_PROMPT }

    object Defaults {
        const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        const val LEGACY_MODEL_ID = "gemini-3.5-live-translate-preview"
        const val MODEL_ID = "gemini-4-live-translate"
        const val TARGET_LANGUAGE = "th"
        const val FONT_SIZE_SP = 18f
        const val BACKGROUND_ALPHA = 0.65f
        const val BILINGUAL = false
        const val PLAY_TRANSLATED_AUDIO = false
        const val GEMINI_FLASH_TEST_MODE = false
        const val GEMINI_FLASH_SOURCE_LANGUAGE = "ja-JP"
        const val GEMINI_FLASH_SOURCE_LANGUAGE_JAPANESE = "ja-JP"
        const val GEMINI_FLASH_SOURCE_LANGUAGE_CHINESE = "zh-CN"
        const val DEFAULT_SYSTEM_PROMPT = "Translate spoken content from ANY source language into natural, accurate Thai subtitles. Detect the source language automatically; never assume it is Japanese or English. The output MUST be Thai only. Preserve the complete meaning, context, speaker intent, emotion, names, numbers, slang, profanity, vulgar expressions, and explicit adult (18+) meaning. Use natural conversational Thai and match the original tone and level of formality. Do not censor, soften, omit, summarize, euphemize, mask words with asterisks, or invent dialogue. Do not add greetings, polite endings, explanations, warnings, or commentary that are not present in the source. If speech is unclear, do not guess missing words. Return only the Thai translation."
        // Legacy preference is migrated by UserSettingsRepository into translationSystemPrompt.
        const val GEMINI_FLASH_SYSTEM_INSTRUCTIONS = DEFAULT_SYSTEM_PROMPT
        const val TRANSLATED_VOLUME = 0.8f
        const val OVERLAY_X = 24
        const val OVERLAY_Y = -1
        const val OVERLAY_WIDTH_DP = 360
        const val OVERLAY_HEIGHT_DP = 120
        const val ASR_PROVIDER = "GEMINI"
        const val TEXT_TRANSLATION_PROVIDER = "GEMINI"
        const val CUSTOM_BASE_URL = "https://api.openai.com/v1"
        const val CUSTOM_ASR_MODEL = "whisper-1"
        const val CUSTOM_TRANSLATION_MODEL = "gpt-4o-mini"
        const val CUSTOM_TRANSCRIPTION_PATH = "/audio/transcriptions"
        const val CUSTOM_CHAT_PATH = "/chat/completions"
        val AUDIO_SOURCE: AudioSourceMode = AudioSourceMode.MEDIA
    }
}
