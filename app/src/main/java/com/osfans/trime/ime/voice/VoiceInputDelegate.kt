/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.Manifest
import android.content.pm.PackageManager
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.inputmethod.EditorInfo
import androidx.core.content.ContextCompat
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.voice.AcousticHint
import com.osfans.trime.data.voice.SenseVoiceEngine
import com.osfans.trime.data.voice.VoiceCorrectionPrompt
import com.osfans.trime.data.voice.VoiceModelManager
import com.osfans.trime.data.voice.VoiceModelVariant
import com.osfans.trime.data.voice.VoicePrefs
import com.osfans.trime.data.voice.VoiceSecretStore
import com.osfans.trime.data.voice.VoiceTriggerMode
import com.osfans.trime.data.voice.llm.LlmConfig
import com.osfans.trime.data.voice.llm.LlmCorrector
import com.osfans.trime.data.voice.vocab.VocabularyConfig
import com.osfans.trime.data.voice.vocab.VoiceVocabularyBias
import com.osfans.trime.ime.broadcast.InputBroadcastReceiver
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.voice.ui.VoiceOverlayUi
import com.osfans.trime.util.AppUtils
import com.osfans.trime.util.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import splitties.dimensions.dp

/**
 * Wires the voice input feature into the keyboard: gates on readiness (enabled? permission?
 * model installed? not a password field?), drives one [VoiceSession] at a time, and forwards its
 * state to [overlay].
 *
 * Deliberately lazy: while `voice__enabled` is off, nothing here — engine, recorder, audio
 * focus, correction client — is ever constructed (see doc/voice-input-design.md G3). Registered
 * as an [InputBroadcastReceiver] purely to learn the current field's `inputType` (password
 * fields disable voice input) and to know when to cancel an in-flight session.
 */
