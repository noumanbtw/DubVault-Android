# DubVault for Android

The phone front-end for **DubVault**, the fully local AI video dubbing
tool (PC engine lives in the DubVault project — no cloud, no API keys,
no Gemini anywhere).

**Designed & Developed by M Nouman**

## What the app does (v0.1.0)

- **Same-Voice mode (Forge Link)** — the main mode. Pick a video on the
  phone → it uploads over your Wi-Fi to the DubVault PC app
  (`ui/app.py --host 0.0.0.0`) → choose language(s) and Same-Voice
  clone or Plain → the PC dubs it (XTTS voice clone, background music
  and SFX preserved) → watch the stage checklist live on the phone →
  download the finished MP4 back into `Downloads/DubVault` and open it.
- **Quick Mode (on-device)** — honestly **not in this build**. The card
  is shown disabled ("coming in the next build"); nothing is faked.
  The on-device sherpa-onnx pipeline ships only when it is proven.

## Languages (same honest labels as the PC engine)

- Proven, same-voice clone tested end-to-end: Spanish, Hindi, Turkish,
  French, Arabic.
- Urdu: plain native voice only — there is no proven local Urdu
  same-voice clone yet, and the app says so.
- Clone components tested: German, Italian, Portuguese, Russian,
  Korean, Chinese, Polish, Dutch, Czech, Hungarian.
- Japanese is translation-only on the PC today, so it is not offered.

## Build

GitHub Actions (`.github/workflows/build-apk.yml`) runs
`gradle assembleRelease` and attaches the **unsigned** APK to a build
release. The delivered APK is that file, zipaligned and signed locally
with the one stable DubVault release keystore (kept outside this repo,
never committed, never rotated) — so every future build installs over
the previous one with no uninstall.

## Phone test = the verdict

There is no emulator proof for this app. Install the signed APK on the
phone, run the PC app with `--host 0.0.0.0`, connect, and dub a short
clip end-to-end — that run is the real verification.
