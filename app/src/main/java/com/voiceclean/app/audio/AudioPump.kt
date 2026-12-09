package com.voiceclean.app.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Starts capturing immediately and buffers every chunk in an unbounded channel, so no audio is lost while the speech
 * model loads or the transcriber is busy. [stop] ends capture gracefully ([AudioSource.stopCapture]) and waits until
 * the source has delivered its tail; the consumer of [audio] then sees every chunk followed by normal completion.
 */
class AudioPump(private val source: AudioSource) {
    private val channel = Channel<FloatArray>(Channel.UNLIMITED)
    private var job: Job? = null

    /** Everything captured so far and from now on; completes (or fails) when capture ends. Collect once. */
    val audio: Flow<FloatArray> get() = channel.receiveAsFlow()

    fun start(scope: CoroutineScope) {
        job = scope.launch {
            try {
                source.chunks().collect { channel.trySend(it) }
                channel.close()
            } catch (e: CancellationException) {
                channel.close(); throw e
            } catch (e: Throwable) {
                channel.close(e)
            }
        }
    }

    /** Graceful stop: the mic keeps running for its grace period, then the flow completes. Falls back to cancel. */
    suspend fun stop(timeoutMs: Long = 1500) {
        source.stopCapture()
        val j = job ?: return
        if (withTimeoutOrNull(timeoutMs) { j.join() } == null) j.cancel()
    }

    /** Hard cancel (explicit abort): pending audio is discarded. */
    fun cancel() { job?.cancel() }
}
