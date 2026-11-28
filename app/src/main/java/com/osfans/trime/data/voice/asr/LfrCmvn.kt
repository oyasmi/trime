/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import kotlin.math.min

/**
 * Cepstral Mean and Variance Normalization statistics: `out = (in + negMean) * invStddev`.
 * Loaded either from ONNX `metadata_props` (`neg_mean`, `inv_stddev`) or from Kaldi `am.mvn`.
 */
internal class CmvnStats(
    val negMean: FloatArray,
    val invStddev: FloatArray,
) {
    val dim: Int get() = negMean.size

    init {
        require(negMean.isNotEmpty() && negMean.size == invStddev.size) {
            "CMVN dimension mismatch: negMean=${negMean.size}, invStddev=${invStddev.size}"
        }
    }

    companion object {
        fun parseCommaSeparated(
            negMeanStr: String,
            invStddevStr: String,
        ): CmvnStats {
            val means = parseFloatList(negMeanStr)
            val vars = parseFloatList(invStddevStr)
            return CmvnStats(means, vars)
        }

        private fun parseFloatList(raw: String): FloatArray {
            val parts = raw.split(',').mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toFloatOrNull() }
            return parts.toFloatArray()
        }
    }
}

/**
 * Fused Low Frame Rate (LFR) stacking + CMVN normalization in a single flat allocation,
 * matching both `sherpa-onnx` (`ApplyLfr` + `ApplyCMVN`) and `voice-typer` (`applyLFRCMVNFlat`).
 */
internal object LfrCmvn {
    data class FlatLfrOutput(
        val data: FloatArray,
        val frameCount: Int,
        val featureDim: Int,
    )

    fun applyFlat(
        fbank: FloatArray,
        frameCount: Int,
        melDim: Int,
        windowSize: Int,
        windowShift: Int,
        cmvn: CmvnStats,
    ): FlatLfrOutput {
        val outDim = windowSize * melDim
        if (frameCount <= 0 || melDim <= 0 || windowSize <= 0 || windowShift <= 0) {
            return FlatLfrOutput(FloatArray(0), 0, outDim)
        }
        require(cmvn.dim >= outDim) {
            "CMVN dim (${cmvn.dim}) < LFR output dim ($outDim)"
        }

        val leftPad = (windowSize - 1) / 2
        val paddedT = frameCount + leftPad
        val framesLfr = (frameCount + windowShift - 1) / windowShift
        val out = FloatArray(framesLfr * outDim)
        val means = cmvn.negMean
        val vars = cmvn.invStddev

        for (i in 0 until framesLfr) {
            val start = i * windowShift
            val rowOffset = i * outDim
            for (k in 0 until windowSize) {
                val paddedIdx = min(start + k, paddedT - 1)
                val srcFrame = if (paddedIdx < leftPad) 0 else paddedIdx - leftPad
                val srcOffset = srcFrame * melDim
                val colOffset = k * melDim
                for (j in 0 until melDim) {
                    val d = colOffset + j
                    out[rowOffset + d] = (fbank[srcOffset + j] + means[d]) * vars[d]
                }
            }
        }
        return FlatLfrOutput(out, framesLfr, outDim)
    }
}
