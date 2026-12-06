#!/usr/bin/env python3
"""DubVault XTTS-v2 cross-lingual voice-cloning worker (Phase 3).

Run with the DubVault venv-xtts python:
    venv-xtts/bin/python engine/xtts_worker.py \
        --segments segs.json --speaker source_vocals.wav --lang es --outdir DIR

segs.json: [{"dub": "translated text", ...}, ...] — one output wav per
segment written as seg_<i>_raw.wav in outdir (24 kHz, XTTS native rate).
The main engine then speed-fits each into its original time slot, exactly
like the Piper path.

XTTS-v2 clones the source speaker from the reference wav and GENERATES
the target-language speech directly in that cloned voice (this is true
same-voice generation, not tone conversion of another voice).

Model loading: if a complete local model dir exists at
<root>/models/xtts_v2/ (model.pth + config.json + vocab.json +
speakers_xtts.pth), it is loaded directly from disk — the HF hub
download path repeatedly died on this VM's disk quota (Errno 122) and
on the xet backend (CAS format error). Otherwise falls back to the
TTS.api hub download.
"""
import argparse
import json
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
LOCAL_MODEL = os.path.join(ROOT, "models", "xtts_v2")


def local_model_ready():
    p = os.path.join(LOCAL_MODEL, "model.pth")
    return (os.path.exists(p) and os.path.getsize(p) > 1_800_000_000
            and os.path.exists(os.path.join(LOCAL_MODEL, "config.json"))
            and os.path.exists(os.path.join(LOCAL_MODEL, "vocab.json")))


def gen_local(segments, speaker, lang, outdir):
    """Direct Xtts load from the local model dir. Returns count generated."""
    import torch
    import torchaudio
    from TTS.tts.configs.xtts_config import XttsConfig
    from TTS.tts.models.xtts import Xtts

    config = XttsConfig()
    config.load_json(os.path.join(LOCAL_MODEL, "config.json"))
    model = Xtts.init_from_config(config)
    model.load_checkpoint(
        config,
        checkpoint_path=os.path.join(LOCAL_MODEL, "model.pth"),
        vocab_path=os.path.join(LOCAL_MODEL, "vocab.json"),
        speaker_file_path=os.path.join(LOCAL_MODEL, "speakers_xtts.pth"),
        use_deepspeed=False,
    )
    model.cpu()
    # Phase 5: per-speaker cloning — a segment may carry its own
    # "speaker" reference (diarization); conditioning latents are
    # computed once per distinct reference and cached.
    latents = {}

    def latents_for(ref):
        if ref not in latents:
            latents[ref] = model.get_conditioning_latents(
                audio_path=[ref], sound_norm_refs=True)
        return latents[ref]
    ok = 0
    for i, s in enumerate(segments):
        idx = s.get("index", i)
        out = os.path.join(outdir, f"seg_{idx}_raw.wav")
        gpt_cond_latent, speaker_embedding = latents_for(s.get("speaker") or speaker)
        try:
            # Phase 4: explicit inference settings. Phase 3 called
            # inference() bare, i.e. temperature=0.75 / repetition_penalty=10
            # (function defaults) — the installed code's own docstring
            # recommends temperature 0.65 and the model config carries
            # repetition_penalty=5.0. Per-segment "speed" lets the engine
            # regenerate a unit that does not fit its slot at a faster
            # speaking rate instead of squeezing it with extreme atempo.
            r = model.inference(
                s["dub"], lang, gpt_cond_latent, speaker_embedding,
                temperature=0.65, length_penalty=1.0, repetition_penalty=5.0,
                top_k=50, top_p=0.85, speed=float(s.get("speed", 1.0)))
            torchaudio.save(out, torch.tensor(r["wav"]).unsqueeze(0), 24000,
                            backend="soundfile")
            if os.path.exists(out) and os.path.getsize(out) > 1000:
                ok += 1
            else:
                print(f"segment {i} failed (no output)", file=sys.stderr)
        except Exception as e:
            print(f"segment {i} failed: {str(e)[:200]}", file=sys.stderr)
    return ok


def gen_api(segments, speaker, lang, outdir):
    from TTS.api import TTS
    tts = TTS("tts_models/multilingual/multi-dataset/xtts_v2", progress_bar=False).to("cpu")
    ok = 0
    for i, s in enumerate(segments):
        idx = s.get("index", i)
        out = os.path.join(outdir, f"seg_{idx}_raw.wav")
        try:
            tts.tts_to_file(text=s["dub"], speaker_wav=s.get("speaker") or speaker, language=lang, file_path=out)
            if os.path.exists(out) and os.path.getsize(out) > 1000:
                ok += 1
            else:
                print(f"segment {i} failed (no output)", file=sys.stderr)
        except Exception as e:
            print(f"segment {i} failed: {str(e)[:200]}", file=sys.stderr)
    return ok


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--segments", required=True)
    ap.add_argument("--speaker", required=True)
    ap.add_argument("--lang", required=True)
    ap.add_argument("--outdir", required=True)
    a = ap.parse_args()

    os.makedirs(a.outdir, exist_ok=True)
    segs = json.load(open(a.segments, encoding="utf-8"))

    t0 = time.time()
    if local_model_ready():
        print("loading XTTS from local model dir", flush=True)
        ok = gen_local(segs, a.speaker, a.lang, a.outdir)
    else:
        print("loading XTTS via TTS.api (hub download)", flush=True)
        ok = gen_api(segs, a.speaker, a.lang, a.outdir)
    print(f"model+gen total {time.time() - t0:.1f}s", flush=True)
    print(f"XTTS_GENERATED {ok}/{len(segs)}")
    sys.exit(0 if ok == len(segs) else 1)


if __name__ == "__main__":
    main()
