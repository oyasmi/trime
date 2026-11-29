/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.work.WorkInfo
import com.osfans.trime.R
import com.osfans.trime.data.voice.VoiceModelManager
import com.osfans.trime.data.voice.VoiceModelState
import com.osfans.trime.data.voice.VoicePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Model management dialog: start a download for the currently-selected model variant, cancel one
 * that's running, or delete (with confirmation) the one that's installed. Live-updates its status
 * text while open as WorkManager progress ticks.
 */
object VoiceModelDialog {
    fun show(
        scope: CoroutineScope,
        context: Context,
        prefs: VoicePrefs,
        initialWork: WorkInfo?,
        onChanged: () -> Unit,
    ) {
        val variant = prefs.modelVariant.getValue()
        val initialState = VoiceModelManager.statusOf(context, variant, initialWork)

        val builder =
            AlertDialog
                .Builder(context)
                .setTitle(R.string.voice_model)
                .setMessage(describeStatus(context, initialState))

        when {
            initialState is VoiceModelState.Ready ->
                builder.setNegativeButton(R.string.voice_model_delete) { _, _ ->
                    confirmDelete(context, variant, onChanged)
                }

            VoiceModelManager.isDownloading(initialWork, variant) ->
                builder.setNegativeButton(R.string.voice_model_download_cancel) { _, _ ->
                    VoiceModelManager.cancelDownload(context)
                    onChanged()
                }

            else -> {
                val label =
                    if (initialState is VoiceModelState.Failed) {
                        R.string.voice_model_download_retry
                    } else {
                        R.string.voice_model_download
                    }
                builder.setPositiveButton(label) { _, _ ->
                    VoiceModelManager.enqueueDownload(context, variant, prefs.effectiveDownloadUrls(variant))
                    Toast
                        .makeText(context, R.string.voice_model_download_started, Toast.LENGTH_SHORT)
                        .show()
                    onChanged()
                }
            }
        }
        builder.setNeutralButton(android.R.string.cancel, null)

        val dialog = builder.create()
        val observeJob =
            scope.launch {
                VoiceModelManager.workInfoFlow(context).collect { work ->
                    if (!dialog.isShowing) return@collect
                    val latest = VoiceModelManager.statusOf(context, variant, work)
                    dialog.setMessage(describeStatus(context, latest))
                }
            }
        dialog.setOnDismissListener { observeJob.cancel() }
        dialog.show()
    }

    private fun confirmDelete(
        context: Context,
        variant: com.osfans.trime.data.voice.VoiceModelVariant,
        onChanged: () -> Unit,
    ) {
        AlertDialog
            .Builder(context)
            .setTitle(R.string.voice_model_delete_confirm_title)
            .setMessage(R.string.voice_model_delete_confirm_message)
            .setPositiveButton(R.string.voice_model_delete) { _, _ ->
                VoiceModelManager.delete(context, variant)
                onChanged()
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun describeStatus(
        context: Context,
        state: VoiceModelState,
    ): String = when (state) {
        is VoiceModelState.NotInstalled ->
            context.getString(R.string.voice_model_status_not_installed)

        is VoiceModelState.Downloading ->
            context.getString(R.string.voice_model_status_downloading, state.percent)

        is VoiceModelState.Extracting ->
            context.getString(R.string.voice_model_status_extracting)

        is VoiceModelState.Ready ->
            context.getString(R.string.voice_model_status_ready, state.readableSize)

        is VoiceModelState.Invalid ->
            context.getString(R.string.voice_model_status_invalid, state.reason)

        is VoiceModelState.Failed ->
            if (state.reason.isBlank()) {
                context.getString(R.string.voice_model_status_failed_unknown)
            } else {
                context.getString(R.string.voice_model_status_failed, state.reason)
            }
    }
}
