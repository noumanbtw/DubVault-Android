#!/usr/bin/env python3
"""DubVault Phase 5 — build the preservation accompaniment track.

Usage: build_accomp.py <vocals.wav> <no_vocals.wav> <segments.json> <total_s> <out.wav>

accomp = no_vocals + vocals * mask, where mask = 0 during speech spans
(+0.15 s padding) and 1 elsewhere, with 30 ms raised-cosine edges.
Rationale (owner gate, Phase 5): Demucs sometimes routes non-speech
sounds — beeps, whooshes, impacts, laughter, room ambience — into the
vocals stem. A dub replaces the vocals, so anything living only in the
vocal stem outside the actual speech would be silently deleted. This
track keeps it, at unity gain, in the gaps; under speech it stays
masked out (the dub occupies that space anyway).
Prints: ACCOMP speech_free_vocal_rms=<db> accomp_rms=<db>
"""
import json
import subprocess
import sys

import numpy as np

SR = 44100


def load(path):
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", path, "-ac", "1", "-ar", str(SR),
         "-f", "f32le", "-"], capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.float32).astype(np.float64)


def main():
    voc_p, acc_p, seg_p, total, out_p = sys.argv[1], sys.argv[2], sys.argv[3], float(sys.argv[4]), sys.argv[5]
    voc = load(voc_p)
    acc = load(acc_p)
    n = int(total * SR)
    voc = np.resize(voc, n) if len(voc) < n else voc[:n]
    acc = np.resize(acc, n) if len(acc) < n else acc[:n]
    segs = json.load(open(seg_p))
    if isinstance(segs, dict):
        segs = segs["segments"]
    mask = np.ones(n)
    pad = int(0.15 * SR)
    edge = int(0.030 * SR)
    ramp = 0.5 - 0.5 * np.cos(np.linspace(0, np.pi, edge))
    for s in segs:
        a = max(0, int(s["start"] * SR) - pad)
        b = min(n, int(s["end"] * SR) + pad)
        mask[a:b] = 0.0
        if a - edge >= 0:
            mask[a - edge:a] = np.minimum(mask[a - edge:a], 1.0 - ramp)
        if b + edge <= n:
            mask[b:b + edge] = np.minimum(mask[b:b + edge], ramp)
    rescued = voc * mask
    out = acc + rescued
    calib = 0.0
    if len(sys.argv) > 6:
        src = load(sys.argv[6])
        src = np.resize(src, n) if len(src) < n else src[:n]
        free = mask > 0.99
        if free.sum() > SR:  # >1s of pure non-speech to calibrate on
            def rms(x):
                r = float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0
                return r
            rs, ra = rms(src[free]), rms(out[free])
            if rs > 0 and ra > 0:
                calib = float(np.clip(20 * np.log10(rs / ra), -6.0, 6.0))
                out *= 10 ** (calib / 20.0)
    peak = np.max(np.abs(out)) if len(out) else 0.0
    if peak > 0.99:  # safety only; unity sum can overshoot on overlap-free content rarely
        out *= 0.99 / peak
    p = subprocess.run(
        ["ffmpeg", "-y", "-v", "error", "-f", "f32le", "-ar", str(SR), "-ac", "1",
         "-i", "-", "-c:a", "pcm_s16le", out_p],
        input=out.astype(np.float32).tobytes(), capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[-400:])
    def db(x):
        r = float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0
        return 20 * np.log10(r) if r > 0 else -120.0
    print(f"ACCOMP rescued_vocal_rms={db(rescued):.2f}dB accomp_rms={db(out):.2f}dB peak={peak:.3f} calib_gain={calib:.2f}dB")


if __name__ == "__main__":
    main()
