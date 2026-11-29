/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.osfans.trime.data.voice.asr.AcousticHintExtractor
import com.osfans.trime.data.voice.asr.CmvnStats
import com.osfans.trime.data.voice.asr.CtcDecoder
import com.osfans.trime.data.voice.asr.FbankFrontend
import com.osfans.trime.data.voice.asr.LfrCmvn
import com.osfans.trime.data.voice.asr.TokensLoader
import com.osfans.trime.data.voice.asr.hotword.ContextGraph
import com.osfans.trime.data.voice.asr.hotword.CtcPrefixBeamSearch
import com.osfans.trime.data.voice.asr.hotword.HotwordCompiler
import com.osfans.trime.data.voice.asr.hotword.TokenTrie
import com.osfans.trime.data.voice.vocab.VocabularyConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Local low-confidence acoustic alternative (HINT-5).
 * Privacy invariant: never log [surface] or [alternatives] to Timber/system logs.
 */
data class AcousticHint(
    val surface: String,
    val alternatives: List<String>,
    val bestMargin: Double,
)

/** Recognition output carrying both 1-best raw text and optional local acoustic hints. */
data class RecognitionResult(
    val text: String,
    val hints: List<AcousticHint> = emptyList(),
)

/**
 * Pure-data recognition interface — no `ai.onnxruntime.*` type ever leaves [SenseVoiceEngine].
 */
interface RecognitionEngine {
    /** Runs one offline recognition pass over [samples] (mono, 16kHz, range roughly -1..1). */
    suspend fun decode(
        samples: FloatArray,
        variant: VoiceModelVariant,
        language: String,
        itn: Boolean,
        numThreads: Int,
        vocabulary: VocabularyConfig = VocabularyConfig.EMPTY,
    ): String

    /**
     * Runs offline recognition and additionally extracts local low-confidence acoustic hints
     * (`<asr_hints>`) directly from CTC logits when LLM correction is enabled.
     */
    suspend fun decodeWithHints(
        samples: FloatArray,
        variant: VoiceModelVariant,
        language: String,
        itn: Boolean,
        numThreads: Int,
        vocabulary: VocabularyConfig = VocabularyConfig.EMPTY,
    ): RecognitionResult = RecognitionResult(decode(samples, variant, language, itn, numThreads, vocabulary))

    /** Optional preload hook (invoked during recording so model load overlaps speech). */
    suspend fun preload(
        variant: VoiceModelVariant,
        language: String,
        itn: Boolean,
        numThreads: Int,
    ) = Unit

    suspend fun unloadNow()

    /** Event-driven idle unload scheduling (`>0` delay minutes, `0` immediate, `<0` keep resident). */
    fun scheduleIdleUnload(minutes: Int) = Unit

    fun cancelScheduledUnload() = Unit
}

/**
 * Direct ONNX Runtime SenseVoice-Small inference engine:
 * `FbankFrontend` → `LfrCmvn` → `OrtSession` → `CtcDecoder` / `CtcPrefixBeamSearch` → `AcousticHintExtractor`.
 *
 * Compatible with existing downloaded `sherpa-onnx` SenseVoice archives (`model.int8.onnx` + `tokens.txt`),
 * reading CMVN, LFR, language IDs, and ITN IDs directly from ONNX `metadata_props`.
 *
 * All state is guarded by [mutex] on [Dispatchers.Default] so native calls never touch the IME main thread.
 */
