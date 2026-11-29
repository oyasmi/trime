/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.osfans.trime.R
import com.osfans.trime.data.voice.SenseVoiceEngine
import com.osfans.trime.data.voice.TextPostProcessor
import com.osfans.trime.data.voice.VoiceCorrectionPrompt
import com.osfans.trime.data.voice.VoiceModelManager
import com.osfans.trime.data.voice.VoicePrefs
import com.osfans.trime.data.voice.VoiceSecretStore
import com.osfans.trime.data.voice.llm.LlmConfig
import com.osfans.trime.data.voice.llm.LlmCorrector
import com.osfans.trime.data.voice.vocab.VocabularyReplacer
import com.osfans.trime.ime.voice.AudioRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import splitties.dimensions.dp

/**
 * A "hold to talk" tester that exercises the exact same recognition path the keyboard uses
 * (`AudioRecorder` → `SenseVoiceEngine` → `TextPostProcessor` → optional `LlmCorrector`), without
 * touching the keyboard UI at all. Shares the process-wide [SenseVoiceEngine] to avoid doubling
 * memory usage while the IME is active.
 */
object VoiceRecordingTestDialog {
    fun show(
        scope: LifecycleCoroutineScope,
        context: Context,
        prefs: VoicePrefs,
        onRequestPermission: () -> Unit = {},
    ) {
        val statusView =
            TextView(context).apply {
                text = context.getString(R.string.voice_recording_test_hint)
            }
        val statusScroll =
            ScrollView(context).apply {
                addView(
                    statusView,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }
        val holdButton = Button(context).apply { text = context.getString(R.string.voice_recording_test_hold) }
        val layout =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val pad = dp(16)
                setPadding(pad, pad, pad, pad)
                addView(
                    statusScroll,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)).apply {
                        bottomMargin = dp(12)
                    },
                )
                addView(holdButton)
            }

        val engine = SenseVoiceEngine.shared(context.applicationContext)
        val recorder = AudioRecorder()
        var activeJob: Job? = null

        holdButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (activeJob?.isActive == true) {
                        return@setOnTouchListener true
                    }
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        statusView.text = context.getString(R.string.voice_no_microphone_permission)
                        onRequestPermission()
                        return@setOnTouchListener true
                    }
                    statusView.text = context.getString(R.string.voice_state_listening)
                    activeJob =
                        scope.launch {
                            val variant = prefs.modelVariant.getValue()
                            if (!VoiceModelManager.isReady(context, variant)) {
                                statusView.text = context.getString(R.string.voice_model_not_ready_error)
                                return@launch
                            }
                            val maxDurationSec =
                                prefs.maxDurationSeconds.getValue().coerceIn(10, VoicePrefs.MAX_DURATION_LIMIT_SECONDS)
                            val recordStartedAt = System.currentTimeMillis()
                            val samples =
                                try {
                                    recorder.record(
                                        maxDurationMs = maxDurationSec * 1000L,
                                        onFirstSample = {},
                                        onAmplitude = {},
                                    )
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (t: Exception) {
                                    statusView.text = context.getString(R.string.voice_engine_error, t.message ?: "audio error")
                                    return@launch
                                }
                            if (samples == null) {
                                statusView.text = context.getString(R.string.voice_engine_error, "no audio")
                                return@launch
                            }
                            statusView.text = context.getString(R.string.voice_state_recognizing)
                            val loadStartedAt = System.currentTimeMillis()
                            val vocabulary = prefs.vocabularyConfig()
                            val result =
                                try {
                                    engine.decodeWithHints(
                                        samples = samples,
                                        variant = variant,
                                        language = prefs.language.getValue().code,
                                        itn = prefs.itn.getValue(),
                                        numThreads = prefs.numThreads.getValue(),
                                        vocabulary = vocabulary,
                                    )
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (t: Exception) {
                                    statusView.text = context.getString(R.string.voice_engine_error, t.message ?: "?")
                                    return@launch
                                }
                            engine.scheduleIdleUnload(prefs.keepAliveMinutes.getValue())
                            val finishedAt = System.currentTimeMillis()
                            val cleaned = TextPostProcessor.process(result.text, prefs.trimTrailingPunct.getValue())
                            val replacer = VocabularyReplacer.cachedFor(vocabulary)
                            val replaced = replacer.apply(cleaned)
                            val reconciled = replacer.reconcileHints(result.hints, replaced)
                            val loadAndInferMs = finishedAt - loadStartedAt
                            val recordMs = loadStartedAt - recordStartedAt

                            val llmEnabled = prefs.llmEnabled.getValue() && prefs.llmBaseUrl.getValue().isNotBlank()
                            var correctedText: String? = null
                            var llmMs = 0L
                            if (llmEnabled && replaced.isNotEmpty()) {
                                statusView.text = context.getString(R.string.voice_state_correcting)
                                val llmStart = System.currentTimeMillis()
                                val llmConfig =
                                    LlmConfig(
                                        baseUrl = prefs.llmBaseUrl.getValue(),
                                        apiKey = VoiceSecretStore.getApiKey(context, prefs),
                                        model = prefs.llmModel.getValue(),
                                        temperature = prefs.llmTemperature,
                                        maxTokens = LlmCorrector.DEFAULT_MAX_TOKENS,
                                        timeoutSeconds = prefs.llmTimeoutSeconds.getValue(),
                                        systemPrompt = VoiceCorrectionPrompt.resolve(context, prefs.llmPromptOverride.getValue()),
                                    )
                                correctedText = LlmCorrector().correct(llmConfig, replaced, replacer.terms, reconciled.active)
                                llmMs = System.currentTimeMillis() - llmStart
                            }

                            statusView.text =
                                buildString {
                                    append("ASR: ")
                                    append(if (replaced.isEmpty()) "(空)" else replaced)
                                    if (reconciled.active.isNotEmpty()) {
                                        append("\nHints (")
                                        append(reconciled.active.size)
                                        append("):")
                                        for (hint in reconciled.active) {
                                            append("\n  「")
                                            append(hint.surface)
                                            append("」→ ")
                                            append(hint.alternatives.joinToString(" / "))
                                        }
                                    }
                                    if (correctedText != null) {
                                        append("\nLLM (")
                                        append(llmMs)
                                        append(" ms): ")
                                        append(correctedText)
                                    }
                                    append('\n')
                                    append(context.getString(R.string.voice_recording_test_infer_ms, loadAndInferMs))
                                    append(" (+")
                                    append(recordMs)
                                    append("ms recording)")
                                }
                        }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    recorder.requestStop()
                    true
                }

                else -> false
            }
        }

        AlertDialog
            .Builder(context)
            .setTitle(R.string.voice_recording_test)
            .setView(layout)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                recorder.requestStop()
                activeJob?.cancel()
            }.setOnDismissListener {
                recorder.requestStop()
                activeJob?.cancel()
                engine.scheduleIdleUnload(prefs.keepAliveMinutes.getValue())
            }.show()
    }
}
