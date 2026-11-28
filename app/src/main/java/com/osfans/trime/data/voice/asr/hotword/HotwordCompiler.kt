/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr.hotword

import com.osfans.trime.data.voice.asr.CtcDecoder
import com.osfans.trime.data.voice.vocab.VocabularyConfig

/**
 * Compilation report for custom vocabulary hotwords (VOC-3).
 * Never log entry terms — only counts may be logged.
 */
internal data class HotwordCompileReport(
    val entries: List<Pair<String, Status>> = emptyList(),
    val sequenceCount: Int = 0,
    val compileNanos: Long = 0L,
) {
    enum class Status {
        BIASED,
        TOO_SHORT,
        UNSUPPORTED_CHARACTERS,
        TRUNCATED,
    }

    fun countOf(status: Status): Int = entries.count { it.second == status }
}

/**
 * Character-level trie over model vocabulary tokens (VOC-3).
 * Built once per engine load and immutable thereafter.
 */
internal class TokenTrie(
    tokens: List<String>,
) {
    private val edges = HashMap<Long, Int>(tokens.size * 2)
    private val tokenAtNode = ArrayList<Int>(tokens.size * 2).apply { add(-1) }

    init {
        for (id in tokens.indices) {
            val token = tokens[id]
            if (CtcDecoder.isExcludedToken(id, token)) continue
            var node = 0
            val cps = token.codePoints().toArray()
            for (cp in cps) {
                val key = (node.toLong() shl 21) or (cp.toLong() and 0x1FFFFFL)
                val next = edges[key]
                if (next != null) {
                    node = next
                } else {
                    val created = tokenAtNode.size
                    tokenAtNode.add(-1)
                    edges[key] = created
                    node = created
                }
            }
            if (tokenAtNode[node] < 0) {
                tokenAtNode[node] = id
            }
        }
    }

    private data class Segmentation(
        val ids: IntArray,
        val lengths: IntArray,
    ) : Comparable<Segmentation> {
        override fun compareTo(other: Segmentation): Int {
            if (ids.size != other.ids.size) return ids.size.compareTo(other.ids.size)
            for (i in lengths.indices) {
                if (lengths[i] != other.lengths[i]) return other.lengths[i].compareTo(lengths[i])
            }
            return 0
        }
    }

    /**
     * Returns up to [limit] best segmentations (fewest tokens, then longest leading pieces).
     */
    fun bestSegmentations(
        text: IntArray,
        limit: Int = 2,
    ): List<IntArray> {
        if (text.isEmpty()) return emptyList()
        val n = text.size
        val best = arrayOfNulls<List<Segmentation>>(n + 1)
        best[n] = listOf(Segmentation(IntArray(0), IntArray(0)))

        for (start in n - 1 downTo 0) {
            val candidates = ArrayList<Segmentation>()
            var node = 0
            var end = start
            while (end < n) {
                val key = (node.toLong() shl 21) or (text[end].toLong() and 0x1FFFFFL)
                val next = edges[key] ?: break
                node = next
                end++
                val id = tokenAtNode[node]
                if (id < 0) continue
                val restList = best[end] ?: continue
                for (rest in restList) {
                    candidates.add(
                        Segmentation(
                            ids = prepend(id, rest.ids),
                            lengths = prepend(end - start, rest.lengths),
                        ),
                    )
                }
            }
            candidates.sort()
            best[start] = if (candidates.size > limit) candidates.subList(0, limit) else candidates
        }
        return best[0].orEmpty().map { it.ids }
    }

    private fun prepend(
        head: Int,
        rest: IntArray,
    ): IntArray {
        val arr = IntArray(rest.size + 1)
        arr[0] = head
        System.arraycopy(rest, 0, arr, 1, rest.size)
        return arr
    }
}

/**
 * Compiles [VocabularyConfig] into SentencePiece token sequences for [ContextGraph] (VOC-3).
 * Ported from voice-typer `HotwordCompiler.cs` + R11 global deduplication.
 */
internal object HotwordCompiler {
    const val WORD_BOUNDARY = 0x2581
    const val MAX_SEQUENCES_PER_SURFACE = 8
    const val MAX_TOTAL_SEQUENCES = 4000

    data class Output(
        val sequences: List<IntArray>,
        val report: HotwordCompileReport,
    )

    enum class SurfaceKind { SEQUENCES, TOO_SHORT, UNSUPPORTED }

