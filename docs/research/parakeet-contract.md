# Parakeet-EOU-120M (soniqo int8 ONNX) - verified contract (spike 2026-12-10)

Verified by `tools/parakeet_spike/spike.py` (Python onnxruntime 1.x CPU). Result on 3 LibriSpeech-clean utterances
(hf-internal-testing/librispeech_asr_dummy, 5-12 s): WER 0.0 / 0.0 / 3.1% (one "and"->"in"); "mister"->"mr" normalised.
Tiny sample, sanity only - not a benchmark.

## Licence (conflict confirmed)
- Upstream nvidia/parakeet_realtime_eou_120m-v1 card: `license: other`, `nvidia-open-model-license`
  (https://www.nvidia.com/en-us/agreements/enterprise-software/nvidia-open-model-license/). AUTHORITATIVE.
- soniqo repo card says `cc-by-4.0` (and lists 25 languages; the base model is English-only). Do not rely on it; the
  export is a derivative of the NVIDIA model, so NVIDIA Open Model License terms apply. Review them before shipping.

## Files (https://huggingface.co/soniqo/Parakeet-EOU-120M-ONNX-INT8/resolve/main/<file>)
| file | bytes | sha256 |
|---|---|---|
| parakeet-eou-encoder.onnx | 131741896 | fcd0452f27a49d266a7b13a048f603798c66afe453838cd1ac685b30c1bae55c |
| parakeet-eou-decoder.onnx | 15757826 | 205cd7d44b5320f81d82dd6683e49e05ba4d72e0564151eb21a86e172f69f488 |
| parakeet-eou-joint.onnx | 5589132 | 6fb4b7674c2988ff8a4aa9c9181c6f06990d318a828e9696c4619505d2c08457 |
| vocab.json | 17437 | 83fd42ad33dae1bd3ceee6c0bb6c625f314cf0b2dc8430be441ac1e2643d5c36 |
| config.json | 524 | db0d95f8575e6610f4f524c87d647d5bcd5a868ed5102044e5ccdf4352d5da4b |
Total ~153 MB. Pin the HF commit hash when downloading in-app (not recorded here; `resolve/main` is mutable).

## ONNX I/O (all batch=1, STATIC shapes - only a 64-frame window is accepted)
Encoder (int8 weight-only, ORT quantised):
- in  audio_signal [1,128,64] f32 (mels x time, channel-major: NOT [T,128])
- in  audio_length [1] **i64** (number of valid frames, 64)
- in  pre_cache [1,128,9] f32
- in  cache_last_channel [17,1,70,512] f32
- in  cache_last_time [17,1,512,8] f32
- in  cache_last_channel_len [1] **i64**
- out encoded_output [1,**8**,512] f32 (time-major [1,T,512])
- out encoded_length [1] i32 (=8)
- out new_pre_cache [1,128,9], new_cache_last_channel [17,1,70,512], new_cache_last_time [17,1,512,8],
  new_cache_last_channel_len [1] **i32** (feed back as i64)
Decoder: token [1,1] i64, h [1,1,640] f32, c [1,1,640] f32 -> decoder_output [1,1,640], h_out, c_out (1-layer LSTM).
Joint: encoder_output [1,1,512], decoder_output [1,1,640] -> logits [1,1,1027] (one enc frame per call, no log-softmax; argmax).

## Chunking contract (the non-obvious part; config.json is misleading)
- Window = 64 mel frames (640 ms) but hop = **32 frames (320 ms)**; of the 8 encoder frames per window only the
  **first 4** are kept (each 80 ms, 8x subsampling). The last 4 correspond to the lookahead half; cache_len grows by 4.
  Feeding disjoint 64-frame windows and keeping all 8 gives garbage (WER 56-82%). Hop 32 keeping 8 or hop 64 keeping 4: bad.
- Latency implication: a window needs 320 ms of audio beyond the frames it commits -> ~640 ms from speech to first
  possible token, plus compute. (config.json `chunkMs 320`/`outputFrames 4` describe the hop/kept frames.)
- pre_cache: 9 mel frames immediately preceding the window start (zeros for the first window). Using the model's
  `new_pre_cache` instead gave identical text on the test clips; the spike uses mel history.
- Init: all caches zeros, cache_last_channel_len = [0] (int64). Thread the 4 cache outputs back each window.
- End of audio: append >=~1 s of digital silence (frames = ln(2^-24)) so trailing words flush and `<EOU>` fires
  (it fired in the first window after the speech end on all 3 clips).

## Mel frontend (verified empirically; NeMo preprocessor yaml not inspected - .nemo not downloaded)
16 kHz mono float32 in [-1,1]; preemphasis x[t]-0.97*x[t-1] (x[0] kept); centered STFT, reflect pad 256 each side;
n_fft 512, win 400 (symmetric hann, zero-padded centrally to 512), hop 160; power spectrum |X|^2; 128 Slaney mel
filters (0-8000 Hz, slaney norm, as librosa.filters.mel); y = ln(mel + 2^-24 [=5.96e-8]); **NO per-feature
normalisation** (applying it made the model emit nothing); no dither. Frame count = 1 + n_samples/160.
config.json agrees on sr/n_fft/win/hop/mels/preemph. Streaming mel in the spike is exact vs offline except the right edge.

## Tokens / decoding
vocab.json: 1026 entries id->piece (0 `<unk>`, 1..1023 BPE with U+2581 word marker, 1024 `<EOU>`, 1025 `<EOB>`);
blank = 1026 (not in vocab.json; logits width 1027). Detokenise: concat pieces (<1024), replace U+2581 with space, trim.
Output lowercase, no punctuation.
RNNT greedy: decoder primed with token=blank(1026), h=c=0. Per encoder frame: loop { logits=joint(frame, dec_out);
k=argmax; if blank break; emit k; run decoder(k,h,c) and adopt h/c } max 10 symbols/frame. Decoder only re-run after
non-blank. On `<EOU>` (1024): end utterance, reset decoder state to initial (spike), keep encoder caches (final
policy for the app is open: could also reset them). `<EOB>` never observed.

## Performance (x86 desktop CPU, 4 threads, ORT CPU)
Per 320 ms hop: encoder p50 ~45-50 ms (max 60-85), RNNT greedy p50 ~2 ms. RTF ~0.15-0.17. Not measured on device;
expect several x slower on phone, still < real time likely. Python-side NumPy mel not included in these numbers.

## Port notes
ORT Android with fixed 64-frame input; keep int64/int32 dtype asymmetry. Mel in Kotlin/C++: needs rfft 512, precomputed
Slaney FB (128x257) and window; can be stored as a tiny asset. Reproduce with: `python -I spike.py MODEL_DIR WAV --ref "..."`.
