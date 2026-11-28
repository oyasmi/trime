/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import java.nio.FloatBuffer

/**
 * Unified aligned emission token (HINT-1) consumed by [AcousticHintExtractor].
 */
internal data class AlignedToken(
    val id: Int,
    val peakFrame: Int,
    val protectedByHotword: Boolean,
)

/**
 * CTC greedy decoding: per-frame argmax → collapse consecutive repeats → drop blank (id=0).
 * Reads directly from [FloatBuffer] (zero-copy over ONNX Runtime direct output buffer).
 */
internal object CtcDecoder {
    fun tokensToRawText(
        ids: IntArray,
        tokens: List<String>,
    ): String {
        val sb = StringBuilder(ids.size * 2)
        for (id in ids) {
            if (id in tokens.indices) {
                sb.append(tokens[id])
            }
        }
        return sb.toString()
    }

    fun greedyTokens(
        logits: FloatBuffer,
        numFrames: Int,
        vocabSize: Int,
        nonBlankMaxima: FloatArray? = null,
    ): IntArray {
        if (numFrames <= 0 || vocabSize <= 0) return IntArray(0)
        val ids = ArrayList<Int>(numFrames)
        var previous = -1
        for (t in 0 until numFrames) {
            val rowOffset = t * vocabSize
            val id =
                if (nonBlankMaxima == null) {
                    rowArgmax(logits, rowOffset, vocabSize)
                } else {
                    rowArgmax(logits, rowOffset, vocabSize, nonBlankMaxima[t])
                }
            if (id != previous && id != 0) ids.add(id)
            previous = id
        }
        return ids.toIntArray()
    }

    data class GreedyAlignedResult(
        val ids: IntArray,
        val aligned: List<AlignedToken>,
    )

    /**
     * Greedy decode that simultaneously records each non-special token's peak non-blank frame
     * `argmax_f (x_f[id] - x_f[0])` (HINT-1).
     */
    fun greedyAlignedTokens(
        logits: FloatBuffer,
        numFrames: Int,
        vocabSize: Int,
        tokens: List<String>,
        nonBlankMaxima: FloatArray? = null,
    ): GreedyAlignedResult {
        if (numFrames <= 0 || vocabSize <= 0) {
            return GreedyAlignedResult(IntArray(0), emptyList())
        }

        val ids = ArrayList<Int>(numFrames)
        val aligned = ArrayList<AlignedToken>(numFrames)

        fun flushRun(
            id: Int,
            start: Int,
            end: Int,
        ) {
            ids.add(id)
            if (aligned.isEmpty() && id in tokens.indices && isSpecialToken(tokens[id])) {
                return
            }
            var bestFrame = start
            var bestAdv = Float.NEGATIVE_INFINITY
            for (f in start until end) {
                val baseOffset = f * vocabSize
                val adv = logits.get(baseOffset + id) - logits.get(baseOffset)
                if (adv > bestAdv) {
                    bestAdv = adv
                    bestFrame = f
                }
            }
            aligned.add(AlignedToken(id = id, peakFrame = bestFrame, protectedByHotword = false))
        }

        var previous = -1
        var runStart = 0
        for (t in 0 until numFrames) {
            val rowOffset = t * vocabSize
            val id =
                if (nonBlankMaxima == null) {
                    rowArgmax(logits, rowOffset, vocabSize)
                } else {
                    rowArgmax(logits, rowOffset, vocabSize, nonBlankMaxima[t])
                }
            if (id != previous) {
                if (previous > 0) flushRun(previous, runStart, t)
                previous = id
                runStart = t
            }
        }
        if (previous > 0) flushRun(previous, runStart, numFrames)
        return GreedyAlignedResult(ids.toIntArray(), aligned)
    }

    fun rowArgmax(
        logits: FloatBuffer,
        rowOffset: Int,
        vocabSize: Int,
    ): Int {
        var bestId = 0
        var bestVal = logits.get(rowOffset)
        for (k in 1 until vocabSize) {
            val v = logits.get(rowOffset + k)
            if (v > bestVal) {
                bestVal = v
                bestId = k
            }
        }
        return bestId
    }

    fun rowArgmax(
        logits: FloatBuffer,
        rowOffset: Int,
        vocabSize: Int,
        nonBlankMax: Float,
    ): Int {
        if (logits.get(rowOffset) >= nonBlankMax) return 0
        return rowArgmax(logits, rowOffset, vocabSize)
    }

    fun isSpecialToken(token: String): Boolean = token.startsWith("<|") && token.endsWith("|>")

    fun isExcludedToken(
        id: Int,
        token: String,
    ): Boolean = id <= 2 || token.isEmpty() || isSpecialToken(token)
}
