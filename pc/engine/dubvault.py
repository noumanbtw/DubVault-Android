#!/usr/bin/env python3
"""DubVault core engine — fully local, offline, no API keys, no Gemini.

Phase 2 (2026-12-05):
  * SPEED: Extract -> Demucs split -> faster-whisper transcription run
    ONCE per source video and are cached in <out>/_shared_<base>/;
    every target language in the run reuses them.

Phase 3 (2026-12-05, owner verdict pivot):
  * --same-voice means DIRECT CLONING ONLY: XTTS-v2 cross-lingual
    cloning generates the translated segments directly in the source
    speaker's cloned voice (only if the venv-xtts install is marked
    ready — see engine/xtts_worker.py). Output suffix: _X.
  * The owner listened to the Phase 2 Piper+OpenVoice Urdu dub and
    ruled both voices "still totally different" — a tone converter only
    recolours a different person's voice. OpenVoice is therefore
    DEMOTED to an optional --tone-shift flag (suffix _TS), clearly
    labelled NOT same-voice, and is never used by --same-voice.
  * If the direct-clone route is unavailable or fails for a language,
    the engine logs it loudly and falls back to plain Piper with NO
    same-voice suffix — never a silent fake.

Usage:
  python dubvault.py <input_video> --to ur hi [es ...] [--out DIR]
                     [--whisper-model base] [--no-demucs] [--same-voice]
                     [--no-cache]

Run with the DubVault venv python (~/workspace/dubvault/venv/bin/python).
Progress is printed as an InvoDub-style checklist.
"""
import argparse, hashlib, json, os, subprocess, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, HERE)
try:
    from numwords import normalize_digits, has_converter
except Exception:  # digit normalisation unavailable — log, don't crash
    def normalize_digits(text, lang):
        return text, 0

    def has_converter(lang):
        return False
VOICES_DIR = os.path.join(ROOT, "voices")
LANGS = json.load(open(os.path.join(HERE, "languages.json")))
SR = 44100

# XTTS-v2 supported languages among our set (Urdu is NOT supported by XTTS).
XTTS_LANGS = {"es", "hi", "tr", "fr", "ar", "de", "it", "pt", "ru", "ja", "ko", "zh", "pl", "nl", "cs", "hu"}
XTTS_PYTHON = os.path.join(ROOT, "venv-xtts", "bin", "python")
XTTS_READY = os.path.join(ROOT, "venv-xtts", ".xtts_ready")
OV_HOME = os.environ.get("OV_HOME", os.path.expanduser("~/workspace/whatsapp-bot/tmp/ovspike"))
OV_PYTHON = os.path.join(OV_HOME, "venv", "bin", "python")


def run(cmd, **kw):
    return subprocess.run(cmd, shell=isinstance(cmd, str), **kw)


def sh(cmd, check=True):
    r = run(cmd, capture_output=True, text=True)
    if check and r.returncode != 0:
        raise RuntimeError(f"cmd failed: {cmd}\n{r.stderr[-800:]}")
    return r


def dur(path):
    r = sh(f"ffprobe -v error -show_entries format=duration -of csv=p=0 '{path}'")
    return float(r.stdout.strip())


def stage(name, ok=True, note=""):
    print(f"[{'✓' if ok else '!'}] {name}" + (f" — {note}" if note else ""), flush=True)


def atempo_chain(ratio):
    parts = []
    r = ratio
    while r > 2.0:
        parts.append("atempo=2.0"); r /= 2.0
    while r < 0.5:
        parts.append("atempo=0.5"); r /= 0.5
    parts.append(f"atempo={r:.4f}")
    return ",".join(parts)


def ensure_voice(voice_key):
    """Download a Piper voice (.onnx + .onnx.json) from the official
    rhasspy/piper-voices repo on Hugging Face, if not already present."""
    onnx = os.path.join(VOICES_DIR, voice_key + ".onnx")
    if os.path.exists(onnx) and os.path.exists(onnx + ".json"):
        return onnx
    os.makedirs(VOICES_DIR, exist_ok=True)
    idx_path = os.path.join(ROOT, ".tmp", "voices.json")
    if not os.path.exists(idx_path):
        os.makedirs(os.path.dirname(idx_path), exist_ok=True)
        sh(f"curl -sL https://huggingface.co/rhasspy/piper-voices/resolve/main/voices.json -o '{idx_path}'")
    idx = json.load(open(idx_path))
    files = [f for f in idx[voice_key]["files"] if f.endswith(".onnx") or f.endswith(".onnx.json")]
    for f in files:
        url = "https://huggingface.co/rhasspy/piper-voices/resolve/main/" + f
        sh(f"curl -sL '{url}' -o '{os.path.join(VOICES_DIR, os.path.basename(f))}'")
    if not os.path.exists(onnx):
        raise RuntimeError(f"voice download failed for {voice_key}")
    return onnx


def demucs_split(wav, work):
    """Return (vocals_wav, music_wav) or None. Any failure is a logged
    fallback, never a crash."""
    try:
        import demucs  # noqa: F401
    except Exception:
        stage("Separate", ok=False, note="demucs not installed in venv — fallback: original audio ducked under dub")
        return None
    out = os.path.join(work, "demucs")
    r = run([sys.executable, "-m", "demucs", "--two-stems", "vocals", "-n", "htdemucs",
             "-o", out, wav], capture_output=True, text=True)
    stem = os.path.join(out, "htdemucs", os.path.splitext(os.path.basename(wav))[0])
    v, m = os.path.join(stem, "vocals.wav"), os.path.join(stem, "no_vocals.wav")
    if r.returncode == 0 and os.path.exists(v) and os.path.exists(m):
        stage("Separate", note="Demucs htdemucs: vocals/music split OK, music preserved")
        return v, m
    stage("Separate", ok=False, note=f"demucs run failed ({r.stderr[-200:]}) — fallback: ducked original")
    return None


