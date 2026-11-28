/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import com.osfans.trime.data.voice.TextPostProcessor
import com.osfans.trime.data.voice.asr.hotword.ContextGraph
import com.osfans.trime.data.voice.asr.hotword.CtcPrefixBeamSearch
import com.osfans.trime.data.voice.vocab.VoiceVocabularyBias
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.FloatBuffer

@Serializable
private data class HintsFixture(
    val tokens: List<String>,
    val floor: Float,
    @SerialName("margin_threshold") val marginThreshold: Double,
    val cases: List<HintsCase>,
)

@Serializable
private data class HintsCase(
    val name: String,
    val mode: String,
    val preset: String? = null,
    val hotwords: List<List<String>> = emptyList(),
    val frames: List<Map<String, Float>>,
    @SerialName("expected_text") val expectedText: String,
    @SerialName("expected_hints") val expectedHints: List<ExpectedHint>,
)

@Serializable
private data class ExpectedHint(
    val surface: String,
    val alternatives: List<String>,
)

class AcousticHintExtractorTest :
    StringSpec({
        val json = Json { ignoreUnknownKeys = true }

        "passes all shared cross-platform cases in asr_hints_cases.json" {
            val raw =
                requireNotNull(AcousticHintExtractorTest::class.java.getResourceAsStream("/voice/asr_hints_cases.json"))
                    .use { it.bufferedReader().readText() }
            val fixture = json.decodeFromString<HintsFixture>(raw)
            val tokenToId = fixture.tokens.withIndex().associate { (idx, tok) -> tok to idx }
            val metadata = AcousticHintExtractor.TokenMetadata(fixture.tokens)
            val params = AcousticHintExtractor.Parameters(marginThreshold = fixture.marginThreshold)
            val classes = CtcPrefixBeamSearch.TokenClasses(fixture.tokens)

            for (tc in fixture.cases) {
                val numFrames = tc.frames.size
                val vocabSize = fixture.tokens.size
                val logitsArr = FloatArray(numFrames * vocabSize) { fixture.floor }
                for (t in 0 until numFrames) {
                    val base = t * vocabSize
                    for ((tok, score) in tc.frames[t]) {
                        val id = requireNotNull(tokenToId[tok]) { "Unknown token $tok in case ${tc.name}" }
                        logitsArr[base + id] = score
                    }
                }
                val logits = FloatBuffer.wrap(logitsArr)

                val (ids, aligned) =
                    if (tc.mode == "beam") {
                        val bias =
                            when (tc.preset?.lowercase()) {
                                "light" -> VoiceVocabularyBias.LIGHT
                                "strong" -> VoiceVocabularyBias.STRONG
                                else -> VoiceVocabularyBias.STANDARD
                            }
                        val beamParams = CtcPrefixBeamSearch.Parameters.preset(bias)!!
                        val seqs = tc.hotwords.map { hw -> hw.map { tokenToId[it]!! }.toIntArray() }
                        val graph = ContextGraph(seqs, beamParams.perTokenBias, beamParams.maxScoredDepth)
                        val beam = CtcPrefixBeamSearch.decode(logits, numFrames, vocabSize, graph, classes, beamParams)
                        val forced =
                            AcousticHintExtractor.forcedAlign(
                                logits = logits,
                                numFrames = numFrames,
                                vocabSize = vocabSize,
                                tokens = beam.tokens,
                                tokenStrings = fixture.tokens,
                                graph = graph,
                            )!!
                        beam.tokens to forced
                    } else {
                        val greedy = CtcDecoder.greedyAlignedTokens(logits, numFrames, vocabSize, fixture.tokens)
                        greedy.ids to greedy.aligned
                    }

                val fullText = TextPostProcessor.process(CtcDecoder.tokensToRawText(ids, fixture.tokens), trimTrailingPunctuation = false)
                fullText shouldBe tc.expectedText

                val hints =
                    AcousticHintExtractor.extract(
                        logits = logits,
                        numFrames = numFrames,
                        vocabSize = vocabSize,
                        aligned = aligned,
                        fullText = fullText,
                        metadata = metadata,
                        parameters = params,
                    )

                hints.map { ExpectedHint(it.surface, it.alternatives) } shouldBe tc.expectedHints
            }
        }

        "returns empty hints safely when logits contain NaN" {
            val tokens = listOf("<unk>", "<s>", "</s>", "密", "幂", "等")
            val metadata = AcousticHintExtractor.TokenMetadata(tokens)
            val logitsArr = FloatArray(2 * tokens.size) { -20f }
            logitsArr[3] = 0f
            logitsArr[4] = Float.NaN
            logitsArr[tokens.size + 5] = 0f
            val aligned = listOf(AlignedToken(3, 0, false), AlignedToken(5, 1, false))

            val hints =
                AcousticHintExtractor.extract(
                    logits = FloatBuffer.wrap(logitsArr),
                    numFrames = 2,
                    vocabSize = tokens.size,
                    aligned = aligned,
                    fullText = "密等",
                    metadata = metadata,
                )
            hints shouldBe emptyList()
        }
    })
