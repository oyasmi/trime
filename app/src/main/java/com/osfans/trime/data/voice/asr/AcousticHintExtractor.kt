/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import com.osfans.trime.data.voice.AcousticHint
import com.osfans.trime.data.voice.asr.hotword.ContextGraph
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.nextDown

/**
 * Local low-confidence acoustic alternative extractor (`<asr_hints>`, HINT-1 – HINT-4).
 *
 * Ported from voice-typer `AcousticHintExtractor.cs` (including `e291e90` threshold tightening,
 * pronoun/numeral equivalence filtering, and malformed ASCII BPE alt filtering).
 * Zero-copy over [FloatBuffer]; deterministic tie-breaking matches `asr_hints_cases.json`.
 */
internal object AcousticHintExtractor {
    data class Parameters(
        val marginThreshold: Double = 1.15,
        val maxHintsPerUtterance: Int = 5,
        val maxAltsPerHint: Int = 3,
        val maxMergedCjkLength: Int = 3,
        val jointMarginMultiplier: Double = 1.5,
        val frameTopK: Int = 4,
    ) {
        companion object {
            val DEFAULT = Parameters()
        }
    }

    /** Precomputed static token properties (HINT-2), built once per loaded model. */
    class TokenMetadata(
        tokens: List<String>,
    ) {
        val count: Int = tokens.size
        val isExcluded = BooleanArray(count)
        val hasLeadingSpace = BooleanArray(count)
        val stripped = Array(count) { "" }
        val isSubstantive = BooleanArray(count)
        val isCjkChar = BooleanArray(count)
        val isAsciiWordPart = BooleanArray(count)
        val isPureFiller = BooleanArray(count)
        val isSingleAsciiLetter = BooleanArray(count)
        val isPureAscii = BooleanArray(count)
        val isThirdPersonPronoun = BooleanArray(count)
        val isPureNumeral = BooleanArray(count)

        init {
            for (i in 0 until count) {
                val tok = tokens[i]
                isExcluded[i] = CtcDecoder.isExcludedToken(i, tok)
                val leading = tok.startsWith("\u2581")
                hasLeadingSpace[i] = leading
                val s = if (leading) tok.substring(1) else tok
                stripped[i] = s

                val cps = s.codePoints().toArray()
                var hasSub = false
                var allAscii = cps.isNotEmpty()
                var allAsciiAlnum = cps.isNotEmpty()
                var allNumeral = cps.isNotEmpty()
                for (v in cps) {
                    if (v > 0x7F) allAscii = false
                    if (v !in NUMERAL_CODEPOINTS) allNumeral = false
                    val isAsciiAlnum = (v in '0'.code..'9'.code) || (v in 'A'.code..'Z'.code) || (v in 'a'.code..'z'.code)
                    if (!isAsciiAlnum) allAsciiAlnum = false
                    if (isAsciiAlnum ||
                        v in 0x4E00..0x9FFF ||
                        v in 0x3040..0x30FF ||
                        v in 0xAC00..0xD7A3
                    ) {
                        hasSub = true
                    }
                }
                isSubstantive[i] = hasSub
                isPureAscii[i] = allAscii
                isAsciiWordPart[i] = allAsciiAlnum
                isPureNumeral[i] = allNumeral
                if (cps.size == 1) {
                    val v = cps[0]
                    isCjkChar[i] = v in 0x4E00..0x9FFF
                    isSingleAsciiLetter[i] = (v in 'A'.code..'Z'.code) || (v in 'a'.code..'z'.code)
                }
                isPureFiller[i] = s in PURE_FILLERS
                isThirdPersonPronoun[i] = s in THIRD_PERSON_PRONOUNS
            }
        }

        companion object {
            private val PURE_FILLERS = setOf("呃", "嗯", "啊", "额", "哦", "噢", "唉", "哎")
            private val THIRD_PERSON_PRONOUNS = setOf("他", "她", "它")
            private val NUMERAL_CODEPOINTS = "0123456789零〇一二两三四五六七八九十百千万亿".codePoints().toArray().toHashSet()
        }
    }

