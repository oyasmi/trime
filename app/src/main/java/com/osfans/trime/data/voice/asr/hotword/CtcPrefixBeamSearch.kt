/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr.hotword

import com.osfans.trime.data.voice.asr.CtcDecoder
import com.osfans.trime.data.voice.vocab.VoiceVocabularyBias
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.nextDown

/**
 * CTC prefix beam search with Aho-Corasick hotword biasing (VOC-5) and zero-hit greedy fallback
 * (commit `e49f6f5` in voice-typer). Reads directly from [FloatBuffer] without copying.
 */
internal object CtcPrefixBeamSearch {
    data class Parameters(
        val perTokenBias: Double,
        val acousticGate: Double,
        val beamWidth: Int = 8,
        val topK: Int = 10,
        val maxScoredDepth: Int = 4,
    ) {
        companion object {
            fun preset(bias: VoiceVocabularyBias): Parameters? = when (bias) {
                VoiceVocabularyBias.OFF -> null
                VoiceVocabularyBias.LIGHT -> Parameters(0.75, 2.0)
                VoiceVocabularyBias.STANDARD -> Parameters(1.25, 2.0)
                VoiceVocabularyBias.STRONG -> Parameters(1.75, 4.0)
            }
        }
    }

    class TokenClasses(
        tokens: List<String>,
    ) {
        val isRegular = BooleanArray(tokens.size)
        val isSpecial = BooleanArray(tokens.size)

        init {
            for (i in tokens.indices) {
                isSpecial[i] = CtcDecoder.isSpecialToken(tokens[i])
                isRegular[i] = !CtcDecoder.isExcludedToken(i, tokens[i])
            }
        }
    }

    class DecodeException(
        message: String,
    ) : Exception(message)

    data class Result(
        val tokens: IntArray,
        val hotwordHits: Int,
        val nonBlankMaxima: FloatArray? = null,
    )

    private const val SCAN_BLOCK = 256

    fun decode(
        logits: FloatBuffer,
        numFrames: Int,
        vocabSize: Int,
        graph: ContextGraph,
        classes: TokenClasses,
        parameters: Parameters,
        computeGreedyOnMiss: Boolean = true,
    ): Result {
        val search = Search(vocabSize, graph, classes, parameters)
        var frame = 0
        var prefix = 0
        var lastTag = -1

        while (frame < numFrames) {
            val argmax = CtcDecoder.rowArgmax(logits, frame * vocabSize, vocabSize)
            if (!classes.isSpecial[argmax]) break
            if (argmax != lastTag) {
                prefix = search.child(prefix, argmax)
                lastTag = argmax
            }
            frame++
        }

        var beam =
            arrayListOf(
                if (lastTag >= 0) {
                    Hypothesis(prefix, Double.NEGATIVE_INFINITY, 0.0)
                } else {
                    Hypothesis(prefix, 0.0, Double.NEGATIVE_INFINITY)
                },
            )

        val nonBlankMaxima = FloatArray(numFrames)
        for (i in 0 until frame) nonBlankMaxima[i] = Float.POSITIVE_INFINITY

        while (frame < numFrames) {
            val rowOffset = frame * vocabSize
            val maxNonBlank = rowMax(logits, rowOffset + 1, vocabSize - 1)
            nonBlankMaxima[frame] = maxNonBlank
            beam = search.advance(beam, logits, rowOffset, maxNonBlank)
            frame++
        }

        if (search.hasRegularPeak) {
            val result = search.best(beam)
            if (result.hotwordHits > 0) return result
        }
        val fallbackTokens =
            if (computeGreedyOnMiss) {
                CtcDecoder.greedyTokens(logits, numFrames, vocabSize, nonBlankMaxima)
            } else {
                IntArray(0)
            }
        return Result(fallbackTokens, 0, nonBlankMaxima)
    }

    private data class Hypothesis(
        val prefix: Int,
        val pb: Double,
        val pnb: Double,
    ) {
        val total: Double get() = logAddExp(pb, pnb)
    }

