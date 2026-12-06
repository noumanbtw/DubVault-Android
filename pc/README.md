# DubVault

Nouman's own InvoDub-class video dubbing tool. **Fully local, offline after
model downloads, no API keys, no paid APIs, no Gemini.** Built Dec 5, 2026.

- Core CLI engine: `engine/dubvault.py`
- PC web UI (stdlib only): `ui/app.py` → http://127.0.0.1:8765
- Language/voice map: `engine/languages.json`
- Test evidence: `TEST-REPORT.md`
- Android plan (phase 2): `ANDROID-PLAN.md`

## Quick start

```bash
~/workspace/dubvault/venv/bin/python ~/workspace/dubvault/engine/dubvault.py \
  input.mp4 --to es tr --out ~/workspace/dubvault/output
~/workspace/dubvault/venv/bin/python ~/workspace/dubvault/ui/app.py
```

One run with several `--to` languages produces one MP4 + one SRT per language.

Phase 2 (Dec 5): Extract/Demucs/transcribe run **once** and are cached
in `<out>/_shared_<base>_<hash>/` (577s → 283s for the 3-language test).

Phase 3 (Dec 5, owner verdict pivot): `--same-voice` means **direct
cloning only** — XTTS-v2 generates the translated speech directly in
the source speaker's cloned voice (output suffix `_X`). The Phase 2
Piper + OpenVoice route was rejected by the owner's ears ("still
totally different voices" — a tone converter only recolours another
person's voice), so OpenVoice is demoted to an optional `--tone-shift`
flag (suffix `_TS`), never presented as same-voice. If cloning is
unavailable for a language, the engine logs it and falls back to plain
Piper with no same-voice suffix. The `venv-xtts` install is verified
(`.xtts_ready` gate set after a real generation) and the XTTS model
loads from `models/xtts_v2/` on disk.

Phase 4 (Dec 5, owner verdict: clone identity "almost same" but audio
"crashed/broken"): the clone path now generates per **sentence unit**
(Whisper fragments merged), clones from a **clean reference**
(`--clone-ref`, or the speech-span-trimmed, loudnormed vocal stem),
uses explicit XTTS settings (temperature 0.65, repetition_penalty
5.0), cleans raws (edge-trim + internal-silence compression,
`engine/audio_fix.py`), **regenerates** units that don't fit at the
XTTS speed setting instead of squeezing them, and fits gently:
atempo clamped to 0.85–1.20 (was 0.6–1.8, with hard mid-word trims),
per-unit fades, soxr resampling, loudnorm + limiter post-chain.
Fixed outputs: `output/test3/test_en_ES_X2.mp4` and
`test_en_HI_X2.mp4` (both 30.000s; applied ratios ≤1.20x, Hindi
≤1.15x with zero trims) — see TEST-REPORT Phase 4 for the measured
diagnosis (clipping/DC/join-clicks ruled out).

Phase 5 (Dec 5, the product build): batch queue (multiple videos per
run, per-video folders + batch summary), multi-language runs, an
editable script (JSON/TSV) per job with `--rerender` single-line
re-generation, export presets (`--preset youtube|shorts|original`;
shorts = 9:16, verified 720×1280), `--burn-captions` (burned-in SRT
copy alongside the clean master), per-speaker clone references via
local diarization (`--diarize`, prototype — verified on a synthetic
two-speaker test), and the PC product UI v2 (batch upload, grouped
language checkboxes, stage-checklist job page, downloads, `--host`
flag = Forge Link foundation). **Music/SFX preservation is now a
measured gate**: the accompaniment track (Demucs accompaniment +
non-speech vocal-stem rescue) is level-calibrated to the source, and
on the dedicated SFX test video every SFX event and music window
measured within **±0.33 dB** of the source (tolerance ±3 dB), video
stream MD5-identical — see TEST-REPORT Phase 5.