    data class SurfaceResult(
        val kind: SurfaceKind,
        val sequences: List<IntArray>,
    )

    fun compile(
        vocabulary: VocabularyConfig,
        trie: TokenTrie,
    ): Output {
        val startedAt = System.nanoTime()
        val collected = ArrayList<IntArray>()
        val seenGlobal = HashSet<List<Int>>()
        val entries = ArrayList<Pair<String, HotwordCompileReport.Status>>(vocabulary.entries.size)

        for (entry in vocabulary.entries) {
            var added = false
            var hitLimit = false
            var sawTooShort = false
            val surfaces = buildList {
                add(entry.term)
                addAll(entry.aliases)
            }
            for (surface in surfaces) {
                val res = sequencesFor(surface, trie)
                when (res.kind) {
                    SurfaceKind.TOO_SHORT -> sawTooShort = true

                    SurfaceKind.SEQUENCES -> {
                        for (seq in res.sequences) {
                            if (!seenGlobal.add(seq.toList())) {
                                added = true
                                continue
                            }
                            if (collected.size >= MAX_TOTAL_SEQUENCES) {
                                hitLimit = true
                                break
                            }
                            collected.add(seq)
                            added = true
                        }
                    }

                    SurfaceKind.UNSUPPORTED -> Unit
                }
            }
            val status =
                when {
                    added -> HotwordCompileReport.Status.BIASED
                    hitLimit -> HotwordCompileReport.Status.TRUNCATED
                    sawTooShort -> HotwordCompileReport.Status.TOO_SHORT
                    else -> HotwordCompileReport.Status.UNSUPPORTED_CHARACTERS
                }
            entries.add(entry.term to status)
        }

        val report =
            HotwordCompileReport(
                entries = entries,
                sequenceCount = collected.size,
                compileNanos = System.nanoTime() - startedAt,
            )
        return Output(collected, report)
    }

    fun sequencesFor(
        surface: String,
        trie: TokenTrie,
    ): SurfaceResult {
        val best = ArrayList<IntArray>()
        val secondBest = ArrayList<IntArray>()
        val variants = rawVariants(surface)
        for (index in variants.indices) {
            val found = trie.bestSegmentations(scalars(variants[index]))
            if (found.isEmpty()) continue
            if (index == 0 && found[0].size < 2) {
                return SurfaceResult(SurfaceKind.TOO_SHORT, emptyList())
            }
            best.add(found[0])
            for (k in 1 until found.size) secondBest.add(found[k])
        }
        if (best.isEmpty()) return SurfaceResult(SurfaceKind.UNSUPPORTED, emptyList())

        val result = ArrayList<IntArray>()
        val all = best + secondBest
        for (seq in all) {
            if (seq.size < 2 || result.any { it.contentEquals(seq) }) continue
            result.add(seq)
            if (result.size == MAX_SEQUENCES_PER_SURFACE) break
        }
        return if (result.isEmpty()) {
            SurfaceResult(SurfaceKind.TOO_SHORT, result)
        } else {
            SurfaceResult(SurfaceKind.SEQUENCES, result)
        }
    }

    private enum class SegmentKind { ALPHANUMERIC, PUNCTUATION, WIDE }

    private data class Segment(
        val kind: SegmentKind,
        val scalars: IntArray,
        val spaceBefore: Boolean,
    )

    private enum class LetterCase { ORIGINAL, LOWER, CAPITALIZED }

    fun rawVariants(surface: String): List<String> {
        val segments = segmentSurface(surface)
        if (segments.isEmpty()) return emptyList()
        val variants = ArrayList<String>()
        val forms =
            listOf(
                false to LetterCase.ORIGINAL,
                true to LetterCase.ORIGINAL,
                true to LetterCase.LOWER,
                false to LetterCase.LOWER,
                false to LetterCase.CAPITALIZED,
                true to LetterCase.CAPITALIZED,
            )
        for ((split, letterCase) in forms) {
            for (leadingBoundary in booleanArrayOf(true, false)) {
                val raw = render(segments, split, letterCase, leadingBoundary)
                if (raw !in variants) variants.add(raw)
            }
        }
        return variants
    }

    fun scalars(text: String): IntArray = text.codePoints().toArray()

