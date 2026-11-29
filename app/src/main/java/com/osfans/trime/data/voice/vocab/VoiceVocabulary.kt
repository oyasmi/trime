/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.vocab

import androidx.annotation.StringRes
import com.osfans.trime.R
import com.osfans.trime.data.prefs.PreferenceDelegateEnum
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Recognition hotword biasing strength (VOC-D5).
 * Defaults to [STANDARD] so hotword biasing is active out of the box once the user adds entries.
 */
enum class VoiceVocabularyBias(
    @StringRes override val stringRes: Int,
) : PreferenceDelegateEnum {
    OFF(R.string.voice_vocab_bias_off),
    LIGHT(R.string.voice_vocab_bias_light),
    STANDARD(R.string.voice_vocab_bias_standard),
    STRONG(R.string.voice_vocab_bias_strong),
}

@Serializable
data class VocabularyEntry(
    val term: String,
    val aliases: List<String> = emptyList(),
)

/**
 * Custom vocabulary configuration (VOC-1).
 * Entries are validated (trimmed, deduplicated, merged by case-insensitive term, bounded).
 */
data class VocabularyConfig(
    val bias: VoiceVocabularyBias = VoiceVocabularyBias.STANDARD,
    val entries: List<VocabularyEntry> = emptyList(),
) {
    val biasesRecognition: Boolean
        get() = bias != VoiceVocabularyBias.OFF && entries.isNotEmpty()

    fun validated(): VocabularyConfig {
        val merged = ArrayList<Pair<String, MutableList<String>>>()
        val indexByKey = HashMap<String, Int>()

        for (entry in entries) {
            val term = normalizeSurface(entry.term)
            if (term.isEmpty()) continue
            val normAliases = entry.aliases.map { normalizeSurface(it) }
            val key = term.lowercase()
            val existingIdx = indexByKey[key]
            if (existingIdx != null) {
                merged[existingIdx].second.addAll(normAliases)
            } else {
                indexByKey[key] = merged.size
                merged.add(term to normAliases.toMutableList())
            }
        }

        val cleaned = ArrayList<VocabularyEntry>(merged.size.coerceAtMost(MAX_ENTRIES))
        for ((term, rawAliases) in merged) {
            if (cleaned.size >= MAX_ENTRIES) break
            val seen = HashSet<String>()
            seen.add(term.lowercase())
            val kept = ArrayList<String>()
            for (alias in rawAliases) {
                if (alias.isEmpty()) continue
                if (seen.add(alias.lowercase())) {
                    kept.add(alias)
                    if (kept.size >= MAX_ALIASES_PER_ENTRY) break
                }
            }
            cleaned.add(VocabularyEntry(term, kept))
        }
        return VocabularyConfig(bias = bias, entries = cleaned)
    }

    /** Serializes entries back into the canonical one-entry-per-line text format. */
    fun toText(): String = entries.joinToString("\n") { entry ->
        if (entry.aliases.isEmpty()) {
            entry.term
        } else {
            "${entry.term}: ${entry.aliases.joinToString(", ")}"
        }
    }

    /**
     * Lossless JSON serialization for preference storage so terms containing `:`, `：`, commas,
     * or leading `#` (e.g. `std::vector`, `#define`, `16:9`) survive save/reload without
     * colliding with the legacy line-based delimiter syntax.
     */
    fun toStoredJson(): String = if (entries.isEmpty()) "" else STORAGE_JSON.encodeToString(entries)

    companion object {
        const val MAX_ENTRIES = 200
        const val MAX_ALIASES_PER_ENTRY = 10
        const val MAX_SURFACE_LENGTH = 50

        val EMPTY = VocabularyConfig()

        private val STORAGE_JSON = Json { ignoreUnknownKeys = true }

        /**
         * Parses stored vocabulary from either lossless JSON array format (produced by
         * [toStoredJson]) or the legacy user-editable multi-line format:
         * - One entry per line
         * - `Term` or `Term: alias1, alias2` (also accepts fullwidth `：` and `、` / `，`)
         * - Blank lines and `#` comment lines are ignored
         */
        fun parseText(
            raw: String,
            bias: VoiceVocabularyBias = VoiceVocabularyBias.STANDARD,
        ): VocabularyConfig {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return VocabularyConfig(bias = bias, entries = emptyList())
            if (trimmed.startsWith("[")) {
                val decoded = runCatching { STORAGE_JSON.decodeFromString<List<VocabularyEntry>>(trimmed) }.getOrNull()
                if (decoded != null) {
                    return VocabularyConfig(bias = bias, entries = decoded).validated()
                }
            }
            val entries = ArrayList<VocabularyEntry>()
            for (rawLine in trimmed.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val colonIdx = line.indexOfFirst { it == ':' || it == '：' }
                if (colonIdx < 0) {
                    entries.add(VocabularyEntry(line))
                } else {
                    val term = line.substring(0, colonIdx).trim()
                    val aliasesPart = line.substring(colonIdx + 1)
                    val aliases =
                        aliasesPart
                            .split(',', '，', '、', ';', '；')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                    if (term.isNotEmpty()) {
                        entries.add(VocabularyEntry(term, aliases))
                    }
                }
            }
            return VocabularyConfig(bias = bias, entries = entries).validated()
        }

        private fun normalizeSurface(raw: String): String {
            val collapsed = raw.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }.joinToString(" ")
            val cps = collapsed.codePoints().toArray()
            if (cps.size <= MAX_SURFACE_LENGTH) return collapsed
            return String(cps, 0, MAX_SURFACE_LENGTH).trim()
        }

        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