    private class Search(
        private val vocabSize: Int,
        private val graph: ContextGraph,
        private val classes: TokenClasses,
        private val parameters: Parameters,
    ) {
        private val parent = ArrayList<Int>().apply { add(-1) }
        private val token = ArrayList<Int>().apply { add(-1) }
        private val state = ArrayList<ContextGraph.State>().apply { add(ContextGraph.ROOT) }
        private val childIndex = HashMap<Long, Int>()

        private val slotByPrefix = HashMap<Int, Int>()
        private val slots = ArrayList<Hypothesis>()
        private val frameCandidates = ArrayList<Int>()
        private val hypothesisCandidates = ArrayList<Int>()
        private val topTokens = ArrayList<Int>()
        private val topScores = ArrayList<Float>()

        var hasRegularPeak = false
            private set

        fun child(
            prefix: Int,
            k: Int,
        ): Int {
            val key = prefix.toLong() * vocabSize + k
            val existing = childIndex[key]
            if (existing != null) return existing
            val index = parent.size
            parent.add(prefix)
            token.add(k)
            state.add(graph.step(state[prefix], k))
            childIndex[key] = index
            return index
        }

        private fun rank(h: Hypothesis): Double = h.total + graph.bias(state[h.prefix])

        private fun admits(
            logits: FloatBuffer,
            rowOffset: Int,
            k: Int,
            peak: Double,
        ): Boolean = classes.isRegular[k] && (logits.get(rowOffset + k).toDouble() - peak >= -parameters.acousticGate)

        fun advance(
            beam: ArrayList<Hypothesis>,
            logits: FloatBuffer,
            rowOffset: Int,
            maxNonBlank: Float,
        ): ArrayList<Hypothesis> {
            val gate = parameters.acousticGate
            val blankScore = logits.get(rowOffset)
            val frameMax = max(blankScore, maxNonBlank)

            if (blankScore.toDouble() - maxNonBlank.toDouble() > gate) {
                val skipped = ArrayList<Hypothesis>(beam.size)
                for (h in beam) {
                    skipped.add(Hypothesis(h.prefix, h.total, Double.NEGATIVE_INFINITY))
                }
                return skipped
            }

            val peak = frameMax.toDouble()
            collectFrameCandidates(logits, rowOffset, peak)
            if (!hasRegularPeak && maxNonBlank > blankScore && topScores.isNotEmpty() && topScores[0] == maxNonBlank) {
                hasRegularPeak = true
            }

            slotByPrefix.clear()
            slots.clear()
            val blankDelta = blankScore.toDouble() - peak

            for (h in beam) {
                val total = h.total
                accumulate(h.prefix, total + blankDelta, Double.NEGATIVE_INFINITY)

                hypothesisCandidates.clear()
                hypothesisCandidates.addAll(frameCandidates)
                val graphState = state[h.prefix]
                if (graphState.node != ContextGraph.ROOT.node) {
                    for (next in graph.childrenOf(graphState)) {
                        if (admits(logits, rowOffset, next, peak)) hypothesisCandidates.add(next)
                    }
                }
                val last = token[h.prefix]
                if (last >= 0 && admits(logits, rowOffset, last, peak)) {
                    hypothesisCandidates.add(last)
                }
                hypothesisCandidates.sort()

                var previous = -1
                for (k in hypothesisCandidates) {
                    if (k == previous) continue
                    previous = k
                    val delta = logits.get(rowOffset + k).toDouble() - peak
                    if (k == last) {
                        accumulate(h.prefix, Double.NEGATIVE_INFINITY, h.pnb + delta)
                        if (h.pb > Double.NEGATIVE_INFINITY) {
                            accumulate(child(h.prefix, k), Double.NEGATIVE_INFINITY, h.pb + delta)
                        }
                    } else {
                        accumulate(child(h.prefix, k), Double.NEGATIVE_INFINITY, total + delta)
                    }
                }
            }

            val ranked = ArrayList<Pair<Double, Hypothesis>>(slots.size)
            for (slot in slots) {
                if (slot.total > Double.NEGATIVE_INFINITY) {
                    ranked.add(rank(slot) to slot)
                }
            }
            if (ranked.isEmpty()) throw DecodeException("Beam became empty after frame (e.g. NaN logits)")
            ranked.sortWith { a, b ->
                val cmp = b.first.compareTo(a.first)
                if (cmp != 0) cmp else compareLexicographically(a.second.prefix, b.second.prefix)
            }
            val limit = min(parameters.beamWidth, ranked.size)
            val result = ArrayList<Hypothesis>(limit)
            for (i in 0 until limit) result.add(ranked[i].second)
            return result
        }

        private fun collectFrameCandidates(
            logits: FloatBuffer,
            rowOffset: Int,
            peak: Double,
        ) {
            val limit = parameters.topK
            val floor = (peak - parameters.acousticGate).toFloat().nextDown()
            topTokens.clear()
            topScores.clear()

            var blockStart = 1
            while (blockStart < vocabSize) {
                val blockEnd = min(blockStart + SCAN_BLOCK, vocabSize)
                if (rowMax(logits, rowOffset + blockStart, blockEnd - blockStart) < floor) {
                    blockStart += SCAN_BLOCK
                    continue
                }
                for (k in blockStart until blockEnd) {
                    val score = logits.get(rowOffset + k)
                    if (score < floor || !classes.isRegular[k] || score.toDouble() - peak < -parameters.acousticGate) continue
                    if (topTokens.size == limit) {
                        if (score <= topScores[limit - 1]) continue
                        topTokens.removeAt(limit - 1)
                        topScores.removeAt(limit - 1)
                    }
                    var pos = topScores.size
                    while (pos > 0 && topScores[pos - 1] < score) pos--
                    topTokens.add(pos, k)
                    topScores.add(pos, score)
                }
                blockStart += SCAN_BLOCK
            }

            frameCandidates.clear()
            frameCandidates.addAll(topTokens)
            for (first in graph.rootTokens) {
                if (admits(logits, rowOffset, first, peak)) frameCandidates.add(first)
            }
            frameCandidates.sort()
            var unique = 0
            for (i in frameCandidates.indices) {
                if (i == 0 || frameCandidates[i] != frameCandidates[i - 1]) {
                    frameCandidates[unique++] = frameCandidates[i]
                }
            }
            while (frameCandidates.size > unique) frameCandidates.removeAt(frameCandidates.size - 1)
        }

        private fun accumulate(
            prefix: Int,
            pb: Double,
            pnb: Double,
        ) {
            val slot = slotByPrefix[prefix]
            if (slot != null) {
                val existing = slots[slot]
                slots[slot] = Hypothesis(prefix, logAddExp(existing.pb, pb), logAddExp(existing.pnb, pnb))
            } else {
                slotByPrefix[prefix] = slots.size
                slots.add(Hypothesis(prefix, pb, pnb))
            }
        }

        private fun tokensOf(prefix: Int): IntArray {
            val result = ArrayList<Int>()
            var node = prefix
            while (node > 0) {
                if (result.size >= parent.size) throw DecodeException("Prefix cycle detected")
                result.add(token[node])
                node = parent[node]
            }
            if (node != 0) throw DecodeException("Prefix did not reach root")
            result.reverse()
            return result.toIntArray()
        }

        private fun compareLexicographically(
            a: Int,
            b: Int,
        ): Int {
            if (a == b) return 0
            val lhs = tokensOf(a)
            val rhs = tokensOf(b)
            val len = min(lhs.size, rhs.size)
            for (i in 0 until len) {
                if (lhs[i] != rhs[i]) return lhs[i].compareTo(rhs[i])
            }
            return lhs.size.compareTo(rhs.size)
        }

        fun best(beam: List<Hypothesis>): Result {
            var winner: Hypothesis? = null
            var bestScore = Double.NEGATIVE_INFINITY
            for (h in beam) {
                val score = h.total + state[h.prefix].committed
                if (winner == null ||
                    score > bestScore ||
                    (score == bestScore && compareLexicographically(h.prefix, winner.prefix) < 0)
                ) {
                    winner = h
                    bestScore = score
                }
            }
            val chosen = winner ?: throw DecodeException("Empty beam")
            return Result(tokensOf(chosen.prefix), state[chosen.prefix].hits)
        }
    }

    private fun rowMax(
        logits: FloatBuffer,
        offset: Int,
        length: Int,
    ): Float {
        var maxVal = Float.NEGATIVE_INFINITY
        val end = offset + length
        for (i in offset until end) {
            val v = logits.get(i)
            if (v > maxVal) maxVal = v
        }
        return maxVal
    }

    internal fun logAddExp(
        a: Double,
        b: Double,
    ): Double {
        if (a == Double.NEGATIVE_INFINITY) return b
        if (b == Double.NEGATIVE_INFINITY) return a
        return max(a, b) + ln(1.0 + exp(-abs(a - b)))
    }
}
