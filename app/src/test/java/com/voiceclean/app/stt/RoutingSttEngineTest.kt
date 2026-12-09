package com.voiceclean.app.stt

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RoutingSttEngineTest {
    private class Whisper : SttEngine {
        var loaded: String? = null; var unloaded = 0
        override suspend fun load(path: String) { loaded = path }
        override fun transcribe(pcm: FloatArray, prompt: String?) = "whisper"
        override fun unload() { unloaded++ }
    }
    private class Parakeet : StreamingSttEngine {
        var loaded: ActiveSttModel? = null; var unloaded = 0
        override suspend fun load(model: ActiveSttModel) { loaded = model }
        override fun openSession(): SttSession = object : SttSession {
            override fun accept(pcm: FloatArray) = listOf<SttEvent>(SttEvent.Partial("p"))
            override fun finish() = listOf<SttEvent>(SttEvent.Final("f", endOfUtterance = true))
        }
        override fun unload() { unloaded++ }
    }

    @Test fun routesByBackend() = runBlocking {
        val w = Whisper(); val p = Parakeet(); val r = RoutingSttEngine(w, p)
        r.load(ActiveSttModel("stt-base-en", SttBackend.WHISPER, "/m/ggml.bin"))
        assertEquals("/m/ggml.bin", w.loaded); assertNull(p.loaded); assertNull(r.streaming)
        assertEquals("whisper", r.transcribe(FloatArray(1), null))
        val pm = ActiveSttModel("parakeet", SttBackend.PARAKEET_ONNX, "/m/parakeet", mapOf("a.onnx" to "/m/parakeet/a.onnx"))
        r.load(pm)
        assertEquals(pm, p.loaded); assertEquals(1, w.unloaded)
        assertSame(p, r.streaming)
        assertEquals(listOf<SttEvent>(SttEvent.Partial("p")), r.streaming!!.openSession().accept(FloatArray(1)))
        assertThrows(IllegalStateException::class.java) { r.transcribe(FloatArray(1), null) }
        r.load("/m/other.bin") // path-only load = Whisper
        assertEquals(SttBackend.WHISPER, r.activeBackend); assertEquals("/m/other.bin", w.loaded)
    }

    @Test fun fallbackNeverFakesStreamingModels() = runBlocking {
        val fb = FallbackSttEngine(RoutingSttEngine(Whisper(), ParakeetEngine()), FakeSttEngine())
        try {
            fb.load(ActiveSttModel("parakeet", SttBackend.PARAKEET_ONNX, "/m/p"))
            fail()
        } catch (e: IllegalStateException) { /* model files missing: never faked */ }
        assertFalse(fb.isReal)
        assertNotNull(fb.lastError)
        fb.load(ActiveSttModel("x", SttBackend.WHISPER, "/m/x.bin"))
        assertTrue(fb.isReal)
    }
}
