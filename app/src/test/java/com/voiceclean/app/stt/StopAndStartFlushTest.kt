package com.voiceclean.app.stt

import com.voiceclean.app.audio.AudioPump
import com.voiceclean.app.audio.AudioSource
import com.voiceclean.app.audio.EnergyVad
import com.voiceclean.app.audio.Vad
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/** Proves the tail is flushed on stop and the head is not dropped (shared path + Whisper + native streaming). */
@OptIn(ExperimentalCoroutinesApi::class)
class StopAndStartFlushTest {
    private fun tone(ms: Int, amp: Float = 0.3f) = FloatArray(16 * ms) { amp * sin(2 * PI * 220 * it / 16000).toFloat() }

    /** Fake microphone: emits a 100 ms chunk every 100 ms; after stopCapture() it delivers [graceChunks] more, then completes. */
    private class FakeMic(val graceChunks: Int = 2, val amp: (Int) -> Float = { 0.3f }) : AudioSource {
        private val stop = AtomicBoolean(false)
        var emitted = 0
        override fun chunks(): Flow<FloatArray> = flow {
            var grace = graceChunks
            while (true) {
                if (stop.get()) { if (grace-- <= 0) break }
                emit(FloatArray(1600) { amp(emitted) * sin(2 * PI * 220 * it / 16000).toFloat() })
                emitted++
                delay(100)
            }
        }
        override fun stopCapture() { stop.set(true) }
    }

    private class SizeEngine : SttEngine {
        val sizes = mutableListOf<Int>()
        val finalSizes = mutableListOf<Int>()
        override suspend fun load(path: String) {}
        override fun transcribe(pcm: FloatArray, prompt: String?) = transcribe(pcm, prompt, DecodeOpts())
        override fun transcribe(pcm: FloatArray, prompt: String?, opts: DecodeOpts): String {
            sizes += pcm.size
            if (!opts.partial) finalSizes += pcm.size
            return "n${pcm.size}"
        }
        override fun unload() {}
    }

    @Test fun whisperStopDecodesEverythingCapturedIncludingMicTail() = runTest {
        val mic = FakeMic()
        val engine = SizeEngine()
        val pump = AudioPump(mic)
        val t = StreamingTranscriber(engine, EnergyVad(), dispatcher = StandardTestDispatcher(testScheduler))
        pump.start(this)
        t.start(this, pump.audio)
        delay(3_050)               // ~30 chunks; a partial decode happened around 1-3 s
        val emittedAtPress = mic.emitted
        pump.stop()
        val text = t.stop()
        assertTrue("grace chunks delivered", mic.emitted >= emittedAtPress + 2)
        // the last decode covers every captured sample (fast stop must not reuse a stale/short partial)
        assertEquals("n${mic.emitted * 1600}", text)
        assertEquals(mic.emitted * 1600, engine.sizes.last())
    }

    @Test fun whisperStopDoesNotPromoteStalePartialWhenSpeechArrivedAfterIt() = runTest {
        val engine = SizeEngine()
        val t = StreamingTranscriber(engine, EnergyVad(), dispatcher = StandardTestDispatcher(testScheduler))
        // speech for 2.6 s: the last partial decode ran at <= ~2.0 s, > 0.1 s of speech is not covered by it
        t.start(this, flow { repeat(26) { emit(tone(100)); delay(100) } })
        delay(2_650)
        val text = t.stop()
        assertEquals("n${26 * 1600}", text)
    }

    @Test fun whisperHeadBelowVadThresholdIsKept() = runTest {
        val engine = SizeEngine()
        val t = StreamingTranscriber(engine, EnergyVad(), dispatcher = StandardTestDispatcher(testScheduler))
        // 0.6 s of soft speech onset the energy VAD does not flag, then loud speech
        val audio = flow {
            repeat(6) { emit(tone(100, amp = 0.003f)); delay(100) }
            repeat(20) { emit(tone(100)); delay(100) }
        }
        t.start(this, audio).join()
        assertEquals("n${26 * 1600}", t.transcript.value.committed)   // head included in the decoded utterance
    }

    @Test fun whisperSingleShortWordIsFlushedOnStop() = runTest {
        val engine = SizeEngine()
        val t = StreamingTranscriber(engine, EnergyVad(), dispatcher = StandardTestDispatcher(testScheduler))
        t.start(this, flow { repeat(4) { emit(tone(100)); delay(100) } })   // 0.4 s of speech (one short word)
        delay(450)
        assertTrue(t.stop().isNotEmpty())
    }

    private class Sess : SttSession {
        var n = 0; var finished = false
        override fun accept(pcm: FloatArray): List<SttEvent> { n++; return listOf(SttEvent.Partial("w$n")) }
        override fun finish(): List<SttEvent> { finished = true; return listOf(SttEvent.Final("w$n tail", false)) }
    }
    private class Eng(val s: Sess) : StreamingSttEngine {
        override suspend fun load(model: ActiveSttModel) {}
        override fun openSession() = s
        override fun unload() {}
    }
    private object SpeechVad : Vad { override fun process(frame: FloatArray) = true; override fun reset() {} }

    @Test fun nativeStopFeedsQueuedAudioThenFinishes() = runBlocking {
        val s = Sess()
        val t = NativeStreamingTranscriber(Eng(s), SpeechVad, dispatcher = Dispatchers.Default)
        val gate = CompletableDeferred<Unit>()
        t.start(this, flow { gate.await(); repeat(5) { emit(FloatArray(1600) { 0.1f }) } })
        val stopped = async { t.stop() }      // user presses stop while 5 chunks are still pending
        delay(50)
        gate.complete(Unit)
        val text = stopped.await()
        assertEquals(5, s.n)                  // nothing queued was dropped
        assertTrue(s.finished)
        assertEquals("w5 tail", text)
    }

    @Test fun pumpDeliversTailAndCompletes() = runTest {
        val mic = FakeMic(graceChunks = 3)
        val pump = AudioPump(mic)
        pump.start(this)
        val got = async { var n = 0; pump.audio.collect { n++ }; n }
        delay(1_000)
        pump.stop()
        assertEquals(mic.emitted, got.await())
    }
}
