/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Fixed-size (power-of-two) in-place iterative radix-2 complex FFT (bit-reversal + butterfly).
 *
 * Ported from voice-typer `windows/Asr/Rfft.cs`. Frame length is 400 (25ms @ 16kHz), padded to
 * 512, so twiddle factors and bit-reversal indices are precomputed once on construction.
 */
internal class Rfft(
    val length: Int,
) {
    private val log2n: Int
    private val cosTable: FloatArray
    private val sinTable: FloatArray
    private val bitReverse: IntArray

    init {
        require(length > 1 && (length and (length - 1)) == 0) {
            "length must be a power of 2 greater than 1, got $length"
        }
        log2n = log2(length.toDouble()).roundToInt()

        val half = length / 2
        cosTable = FloatArray(half)
        sinTable = FloatArray(half)
        for (k in 0 until half) {
            val angle = -2.0 * PI * k / length
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }

        bitReverse = IntArray(length) { reverseBits(it, log2n) }
    }

    /**
     * In-place forward DFT. [real] and [imag] must have size [length].
     * For purely real inputs, callers must clear [imag] to 0 before calling.
     */
    fun forward(
        real: FloatArray,
        imag: FloatArray,
    ) {
        val n = length
        require(real.size == n && imag.size == n) {
            "real/imag length must equal $n"
        }

        for (i in 0 until n) {
            val j = bitReverse[i]
            if (j > i) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }

        var size = 2
        while (size <= n) {
            val half = size / 2
            val tableStep = n / size
            var start = 0
            while (start < n) {
                var tableIndex = 0
                for (k in 0 until half) {
                    val c = cosTable[tableIndex]
                    val s = sinTable[tableIndex]
                    tableIndex += tableStep

                    val evenIdx = start + k
                    val oddIdx = evenIdx + half

                    val oddReal = real[oddIdx] * c - imag[oddIdx] * s
                    val oddImag = real[oddIdx] * s + imag[oddIdx] * c

                    val evenReal = real[evenIdx]
                    val evenImag = imag[evenIdx]

                    real[evenIdx] = evenReal + oddReal
                    imag[evenIdx] = evenImag + oddImag
                    real[oddIdx] = evenReal - oddReal
                    imag[oddIdx] = evenImag - oddImag
                }
                start += size
            }
            size = size shl 1
        }
    }

    private fun reverseBits(
        value: Int,
        bits: Int,
    ): Int {
        var v = value
        var result = 0
        repeat(bits) {
            result = (result shl 1) or (v and 1)
            v = v ushr 1
        }
        return result
    }
}
