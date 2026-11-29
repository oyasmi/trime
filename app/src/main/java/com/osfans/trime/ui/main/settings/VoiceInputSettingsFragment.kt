/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.Keep
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.work.WorkInfo
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegateFragment
import com.osfans.trime.data.prefs.PreferenceDelegateProvider
import com.osfans.trime.data.voice.SenseVoiceEngine
import com.osfans.trime.data.voice.VoiceCorrectionPrompt
import com.osfans.trime.data.voice.VoiceModelManager
import com.osfans.trime.data.voice.VoicePrefs
import com.osfans.trime.data.voice.VoiceSecretStore
import kotlinx.coroutines.launch
import splitties.dimensions.dp

class VoiceInputSettingsFragment : PreferenceDelegateFragment(AppPrefs.defaultInstance().voice) {
    private val prefs = AppPrefs.defaultInstance().voice
    private var micPermPref: Preference? = null
    private var modelPref: Preference? = null
    private var vocabPref: Preference? = null
    private var apiKeyPref: Preference? = null
    private var recordingTestPref: Preference? = null
    private var llmTestPref: Preference? = null
    private var downloadWork: WorkInfo? = null
    private var lastVoiceEnabled = prefs.enabled.getValue()

    private val requestMicPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshMicPermissionSummary()
            if (!granted && isAdded && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                Toast.makeText(requireContext(), R.string.voice_mic_permission_go_settings, Toast.LENGTH_LONG).show()
                openAppPermissionSettings()
            }
        }

    @Keep
    private val voicePrefsChangeListener =
        PreferenceDelegateProvider.OnChangeListener { key ->
            when (key) {
                VoicePrefs.ENABLED -> {
                    val nowEnabled = prefs.enabled.getValue()
                    if (nowEnabled && !lastVoiceEnabled && !hasMicPermission()) {
                        requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
                    } else if (!nowEnabled) {
                        SenseVoiceEngine.unloadSharedAsync()
                    }
                    lastVoiceEnabled = nowEnabled
                    refreshDynamicEnabledStates()
                }

                VoicePrefs.LLM_ENABLED -> refreshDynamicEnabledStates()

                VoicePrefs.MODEL_VARIANT -> refreshModelSummary()

                VoicePrefs.VOCAB_ENTRIES, VoicePrefs.VOCAB_BIAS -> refreshVocabSummary()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs.registerOnChangeListener(voicePrefsChangeListener)
    }

    override fun onDestroy() {
        prefs.unregisterOnChangeListener(voicePrefsChangeListener)
        super.onDestroy()
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        apiKeyPref =
            screen.findPreference<Preference>(prefs.llmApiKey.key)?.apply {
                summaryProvider =
                    Preference.SummaryProvider<Preference> {
                        maskApiKey(VoiceSecretStore.getApiKey(requireContext(), prefs))
                    }
                setOnPreferenceClickListener {
                    showApiKeyDialog()
                    true
                }
            }

        vocabPref =
            screen.findPreference<Preference>(prefs.vocabEntries.key)?.apply {
                setOnPreferenceClickListener {
                    VoiceVocabularyDialog.show(requireContext(), prefs) { refreshVocabSummary() }
                    true
                }
            }
        refreshVocabSummary()

        micPermPref =
            Preference(screen.context).apply {
                title = getString(R.string.voice_mic_permission)
                setOnPreferenceClickListener {
                    promptMicPermission()
                    true
                }
            }
        screen.addPreference(micPermPref!!)
        refreshMicPermissionSummary()

        modelPref =
            Preference(screen.context).apply {
                title = getString(R.string.voice_model)
                setOnPreferenceClickListener {
                    VoiceModelDialog.show(
                        scope = viewLifecycleOwner.lifecycleScope,
                        context = requireContext(),
                        prefs = prefs,
                        initialWork = downloadWork,
                    ) { refreshModelSummary() }
                    true
                }
            }
        screen.addPreference(modelPref!!)

        recordingTestPref =
            Preference(screen.context).apply {
                setTitle(R.string.voice_recording_test)
                setOnPreferenceClickListener {
                    VoiceRecordingTestDialog.show(
                        scope = viewLifecycleOwner.lifecycleScope,
                        context = requireContext(),
                        prefs = prefs,
                        onRequestPermission = { promptMicPermission() },
                    )
                    true
                }
            }
        screen.addPreference(recordingTestPref!!)

        llmTestPref =
            Preference(screen.context).apply {
                setTitle(R.string.voice_llm_test)
                setOnPreferenceClickListener {
                    VoiceCorrectionTestDialog.show(viewLifecycleOwner.lifecycleScope, requireContext(), prefs) {
                        VoiceCorrectionPrompt.resolve(requireContext(), prefs.llmPromptOverride.getValue())
                    }
                    true
                }
            }
        screen.addPreference(llmTestPref!!)
        refreshDynamicEnabledStates()
    }

    override fun onStart() {
        super.onStart()
        refreshMicPermissionSummary()
        refreshModelSummary()
        refreshVocabSummary()
        refreshDynamicEnabledStates()
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        // The download runs in WorkManager, so its progress and its failures only exist there —
        // observing it is what makes the model row show "Downloading… 12%" and, crucially, say
        // so when the download gives up instead of silently reading "not installed".
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                VoiceModelManager.workInfoFlow(requireContext()).collect { info ->
                    downloadWork = info
                    refreshModelSummary()
                }
            }
        }
    }

    private fun hasMicPermission(): Boolean = isAdded &&
        ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    private fun promptMicPermission() {
        if (!isAdded) return
        if (hasMicPermission()) {
            refreshMicPermissionSummary()
            return
        }
        requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun openAppPermissionSettings() {
        val ctx = context ?: return
        val intent =
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", ctx.packageName, null),
            )
        runCatching { startActivity(intent) }
    }

    private fun showApiKeyDialog() {
        val ctx = context ?: return
        val input =
            EditText(ctx).apply {
                setText(VoiceSecretStore.getApiKey(ctx, prefs))
                setSelection(text?.length ?: 0)
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        val container =
            FrameLayout(ctx).apply {
                val pad = dp(20)
                setPadding(pad, dp(8), pad, 0)
                addView(input)
            }
        AlertDialog
            .Builder(ctx)
            .setTitle(R.string.voice_llm_api_key)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                VoiceSecretStore.setApiKey(ctx, prefs, input.text.toString().trim())
                // Re-assign summaryProvider trigger by toggling summary via notifyChanged path
                apiKeyPref?.summaryProvider =
                    Preference.SummaryProvider<Preference> {
                        maskApiKey(VoiceSecretStore.getApiKey(requireContext(), prefs))
                    }
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshDynamicEnabledStates() {
        if (!isAdded) return
        val voiceEnabled = prefs.enabled.getValue()
        val llmEnabled = voiceEnabled && prefs.llmEnabled.getValue()
        micPermPref?.isEnabled = voiceEnabled
        modelPref?.isEnabled = voiceEnabled
        recordingTestPref?.isEnabled = voiceEnabled
        llmTestPref?.isEnabled = llmEnabled
    }

    private fun refreshMicPermissionSummary() {
        if (!isAdded) return
        micPermPref?.summary =
            getString(
                if (hasMicPermission()) {
                    R.string.voice_mic_permission_granted
                } else {
                    R.string.voice_mic_permission_denied
                },
            )
    }

    private fun refreshModelSummary() {
        if (!isAdded) return
        val state = VoiceModelManager.statusOf(requireContext(), prefs.modelVariant.getValue(), downloadWork)
        modelPref?.summary = VoiceModelDialog.describeStatus(requireContext(), state)
    }

    private fun refreshVocabSummary() {
        if (!isAdded) return
        vocabPref?.summary = VoiceVocabularyDialog.describeSummary(requireContext(), prefs.vocabularyConfig())
    }

    private fun maskApiKey(key: String): String {
        if (key.isBlank()) return getString(R.string.disable)
        return if (key.length <= 7) {
            "*".repeat(key.length)
        } else {
            key.take(3) + "*".repeat((key.length - 7).coerceAtLeast(0)) + key.takeLast(4)
        }
    }
}
