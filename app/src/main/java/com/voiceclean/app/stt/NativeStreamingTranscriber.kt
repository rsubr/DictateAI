package com.voiceclean.app.stt

import com.voiceclean.app.audio.SAMPLE_RATE
import com.voiceclean.app.audio.Vad
import com.voiceclean.app.audio.rms
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/**
 * [Transcriber] on top of a [StreamingSttEngine] (Parakeet EOU): each microphone chunk (100 ms) goes straight into an
 * [SttSession]. `Partial` -> [Transcript.partial]; `Final` (end of utterance) -> appended to [Transcript.committed].
 * No window/re-decode tiers and no Whisper hallucination filter. The [Vad] is only used for the auto-stop after
 * [autoStopSilenceSec] without speech. The session runs on [dispatcher] (never the main thread).
 */
class NativeStreamingTranscriber(
    private val engine: StreamingSttEngine,
    private val vad: Vad,
    private val autoStopSilenceSec: Float = 8f,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** After [stop] the audio flow may keep delivering (queued chunks, mic tail) for at most this long. */
    private val drainTimeoutSec: Float = 2f,
) : Transcriber {
    private val _transcript = MutableStateFlow(Transcript())
    override val transcript: StateFlow<Transcript> = _transcript.asStateFlow()
    private val _level = MutableStateFlow(0f)
    override val level: StateFlow<Float> = _level.asStateFlow()
    private val _autoStopped = MutableStateFlow(false)
    override val autoStopped: StateFlow<Boolean> = _autoStopped.asStateFlow()
    private val _error = MutableStateFlow<Throwable?>(null)
    override val error: StateFlow<Throwable?> = _error.asStateFlow()
    private val _modelLoading = MutableStateFlow(false)
    override val modelLoading: StateFlow<Boolean> = _modelLoading.asStateFlow()

    @Volatile private var stopRequested = false   // auto-stop
    @Volatile private var stopSignal = CompletableDeferred<Unit>()
    @Volatile private var breakRequested = false
    private var job: Job? = null
    private var collectJob: Job? = null
    private var committed = ""
    private var partial = ""
    private var breakAfterCurrent = false

    /** Ends the paragraph after the utterance in progress (or right away when nothing is in progress). */
    override fun insertBreak() { breakRequested = true }

    override fun start(scope: CoroutineScope, audio: Flow<FloatArray>): Job {
        check(job?.isActive != true) { "already running" }
        stopRequested = false; breakRequested = false; stopSignal = CompletableDeferred()
        committed = ""; partial = ""; breakAfterCurrent = false
        _transcript.value = Transcript(); _autoStopped.value = false; _error.value = null
        vad.reset()
        val j = scope.launch(dispatcher) { run(this, audio) }
        job = j
        return j
    }

    override suspend fun stop(): String {
        stopSignal.complete(Unit)   // queued audio is still fed to the session, then finish() flushes the tail
        job?.join()
        return _transcript.value.full
    }

    private fun publish() { _transcript.value = Transcript(committed, partial) }

    private fun commit(text: String) {
        if (text.isNotEmpty()) committed = if (committed.isEmpty() || committed.endsWith("\n")) committed + text else "$committed $text"
        if (breakAfterCurrent) { addBreak(); breakAfterCurrent = false }
    }

    private fun addBreak() { if (committed.isNotEmpty() && !committed.endsWith("\n")) committed += "\n\n" }

    private fun apply(events: List<SttEvent>) {
        for (e in events) when (e) {
            is SttEvent.Partial -> partial = e.text
            is SttEvent.Final -> { partial = ""; commit(e.text) }
        }
        if (events.isNotEmpty()) publish()
    }

    private suspend fun run(scope: CoroutineScope, audio: Flow<FloatArray>) {
        var session: SttSession? = null
        try {
            session = engine.openSession()
            var smooth = 0f
            var silent = 0
            val autoStopSamples = (autoStopSilenceSec * SAMPLE_RATE).toInt()
            val collector = scope.launch {
                try {
                    audio.takeWhile { !stopRequested }.collect { chunk ->
                        smooth = 0.6f * smooth + 0.4f * (rms(chunk) * 6f).coerceIn(0f, 1f)
                        _level.value = smooth
                        if (vad.process(chunk)) silent = 0 else silent += chunk.size
                        if (breakRequested) {
                            breakRequested = false
                            if (partial.isNotEmpty()) breakAfterCurrent = true else { addBreak(); publish() }
                        }
                        apply(session.accept(chunk))
                        if (silent >= autoStopSamples) { _autoStopped.value = true; stopRequested = true }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Throwable) { _error.value = e }
            }
            collectJob = collector
            val watchdog = scope.launch {
                stopSignal.await()
                delay((drainTimeoutSec * 1000).toLong())
                collector.cancel()
            }
            collector.join()
            watchdog.cancel()
            if (_error.value == null) {
                apply(session.finish())
                if (partial.isNotEmpty()) { val p = partial; partial = ""; commit(p) }   // never lose shown text
            } else if (partial.isNotEmpty()) { val p = partial; partial = ""; commit(p) }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Throwable) { _error.value = e
        } finally {
            runCatching { session?.close() }
            _level.value = 0f
            partial = ""; publish()
        }
    }
}
