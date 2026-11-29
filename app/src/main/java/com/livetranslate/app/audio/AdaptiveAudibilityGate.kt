package com.livetranslate.app.audio

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Decides per captured frame whether it contains "foreground" sound worth transcribing.
 *
 * A fixed loudness threshold treats background music or room noise as speech forever, so
 * [SpeechChunker] never sees a pause and falls back to its hard length cap (every chunk is
 * cut at the cap, mid-word, and every subtitle waits for the full chunk). This gate tracks the
 * noise floor as the quietest frame over the last [floorWindowSamples] and only reports a
 * frame as audible when it is clearly above that floor ([speechToFloorRatio]) and above the
 * absolute [minRms].
 *
 * - Clean audio: the floor is near zero, so behaviour equals the old fixed threshold.
 * - Steady background: the floor rises to the background level, so pauses between phrases
 *   register as silence again.
 * - The first [warmupSamples] of a session use only [minRms] because there is not yet enough
 *   history to know the floor.
 *
 * Thread-safe; frames may have any length (16 kHz mono 16-bit little-endian PCM).
 */
class AdaptiveAudibilityGate(
    private val minRms: Double = 120.0,
    private val speechToFloorRatio: Double = 2.5,
    private val floorWindowSamples: Int = 5 * 16_000,
    private val warmupSamples: Int = 16_000,
) {
    private class Frame(val rms: Double, val samples: Int)

    private val window = ArrayDeque<Frame>()
    private var windowSamples = 0

    init {
        require(minRms > 0.0) { "minRms must be positive" }
        require(speechToFloorRatio >= 1.0) { "speechToFloorRatio must be >= 1" }
        require(floorWindowSamples > 0 && warmupSamples >= 0) { "invalid window" }
    }

    @Synchronized
    fun isAudible(pcm: ByteArray): Boolean {
        val samples = pcm.size / 2
        if (samples == 0) return false
        var sumSquares = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toInt()
            sumSquares += sample.toDouble() * sample.toDouble()
            i += 2
        }
        val rms = sqrt(sumSquares / samples)

        window.addLast(Frame(rms, samples))
        windowSamples += samples
        // Keep at least floorWindowSamples of history, drop frames older than that.
        while (window.size > 1 && windowSamples - window.first().samples >= floorWindowSamples) {
            windowSamples -= window.removeFirst().samples
        }

        if (windowSamples < warmupSamples) return rms >= minRms
        val floor = window.minOf { it.rms }
        return rms >= max(minRms, floor * speechToFloorRatio)
    }

    @Synchronized
    fun reset() {
        window.clear()
        windowSamples = 0
    }
}
