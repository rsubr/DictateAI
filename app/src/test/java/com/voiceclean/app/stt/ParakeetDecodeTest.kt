package com.voiceclean.app.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParakeetDecodeTest {
    private fun resource(n: String) = javaClass.getResourceAsStream("/$n")!!.bufferedReader().readText()

    // ---- BPE detokenisation ----
    @Test fun detokenizeGoldenFromSpike() {
        val vocab = ParakeetVocab.parse(resource("parakeet_vocab.json"))
        val lines = resource("parakeet_tokens_golden.txt").lines()
        val toks = lines[0].trim().split(" ").map { it.toInt() }
        assertEquals(lines[1].trim(), vocab.detokenize(toks))
    }

    @Test fun detokenizeRules() {
        val v = ParakeetVocab.parse("""{"0": "<unk>", "1": "▁he", "2": "llo", "3": "▁w", "4": "orld", "1024": "<EOU>"}""")
        assertEquals("hello world", v.detokenize(listOf(1, 2, 3, 4)))
        assertEquals("hello", v.detokenize(listOf(1, 2, 1024, Parakeet.EOB, Parakeet.BLANK)))   // control ids dropped
        assertEquals("", v.detokenize(emptyList()))
    }

    // ---- RNNT greedy loop with a fake (ORT-free) network ----
    /** joint returns the scripted ids in order, then BLANK. */
    private class FakeNet(val script: MutableList<Int>, val always: Int? = null) : RnntNetwork {
        val decoderTokens = ArrayList<Int>(); var jointCalls = 0; val seenH = ArrayList<Float>()
        override fun decoder(token: Int, h: FloatArray, c: FloatArray): DecoderOut {
            decoderTokens += token; seenH += h[0]
            return DecoderOut(FloatArray(Parakeet.DEC_DIM), FloatArray(Parakeet.DEC_DIM) { (decoderTokens.size).toFloat() }, c)
        }
        override fun jointArgmax(encFrame: FloatArray, decOut: FloatArray): Int {
            jointCalls++
            return always ?: if (script.isEmpty()) Parakeet.BLANK else script.removeAt(0)
        }
    }
    private fun frames(n: Int) = List(n) { FloatArray(Parakeet.ENC_DIM) }

    @Test fun greedyEmitsUntilBlankPerFrameAndRerunsDecoderOnlyAfterTokens() {
        // frame0: 5, 6, blank | frame1: blank | frame2: 7, blank
        val net = FakeNet(mutableListOf(5, 6, Parakeet.BLANK, Parakeet.BLANK, 7, Parakeet.BLANK))
        val g = RnntGreedy(net)
        assertEquals(listOf(5, 6, 7), g.step(frames(3)))
        // primed with blank, then once per emitted token
        assertEquals(listOf(Parakeet.BLANK, 5, 6, 7), net.decoderTokens)
        assertEquals(6, net.jointCalls)
        // LSTM state is threaded: the decoder is fed the h of the previous decoder call
        assertEquals(listOf(0f, 1f, 2f, 3f), net.seenH)
    }

    @Test fun greedyCapsSymbolsPerFrame() {
        val net = FakeNet(mutableListOf(), always = 9)
        val toks = RnntGreedy(net, maxSymbols = 10).step(frames(2))
        assertEquals(20, toks.size); assertEquals(20, net.jointCalls)
    }

    @Test fun eouEndsFrameAndResetsDecoderState() {
        val net = FakeNet(mutableListOf(5, Parakeet.EOU, 8, 6, Parakeet.BLANK))
        val g = RnntGreedy(net)
        assertEquals(listOf(5, Parakeet.EOU, 8, 6), g.step(frames(2)))   // frame0 stops at EOU; frame1 continues
        // after EOU the decoder restarts from blank with zero state
        assertEquals(listOf(Parakeet.BLANK, 5, Parakeet.BLANK, 8, 6), net.decoderTokens)
        assertEquals(0f, net.seenH[2], 0f)
    }

    // ---- Session: windowing, pre-cache, kept frames, events ----
    private class FakeEncoder : ParakeetEncoder {
        val windows = ArrayList<FloatArray>(); val pres = ArrayList<FloatArray>()
        override fun encode(window: FloatArray, preCache: FloatArray): List<FloatArray> {
            windows += window; pres += preCache
            return List(8) { FloatArray(Parakeet.ENC_DIM) { _ -> windows.size.toFloat() } }
        }
    }
    private class CountingNet(val onJoint: (FloatArray) -> Int) : RnntNetwork {
        override fun decoder(token: Int, h: FloatArray, c: FloatArray) = DecoderOut(FloatArray(Parakeet.DEC_DIM), h, c)
        override fun jointArgmax(encFrame: FloatArray, decOut: FloatArray) = onJoint(encFrame)
    }
    private val vocab = ParakeetVocab(mapOf(1 to "▁hi", 2 to "▁there", 3 to "▁bye"))

    @Test fun windowsHopBy32WithPreCacheFromMelHistory() {
        val enc = FakeEncoder()
        val s = ParakeetStreamSession(enc, RnntGreedy(CountingNet { Parakeet.BLANK }), vocab)
        val rnd = java.util.Random(1)
        val audio = FloatArray(16_000) { (rnd.nextGaussian() * 0.1).toFloat() }
        for (i in audio.indices step 1600) s.accept(audio.copyOfRange(i, i + 1600))
        // 101 mel frames after 1 s: windows start at 0 and 32 (needs 96), the one at 64 would need 128
        assertEquals(2, enc.windows.size)
        assertEquals(128 * 64, enc.windows[0].size)
        assertTrue(enc.pres[0].all { it == 0f })                        // zeros before the audio starts
        for (m in 0 until 128) for (j in 0 until 9)                    // second pre-cache = mel frames 23..31 of window 1
            assertEquals(enc.windows[0][m * 64 + 23 + j], enc.pres[1][m * 9 + j], 0f)
        for (m in 0 until 128) for (t in 0 until 32)                   // second window overlaps the first by 32 frames
            assertEquals(enc.windows[0][m * 64 + 32 + t], enc.windows[1][m * 64 + t], 0f)
    }

    @Test fun keepsOnlyFirstFourEncoderFramesAndEmitsPartialThenFinal() {
        val enc = FakeEncoder(); val B = Parakeet.BLANK
        // joint script, 4 kept frames per window: w1 "hi"; w2 "there" then EOU (ends that frame); w3 "bye"; then blanks
        val script = ArrayDeque(listOf(1, B, B, B, B,  2, Parakeet.EOU, B, B, B,  3, B, B, B, B))
        var joints = 0
        val net = CountingNet { joints++; script.removeFirstOrNull() ?: B }
        val s = ParakeetStreamSession(enc, RnntGreedy(net), vocab)
        val ev = ArrayList<SttEvent>()
        val audio = FloatArray(16_000 * 2) { 0.01f * ((it % 7) - 3) }
        for (i in audio.indices step 1600) ev += s.accept(audio.copyOfRange(i, i + 1600))
        ev += s.finish()
        assertTrue(enc.windows.size >= 5)
        assertEquals(
            listOf(SttEvent.Partial("hi"), SttEvent.Final("hi there", true), SttEvent.Partial("bye"), SttEvent.Final("bye", false)), ev,
        )
        // 4 of the 8 encoder frames per window reach the joint: blanks cost one call per frame, tokens one extra, EOU ends the frame
        assertEquals(enc.windows.size * 4 + 3, joints)
    }

    @Test fun closeIsIdempotentAndRunsHook() {
        var closed = 0
        val s = ParakeetStreamSession(FakeEncoder(), RnntGreedy(CountingNet { Parakeet.BLANK }), vocab, onClose = { closed++ })
        s.close(); s.close()
        assertEquals(1, closed)
    }
}
