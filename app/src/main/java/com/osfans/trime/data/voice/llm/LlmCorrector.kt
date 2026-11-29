/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice.llm

import com.osfans.trime.data.voice.AcousticHint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LlmConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val temperature: Float,
    val maxTokens: Int,
    val timeoutSeconds: Int,
    val systemPrompt: String,
)

/**
 * OpenAI-`/chat/completions`-compatible AI correction client.
 *
 * This is the **only** network call site in the app besides model downloading (see
 * doc/voice-input-design.md §8.2) — it only ever runs when the user has explicitly enabled AI
 * correction.
 *
 * [correct] never throws and never returns a blank string: any failure (network, timeout,
 * non-2xx, malformed JSON, empty/truncated response, or unclosed protocol tag leak) is logged
 * (without user text) and falls back to [asrText] unchanged.
 */
class LlmCorrector {
    companion object {
        /** Not user-configurable — see doc/voice-input-design.md §7; matches voice-typer's default. */
        const val DEFAULT_MAX_TOKENS = 800

        /** Hard cap on response body size so a misconfigured endpoint can never OOM the IME. */
        private const val MAX_RESPONSE_BYTES = 256 * 1024

        /** Wraps the text to correct in tags, structurally separating it from the instructions. */
        private fun wrap(text: String): String = "<asr_text>\n$text\n</asr_text>"

        /**
         * Builds the trailing user message: `[<glossary>] → [<asr_hints>] → <asr_text>`.
         * When both [glossary] and [hints] are empty, output is byte-identical to `<asr_text>`.
         */
        internal fun buildUserMessage(
            text: String,
            glossary: List<String> = emptyList(),
            hints: List<AcousticHint> = emptyList(),
        ): String = buildString {
            if (glossary.isNotEmpty()) {
                append("<glossary>")
                append(glossary.joinToString("、"))
                append("</glossary>\n")
            }
            if (hints.isNotEmpty()) {
                append("<asr_hints>\n")
                hints.forEachIndexed { index, hint ->
                    if (index > 0) append('\n')
                    append('「')
                    append(hint.surface)
                    append("」备选：")
                    append(hint.alternatives.joinToString(" / "))
                }
                append("\n</asr_hints>\n")
            }
            append(wrap(text))
        }

        private val PAIRED_HINTS_REGEX = Regex("<asr_hints>[\\s\\S]*?</asr_hints>")
        private val PAIRED_GLOSSARY_REGEX = Regex("<glossary>[\\s\\S]*?</glossary>")
        private val RESIDUAL_TAG_MARKERS =
            listOf("<asr_hints", "</asr_hints", "<glossary", "</glossary")

        /**
         * Strips echoed protocol tags. If any unclosed `<asr_hints` / `<glossary` fragment remains
         * after stripping paired blocks, returns `null` so the caller safely falls back to 1-best.
         */
        internal fun sanitizeResponse(raw: String): String? {
            var cleaned = PAIRED_HINTS_REGEX.replace(raw, "")
            cleaned = PAIRED_GLOSSARY_REGEX.replace(cleaned, "")
            if (RESIDUAL_TAG_MARKERS.any { cleaned.contains(it, ignoreCase = true) }) {
                return null
            }
            cleaned =
                cleaned
                    .replace("<asr_text>", "")
                    .replace("</asr_text>", "")
                    .trim()
            return cleaned.takeIf { it.isNotEmpty() }
        }

        /**
         * Nine fixed few-shot pairs kept in sync with voice-typer (`LLMCorrector.swift`,
         * `LlmCorrector.cs`, `e291e90`): pairs 1–8 cover core correction rules, and pair 9 is
         * the combined positive+negative `<asr_hints>` example (adopt `密等→幂等`, reject noise
         * on fluent `持器` and proper name `张明`, never swallow adjacent characters).
         */
        private val FEW_SHOT_MESSAGES =
            listOf(
                "你是谁？今天天气怎么样？" to "你是谁？今天天气怎么样？",
                "呃，瑞迪斯的缓存过期时间配置好了吗" to "Redis 的缓存过期时间配置好了吗？",
                "帮我把这个函数重构一下，逻辑保持不变" to "帮我把这个函数重构一下，逻辑保持不变",
                "我们3个人把这个季度的转化率提升了百分之二十五,明天下午三点半开会同步一下." to
                    "我们三个人把这个季度的转化率提升了25%，明天下午3点半开会同步一下。",
                "那个那个登陆页面的问题不是bug，是feature" to "那个登录页面的问题不是 bug，是 feature",
                "我我觉得截止时间定在周三，不对，周四吧" to "我觉得截止时间定在周四吧",
                "需要准备的材料如下，第一，身份证复印件，第二，学历证明，第三，近期照片。" to
                    "需要准备的材料如下：\n1. 身份证复印件\n2. 学历证明\n3. 近期照片",
                "周报。" to "周报",
            )

        private val HINTS_FEW_SHOT_USER =
            "<asr_hints>\n" +
                "「密等」备选：幂等 / 密度\n" +
                "「持器」备选：湿器 / 池器\n" +
                "「张明」备选：章明 / 张铭\n" +
                "</asr_hints>\n" +
                wrap("这个接口需要保证密等性，张明建议继续佩戴间隙保持器")

        private const val HINTS_FEW_SHOT_ASSISTANT =
            "这个接口需要保证幂等性，张明建议继续佩戴间隙保持器。"
    }

