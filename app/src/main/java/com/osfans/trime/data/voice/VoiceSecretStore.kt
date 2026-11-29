/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import android.content.Context
import androidx.core.content.edit

/**
 * Stores the optional LLM API key in a dedicated SharedPreferences file excluded from Android
 * cloud backup and device transfer (`backup_rules.xml` / `data_extraction_rules.xml`), while
 * transparently migrating any existing value from legacy default preferences.
 */
object VoiceSecretStore {
    private const val PREFS_NAME = "voice_secrets"
    private const val KEY_LLM_API_KEY = "llm_api_key"

    fun getApiKey(
        context: Context,
        prefs: VoicePrefs,
    ): String {
        val secretPrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = secretPrefs.getString(KEY_LLM_API_KEY, null)
        if (!stored.isNullOrEmpty()) return stored

        val legacy = prefs.llmApiKey.getValue()
        if (legacy.isNotEmpty()) {
            secretPrefs.edit { putString(KEY_LLM_API_KEY, legacy) }
            prefs.llmApiKey.setValue("")
            return legacy
        }
        return ""
    }

    fun setApiKey(
        context: Context,
        prefs: VoicePrefs,
        apiKey: String,
    ) {
        val secretPrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        secretPrefs.edit { putString(KEY_LLM_API_KEY, apiKey) }
        if (prefs.llmApiKey.getValue().isNotEmpty()) {
            prefs.llmApiKey.setValue("")
        }
    }
}
