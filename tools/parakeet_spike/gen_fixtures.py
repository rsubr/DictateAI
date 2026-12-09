#!/usr/bin/env python3
"""Generates the golden fixtures used by the Kotlin unit tests (app/src/test/resources).

usage: python -I gen_fixtures.py OUT_DIR [MODEL_DIR WAV]
  parakeet_mel_golden.txt  : log-mel of a deterministic synthetic signal (streaming StreamingMel, 1600-sample pushes + flush)
  parakeet_tokens_golden.txt (only with MODEL_DIR WAV): token ids + text of the spike decode, plus vocab.json copy
Signal (must match ParakeetMelTest.signal): x[n] = f32(0.3 sin(2pi 440 n/sr) + 0.1 sin(2pi 1234.5 n/sr)
  + 0.05 sin(2pi (200 + 3000 n/N) n/sr)), N = 8000.
"""
import os, shutil, sys
import numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import spike

N = 8000
def signal():
    n = np.arange(N, dtype=np.float64)
    x = 0.3 * np.sin(2 * np.pi * 440 * n / 16000) + 0.1 * np.sin(2 * np.pi * 1234.5 * n / 16000) \
        + 0.05 * np.sin(2 * np.pi * (200 + 3000 * n / N) * n / 16000)
    return x.astype(np.float32)

def main():
    out = sys.argv[1]; os.makedirs(out, exist_ok=True)
    x = signal(); sm = spike.StreamingMel(); fr = []
    for i in range(0, N, 1600): fr.append(sm.push(x[i:i + 1600]))
    fr.append(sm.flush()); m = np.concatenate(fr)
    assert m.shape == (1 + N // 160, 128), m.shape
    with open(f"{out}/parakeet_mel_golden.txt", "w") as f:
        f.write(f"frames {m.shape[0]}\n")
        for i in sorted({0, 1, 2, 3, 10, 25, m.shape[0] - 3, m.shape[0] - 2, m.shape[0] - 1}):
            f.write(f"{i} " + " ".join("%.6f" % v for v in m[i]) + "\n")
    if len(sys.argv) >= 4:
        txt, toks, *_ = spike.run(sys.argv[2], sys.argv[3])
        with open(f"{out}/parakeet_tokens_golden.txt", "w") as f:
            f.write(" ".join(map(str, toks)) + "\n" + txt + "\n")
        shutil.copy(f"{sys.argv[2]}/vocab.json", f"{out}/parakeet_vocab.json")
        print("HYP:", txt)
main()
