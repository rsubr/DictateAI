# parakeet_realtime_eou_120m-v1 on Android (research, 2026-12-10)

## Model
- Official: https://huggingface.co/nvidia/parakeet_realtime_eou_120m-v1 (NeMo checkpoint, NeMo 2.5.3+)
- Cache-aware streaming FastConformer-RNNT, 17 encoder layers, attention ctx [70,1], 120M params, English only,
  output has no punctuation/capitalisation. Emits `<EOU>` at end of utterance.
- Licence: NVIDIA Open Model License (commercial use OK; check attribution/terms). NOTE: soniqo INT8 repo lists CC-BY-4.0 -
  conflicting, treat upstream NVIDIA Open Model License as authoritative.
- Accuracy (160 ms streaming): avg WER 9.30% (LS-clean 3.61, LS-other 7.79, AMI 15.6). EOU latency p50 160 ms / p90 280 ms.
- Paper: https://arxiv.org/abs/2604.14493

## ONNX exports (none official from NVIDIA)
| Repo | Files / size | Notes |
|---|---|---|
| https://huggingface.co/soniqo/Parakeet-EOU-120M-ONNX-INT8 | encoder int8 ~132 MB, decoder fp32 ~16 MB, joint fp32 ~6 MB, vocab.json (~153 MB total) | cache-aware, 320 ms chunks (64 mel frames); card says CC-BY-4.0 |
| https://huggingface.co/AIsley/parakeet-realtime-eou-120m-streaming-fp16 | streaming_encoder.fp16.onnx 222 MB, decoder_joint int8 5.2 MB, vocab.txt, config.json, meta.json | explicit cache I/O (below); 1.28 s chunks; fp16 weights, fp32 I/O |
| https://huggingface.co/ysdede/parakeet-realtime-eou-120m-v1-onnx | encoder/decoder_joint in fp32, fp16, int8 | cache I/O stripped in some variants -> breaks streaming (per AIsley card) |
| https://huggingface.co/altunenes/parakeet-rs (realtime_eou_120m-v1-onnx/) | encoder.onnx 461 MB fp32, decoder_joint.onnx 21 MB, tokenizer.json | used by parakeet-rs, 160 ms chunks; author says real-world quality "not very good"; reported metadata load failures in sherpa |
| https://huggingface.co/talatapp/parakeet-realtime-eou-120m-onnx-split | split decoder/joint, 320 ms chunks | |
| https://huggingface.co/FluidInference/parakeet-realtime-eou-120m-coreml | CoreML (iOS only) | |
Rough sizes: fp32 ~480 MB, fp16 ~225 MB, int8 ~135-155 MB.

## I/O contract (AIsley export, batch=1)
Encoder in: audio_signal [1,128,128] f32 (128 mels x 128 frames), audio_length [1] i32, pre_cache [1,128,16],
cache_last_channel [17,1,70,512], cache_last_time [17,1,512,8], cache_last_channel_len [1] i32.
Encoder out: encoded_output [1,512,16], encoded_length, new_pre_cache, new_cache_last_channel, new_cache_last_time,
new_cache_last_channel_len (feed back each chunk; zero-init first call).
Decoder_joint: LSTM state input_states_1/input_states_2 each (1,1,640), last token (1,1) init = blank; tensor names for
this part not verified - inspect with onnx/netron before coding.
Features: 16 kHz mono, n_fft 512, win 400, hop 160, 128 mels (fmax 8000), preemph 0.97, ln(x+5.96e-8) guard
(per parakeet-rs source; verify per-feature normalisation against NeMo preprocessor config).
Tokenizer: SentencePiece BPE 1024 + `<EOU>`=1024, `<EOB>`=1025, blank=1026 (1027 logits). Greedy RNNT, loop
up to ~5 symbols per frame until blank (NeMo behaviour; single-token-per-frame decoding degrades output badly).
Chunk: model card says 80-160 ms latency; practical exports use 160 ms (16 enc frames in parakeet-rs style, 2560 samples),
320 ms (soniqo) or 1.28 s (AIsley). Min 160 ms audio.

## sherpa-onnx support
- Not supported as of v2.0.4 (released 2026-12-09). Issue k2-fsa/sherpa-onnx#2805 (Nov 2025) open, maintainer said "will add it",
  no PR/version. Community patch in thread: online greedy decoder must loop per frame until blank. Existing NeMo
  streaming transducer support (modified_beam_search, v2.0.0+) targets other FastConformer streaming models, and
  export script does not cover this model's LSTM-decoder/EOU layout.
- Has Android AAR/JNI though, so worth rechecking before building custom.

## Android runtime options
1. **onnxruntime-android (com.microsoft.onnxruntime:onnxruntime-android) + own Kotlin/C++ glue** - RECOMMENDED now.
   Full control of caches, mel, greedy loop, EOU. CPU EP (XNNPACK optional); NNAPI/QNN unreliable for int8 conformer.
   Need to implement: mel frontend (small), cache threading, RNNT greedy loop, BPE detokenize.
2. sherpa-onnx AAR: best packaging/mic/VAD tooling but no support yet; would need fork + patch + custom metadata. Revisit when #2805 lands.
3. NeMo -> other (CoreML, TFLite, ExecuTorch): no mature path; skip.

## Recommended integration
- Use soniqo int8 encoder (~132 MB) + decoder/joint, or AIsley fp16 encoder + int8 decoder_joint (quality-safer, 222 MB).
  Prefer int8 first for size/speed on Snapdragon; A/B WER against fp16 on a few dictation clips.
- Download at first run (do not bundle in APK); verify sha256.
- ORT in a foreground worker thread; feed 160-320 ms chunks from AudioRecord; on `<EOU>` finalize segment, hand text
  to llama.cpp cleanup, reset decoder state (keep or reset encoder caches).
- Spike first: Python onnxruntime on desktop with a WAV to confirm tensor names, mel parity vs NeMo, and WER, then port.
- Risks: community exports, conflicting licence labels, unverified decoder tensor names, English-only, no punctuation
  (llama cleanup handles that), conflict with existing whisper.cpp path (decide whisper vs parakeet in DECISIONS.md).
