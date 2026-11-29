/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.osfans.trime.R
import com.osfans.trime.data.voice.VoicePrefs
import com.osfans.trime.data.voice.vocab.VocabularyConfig
import com.osfans.trime.data.voice.vocab.VocabularyEntry
import splitties.dimensions.dp

/**
 * Row-by-row table-like editor for custom voice vocabulary (hotwords).
 *
 * Each row has two columns — "Term" (correct spelling) and "Aliases" (optional, comma-separated
 * common misrecognitions) — plus a delete button, so users never need to hand-format colons.
 */
object VoiceVocabularyDialog {
    private class RowHolder(
        val container: View,
        val termInput: EditText,
        val aliasesInput: EditText,
    )

    fun show(
        context: Context,
        prefs: VoicePrefs,
        onSaved: () -> Unit,
    ) {
        val current = prefs.vocabularyConfig()
        val rows = ArrayList<RowHolder>()

        val root =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val padH = dp(16)
                val padTop = dp(12)
                setPadding(padH, padTop, padH, dp(4))
            }

        val hintView =
            TextView(context).apply {
                text = context.getString(R.string.voice_vocab_dialog_hint)
                textSize = 12f
                alpha = 0.75f
                setPadding(0, 0, 0, dp(8))
            }
        root.addView(hintView)

        // Table column header
        val headerRow =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(6))
                addView(
                    TextView(context).apply {
                        text = context.getString(R.string.voice_vocab_col_term)
                        textSize = 13f
                        setTypeface(typeface, Typeface.BOLD)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                addView(
                    TextView(context).apply {
                        text = context.getString(R.string.voice_vocab_col_aliases)
                        textSize = 13f
                        setTypeface(typeface, Typeface.BOLD)
                        setPadding(dp(8), 0, 0, 0)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f),
                )
                // Spacer aligned with the row delete button
                addView(View(context), LinearLayout.LayoutParams(dp(44), 1))
            }
        root.addView(headerRow)
        root.addView(makeDivider(context, alpha = 0.25f))

        val rowsContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

        val maxScrollHeight =
            (context.resources.displayMetrics.heightPixels * 0.42f)
                .toInt()
                .coerceIn(context.dp(160), context.dp(320))
        val scrollView =
            object : ScrollView(context) {
                override fun onMeasure(
                    widthMeasureSpec: Int,
                    heightMeasureSpec: Int,
                ) {
                    val capped = MeasureSpec.makeMeasureSpec(maxScrollHeight, MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, capped)
                }
            }.apply {
                isFillViewport = false
                addView(
                    rowsContainer,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val addButton =
            Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                text = context.getString(R.string.voice_vocab_add_row)
            }

        fun updateAddButtonState() {
            val atLimit = rows.size >= VocabularyConfig.MAX_ENTRIES
            addButton.isEnabled = !atLimit
            addButton.alpha = if (atLimit) 0.45f else 1f
            addButton.text =
                if (atLimit) {
                    "${context.getString(R.string.voice_vocab_add_row)} (${rows.size}/${VocabularyConfig.MAX_ENTRIES})"
                } else {
                    context.getString(R.string.voice_vocab_add_row)
                }
        }

        val rippleAttr =
            TypedValue().also {
                context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, it, true)
            }.resourceId

        fun addRow(
            term: String = "",
            aliases: String = "",
            requestFocus: Boolean = false,
        ) {
            val rowWrapper =
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }
            val rowLayout =
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }

            val termInput =
                EditText(context).apply {
                    setText(term)
                    hint = context.getString(R.string.voice_vocab_term_hint)
                    textSize = 14f
                    isSingleLine = true
                    imeOptions = EditorInfo.IME_ACTION_NEXT
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
            val aliasesInput =
                EditText(context).apply {
                    setText(aliases)
                    hint = context.getString(R.string.voice_vocab_aliases_hint)
                    textSize = 14f
                    isSingleLine = true
                    imeOptions = EditorInfo.IME_ACTION_DONE
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }

            val holder = RowHolder(rowWrapper, termInput, aliasesInput)

            val deleteBtn =
                TextView(context).apply {
                    text = "✕"
                    textSize = 16f
                    gravity = Gravity.CENTER
                    alpha = 0.7f
                    if (rippleAttr != 0) setBackgroundResource(rippleAttr)
                    contentDescription = context.getString(R.string.voice_vocab_delete_row)
                    setOnClickListener {
                        rows.remove(holder)
                        rowsContainer.removeView(rowWrapper)
                        updateAddButtonState()
                    }
                }

            rowLayout.addView(
                termInput,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            rowLayout.addView(
                aliasesInput,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                    marginStart = context.dp(8)
                },
            )
            rowLayout.addView(
                deleteBtn,
                LinearLayout.LayoutParams(context.dp(44), context.dp(44)),
            )

            rowWrapper.addView(rowLayout)
            rowWrapper.addView(makeDivider(context, alpha = 0.12f))

            rows.add(holder)
            rowsContainer.addView(rowWrapper)
            updateAddButtonState()

            if (requestFocus) {
                scrollView.post {
                    scrollView.fullScroll(View.FOCUS_DOWN)
                    termInput.requestFocus()
                }
            }
        }

        if (current.entries.isEmpty()) {
            addRow()
        } else {
            for (entry in current.entries) {
                addRow(entry.term, entry.aliases.joinToString(", "))
            }
        }

        addButton.setOnClickListener {
            if (rows.size < VocabularyConfig.MAX_ENTRIES) {
                addRow(requestFocus = true)
            }
        }
        root.addView(
            addButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.START
                topMargin = context.dp(4)
            },
        )

        AlertDialog
            .Builder(context)
            .setTitle(R.string.voice_vocab_entries)
            .setView(root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val entries =
                    rows.mapNotNull { holder ->
                        val term = holder.termInput.text.toString().trim()
                        if (term.isEmpty()) return@mapNotNull null
                        val aliases =
                            holder.aliasesInput.text
                                .toString()
                                .split(',', '，', '、', ';', '；')
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                        VocabularyEntry(term, aliases)
                    }
                val validated = VocabularyConfig(bias = prefs.vocabBias.getValue(), entries = entries).validated()
                prefs.vocabEntries.setValue(validated.toStoredJson())
                onSaved()
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun describeSummary(
        context: Context,
        config: VocabularyConfig,
    ): String {
        val count = config.entries.size
        if (count == 0) return context.getString(R.string.voice_vocab_summary_empty)
        val preview = config.entries.take(3).joinToString("、") { it.term }
        val suffix = if (count > 3) "…" else ""
        return context.getString(R.string.voice_vocab_summary_count, count, preview + suffix)
    }

    private fun makeDivider(
        context: Context,
        alpha: Float,
    ): View = View(context).apply {
        setBackgroundColor(0xFF888888.toInt())
        this.alpha = alpha
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    }
}