class SenseVoiceEngine(
    private val context: Context,
) : RecognitionEngine {
    sealed interface State {
        data object Unloaded : State

        data object Loading : State

        data object Ready : State

        data class Failed(
            val reason: String,
        ) : State
    }

    class DecodeException(
        message: String,
    ) : Exception(message)

    private data class LoadedKey(
        val variant: VoiceModelVariant,
        val numThreads: Int,
        val modelLastModified: Long,
        val modelLength: Long,
        val tokensLastModified: Long,
        val tokensLength: Long,
    )

    private data class ModelMetadata(
        val lfrWindowSize: Int,
        val lfrWindowShift: Int,
        val normalizeSamples: Boolean,
        val withItnId: Int,
        val withoutItnId: Int,
        val lang2Id: Map<String, Int>,
        val cmvn: CmvnStats,
        val inputFeatName: String,
        val inputLenName: String,
        val inputLangName: String,
        val inputTextNormName: String,
        val outputLogitsName: String,
    )

    private class LoadedModel(
        val key: LoadedKey,
        val session: OrtSession,
        val metadata: ModelMetadata,
        val frontend: FbankFrontend,
        val tokens: List<String>,
    ) {
        var tokenTrie: TokenTrie? = null
        var tokenClasses: CtcPrefixBeamSearch.TokenClasses? = null
        var hintMetadata: AcousticHintExtractor.TokenMetadata? = null

        var compiledVocabulary: VocabularyConfig? = null
        var contextGraph: ContextGraph? = null
        var beamParams: CtcPrefixBeamSearch.Parameters? = null

        fun ensureHintMetadata(): AcousticHintExtractor.TokenMetadata = hintMetadata ?: AcousticHintExtractor.TokenMetadata(tokens).also { hintMetadata = it }

        fun ensureHotwordGraph(vocabulary: VocabularyConfig): Pair<ContextGraph, CtcPrefixBeamSearch.Parameters>? {
            if (!vocabulary.biasesRecognition) {
                compiledVocabulary = vocabulary
                contextGraph = null
                beamParams = null
                return null
            }
            if (compiledVocabulary == vocabulary) {
                val g = contextGraph
                val p = beamParams
                return if (g != null && p != null) g to p else null
            }
            val params = CtcPrefixBeamSearch.Parameters.preset(vocabulary.bias)
            if (params == null) {
                compiledVocabulary = vocabulary
                contextGraph = null
                beamParams = null
                return null
            }
            val trie = tokenTrie ?: TokenTrie(tokens).also { tokenTrie = it }
            if (tokenClasses == null) tokenClasses = CtcPrefixBeamSearch.TokenClasses(tokens)
            val compiled = HotwordCompiler.compile(vocabulary, trie)
            compiledVocabulary = vocabulary
            if (compiled.sequences.isEmpty()) {
                contextGraph = null
                beamParams = null
                return null
            }
            val graph = ContextGraph(compiled.sequences, params.perTokenBias, params.maxScoredDepth)
            contextGraph = graph
            beamParams = params
            Timber.d(
                "Compiled hotword graph: entries=%d, sequences=%d, nodes=%d",
                vocabulary.entries.size,
                compiled.sequences.size,
                graph.nodeCount,
            )
            return graph to params
        }

        fun close() {
            runCatching { session.close() }
        }
    }

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val unloadLock = Any()
    private var idleUnloadJob: Job? = null
    private val _state = MutableStateFlow<State>(State.Unloaded)
    val state: StateFlow<State> = _state.asStateFlow()

    private var loaded: LoadedModel? = null

    /** Preloads the engine so the first [decode] call doesn't pay the model-load cost. */
    override suspend fun preload(
        variant: VoiceModelVariant,
        @Suppress("UNUSED_PARAMETER") language: String,
        @Suppress("UNUSED_PARAMETER") itn: Boolean,
        numThreads: Int,
    ) {
        cancelScheduledUnload()
        // Run on engineScope so caller cancellation unblocks immediately while mutex protects ORT.
        engineScope
            .async {
                mutex.withLock { ensureLoadedLocked(variant, numThreads) }
                Unit
            }.await()
    }

    override suspend fun decode(
        samples: FloatArray,
        variant: VoiceModelVariant,
        language: String,
        itn: Boolean,
        numThreads: Int,
        vocabulary: VocabularyConfig,
    ): String = runRecognition(
        samples = samples,
        variant = variant,
        language = language,
        itn = itn,
        numThreads = numThreads,
        vocabulary = vocabulary,
        collectHints = false,
    ).text

    override suspend fun decodeWithHints(
        samples: FloatArray,
        variant: VoiceModelVariant,
        language: String,
        itn: Boolean,
        numThreads: Int,
        vocabulary: VocabularyConfig,
    ): RecognitionResult = runRecognition(
        samples = samples,
        variant = variant,
        language = language,
        itn = itn,
        numThreads = numThreads,
        vocabulary = vocabulary,
        collectHints = true,
    )

    override suspend fun unloadNow() {
        cancelScheduledUnload()
        withContext(Dispatchers.Default) {
            mutex.withLock {
                loaded?.close()
                loaded = null
                _state.value = State.Unloaded
            }
        }
    }

    override fun cancelScheduledUnload() {
        synchronized(unloadLock) {
            idleUnloadJob?.cancel()
            idleUnloadJob = null
        }
    }

    override fun scheduleIdleUnload(minutes: Int) {
        synchronized(unloadLock) {
            idleUnloadJob?.cancel()
            idleUnloadJob =
                when {
                    minutes < 0 -> null

                    minutes == 0 -> engineScope.launch { unloadNow() }

                    else ->
                        engineScope.launch {
                            delay(minutes * 60_000L)
                            unloadNow()
                        }
                }
        }
    }

    private suspend fun runRecognition(
        samples: FloatArray,
        variant: VoiceModelVariant,
        language: String,
        itn: Boolean,
        numThreads: Int,
        vocabulary: VocabularyConfig,
        collectHints: Boolean,
    ): RecognitionResult {
        cancelScheduledUnload()
        // Run native ORT inference in engineScope so caller timeout/cancellation can exit
        // immediately without prematurely closing OrtSession or allowing concurrent native access.
        return engineScope
            .async {
                mutex.withLock {
                    if (samples.size < FbankFrontend.MINIMUM_SAMPLES) {
                        return@withLock RecognitionResult("")
                    }
                    val model = ensureLoadedLocked(variant, numThreads)
                    val meta = model.metadata

                    val fbank = model.frontend.computeFlat(samples, scaleToInt16 = !meta.normalizeSamples)
                    if (fbank.frameCount <= 0) return@withLock RecognitionResult("")

                    val lfr =
                        LfrCmvn.applyFlat(
                            fbank = fbank.data,
                            frameCount = fbank.frameCount,
                            melDim = fbank.melDim,
                            windowSize = meta.lfrWindowSize,
                            windowShift = meta.lfrWindowShift,
                            cmvn = meta.cmvn,
                        )
                    if (lfr.frameCount <= 0) return@withLock RecognitionResult("")

                    val langId = meta.lang2Id[language] ?: meta.lang2Id["auto"] ?: 0
                    val textNormId = if (itn) meta.withItnId else meta.withoutItnId

                    val env = OrtEnvironment.getEnvironment()
                    var featTensor: OnnxTensor? = null
                    var lenTensor: OnnxTensor? = null
                    var langTensor: OnnxTensor? = null
                    var normTensor: OnnxTensor? = null
                    try {
                        featTensor =
                            OnnxTensor.createTensor(
                                env,
                                FloatBuffer.wrap(lfr.data),
                                longArrayOf(1L, lfr.frameCount.toLong(), lfr.featureDim.toLong()),
                            )
                        lenTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(lfr.frameCount)), longArrayOf(1L))
                        langTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(langId)), longArrayOf(1L))
                        normTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(textNormId)), longArrayOf(1L))

                        val inputs =
                            mapOf(
                                meta.inputFeatName to featTensor,
                                meta.inputLenName to lenTensor,
                                meta.inputLangName to langTensor,
                                meta.inputTextNormName to normTensor,
                            )

                        model.session.run(inputs, setOf(meta.outputLogitsName)).use { result ->
                            val logitsTensor =
                                result.get(meta.outputLogitsName).orElse(null) as? OnnxTensor
                                    ?: throw DecodeException("Missing output tensor ${meta.outputLogitsName}")
                            val shape = logitsTensor.info.shape
                            if (shape.size != 3 || shape[0] != 1L) {
                                throw DecodeException("Unexpected logits shape: ${shape.contentToString()}")
                            }
                            val numOutFrames = shape[1].toInt()
                            val vocabSize = shape[2].toInt()
                            val logitsBuffer = logitsTensor.floatBuffer

                            decodeFromLogits(
                                model = model,
                                logits = logitsBuffer,
                                numOutFrames = numOutFrames,
                                vocabSize = vocabSize,
                                vocabulary = vocabulary,
                                collectHints = collectHints,
                            )
                        }
                    } finally {
                        runCatching { featTensor?.close() }
                        runCatching { lenTensor?.close() }
                        runCatching { langTensor?.close() }
                        runCatching { normTensor?.close() }
                    }
                }
            }.await()
    }

    private fun decodeFromLogits(
        model: LoadedModel,
        logits: FloatBuffer,
        numOutFrames: Int,
        vocabSize: Int,
        vocabulary: VocabularyConfig,
        collectHints: Boolean,
    ): RecognitionResult {
        val tokens = model.tokens
        val hotword = model.ensureHotwordGraph(vocabulary)
        var nonBlankMaxima: FloatArray? = null

        if (hotword != null) {
            val (graph, params) = hotword
            val classes = model.tokenClasses!!
            val beamResult =
                try {
                    CtcPrefixBeamSearch.decode(
                        logits = logits,
                        numFrames = numOutFrames,
                        vocabSize = vocabSize,
                        graph = graph,
                        classes = classes,
                        parameters = params,
                        computeGreedyOnMiss = !collectHints,
                    )
                } catch (t: Exception) {
                    Timber.w(t, "Hotword beam search failed, falling back to greedy")
                    null
                }
            if (beamResult != null) {
                if (beamResult.hotwordHits > 0) {
                    val rawText = CtcDecoder.tokensToRawText(beamResult.tokens, tokens)
                    if (!collectHints) return RecognitionResult(rawText)
                    val hints =
                        extractHintsSafely(
                            logits = logits,
                            numOutFrames = numOutFrames,
                            vocabSize = vocabSize,
                            aligned =
                            AcousticHintExtractor.forcedAlign(
                                logits = logits,
                                numFrames = numOutFrames,
                                vocabSize = vocabSize,
                                tokens = beamResult.tokens,
                                tokenStrings = tokens,
                                graph = graph,
                            ),
                            fullText = TextPostProcessor.process(rawText, trimTrailingPunctuation = false),
                            metadata = model.ensureHintMetadata(),
                        )
                    return RecognitionResult(rawText, hints)
                }
                if (!collectHints) {
                    // Reuse greedy tokens already computed with nonBlankMaxima pruning.
                    return RecognitionResult(CtcDecoder.tokensToRawText(beamResult.tokens, tokens))
                }
                nonBlankMaxima = beamResult.nonBlankMaxima
            }
        }

        if (!collectHints) {
            val ids = CtcDecoder.greedyTokens(logits, numOutFrames, vocabSize, nonBlankMaxima)
            return RecognitionResult(CtcDecoder.tokensToRawText(ids, tokens))
        }

        val greedy = CtcDecoder.greedyAlignedTokens(logits, numOutFrames, vocabSize, tokens, nonBlankMaxima)
        val rawText = CtcDecoder.tokensToRawText(greedy.ids, tokens)
        val hints =
            extractHintsSafely(
                logits = logits,
                numOutFrames = numOutFrames,
                vocabSize = vocabSize,
                aligned = greedy.aligned,
                fullText = TextPostProcessor.process(rawText, trimTrailingPunctuation = false),
                metadata = model.ensureHintMetadata(),
            )
        return RecognitionResult(rawText, hints)
    }

    private fun extractHintsSafely(
        logits: FloatBuffer,
        numOutFrames: Int,
        vocabSize: Int,
        aligned: List<com.osfans.trime.data.voice.asr.AlignedToken>?,
        fullText: String,
        metadata: AcousticHintExtractor.TokenMetadata,
    ): List<AcousticHint> {
        if (aligned == null || aligned.isEmpty() || fullText.isEmpty()) return emptyList()
        return try {
            AcousticHintExtractor.extract(
                logits = logits,
                numFrames = numOutFrames,
                vocabSize = vocabSize,
                aligned = aligned,
                fullText = fullText,
                metadata = metadata,
            )
        } catch (t: Exception) {
            Timber.w(t, "Acoustic hint extraction failed, proceeding without hints")
            emptyList()
        }
    }

    private fun ensureLoadedLocked(
        variant: VoiceModelVariant,
        numThreads: Int,
    ): LoadedModel {
        val dir = VoiceModelManager.modelDir(context, variant)
        val modelFile = File(dir, VoiceModelVariant.MODEL_FILE_NAME)
        val tokensFile = File(dir, VoiceModelVariant.TOKENS_FILE_NAME)
        if (!modelFile.exists() || !tokensFile.exists()) {
            loaded?.close()
            loaded = null
            val reason = "model not installed"
            _state.value = State.Failed(reason)
            throw DecodeException(reason)
        }

        val wanted =
            LoadedKey(
                variant = variant,
                numThreads = numThreads,
                modelLastModified = modelFile.lastModified(),
                modelLength = modelFile.length(),
                tokensLastModified = tokensFile.lastModified(),
                tokensLength = tokensFile.length(),
            )
        loaded?.let { if (it.key == wanted) return it }

        loaded?.close()
        loaded = null
        _state.value = State.Loading

        return try {
            val tokens = TokensLoader.load(tokensFile)
            if (tokens.size <= 1) {
                throw DecodeException("tokens.txt is empty or invalid")
            }

            val env = OrtEnvironment.getEnvironment()
            val opts =
                OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(numThreads.coerceIn(1, 8))
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    // Significantly reduces resident memory (~30-35% savings on SenseVoice-Small)
                    // with negligible latency impact (voice-typer DESIGN.md §4.3).
                    addConfigEntry("session.disable_prepacking", "1")
                }

            val session =
                try {
                    env.createSession(modelFile.absolutePath, opts)
                } finally {
                    opts.close()
                }

            val metadata =
                try {
                    parseModelMetadata(session)
                } catch (t: Throwable) {
                    runCatching { session.close() }
                    throw t
                }

            val built =
                LoadedModel(
                    key = wanted,
                    session = session,
                    metadata = metadata,
                    frontend = FbankFrontend(),
                    tokens = tokens,
                )
            loaded = built
            _state.value = State.Ready
            built
        } catch (t: Throwable) {
            Timber.e(t, "Failed to load SenseVoice engine")
            _state.value = State.Failed(t.message ?: t.javaClass.simpleName)
            throw DecodeException(t.message ?: "failed to load engine")
        }
    }

    private fun parseModelMetadata(session: OrtSession): ModelMetadata {
        val custom = session.metadata.customMetadata
        val lfrWindowSize = custom["lfr_window_size"]?.toIntOrNull() ?: 7
        val lfrWindowShift = custom["lfr_window_shift"]?.toIntOrNull() ?: 6
        val normalizeSamples = (custom["normalize_samples"]?.toIntOrNull() ?: 0) != 0
        val withItnId = custom["with_itn"]?.toIntOrNull() ?: 14
        val withoutItnId = custom["without_itn"]?.toIntOrNull() ?: 15

        val lang2Id =
            mapOf(
                "auto" to (custom["lang_auto"]?.toIntOrNull() ?: 0),
                "zh" to (custom["lang_zh"]?.toIntOrNull() ?: 3),
                "en" to (custom["lang_en"]?.toIntOrNull() ?: 4),
                "yue" to (custom["lang_yue"]?.toIntOrNull() ?: 7),
                "ja" to (custom["lang_ja"]?.toIntOrNull() ?: 11),
                "ko" to (custom["lang_ko"]?.toIntOrNull() ?: 12),
            )

        val negMeanStr = custom["neg_mean"] ?: throw DecodeException("ONNX metadata missing neg_mean")
        val invStddevStr = custom["inv_stddev"] ?: throw DecodeException("ONNX metadata missing inv_stddev")
        val cmvn = CmvnStats.parseCommaSeparated(negMeanStr, invStddevStr)

        val inputs = session.inputNames
        val outputs = session.outputNames
        val featName = firstPresent(inputs, "x", "speech")
        val lenName = firstPresent(inputs, "x_length", "speech_lengths")
        val langName = firstPresent(inputs, "language")
        val normName = firstPresent(inputs, "text_norm", "textnorm")
        val logitsName = firstPresent(outputs, "logits", "ctc_logits")

        return ModelMetadata(
            lfrWindowSize = lfrWindowSize,
            lfrWindowShift = lfrWindowShift,
            normalizeSamples = normalizeSamples,
            withItnId = withItnId,
            withoutItnId = withoutItnId,
            lang2Id = lang2Id,
            cmvn = cmvn,
            inputFeatName = featName,
            inputLenName = lenName,
            inputLangName = langName,
            inputTextNormName = normName,
            outputLogitsName = logitsName,
        )
    }

    private fun firstPresent(
        names: Set<String>,
        vararg candidates: String,
    ): String = candidates.firstOrNull { it in names }
        ?: throw DecodeException("Model missing expected tensor (${candidates.joinToString("/")}); available=$names")

    companion object {
        const val SAMPLE_RATE = 16_000

        @Volatile
        private var sharedInstance: SenseVoiceEngine? = null

        /**
         * Process-wide shared engine instance so `InputView` theme rebuilds and the settings
         * recording test dialog never duplicate the ~228MB ONNX session in memory, and deleting
         * or re-installing a model can unload it immediately.
         */
        fun shared(context: Context): SenseVoiceEngine = sharedInstance ?: synchronized(this) {
            sharedInstance ?: SenseVoiceEngine(context.applicationContext).also { sharedInstance = it }
        }

        /** Best-effort unload of the shared instance if one was ever created. */
        fun unloadSharedAsync() {
            sharedInstance?.scheduleIdleUnload(0)
        }
    }
}
