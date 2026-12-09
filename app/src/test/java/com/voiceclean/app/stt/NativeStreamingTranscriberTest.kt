package com.voiceclean.app.stt

import com.voiceclean.app.audio.Vad
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeStreamingTranscriberTest {
    private class Sess(val script: Map<Int, List<SttEvent>>, val fin: List<SttEvent>) : SttSession {
        var n = 0; var closed = false; var finished = false
        override fun accept(pcm: FloatArray): List<SttEvent> = script[n++].orEmpty()
        override fun finish(): List<SttEvent> { finished = true; return fin }
        override fun close() { closed = true }
    }
    private class Eng(val s: Sess) : StreamingSttEngine {
        override suspend fun load(model: ActiveSttModel) {}
        override fun openSession() = s
        override fun unload() {}
    }
    private class SpeechVad(val speech: Boolean = true) : Vad { override fun process(frame: FloatArray) = speech; override fun reset() {} }
    private val chunk = FloatArray(1600) { 0.1f }

    @Test fun partialsFinalsAndFlushAtStop() = runBlocking {
        val s = Sess(
            mapOf(0 to listOf(SttEvent.Partial("hello")), 1 to listOf(SttEvent.Partial("hello wor")),
                2 to listOf(SttEvent.Final("hello world", true)), 3 to listOf(SttEvent.Partial("again"))),
            listOf(SttEvent.Partial("again now")),
        )
        val t = NativeStreamingTranscriber(Eng(s), SpeechVad(), dispatcher = Dispatchers.Unconfined)
        t.start(this, flowOf(chunk, chunk, chunk, chunk)).join()
        assertEquals(Transcript("hello world again now", ""), t.transcript.value)   // shown text is never lost
        assertTrue(s.finished && s.closed)
        assertNull(t.error.value)
        assertEquals("hello world again now", t.stop())
    }

    @Test fun autoStopsAfterSilence() = runBlocking {
        val s = Sess(emptyMap(), emptyList())
        val t = NativeStreamingTranscriber(Eng(s), SpeechVad(false), autoStopSilenceSec = 0.3f, dispatcher = Dispatchers.Unconfined)
        t.start(this, flowOf(chunk, chunk, chunk, chunk)).join()
        assertTrue(t.autoStopped.value)
        assertTrue("stopped early", s.n < 4)
    }

    @Test fun breakAfterCurrentUtterance() = runBlocking {
        val s = Sess(mapOf(0 to listOf(SttEvent.Partial("one")), 1 to listOf(SttEvent.Final("one", true)),
            2 to listOf(SttEvent.Final("two", true))), emptyList())
        val t = NativeStreamingTranscriber(Eng(s), SpeechVad(), dispatcher = Dispatchers.Unconfined)
        val j = t.start(this, kotlinx.coroutines.flow.flow {
            emit(chunk); t.insertBreak(); emit(chunk); emit(chunk)
        })
        j.join()
        assertEquals("one\n\ntwo", t.transcript.value.committed)
    }

    @Test fun sessionFailureSurfacesAsError() = runBlocking {
        val eng = object : StreamingSttEngine {
            override suspend fun load(model: ActiveSttModel) {}
            override fun openSession(): SttSession = throw IllegalStateException("not loaded")
            override fun unload() {}
        }
        val t = NativeStreamingTranscriber(eng, SpeechVad(), dispatcher = Dispatchers.Unconfined)
        t.start(this, flowOf(chunk)).join()
        assertTrue(t.error.value is IllegalStateException)
    }
}
