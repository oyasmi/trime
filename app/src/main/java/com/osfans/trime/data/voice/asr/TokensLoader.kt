/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.asr

import java.io.File

/**
 * Parses `tokens.txt` shipped in sherpa-onnx SenseVoice model archives.
 *
 * Each non-blank line has the format `<token> <id>` (separated by the last whitespace, so tokens
 * containing spaces or SentencePiece `▁` are preserved verbatim).
 */
internal object TokensLoader {
    fun load(file: File): List<String> = parse(file.readText(Charsets.UTF_8))

    fun parse(content: String): List<String> {
        val pairs = ArrayList<Pair<Int, String>>(25_060)
        var maxId = -1
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) continue
            val sep = line.lastIndexOf(' ')
            if (sep < 0) continue
            val id = line.substring(sep + 1).trim().toIntOrNull() ?: continue
            if (id < 0) continue
            val token = line.substring(0, sep)
            pairs.add(id to token)
            if (id > maxId) maxId = id
        }
        if (maxId < 0) return emptyList()
        val table = Array(maxId + 1) { "" }
        for ((id, token) in pairs) {
            table[id] = token
        }
        return table.asList()
    }
}
