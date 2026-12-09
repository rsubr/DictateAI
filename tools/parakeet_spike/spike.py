#!/usr/bin/env python3
"""Desktop spike: soniqo Parakeet-EOU-120M int8 ONNX, streaming RNNT greedy + EOU.

usage: python -I spike.py MODEL_DIR WAV [--ref "text" | --ref-file f] [--norm none|per_feature]
MODEL_DIR holds parakeet-eou-{encoder,decoder,joint}.onnx, vocab.json, config.json (untrusted download dir).
"""
import argparse, json, sys, time
import numpy as np, onnxruntime as ort, soundfile as sf

SR, NFFT, WIN, HOP, NMELS, PREEMPH = 16000, 512, 400, 160, 128, 0.97
LOG_GUARD = 2.0 ** -24          # NeMo log_zero_guard_value (~5.96e-8)
CHUNK_FRAMES, HOP_FRAMES, OUT_FRAMES, PRE_CACHE = 64, 32, 4, 9  # window / hop / kept enc frames / pre-cache
BLANK, EOU, EOB = 1026, 1024, 1025
MAX_SYMBOLS = 10


def hz2mel(f):  # Slaney (librosa htk=False)
    f = np.asarray(f, float); lin = f / (200 / 3)
    return np.where(f >= 1000, 15 + np.log(np.maximum(f, 1e-9) / 1000) / (np.log(6.4) / 27), lin)
def mel2hz(m):
    m = np.asarray(m, float)
    return np.where(m >= 15, 1000 * np.exp((np.log(6.4) / 27) * (m - 15)), m * (200 / 3))

