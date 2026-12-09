package com.voiceclean.app.stt

/** Constants of the Parakeet-EOU-120M ONNX export (docs/research/parakeet-contract.md). */
object Parakeet {
    const val N_MELS = 128
    const val WINDOW_FRAMES = 64     // the encoder only accepts exactly 64 mel frames (640 ms)
    const val HOP_FRAMES = 32        // ...advanced by 32 frames (320 ms)
    const val KEEP_FRAMES = 4        // of the 8 encoder output frames only the first 4 are committed
    const val PRE_CACHE = 9          // mel frames preceding the window
    const val ENC_DIM = 512
    const val DEC_DIM = 640
    const val EOU = 1024
    const val EOB = 1025
    const val BLANK = 1026
    const val MAX_SYMBOLS = 10
    /** Digital silence appended at end of input so trailing words flush and `<EOU>` fires. */
    const val TAIL_FRAMES = 100
}

/** Token id -> BPE piece (U+2581 word marker). Ids >= 1024 (EOU/EOB/blank) are never detokenised. */
class ParakeetVocab(private val pieces: Map<Int, String>) {
    fun detokenize(tokens: List<Int>): String {
        val sb = StringBuilder()
        for (t in tokens) if (t < Parakeet.EOU) sb.append(pieces[t] ?: "")
        return sb.toString().replace('▁', ' ').trim()
    }