    private const val SCAN_BLOCK = 256

    /** Cap DP table to ~16 MB (ByteArray) so pathological utterances skip hints instead of OOMing. */
    private const val MAX_ALIGN_CELLS = 16_000_000L

    private data class RawCandidate(
        val delta: Double,
        val id: Int,
        val text: String,
    )

    private data class FrameAlt(
        val text: String,
        val delta: Double,
    )

    private data class WordCombo(
        val word: String,
        val delta: Double,
    )

    private data class Candidate(
        val startIndex: Int,
        val surface: String,
        val alternatives: List<String>,
        val bestMargin: Double,
    )

    /**
     * Single-path CTC Viterbi forced alignment (HINT-1) for hotword beam-search winners.
     * Returns `null` on NaN / unreachable path so callers safely fall back to empty hints.
     */
    fun forcedAlign(
        logits: FloatBuffer,
        numFrames: Int,
        vocabSize: Int,
        tokens: IntArray,
        tokenStrings: List<String>,
        graph: ContextGraph,
    ): List<AlignedToken>? {
        if (numFrames <= 0 || vocabSize <= 0) return emptyList()

        var tokenStart = 0
        while (tokenStart < tokens.size) {
            val id = tokens[tokenStart]
            if (id in tokenStrings.indices && CtcDecoder.isSpecialToken(tokenStrings[id])) {
                tokenStart++
            } else {
                break
            }
        }
        val l = tokens.size - tokenStart
        if (l <= 0) return emptyList()

        val contentTokens = IntArray(l) { tokens[tokenStart + it] }

        var startFrame = 0
        while (startFrame < numFrames) {
            val rowOffset = startFrame * vocabSize
            val argmax = CtcDecoder.rowArgmax(logits, rowOffset, vocabSize)
            if (!logits.get(rowOffset + argmax).isFinite()) return null
            if (argmax in tokenStrings.indices && CtcDecoder.isSpecialToken(tokenStrings[argmax])) {
                startFrame++
            } else {
                break
            }
        }
        val tLen = numFrames - startFrame
        if (tLen <= 0) return null

        val sLen = 2 * l + 1
        val cellCount = tLen.toLong() * sLen.toLong()
        if (cellCount <= 0L || cellCount > MAX_ALIGN_CELLS) return null

        val ext = IntArray(sLen)
        for (i in 0 until l) {
            val id = contentTokens[i]
            if (id < 0 || id >= vocabSize) return null
            ext[2 * i + 1] = id
        }

        var prevDp = DoubleArray(sLen) { Double.NEGATIVE_INFINITY }
        var currDp = DoubleArray(sLen)
        // Store transition step delta in {0, 1, 2} (or -1 unset) instead of Int state index:
        // cuts forced-alignment peak heap by 75% (e.g. 60 MB -> 15 MB on long utterances).
        val backptrDelta = ByteArray(cellCount.toInt()) { -1 }

        val row0 = startFrame * vocabSize
        val b0 = logits.get(row0).toDouble()
        val y0 = logits.get(row0 + ext[1]).toDouble()
        if (!b0.isFinite() || !y0.isFinite()) return null
        prevDp[0] = b0
        prevDp[1] = y0

        for (t in 1 until tLen) {
            val rowOffset = (startFrame + t) * vocabSize
            val blankScore = logits.get(rowOffset).toDouble()
            if (!blankScore.isFinite()) return null
            val bpRow = t * sLen
            for (u in 0 until sLen) {
                val emit = if ((u and 1) == 0) blankScore else logits.get(rowOffset + ext[u]).toDouble()
                if (!emit.isFinite()) return null
                var bestVal = prevDp[u]
                var bestDelta: Byte = 0
                if (u >= 1 && prevDp[u - 1] > bestVal) {
                    bestVal = prevDp[u - 1]
                    bestDelta = 1
                }
                if (u >= 2 && (u and 1) == 1 && ext[u] != ext[u - 2] && prevDp[u - 2] > bestVal) {
                    bestVal = prevDp[u - 2]
                    bestDelta = 2
                }
                currDp[u] = bestVal + emit
                backptrDelta[bpRow + u] = bestDelta
            }
            val tmp = prevDp
            prevDp = currDp
            currDp = tmp
        }

        var endState = sLen - 2
        if (prevDp[sLen - 1] > prevDp[endState]) endState = sLen - 1
        if (!prevDp[endState].isFinite()) return null

        val bestFrameForToken = IntArray(l) { -1 }
        val bestAdvForToken = FloatArray(l) { Float.NEGATIVE_INFINITY }

        var state = endState
        for (t in tLen - 1 downTo 0) {
            if ((state and 1) == 1) {
                val tokenIdx = state / 2
                val absFrame = startFrame + t
                val baseOffset = absFrame * vocabSize
                val adv = logits.get(baseOffset + ext[state]) - logits.get(baseOffset)
                if (adv >= bestAdvForToken[tokenIdx]) {
                    bestAdvForToken[tokenIdx] = adv
                    bestFrameForToken[tokenIdx] = absFrame
                }
            }
            if (t > 0) {
                val delta = backptrDelta[t * sLen + state].toInt()
                val prev = state - delta
                if (delta < 0 || prev < 0) return null
                state = prev
            }
        }

        val protectedMask = graph.protectedMask(contentTokens)
        val aligned = ArrayList<AlignedToken>(l)
        for (i in 0 until l) {
            if (bestFrameForToken[i] < 0) return null
            aligned.add(AlignedToken(contentTokens[i], bestFrameForToken[i], protectedMask[i]))
        }
        return aligned
    }