def mel_filterbank():  # == librosa.filters.mel(sr,n_fft,n_mels,fmin=0,fmax=8000,norm='slaney')
    fft_f = np.linspace(0, SR / 2, NFFT // 2 + 1)
    mel_f = mel2hz(np.linspace(hz2mel(0), hz2mel(SR / 2), NMELS + 2))
    fdiff = np.diff(mel_f); ramps = mel_f[:, None] - fft_f[None, :]
    w = np.maximum(0, np.minimum(-ramps[:-2] / fdiff[:-1, None], ramps[2:] / fdiff[1:, None]))
    return (w * (2.0 / (mel_f[2:NMELS + 2] - mel_f[:NMELS]))[:, None]).astype(np.float32)

FB = mel_filterbank()
WINDOW = np.zeros(NFFT, np.float32)
WINDOW[(NFFT - WIN) // 2:(NFFT - WIN) // 2 + WIN] = np.hanning(WIN)  # symmetric hann, = torch.hann_window(400, periodic=False)

class StreamingMel:
    """Incremental NeMo-style log-mel: preemph -> center reflect pad(256) -> STFT(512, win400 hann, hop160)
    -> |X|^2 -> mel -> ln(x+2^-24). Output [frames,128]. Normalisation applied later (none by default)."""
    def __init__(self):
        self.buf = np.zeros(0, np.float32); self.prev = None; self.first = True; self.t = 0
    def _emit(self, final):
        out = []
        while True:
            s = self.t * HOP - NFFT // 2  # buf index offset (buf[0] is padded sample 0)
            lo = self.t * HOP              # in padded coordinates frame covers [lo, lo+512)
            if lo + NFFT > len(self.buf): break
            fr = self.buf[lo:lo + NFFT] * WINDOW
            p = np.abs(np.fft.rfft(fr)) ** 2
            out.append(np.log(FB @ p.astype(np.float32) + LOG_GUARD)); self.t += 1
        return np.array(out, np.float32).reshape(-1, NMELS)
    def push(self, x):
        x = x.astype(np.float32)
        y = np.empty_like(x)
        y[0] = x[0] - (PREEMPH * self.prev if self.prev is not None else 0.0)  # NeMo keeps x[0] as-is
        if self.prev is None: y[0] = x[0]
        y[1:] = x[1:] - PREEMPH * x[:-1]; self.prev = x[-1]
        if self.first:
            self.first = False; self.raw_head = y.copy()
            y = np.concatenate([y[1:NFFT // 2 + 1][::-1], y]) if len(y) > NFFT // 2 else y
        self.buf = np.concatenate([self.buf, y]); self.tail = y
        return self._emit(False)
    def flush(self):
        pad = self.buf[-2 - NFFT // 2 + 1:-1][::-1]  # reflect right pad
        self.buf = np.concatenate([self.buf, pad]); return self._emit(True)

def normalize(m, mode):
    if mode == "per_feature":  # whole-utterance (offline) only; not streamable
        return (m - m.mean(0)) / (m.std(0, ddof=1) + 1e-5)
    return m

class Parakeet:
    def __init__(self, d, providers=("CPUExecutionProvider",)):
        so = ort.SessionOptions(); so.intra_op_num_threads = 4
        mk = lambda n: ort.InferenceSession(f"{d}/parakeet-eou-{n}.onnx", so, providers=list(providers))
        self.enc, self.dec, self.jnt = mk("encoder"), mk("decoder"), mk("joint")
        self.vocab = {int(k): v for k, v in json.load(open(f"{d}/vocab.json")).items()}
        self.reset()
    def reset(self):
        self.pre = np.zeros((1, NMELS, PRE_CACHE), np.float32)
        self.cc = np.zeros((17, 1, 70, 512), np.float32)
        self.ct = np.zeros((17, 1, 512, 8), np.float32)
        self.cl = np.zeros((1,), np.int64)
        self.h = np.zeros((1, 1, 640), np.float32); self.c = np.zeros((1, 1, 640), np.float32)
        self.last = BLANK  # NeMo: SOS == blank
        self.dout = None
    def encode(self, mel_chunk):  # [64,128] (zero-pad if shorter)
        n = mel_chunk.shape[0]
        x = np.zeros((1, NMELS, CHUNK_FRAMES), np.float32); x[0, :, :n] = mel_chunk.T
        o = self.enc.run(None, dict(audio_signal=x, audio_length=np.array([n], np.int64), pre_cache=self.pre,
            cache_last_channel=self.cc, cache_last_time=self.ct, cache_last_channel_len=self.cl))
        enc, elen, self.pre, self.cc, self.ct, self.cl = o
        self.cl = self.cl.astype(np.int64)
        return enc[0, :int(elen[0])]  # [T,512]
    def _dec(self):
        o = self.dec.run(None, dict(token=np.array([[self.last]], np.int64), h=self.h, c=self.c))
        self.dout, self.h_n, self.c_n = o
    def _advance(self, k):
        self.last = k; self.h, self.c = self.h_n, self.c_n; self._dec()
    def greedy(self, frames):
        """RNNT greedy: per encoder frame, loop joint(enc,dec) until blank (max MAX_SYMBOLS).
        Decoder is re-run only after a non-blank token. On <EOU> we stop the frame, report it, and reset the
        decoder (LSTM h/c, last=blank) for the next utterance; encoder caches are kept."""
        toks = []
        if self.dout is None: self._dec()
        for f in frames:
            for _ in range(MAX_SYMBOLS):
                lg = self.jnt.run(None, dict(encoder_output=f[None, None], decoder_output=self.dout))[0].reshape(-1)
                k = int(lg.argmax())
                if k == BLANK: break
                toks.append(k)
                if k == EOU:
                    self.h[:] = 0; self.c[:] = 0; self.last = BLANK; self.dout = None; self._dec(); break
                self._advance(k)
        return toks
    def detok(self, toks):
        s = "".join(self.vocab[t] for t in toks if t < 1024)
        return s.replace("▁", " ").strip()

def run(model_dir, wav, tail_s=1.0):
    """Streaming: 80 ms audio feeds -> mel -> 64-frame windows hopped by 32 frames (320 ms); keep first 4 of 8
    encoder frames per window (each = 80 ms). pre_cache = 9 mel frames preceding the window start."""
    x, sr = sf.read(wav, dtype="float32")
    if x.ndim > 1: x = x.mean(1)
    assert sr == SR, f"need 16k, got {sr}"
    P = Parakeet(model_dir); sm = StreamingMel()
    mel = np.zeros((0, NMELS), np.float32); s = 0; toks, lat, eou_t, per = [], [], [], []
    sil = np.full((int(tail_s * 100), NMELS), np.log(LOG_GUARD), np.float32)
    def drain(final):
        nonlocal s
        while len(mel) >= s + CHUNK_FRAMES:
            pre = mel[max(0, s - PRE_CACHE):s]; pre = np.concatenate([np.zeros((PRE_CACHE - len(pre), NMELS), np.float32), pre])
            P.pre = pre.T[None].copy()
            t0 = time.perf_counter(); e = P.encode(mel[s:s + CHUNK_FRAMES])[:OUT_FRAMES]; t1 = time.perf_counter()
            tk = P.greedy(e); t2 = time.perf_counter()
            lat.append((t1 - t0, t2 - t1)); toks.extend(tk); per.append(P.detok(tk))
            if EOU in tk: eou_t.append((s + CHUNK_FRAMES) * 0.01)  # earliest audio time the window has seen
            s += HOP_FRAMES
    for i in range(0, len(x), 8 * HOP):  # mic-like 80 ms feeds
        mel = np.concatenate([mel, sm.push(x[i:i + 8 * HOP])]); drain(False)
    mel = np.concatenate([mel, sm.flush(), sil]); drain(True)
    return P.detok(toks), toks, lat, eou_t, len(x) / SR

def main():
    ap = argparse.ArgumentParser(); ap.add_argument("model_dir"); ap.add_argument("wav"); ap.add_argument("--ref")
    a = ap.parse_args()
    txt, toks, lat, eou, dur = run(a.model_dir, a.wav)
    print("HYP:", txt)
    if a.ref:
        import jiwer, re
        n_ = lambda s: re.sub(r"[^a-z' ]", "", s.lower().replace("mister", "mr")).split()
        print("REF:", a.ref.lower(), "\nWER: %.3f" % jiwer.wer(" ".join(n_(a.ref)), " ".join(n_(txt))))
    e = np.array([l[0] for l in lat]) * 1000; j = np.array([l[1] for l in lat]) * 1000
    print(f"audio {dur:.2f}s windows {len(lat)} EOU emitted when window end reached t={['%.2f' % t for t in eou]}s")
    print(f"per 320ms hop: enc ms p50 {np.median(e):.1f} max {e.max():.1f} | rnnt ms p50 {np.median(j):.1f} max {j.max():.1f}"
          f" | RTF {(e.sum()+j.sum())/1000/(len(lat)*0.32):.3f}")
if __name__ == "__main__": main()
