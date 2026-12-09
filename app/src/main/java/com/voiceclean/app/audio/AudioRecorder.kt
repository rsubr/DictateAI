package com.voiceclean.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

const val SAMPLE_RATE = 16_000

/** Anything that produces 16 kHz mono float PCM chunks (lets tests/fakes replace the microphone). */
fun interface AudioSource {
    fun chunks(): Flow<FloatArray>

    /** Creates expensive capture resources ahead of time (no microphone use yet). */
    fun prepare() {}

    /**
     * Asks a running [chunks] flow to end gracefully: it keeps delivering audio for a short grace period (the last
     * words are still in the hardware buffer / being spoken), then stops the mic and completes. Never cancel the
     * collector to stop dictation, that drops the tail.
     */
    fun stopCapture() {}

    /** Frees what [prepare] allocated. */
    fun release() {}
}

class MicPermissionException : SecurityException("Microphone permission not granted")
class AudioInitException(msg: String) : IllegalStateException(msg)

/**
 * Cold flow over the microphone: collecting starts an AudioRecord (VOICE_RECOGNITION, 16 kHz mono PCM16),
 * cancelling the collector stops and releases it. Chunks are [chunkMs] long, scaled to [-1, 1].
 */
class AudioRecorder(
    private val context: Context,
    private val chunkMs: Int = 100,
    /** Audio still captured after [stopCapture] so the last words (and mic/driver latency) are not cut off. */
    private val stopGraceMs: Int = 250,
) : AudioSource {

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private val chunkSamples = SAMPLE_RATE * chunkMs / 1000
    private val lock = Any()
    private var prepared: AudioRecord? = null
    @Volatile private var stopRequested = false

    @SuppressLint("MissingPermission") // checked by callers via hasPermission()
    private fun create(): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) throw AudioInitException("Audio input not available (min buffer $minBuf)")
        val bufBytes = maxOf(minBuf, chunkSamples * 2 * 4)
        return AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes,
        )
    }

    /** Builds the AudioRecord before the mic button is pressed so [chunks] only has to call startRecording(). */
    override fun prepare() {
        if (!hasPermission()) return
        synchronized(lock) {
            if (prepared != null) return
            prepared = runCatching { create() }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }
    }

    override fun release() {
        synchronized(lock) { prepared?.release(); prepared = null }
    }

    override fun stopCapture() { stopRequested = true }

    override fun chunks(): Flow<FloatArray> = flow {
        if (!hasPermission()) throw MicPermissionException()
        val rec = synchronized(lock) { prepared.also { prepared = null } } ?: create()
        try {
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw AudioInitException("Could not initialise the microphone")
            rec.startRecording()
            val shorts = ShortArray(chunkSamples)
            var graceLeft = SAMPLE_RATE * stopGraceMs / 1000
            while (true) {
                if (stopRequested) {
                    if (graceLeft <= 0) break
                    graceLeft -= chunkSamples
                } else {
                    currentCoroutineContext().ensureActive()
                }
                var read = 0
                while (read < chunkSamples) {
                    val n = rec.read(shorts, read, chunkSamples - read)
                    if (n < 0) throw AudioInitException("Microphone read failed ($n)")
                    read += n
                }
                emit(FloatArray(chunkSamples) { shorts[it] / 32768f })
            }
        } finally {
            stopRequested = false
            runCatching { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() }
            rec.release()
        }
    }.flowOn(Dispatchers.IO)
}
