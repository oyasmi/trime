/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.shouldBe
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln

class FbankParityTest :
    StringSpec({
        fun readFloatResource(name: String): FloatArray {
            val stream =
                requireNotNull(FbankParityTest::class.java.getResourceAsStream("/voice/$name")) {
                    "Missing test fixture: /voice/$name"
                }
            val bytes = stream.use { it.readBytes() }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(buf.remaining()).also { buf.get(it) }
        }

        "FbankFrontend matches voice-typer / kaldi_native_fbank reference fixture within 1e-3" {
            val input = readFloatResource("fbank_input.f32")
            val reference = readFloatResource("fbank_reference.f32")
            input.size shouldBe 10_080
            reference.size shouldBe 61 * 80

            val frontend = FbankFrontend()
            val actual = frontend.computeFlat(input, scaleToInt16 = true)
            actual.frameCount shouldBe 61
            actual.melDim shouldBe 80
            actual.data.size shouldBe reference.size

            var maxDiff = 0f
            for (i in reference.indices) {
                val diff = abs(actual.data[i] - reference[i])
                if (diff > maxDiff) maxDiff = diff
            }
            maxDiff shouldBeLessThan 1e-3f
        }

        "all-zero waveform produces log(FLT_EPSILON) floor" {
            val frontend = FbankFrontend()
            val out = frontend.computeFlat(FloatArray(800), scaleToInt16 = true)
            out.frameCount shouldBe 3
            val expected = ln(1.1920929e-7f)
            for (v in out.data) {
                abs(v - expected) shouldBeLessThan 1e-4f
            }
        }

        "LfrCmvn.applyFlat stacks m=7 n=6 frames with left/right edge padding and applies CMVN" {
            val melDim = 2
            val frameCount = 7
            val fbank = FloatArray(frameCount * melDim) { it.toFloat() }
            val means = FloatArray(7 * melDim) { 1f }
            val vars = FloatArray(7 * melDim) { 2f }
            val out = LfrCmvn.applyFlat(fbank, frameCount, melDim, windowSize = 7, windowShift = 6, cmvn = CmvnStats(means, vars))

            out.frameCount shouldBe 2
            out.featureDim shouldBe 14
            // Frame 0: leftPad=3 copies of frame 0 [0,1], then frames 0,1,2,3
            out.data[0] shouldBe (0f + 1f) * 2f
            out.data[1] shouldBe (1f + 1f) * 2f
            out.data[6] shouldBe (0f + 1f) * 2f
            out.data[8] shouldBe (2f + 1f) * 2f
            // Frame 1: starts at padded index 6 => srcFrame 3..6, then repeats last frame 6
            val row1 = 14
            out.data[row1 + 0] shouldBe (6f + 1f) * 2f
            out.data[row1 + 12] shouldBe (12f + 1f) * 2f
        }

        "TokensLoader parses tokens.txt preserving SentencePiece word boundary and spaces" {
            val parsed =
                TokensLoader.parse(
                    """
                    <unk> 0
                    <s> 1
                    </s> 2
                    ▁hello 3
                    <|zh|> 4
                    """.trimIndent(),
                )
            parsed shouldBe listOf("<unk>", "<s>", "</s>", "▁hello", "<|zh|>")
        }
    })