    companion object {
        /** Parses the flat `{"0": "<unk>", "1": "▁t", ...}` vocab.json (JSON string escapes supported). */
        fun parse(json: String): ParakeetVocab {
            val strings = ArrayList<String>()
            var i = 0
            while (i < json.length) {
                if (json[i] != '"') { i++; continue }
                i++
                val sb = StringBuilder()
                while (json[i] != '"') {
                    if (json[i] == '\\') {
                        i++
                        when (val e = json[i]) {
                            'u' -> { sb.append(json.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            else -> sb.append(e)   // \" \\ \/
                        }
                    } else sb.append(json[i])
                    i++
                }
                i++
                strings.add(sb.toString())
            }
            require(strings.size % 2 == 0 && strings.isNotEmpty()) { "vocab.json: not a flat string map" }
            return ParakeetVocab((0 until strings.size step 2).associate { strings[it].toInt() to strings[it + 1] })
        }
    }
}

class DecoderOut(val out: FloatArray, val h: FloatArray, val c: FloatArray)

/** The decoder (LSTM prediction net) and joint networks, abstracted from ONNX Runtime so the loop is unit-testable. */
interface RnntNetwork {
    fun decoder(token: Int, h: FloatArray, c: FloatArray): DecoderOut
    /** Joint of one encoder frame [512] and decoder output [640]; returns argmax over the 1027 logits. */
    fun jointArgmax(encFrame: FloatArray, decOut: FloatArray): Int
}

/**
 * RNNT greedy decoding (spike reference): decoder primed with blank and zero h/c; per encoder frame loop
 * joint -> argmax until blank (max [maxSymbols]); the decoder is re-run only after a non-blank token. On `<EOU>` the
 * frame ends and the decoder state is reset for the next utterance (encoder caches are kept by the caller).
 */
class RnntGreedy(private val net: RnntNetwork, private val maxSymbols: Int = Parakeet.MAX_SYMBOLS) {
    private var h = FloatArray(Parakeet.DEC_DIM)
    private var c = FloatArray(Parakeet.DEC_DIM)
    private var last = Parakeet.BLANK
    private var dout: FloatArray? = null
    private var nextH: FloatArray = h
    private var nextC: FloatArray = c

    fun reset() {
        h = FloatArray(Parakeet.DEC_DIM); c = FloatArray(Parakeet.DEC_DIM); last = Parakeet.BLANK; dout = null
    }

    private fun runDecoder() {
        val o = net.decoder(last, h, c)
        dout = o.out; nextH = o.h; nextC = o.c
    }

    /** Decodes the committed encoder frames; returns the emitted tokens in order (blank is never included, EOU is). */
    fun step(frames: List<FloatArray>): List<Int> {
        val toks = ArrayList<Int>()
        if (dout == null) runDecoder()
        for (f in frames) {
            for (n in 0 until maxSymbols) {
                val k = net.jointArgmax(f, dout!!)
                if (k == Parakeet.BLANK) break
                toks.add(k)
                if (k == Parakeet.EOU) { reset(); runDecoder(); break }
                last = k; h = nextH; c = nextC; runDecoder()
            }
        }
        return toks
    }
}

/** One cache-aware encoder step; implementations own the encoder caches (see OrtParakeetEncoder). */
interface ParakeetEncoder {
    /**
     * [window] = mel [128][64] channel-major (index m*64+t), [preCache] = [128][9] channel-major (the 9 mel frames
     * before the window, zeros at the start). Returns the encoder frames (8 of 512) of this window.
     */
    fun encode(window: FloatArray, preCache: FloatArray): List<FloatArray>
}

/**
 * Streaming session: mel -> 64-frame windows hopped by 32 -> encoder (first 4 of 8 frames kept) -> RNNT greedy ->
 * detokenise. Emits [SttEvent.Partial] (utterance text so far) and [SttEvent.Final] at `<EOU>`.
 */
class ParakeetStreamSession(
    private val encoder: ParakeetEncoder,
    private val greedy: RnntGreedy,
    private val vocab: ParakeetVocab,
    private val mel: ParakeetMel = ParakeetMel(),
    private val onClose: () -> Unit = {},
) : SttSession {
    private val frames = ArrayList<FloatArray>()
    private var base = 0              // global index of frames[0]
    private var start = 0             // global index of the next window start
    private val utt = ArrayList<Int>()
    private var lastPartial = ""
    private var finished = false
    private var closed = false

    override fun accept(pcm: FloatArray): List<SttEvent> {
        check(!closed && !finished) { "session closed" }
        frames.addAll(mel.push(pcm))
        return drain()
    }

    override fun finish(): List<SttEvent> {
        if (finished || closed) return emptyList()
        frames.addAll(mel.flush())
        val sil = FloatArray(Parakeet.N_MELS) { Math.log(ParakeetMel.LOG_GUARD).toFloat() }
        repeat(Parakeet.TAIL_FRAMES) { frames.add(sil) }
        val ev = ArrayList(drain())
        finished = true
        val text = vocab.detokenize(utt)
        if (text.isNotEmpty()) ev.add(SttEvent.Final(text, endOfUtterance = false))
        utt.clear(); lastPartial = ""
        return ev
    }

    override fun close() { if (!closed) { closed = true; frames.clear(); onClose() } }

    private fun drain(): List<SttEvent> {
        val events = ArrayList<SttEvent>()
        val w = Parakeet.WINDOW_FRAMES
        while (base + frames.size >= start + w) {
            val off = start - base
            val window = FloatArray(Parakeet.N_MELS * w)
            for (t in 0 until w) { val f = frames[off + t]; for (m in 0 until Parakeet.N_MELS) window[m * w + t] = f[m] }
            val pre = FloatArray(Parakeet.N_MELS * Parakeet.PRE_CACHE)
            for (j in 0 until Parakeet.PRE_CACHE) {
                val g = start - Parakeet.PRE_CACHE + j      // global frame index; zeros before the start of audio
                if (g >= base) { val f = frames[g - base]; for (m in 0 until Parakeet.N_MELS) pre[m * Parakeet.PRE_CACHE + j] = f[m] }
            }
            val enc = encoder.encode(window, pre)
            handle(greedy.step(enc.take(Parakeet.KEEP_FRAMES)), events)
            start += Parakeet.HOP_FRAMES
            val drop = (start - Parakeet.PRE_CACHE - base).coerceAtLeast(0)
            if (drop > 0) { frames.subList(0, drop).clear(); base += drop }
        }
        return events
    }

    private fun handle(tokens: List<Int>, events: MutableList<SttEvent>) {
        var dirty = false
        for (t in tokens) when (t) {
            Parakeet.EOU -> {
                val text = vocab.detokenize(utt)
                utt.clear(); lastPartial = ""; dirty = false
                if (text.isNotEmpty()) events.add(SttEvent.Final(text, endOfUtterance = true))
            }
            Parakeet.EOB -> {}
            else -> { utt.add(t); dirty = true }
        }
        if (dirty) {
            val text = vocab.detokenize(utt)
            if (text != lastPartial) { lastPartial = text; events.add(SttEvent.Partial(text)) }
        }
    }
}