def srt_time(t):
    h = int(t // 3600); m = int((t % 3600) // 60); s = int(t % 60); ms = int((t - int(t)) * 1000)
    return f"{h:02d}:{m:02d}:{s:02d},{ms:03d}"


def build_accompaniment(vocal_src, music_stem, segments, total, shared):
    """Phase 5: accomp = Demucs no_vocals + vocal-stem content outside the
    speech spans (SFX/laughter/ambience rescue). Returns path or None."""
    accomp = os.path.join(shared, "accomp.wav")
    if os.path.exists(accomp):
        return accomp
    seg_tmp = os.path.join(shared, "segments_only.json")
    try:
        json.dump(segments, open(seg_tmp, "w"))
    except OSError:
        seg_tmp = os.path.join("/tmp", f"dv_segments_{os.getpid()}.json")
        json.dump(segments, open(seg_tmp, "w"))
    src_wav = os.path.join(shared, "source.wav")
    cmd = [sys.executable, os.path.join(HERE, "build_accomp.py"),
           vocal_src, music_stem, seg_tmp, str(total), accomp]
    if os.path.exists(src_wav):
        cmd.append(src_wav)  # Phase 5: level-calibrate accomp to source
    r = run(cmd, capture_output=True, text=True)
    if r.returncode == 0 and os.path.exists(accomp):
        stage("Preserve", note=f"accompaniment = music stem + non-speech vocal-stem rescue ({(r.stdout or '').strip()})")
        return accomp
    print((r.stderr or "")[-300:], flush=True)
    stage("Preserve", ok=False, note="accompaniment build failed — plain music stem used")
    return None


# ---------------------------------------------------------------- shared prep
def prepare_source(video, outdir, whisper_model, use_demucs, src_lang, use_cache=True):
    """Extract + Demucs + transcribe ONCE. Cached under
    <outdir>/_shared_<base>_<sizehash>/ with segments.json so every
    language in the run (and later runs with the same --out) reuses it."""
    base = os.path.splitext(os.path.basename(video))[0]
    key = hashlib.md5(f"{base}:{os.path.getsize(video)}".encode()).hexdigest()[:8]
    shared = os.path.join(outdir, f"_shared_{base}_{key}")
    os.makedirs(shared, exist_ok=True)
    seg_path = os.path.join(shared, "segments.json")
    src_wav = os.path.join(shared, "source.wav")
    if use_cache and os.path.exists(seg_path) and os.path.exists(src_wav):
        meta = json.load(open(seg_path))
        stage("Prepare (cached)", note=f"reusing extract+separate+transcribe from {shared} "
                                        f"({len(meta['segments'])} segments, {meta['total']:.1f}s)")
        stem = meta.get("music_stem") or meta.get("music_wav")
        accomp = meta.get("accomp_wav")
        if stem and os.path.exists(stem) and not (accomp and os.path.exists(accomp)):
            try:
                accomp = build_accompaniment(meta["vocal_src"], stem, meta["segments"], meta["total"], shared)
                meta["accomp_wav"] = accomp; meta["music_stem"] = stem
                json.dump(meta, open(seg_path, "w"))
            except OSError as e:
                print(f"accomp rebuild skipped ({e}) — plain music stem used", flush=True)
                accomp = None
        music = accomp or stem
        return {"shared": shared, "src_wav": src_wav, "vocal_src": meta["vocal_src"],
                "music_wav": music if music and os.path.exists(music) else None,
                "music_stem": stem, "segments": meta["segments"], "total": meta["total"]}

    t0 = time.time()
    print(f"\n=== DubVault prepare (once for all languages): {base} ===", flush=True)
    sh(f"ffmpeg -y -v error -i '{video}' -vn -ac 1 -ar {SR} '{src_wav}'")
    total = dur(src_wav)
    stage("Extract", note=f"source audio {total:.1f}s")

    music_wav = None
    vocal_src = src_wav
    if use_demucs:
        split = demucs_split(src_wav, shared)
        if split:
            vocal_src, music_wav = split
    else:
        stage("Separate", ok=False, note="skipped by --no-demucs — fallback: ducked original")

    from faster_whisper import WhisperModel
    model = WhisperModel(whisper_model, device="cpu", compute_type="int8")
    segs, info = model.transcribe(vocal_src, language=src_lang, vad_filter=True)
    segments = [{"start": s.start, "end": s.end, "text": s.text.strip()} for s in segs if s.text.strip()]
    if not segments:
        raise RuntimeError("no speech found in source")
    stage("Transcribe", note=f"{len(segments)} segments, detected={info.language}")
    # Phase 5 (owner gate: music + SFX + effects MUST be kept): Demucs can
    # route non-speech sounds (beeps, whooshes, laughter) into the VOCALS
    # stem — replacing vocals would silently delete them. Build the mix
    # accompaniment as no_vocals + vocal-stem content OUTSIDE the speech
    # spans (faded mask), so gap-region SFX survive at unity level.
    accomp_wav = None
    if music_wav:
        accomp_wav = build_accompaniment(vocal_src, music_wav, segments, total, shared)
    json.dump({"segments": segments, "total": total, "vocal_src": vocal_src,
               "music_wav": accomp_wav or music_wav, "music_stem": music_wav,
               "accomp_wav": accomp_wav}, open(seg_path, "w"))
    print(f"PREPARE DONE in {time.time() - t0:.0f}s (cached in {shared})", flush=True)
    return {"shared": shared, "src_wav": src_wav, "vocal_src": vocal_src,
            "music_wav": accomp_wav or music_wav, "music_stem": music_wav,
            "segments": segments, "total": total}


# ------------------------------------------------------------- same-voice
def xtts_available():
    return os.path.exists(XTTS_PYTHON) and os.path.exists(XTTS_READY)


def merge_units(segments):
    """Phase 4: group Whisper segments into SENTENCE units for XTTS.
    Phase 3 generated per Whisper segment — including the 1-word
    fragment 'on.'/'adelante.' (1.0s slot), which XTTS rendered as a
    3.06s glitchy fragment that then needed a 3.06x squeeze. A segment
    is merged into the previous unit when it is tiny (<1.5s or <4
    words) or when the previous text does not end a sentence."""
    units = []
    for s in segments:
        tiny = (s["end"] - s["start"]) < 1.5 or len(s["dub"].split()) < 4
        prev_open = units and not units[-1]["text"].rstrip().endswith((".", "!", "?", "…"))
        if units and (tiny or prev_open):
            u = units[-1]
            u["end"] = s["end"]
            u["text"] = (u["text"].rstrip() + " " + s["text"].strip()).strip()
            u["dub"] = (u["dub"].rstrip() + " " + s["dub"].strip()).strip()
        else:
            units.append({"start": s["start"], "end": s["end"],
                          "text": s["text"], "dub": s["dub"]})
    for i, u in enumerate(units):
        u["index"] = i
    return units


def build_clone_ref(prep, work, clone_ref=None):
    """Phase 4: the clone reference decides clone quality. Phase 3 fed
    XTTS the Demucs vocal stem of the full 30s mix — for the test video
    that stem measured RMS-identical to the full mix (the music bed
    stayed IN the 'vocals'), i.e. the clone was conditioned on
    music-bleed audio. Now: use an explicit clean reference when given
    (--clone-ref, e.g. the test video's clean speech track); otherwise
    trim the vocal stem to the actual speech span and loudness-
    normalise it. Returns a wav path."""
    ref = os.path.join(work, "clone_ref.wav")
    if clone_ref and os.path.exists(clone_ref):
        sh(f"ffmpeg -y -v error -i '{clone_ref}' -ac 1 -ar 22050 "
           f"-af 'loudnorm=I=-23:TP=-2:LRA=11' '{ref}'")
        stage("Clone reference", note=f"explicit clean reference: {clone_ref}")
        return ref
    segs = prep["segments"]
    a = max(0.0, segs[0]["start"] - 0.05)
    b = segs[-1]["end"] + 0.10
    sh(f"ffmpeg -y -v error -ss {a:.2f} -to {b:.2f} -i '{prep['vocal_src']}' "
       f"-ac 1 -ar 22050 -af 'loudnorm=I=-23:TP=-2:LRA=11' '{ref}'")
    stage("Clone reference", note=f"vocal stem trimmed to speech span {a:.1f}-{b:.1f}s + loudnorm")
    return ref


def _xtts_run(seg_list, lang, ref_path, work, tag):
    """Run the XTTS worker for seg_list. Phase 6.5: returns the SET of
    unit indices that actually generated (seg_<idx>_raw.wav present and
    non-trivial) instead of an all-or-nothing bool — one bad unit must
    not discard a whole language's cloning (Phase 6 Hindi failure).
    Stale raws for the listed units are deleted first so a previous
    run's files can never masquerade as fresh generations."""
    seg_file = os.path.join(work, f"xtts_segments_{tag}.json")
    json.dump(seg_list, open(seg_file, "w", encoding="utf-8"), ensure_ascii=False)
    for s in seg_list:
        idx = s.get("index", 0)
        stale = os.path.join(work, f"seg_{idx}_raw.wav")
        if os.path.exists(stale):
            os.remove(stale)
    env = dict(os.environ, COQUI_TOS_AGREED="1", PYTHONDONTWRITEBYTECODE="1",
               HF_HUB_DISABLE_XET="1",  # xet download failed here (CAS format error); classic HTTP works
               # Model downloads (~2 GB) must land in the workspace: the
               # home-dir quota killed downloads into ~/.cache twice.
               HF_HOME=os.path.join(ROOT, ".hf"), TTS_HOME=os.path.join(ROOT, ".tts"))
    r = run([XTTS_PYTHON, os.path.join(HERE, "xtts_worker.py"),
             "--segments", seg_file, "--speaker", ref_path,
             "--lang", lang, "--outdir", work],
            capture_output=True, text=True, env=env)
    generated = set()
    for s in seg_list:
        idx = s.get("index", 0)
        p = os.path.join(work, f"seg_{idx}_raw.wav")
        if os.path.exists(p) and os.path.getsize(p) > 1000:
            generated.add(idx)
    if len(generated) != len(seg_list):
        print((r.stdout or "")[-300:], (r.stderr or "")[-300:], flush=True)
        print(f"  XTTS partial: generated {sorted(generated)} of "
              f"{[s.get('index', 0) for s in seg_list]}", flush=True)
    return generated


def _audio_fix(work, idx):
    raw = os.path.join(work, f"seg_{idx}_raw.wav")
    fixed = os.path.join(work, f"seg_{idx}_fix.wav")
    r = run([sys.executable, os.path.join(HERE, "audio_fix.py"), raw, fixed],
            capture_output=True, text=True)
    if r.returncode != 0:
        print(r.stderr[-300:], flush=True)
        return raw
    print("  " + (r.stdout or "").strip(), flush=True)
    return fixed


FIT_LO, FIT_HI = 0.85, 1.20  # Phase 4 gentle-fit window (was 0.6–1.8 in v1–v3)


def _piper_fill_unit(u, lang, work):
    """Phase 6.5 per-unit fallback: generate ONE unit with the plain
    Piper voice (same seg_<idx>_raw.wav slot the XTTS worker would
    have written, so the unit flows through the identical cleanup /
    fit / post-chain as the cloned units). True on success."""
    cfg = LANGS[lang]
    raw = os.path.join(work, f"seg_{u['index']}_raw.wav")
    try:
        voice = ensure_voice(cfg["piper_voice"])
    except Exception as e:
        print(f"  piper fill unit {u['index']}: voice unavailable ({e})", flush=True)
        return False
    p = run([sys.executable, "-m", "piper", "-m", voice, "-f", raw],
            input=u["dub"], capture_output=True, text=True)
    ok = p.returncode == 0 and os.path.exists(raw) and os.path.getsize(raw) > 1000
    if not ok:
        print(f"  piper fill unit {u['index']} failed: {(p.stderr or '')[-200:]}", flush=True)
    return ok


def xtts_generate(units, lang, ref_path, work):
    """Phase 4 same-voice generation with quality control:
      pass 1: generate every sentence unit (XTTS, explicit settings);
      clean each raw (edge-trim + internal-silence compression);
      measure the atempo ratio each unit would need; any unit outside
      [0.85, 1.20] is REGENERATED ONCE with the XTTS speed parameter
      set to the needed rate (clamped 0.80–1.30) and re-cleaned.
    Sets u['fit_src'] and u['ratio'] per unit.
    Phase 6.5: PER-UNIT FALLBACK — a unit XTTS fails (after its pass-1
    attempt; a failed speed-regen keeps its pass-1 audio as before) is
    Piper-filled individually and marked u['fallback']; all cloned
    units are kept. Returns False ONLY if not a single unit could be
    cloned — the caller then does the honest whole-language plain
    fallback with no _X suffix."""
    # Safety net (idempotent): TTS text must never carry raw digits —
    # dub_one already normalised, --rerender units arrive via script.
    for u in units:
        u["dub"], _ = normalize_digits(u["dub"], lang)
    generated = _xtts_run(units, lang, ref_path, work, "p1")
    if not generated:
        stage("Voice (same-voice)", ok=False,
              note="XTTS generated 0 units — whole-language fallback is the caller's")
        return False
    failed = [u for u in units if u["index"] not in generated]
    for u in failed:
        if _piper_fill_unit(u, lang, work):
            u["fallback"] = "piper"
            stage("Voice (same-voice)", ok=False,
                  note=f"unit {u['index']} failed XTTS — Piper-filled this unit only "
                       f"(marked in script); {len(generated)}/{len(units)} units remain cloned")
        else:
            # Last resort so the timeline stays complete: 0.5s silence,
            # loudly marked — never a silent fake voice.
            raw = os.path.join(work, f"seg_{u['index']}_raw.wav")
            sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r=24000:cl=mono -t 0.5 '{raw}'")
            u["fallback"] = "silence_piper_failed"
            stage("Voice (same-voice)", ok=False,
                  note=f"unit {u['index']}: XTTS AND Piper fill failed — silence inserted, marked in script")
    redo = []
    for u in units:
        u["fit_src"] = _audio_fix(work, u["index"])
        slot = max(0.3, u["end"] - u["start"])
        u["ratio"] = dur(u["fit_src"]) / slot
        if not u.get("fallback") and not (FIT_LO <= u["ratio"] <= FIT_HI):
            redo.append(u)
    if redo:
        stage("Voice (same-voice)",
              note="regenerating out-of-fit units at adjusted XTTS speed: " +
                   ", ".join(f"#{u['index']} needs {u['ratio']:.2f}x -> speed {min(max(u['ratio'], 0.80), 1.30):.2f}"
                             for u in redo))
        for u in redo:
            u["speed"] = round(min(max(u["ratio"], 0.80), 1.30), 3)
        regen = _xtts_run(redo, lang, ref_path, work, "p2")
        for u in redo:
            if u["index"] in regen:
                u["fit_src"] = _audio_fix(work, u["index"])
                slot = max(0.3, u["end"] - u["start"])
                u["ratio"] = dur(u["fit_src"]) / slot
            else:
                print(f"  unit {u['index']}: speed-regen failed — pass-1 audio kept", flush=True)
    for u in units:
        print(f"  unit {u['index']}: slot {u['end'] - u['start']:.2f}s, "
              f"cleaned raw {dur(u['fit_src']):.2f}s, atempo ratio {u['ratio']:.3f}"
              + (" [PIPER FALLBACK]" if u.get("fallback") else ""), flush=True)
    stage("Voice (same-voice)", note=f"XTTS-v2 cloned source speaker -> {lang} (sentence units, gentle fit)")
    return all(os.path.exists(u["fit_src"]) for u in units)


def apply_diarization(prep, units, work):
    """Phase 5 per-speaker (prototype, --diarize): cluster the Whisper
    segments by OpenVoice speaker embedding; if >1 speaker is found,
    build a clone reference per speaker (that speaker's vocal-stem
    spans, loudnormed) and tag each sentence unit with its speaker's
    reference. Returns units (tagged or unchanged). Any failure ->
    single-speaker behaviour, logged."""
    if not os.path.exists(OV_PYTHON):
        stage("Diarize", ok=False, note="OpenVoice venv not found — single-speaker clone kept")
        return units
    seg_file = os.path.join(work, "diar_segments.json")
    json.dump(prep["segments"], open(seg_file, "w"))
    spk_file = os.path.join(work, "speakers.json")
    env = dict(os.environ, OV_HOME=OV_HOME, PYTHONDONTWRITEBYTECODE="1")
    r = run([OV_PYTHON, os.path.join(HERE, "diarize.py"), prep["vocal_src"], seg_file, spk_file],
            capture_output=True, text=True, env=env)
    print("  " + (r.stdout or "").strip().replace("\n", "\n  "), flush=True)
    if r.returncode != 0 or not os.path.exists(spk_file):
        print((r.stderr or "")[-300:], flush=True)
        stage("Diarize", ok=False, note="diarization failed — single-speaker clone kept")
        return units
    assign = {d["index"]: d["speaker"] for d in json.load(open(spk_file))}
    speakers = sorted(set(assign.values()))
    if len(speakers) < 2:
        stage("Diarize", note="1 speaker detected — single-speaker clone")
        return units
    # per-speaker references from the vocal stem
    refs = {}
    for k in speakers:
        pieces = []
        lst = os.path.join(work, f"ref_spk{k}.txt")
        with open(lst, "w") as fh:
            for i, s in enumerate(prep["segments"]):
                if assign.get(i) != k:
                    continue
                pc = os.path.join(work, f"ref_spk{k}_{i}.wav")
                sh(f"ffmpeg -y -v error -ss {s['start']:.2f} -to {s['end']:.2f} -i '{prep['vocal_src']}' -ac 1 -ar 22050 '{pc}'")
                fh.write(f"file '{os.path.abspath(pc)}'\n"); pieces.append(pc)
        joined = os.path.join(work, f"ref_spk{k}_join.wav")
        ref = os.path.join(work, f"ref_spk{k}.wav")
        sh(f"ffmpeg -y -v error -f concat -safe 0 -i '{lst}' -ac 1 -ar 22050 '{joined}'")
        sh(f"ffmpeg -y -v error -i '{joined}' -af 'loudnorm=I=-23:TP=-2:LRA=11' -ac 1 -ar 22050 '{ref}'")
        refs[k] = ref
    for u in units:
        # speaker = segment with the largest time overlap with the unit
        best_k, best_ov = None, -1.0
        for i, s in enumerate(prep["segments"]):
            ov = min(u["end"], s["end"]) - max(u["start"], s["start"])
            if ov > best_ov:
                best_ov, best_k = ov, assign.get(i)
        if best_k in refs:
            u["speaker"] = refs[best_k]
    stage("Diarize", note=f"{len(speakers)} speakers detected — per-speaker clone references built "
                           f"({ {k: os.path.basename(v) for k, v in refs.items()} })")
    return units


def openvoice_convert(raw_paths, prep, work):
    """Convert Piper raw segments toward the source speaker's tone with
    OpenVoice V2 (spike venv used read-only). Returns set of indices whose
    <raw>_c.wav exists. base_ref = first Piper segment (the voice being
    converted FROM); target_ref = the original (Demucs) vocals."""
    if not os.path.exists(OV_PYTHON):
        stage("Tone-shift", ok=False, note="OpenVoice venv not found — plain Piper voices kept")
        return set()
    target_ref = os.path.join(work, "target_ref.wav")
    sh(f"ffmpeg -y -v error -i '{prep['vocal_src']}' -t 45 -ac 1 -ar 22050 '{target_ref}'")
    base_ref = raw_paths[0]
    lst = os.path.join(work, "ov_slots.txt")
    with open(lst, "w") as fh:
        for p in raw_paths:
            fh.write(os.path.abspath(p) + "\n")
    env = dict(os.environ, OV_HOME=OV_HOME, PYTHONDONTWRITEBYTECODE="1")
    r = run([OV_PYTHON, os.path.join(HERE, "ov_convert.py"), target_ref, base_ref, lst],
            capture_output=True, text=True, env=env)
    converted = {i for i, p in enumerate(raw_paths)
                 if os.path.exists(p[:-4] + "_c.wav") and os.path.getsize(p[:-4] + "_c.wav") > 1000}
    if converted:
        stage("Tone-shift", note=f"OpenVoice V2 tone conversion: {len(converted)}/{len(raw_paths)} segments converted toward source speaker")
    else:
        stage("Tone-shift", ok=False, note=f"OpenVoice converted 0 segments ({(r.stdout or '')[-200:]} {(r.stderr or '')[-200:]}) — plain Piper kept")
    return converted


def assemble_gentle(units, work, total):
    """Phase 4 fit for cloned units: atempo clamped to [0.85, 1.20]
    (Phase 3 applied up to 1.8x and hard-trimmed the overflow — the
    'crashed/broken' sound). Each fitted piece gets 8 ms fade-in and a
    30 ms fade-out at its end so a residual trim never hard-cuts.
    Returns (vocal_out_path, ratios_applied list)."""
    pieces = []
    cursor = 0.0
    applied = []
    for u in units:
        if u["start"] > cursor + 0.05:
            gap = u["start"] - cursor
            gp = os.path.join(work, f"gap_{u['index']}.wav")
            sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t {gap:.3f} '{gp}'")
            pieces.append(gp); cursor = u["start"]
        slot = max(0.3, u["end"] - u["start"])
        fitted = os.path.join(work, f"unit_{u['index']}.wav")
        d = dur(u["fit_src"])
        ratio = min(max(d / slot, FIT_LO), FIT_HI)
        applied.append((u["index"], d / slot, ratio))
        if d / slot > FIT_HI:
            print(f"  unit {u['index']}: still {d / slot:.2f}x after regen — "
                  f"applying {FIT_HI}x + fade-out trim (overflow {(d / FIT_HI - slot) * 1000:.0f} ms)", flush=True)
        fade_out_st = max(0.0, slot - 0.030)
        sh(f"ffmpeg -y -v error -i '{u['fit_src']}' -af "
           f"'{atempo_chain(ratio)},aresample={SR}:resampler=soxr,apad,atrim=0:{slot:.3f},"
           f"afade=t=in:st=0:d=0.008,afade=t=out:st={fade_out_st:.3f}:d=0.030' "
           f"-ac 1 -ar {SR} '{fitted}'")
        pieces.append(fitted); cursor = u["end"]
    if total > cursor + 0.05:
        gp = os.path.join(work, "gap_end.wav")
        sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t {total - cursor:.3f} '{gp}'")
        pieces.append(gp)
    concat_list = os.path.join(work, "concat_units.txt")
    with open(concat_list, "w") as fh:
        for pc in pieces:
            fh.write(f"file '{os.path.abspath(pc)}'\n")
    vocal_out = os.path.join(work, "dub_vocals.wav")
    sh(f"ffmpeg -y -v error -f concat -safe 0 -i '{concat_list}' -ac 1 -ar {SR} '{vocal_out}'")
    # Post-chain: soxr resample (already at SR), 60 Hz high-pass (rumble),
    # single-pass loudnorm on the assembled vocals.
    vocal_norm = os.path.join(work, "dub_vocals_norm.wav")
    sh(f"ffmpeg -y -v error -i '{vocal_out}' -af "
       f"'aresample={SR}:resampler=soxr,highpass=f=60,loudnorm=I=-16:TP=-1.5:LRA=11' "
       f"-ac 1 -ar {SR} '{vocal_norm}'")
    stage("Fit", note=f"gentle fit (atempo<= {FIT_HI}x) + fades + loudnorm post-chain; "
                      f"vocal track {dur(vocal_norm):.1f}s vs source {total:.1f}s")
    return vocal_norm, applied


def prepare_final_mix(mixed, work):
    """Phase 6.5: AAC true-peak headroom. Phase 6 measured the WAV mix
    clean (peak -0.45 dB, sample limiter fine) yet the AAC-encoded MP4
    overshot to +3.10 dBFS on sharp transients (explosion / outro
    sting) — encoder overshoot on a sample-peak-limited signal. Fix:
    run the final mix through loudnorm with a TRUE-PEAK ceiling
    (TP=-2.0) at the product loudness target (I=-16, matching the
    vocal post-chain) before encoding, and encode AAC at 192k.
    Returns the final-mix wav path."""
    final = os.path.join(work, "final_mix.wav")
    sh(f"ffmpeg -y -v error -i '{mixed}' -af "
       f"'aresample={SR}:resampler=soxr,loudnorm=I=-16:TP=-2.0:LRA=11' "
       f"-ac 1 -ar {SR} '{final}'")
    stage("FinalMix", note="loudnorm I=-16 TP=-2.0 true-peak ceiling applied before AAC encode")
    return final


# ---------------------------------------------------------------- per-lang dub
def dub_one(video, lang, outdir, prep, same_voice=False, src_lang="en", tone_shift=False, clone_ref=None,
            preset="original", burn_captions=False, diarize=False):
    cfg = LANGS[lang]
    t0 = time.time()
    work = os.path.join(outdir, f"work_{lang}")
    os.makedirs(work, exist_ok=True)
    base = os.path.splitext(os.path.basename(video))[0]
    total = prep["total"]
    segments = [dict(s) for s in prep["segments"]]
    print(f"\n=== DubVault: {base} -> {cfg['name']} ({lang}){' [same-voice]' if same_voice else ''} ===", flush=True)

    # Translate (per language — the only stage that must stay per-language
    # besides TTS itself)
    import argostranslate.translate as at
    langs_installed = at.get_installed_languages()
    from_lang = next((l for l in langs_installed if l.code == src_lang), None)
    to_lang = next((l for l in langs_installed if l.code == cfg["argos"]), None)
    if from_lang is None or to_lang is None:
        raise RuntimeError(f"Argos package en->{cfg['argos']} not installed. Run setup_languages.sh")
    translation = from_lang.get_translation(to_lang)
    for s in segments:
        s["dub"] = translation.translate(s["text"])
    # Phase 6.5 FIX 1 — digit normalisation: TTS (XTTS Hindi measured)
    # crashes on raw digit strings in target text. Convert digits to
    # number-words in the target language/script HERE, once, so the
    # TTS input, the SRT and the script all carry the spoken words.
    n_digits = 0
    for s in segments:
        s["dub"], n = normalize_digits(s["dub"], lang)
        n_digits += n
    if n_digits:
        stage("Digits", note=f"{n_digits} digit string(s) spelled out as {cfg['name']} number-words before TTS")
    elif any(ch.isdigit() for s in segments for ch in s["dub"]):
        stage("Digits", ok=False, note=f"digits present but no local number-word converter for {lang} — TTS gets raw digits")
    stage("Translate", note=f"Argos offline en->{cfg['argos']}: " + " | ".join(s["dub"][:40] for s in segments[:2]))

    # Voice generation -> seg_<i>_raw.wav per segment (Piper path) or
    # per sentence-unit (XTTS same-voice path, Phase 4)
    used_xtts = False
    units = None
    applied = None
    if same_voice:
        if lang in XTTS_LANGS and xtts_available():
            units = merge_units(segments)
            ref = build_clone_ref(prep, work, clone_ref)
            if diarize:
                units = apply_diarization(prep, units, work)
            used_xtts = xtts_generate(units, lang, ref, work)
        if not used_xtts:
            units = None
            stage("Same-voice", ok=False,
                  note=f"direct-clone route unavailable/failed for {lang} — plain Piper voice used; "
                       "this output is NOT same-voice and carries no same-voice suffix")
    if not used_xtts:
        voice = ensure_voice(cfg["piper_voice"])
        stage("Voice", note=f"Piper {cfg['piper_voice']}")
        for i, s in enumerate(segments):
            raw = os.path.join(work, f"seg_{i}_raw.wav")
            p = run([sys.executable, "-m", "piper", "-m", voice, "-f", raw],
                    input=s["dub"], capture_output=True, text=True)
            if p.returncode != 0 or not os.path.exists(raw):
                stage("Voice", ok=False, note=f"segment {i} TTS failed: {p.stderr[-200:]}")
                sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t 0.5 '{raw}'")

    raw_paths = [os.path.join(work, f"seg_{i}_raw.wav") for i in range(len(segments))]

    # Optional OpenVoice tone shift (Phase 3: DEMOTED — a tone converter
    # only recolours a different person's voice; it is NOT same-voice and
    # is only run when --tone-shift is explicitly requested).
    converted = set()
    if tone_shift and not used_xtts:
        converted = openvoice_convert(raw_paths, prep, work)

    if used_xtts:
        vocal_out, applied = assemble_gentle(units, work, total)

    # Fit + assemble timeline (Piper / tone-shift path, unchanged)
    pieces = []
    cursor = 0.0
    for i, s in enumerate(segments) if not used_xtts else []:
        slot = max(0.3, s["end"] - s["start"])
        if s["start"] > cursor + 0.05:
            gap = s["start"] - cursor
            gp = os.path.join(work, f"gap_{i}.wav")
            sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t {gap:.3f} '{gp}'")
            pieces.append(gp); cursor = s["start"]
        src_seg = raw_paths[i][:-4] + "_c.wav" if i in converted else raw_paths[i]
        fitted = os.path.join(work, f"seg_{i}.wav")
        if os.path.exists(src_seg):
            d = dur(src_seg)
            ratio = min(max(d / slot, 0.6), 1.8)
            sh(f"ffmpeg -y -v error -i '{src_seg}' -af '{atempo_chain(ratio)},apad,atrim=0:{slot:.3f}' -ac 1 -ar {SR} '{fitted}'")
        else:
            sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t {slot:.3f} '{fitted}'")
        pieces.append(fitted); cursor = s["end"]
    if not used_xtts:
        if total > cursor + 0.05:
            gp = os.path.join(work, "gap_end.wav")
            sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t {total - cursor:.3f} '{gp}'")
            pieces.append(gp)
        concat_list = os.path.join(work, "concat.txt")
        with open(concat_list, "w") as fh:
            for pc in pieces:
                fh.write(f"file '{os.path.abspath(pc)}'\n")
        vocal_out = os.path.join(work, "dub_vocals.wav")
        sh(f"ffmpeg -y -v error -f concat -safe 0 -i '{concat_list}' -ac 1 -ar {SR} '{vocal_out}'")
        stage("Fit", note=f"segments fitted to slots; vocal track {dur(vocal_out):.1f}s vs source {total:.1f}s")

    # Mix over preserved accompaniment. Phase 5 mix design (owner gate:
    # music + SFX + effects MUST be kept): accompaniment at UNITY gain,
    # amix normalize=0 on BOTH paths (Phase 1-3's default amix normalize
    # halved the music bed, -6 dB), vocals were loudnormed BEFORE the
    # mix (clone path), and the limiter is a pure safety at 0.95 with
    # level=false (no makeup gain, engages only on true overs).
    mixed = os.path.join(work, "dub_mix.wav")
    lim = ",alimiter=limit=0.95:level=false"
    if prep["music_wav"]:
        sh(f"ffmpeg -y -v error -i '{prep['music_wav']}' -i '{vocal_out}' -filter_complex '[0:a][1:a]amix=inputs=2:duration=first:weights=1 1:normalize=0{lim}' -ac 1 -ar {SR} '{mixed}'")
        stage("Mix", note="dubbed vocals over preserved accompaniment (music+SFX at unity, normalize=0)")
    else:
        sh(f"ffmpeg -y -v error -i '{prep['src_wav']}' -i '{vocal_out}' -filter_complex '[0:a]volume=0.18[bg];[bg][1:a]amix=inputs=2:duration=first:weights=1 1:normalize=0{lim}' -ac 1 -ar {SR} '{mixed}'")
        stage("Mix", ok=False, note="fallback mix: original audio ducked to 0.18 under dub (music NOT separated)")

    # Render (mux). Suffix honesty: _X only when direct cloning actually
    # generated the voice; _TS for the optional tone-shift; plain otherwise.
    suffix = "_X" if used_xtts else ("_TS" if converted else "")
    out_mp4 = os.path.join(outdir, f"{base}_{lang.upper()}{suffix}.mp4")
    # Phase 6.5: true-peak-limited final mix for the AAC encode.
    mixed = prepare_final_mix(mixed, work)
    if preset == "shorts":
        # Phase 5 export preset: 9:16 centre-crop render, 720x1280.
        sh(f"ffmpeg -y -v error -i '{video}' -i '{mixed}' -map 0:v -map 1:a "
           f"-vf 'crop=min(iw\\,ih*9/16):min(ih\\,iw*16/9),scale=720:1280' "
           f"-c:v libx264 -preset veryfast -crf 20 -c:a aac -b:a 192k -shortest '{out_mp4}'")
        stage("Render", note=f"{out_mp4} [preset shorts: 9:16 720x1280 re-encode]")
    else:
        # youtube/original: video stream COPIED untouched — every visual
        # editing effect in the source stays by construction.
        sh(f"ffmpeg -y -v error -i '{video}' -i '{mixed}' -map 0:v -map 1:a -c:v copy -c:a aac -b:a 192k -shortest '{out_mp4}'")
        stage("Render", note=f"{out_mp4} [preset {preset}: video stream copy]")

    # SRT in target language (per sentence unit on the clone path,
    # per Whisper segment otherwise)
    srt_path = os.path.join(outdir, f"{base}_{lang.upper()}{suffix}.srt")
    srt_items = units if used_xtts else segments
    with open(srt_path, "w", encoding="utf-8") as fh:
        for i, s in enumerate(srt_items, 1):
            fh.write(f"{i}\n{srt_time(s['start'])} --> {srt_time(s['end'])}\n{s['dub']}\n\n")
    stage("Captions", note=srt_path)

    # Phase 5: editable script (JSON + TSV) — the source for
    # --rerender-line. Items are the generation units actually used.
    script_path = os.path.join(outdir, f"{base}_{lang.upper()}{suffix}_script.json")
    fallback_units = [s["index"] for s in (units or []) if s.get("fallback")] if used_xtts else []
    if fallback_units:
        stage("Script", ok=False,
              note=f"per-unit Piper fallback units (NOT cloned): {fallback_units}")
    script = {"video": os.path.abspath(video), "lang": lang, "suffix": suffix,
              "mode": "xtts" if used_xtts else "piper", "outdir": os.path.abspath(outdir),
              "clone_ref": clone_ref, "src_lang": src_lang, "preset": preset,
              "fallback_units": fallback_units,
              "items": [{"index": i, "start": s["start"], "end": s["end"],
                         "text": s["text"], "dub": s["dub"],
                         "voice": (("piper_fallback" if s.get("fallback") else "xtts")
                                   if used_xtts else "piper")}
                        for i, s in enumerate(srt_items)]}
    json.dump(script, open(script_path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    with open(script_path[:-5] + ".tsv", "w", encoding="utf-8") as fh:
        fh.write("index\tstart\tend\tsource\tdub\n")
        for it in script["items"]:
            fh.write(f"{it['index']}\t{it['start']:.2f}\t{it['end']:.2f}\t{it['text']}\t{it['dub']}\n")
    stage("Script", note=script_path)

    # Phase 5: optional burned-in captions (separate _cap file, the
    # clean stream-copy master is kept untouched).
    if burn_captions:
        cap_mp4 = out_mp4[:-4] + "_cap.mp4"
        srt_esc = srt_path.replace("\\", "/").replace(":", "\\:").replace("'", "\\'")
        sh(f"ffmpeg -y -v error -i '{out_mp4}' -vf \"subtitles='{srt_esc}':force_style='FontName=DejaVu Sans,FontSize=20,Outline=2'\" "
           f"-c:v libx264 -preset veryfast -crf 20 -c:a copy '{cap_mp4}'")
        stage("BurnCaptions", note=cap_mp4)
    print(f"DONE {lang} in {time.time() - t0:.0f}s -> {out_mp4}", flush=True)
    return out_mp4


def rerender_line(script_path, line_idx, new_text=None):
    """Phase 5: regenerate ONE edited line of an existing job and rebuild
    its dub — no full re-run. The job's work dir (raw segments, stems via
    the shared prepare cache) is reused; only the edited unit/segment is
    re-generated, then fit/mix/render/SRT/script run again."""
    script = json.load(open(script_path, encoding="utf-8"))
    outdir = script["outdir"]
    video, lang = script["video"], script["lang"]
    items = script["items"]
    if not (0 <= line_idx < len(items)):
        raise RuntimeError(f"line {line_idx} out of range (0..{len(items) - 1})")
    if new_text is not None:
        print(f"EDIT line {line_idx}: '{items[line_idx]['dub']}' -> '{new_text}'", flush=True)
        items[line_idx]["dub"] = new_text
    # Phase 6.5: an edited line re-enters TTS — digit-normalise it too.
    items[line_idx]["dub"], _nd = normalize_digits(items[line_idx]["dub"], lang)
    if _nd:
        print(f"DIGITS line {line_idx}: {_nd} digit string(s) spelled out for {lang}", flush=True)
    base = os.path.splitext(os.path.basename(video))[0]
    work = os.path.join(outdir, f"work_{lang}")
    os.makedirs(work, exist_ok=True)
    prep = prepare_source(video, outdir, "base", True, script.get("src_lang", "en"), True)
    total = prep["total"]
    mode = script["mode"]
    if mode == "xtts":
        units = [dict(it) for it in items]
        target = units[line_idx]
        ref = build_clone_ref(prep, work, script.get("clone_ref"))
        if not xtts_generate([target], lang, ref, work):
            raise RuntimeError("XTTS regeneration of the edited line failed")
        for u in units:  # untouched units reuse their cleaned raws
            if u["index"] != line_idx:
                u["fit_src"] = os.path.join(work, f"seg_{u['index']}_fix.wav")
                if not os.path.exists(u["fit_src"]):
                    raise RuntimeError(f"missing cached raw for unit {u['index']} — full re-run needed")
        vocal_out, _ = assemble_gentle(units, work, total)
        srt_items = units
    else:
        cfg = LANGS[lang]
        voice = ensure_voice(cfg["piper_voice"])
        raw = os.path.join(work, f"seg_{line_idx}_raw.wav")
        p = run([sys.executable, "-m", "piper", "-m", voice, "-f", raw],
                input=items[line_idx]["dub"], capture_output=True, text=True)
        if p.returncode != 0:
            raise RuntimeError(f"Piper regeneration failed: {p.stderr[-200:]}")
        pieces, cursor = [], 0.0
        for it in items:
            i = it["index"]
            slot = max(0.3, it["end"] - it["start"])
            if it["start"] > cursor + 0.05:
                gp = os.path.join(work, f"gap_{i}.wav")
                sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t {it['start'] - cursor:.3f} '{gp}'")
                pieces.append(gp); cursor = it["start"]
            fitted = os.path.join(work, f"seg_{i}.wav")
            src_seg = os.path.join(work, f"seg_{i}_raw.wav")
            d = dur(src_seg)
            ratio = min(max(d / slot, 0.6), 1.8)
            sh(f"ffmpeg -y -v error -i '{src_seg}' -af '{atempo_chain(ratio)},apad,atrim=0:{slot:.3f}' -ac 1 -ar {SR} '{fitted}'")
            pieces.append(fitted); cursor = it["end"]
        if total > cursor + 0.05:
            gp = os.path.join(work, "gap_end.wav")
            sh(f"ffmpeg -y -v error -f lavfi -i anullsrc=r={SR}:cl=mono -t {total - cursor:.3f} '{gp}'")
            pieces.append(gp)
        concat_list = os.path.join(work, "concat.txt")
        with open(concat_list, "w") as fh:
            for pc in pieces:
                fh.write(f"file '{os.path.abspath(pc)}'\n")
        vocal_out = os.path.join(work, "dub_vocals.wav")
        sh(f"ffmpeg -y -v error -f concat -safe 0 -i '{concat_list}' -ac 1 -ar {SR} '{vocal_out}'")
        srt_items = items
    mixed = os.path.join(work, "dub_mix.wav")
    lim = ",alimiter=limit=0.95:level=false"
    if prep["music_wav"]:
        sh(f"ffmpeg -y -v error -i '{prep['music_wav']}' -i '{vocal_out}' -filter_complex '[0:a][1:a]amix=inputs=2:duration=first:weights=1 1:normalize=0{lim}' -ac 1 -ar {SR} '{mixed}'")
    else:
        sh(f"ffmpeg -y -v error -i '{prep['src_wav']}' -i '{vocal_out}' -filter_complex '[0:a]volume=0.18[bg];[bg][1:a]amix=inputs=2:duration=first:weights=1 1:normalize=0{lim}' -ac 1 -ar {SR} '{mixed}'")
    suffix = script["suffix"]
    out_mp4 = os.path.join(outdir, f"{base}_{lang.upper()}{suffix}.mp4")
    mixed = prepare_final_mix(mixed, work)  # Phase 6.5 true-peak ceiling
    sh(f"ffmpeg -y -v error -i '{video}' -i '{mixed}' -map 0:v -map 1:a -c:v copy -c:a aac -b:a 192k -shortest '{out_mp4}'")
    srt_path = os.path.join(outdir, f"{base}_{lang.upper()}{suffix}.srt")
    with open(srt_path, "w", encoding="utf-8") as fh:
        for i, s in enumerate(srt_items, 1):
            fh.write(f"{i}\n{srt_time(s['start'])} --> {srt_time(s['end'])}\n{s['dub']}\n\n")
    script["items"] = items
    json.dump(script, open(script_path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    stage("Rerender", note=f"line {line_idx} regenerated -> {out_mp4}")
    return out_mp4


def main():
    ap = argparse.ArgumentParser(description="DubVault — local video dubbing, no APIs")
    ap.add_argument("videos", nargs="*", help="one or more input videos (batch when >1)")
    ap.add_argument("--to", nargs="+", default=None, help="target language codes, e.g. --to ur hi")
    ap.add_argument("--from", dest="src", default="en")
    ap.add_argument("--out", default=os.path.join(ROOT, "output"))
    ap.add_argument("--whisper-model", default="base")
    ap.add_argument("--no-demucs", action="store_true")
    ap.add_argument("--same-voice", action="store_true",
                    help="direct cloning only: XTTS-v2 generates the dub in the source speaker's cloned voice (verified languages only)")
    ap.add_argument("--tone-shift", action="store_true",
                    help="optional OpenVoice tone shift of the Piper voice toward the source speaker — NOT same-voice (owner verdict, phase 3)")
    ap.add_argument("--no-cache", action="store_true", help="ignore the shared prepare cache")
    ap.add_argument("--clone-ref", default=None,
                    help="clean reference wav for XTTS cloning (Phase 4: prefer a clean speech track over the Demucs stem)")
    ap.add_argument("--preset", default="original", choices=["original", "youtube", "shorts"],
                    help="export preset: original/youtube = video stream copy; shorts = 9:16 720x1280 render")
    ap.add_argument("--burn-captions", action="store_true", help="also render a _cap.mp4 with the target-language SRT burned in")
    ap.add_argument("--diarize", action="store_true", help="per-speaker clone references via speaker-embedding clustering (prototype, phase 5)")
    ap.add_argument("--rerender", default=None, help="path to a *_script.json from a finished job (use with --line)")
    ap.add_argument("--line", type=int, default=None, help="line index to regenerate in --rerender mode")
    ap.add_argument("--text", default=None, help="replacement dub text for the --rerender line (else the script's edited text is used)")
    a = ap.parse_args()
    if a.rerender:
        if a.line is None:
            ap.error("--rerender needs --line N")
        out = rerender_line(a.rerender, a.line, a.text)
        print(f"RERENDER DONE -> {out}")
        return
    if not a.videos or not a.to:
        ap.error("videos and --to are required (or use --rerender)")
    os.makedirs(a.out, exist_ok=True)
    t_all = time.time()
    batch = len(a.videos) > 1
    all_results = {}
    for video in a.videos:
        vbase = os.path.splitext(os.path.basename(video))[0]
        vout = os.path.join(a.out, vbase) if batch else a.out
        os.makedirs(vout, exist_ok=True)
        prep = prepare_source(video, vout, a.whisper_model, not a.no_demucs, a.src, not a.no_cache)
        results = {}
        for lang in a.to:
            if lang not in LANGS:
                print(f"SKIP {lang}: not in languages.json"); continue
            try:
                results[lang] = dub_one(video, lang, vout, prep, a.same_voice, a.src, a.tone_shift,
                                        a.clone_ref, a.preset, a.burn_captions, a.diarize)
            except Exception as e:
                print(f"FAILED {lang}: {e}", flush=True)
                results[lang] = None
        all_results[vbase] = results
    print(f"\n=== DubVault summary (total {time.time() - t_all:.0f}s) ===")
    for vb, results in all_results.items():
        for k, v in results.items():
            print(f"{vb} {k}: {v or 'FAILED'}")
    if batch:
        sp = os.path.join(a.out, "batch_summary.json")
        json.dump({vb: {k: (os.path.basename(v) if v else None) for k, v in r.items()}
                   for vb, r in all_results.items()}, open(sp, "w"), indent=1)
        print(f"batch summary -> {sp}")
    sys.exit(0 if all(v for r in all_results.values() for v in r.values()) else 1)


if __name__ == "__main__":
    main()
