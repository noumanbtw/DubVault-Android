# DubVault desktop app (exe-app/)

The professional Windows front-end for the proven DubVault engine.

- `dubvault_gui.py` - customtkinter GUI (dark, DubVault palette:
  bg #0f1115, cards #171a21, accent #4f7cff - the same palette as the
  web UI and the Android app). Credit line on the header:
  "Designed & Developed by M Nouman".
- `gui_logic.py` - stdlib-only logic layer (root finding, language
  tiers from engine/languages.json, engine/server command building,
  engine-log stage parsing, LAN address discovery, --smoke test).
  Kept GUI-free so it is unit-testable headlessly.
- `DubVault.spec` - PyInstaller onedir/windowed build.
- `requirements-gui.txt` - CI-only build pins.
- `build-exe.yml` - the GitHub Actions workflow. It must be placed at
  `.github/workflows/build-exe.yml` in the repo (owner pastes it -
  the Muse GitHub App cannot write workflow files).

## Why customtkinter (not PySide6)

PySide6 freezes to several hundred MB, its Qt plugin bundling is a
classic PyInstaller failure source, and it adds LGPL obligations.
customtkinter is pure Python over tkinter (which the python.org
Windows installer already ships), freezes small and reliably, and
its dark theme matches the DubVault palette natively. The GUI is a
front-end by design: dubbing runs through the proven engine CLI and
Forge Link is the proven web UI server - the exe adds no second,
untested execution path.

## How the exe finds the engine

At runtime the exe looks for the DubVault app root (a folder holding
engine/dubvault.py + ui/app.py) in: its own folder, its parent
folder, the exe-app parent (source runs), and the cwd. Installed
layout: unzip DubVault-PC-v1.zip, run setup.bat once, unzip the CI
DubVault-PC-exe.zip into the same folder, run DubVault/DubVault.exe.

## Smoke test

`DubVault.exe --smoke` checks tkinter + customtkinter imports, finds
the app root, reads languages.json, lists LAN addresses, writes
smoke_result.txt next to the exe and exits 0 (SMOKE OK) or 1.
CI runs it on the staged build before publishing the release.
