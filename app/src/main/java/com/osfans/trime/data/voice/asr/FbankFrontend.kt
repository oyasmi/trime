/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

internal data class FbankOptions(
    val sampleRate: Double = 16_000.0,
    val frameLengthMs: Double = 25.0,
    val frameShiftMs: Double = 10.0,
    val numMelBins: Int = 80,
    val lowFreq: Double = 20.0,
    /** 0 means Nyquist (sampleRate / 2). */
    val highFreq: Double = 0.0,
    val preemphCoeff: Double = 0.97,
    val removeDcOffset: Boolean = true,
)

/**
 * Kaldi-compatible log-mel filterbank frontend aligned with `kaldi_native_fbank` and
 * voice-typer `FbankFrontend` (zero per-frame heap allocations via [computeFlat]).
 */
internal class FbankFrontend(
    private val opts: FbankOptions = FbankOptions(),
) {
    val frameLength: Int = (opts.frameLengthMs * opts.sampleRate / 1000.0).roundToInt()
    val frameShift: Int = (opts.frameShiftMs * opts.sampleRate / 1000.0).roundToInt()
    val numMelBins: Int = opts.numMelBins

    private val fftSize: Int
    private val window: FloatArray
    private val melFilters: Array<FloatArray>
    private val melBinLo: IntArray
    private val melBinHi: IntArray
    private val fft: Rfft

    init {
        var n = 1
        while (n < frameLength) n = n shl 1
        fftSize = n
        fft = Rfft(n)

        val denom = (frameLength - 1).toDouble()
        window = FloatArray(frameLength) { i ->
            (0.54 - 0.46 * cos(2.0 * PI * i / denom)).toFloat()
        }

        val nyquist = opts.sampleRate / 2.0
        val highFreq = if (opts.highFreq > 0.0) opts.highFreq else nyquist
        val melLow = melScale(opts.lowFreq)
        val melHigh = melScale(highFreq)
        val melFreqDelta = (melHigh - melLow) / (numMelBins + 1)

        val numFftBins = fftSize / 2
        val fftBinWidth = opts.sampleRate / fftSize

        melFilters = Array(numMelBins) { FloatArray(0) }
        melBinLo = IntArray(numMelBins)
        melBinHi = IntArray(numMelBins) { -1 }

        for (bin in 0 until numMelBins) {
            val leftMel = melLow + bin * melFreqDelta
            val centerMel = melLow + (bin + 1) * melFreqDelta
            val rightMel = melLow + (bin + 2) * melFreqDelta

            val tmp = FloatArray(numFftBins)
            var firstIndex = -1
            var lastIndex = -1
            for (fftBin in 0 until numFftBins) {
                val freq = fftBin * fftBinWidth
                val mel = melScale(freq)
                if (mel <= leftMel || mel >= rightMel) continue
                val weight =
                    if (mel <= centerMel) {
                        (mel - leftMel) / (centerMel - leftMel)
                    } else {
                        (rightMel - mel) / (rightMel - centerMel)
                    }
                tmp[fftBin] = weight.toFloat()
                if (firstIndex == -1) firstIndex = fftBin
                lastIndex = fftBin
            }
            if (firstIndex == -1) {
                melBinLo[bin] = 0
                melBinHi[bin] = -1
                melFilters[bin] = FloatArray(0)
            } else {
                val span = lastIndex - firstIndex + 1
                melBinLo[bin] = firstIndex
                melBinHi[bin] = lastIndex
                melFilters[bin] = tmp.copyOfRange(firstIndex, firstIndex + span)
            }
        }
    }

    data class FlatFeatures(
        val data: FloatArray,
        val frameCount: Int,
        val melDim: Int,
    )

    /**
     * Computes row-major `[frameCount * numMelBins]` log-mel features with zero per-frame allocations.
     *
     * @param waveform mono 16kHz float32 samples in `[-1, 1]`.
     * @param scaleToInt16 true when model metadata `normalize_samples == 0` (SenseVoice default:
     *   scales samples by 32768f to match `kaldi_native_fbank` / FunASR).
     */
    fun computeFlat(
        waveform: FloatArray,
        scaleToInt16: Boolean = true,
    ): FlatFeatures {
        val n = waveform.size
        if (n < frameLength) return FlatFeatures(FloatArray(0), 0, numMelBins)

        val numFrames = (n - frameLength) / frameShift + 1
        val output = FloatArray(numFrames * numMelBins)
        val real = FloatArray(fftSize)
        val imag = FloatArray(fftSize)
        val scale = if (scaleToInt16) 32768.0f else 1.0f
        val coeff = opts.preemphCoeff.toFloat()

        for (f in 0 until numFrames) {
            val start = f * frameShift
            for (i in 0 until frameLength) {
                real[i] = waveform[start + i] * scale
            }
            for (i in frameLength until fftSize) real[i] = 0f
            imag.fill(0f)

            if (opts.removeDcOffset) {
                var mean = 0f
                for (i in 0 until frameLength) mean += real[i]
                mean /= frameLength
                for (i in 0 until frameLength) real[i] -= mean
            }

            if (coeff != 0f) {
                for (i in frameLength - 1 downTo 1) {
                    real[i] -= coeff * real[i - 1]
                }
                real[0] -= coeff * real[0]
            }

            for (i in 0 until frameLength) {
                real[i] *= window[i]
            }

            fft.forward(real, imag)

            val frameOffset = f * numMelBins
            for (bin in 0 until numMelBins) {
                val lo = melBinLo[bin]
                val hi = melBinHi[bin]
                if (hi < lo) continue
                val weights = melFilters[bin]
                var sum = 0f
                for (k in lo..hi) {
                    val power = real[k] * real[k] + imag[k] * imag[k]
                    sum += power * weights[k - lo]
                }
                output[frameOffset + bin] = ln(max(sum, LOG_FLOOR))
            }
        }
        return FlatFeatures(output, numFrames, numMelBins)
    }

    companion object {
        const val MINIMUM_SAMPLES = 400

        /** Matches `std::numeric_limits<float>::epsilon()` in `kaldi_native_fbank`. */
        private const val LOG_FLOOR = 1.1920929e-7f

        private fun melScale(freq: Double): Double = 1127.0 * ln(1.0 + freq / 700.0)
    }
}
