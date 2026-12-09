package com.voiceclean.app.stt

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Parakeet-EOU-120M (INT8 ONNX) streaming engine on plain CPU ONNX Runtime (D43). Loads the three ONNX graphs and the
 * vocabulary once; every [openSession] gets its own encoder caches and RNNT state. Loading runs on [Dispatchers.IO];
 * session work runs on the caller's thread (the transcriber's background dispatcher, never the main thread).
 * [unload] waits for running `accept` calls, then releases the ORT sessions; sessions opened earlier become unusable.
 */
class ParakeetEngine(private val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)) : StreamingSttEngine {
    class Loaded(val env: OrtEnvironment, val enc: OrtSession, val dec: OrtSession, val jnt: OrtSession, val vocab: ParakeetVocab) {
        fun close() { runCatching { enc.close() }; runCatching { dec.close() }; runCatching { jnt.close() } }
    }

    private val lock = ReentrantReadWriteLock()
    @Volatile private var loaded: Loaded? = null
    val isLoaded: Boolean get() = loaded != null

    override suspend fun load(model: ActiveSttModel) {
        withContext(Dispatchers.IO) {
            fun file(name: String): File {
                val f = model.files[name]?.let(::File) ?: File(model.path, name)
                check(f.isFile) { "Parakeet model file missing: $name" }
                return f
            }
            val encF = file(ENCODER); val decF = file(DECODER); val jntF = file(JOINT); val vocF = file(VOCAB)
            val vocab = ParakeetVocab.parse(vocF.readText())
            unload()
            val env = OrtEnvironment.getEnvironment()
            val opened = ArrayList<OrtSession>()
            try {
                fun open(f: File, th: Int): OrtSession = OrtSession.SessionOptions().use { o ->
                    o.setIntraOpNumThreads(th); o.setInterOpNumThreads(1)
                    o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    env.createSession(f.absolutePath, o).also { opened.add(it) }
                }
                val l = Loaded(env, open(encF, threads), open(decF, 1), open(jntF, 1), vocab)
                lock.write { loaded = l }
            } catch (e: Throwable) {
                opened.forEach { runCatching { it.close() } }
                throw e
            }
        }
    }

    override fun openSession(): SttSession {
        val l = checkNotNull(loaded) { "Parakeet model is not loaded" }
        val encoder = OrtParakeetEncoder(l.env, l.enc)
        val net = OrtRnnt(l.env, l.dec, l.jnt)
        val inner = ParakeetStreamSession(encoder, RnntGreedy(net), l.vocab, onClose = encoder::release)
        // Guard against unload() racing with a running decode.
        return object : SttSession {
            override fun accept(pcm: FloatArray) = guarded(l) { inner.accept(pcm) }
            override fun finish() = guarded(l) { inner.finish() }
            override fun close() = inner.close()
        }
    }

    private inline fun <T> guarded(l: Loaded, block: () -> T): T = lock.read {
        check(loaded === l) { "Parakeet model was unloaded" }
        block()
    }

    override fun unload() {
        lock.write { loaded?.close(); loaded = null }
    }

    companion object {
        const val ENCODER = "parakeet-eou-encoder.onnx"
        const val DECODER = "parakeet-eou-decoder.onnx"
        const val JOINT = "parakeet-eou-joint.onnx"
        const val VOCAB = "vocab.json"
    }
}

private fun directFloats(n: Int): FloatBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

/** Cache-aware encoder: threads the 4 cache outputs back as inputs (int32 length output -> int64 input). */
internal class OrtParakeetEncoder(private val env: OrtEnvironment, private val session: OrtSession) : ParakeetEncoder {
    private val chan = directFloats(17 * 70 * 512)
    private val time = directFloats(17 * 512 * 8)
    private var chanLen = 0L

    override fun encode(window: FloatArray, preCache: FloatArray): List<FloatArray> {
        chan.rewind(); time.rewind()
        val inputs = HashMap<String, OnnxTensor>()
        try {
            inputs["audio_signal"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, 128, 64))
            inputs["audio_length"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(Parakeet.WINDOW_FRAMES.toLong())), longArrayOf(1))
            inputs["pre_cache"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(preCache), longArrayOf(1, 128, 9))
            inputs["cache_last_channel"] = OnnxTensor.createTensor(env, chan, longArrayOf(17, 1, 70, 512))
            inputs["cache_last_time"] = OnnxTensor.createTensor(env, time, longArrayOf(17, 1, 512, 8))
            inputs["cache_last_channel_len"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(chanLen)), longArrayOf(1))
            session.run(inputs).use { r ->
                val out = (r.get("encoded_output").get() as OnnxTensor).floatBuffer
                val n = (r.get("encoded_length").get() as OnnxTensor).intBuffer.get(0).coerceIn(0, out.remaining() / Parakeet.ENC_DIM)
                val frames = List(n) { FloatArray(Parakeet.ENC_DIM).also { f -> out.get(f) } }
                // caches go back in for the next window (pre_cache comes from mel history instead)
                chan.rewind(); chan.put((r.get("new_cache_last_channel").get() as OnnxTensor).floatBuffer)
                time.rewind(); time.put((r.get("new_cache_last_time").get() as OnnxTensor).floatBuffer)
                chanLen = (r.get("new_cache_last_channel_len").get() as OnnxTensor).intBuffer.get(0).toLong()
                return frames
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    fun release() { chan.clear(); time.clear() }
}

internal class OrtRnnt(private val env: OrtEnvironment, private val dec: OrtSession, private val jnt: OrtSession) : RnntNetwork {
    override fun decoder(token: Int, h: FloatArray, c: FloatArray): DecoderOut {
        val inputs = HashMap<String, OnnxTensor>()
        try {
            inputs["token"] = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(token.toLong())), longArrayOf(1, 1))
            inputs["h"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(h), longArrayOf(1, 1, Parakeet.DEC_DIM.toLong()))
            inputs["c"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(c), longArrayOf(1, 1, Parakeet.DEC_DIM.toLong()))
            dec.run(inputs).use { r ->
                fun vec(name: String) = FloatArray(Parakeet.DEC_DIM).also { (r.get(name).get() as OnnxTensor).floatBuffer.get(it) }
                return DecoderOut(vec("decoder_output"), vec("h_out"), vec("c_out"))
            }
        } finally { inputs.values.forEach { it.close() } }
    }

    override fun jointArgmax(encFrame: FloatArray, decOut: FloatArray): Int {
        val inputs = HashMap<String, OnnxTensor>()
        try {
            inputs["encoder_output"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(encFrame), longArrayOf(1, 1, Parakeet.ENC_DIM.toLong()))
            inputs["decoder_output"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(decOut), longArrayOf(1, 1, Parakeet.DEC_DIM.toLong()))
            jnt.run(inputs).use { r ->
                val lg = (r.get("logits").get() as OnnxTensor).floatBuffer
                var best = 0; var bv = Float.NEGATIVE_INFINITY
                for (i in 0 until lg.remaining()) { val v = lg.get(lg.position() + i); if (v > bv) { bv = v; best = i } }
                return best
            }
        } finally { inputs.values.forEach { it.close() } }
    }
}
