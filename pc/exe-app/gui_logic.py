#!/usr/bin/env python3
"""DubVault desktop app - pure-logic layer (stdlib only).

Everything in this module is GUI-free on purpose: it is unit-tested
headlessly (see TEST-REPORT Phase 8A) and shared by dubvault_gui.py.
The GUI never builds engine commands or parses logs itself.
"""
import json
import os
import socket
import sys

PORT = 8765


def candidate_roots():
    """Folders that might be the DubVault app root (the folder holding
    engine/, ui/, venv/). Covers: frozen exe at package root, frozen
    exe in a subfolder (DubVault\\DubVault.exe after unzipping the CI
    build), source run from exe-app/, and plain cwd."""
    roots = []
    if getattr(sys, "frozen", False):
        exe_dir = os.path.dirname(os.path.abspath(sys.executable))
        roots += [exe_dir, os.path.dirname(exe_dir)]
    here = os.path.dirname(os.path.abspath(__file__))
    roots += [here, os.path.dirname(here), os.getcwd()]
    seen, out = set(), []
    for r in roots:
        if r and r not in seen:
            seen.add(r)
            out.append(r)
    return out


def is_app_root(path):
    return (os.path.exists(os.path.join(path, "engine", "dubvault.py"))
            and os.path.exists(os.path.join(path, "ui", "app.py")))


def find_root():
    for r in candidate_roots():
        if is_app_root(r):
            return r
    return None


def venv_python(root):
    """Path to the main venv python (Windows layout first, then the
    Linux build-VM layout), or None if the engine is not installed."""
    for rel in (("venv", "Scripts", "python.exe"), ("venv", "bin", "python")):
        p = os.path.join(root, *rel)
        if os.path.exists(p):
            return p
    return None


def xtts_ready(root):
    return os.path.exists(os.path.join(root, "venv-xtts", ".xtts_ready"))


def engine_installed(root):
    return bool(root) and venv_python(root) is not None


def load_language_tiers(root):
    """[(code, name)] for the Proven and Available tiers, read from the
    engine's own languages.json so the GUI can never drift from it."""
    path = os.path.join(root, "engine", "languages.json")
    langs = json.load(open(path, encoding="utf-8"))
    proven, available = [], []
    for code, cfg in langs.items():
        if cfg.get("status") == "proven":
            proven.append((code, cfg["name"]))
        elif cfg.get("status") == "available":
            available.append((code, cfg["name"]))
    return proven, available


def build_engine_cmd(root, videos, langs, mode="clone", preset="original",
                     burn=False, diarize=False, clone_ref="", outdir=None):
    """The exact CLI the web UI runs (ui/app.py run_job), as an argv
    list for the venv python. Raises ValueError on empty inputs."""
    py = venv_python(root)
    if py is None:
        raise ValueError("engine not installed (venv missing) - run setup.bat")
    if not videos:
        raise ValueError("no videos selected")
    if not langs:
        raise ValueError("no languages selected")
    if outdir is None:
        outdir = os.path.join(root, "output", "gui-jobs")
    cmd = [py, os.path.join(root, "engine", "dubvault.py"),
           *videos, "--to", *langs, "--out", outdir]
    if mode == "clone":
        cmd.append("--same-voice")
    if preset != "original":
        cmd += ["--preset", preset]
    if burn:
        cmd.append("--burn-captions")
    if diarize:
        cmd.append("--diarize")
    if clone_ref:
        cmd += ["--clone-ref", clone_ref]
    return cmd


def build_server_cmd(root, host, port=PORT):
    py = venv_python(root)
    if py is None:
        raise ValueError("engine not installed (venv missing) - run setup.bat")
    return [py, os.path.join(root, "ui", "app.py"),
            "--host", host, "--port", str(port)]


def parse_stage(line):
    """Mirror of ui/app.py job_stages(): engine checklist lines look
    like '[ok] Name - note' / '[!] Name - note' (unicode marks).
    Returns (name, ok) or None."""
    line = line.strip()
    for mark, ok in (("[\u2713]", True), ("[!]", False)):
        if line.startswith(mark):
            name = line[len(mark):].strip().split(" \u2014 ")[0].strip()
            return (name, ok) if name else None
    return None


def lan_addresses():
    """Non-loopback IPv4 addresses of this machine (for Forge Link)."""
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except Exception:
        pass
    try:  # the outbound-interface address, the one the phone can reach
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    return sorted(ip for ip in ips if not ip.startswith("127."))


def result_files(outdir):
    out = []
    for dirpath, _, names in os.walk(outdir):
        for f in sorted(names):
            if f.endswith((".mp4", ".srt", "_script.json")):
                out.append(os.path.join(dirpath, f))
    return sorted(out)


def newest_script(outdir):
    scripts = [f for f in result_files(outdir) if f.endswith("_script.json")]
    if not scripts:
        return None
    return max(scripts, key=os.path.getmtime)


def smoke_test():
    """--smoke self-test for the built exe: imports + engine layout.
    Writes smoke_result.txt next to the exe (a windowed exe's stdout
    is not visible to CI) and returns a process exit code."""
    lines, ok = [], True
    try:
        import tkinter  # noqa: F401
        lines.append("tkinter import: OK")
    except Exception as e:
        lines.append(f"tkinter import: FAIL ({e})")
        ok = False
    try:
        import customtkinter  # noqa: F401
        lines.append("customtkinter import: OK")
    except Exception as e:
        lines.append(f"customtkinter import: FAIL ({e})")
        ok = False
    root = find_root()
    if root:
        lines.append(f"app root found: {root}")
        tiers = load_language_tiers(root)
        lines.append(f"languages.json: {len(tiers[0])} proven, {len(tiers[1])} available")
        lines.append("venv python: " + ("found" if venv_python(root) else "absent (warning only - setup.bat not run yet)"))
        lines.append(f"LAN addresses: {lan_addresses()}")
    else:
        lines.append("app root: NOT FOUND (engine/dubvault.py + ui/app.py not beside/above the exe)")
        ok = False
    lines.append("SMOKE OK" if ok else "SMOKE FAIL")
    try:
        base = (os.path.dirname(os.path.abspath(sys.executable))
                if getattr(sys, "frozen", False)
                else os.path.dirname(os.path.abspath(__file__)))
        with open(os.path.join(base, "smoke_result.txt"), "w") as fh:
            fh.write("\n".join(lines) + "\n")
    except Exception:
        pass
    print("\n".join(lines))
    return 0 if ok else 1
