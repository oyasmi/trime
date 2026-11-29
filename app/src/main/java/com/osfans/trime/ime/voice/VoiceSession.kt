/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import com.osfans.trime.data.voice.AcousticHint
import com.osfans.trime.data.voice.RecognitionEngine
import com.osfans.trime.data.voice.RecognitionResult
import com.osfans.trime.data.voice.SenseVoiceEngine
import com.osfans.trime.data.voice.TextPostProcessor
import com.osfans.trime.data.voice.VoiceModelVariant
import com.osfans.trime.data.voice.vocab.VocabularyConfig
import com.osfans.trime.data.voice.vocab.VocabularyReplacer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Orchestrates one hold-to-talk (or tap-to-toggle) voice input attempt: record → recognize →
 * optionally correct → hand the final text to the caller. Readiness gating that depends on
 * Android state the session shouldn't need to know about — model installed?, microphone
 * permission?, is this a password field? — is the caller's job (see `VoiceInputDelegate`); by
 * the time [start] is called, this session assumes recording is allowed to proceed.
 *
 * Every external entry point is a no-op unless the session is in the state it expects, so
 * double-taps / stray callbacks after cancellation can never corrupt the state machine (see
 * doc/voice-input-design.md §5.2's invariants, exercised by `VoiceSessionTest`).
 */
class VoiceSession(
    private val scope: CoroutineScope,
    private val engine: RecognitionEngine,
    private val recorder: VoiceRecorder,
    private val audioFocus: AudioFocusController,
    /** Must never throw and must never return a blank string — see `LlmCorrector` for why. */
    private val correct: suspend (text: String, glossary: List<String>, hints: List<AcousticHint>) -> String,
    private val onStateChange: (VoiceSessionState) -> Unit,
    /** Final text to commit. Never called with a blank string. */
    private val onResult: (String) -> Unit,
    private val onMaxDurationReached: () -> Unit,
) {
    data class Config(
        val variant: VoiceModelVariant,
        val language: String,
        val itn: Boolean,
        val numThreads: Int,
        val maxDurationMs: Long,
        val trimTrailingPunct: Boolean,
        val llmEnabled: Boolean,
        val unloadImmediatelyAfter: Boolean,
        val vocabulary: VocabularyConfig = VocabularyConfig.EMPTY,
        val keepAliveMinutes: Int = if (unloadImmediatelyAfter) 0 else 5,
    )

    /** Why a recording was discarded without ever reaching recognition. Internal to this class. */
    private sealed interface DiscardReason {
        data object Cancelled : DiscardReason

        data object TooShort : DiscardReason

        data object AudioFailure : DiscardReason

        /** Hit the configured cap without the user having released/cancelled — still recognized. */
        data object ReachedMax : DiscardReason
    }

    companion object {
        const val MIN_DURATION_MS = 300L
        const val RECOGNIZE_TIMEOUT_MS = 30_000L
        const val PRELOAD_DELAY_MS = 300L
    }

    /**
     * Pure decision function, split out for direct unit testing: given what
     * [AudioRecorder.record] returned, decide whether to proceed to recognition (`null`) or
     * discard and why.
     */
    private fun classifyRecordingOutcome(
        samples: FloatArray?,
        cancelRequested: Boolean,
        maxDurationMs: Long,
    ): DiscardReason? {
        if (cancelRequested) return DiscardReason.Cancelled
        if (samples == null) return DiscardReason.AudioFailure
        val durationMs = samples.size * 1000L / SenseVoiceEngine.SAMPLE_RATE
        if (durationMs < MIN_DURATION_MS) return DiscardReason.TooShort
        val expectedMaxSamples = (maxDurationMs * SenseVoiceEngine.SAMPLE_RATE / 1000L).toInt()
        if (samples.size >= expectedMaxSamples) return DiscardReason.ReachedMax
        return null
    }

    private var state: VoiceSessionState = VoiceSessionState.Idle
    private var sessionJob: Job? = null
    private var preloadJob: Job? = null
    private var sessionId: Long = 0L
    private var cancelRequested = false

    fun isBusy(): Boolean = state !is VoiceSessionState.Idle

    fun isRecording(): Boolean = state is VoiceSessionState.Recording

    fun start(config: Config): Boolean {
        if (state !is VoiceSessionState.Idle) {
            onStateChange(VoiceSessionState.Error(ErrorReason.Busy))
            onStateChange(state) // restore the actual ongoing state; Busy is a transient toast
            return false
        }
        val currentSessionId = ++sessionId
        cancelRequested = false
        preloadJob?.cancel()
        preloadJob = null
        engine.cancelScheduledUnload()
        setState(VoiceSessionState.Recording(amplitude = 0f, cancelling = false))

        sessionJob =
            scope.launch {
                try {
                    runSession(currentSessionId, config)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    // Anything that escaped acquire → record → decode → correct (a recorder
                    // IllegalStateException, an audio-focus failure, …) must still land the state
                    // machine back on Idle — otherwise `isBusy()` stays true forever and the
                    // feature is wedged until the process restarts. In a bare top-level `launch`
                    // this catch is also what stops the exception reaching the IME process's
                    // (absent) uncaught-exception handler. OOM / native crashes are Errors, not
                    // Exceptions, and are deliberately left to propagate.
                    Timber.e(e, "Voice session failed unexpectedly")
                    if (sessionId == currentSessionId) {
                        setState(VoiceSessionState.Error(ErrorReason.AudioFailure))
                        setState(VoiceSessionState.Idle)
                    }
                } finally {
                    preloadJob?.cancel()
                    preloadJob = null
                }
            }
        return true
    }

    private suspend fun runSession(
        currentSessionId: Long,
        config: Config,
    ) {
        val samples =
            try {
                audioFocus.acquire()
                recorder.record(
                    maxDurationMs = config.maxDurationMs,
                    onFirstSample = {
                        // Start preloading the ONNX model in the background once real audio is
                        // flowing (debounced past MIN_DURATION_MS so accidental taps don't load).
                        if (!config.unloadImmediatelyAfter) {
                            scope.launch {
                                if (sessionId != currentSessionId || state !is VoiceSessionState.Recording) return@launch
                                preloadJob?.cancel()
                                preloadJob =
                                    scope.launch {
                                        delay(PRELOAD_DELAY_MS)
                                        if (sessionId != currentSessionId || cancelRequested) return@launch
                                        try {
                                            engine.preload(
                                                variant = config.variant,
                                                language = config.language,
                                                itn = config.itn,
                                                numThreads = config.numThreads,
                                            )
                                        } catch (c: CancellationException) {
                                            throw c
                                        } catch (e: Exception) {
                                            // Non-fatal: decode() will surface the real load error if needed.
                                            Timber.d(e, "Background model preload skipped/failed")
                                        }
                                    }
                            }
                        }
                    },
                    onAmplitude = { amplitude ->
                        // Called from the recorder's own thread (see `VoiceRecorder`), so hop
                        // back onto [scope]'s dispatcher — the IME's main thread — before
                        // touching state, since `onStateChange` renders the overlay. Check both
                        // sessionId and state: stale callbacks from a cancelled session must
                        // never overwrite a newly started recording's waveform.
                        scope.launch {
                            if (sessionId != currentSessionId) return@launch
                            val current = state
                            if (current is VoiceSessionState.Recording) {
                                setState(current.copy(amplitude = amplitude))
                            }
                        }
                    },
                )
            } finally {
                audioFocus.release()
                preloadJob?.cancel()
                preloadJob = null
            }

        when (classifyRecordingOutcome(samples, cancelRequested, config.maxDurationMs)) {
            DiscardReason.Cancelled, DiscardReason.TooShort -> {
                if (!config.unloadImmediatelyAfter) {
                    engine.scheduleIdleUnload(config.keepAliveMinutes)
                }
                setState(VoiceSessionState.Idle)
            }

            DiscardReason.AudioFailure -> {
                setState(VoiceSessionState.Error(ErrorReason.AudioFailure))
                setState(VoiceSessionState.Idle)
            }

            DiscardReason.ReachedMax -> {
                onMaxDurationReached()
                recognizeAndMaybeCorrect(currentSessionId, samples!!, config)
            }

            null -> recognizeAndMaybeCorrect(currentSessionId, samples!!, config)
        }
    }

    /** Slide-to-cancel: updates the visible "about to cancel" flag; doesn't stop recording. */
    fun updateCancelling(cancelling: Boolean) {
        val current = state
        if (current is VoiceSessionState.Recording && current.cancelling != cancelling) {
            setState(current.copy(cancelling = cancelling))
        }
    }

    /** Release: stop recording. If currently in the "about to cancel" state, discard on stop. */
    fun finishHold() {
        val current = state
        if (current !is VoiceSessionState.Recording) return
        cancelRequested = current.cancelling
        recorder.requestStop()
    }

    /**
     * While in [VoiceSessionState.Correcting], cancels the in-flight LLM request and commits the
     * already-available local ASR text immediately. No-op in any other state.
     */
    fun skipCorrectionAndCommitRaw() {
        val current = state
        if (current !is VoiceSessionState.Correcting) return
        val raw = current.asrText
        sessionId++
        cancelRequested = true
        sessionJob?.cancel()
        sessionJob = null
        setState(VoiceSessionState.Idle)
        if (raw.isNotEmpty()) {
            onResult(raw)
        }
    }

    /** Explicit cancel (e.g. losing focus, hiding the keyboard) — always discards. */
    fun cancel() {
        if (state is VoiceSessionState.Idle) return
        sessionId++
        cancelRequested = true
        preloadJob?.cancel()
        preloadJob = null
        recorder.requestStop()
        sessionJob?.cancel()
        sessionJob = null
        setState(VoiceSessionState.Idle)
    }

    private suspend fun recognizeAndMaybeCorrect(
        currentSessionId: Long,
        samples: FloatArray,
        config: Config,
    ) {
        setState(VoiceSessionState.Recognizing)
        var timedOut = false
        val recognition =
            withTimeoutOrNull(RECOGNIZE_TIMEOUT_MS) {
                try {
                    if (config.llmEnabled) {
                        engine.decodeWithHints(
                            samples = samples,
                            variant = config.variant,
                            language = config.language,
                            itn = config.itn,
                            numThreads = config.numThreads,
                            vocabulary = config.vocabulary,
                        )
                    } else {
                        RecognitionResult(
                            engine.decode(
                                samples = samples,
                                variant = config.variant,
                                language = config.language,
                                itn = config.itn,
                                numThreads = config.numThreads,
                                vocabulary = config.vocabulary,
                            ),
                        )
                    }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Exception) {
                    Timber.w(t, "Voice recognition failed")
                    null
                }
            }.also { if (it == null && sessionId == currentSessionId) timedOut = true }

        if (sessionId != currentSessionId) return

        if (config.unloadImmediatelyAfter) {
            if (!timedOut) {
                engine.unloadNow()
            } else {
                // Don't block UI exit on an in-flight timed-out native call; unload once it ends.
                engine.scheduleIdleUnload(0)
            }
        } else {
            engine.scheduleIdleUnload(config.keepAliveMinutes)
        }

        if (recognition == null) {
            setState(VoiceSessionState.Error(ErrorReason.EngineFailure))
            setState(VoiceSessionState.Idle)
            return
        }

        val cleaned = TextPostProcessor.process(recognition.text, config.trimTrailingPunct)
        if (cleaned.isEmpty()) {
            setState(VoiceSessionState.Error(ErrorReason.NothingRecognized))
            setState(VoiceSessionState.Idle)
            return
        }

        val replacer = VocabularyReplacer.cachedFor(config.vocabulary)
        val replaced = replacer.apply(cleaned)

        val finalText =
            if (config.llmEnabled) {
                val reconciled = replacer.reconcileHints(recognition.hints, replaced)
                Timber.d(
                    "Voice recognition ready for LLM: hints=%d dropped_by_vocab=%d glossary=%d",
                    reconciled.active.size,
                    reconciled.droppedByVocab,
                    replacer.terms.size,
                )
                setState(VoiceSessionState.Correcting(replaced))
                correct(replaced, replacer.terms, reconciled.active)
            } else {
                replaced
            }

        if (sessionId != currentSessionId) return
        setState(VoiceSessionState.Idle)
        onResult(finalText)
    }

    private fun setState(newState: VoiceSessionState) {
        state = newState
        onStateChange(newState)
    }
}
