#!/usr/bin/env python3
"""DubVault Phase 5 — language matrix component test (main venv).

For each language in languages.json marked 'available': translate a
test sentence with Argos (offline), synthesise it with that language's
Piper voice, and record duration/RMS of the result. Writes
output/matrix/matrix_results.json. A language only earns 'available'
if BOTH steps produce real output here.
"""
import json
import os
import subprocess
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)
from dubvault import ensure_voice  # noqa: E402

LANGS = json.load(open(os.path.join(HERE, "languages.json")))
SENT = "The city woke up early, and the people opened their shops near the river."
OUT = os.path.join(ROOT, "output", "matrix")
os.makedirs(OUT, exist_ok=True)


def rms_db(path):
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", path, "-ac", "1", "-ar", "22050",
                          "-f", "f32le", "-"], capture_output=True, check=True).stdout
    x = np.frombuffer(raw, dtype=np.float32)
    if len(x) == 0:
        return 0.0, -120.0
    r = float(np.sqrt(np.mean(x.astype(np.float64) ** 2)))
    return len(x) / 22050, (20 * np.log10(r) if r > 0 else -120.0)


def main():
    import argostranslate.translate as at
    installed = at.get_installed_languages()
    en = next(l for l in installed if l.code == "en")
    results = {}
    targets = [c for c, cfg in LANGS.items() if cfg.get("status") == "available"]
    for code in targets:
        cfg = LANGS[code]
        entry = {"name": cfg["name"]}
        try:
            to = next(l for l in installed if l.code == cfg["argos"])
            entry["translation"] = en.get_translation(to).translate(SENT)
        except Exception as e:
            entry["translation_error"] = str(e)[:150]
        if entry.get("translation"):
            try:
                voice = ensure_voice(cfg["piper_voice"])
                wav = os.path.join(OUT, f"piper_{code}.wav")
                p = subprocess.run([sys.executable, "-m", "piper", "-m", voice, "-f", wav],
                                   input=entry["translation"], capture_output=True, text=True)
                if p.returncode == 0 and os.path.exists(wav):
                    d, r = rms_db(wav)
                    entry["piper"] = {"wav": os.path.basename(wav), "dur": round(d, 2), "rms_db": round(r, 1)}
                else:
                    entry["piper_error"] = (p.stderr or "")[-150:]
            except Exception as e:
                entry["piper_error"] = str(e)[:150]
        entry["ok"] = bool(entry.get("translation")) and bool(entry.get("piper"))
        results[code] = entry
        print(f"{code}: {'OK' if entry['ok'] else 'FAIL'} {entry.get('translation', '')[:60]}", flush=True)
    json.dump(results, open(os.path.join(OUT, "matrix_results.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    print("MATRIX_PIPER_DONE", sum(1 for v in results.values() if v["ok"]), "/", len(results))


if __name__ == "__main__":
    main()
