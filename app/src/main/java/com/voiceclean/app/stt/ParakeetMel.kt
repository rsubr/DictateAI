package com.voiceclean.app.stt

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Incremental NeMo-style log-mel frontend for Parakeet (verified against tools/parakeet_spike/spike.py):
 * preemphasis 0.97 (x[0] kept) -> centered STFT (reflect pad 256) n_fft 512, symmetric Hann(400) zero-padded to 512,
 * hop 160 -> |X|^2 -> 128 Slaney mels (0-8 kHz, slaney norm) -> ln(x + 2^-24). NO normalisation.
 * Frames are emitted as soon as they are complete; [flush] adds the right reflect pad at end of input.
 */
class ParakeetMel {
    companion object {
        const val N_FFT = 512
        const val WIN = 400
        const val HOP = 160
        const val N_MELS = 128
        const val SAMPLE_RATE = 16_000
        const val PREEMPH = 0.97f
        val LOG_GUARD: Double = Math.pow(2.0, -24.0)
        private const val HALF = N_FFT / 2
        private const val BINS = N_FFT / 2 + 1

        private fun hz2mel(f: Double): Double =
            if (f >= 1000.0) 15.0 + ln(f / 1000.0) / (ln(6.4) / 27.0) else f / (200.0 / 3.0)
        private fun mel2hz(m: Double): Double =
            if (m >= 15.0) 1000.0 * exp((ln(6.4) / 27.0) * (m - 15.0)) else m * (200.0 / 3.0)

        /** Slaney mel filterbank [128][257], == librosa.filters.mel(sr, 512, 128, fmin=0, fmax=8000, norm='slaney'). */
        val FILTERS: Array<FloatArray> by lazy {
            val fft = DoubleArray(BINS) { it * (SAMPLE_RATE / 2.0) / (BINS - 1) }
            val lo = hz2mel(0.0); val hi = hz2mel(SAMPLE_RATE / 2.0)
            val mf = DoubleArray(N_MELS + 2) { mel2hz(lo + (hi - lo) * it / (N_MELS + 1)) }
            Array(N_MELS) { m ->
                val enorm = 2.0 / (mf[m + 2] - mf[m])
                FloatArray(BINS) { k ->
                    val l = (fft[k] - mf[m]) / (mf[m + 1] - mf[m])
                    val u = (mf[m + 2] - fft[k]) / (mf[m + 2] - mf[m + 1])
                    (max(0.0, min(l, u)) * enorm).toFloat()
                }
            }
        }

        /** Symmetric Hann(400), centred in a 512 vector. */
        val WINDOW: DoubleArray by lazy {
            DoubleArray(N_FFT).also { w ->
                val off = (N_FFT - WIN) / 2
                for (i in 0 until WIN) w[off + i] = 0.5 - 0.5 * cos(2.0 * PI * i / (WIN - 1))
            }
        }
        private val COS = DoubleArray(HALF) { cos(2.0 * PI * it / N_FFT) }
        private val SIN = DoubleArray(HALF) { -sin(2.0 * PI * it / N_FFT) }
        private val REV = IntArray(N_FFT).also { r ->
            val bits = Integer.numberOfTrailingZeros(N_FFT)
            for (i in 0 until N_FFT) r[i] = Integer.reverse(i) ushr (32 - bits)
        }

        /** In-place radix-2 complex FFT of size 512. */
        private fun fft(re: DoubleArray, im: DoubleArray) {
            for (i in 0 until N_FFT) { val j = REV[i]; if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t } }
            var size = 2
            while (size <= N_FFT) {
                val half = size / 2; val step = N_FFT / size
                var s = 0
                while (s < N_FFT) {
                    for (k in 0 until half) {
                        val wr = COS[k * step]; val wi = SIN[k * step]
                        val a = s + k; val b = a + half
                        val tr = re[b] * wr - im[b] * wi; val ti = re[b] * wi + im[b] * wr
                        re[b] = re[a] - tr; im[b] = im[a] - ti; re[a] += tr; im[a] += ti
                    }
                    s += size
                }
                size *= 2
            }
        }
    }

    // Pre-emphasised, reflect-padded signal; sig[0] is padded sample index `dropped`.
    private var sig = FloatArray(8192)
    private var len = 0
    private var dropped = 0L
    private var nextFrame = 0L
    private var prevX = 0f
    private var started = false
    private val head = ArrayList<Float>()       // pre-emphasised samples until the left reflect pad can be built
    private val tail = FloatArray(HALF + 1)     // last 257 pre-emphasised samples (right reflect pad at flush)
    private var tailCount = 0L
    private val re = DoubleArray(N_FFT); private val im = DoubleArray(N_FFT); private val pow = DoubleArray(BINS)

    private fun append(y: FloatArray, n: Int) {
        if (len + n > sig.size) sig = sig.copyOf(max(sig.size * 2, len + n))
        System.arraycopy(y, 0, sig, len, n); len += n
    }

    /** Feeds 16 kHz mono samples in [-1, 1]; returns the newly completed frames (each 128 log-mels). */
    fun push(x: FloatArray): List<FloatArray> {
        if (x.isEmpty()) return emptyList()
        val y = FloatArray(x.size)
        for (i in x.indices) {
            y[i] = if (!started && i == 0) x[0] else x[i] - PREEMPH * (if (i == 0) prevX else x[i - 1])
            val idx = (tailCount % tail.size).toInt(); tail[idx] = y[i]; tailCount++
        }
        started = true; prevX = x[x.size - 1]
        if (head.isNotEmpty() || !leftPadded) {
            for (v in y) head.add(v)
            if (head.size > HALF) {
                val all = head.toFloatArray(); head.clear()
                val pad = FloatArray(HALF) { all[HALF - it] }   // y[1..256] reversed
                append(pad, HALF); append(all, all.size); leftPadded = true
            } else return emptyList()
        } else append(y, y.size)
        return emit()
    }
    private var leftPadded = false

    /** End of input: appends the right reflect pad and returns the remaining frames. */
    fun flush(): List<FloatArray> {
        if (!leftPadded) return emptyList()   // fewer than 257 samples were ever fed
        // reflect pad of the preemphasised signal: y[n-2], y[n-3], ..., y[n-257]
        val pad = FloatArray(HALF) { i -> tail[((tailCount - 2 - i) % tail.size).toInt()] }
        append(pad, HALF)
        return emit()
    }

    private fun emit(): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        while (true) {
            val lo = (nextFrame * HOP - dropped).toInt()
            if (lo + N_FFT > len) break
            for (i in 0 until N_FFT) { re[i] = sig[lo + i] * WINDOW[i]; im[i] = 0.0 }
            fft(re, im)
            for (k in 0 until BINS) pow[k] = re[k] * re[k] + im[k] * im[k]
            val f = FloatArray(N_MELS)
            for (m in 0 until N_MELS) {
                val w = FILTERS[m]; var s = 0.0
                for (k in 0 until BINS) s += w[k] * pow[k]
                f[m] = ln(s + LOG_GUARD).toFloat()
            }
            out.add(f); nextFrame++
        }
        val keepFrom = (nextFrame * HOP - dropped).toInt()
        if (keepFrom > 4096) { System.arraycopy(sig, keepFrom, sig, 0, len - keepFrom); len -= keepFrom; dropped += keepFrom }
        return out
    }
}
