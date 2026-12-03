package com.livetranslate.app.data

enum class TranslationProvider {
    GEMINI,
    GROQ;

    companion object {
        fun fromStorage(value: String?): TranslationProvider =
            // GLM is retired (too slow): a stored GLM choice falls back to the Groq pipeline.
            // Nothing stored yet (fresh install) also means the Groq pipeline: on-device
            // SenseVoice -> Groq Qwen translation, with Gemini as the backup.
            if (value == "GLM") GROQ else entries.firstOrNull { it.name == value } ?: GROQ
    }
}