    class CorrectionException(
        message: String,
    ) : Exception(message)

    @Serializable
    private data class ChatMessage(
        val role: String,
        val content: String,
    )

    @Serializable
    private data class ChatRequest(
        val model: String,
        val temperature: Float,
        @SerialName("max_tokens") val maxTokens: Int,
        val messages: List<ChatMessage>,
    )

    @Serializable
    private data class ChatMessageContent(
        val content: String? = null,
    )

    @Serializable
    private data class ChatChoice(
        val message: ChatMessageContent? = null,
        @SerialName("finish_reason") val finishReason: String? = null,
    )

    @Serializable
    private data class ChatResponse(
        val choices: List<ChatChoice> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun correct(
        config: LlmConfig,
        asrText: String,
        glossary: List<String> = emptyList(),
        hints: List<AcousticHint> = emptyList(),
    ): String {
        if (config.baseUrl.isBlank() || config.model.isBlank()) return asrText
        val deadlineMs = config.timeoutSeconds.coerceAtLeast(1) * 1000L
        return try {
            val corrected =
                withTimeoutOrNull(deadlineMs) {
                    requestCorrection(config, asrText, glossary, hints)
                }
            if (corrected == null) {
                Timber.w("AI correction timed out after %ds, falling back to ASR text", config.timeoutSeconds)
                asrText
            } else {
                corrected
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Exception) {
            Timber.w("AI correction failed (%s), falling back to ASR text", t.javaClass.simpleName)
            asrText
        }
    }

    /** For the settings screen's "test correction" button — reports the real failure reason. */
    suspend fun test(
        config: LlmConfig,
        text: String,
    ): Result<String> {
        val deadlineMs = config.timeoutSeconds.coerceAtLeast(1) * 1000L
        return try {
            val corrected =
                withTimeoutOrNull(deadlineMs) {
                    requestCorrection(config, text, emptyList(), emptyList())
                } ?: throw CorrectionException("request timed out after ${config.timeoutSeconds}s")
            Result.success(corrected)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Exception) {
            Result.failure(t)
        }
    }

    private suspend fun requestCorrection(
        config: LlmConfig,
        asrText: String,
        glossary: List<String>,
        hints: List<AcousticHint>,
    ): String {
        val endpoint =
            when (val resolved = LlmEndpoint.resolve(config.baseUrl)) {
                is LlmEndpoint.Result.Valid -> resolved.url
                is LlmEndpoint.Result.Invalid -> throw CorrectionException("invalid base URL: ${resolved.reason}")
            }
        if (config.model.isBlank()) {
            throw CorrectionException("model is empty")
        }

        val requestBody =
            ChatRequest(
                model = config.model,
                temperature = config.temperature,
                maxTokens = maxOf(config.maxTokens, asrText.length * 2 + 128),
                messages =
                buildList {
                    add(ChatMessage(role = "system", content = config.systemPrompt))
                    FEW_SHOT_MESSAGES.forEach { (input, output) ->
                        add(ChatMessage(role = "user", content = wrap(input)))
                        add(ChatMessage(role = "assistant", content = output))
                    }
                    add(ChatMessage(role = "user", content = HINTS_FEW_SHOT_USER))
                    add(ChatMessage(role = "assistant", content = HINTS_FEW_SHOT_ASSISTANT))
                    add(ChatMessage(role = "user", content = buildUserMessage(asrText, glossary, hints)))
                },
            )
        val requestJson = json.encodeToString(requestBody)
        val timeoutMs = config.timeoutSeconds.coerceAtLeast(1) * 1000

        // Run blocking HttpURLConnection I/O via suspendCancellableCoroutine on an independent IO
        // scope: HttpURLConnection.getResponseCode()/disconnect() share an internal monitor lock,
        // so disconnecting off-thread lets caller cancellation and total deadlines complete
        // immediately while still closing the underlying stream/socket promptly.
        val body =
            suspendCancellableCoroutine { cont ->
                val connRef = AtomicReference<HttpURLConnection?>(null)
                val streamRef = AtomicReference<InputStream?>(null)

                cont.invokeOnCancellation {
                    ioScope.launch {
                        runCatching { streamRef.getAndSet(null)?.close() }
                        runCatching { connRef.get()?.disconnect() }
                    }
                }

                ioScope.launch {
                    val connection =
                        try {
                            (URI(endpoint).toURL().openConnection() as HttpURLConnection).also {
                                connRef.set(it)
                                it.requestMethod = "POST"
                                it.doOutput = true
                                it.connectTimeout = timeoutMs
                                it.readTimeout = timeoutMs
                                it.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                                if (config.apiKey.isNotBlank()) {
                                    it.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                                }
                            }
                        } catch (t: Exception) {
                            if (cont.isActive) cont.resumeWithException(t)
                            return@launch
                        }

                    try {
                        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
                        connection.outputStream.use { it.write(requestJson.toByteArray(Charsets.UTF_8)) }

                        val responseCode = connection.responseCode
                        if (responseCode !in 200..299) {
                            // Do not include raw errorBody in exception/logs: error responses may echo user text.
                            throw CorrectionException("HTTP $responseCode")
                        }

                        val responseBody =
                            connection.inputStream.use { input ->
                                streamRef.set(input)
                                try {
                                    readBoundedUtf8(input, MAX_RESPONSE_BYTES, deadlineNanos)
                                } finally {
                                    streamRef.set(null)
                                }
                            }
                        if (cont.isActive) cont.resume(responseBody)
                    } catch (t: Exception) {
                        if (cont.isActive) cont.resumeWithException(t)
                    } finally {
                        runCatching { connection.disconnect() }
                    }
                }
            }

        val response =
            try {
                json.decodeFromString<ChatResponse>(body)
            } catch (t: Exception) {
                throw CorrectionException("malformed response: ${t.message}")
            }

        val choice = response.choices.firstOrNull() ?: throw CorrectionException("empty choices")
        if (choice.finishReason == "length") {
            throw CorrectionException("response was truncated (finish_reason=length)")
        }
        return sanitizeResponse(choice.message?.content.orEmpty())
            ?: throw CorrectionException("empty or malformed response content")
    }

    private fun readBoundedUtf8(
        input: InputStream,
        maxBytes: Int,
        deadlineNanos: Long,
    ): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            if (System.nanoTime() > deadlineNanos) {
                throw CorrectionException("response exceeded total deadline")
            }
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw CorrectionException("response exceeded $maxBytes bytes")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