Phase 8A (Dec 6, the Windows delivery): until this phase the PC
product had only ever existed on the build VM — the owner had the
Android APK but no PC folder. Built: (1) `pc-package/` → 
`DubVault-PC-v1.zip` (7.0 MB, 41 files) — byte-identical engine/UI
(diff-verified), requirements generated from the proven venvs' pip
freeze (one documented torch deviation), an 8-step idempotent
`setup.bat` (Python 3.11/3.12 + ffmpeg checks, both venvs, a
`venv-xtts\bin\python.exe` bridge copy so the untouched engine finds
its Linux-layout XTTS path, resumable model/voice/Argos downloads
via `tools/fetch_assets.py` + `tools/setup_xtts.py`, ending in a
real smoke clone that alone may set `.xtts_ready`),
`start-dubvault.bat`, `start-forge-link.bat` (prints the LAN
`ip:8765` for the Android app), and a dead-simple `INSTALL.txt`
(~7 GB honest download total). (2) A professional desktop app in
`pc-package/exe-app/` — customtkinter (picked over PySide6: freezes
small/reliably, no Qt-plugin or LGPL baggage, native dark theme in
the DubVault palette) driving the SAME engine CLI and the SAME
ui/app.py Forge Link server (no second execution path), with a
PyInstaller spec and a `build-exe.yml` workflow for windows-latest
CI (staged `--smoke` self-test included). The exe is CI-PENDING:
the owner pastes that one workflow file into the existing
DubVault-Android repo (pc-package maps to its `pc/` folder — least
owner actions; the GitHub App cannot write workflow files). GUI
logic + real `--smoke` + full window construction were tested
headlessly here (all PASS); the .bat install flow is reviewed but
WINDOWS-UNTESTED — his PC's first setup run is the proof. Full
feature checklist: TEST-REPORT Phase 8A.

### Same-voice status per language (tested, not promised)

| Language | Direct-clone same-voice | Evidence |
|---|---|---|
| es | ✅ TESTED | `output/test2/test_en_ES_X.mp4` (30.000s, back-transcribed); Phase 4 quality-fixed: `output/test3/test_en_ES_X2.mp4` |
| hi | ✅ TESTED | `output/test2/test_en_HI_X.mp4` (30.000s) — also the experimental spoken-Hindustani fallback for Urdu; Phase 4 quality-fixed: `output/test3/test_en_HI_X2.mp4` |
| tr | ✅ TESTED | `output/test2/test_en_TR_X.mp4` (30.000s); Phase 5 regeneration with the locked pipeline: `output/test3/test_en_TR_X2.mp4` (30.000s) |
| fr | ✅ TESTED (Phase 5) | `output/test3/test_en_FR_X2.mp4` (30.000s, back-transcription near-verbatim) |
| ar | ✅ TESTED (Phase 5) | `output/test3/test_en_AR_X2.mp4` (30.000s, real XTTS clone — no fallback needed) |
| ur | ❌ NO PROVEN LOCAL ROUTE YET | XTTS has no Urdu; Urdu cloning checkpoints found (XTTS-Urdu-FT 5.65 GB, F5-TTS-OpenBible-Urdu 5.37 GB) exceed this VM's disk quota — see TEST-REPORT Phase 3 |

All six languages (ur hi es tr fr ar) have plain (native Piper voice)
dubs proven end-to-end since Phase 2.

## Pipeline (per language)

Extract audio → Demucs vocal/music split (music preserved for the final mix;
logged fallback to ducked original if Demucs is unavailable/fails) →
faster-whisper transcription with segment timestamps → Argos Translate
(offline, per segment) → Piper TTS per segment in that language's voice →
speed-fit each segment into its original time slot (atempo clamp 0.6–1.8,
pad/trim) → assemble dubbed vocal track → mix over preserved music →
mux with the original video (video stream copied) → target-language SRT.

Progress prints as a checklist: Extract / Separate / Transcribe / Translate /
Voice / Fit / Mix / Render / Captions.

## Research note — why these components (GitHub survey, Dec 5 2026)

All components are established open-source projects; star counts are the
figures returned by web/GitHub listings on 2026-12-05 (approximate, they move):

