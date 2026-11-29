/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.osfans.trime.data.voice.SenseVoiceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

interface VoiceRecorder {
    fun requestStop()

    /**
     * [onFirstSample] and [onAmplitude] are invoked on the recording thread, *not* the caller's
     * thread — marshal back yourself before touching anything thread-confined (UI included).
     *
     * @param onFirstSample invoked once real audio starts flowing — the hardware has ~100-200ms
     *   of start-up latency, and a waveform that animates before that point makes it look like
     *   the app isn't actually listening yet.
     * @param onAmplitude invoked with a roughly 0..1 amplitude, throttled to ~20fps.
     * @return the recorded samples (range roughly -1..1), or `null` if the microphone couldn't
     *   be opened at all (permission denied, device busy, …).
     */
    suspend fun record(
        maxDurationMs: Long,
        onFirstSample: () -> Unit,
        onAmplitude: (Float) -> Unit,
    ): FloatArray?
}

/**
 * Records mono 16kHz PCM16 audio into memory (never to disk) until [requestStop] is called or
 * [maxDurationMs] elapses.
 *
 * A single [record] call is meant to back exactly one voice input session: launch it in a
 * coroutine, call [requestStop] from the gesture-release handler, and await its result.
 */
class AudioRecorder : VoiceRecorder {
    private val hardwareMutex = Mutex()

    @Volatile
    private var activeStopFlag: AtomicBoolean? = null

    override fun requestStop() {
        activeStopFlag?.set(true)
    }

    @SuppressLint("MissingPermission") // caller is responsible for checking RECORD_AUDIO first
    override suspend fun record(
        maxDurationMs: Long,
        onFirstSample: () -> Unit,
        onAmplitude: (Float) -> Unit,
    ): FloatArray? {
        // Allocate a fresh per-session stop token *before* possibly suspending on Dispatchers.IO,
        // so a fast release that calls `requestStop()` before the worker starts is never lost and
        // a rapid cancel -> restart never shares a mutable flag with the previous recording.
        val stopFlag = AtomicBoolean(false)
        activeStopFlag = stopFlag

        return withContext(Dispatchers.IO) {
            // Serialize AudioRecord acquire/release so a rapid restart never collides with the
            // previous AudioRecord still tearing down on an IO thread.
            hardwareMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (stopFlag.get()) return@withLock FloatArray(0)

                val sampleRate = SenseVoiceEngine.SAMPLE_RATE
                val minBufferBytes =
                    AudioRecord.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    )
                if (minBufferBytes <= 0) {
                    Timber.e("AudioRecord.getMinBufferSize failed: $minBufferBytes")
                    return@withLock null
                }
                val bufferBytes = minBufferBytes * 2

                val audioRecord =
                    createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sampleRate, bufferBytes)
                        ?: createAudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, bufferBytes)
                if (audioRecord == null) {
                    Timber.e("Failed to create AudioRecord with any audio source")
                    return@withLock null
                }

                val maxSamples = (maxDurationMs * sampleRate / 1000L).toInt().coerceAtLeast(1)
                // Grow dynamically in 1-second PCM16 chunks (~32 KB each) instead of preallocating
                // a full FloatArray(maxSamples) upfront: a 2-second utterance uses ~64 KB instead
                // of 3.84-7.68 MB, and all allocations sit inside try/finally so AudioRecord is
                // always released even under OOM.
                val chunkSize = sampleRate
                val chunks = ArrayList<ShortArray>()
                var currentChunk = ShortArray(chunkSize.coerceAtMost(maxSamples))
                var chunkOffset = 0
                var totalSamples = 0
                var readFailed = false

                try {
                    var firstSampleReported = false
                    var lastAmplitudeReportAtMs = 0L
                    val readBuffer = ShortArray(bufferBytes / 2)

                    audioRecord.startRecording()
                    while (!stopFlag.get() && totalSamples < maxSamples) {
                        // Cooperate with coroutine cancellation (`sessionJob.cancel()` on an explicit
                        // cancel): without this the loop only ever stops on `stopFlag` or the time cap.
                        currentCoroutineContext().ensureActive()
                        val n = audioRecord.read(readBuffer, 0, readBuffer.size)
                        if (n < 0) {
                            Timber.e("AudioRecord.read failed with code $n")
                            readFailed = true
                            break
                        }
                        if (n == 0) continue

                        if (!firstSampleReported) {
                            firstSampleReported = true
                            onFirstSample()
                        }

                        var sumSquares = 0.0
                        val countToCopy = n.coerceAtMost(maxSamples - totalSamples)
                        var srcPos = 0
                        var remaining = countToCopy
                        while (remaining > 0) {
                            val space = currentChunk.size - chunkOffset
                            if (space == 0) {
                                chunks.add(currentChunk)
                                val nextCap = chunkSize.coerceAtMost(maxSamples - totalSamples)
                                currentChunk = ShortArray(nextCap)
                                chunkOffset = 0
                            }
                            val step = remaining.coerceAtMost(currentChunk.size - chunkOffset)
                            System.arraycopy(readBuffer, srcPos, currentChunk, chunkOffset, step)
                            chunkOffset += step
                            srcPos += step
                            totalSamples += step
                            remaining -= step
                        }

                        for (i in 0 until countToCopy) {
                            val f = readBuffer[i] / 32768f
                            sumSquares += f.toDouble() * f.toDouble()
                        }
                        val now = System.currentTimeMillis()
                        if (countToCopy > 0 && now - lastAmplitudeReportAtMs >= 50) {
                            lastAmplitudeReportAtMs = now
                            val rms = sqrt(sumSquares / countToCopy).toFloat()
                            onAmplitude(rms.coerceIn(0f, 1f))
                        }
                    }
                } finally {
                    runCatching { audioRecord.stop() }
                    audioRecord.release()
                }

                if (readFailed && totalSamples == 0) {
                    return@withLock null
                }

                val samples = FloatArray(totalSamples)
                var outIdx = 0
                for (chunk in chunks) {
                    for (s in chunk) {
                        samples[outIdx++] = s / 32768f
                    }
                }
                for (i in 0 until chunkOffset) {
                    samples[outIdx++] = currentChunk[i] / 32768f
                }
                samples
            }
        }
    }

    private fun createAudioRecord(
        audioSource: Int,
        sampleRate: Int,
        bufferBytes: Int,
    ): AudioRecord? = try {
        val record =
            AudioRecord(
                audioSource,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
        if (record.state == AudioRecord.STATE_INITIALIZED) {
            record
        } else {
            record.release()
            null
        }
    } catch (t: Exception) {
        Timber.w(t, "Failed to create AudioRecord with source=$audioSource")
        null
    }
}