class VoiceInputDelegate(
    override val di: DI,
) : DIAware,
    InputBroadcastReceiver {
    private val context: ContextThemeWrapper by instance()
    private val service: TrimeInputMethodService by instance()

    private val prefs: VoicePrefs = AppPrefs.defaultInstance().voice

    private val engine by lazy { SenseVoiceEngine.shared(context.applicationContext) }
    private val recorder by lazy { AudioRecorder() }
    private val audioFocus by lazy { AudioFocusGuard() }
    private val llmCorrector by lazy { LlmCorrector() }
    private val overlay by lazy {
        VoiceOverlayUi(di).apply {
            setActionCallbacks(
                onCancel = { cancelHoldIfRunning() },
                onUseRawText = { session?.skipCorrectionAndCommitRaw() },
            )
        }
    }

    /** Scoped to this `InputView` instance; cancelled in [dispose] on `onDetachedFromWindow`. */
    private val delegateScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The overlay's root view — added to `InputView`'s layout, see InputView.kt. */
    val root get() = overlay.root

    /** Restyles the status strip after a color-scheme switch — see `InputView.refreshColors`. */
    fun refreshColors() = overlay.refreshColors()

    private var session: VoiceSession? = null
    private var isPasswordField = false
    private var cancellingBySlide = false
    private var activeSessionIsHold = false
    private var inputViewVisible = true
    private var editorGeneration = 0L
    private var activeSessionEditorGen = 0L

    private var cachedVocabRaw: String? = null
    private var cachedVocabBias: VoiceVocabularyBias? = null
    private var cachedVocabConfig: VocabularyConfig = VocabularyConfig.EMPTY

    override fun onStartInput(info: EditorInfo) {
        editorGeneration++
        inputViewVisible = true
        session?.cancel()
        activeSessionIsHold = false
        isPasswordField = isPasswordInputType(info.inputType)
    }

    /** Called from `TrimeInputMethodService.onFinishInputView` when the keyboard hides. */
    fun onFinishInputView() {
        editorGeneration++
        inputViewVisible = false
        session?.cancel()
        activeSessionIsHold = false
    }

    /** Called from `InputView.onDetachedFromWindow` when the view tree is torn down. */
    fun dispose() {
        editorGeneration++
        inputViewVisible = false
        session?.cancel()
        activeSessionIsHold = false
        delegateScope.cancel()
    }

    fun isHolding(): Boolean = activeSessionIsHold && session?.isRecording() == true

    /** `KeyView`'s long-press entry point (HOLD trigger mode only). Returns true if recording started. */
    fun startHold(): Boolean {
        if (prefs.triggerMode.getValue() != VoiceTriggerMode.HOLD) return false
        return tryStart(isHold = true)
    }

    /** Toolbar button / `KEYCODE_VOICE_ASSIST` entry point — always toggle semantics. */
    fun onVoiceActionTriggered(forceToggle: Boolean = false) {
        if (!forceToggle && prefs.triggerMode.getValue() == VoiceTriggerMode.HOLD) return
        val current = session
        when {
            current != null && current.isRecording() -> current.finishHold()
            current != null && current.isBusy() -> context.toast(R.string.voice_toast_busy)
            else -> tryStart(isHold = false)
        }
    }

    /** `KeyView.onMove` while holding — `y` is pixels relative to the key, negative = upward. */
    fun onHoldMove(y: Float) {
        val current = session ?: return
        if (!activeSessionIsHold) return
        val enterPx = -context.dp(CANCEL_ENTER_DP)
        val exitPx = -context.dp(CANCEL_EXIT_DP)
        if (!cancellingBySlide && y < enterPx) {
            cancellingBySlide = true
            current.updateCancelling(true)
        } else if (cancellingBySlide && y > exitPx) {
            cancellingBySlide = false
            current.updateCancelling(false)
        }
    }

    /** `KeyView.onRelease` after a long press. */
    fun finishHold() {
        activeSessionIsHold = false
        session?.finishHold()
    }

    /** `KeyView.onCancel`, losing focus, hiding the keyboard, strip cancel button, etc. */
    fun cancelHoldIfRunning() {
        activeSessionIsHold = false
        session?.cancel()
    }

    private fun tryStart(isHold: Boolean): Boolean {
        if (!prefs.enabled.getValue()) return false
        if (isPasswordField) {
            context.toast(R.string.voice_toast_password_field)
            return false
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            context.toast(R.string.voice_no_microphone_permission)
            AppUtils.launchMainToVoiceInput(context)
            return false
        }
        val variant = prefs.modelVariant.getValue()
        if (!VoiceModelManager.isReady(context, variant)) {
            context.toast(R.string.voice_model_not_ready_error)
            return false
        }

        val s = ensureSession()
        if (s.isBusy()) {
            context.toast(R.string.voice_toast_busy)
            return false
        }
        cancellingBySlide = false
        activeSessionIsHold = isHold
        activeSessionEditorGen = editorGeneration
        val started = s.start(buildConfig(variant))
        if (!started) activeSessionIsHold = false
        return started
    }

    private fun ensureSession(): VoiceSession = session ?: VoiceSession(
        scope = delegateScope,
        engine = engine,
        recorder = recorder,
        audioFocus = audioFocus,
        correct = ::correct,
        onStateChange = ::onStateChange,
        onResult = ::commit,
        onMaxDurationReached = { context.toast(R.string.voice_toast_max_duration_reached) },
    ).also { session = it }

    private fun onStateChange(state: VoiceSessionState) {
        if (state !is VoiceSessionState.Recording) {
            activeSessionIsHold = false
        }
        overlay.render(state, allowActions = !activeSessionIsHold)
        if (state is VoiceSessionState.Error) {
            val messageRes =
                when (state.reason) {
                    ErrorReason.AudioFailure -> R.string.voice_toast_audio_failure
                    ErrorReason.EngineFailure -> R.string.voice_toast_engine_failure
                    ErrorReason.NothingRecognized -> R.string.voice_toast_nothing_recognized
                    ErrorReason.Busy -> R.string.voice_toast_busy
                }
            context.toast(messageRes)
        }
    }

    private fun cachedVocabulary(): VocabularyConfig {
        val raw = prefs.vocabEntries.getValue()
        val bias = prefs.vocabBias.getValue()
        if (raw == cachedVocabRaw && bias == cachedVocabBias) {
            return cachedVocabConfig
        }
        return VocabularyConfig.parseText(raw, bias).also {
            cachedVocabRaw = raw
            cachedVocabBias = bias
            cachedVocabConfig = it
        }
    }

    private fun buildConfig(variant: VoiceModelVariant): VoiceSession.Config {
        val keepAlive = prefs.keepAliveMinutes.getValue()
        val maxDurationSec = prefs.maxDurationSeconds.getValue().coerceIn(10, VoicePrefs.MAX_DURATION_LIMIT_SECONDS)
        return VoiceSession.Config(
            variant = variant,
            language = prefs.language.getValue().code,
            itn = prefs.itn.getValue(),
            numThreads = prefs.numThreads.getValue(),
            maxDurationMs = maxDurationSec * 1000L,
            trimTrailingPunct = prefs.trimTrailingPunct.getValue(),
            llmEnabled = prefs.llmEnabled.getValue(),
            unloadImmediatelyAfter = keepAlive == 0,
            vocabulary = cachedVocabulary(),
            keepAliveMinutes = keepAlive,
        )
    }

    private suspend fun correct(
        text: String,
        glossary: List<String>,
        hints: List<AcousticHint>,
    ): String {
        val config =
            LlmConfig(
                baseUrl = prefs.llmBaseUrl.getValue(),
                apiKey = VoiceSecretStore.getApiKey(context, prefs),
                model = prefs.llmModel.getValue(),
                temperature = prefs.llmTemperature,
                maxTokens = LlmCorrector.DEFAULT_MAX_TOKENS,
                timeoutSeconds = prefs.llmTimeoutSeconds.getValue(),
                systemPrompt = VoiceCorrectionPrompt.resolve(context, prefs.llmPromptOverride.getValue()),
            )
        return llmCorrector.correct(config, text, glossary, hints)
    }

    private fun commit(text: String) {
        if (!inputViewVisible || editorGeneration != activeSessionEditorGen) {
            return
        }
        service.postRimeJob { clearComposition() }
        service.commitText(text)
    }

    private fun isPasswordInputType(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val cls = inputType and InputType.TYPE_MASK_CLASS
        return (
            cls == InputType.TYPE_CLASS_TEXT &&
                (
                    variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    )
            ) ||
            (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    companion object {
        private const val CANCEL_ENTER_DP = 48
        private const val CANCEL_EXIT_DP = 32
    }
}