| Component | Project | Evidence | Why chosen |
|---|---|---|---|
| Transcription | SYSTRAN/faster-whisper | ~25–27k★, MIT, v1.2.1 (2025-10-31), CTranslate2 int8 CPU | Already proven on this machine in the video-stack (exact transcript + timestamps, base model cached). Segment timestamps drive the slot-fitting. |
| TTS | Piper (OHF-Voice/piper1-gpl, ex-rhasspy) + rhasspy/piper-voices | piper-tts 1.8.0 already proven here; official voices repo lists 190 voices incl. ur_PK-fasih, hi_IN-pratham, tr_TR-dfki, es_ES-davefx | Same class of voices InvoDub itself uses (its UI shows Piper/Kokoro voices). Small ONNX voices, CPU-fast, per-language. |
| TTS (alt, not in v1 pipeline) | hexgrad/Kokoro-82M | ~9–10.6k★, Apache-2.0, 82M params | Excellent English quality, but thin non-English coverage (no Urdu/Hindi/Turkish voices) — Piper wins for our languages. Noted, not used in v1. |
| Translation | argosopentech/argos-translate | 6,708★, 860 commits, 513 forks, MIT/CC0, v1.11.0; index covers en→ur, en→hi, en→tr, en→es, en→fr, en→ar | Fully offline .argosmodel packages on CTranslate2 (same runtime family as faster-whisper), pivots via English, no account. **Chosen over Helsinki-NLP Opus-MT**: Opus-MT via transformers needs a full torch/transformers install per pair and per-pair CT2 conversion; Argos installed and ran in this venv — see TEST-REPORT.md for the pairs actually verified here. |
| Music keep | facebookresearch/demucs (htdemucs) | ~10.4k★, MIT; maintained fork adefossez/demucs ~3.3k★ | The standard open vocal/music separator. Installed in the DubVault venv (demucs 4.1.0, torch 2.15 CPU) and **verified working in the test run** — vocals/music split succeeded and the dub was mixed over the preserved music bed (see TEST-REPORT.md). The engine still logs a clear fallback (original audio ducked to 0.18) if Demucs ever fails. |
| Same-voice (phase 3) | XTTS-v2 (coqui-ai/TTS via the maintained coqui-tts fork, 0.28.0) | Cross-lingual voice cloning: clones the source speaker and generates the target language directly in that voice. Verified end-to-end here for es/hi/tr (TEST-REPORT Phase 3). Model (1.87 GB) loads from `models/xtts_v2/`. | The only route that actually generates speech *in* the cloned voice. Phase 2's OpenVoice tone conversion was rejected by the owner's ears and is demoted to an optional `--tone-shift` — it recolours a different person's voice and is never called same-voice here. |

## Language matrix (engine/languages.json) — tested, not promised

| Tier | Languages | What is proven |
|---|---|---|
| **Proven** (full end-to-end video dubs) | ur, hi, es, tr, fr, ar | Plain Piper dubs (Phase 2) + XTTS clone dubs (Phases 3–5; ur clone has NO proven local route — plain only) |
| **Available** (components tested) | de, it, pt, ru, ko, zh, pl, nl, cs, hu | Argos en→X translation produced real output AND XTTS cloned a sentence from the reference voice for each (Phase 5 matrix test, `output/matrix/`) |
| **Translation only** | ja | Argos en→ja proven; XTTS Japanese blocked here (MeCab dictionary missing, unidic-lite won't build on this VM) |

Plain-mode Piper voices for the "Available" tier are not yet
downloaded — the workspace disk quota cut every download mid-file
during Phase 5; the engine fetches a voice automatically on first
use once disk space exists, and clone mode already works for those
10. No "29 languages" claim: 17 target languages are wired, 16 have
translation proven, 10 have clone components proven, 6 have full
dubs proven.

## Hard rules honoured

- No Gemini API, no cloud APIs, no API keys anywhere in the code.
- CPU-only, small models (faster-whisper base, Piper medium/low voices).
- Untested features are labelled untested (see TEST-REPORT.md).
