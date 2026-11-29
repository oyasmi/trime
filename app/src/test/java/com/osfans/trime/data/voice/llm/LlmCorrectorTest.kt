// SPDX-FileCopyrightText: 2015 - 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.data.voice.llm

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress

/**
 * [LlmCorrector.correct] must never throw and must never lose the user's ASR text: every one of
 * these failure modes falls back to the original text unchanged. See
 * doc/voice-input-design.md's D6.
 */
class LlmCorrectorTest :
    StringSpec({
        val asrText = "因该是这样地"

        fun config(
            baseUrl: String,
            timeoutSeconds: Int = 2,
        ) = LlmConfig(
            baseUrl = baseUrl,
            apiKey = "sk-test",
            model = "test-model",
            temperature = 0f,
            maxTokens = 800,
            timeoutSeconds = timeoutSeconds,
            systemPrompt = "correct the text",
        )

        fun withServer(
            handler: HttpHandler,
            block: (baseUrl: String) -> Unit,
        ) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/v1/chat/completions", handler)
            server.start()
            try {
                block("http://127.0.0.1:${server.address.port}/v1")
            } finally {
                server.stop(0)
            }
        }

        fun jsonResponse(
            exchange: HttpExchange,
            status: Int,
            body: String,
        ) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        "returns corrected text on a normal successful response" {
            withServer(
                { exchange ->
                    jsonResponse(
                        exchange,
                        200,
                        """{"choices":[{"message":{"content":"应该是这样的"},"finish_reason":"stop"}]}""",
                    )
                },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe "应该是这样的"
                }
            }
        }

        "sends the fixed few-shot pairs between the system prompt and the wrapped user text" {
            var capturedBody: String? = null
            withServer(
                { exchange ->
                    capturedBody = exchange.requestBody.bufferedReader().use { it.readText() }
                    jsonResponse(
                        exchange,
                        200,
                        """{"choices":[{"message":{"content":"应该是这样的"},"finish_reason":"stop"}]}""",
                    )
                },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe "应该是这样的"
                }
            }
            val messages = Json.parseToJsonElement(capturedBody!!).jsonObject["messages"]!!.jsonArray
            // system + 9 fixed few-shot pairs (a cacheable prefix) + the actual user text
            messages.size shouldBe 20
            messages.first().jsonObject["role"]!!.jsonPrimitive.content shouldBe "system"
            messages.first().jsonObject["content"]!!.jsonPrimitive.content shouldBe "correct the text"
            messages[4].jsonObject["content"]!!.jsonPrimitive.content shouldBe "Redis 的缓存过期时间配置好了吗？"
            messages.last().jsonObject["role"]!!.jsonPrimitive.content shouldBe "user"
            messages.last().jsonObject["content"]!!.jsonPrimitive.content shouldBe "<asr_text>\n$asrText\n</asr_text>"
        }

        "formats <glossary> and <asr_hints> before <asr_text> when present" {
            val msg =
                LlmCorrector.buildUserMessage(
                    text = "这个接口需要保证密等性",
                    glossary = listOf("Trime", "SenseVoice"),
                    hints =
                    listOf(
                        com.osfans.trime.data.voice.AcousticHint("密等", listOf("幂等", "密度"), 0.4),
                    ),
                )
            msg shouldBe
                "<glossary>Trime、SenseVoice</glossary>\n" +
                "<asr_hints>\n「密等」备选：幂等 / 密度\n</asr_hints>\n" +
                "<asr_text>\n这个接口需要保证密等性\n</asr_text>"
        }

        "strips echoed paired <asr_hints> and <glossary> blocks and falls back on unclosed tag leak" {
            LlmCorrector.sanitizeResponse("<asr_hints>\n「密等」备选：幂等\n</asr_hints>\n<asr_text>幂等性</asr_text>") shouldBe "幂等性"
            LlmCorrector.sanitizeResponse("<glossary>Trime</glossary>你好") shouldBe "你好"
            LlmCorrector.sanitizeResponse("前半句<asr_hints>未闭合") shouldBe null
        }

        "strips echoed <asr_text> tags from the response" {
            withServer(
                { exchange ->
                    jsonResponse(
                        exchange,
                        200,
                        """{"choices":[{"message":{"content":"<asr_text>应该是这样的</asr_text>"}}]}""",
                    )
                },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe "应该是这样的"
                }
            }
        }

        "falls back to the original text on HTTP 401" {
            withServer(
                { exchange -> jsonResponse(exchange, 401, """{"error":"unauthorized"}""") },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe asrText
                }
            }
        }

        "falls back to the original text on malformed JSON" {
            withServer(
                { exchange -> jsonResponse(exchange, 200, "not json at all") },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe asrText
                }
            }
        }

        "falls back to the original text on empty choices" {
            withServer(
                { exchange -> jsonResponse(exchange, 200, """{"choices":[]}""") },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe asrText
                }
            }
        }

        "falls back to the original text when finish_reason is length" {
            withServer(
                { exchange ->
                    jsonResponse(
                        exchange,
                        200,
                        """{"choices":[{"message":{"content":"truncated cont"},"finish_reason":"length"}]}""",
                    )
                },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe asrText
                }
            }
        }

        "falls back to the original text when the response content is blank" {
            withServer(
                { exchange -> jsonResponse(exchange, 200, """{"choices":[{"message":{"content":"  "}}]}""") },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe asrText
                }
            }
        }

        "falls back to the original text on a request timeout" {
            withServer(
                { exchange ->
                    Thread.sleep(3000)
                    jsonResponse(exchange, 200, """{"choices":[{"message":{"content":"too late"}}]}""")
                },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl, timeoutSeconds = 1), asrText) shouldBe asrText
                }
            }
        }

        "does not touch the network at all when base URL is blank" {
            runBlocking {
                LlmCorrector().correct(config(""), asrText) shouldBe asrText
            }
        }

        "test() reports success with the corrected text" {
            withServer(
                { exchange -> jsonResponse(exchange, 200, """{"choices":[{"message":{"content":"应该是这样的"}}]}""") },
            ) { baseUrl ->
                runBlocking {
                    val result = LlmCorrector().test(config(baseUrl), asrText)
                    result.getOrNull() shouldBe "应该是这样的"
                }
            }
        }

        "test() reports the real failure reason instead of falling back" {
            withServer(
                { exchange -> jsonResponse(exchange, 401, """{"error":"unauthorized"}""") },
            ) { baseUrl ->
                runBlocking {
                    val result = LlmCorrector().test(config(baseUrl), asrText)
                    result.isFailure shouldBe true
                }
            }
        }

        "enforces total deadline even when server trickles bytes faster than readTimeout" {
            withServer(
                { exchange ->
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { out ->
                        runCatching {
                            out.write("""{"choices":[{"message":{"content":"""".toByteArray())
                            out.flush()
                            repeat(10) {
                                Thread.sleep(300)
                                out.write("慢".toByteArray())
                                out.flush()
                            }
                            out.write(""""}]}""".toByteArray())
                        }
                    }
                },
            ) { baseUrl ->
                runBlocking {
                    val started = System.currentTimeMillis()
                    val result = LlmCorrector().correct(config(baseUrl, timeoutSeconds = 1), asrText)
                    val elapsed = System.currentTimeMillis() - started
                    result shouldBe asrText
                    elapsed shouldBeLessThan 2200L
                }
            }
        }

        "rethrows CancellationException and disconnects promptly when cancelled" {
            withServer(
                { exchange ->
                    runCatching {
                        Thread.sleep(5000)
                        jsonResponse(exchange, 200, """{"choices":[{"message":{"content":"never"}}]}""")
                    }
                },
            ) { baseUrl ->
                runBlocking {
                    var sawCancellation = false
                    val job =
                        launch {
                            try {
                                LlmCorrector().correct(config(baseUrl, timeoutSeconds = 10), asrText)
                            } catch (c: CancellationException) {
                                sawCancellation = true
                                throw c
                            }
                        }
                    delay(150)
                    val cancelStart = System.currentTimeMillis()
                    job.cancel()
                    job.join()
                    val cancelElapsed = System.currentTimeMillis() - cancelStart
                    sawCancellation shouldBe true
                    cancelElapsed shouldBeLessThan 1500L
                }
            }
        }

        "falls back to ASR text when response exceeds max size bound" {
            withServer(
                { exchange ->
                    val huge = "a".repeat(300 * 1024)
                    jsonResponse(exchange, 200, """{"choices":[{"message":{"content":"$huge"}}]}""")
                },
            ) { baseUrl ->
                runBlocking {
                    LlmCorrector().correct(config(baseUrl), asrText) shouldBe asrText
                }
            }
        }
    })
