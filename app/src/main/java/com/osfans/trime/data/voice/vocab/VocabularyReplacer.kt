/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.vocab

import com.osfans.trime.data.voice.AcousticHint
import com.osfans.trime.data.voice.asr.hotword.HotwordCompiler

/**
 * Deterministic vocabulary replacement (VOC-7) with linear NFA separator matching (S-2)
 * and post-replacement hint reconciliation (HINT-D7).
 */
internal class VocabularyReplacer(
    vocabulary: VocabularyConfig,
) {
    val terms: List<String>
    private val patterns = ArrayList<Pattern>()
    private val patternsByFirstScalar = HashMap<Int, MutableList<Int>>()

    val isEmpty: Boolean get() = patterns.isEmpty()

    init {
        for (entry in vocabulary.entries) {
            val target = HotwordCompiler.scalars(entry.term)
            if (target.isEmpty()) continue
            val surfaces = buildList {
                add(entry.term)
                addAll(entry.aliases)
            }
            for (index in surfaces.indices) {
                val pattern = Pattern.create(surfaces[index], target, isTerm = index == 0)
                if (pattern != null) patterns.add(pattern)
            }
        }
        for (index in patterns.indices) {
            val first = patterns[index].units[0]
            if (first.isSeparator) continue
            patternsByFirstScalar.getOrPut(first.scalar) { ArrayList() }.add(index)
        }
        terms = vocabulary.entries.map { it.term }.filter { it.isNotEmpty() }
    }

    fun apply(text: String): String {
        if (isEmpty || text.isEmpty()) return text
        var current = HotwordCompiler.scalars(text)
        for (round in 0 until MAX_ROUNDS) {
            val next = applyOnce(current)
            if (next.contentEquals(current)) break
            current = next
        }
        val sb = StringBuilder(text.length)
        for (cp in current) sb.appendCodePoint(cp)
        return sb.toString()
    }

    data class ReconcileResult(
        val active: List<AcousticHint>,
        val droppedByVocab: Int,
    )

    /**
     * Reconciles raw [hints] against [replacedText] after vocabulary replacement (HINT-5.3 / HINT-D7).
     */
    fun reconcileHints(
        hints: List<AcousticHint>,
        replacedText: String,
    ): ReconcileResult {
        if (hints.isEmpty()) return ReconcileResult(emptyList(), 0)
        val loweredTerms = terms.map { it.lowercase() }.toHashSet()
        val active = ArrayList<AcousticHint>(hints.size)
        var droppedByVocab = 0

        for (hint in hints) {
            if (containsUnsafeTagChars(hint.surface)) continue
            if (!replacedText.contains(hint.surface) || hint.surface.lowercase() in loweredTerms) {
                droppedByVocab++
                continue
            }
            val seen = HashSet<String>()
            val cleanedAlts = ArrayList<String>(hint.alternatives.size)
            for (alt in hint.alternatives) {
                val normalized = apply(alt)
                if (normalized.isEmpty() ||
                    containsUnsafeTagChars(normalized) ||
                    normalized == hint.surface ||
                    !seen.add(normalized)
                ) {
                    continue
                }
                cleanedAlts.add(normalized)
            }
            if (cleanedAlts.isEmpty()) continue
            active.add(AcousticHint(hint.surface, cleanedAlts, hint.bestMargin))
        }
        return ReconcileResult(active, droppedByVocab)
    }

    private fun applyOnce(text: IntArray): IntArray {
        val output = ArrayList<Int>(text.size)
        var index = 0
        while (index < text.size) {
            val match = longestMatch(text, index)
            if (match == null) {
                output.add(text[index])
                index++
                continue
            }
            val target = patterns[match.first].target
            if (output.isNotEmpty() &&
                HotwordCompiler.isAsciiAlphanumeric(output.last()) &&
                HotwordCompiler.isAsciiAlphanumeric(target[0])
            ) {
                output.add(' '.code)
            }
            for (cp in target) output.add(cp)
            val matchEnd = match.second
            if (matchEnd < text.size &&
                HotwordCompiler.isAsciiAlphanumeric(text[matchEnd]) &&
                HotwordCompiler.isAsciiAlphanumeric(target.last())
            ) {
                output.add(' '.code)
            }
            index = matchEnd
        }
        return output.toIntArray()
    }

    private fun longestMatch(
        text: IntArray,
        start: Int,
    ): Pair<Int, Int>? {
        val candidates = patternsByFirstScalar[HotwordCompiler.asciiLower(text[start])] ?: return null
        var bestPattern = -1
        var bestEnd = -1
        for (index in candidates) {
            val end = patterns[index].match(text, start) ?: continue
            if (bestPattern < 0 ||
                end > bestEnd ||
                (end == bestEnd && patterns[index].isTerm && !patterns[bestPattern].isTerm)
            ) {
                bestPattern = index
                bestEnd = end
            }
        }
        return if (bestPattern >= 0) bestPattern to bestEnd else null
    }

    private data class Unit(
        val isSeparator: Boolean,
        val scalar: Int,
        val allowsHyphen: Boolean,
    ) {
        companion object {
            fun literal(scalar: Int) = Unit(false, scalar, false)

            fun separator(allowsHyphen: Boolean) = Unit(true, 0, allowsHyphen)
        }
    }

    private class Pattern(
        val units: Array<Unit>,
        val target: IntArray,
        val isTerm: Boolean,
        private val needsLeadingBoundary: Boolean,
        private val needsTrailingBoundary: Boolean,
    ) {
        /**
         * Linear-time NFA matching over [units] (S-2): avoids exponential backtracking on
         * alternating hyphenated patterns.
         */
        fun match(
            text: IntArray,
            start: Int,
        ): Int? {
            if (needsLeadingBoundary && start > 0 && HotwordCompiler.isAsciiAlphanumeric(text[start - 1])) {
                return null
            }
            var positions = IntArray(1) { start }
            var count = 1
            for (unit in units) {
                if (count == 0) return null
                val next = IntArray(if (unit.isSeparator) count * 2 else count)
                var nextCount = 0
                if (!unit.isSeparator) {
                    for (i in 0 until count) {
                        val pos = positions[i]
                        if (pos < text.size && HotwordCompiler.asciiLower(text[pos]) == unit.scalar) {
                            nextCount = appendSortedUnique(next, nextCount, pos + 1)
                        }
                    }
                } else {
                    for (i in 0 until count) {
                        val pos = positions[i]
                        nextCount = appendSortedUnique(next, nextCount, pos)
                        if (pos < text.size &&
                            (HotwordCompiler.isWhitespace(text[pos]) || (unit.allowsHyphen && text[pos] == '-'.code))
                        ) {
                            nextCount = appendSortedUnique(next, nextCount, pos + 1)
                        }
                    }
                }
                positions = next
                count = nextCount
            }
            for (i in count - 1 downTo 0) {
                val end = positions[i]
                if (!needsTrailingBoundary || end >= text.size || !HotwordCompiler.isAsciiAlphanumeric(text[end])) {
                    return end
                }
            }
            return null
        }

        private fun appendSortedUnique(
            arr: IntArray,
            count: Int,
            value: Int,
        ): Int {
            // Since input positions are strictly increasing and steps are in {0, 1},
            // value is >= last element (or equal to last/second-last).
            if (count > 0 && arr[count - 1] == value) return count
            if (count > 0 && arr[count - 1] > value) {
                // Rare out-of-order case: keep sorted unique
                var idx = count
                while (idx > 0 && arr[idx - 1] > value) idx--
                if (idx > 0 && arr[idx - 1] == value) return count
                System.arraycopy(arr, idx, arr, idx + 1, count - idx)
                arr[idx] = value
                return count + 1
            }
            arr[count] = value
            return count + 1
        }

        companion object {
            fun create(
                surface: String,
                target: IntArray,
                isTerm: Boolean,
            ): Pattern? {
                val cps = HotwordCompiler.scalars(surface)
                val units = ArrayList<Unit>()
                var previous: Int? = null
                var pendingSpace = false

                for (index in cps.indices) {
                    val cp = cps[index]
                    if (HotwordCompiler.isWhitespace(cp)) {
                        pendingSpace = true
                        continue
                    }
                    val isAscii = cp <= 0x7F
                    val prev = previous
                    if (prev != null && units.isNotEmpty() && !units.last().isSeparator) {
                        val prevAscii = prev <= 0x7F
                        if (cp == '-'.code &&
                            index + 1 < cps.size &&
                            HotwordCompiler.isAsciiAlphanumeric(prev) &&
                            HotwordCompiler.isAsciiAlphanumeric(cps[index + 1])
                        ) {
                            units.add(Unit.separator(allowsHyphen = true))
                            pendingSpace = false
                            continue
                        }
                        when {
                            pendingSpace -> units.add(Unit.separator(allowsHyphen = prevAscii && isAscii))

                            prevAscii != isAscii -> units.add(Unit.separator(allowsHyphen = false))

                            HotwordCompiler.splitPoints(intArrayOf(prev, cp)).size == 1 ->
                                units.add(Unit.separator(allowsHyphen = true))
                        }
                    }
                    pendingSpace = false
                    units.add(Unit.literal(HotwordCompiler.asciiLower(cp)))
                    previous = cp
                }
                if (units.isEmpty() || units.first().isSeparator || units.last().isSeparator) return null
                return Pattern(
                    units = units.toTypedArray(),
                    target = target,
                    isTerm = isTerm,
                    needsLeadingBoundary = HotwordCompiler.isAsciiAlphanumeric(units.first().scalar),
                    needsTrailingBoundary = HotwordCompiler.isAsciiAlphanumeric(units.last().scalar),
                )
            }
        }
    }

    companion object {
        val EMPTY = VocabularyReplacer(VocabularyConfig.EMPTY)
        const val MAX_ROUNDS = 4

        @Volatile
        private var cachedPair: Pair<VocabularyConfig, VocabularyReplacer>? = null

        fun cachedFor(vocabulary: VocabularyConfig): VocabularyReplacer {
            if (vocabulary.entries.isEmpty()) return EMPTY
            cachedPair?.let { (cfg, replacer) -> if (cfg == vocabulary) return replacer }
            return VocabularyReplacer(vocabulary).also { cachedPair = vocabulary to it }
        }

        private fun containsUnsafeTagChars(value: String): Boolean = value.any { it == '<' || it == '>' || it == '\n' || it == '\r' }
    }
}
