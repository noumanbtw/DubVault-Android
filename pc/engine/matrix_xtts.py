#!/usr/bin/env python3
"""DubVault Phase 5 — XTTS clone component test (venv-xtts python).

Loads the local XTTS-v2 model ONCE, then for every language in
output/matrix/matrix_results.json generates its translated test
sentence in the cloned voice of the test reference. Records
duration/RMS per language. zh is mapped to XTTS's 'zh-cn' code.
"""
import json
import os
import subprocess
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)
from xtts_worker import gen_local  # noqa: E402

OUT = os.path.join(ROOT, "output", "matrix")
REF = os.path.join(ROOT, "test", "speech.wav")
XTTS_CODE = {"zh": "zh-cn"}


def stats(path):
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", path, "-ac", "1", "-ar", "24000",
                          "-f", "f32le", "-"], capture_output=True, check=True).stdout
    x = np.frombuffer(raw, dtype=np.float32)
    r = float(np.sqrt(np.mean(x.astype(np.float64) ** 2))) if len(x) else 0.0
    return round(len(x) / 24000, 2), round(20 * np.log10(r), 1) if r > 0 else -120.0


def main():
    results = json.load(open(os.path.join(OUT, "matrix_results.json"), encoding="utf-8"))
    todo = {c: v for c, v in results.items() if v.get("translation")}
    segs = []
    # gen_local writes seg_<index>_raw.wav per segment in outdir; run per
    # language into its own subdir but with ONE model load via a wrapper:
    # gen_local reloads the model per call, so instead inline the loop here.
    import torch
    import torchaudio
    from TTS.tts.configs.xtts_config import XttsConfig
    from TTS.tts.models.xtts import Xtts
    LOCAL = os.path.join(ROOT, "models", "xtts_v2")
    config = XttsConfig(); config.load_json(os.path.join(LOCAL, "config.json"))
    model = Xtts.init_from_config(config)
    model.load_checkpoint(config, checkpoint_path=os.path.join(LOCAL, "model.pth"),
                          vocab_path=os.path.join(LOCAL, "vocab.json"),
                          speaker_file_path=os.path.join(LOCAL, "speakers_xtts.pth"),
                          use_deepspeed=False)
    model.cpu()
    gpt, emb = model.get_conditioning_latents(audio_path=[REF], sound_norm_refs=True)
    for code, v in todo.items():
        wav = os.path.join(OUT, f"xtts_{code}.wav")
        try:
            r = model.inference(v["translation"], XTTS_CODE.get(code, code), gpt, emb,
                                temperature=0.65, length_penalty=1.0, repetition_penalty=5.0,
                                top_k=50, top_p=0.85)
            torchaudio.save(wav, torch.tensor(r["wav"]).unsqueeze(0), 24000, backend="soundfile")
            d, rms = stats(wav)
            v["xtts"] = {"wav": os.path.basename(wav), "dur": d, "rms_db": rms}
            print(f"{code}: XTTS OK dur={d}s rms={rms}dB", flush=True)
        except Exception as e:
            v["xtts_error"] = str(e)[:200]
            print(f"{code}: XTTS FAIL {str(e)[:120]}", flush=True)
    json.dump(results, open(os.path.join(OUT, "matrix_results.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    print("MATRIX_XTTS_DONE", sum(1 for v in results.values() if v.get("xtts")), "/", len(todo))


if __name__ == "__main__":
    main()