    private fun segmentSurface(surface: String): List<Segment> {
        val segments = ArrayList<Segment>()
        val cps = scalars(surface)
        var index = 0
        var spaceBefore = false
        while (index < cps.size) {
            val cp = cps[index]
            if (isWhitespace(cp)) {
                spaceBefore = true
                index++
                continue
            }
            val kind = kindOf(cp)
            var end = index + 1
            if (kind != SegmentKind.WIDE) {
                while (end < cps.size && !isWhitespace(cps[end]) && kindOf(cps[end]) == kind) end++
            }
            segments.add(Segment(kind, cps.copyOfRange(index, end), spaceBefore))
            spaceBefore = false
            index = end
        }
        return segments
    }

    private fun kindOf(cp: Int): SegmentKind = when {
        cp > 0x7F -> SegmentKind.WIDE
        isAsciiAlphanumeric(cp) -> SegmentKind.ALPHANUMERIC
        else -> SegmentKind.PUNCTUATION
    }

    private fun render(
        segments: List<Segment>,
        split: Boolean,
        letterCase: LetterCase,
        ambiguousBoundary: Boolean,
    ): String {
        val sb = StringBuilder()
        var previous: SegmentKind? = null
        for (segment in segments) {
            if (segment.kind == SegmentKind.WIDE) {
                appendScalars(sb, segment.scalars)
                previous = SegmentKind.WIDE
                continue
            }
            val ambiguous = previous == null || (previous == SegmentKind.WIDE && !segment.spaceBefore)
            if (segment.spaceBefore || (ambiguous && ambiguousBoundary)) {
                sb.append(WORD_BOUNDARY.toChar())
            }
            if (segment.kind == SegmentKind.ALPHANUMERIC) {
                val pieces = casedPieces(segment.scalars, split, letterCase)
                for (i in pieces.indices) {
                    if (i > 0) sb.append(WORD_BOUNDARY.toChar())
                    appendScalars(sb, pieces[i])
                }
            } else {
                appendScalars(sb, segment.scalars)
            }
            previous = segment.kind
        }
        return sb.toString()
    }

    private fun appendScalars(
        sb: StringBuilder,
        cps: IntArray,
    ) {
        for (cp in cps) sb.appendCodePoint(cp)
    }

    fun splitPoints(cps: IntArray): List<Int> {
        val points = ArrayList<Int>()
        for (index in 1 until cps.size) {
            val a = cps[index - 1]
            val b = cps[index]
            if ((isAsciiLower(a) && isAsciiUpper(b)) ||
                (isAsciiLetter(a) && isAsciiDigit(b)) ||
                (isAsciiDigit(a) && isAsciiLetter(b))
            ) {
                points.add(index)
            }
        }
        return points
    }

    private fun casedPieces(
        cps: IntArray,
        split: Boolean,
        letterCase: LetterCase,
    ): List<IntArray> {
        val pieces =
            if (!split) {
                listOf(cps)
            } else {
                val bounds = ArrayList<Int>()
                bounds.add(0)
                bounds.addAll(splitPoints(cps))
                bounds.add(cps.size)
                (0 until bounds.size - 1).map { i -> cps.copyOfRange(bounds[i], bounds[i + 1]) }
            }
        return when (letterCase) {
            LetterCase.ORIGINAL -> pieces
            LetterCase.LOWER -> pieces.map { p -> IntArray(p.size) { asciiLower(p[it]) } }
            LetterCase.CAPITALIZED -> pieces.map { p -> IntArray(p.size) { i -> if (i == 0) asciiUpper(p[i]) else asciiLower(p[i]) } }
        }
    }

    fun isWhitespace(cp: Int): Boolean = Character.isWhitespace(cp) || Character.isSpaceChar(cp)

    fun isAsciiUpper(c: Int): Boolean = c in 0x41..0x5A

    fun isAsciiLower(c: Int): Boolean = c in 0x61..0x7A

    fun isAsciiDigit(c: Int): Boolean = c in 0x30..0x39

    fun isAsciiLetter(c: Int): Boolean = isAsciiUpper(c) || isAsciiLower(c)

    fun isAsciiAlphanumeric(c: Int): Boolean = isAsciiLetter(c) || isAsciiDigit(c)

    fun asciiLower(c: Int): Int = if (isAsciiUpper(c)) c + 0x20 else c

    fun asciiUpper(c: Int): Int = if (isAsciiLower(c)) c - 0x20 else c
}
