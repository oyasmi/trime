/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr.hotword

import com.osfans.trime.data.voice.vocab.VocabularyConfig
import com.osfans.trime.data.voice.vocab.VocabularyEntry
import com.osfans.trime.data.voice.vocab.VoiceVocabularyBias
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.FloatBuffer

@Serializable
private data class HotwordFixture(
    val tokens: List<String>,
    val floor: Float,
    val cases: List<HotwordCase>,
)

@Serializable
private data class HotwordCase(
    val name: String,
    val preset: String,
    val hotwords: List<List<String>>,
    val frames: List<Map<String, Float>>,
    val expected: List<String>,
    @SerialName("expected_hits") val expectedHits: Int,
)

class HotwordDecodingTest :
    StringSpec({
        val json = Json { ignoreUnknownKeys = true }

        "passes all shared cross-platform cases in ctc_hotword_cases.json" {
            val raw =
                requireNotNull(HotwordDecodingTest::class.java.getResourceAsStream("/voice/ctc_hotword_cases.json"))
                    .use { it.bufferedReader().readText() }
            val fixture = json.decodeFromString<HotwordFixture>(raw)
            val tokenToId = fixture.tokens.withIndex().associate { (idx, tok) -> tok to idx }
            val classes = CtcPrefixBeamSearch.TokenClasses(fixture.tokens)

            for (tc in fixture.cases) {
                val bias =
                    when (tc.preset.lowercase()) {
                        "light" -> VoiceVocabularyBias.LIGHT
                        "strong" -> VoiceVocabularyBias.STRONG
                        else -> VoiceVocabularyBias.STANDARD
                    }
                val params = CtcPrefixBeamSearch.Parameters.preset(bias)!!
                val seqs = tc.hotwords.map { hw -> hw.map { tokenToId[it]!! }.toIntArray() }
                val graph = ContextGraph(seqs, params.perTokenBias, params.maxScoredDepth)

                val numFrames = tc.frames.size
                val vocabSize = fixture.tokens.size
                val logitsArr = FloatArray(numFrames * vocabSize) { fixture.floor }
                for (t in 0 until numFrames) {
                    val base = t * vocabSize
                    for ((tok, score) in tc.frames[t]) {
                        logitsArr[base + tokenToId[tok]!!] = score
                    }
                }

                val result =
                    CtcPrefixBeamSearch.decode(
                        logits = FloatBuffer.wrap(logitsArr),
                        numFrames = numFrames,
                        vocabSize = vocabSize,
                        graph = graph,
                        classes = classes,
                        parameters = params,
                    )
                result.tokens.map { fixture.tokens[it] } shouldBe tc.expected
                result.hotwordHits shouldBe tc.expectedHits
            }
        }

        "HotwordCompiler compiles multi-token terms and marks single-token terms as TOO_SHORT" {
            val tokens = listOf("<unk>", "<s>", "</s>", "张", "三", "丰", "▁Claude", "▁Cl", "aude")
            val trie = TokenTrie(tokens)
            val vocab =
                VocabularyConfig(
                    bias = VoiceVocabularyBias.STANDARD,
                    entries =
                    listOf(
                        VocabularyEntry("张三丰"),
                        VocabularyEntry("Claude"),
                    ),
                )
            val compiled = HotwordCompiler.compile(vocab, trie)
            compiled.report.entries shouldBe
                listOf(
                    "张三丰" to HotwordCompileReport.Status.BIASED,
                    "Claude" to HotwordCompileReport.Status.TOO_SHORT,
                )
            compiled.sequences.size shouldBe 1
            compiled.sequences[0].toList() shouldBe listOf(3, 4, 5)
        }
    })
