/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.vocab

import com.osfans.trime.data.voice.AcousticHint
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class VocabFixture(
    val groups: List<VocabGroup>,
)

@Serializable
private data class VocabGroup(
    val name: String,
    val vocabulary: List<VocabEntryDto>,
    val cases: List<VocabCase>,
)

@Serializable
private data class VocabEntryDto(
    val term: String,
    val aliases: List<String> = emptyList(),
)

@Serializable
private data class VocabCase(
    val input: String,
    val expected: String,
)

class VocabularyReplacerTest :
    StringSpec({
        val json = Json { ignoreUnknownKeys = true }

        "passes all shared cross-platform cases in vocabulary_cases.json" {
            val raw =
                requireNotNull(VocabularyReplacerTest::class.java.getResourceAsStream("/voice/vocabulary_cases.json"))
                    .use { it.bufferedReader().readText() }
            val fixture = json.decodeFromString<VocabFixture>(raw)
            for (group in fixture.groups) {
                val config =
                    VocabularyConfig(
                        entries = group.vocabulary.map { VocabularyEntry(it.term, it.aliases) },
                    ).validated()
                val replacer = VocabularyReplacer(config)
                for (tc in group.cases) {
                    replacer.apply(tc.input) shouldBe tc.expected
                }
            }
        }

        "reconcileHints drops replaced surfaces, protects exact terms, normalizes aliases, and strips unsafe tags" {
            val vocab =
                VocabularyConfig(
                    entries =
                    listOf(
                        VocabularyEntry("Claude", listOf("克劳德")),
                        VocabularyEntry("Trime", listOf("同文")),
                    ),
                )
            val replacer = VocabularyReplacer(vocab)
            val replaced = replacer.apply("用克劳德和Trime做密等测试")
            replaced shouldBe "用Claude和Trime做密等测试"

            val rawHints =
                listOf(
                    // surface disappeared after replacement -> dropped
                    AcousticHint("克劳德", listOf("克拉德"), 0.4),
                    // surface is exact term -> protected & dropped
                    AcousticHint("Trime", listOf("Try"), 0.5),
                    // normal hint with alias in alternative -> normalized & deduplicated
                    AcousticHint("密等", listOf("幂等", "克劳德", "Claude", "bad<tag>"), 0.6),
                )
            val reconciled = replacer.reconcileHints(rawHints, replaced)
            reconciled.droppedByVocab shouldBe 2
            reconciled.active shouldBe listOf(AcousticHint("密等", listOf("幂等", "Claude"), 0.6))
        }

        "VocabularyConfig.parseText parses mobile multi-line format with ASCII and CJK delimiters" {
            val parsed =
                VocabularyConfig.parseText(
                    """
                    # comment
                    Claude: 克劳德, 克拉德
                    Trime：同文、小企鹅
                    VoiceTyper
                    """.trimIndent(),
                    bias = VoiceVocabularyBias.STANDARD,
                )
            parsed.bias shouldBe VoiceVocabularyBias.STANDARD
            parsed.biasesRecognition shouldBe true
            parsed.entries shouldBe
                listOf(
                    VocabularyEntry("Claude", listOf("克劳德", "克拉德")),
                    VocabularyEntry("Trime", listOf("同文", "小企鹅")),
                    VocabularyEntry("VoiceTyper", emptyList()),
                )
            VocabularyConfig.parseText(parsed.toText(), bias = VoiceVocabularyBias.STANDARD) shouldBe parsed
        }

        "linear NFA handles pathological alternating hyphen pattern without backtracking hang" {
            val pattern = (1..30).joinToString("-") { "a" } + "-b"
            val replacer = VocabularyReplacer(VocabularyConfig(entries = listOf(VocabularyEntry(pattern))))
            val input = "a".repeat(30) + "c"
            replacer.apply(input) shouldBe input
        }

        "toStoredJson and parseText preserve colons, leading hash, and commas losslessly" {
            val original =
                VocabularyConfig(
                    bias = VoiceVocabularyBias.STRONG,
                    entries =
                    listOf(
                        VocabularyEntry("std::vector", listOf("标准向量", "vector")),
                        VocabularyEntry("#define", listOf("井号define")),
                        VocabularyEntry("16:9", emptyList()),
                        VocabularyEntry("http://localhost:8080", listOf("本地服务")),
                    ),
                ).validated()

            val stored = original.toStoredJson()
            val reloaded = VocabularyConfig.parseText(stored, bias = VoiceVocabularyBias.STRONG)
            reloaded shouldBe original
        }

        "cachedFor reuses replacer for equal vocabulary configs" {
            val cfg = VocabularyConfig(entries = listOf(VocabularyEntry("Claude", listOf("克劳德"))))
            val r1 = VocabularyReplacer.cachedFor(cfg)
            val r2 = VocabularyReplacer.cachedFor(cfg.copy())
            (r1 === r2) shouldBe true
        }
    })
