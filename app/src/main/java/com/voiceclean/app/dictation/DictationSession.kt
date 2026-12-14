package com.voiceclean.app.dictation

import com.voiceclean.app.audio.AudioPump
import com.voiceclean.app.audio.AudioSource
import com.voiceclean.app.di.EngineProvider
import com.voiceclean.app.stt.Transcriber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Only one dictation (Home screen or keyboard) records at a time: a new one asks the previous one to stop. */
class SessionArbiter {
    private var owner: DictationSession? = null

    fun claim(s: DictationSession) {
        val prev = owner
        owner = s
        prev?.preempt()
    }

    fun release(s: DictationSession) { if (owner === s) owner = null }
}

/**
 * One recording, shared by the Home screen and the voice keyboard: capture starts at once (buffered while the speech
 * model loads), then [stop] drains everything captured into the final text (D44). Single use; call from [scope]'s thread.
 */
class DictationSession(
    private val engines: EngineProvider,
    private val createTranscriber: () -> Transcriber,
    private val audioSource: AudioSource,
    private val scope: CoroutineScope,
    private val listener: Listener,
    private val arbiter: SessionArbiter? = null,
) {
    interface Listener {
        /** [full] = committed + provisional text of this session; [partial] = the provisional tail. */
        fun onTranscript(full: String, partial: String)
        fun onLevel(level: Float)
        /** The speech model is loaded and transcribing. */
        fun onReady() {}
        /** The speech model could not be loaded; the session is over. */
        fun onLoadFailed(e: Throwable)
        /** Capture or transcription failed; the owner should [stop]. */
        fun onError(e: Throwable)
        /** Long silence, or another front end started dictating; the owner should [stop]. */
        fun onAutoStop()
    }

    private val pump = AudioPump(audioSource)
    private var startJob: Job? = null
    private var observeJob: Job? = null
    private var transcriber: Transcriber? = null
    private var ended = false

    fun start() {
        arbiter?.claim(this)
        engines.beginSession()
        pump.start(scope)
        startJob = scope.launch {
            try {
                engines.ensureSttLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                pump.cancel()
                end()
                listener.onLoadFailed(e)
                return@launch
            }
            val t = createTranscriber()
            transcriber = t
            t.start(scope, pump.audio)
            listener.onReady()
            // NOT a child of startJob: these collectors never complete, and stop() joins startJob.
            observeJob = scope.launch {
                launch { t.transcript.collect { listener.onTranscript(it.full, it.partial) } }
                launch { t.level.collect { listener.onLevel(it) } }
                launch { t.error.collect { if (it != null) listener.onError(it) } }
                launch { t.autoStopped.collect { if (it) listener.onAutoStop() } }
            }
        }
    }

    fun insertBreak() { transcriber?.insertBreak() }

    internal fun preempt() { if (!ended) listener.onAutoStop() }

    /** Stops the mic and returns the full text, or null if the speech model never loaded. Never drops audio. */
    suspend fun stop(): String? {
        pump.stop()
        startJob?.join()
        val t = transcriber
        if (t == null) {
            observeJob?.cancel()
            end()
            return null
        }
        val text = t.stop().trim { it == ' ' || it == '\t' }
        observeJob?.cancel()
        end()
        return text
    }

    /** Abort: audio and text are discarded. */
    fun cancel() {
        val t = transcriber
        transcriber = null
        pump.cancel()
        startJob?.cancel()
        observeJob?.cancel()
        if (t != null) scope.launch { t.stop() }
        end()
    }

    private fun end() {
        if (ended) return
        ended = true
        arbiter?.release(this)
        engines.endSession()
    }
}
