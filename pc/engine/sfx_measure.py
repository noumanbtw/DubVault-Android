#!/usr/bin/env python3
"""DubVault Phase 5 — SFX / music preservation measurement.

Usage: sfx_measure.py <source.mp4> <output.mp4>
Decodes both audios to mono 44.1k float and compares, per event window:
band energy (dB) of each synthesised SFX event, and broadband RMS (dB)
in speech-free music-only windows. Also prints the video-stream MD5 of
both files (identical MD5 = video track copied untouched, all visual
effects preserved by construction).
"""
import subprocess
import sys

import numpy as np

SR = 44100
EVENTS = [
    # name, t0, t1, band_lo, band_hi
    ("beep_under_speech_1320Hz", 4.90, 5.50, 1240, 1400),
    ("beep_gap_880Hz",          31.90, 32.65, 810, 950),
    ("whoosh_gap_300-3000Hz",   34.40, 35.85, 300, 3000),
    ("thud_gap_65Hz",           36.90, 37.85, 40, 120),
]
MUSIC_WINDOWS = [(24.0, 27.0), (28.5, 31.0), (38.5, 39.8)]


def load(path):
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", path, "-vn", "-ac", "1", "-ar", str(SR),
         "-f", "f32le", "-"], capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.float32).astype(np.float64)


def band_db(x, t0, t1, lo, hi):
    seg = x[int(t0 * SR):int(t1 * SR)]
    if len(seg) == 0:
        return -120.0
    w = seg * np.hanning(len(seg))
    X = np.fft.rfft(w)
    freqs = np.fft.rfftfreq(len(seg), 1 / SR)
    m = (freqs >= lo) & (freqs <= hi)
    e = float(np.sum(np.abs(X[m]) ** 2))
    return 10 * np.log10(e) if e > 0 else -120.0


def rms_db(x, t0, t1):
    seg = x[int(t0 * SR):int(t1 * SR)]
    r = float(np.sqrt(np.mean(seg ** 2))) if len(seg) else 0.0
    return 20 * np.log10(r) if r > 0 else -120.0


def vmd5(path):
    r = subprocess.run(["ffmpeg", "-v", "error", "-i", path, "-map", "0:v",
                        "-c", "copy", "-f", "md5", "-"],
                       capture_output=True, text=True)
    return r.stdout.strip()


def main():
    src, out = load(sys.argv[1]), load(sys.argv[2])
    print(f"durations: src={len(src)/SR:.3f}s out={len(out)/SR:.3f}s")
    print(f"video MD5 src={vmd5(sys.argv[1])}")
    print(f"video MD5 out={vmd5(sys.argv[2])}")
    print(f"{'event':28s} {'src dB':>9s} {'out dB':>9s} {'delta':>8s}")
    for name, t0, t1, lo, hi in EVENTS:
        a, b = band_db(src, t0, t1, lo, hi), band_db(out, t0, t1, lo, hi)
        print(f"{name:28s} {a:9.2f} {b:9.2f} {b-a:+8.2f}")
    for t0, t1 in MUSIC_WINDOWS:
        a, b = rms_db(src, t0, t1), rms_db(out, t0, t1)
        print(f"{'music_only_' + str(t0) + '-' + str(t1) + 's':28s} {a:9.2f} {b:9.2f} {b-a:+8.2f}  (broadband RMS)")


if __name__ == "__main__":
    main()
