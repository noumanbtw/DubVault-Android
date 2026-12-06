#!/usr/bin/env python3
"""DubVault Phase 4 — clean a raw XTTS segment before timing-fit.

Run with the main DubVault venv python:
    venv/bin/python engine/audio_fix.py <in.wav> <out.wav>

What it does (measured diagnosis, Phase 4):
  * Edge-trim: remove leading/trailing near-silence (< -45 dBFS,
    keeping a 30 ms guard) — XTTS pads every generation with silence,
    which inflates the atempo ratio the fit stage must apply.
  * Internal silence compression: any silent run longer than 0.40 s
    inside the segment is shortened to 0.18 s. XTTS inserts long
    pauses (0.3–0.55 s measured in Phase 3 raws, 0.92 s of silence
    inside the 1-word fragment); compressing them recovers slot time
    without touching the speech itself.
Speech samples are never altered — only silence is removed.
Output: 24 kHz mono s16 wav (XTTS native rate preserved).
Prints: FIX dur_in=<s> dur_out=<s> cut=<s>
"""
import subprocess
import sys

import numpy as np

SR = 24000
THRESH_DB = -45.0
EDGE_GUARD = int(0.030 * SR)
MAX_SIL = 0.40
KEEP_SIL = 0.18


def load(path):
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", path, "-ac", "1", "-ar", str(SR),
         "-f", "f32le", "-"], capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.float32).astype(np.float64)


def save(path, data):
    p = subprocess.run(
        ["ffmpeg", "-y", "-v", "error", "-f", "f32le", "-ar", str(SR),
         "-ac", "1", "-i", "-", "-c:a", "pcm_s16le", path],
        input=data.astype(np.float32).tobytes(), capture_output=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode()[-400:])


def main():
    src, dst = sys.argv[1], sys.argv[2]
    d = load(src)
    dur_in = len(d) / SR
    if len(d) == 0:
        raise RuntimeError("empty input")
    thr = 10 ** (THRESH_DB / 20.0)  # amplitude threshold (~0.0056)
    loud = np.abs(d) > thr
    if not loud.any():
        save(dst, d)
        print(f"FIX dur_in={dur_in:.2f} dur_out={dur_in:.2f} cut=0.00 (all silence)")
        return
    idx = np.where(loud)[0]
    lo = max(0, idx[0] - EDGE_GUARD)
    hi = min(len(d), idx[-1] + EDGE_GUARD)
    d = d[lo:hi]
    # internal silence compression: find silent runs > MAX_SIL, cut to KEEP_SIL
    loud = np.abs(d) > thr
    out = []
    i = 0
    n = len(d)
    keep_n = int(KEEP_SIL * SR)
    while i < n:
        if loud[i]:
            out.append(d[i:i + 1]); i += 1
        else:
            j = i
            while j < n and not loud[j]:
                j += 1
            run = j - i
            if run > int(MAX_SIL * SR):
                out.append(d[i:i + keep_n])
            else:
                out.append(d[i:j])
            i = j
    d = np.concatenate(out) if out else d
    save(dst, d)
    dur_out = len(d) / SR
    print(f"FIX dur_in={dur_in:.2f} dur_out={dur_out:.2f} cut={dur_in - dur_out:.2f}")


if __name__ == "__main__":
    main()
