package com.livetranslate.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveAudibilityGateTest {
    /** 100 ms of 16 kHz PCM whose RMS equals [amplitude] (alternating +/- samples). */
    private fun frame(amplitude: Int): ByteArray {
        val out = ByteArray(3_200)
        for (n in 0 until 1_600) {
            val v = if (n % 2 == 0) amplitude else -amplitude
            out[2 * n] = (v and 0xff).toByte()
            out[2 * n + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    @Test
    fun digitalSilenceIsNotAudible() {
        val gate = AdaptiveAudibilityGate()
        repeat(30) { assertFalse(gate.isAudible(frame(0))) }
    }

    @Test
    fun speechStartingRightAwayIsAudibleDuringWarmup() {
        val gate = AdaptiveAudibilityGate()
        repeat(5) { assertTrue(gate.isAudible(frame(2_000))) }
    }

    @Test
    fun cleanSpeechAfterQuietIsAudible() {
        val gate = AdaptiveAudibilityGate()
        repeat(15) { gate.isAudible(frame(20)) }
        assertTrue(gate.isAudible(frame(2_000)))
    }

    @Test
    fun steadyBackgroundBecomesInaudibleButSpeechOverItStaysAudible() {
        val gate = AdaptiveAudibilityGate()
        repeat(15) { gate.isAudible(frame(400)) }          // past warm-up
        assertFalse(gate.isAudible(frame(400)))            // background alone
        assertTrue(gate.isAudible(frame(2_500)))           // speech over background
        assertFalse(gate.isAudible(frame(400)))            // back to background
    }

    @Test
    fun resetForgetsTheNoiseFloor() {
        val gate = AdaptiveAudibilityGate()
        repeat(15) { gate.isAudible(frame(400)) }
        assertFalse(gate.isAudible(frame(400)))
        gate.reset()
        assertTrue(gate.isAudible(frame(400)))             // warm-up again: only minRms applies
    }

    @Test
    fun emptyFrameIsNotAudible() {
        assertFalse(AdaptiveAudibilityGate().isAudible(ByteArray(0)))
    }

    @Test
    fun backgroundNoiseNoLongerPreventsChunkingAtPauses() {
        val gate = AdaptiveAudibilityGate()
        val chunker = SpeechChunker()
        fun feed(amplitude: Int) = chunker.offer(frame(amplitude), gate.isAudible(frame(amplitude)))

        repeat(30) { feed(400) }                           // background only, past warm-up
        val chunks = mutableListOf<ByteArray>()
        repeat(15) { chunks += feed(2_500) }               // 1.5 s of speech over background
        assertTrue(chunks.isEmpty())
        repeat(5) { chunks += feed(400) }                  // pause with only background
        assertEquals(1, chunks.size)
        assertEquals(15 * 3_200, chunks[0].size)           // cut at the pause, not at the 3 s cap
    }

    @Test
    fun fixedThresholdWouldNotHaveCutThatChunk() {
        // Documents the regression this gate fixes: with background always "audible",
        // the same 2 s pattern yields no chunk at all.
        val chunker = SpeechChunker()
        val chunks = mutableListOf<ByteArray>()
        repeat(20) { chunks += chunker.offer(frame(400), audible = true) }
        assertTrue(chunks.isEmpty())
    }
}
