#!/usr/bin/env python3
"""DubVault Windows setup, step A - run with the MAIN venv python:

    venv\\Scripts\\python.exe tools\\fetch_assets.py

Downloads every asset the main engine needs, exactly the way the proven
engine fetches them itself (same URLs, same caches), so the first real
dub does not stall on downloads:

  1. Argos Translate offline packages en->X for ALL 16 target languages
     in engine/languages.json (~1.7 GB total, resumable per package -
     already-installed packages are skipped).
  2. Piper voices for the PROVEN languages + English (~63 MB each,
     via the engine's own ensure_voice, so URLs can never drift).
     'Available'-tier voices are NOT pre-fetched; the engine downloads
     a voice automatically the first time that language is used.
  3. faster-whisper 'base' model (~140 MB, Hugging Face cache).
  4. Demucs 'htdemucs' weights (warmed by loading the model once).

Idempotent: re-running skips everything already present.
Exit code 0 = all steps OK; 1 = a step failed (the step is named).
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, os.path.join(ROOT, "engine"))

failures = []


def step(name, fn):
    print(f"\n=== fetch_assets: {name} ===", flush=True)
    try:
        fn()
        print(f"[OK] {name}", flush=True)
    except Exception as e:  # keep going so one re-run fixes the rest too
        failures.append((name, str(e)[:400]))
        print(f"[FAILED] {name}: {str(e)[:400]}", flush=True)


def do_argos():
    from argostranslate import package, translate
    langs = json.load(open(os.path.join(ROOT, "engine", "languages.json")))
    targets = sorted(c for c, cfg in langs.items()
                     if cfg.get("status") in ("proven", "available"))
    installed = {(p.from_code, p.to_code) for p in package.get_installed_packages()}
    missing = [c for c in targets if ("en", c) not in installed]
    if not missing:
        print(f"all {len(targets)} Argos en->X packages already installed")
        return
    print(f"installing Argos packages for: {' '.join(missing)}")
    package.update_package_index()
    avail = package.get_available_packages()
    for code in missing:
        pkg = next((p for p in avail if p.from_code == "en" and p.to_code == code), None)
        if pkg is None:
            raise RuntimeError(f"no Argos package en->{code} in the index")
        print(f"  downloading + installing en->{code} (v{pkg.package_version}) ...", flush=True)
        pkg.install()
    got = sorted(l.code for l in translate.get_installed_languages())
    print(f"installed Argos languages now: {got}")


def do_voices():
    from dubvault import ensure_voice  # the engine's own downloader
    langs = json.load(open(os.path.join(ROOT, "engine", "languages.json")))
    keys = []
    for code, cfg in langs.items():
        if cfg.get("status") in ("proven", "source"):
            keys.append(cfg["piper_voice"])
    for key in sorted(set(keys)):
        print(f"  voice {key}", flush=True)
        ensure_voice(key)
    print(f"{len(set(keys))} Piper voices present in voices/")


def do_whisper():
    from faster_whisper import WhisperModel
    WhisperModel("base", device="cpu", compute_type="int8")
    print("faster-whisper 'base' model cached")


def do_demucs():
    from demucs.pretrained import get_model
    get_model("htdemucs")
    print("demucs 'htdemucs' weights cached")


if __name__ == "__main__":
    step("Argos offline translation packages", do_argos)
    step("Piper voices (proven languages + English)", do_voices)
    step("faster-whisper base model", do_whisper)
    step("Demucs htdemucs weights", do_demucs)
    if failures:
        print("\nfetch_assets FAILED steps: " + ", ".join(n for n, _ in failures))
        sys.exit(1)
    print("\nfetch_assets: ALL OK")
