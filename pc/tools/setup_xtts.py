#!/usr/bin/env python3
"""DubVault Windows setup, step B - run with the XTTS venv python:

    venv-xtts\\Scripts\\python.exe tools\\setup_xtts.py

  1. Downloads the XTTS-v2 cloning weights (model.pth, ~1.87 GB) from
     the official coqui/XTTS-v2 Hugging Face repo into models/xtts_v2/.
     The small files (config.json, vocab.json, mel_stats.pth,
     speakers_xtts.pth) already ship inside the package; any missing
     one is downloaded too. Downloads RESUME: a partial .part file is
     continued with an HTTP Range request, and re-running setup after
     an interruption picks up where it stopped.
  2. Runs a REAL one-line clone generation (Piper English reference ->
     Spanish XTTS clone) through the proven engine/xtts_worker.py.
  3. Only if that generation actually produced audio, writes the
     venv-xtts/.xtts_ready marker - the same gate the engine checks
     before offering same-voice mode (set after a real generation,
     never faked).

Idempotent. Exit 0 = ready; 1 = failed (reason printed).
"""
import json
import os
import subprocess
import sys
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
MODEL_DIR = os.path.join(ROOT, "models", "xtts_v2")
HF = "https://huggingface.co/coqui/XTTS-v2/resolve/main/"
FILES = {  # name -> minimum plausible size in bytes
    "model.pth": 1_800_000_000,   # engine's own local_model_ready() bar
    "config.json": 1_000,
    "vocab.json": 100_000,
    "mel_stats.pth": 500,
    "speakers_xtts.pth": 1_000_000,
}


def download(name, min_size):
    dest = os.path.join(MODEL_DIR, name)
    if os.path.exists(dest) and os.path.getsize(dest) >= min_size:
        print(f"  {name}: already present ({os.path.getsize(dest)} bytes)")
        return
    part = dest + ".part"
    have = os.path.getsize(part) if os.path.exists(part) else 0
    req = urllib.request.Request(HF + name)
    if have:
        req.add_header("Range", f"bytes={have}-")
        print(f"  {name}: resuming at {have} bytes ...", flush=True)
    else:
        print(f"  {name}: downloading ...", flush=True)
    try:
        with urllib.request.urlopen(req) as r, open(part, "ab") as fh:
            while True:
                chunk = r.read(1 << 20)
                if not chunk:
                    break
                fh.write(chunk)
    except Exception as e:
        print(f"  {name}: download interrupted ({e}) - re-run setup to resume")
        raise
    size = os.path.getsize(part)
    if size < min_size:
        raise RuntimeError(f"{name}: got only {size} bytes, expected >= {min_size}")
    os.replace(part, dest)
    print(f"  {name}: done ({size} bytes)")


def main():
    os.makedirs(MODEL_DIR, exist_ok=True)
    print("=== setup_xtts: XTTS-v2 weights ===", flush=True)
    for name, min_size in FILES.items():
        download(name, min_size)

    print("\n=== setup_xtts: smoke generation (real clone, one line) ===", flush=True)
    main_py = os.path.join(ROOT, "venv", "Scripts", "python.exe")
    if not os.path.exists(main_py):  # tolerate being run on the build VM
        main_py = os.path.join(ROOT, "venv", "bin", "python")
    voice = os.path.join(ROOT, "voices", "en_US-lessac-medium.onnx")
    if not os.path.exists(voice):
        print("English Piper voice missing - run tools/fetch_assets.py first")
        return 1
    smoke = os.path.join(ROOT, ".tmp", "xtts_smoke")
    os.makedirs(smoke, exist_ok=True)
    ref = os.path.join(smoke, "ref.wav")
    p = subprocess.run([main_py, "-m", "piper", "-m", voice, "-f", ref],
                       input="This is a short reference recording for voice cloning.",
                       capture_output=True, text=True)
    if p.returncode != 0 or not os.path.exists(ref):
        print("reference synthesis failed: " + (p.stderr or "")[-300:])
        return 1
    segs = os.path.join(smoke, "segs.json")
    json.dump([{"index": 0, "dub": "Hola, esto es una prueba de DubVault."}],
              open(segs, "w", encoding="utf-8"), ensure_ascii=False)
    env = dict(os.environ, COQUI_TOS_AGREED="1", PYTHONDONTWRITEBYTECODE="1",
               HF_HUB_DISABLE_XET="1",
               HF_HOME=os.path.join(ROOT, ".hf"), TTS_HOME=os.path.join(ROOT, ".tts"))
    r = subprocess.run([sys.executable, os.path.join(ROOT, "engine", "xtts_worker.py"),
                        "--segments", segs, "--speaker", ref, "--lang", "es",
                        "--outdir", smoke],
                       capture_output=True, text=True, env=env)
    out_wav = os.path.join(smoke, "seg_0_raw.wav")
    if os.path.exists(out_wav) and os.path.getsize(out_wav) > 1000:
        marker = os.path.join(ROOT, "venv-xtts", ".xtts_ready")
        with open(marker, "w") as fh:
            fh.write("XTTS smoke generation passed during Windows setup.\n")
        print(f"smoke clone generated ({os.path.getsize(out_wav)} bytes); .xtts_ready written")
        print("setup_xtts: ALL OK")
        return 0
    print("smoke generation produced no audio:")
    print((r.stdout or "")[-500:])
    print((r.stderr or "")[-500:])
    return 1


if __name__ == "__main__":
    sys.exit(main())