    /**
     * Extracts up to [Parameters.maxHintsPerUtterance] local low-confidence acoustic hints
     * directly from [logits] (HINT-3 / HINT-4).
     */
    fun extract(
        logits: FloatBuffer,
        numFrames: Int,
        vocabSize: Int,
        aligned: List<AlignedToken>,
        fullText: String,
        metadata: TokenMetadata,
        parameters: Parameters = Parameters.DEFAULT,
    ): List<AcousticHint> {
        val n = aligned.size
        if (n == 0 || numFrames <= 0 || vocabSize <= 0 || vocabSize != metadata.count || fullText.isEmpty()) {
            return emptyList()
        }

        val frameAlts = Array(n) { ArrayList<FrameAlt>() }

        for (i in 0 until n) {
            val tok = aligned[i]
            val y = tok.id
            if (tok.protectedByHotword ||
                y < 0 ||
                y >= vocabSize ||
                tok.peakFrame < 0 ||
                tok.peakFrame >= numFrames ||
                metadata.isExcluded[y] ||
                !metadata.isSubstantive[y] ||
                metadata.isPureFiller[y]
            ) {
                continue
            }

            val rowOffset = tok.peakFrame * vocabSize
            val sy = logits.get(rowOffset + y)
            if (!sy.isFinite()) return emptyList()

            val syDouble = sy.toDouble()
            val cutoff = (syDouble - parameters.marginThreshold).toFloat().nextDown()
            val yStripped = metadata.stripped[y]
            val yPureAscii = metadata.isPureAscii[y]
            val yLower = if (yPureAscii) yStripped.lowercase() else yStripped
            val yIsCjk = metadata.isCjkChar[y]
            val yIsPronoun = metadata.isThirdPersonPronoun[y]
            val yIsNumeral = metadata.isPureNumeral[y]

            val rawCands = ArrayList<RawCandidate>(parameters.frameTopK + 2)
            var blockStart = 0
            while (blockStart < vocabSize) {
                val blockEnd = min(blockStart + SCAN_BLOCK, vocabSize)
                val blockMax = blockMaxOrNaN(logits, rowOffset + blockStart, blockEnd - blockStart)
                if (blockMax.isNaN()) return emptyList()
                if (blockMax >= cutoff) {
                    for (k in blockStart until blockEnd) {
                        val v = logits.get(rowOffset + k)
                        if (v.isNaN()) return emptyList()
                        if (k == y || metadata.isExcluded[k] || !metadata.isSubstantive[k]) continue
                        val delta = syDouble - v.toDouble()
                        if (delta > parameters.marginThreshold) continue
                        val kStripped = metadata.stripped[k]
                        if (kStripped == yStripped) continue
                        if (yPureAscii && metadata.isPureAscii[k] && kStripped.lowercase() == yLower) continue
                        if (yIsCjk && metadata.isSingleAsciiLetter[k]) continue
                        if (yIsPronoun && metadata.isThirdPersonPronoun[k]) continue
                        if (yIsNumeral && metadata.isPureNumeral[k]) continue
                        rawCands.add(RawCandidate(delta, k, kStripped))
                    }
                }
                blockStart += SCAN_BLOCK
            }

            if (rawCands.isEmpty()) continue
            rawCands.sortWith { a, b ->
                val cmp = a.delta.compareTo(b.delta)
                if (cmp != 0) cmp else a.id.compareTo(b.id)
            }

            val seen = HashSet<String>()
            val limit = min(parameters.frameTopK, rawCands.size)
            for (idx in 0 until limit) {
                val item = rawCands[idx]
                val norm = if (metadata.isPureAscii[item.id]) item.text.lowercase() else item.text
                if (seen.add(norm)) {
                    frameAlts[i].add(FrameAlt(item.text, item.delta))
                    if (frameAlts[i].size >= parameters.maxAltsPerHint) break
                }
            }
        }

        // Step 1: Span grouping (ASCII word spans, CJK clusters, standalone tokens).
        val candidates = ArrayList<Candidate>()
        val singleCjkIndices = ArrayList<Int>()
        var pos = 0
        while (pos < n) {
            val yi = aligned[pos].id
            if (metadata.isAsciiWordPart[yi]) {
                var j = pos + 1
                while (j < n && metadata.isAsciiWordPart[aligned[j].id] && !metadata.hasLeadingSpace[aligned[j].id]) {
                    j++
                }
                var hasProtected = false
                for (k in pos until j) {
                    if (aligned[k].protectedByHotword) {
                        hasProtected = true
                        break
                    }
                }
                if (!hasProtected) {
                    val lowPositions = ArrayList<Int>()
                    for (k in pos until j) {
                        if (frameAlts[k].isNotEmpty()) lowPositions.add(k)
                    }
                    if (lowPositions.isNotEmpty()) {
                        lowPositions.sortWith { a, b ->
                            val cmp = frameAlts[a][0].delta.compareTo(frameAlts[b][0].delta)
                            if (cmp != 0) cmp else a.compareTo(b)
                        }
                        val chosen = lowPositions.take(2).toHashSet()
                        val baseWord = buildString {
                            for (k in pos until j) append(metadata.stripped[aligned[k].id])
                        }
                        val baseLower = baseWord.lowercase()

                        var combos = listOf(WordCombo("", 0.0))
                        for (k in pos until j) {
                            val basePart = metadata.stripped[aligned[k].id]
                            val opts = ArrayList<FrameAlt>(1 + if (k in chosen) frameAlts[k].size else 0)
                            opts.add(FrameAlt(basePart, 0.0))
                            if (k in chosen) opts.addAll(frameAlts[k])
                            val next = ArrayList<WordCombo>(combos.size * opts.size)
                            for (c in combos) {
                                for (o in opts) {
                                    next.add(WordCombo(c.word + o.text, c.delta + o.delta))
                                }
                            }
                            combos = next
                        }

                        val bestByNorm = HashMap<String, WordCombo>()
                        for (combo in combos) {
                            val key = combo.word.lowercase()
                            if (key == baseLower) continue
                            if (isMalformedAsciiAlt(key, baseLower)) continue
                            val prev = bestByNorm[key]
                            if (prev == null ||
                                combo.delta < prev.delta ||
                                (combo.delta == prev.delta && combo.word < prev.word)
                            ) {
                                bestByNorm[key] = combo
                            }
                        }
                        val ranked =
                            bestByNorm.values
                                .sortedWith(compareBy<WordCombo> { it.delta }.thenBy { it.word })
                                .take(parameters.maxAltsPerHint)
                        if (ranked.isNotEmpty()) {
                            candidates.add(Candidate(pos, baseWord, ranked.map { it.word }, ranked[0].delta))
                        }
                    }
                }
                pos = j
            } else if (metadata.isCjkChar[yi] && !aligned[pos].protectedByHotword && frameAlts[pos].isNotEmpty()) {
                var j = pos + 1
                while (j < n &&
                    (j - pos) < parameters.maxMergedCjkLength &&
                    metadata.isCjkChar[aligned[j].id] &&
                    !aligned[j].protectedByHotword &&
                    frameAlts[j].isNotEmpty()
                ) {
                    j++
                }
                if (j - pos >= 2) {
                    val baseStr = buildString {
                        for (k in pos until j) append(metadata.stripped[aligned[k].id])
                    }
                    val jointLimit = parameters.jointMarginMultiplier * parameters.marginThreshold + 1e-9

                    var combos = listOf(WordCombo("", 0.0))
                    for (k in pos until j) {
                        val basePart = metadata.stripped[aligned[k].id]
                        val opts = ArrayList<FrameAlt>(3)
                        opts.add(FrameAlt(basePart, 0.0))
                        val altTake = min(2, frameAlts[k].size)
                        for (a in 0 until altTake) opts.add(frameAlts[k][a])
                        val next = ArrayList<WordCombo>()
                        for (c in combos) {
                            for (o in opts) {
                                val sum = c.delta + o.delta
                                if (sum <= jointLimit) next.add(WordCombo(c.word + o.text, sum))
                            }
                        }
                        combos = next
                    }
                    val bestByStr = HashMap<String, Double>()
                    for (combo in combos) {
                        if (combo.word == baseStr) continue
                        val prev = bestByStr[combo.word]
                        if (prev == null || combo.delta < prev) {
                            bestByStr[combo.word] = combo.delta
                        }
                    }
                    val ranked =
                        bestByStr.entries
                            .sortedWith(compareBy<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
                            .take(parameters.maxAltsPerHint)
                    if (ranked.isNotEmpty()) {
                        candidates.add(Candidate(pos, baseStr, ranked.map { it.key }, ranked[0].value))
                    }
                } else {
                    singleCjkIndices.add(pos)
                }
                pos = j
            } else {
                if (!aligned[pos].protectedByHotword && frameAlts[pos].isNotEmpty()) {
                    val alts = frameAlts[pos].take(parameters.maxAltsPerHint).map { it.text }
                    candidates.add(Candidate(pos, metadata.stripped[yi], alts, frameAlts[pos][0].delta))
                }
                pos++
            }
        }

        // Step 2: Single CJK context anchor expansion (1 -> 2 -> 3 chars for disambiguation).
        singleCjkIndices.sortWith { a, b ->
            val cmp = frameAlts[a][0].delta.compareTo(frameAlts[b][0].delta)
            if (cmp != 0) cmp else a.compareTo(b)
        }
        val claimedAnchors = HashSet<Int>()
        for (idx in singleCjkIndices) {
            val baseChar = metadata.stripped[aligned[idx].id]
            val alts = frameAlts[idx].take(parameters.maxAltsPerHint).map { it.text }
            val margin = frameAlts[idx][0].delta
            val canRight = idx + 1 < n && metadata.isCjkChar[aligned[idx + 1].id]
            val canLeft = idx - 1 >= 0 && metadata.isCjkChar[aligned[idx - 1].id]

            var useLeft = false
            var useRight = false
            when {
                canRight && (idx + 1) !in claimedAnchors -> {
                    useRight = true
                    claimedAnchors.add(idx + 1)
                }

                canLeft && (idx - 1) !in claimedAnchors -> {
                    useLeft = true
                    claimedAnchors.add(idx - 1)
                }

                canRight -> useRight = true

                canLeft -> useLeft = true
            }

            fun buildSurface(
                left: Boolean,
                right: Boolean,
                center: String,
            ): String {
                val lch = if (left) metadata.stripped[aligned[idx - 1].id] else ""
                val rch = if (right) metadata.stripped[aligned[idx + 1].id] else ""
                return lch + center + rch
            }

            var surface = buildSurface(useLeft, useRight, baseChar)
            if (countOccurrences(surface, fullText) >= 2) {
                if (useRight && canLeft) {
                    useLeft = true
                    surface = buildSurface(useLeft, useRight, baseChar)
                } else if (useLeft && canRight) {
                    useRight = true
                    surface = buildSurface(useLeft, useRight, baseChar)
                }
            }

            val startIdx = if (useLeft) idx - 1 else idx
            val expandedAlts = alts.map { buildSurface(useLeft, useRight, it) }
            candidates.add(Candidate(startIdx, surface, expandedAlts, margin))
        }

        // Step 3: Deduplicate, cap to maxHintsPerUtterance by bestMargin, sort left-to-right.
        val dedupBySurface = HashMap<String, Candidate>()
        for (cand in candidates) {
            if (cand.surface.isEmpty() || cand.alternatives.isEmpty()) continue
            val prev = dedupBySurface[cand.surface]
            if (prev == null ||
                cand.bestMargin < prev.bestMargin ||
                (cand.bestMargin == prev.bestMargin && cand.startIndex < prev.startIndex)
            ) {
                dedupBySurface[cand.surface] = cand
            }
        }

        return dedupBySurface.values
            .sortedWith(compareBy<Candidate> { it.bestMargin }.thenBy { it.startIndex })
            .take(parameters.maxHintsPerUtterance)
            .sortedBy { it.startIndex }
            .map { AcousticHint(it.surface, it.alternatives, it.bestMargin) }
    }

    private fun blockMaxOrNaN(
        logits: FloatBuffer,
        offset: Int,
        length: Int,
    ): Float {
        var maxVal = Float.NEGATIVE_INFINITY
        val end = offset + length
        for (i in offset until end) {
            val v = logits.get(i)
            if (v.isNaN()) return Float.NaN
            if (v > maxVal) maxVal = v
        }
        return maxVal
    }

    /** Filters malformed BPE Cartesian-product repeats (e.g. `antigravityvity`). */
    private fun isMalformedAsciiAlt(
        candidateLower: String,
        baseLower: String,
    ): Boolean {
        val cLen = candidateLower.length
        val bLen = baseLower.length
        if (cLen > bLen + 2) return true
        if (bLen >= 3 && cLen < max(2, bLen - 2)) return true
        for (i in 2 until cLen) {
            if (candidateLower[i] == candidateLower[i - 1] && candidateLower[i] == candidateLower[i - 2]) {
                return true
            }
        }
        for (subLen in 3..5) {
            if (cLen >= subLen * 2) {
                val tailStart = cLen - subLen
                val prevStart = tailStart - subLen
                var same = true
                for (k in 0 until subLen) {
                    if (candidateLower[prevStart + k] != candidateLower[tailStart + k]) {
                        same = false
                        break
                    }
                }
                if (same) return true
            }
        }
        return false
    }

    private fun countOccurrences(
        needle: String,
        haystack: String,
    ): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }
}
