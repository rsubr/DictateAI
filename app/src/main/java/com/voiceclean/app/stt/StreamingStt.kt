package com.voiceclean.app.stt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Which runtime executes a speech model. Chosen per catalog model (see D38). */
enum class SttBackend(val label: String) {
    WHISPER("whisper.cpp"),
    PARAKEET_ONNX("Parakeet (ONNX)"),
}

/**
 * The selected speech model on disk. [path] = the model file (single-file models, e.g. Whisper .bin) or the model
 * directory (multi-file models); [files] maps catalog file name -> absolute path for every file of the model.
 */
data class ActiveSttModel(
    val modelId: String,
    val backend: SttBackend,
    val path: String,
    val files: Map<String, String> = emptyMap(),
)

/** What a streaming engine reports while audio is fed in. */
sealed interface SttEvent {
    /** Provisional text of the utterance in progress (replaces the previous partial). */
    data class Partial(val text: String) : SttEvent
    /** Final text of a segment. [endOfUtterance] = the engine detected the end of the utterance (e.g. `<EOU>`). */
    data class Final(val text: String, val endOfUtterance: Boolean = true) : SttEvent
}

/** Stateful decoding session of a [StreamingSttEngine] (encoder/decoder caches live here). */
interface SttSession : AutoCloseable {
    /** Feeds 16 kHz mono float audio of any length; the engine re-chunks to its frame size. */
    fun accept(pcm: FloatArray): List<SttEvent>
    /** End of input: flushes the decoder and returns the trailing events. */
    fun finish(): List<SttEvent>
    override fun close() {}
}

/** Engine with native streaming (cache-aware encoder), e.g. Parakeet EOU. Whisper is not one: it uses [SttEngine]. */
interface StreamingSttEngine {
    suspend fun load(model: ActiveSttModel)
    fun openSession(): SttSession
    fun unload()
}

/**
 * Common surface of everything that turns a microphone chunk flow into a [Transcript] (what the UI consumes).
 * Implemented by [StreamingTranscriber] (Whisper sliding window) and [NativeStreamingTranscriber] (on top of [StreamingSttEngine]).
 */
interface Transcriber {
    val transcript: StateFlow<Transcript>
    /** Smoothed input level 0..1. */
    val level: StateFlow<Float>
    val autoStopped: StateFlow<Boolean>
    val error: StateFlow<Throwable?>
    val modelLoading: StateFlow<Boolean>
    fun start(scope: CoroutineScope, audio: Flow<FloatArray>): Job
    suspend fun stop(): String
    fun insertBreak()
}

/**
 * Chooses the engine by the active model's [SttBackend]. [whisper] is the batch engine; [parakeet] is the streaming
 * engine (see ParakeetEngine). Load via [load] (ActiveSttModel) so the backend is known.
 */
class RoutingSttEngine(
    val whisper: SttEngine,
    val parakeet: StreamingSttEngine,
) : SttEngine {
    @Volatile var activeBackend: SttBackend = SttBackend.WHISPER; private set

    /** The streaming engine when the loaded model needs one, else null. */
    val streaming: StreamingSttEngine? get() = if (activeBackend == SttBackend.PARAKEET_ONNX) parakeet else null

    override suspend fun load(model: ActiveSttModel) {
        when (model.backend) {
            SttBackend.WHISPER -> { parakeet.unload(); activeBackend = SttBackend.WHISPER; whisper.load(model.path) }
            SttBackend.PARAKEET_ONNX -> { whisper.unload(); activeBackend = SttBackend.PARAKEET_ONNX; parakeet.load(model) }
        }
    }

    override suspend fun load(path: String) = load(ActiveSttModel("", SttBackend.WHISPER, path))

    override suspend fun awaitReady() { if (activeBackend == SttBackend.WHISPER) whisper.awaitReady() }

    override fun transcribe(pcm: FloatArray, prompt: String?): String = batch().transcribe(pcm, prompt)
    override fun transcribe(pcm: FloatArray, prompt: String?, opts: DecodeOpts): String = batch().transcribe(pcm, prompt, opts)

    private fun batch(): SttEngine {
        check(activeBackend == SttBackend.WHISPER) { "The active speech model is a streaming model; use openSession()" }
        return whisper
    }

    override fun unload() { whisper.unload(); parakeet.unload() }
}
