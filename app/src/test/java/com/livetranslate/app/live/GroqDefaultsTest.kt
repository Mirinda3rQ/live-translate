package com.livetranslate.app.live

import com.livetranslate.app.data.TranslationProvider
import org.junit.Assert.assertEquals
import org.junit.Test

class GroqDefaultsTest {
    @Test
    fun hybridPseudoModelFallsBackToQwenWhenGroqMustTranslate() {
        assertEquals("qwen/qwen3.8-27b", GroqTranslationClient.effectiveChatModel("gemini-hybrid"))
        assertEquals("qwen/qwen3.8-27b", GroqTranslationClient.effectiveChatModel(""))
    }

    @Test
    fun explicitGroqModelIsKept() {
        assertEquals("openai/gpt-oss-20b", GroqTranslationClient.effectiveChatModel("openai/gpt-oss-20b"))
    }

    @Test
    fun qwenRunsWithoutReasoningSoSubtitlesStayFast() {
        assertEquals("none", GroqTranslationClient.reasoningEffortFor("qwen/qwen3.8-27b"))
    }

    @Test
    fun freshInstallAndRetiredGlmUseTheGroqPipeline() {
        assertEquals(TranslationProvider.GROQ, TranslationProvider.fromStorage(null))
        assertEquals(TranslationProvider.GROQ, TranslationProvider.fromStorage("GLM"))
        assertEquals(TranslationProvider.GEMINI, TranslationProvider.fromStorage("GEMINI"))
    }
}
