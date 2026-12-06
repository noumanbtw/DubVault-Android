#!/usr/bin/env python3
"""DubVault desktop app (Windows .exe) - customtkinter front-end for
the proven DubVault engine.

Design notes:
  * The GUI contains NO dubbing logic. Jobs run the exact engine CLI
    the web UI runs (engine/dubvault.py via the main venv python),
    and Forge Link is the exact web UI server (ui/app.py) the Android
    app already talks to - one proven execution path, two faces.
  * All command building / log parsing / network helpers live in
    gui_logic.py (stdlib only, headlessly tested).
  * Run `DubVault.exe --smoke` for the CI self-test (imports + engine
    layout check, writes smoke_result.txt, exit code 0/1).
"""
import json
import os
import queue
import subprocess
import sys
import threading
import uuid
from tkinter import filedialog

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gui_logic as gl

import customtkinter as ctk

BG = "#0f1115"
CARD = "#171a21"
BORDER = "#262b36"
ACCENT = "#4f7cff"
TEXT = "#e8eaf0"
MUTED = "#9aa3b2"
OKC = "#3fb96f"
WARC = "#e0a63f"

ctk.set_appearance_mode("dark")
ctk.set_default_color_theme("blue")


class DubVaultApp(ctk.CTk):
    def __init__(self):
        super().__init__()
        self.title("DubVault")
        self.geometry("1060x760")
        self.minsize(940, 680)
        self.configure(fg_color=BG)

        self.root_dir = gl.find_root()
        self.videos = []
        self.lang_vars = {}
        self.job_proc = None
        self.server_proc = None
        self.out_queue = queue.Queue()
        self.stage_labels = {}
        self.last_outdir = None

        self._build_ui()
        self._refresh_status()
        self.after(120, self._drain_queue)
        self.protocol("WM_DELETE_WINDOW", self._on_close)

    # ---------------------------------------------------------------- UI
    def _card(self, parent, **kw):
        return ctk.CTkFrame(parent, fg_color=CARD, border_color=BORDER,
                            border_width=1, corner_radius=12, **kw)

    def _build_ui(self):
        head = ctk.CTkFrame(self, fg_color="transparent")
        head.pack(fill="x", padx=16, pady=(14, 4))
        ctk.CTkLabel(head, text="DubVault", font=ctk.CTkFont(size=26, weight="bold"),
                     text_color=TEXT).pack(anchor="w")
        ctk.CTkLabel(head, text="Local AI video dubbing - same voice, every language. "
                                "No APIs, no keys, nothing leaves this machine.",
                     text_color=MUTED).pack(anchor="w")
        ctk.CTkLabel(head, text="Designed & Developed by M Nouman",
                     font=ctk.CTkFont(weight="bold"), text_color=TEXT).pack(anchor="w")
        self.status_label = ctk.CTkLabel(head, text="", text_color=WARC)
        self.status_label.pack(anchor="w", pady=(2, 0))

        body = ctk.CTkFrame(self, fg_color="transparent")
        body.pack(fill="both", expand=True, padx=16, pady=8)
        left = ctk.CTkFrame(body, fg_color="transparent")
        left.pack(side="left", fill="both", expand=True, padx=(0, 8))
        right = ctk.CTkFrame(body, fg_color="transparent")
        right.pack(side="right", fill="both", expand=True, padx=(8, 0))

        # ---- videos (left)
        vcard = self._card(left)
        vcard.pack(fill="x", pady=(0, 10))
        ctk.CTkLabel(vcard, text="Videos (batch queue)", font=ctk.CTkFont(weight="bold"),
                     text_color=TEXT).pack(anchor="w", padx=12, pady=(10, 2))
        btns = ctk.CTkFrame(vcard, fg_color="transparent")
        btns.pack(fill="x", padx=12)
        ctk.CTkButton(btns, text="Add videos...", fg_color=ACCENT,
                      command=self._add_videos).pack(side="left")
        ctk.CTkButton(btns, text="Clear", fg_color="#2a2f3a",
                      command=self._clear_videos).pack(side="left", padx=8)
        self.video_list = ctk.CTkScrollableFrame(vcard, height=110, fg_color="#0b0d10")
        self.video_list.pack(fill="x", padx=12, pady=10)
        self._render_video_list()

        # ---- languages (left)
        lcard = self._card(left)
        lcard.pack(fill="x", pady=(0, 10))
        ctk.CTkLabel(lcard, text="Languages", font=ctk.CTkFont(weight="bold"),
                     text_color=TEXT).pack(anchor="w", padx=12, pady=(10, 2))
        if self.root_dir:
            proven, available = gl.load_language_tiers(self.root_dir)
        else:
            proven, available = [], []
        for title, tier in (("Proven (full dub tested)", proven),
                            ("Available (components tested)", available)):
            ctk.CTkLabel(lcard, text=title, text_color=MUTED).pack(anchor="w", padx=12, pady=(6, 0))
            grid = ctk.CTkFrame(lcard, fg_color="transparent")
            grid.pack(fill="x", padx=12, pady=(2, 8))
            for i, (code, name) in enumerate(tier):
                var = ctk.BooleanVar(value=(code == "es"))
                self.lang_vars[code] = var
                ctk.CTkCheckBox(grid, text=f"{name} ({code})", variable=var,
                                text_color=TEXT).grid(row=i // 3, column=i % 3,
                                                      sticky="w", padx=4, pady=2)
        ctk.CTkLabel(lcard, text="Urdu: plain voice only - XTTS has no Urdu "
                                 "(honest tiering, same as the engine).",
                     text_color=MUTED, wraplength=430).pack(anchor="w", padx=12, pady=(0, 10))

        # ---- options (left)
        ocard = self._card(left)
        ocard.pack(fill="x")
        ctk.CTkLabel(ocard, text="Options", font=ctk.CTkFont(weight="bold"),
                     text_color=TEXT).pack(anchor="w", padx=12, pady=(10, 2))
        self.mode_var = ctk.StringVar(value="clone")
        mrow = ctk.CTkFrame(ocard, fg_color="transparent")
        mrow.pack(fill="x", padx=12)
        ctk.CTkRadioButton(mrow, text="Same-Voice clone (XTTS)", variable=self.mode_var,
                           value="clone", text_color=TEXT).pack(side="left")
        ctk.CTkRadioButton(mrow, text="Plain (native voices)", variable=self.mode_var,
                           value="plain", text_color=TEXT).pack(side="left", padx=12)
        prow = ctk.CTkFrame(ocard, fg_color="transparent")
        prow.pack(fill="x", padx=12, pady=6)
        ctk.CTkLabel(prow, text="Preset:", text_color=TEXT).pack(side="left")
        self.preset_var = ctk.StringVar(value="original")
        ctk.CTkComboBox(prow, values=["original", "youtube", "shorts"],
                        variable=self.preset_var, width=130).pack(side="left", padx=8)
        self.burn_var = ctk.BooleanVar(value=False)
        self.diar_var = ctk.BooleanVar(value=False)
        ctk.CTkCheckBox(prow, text="Burn captions", variable=self.burn_var,
                        text_color=TEXT).pack(side="left", padx=6)
        ctk.CTkCheckBox(prow, text="Multi-speaker (prototype)", variable=self.diar_var,
                        text_color=TEXT).pack(side="left", padx=6)
        crow = ctk.CTkFrame(ocard, fg_color="transparent")
        crow.pack(fill="x", padx=12, pady=(0, 10))
        ctk.CTkLabel(crow, text="Clean clone reference (optional wav):",
                     text_color=MUTED).pack(anchor="w")
        self.clone_ref_var = ctk.StringVar(value="")
        ctk.CTkEntry(crow, textvariable=self.clone_ref_var, width=330).pack(side="left")
        ctk.CTkButton(crow, text="Browse", width=70, fg_color="#2a2f3a",
                      command=self._pick_clone_ref).pack(side="left", padx=6)

        # ---- run + stages (right)
        rcard = self._card(right)
        rcard.pack(fill="x", pady=(0, 10))
        self.run_btn = ctk.CTkButton(rcard, text="Dub it", fg_color=ACCENT,
                                     font=ctk.CTkFont(size=16, weight="bold"),
                                     command=self._run_job)
        self.run_btn.pack(fill="x", padx=12, pady=12)
        self.stage_frame = ctk.CTkScrollableFrame(rcard, height=150, fg_color="#0b0d10")
        self.stage_frame.pack(fill="x", padx=12, pady=(0, 6))
        orow = ctk.CTkFrame(rcard, fg_color="transparent")
        orow.pack(fill="x", padx=12, pady=(0, 12))
        ctk.CTkButton(orow, text="Open output folder", fg_color="#2a2f3a",
                      command=self._open_output).pack(side="left")
        ctk.CTkButton(orow, text="View last script", fg_color="#2a2f3a",
                      command=self._view_script).pack(side="left", padx=8)
        self.log_box = ctk.CTkTextbox(rcard, height=120, fg_color="#0b0d10",
                                      text_color=MUTED)
        self.log_box.pack(fill="x", padx=12, pady=(0, 12))

        # ---- Forge Link (right)
        fcard = self._card(right)
        fcard.pack(fill="x")
        ctk.CTkLabel(fcard, text="Forge Link - Android app connection",
                     font=ctk.CTkFont(weight="bold"), text_color=TEXT).pack(
                         anchor="w", padx=12, pady=(10, 2))
        ctk.CTkLabel(fcard, text="Starts the DubVault server on your Wi-Fi "
                                 "(0.0.0.0:8765) - the same server the phone "
                                 "app sends videos to.", text_color=MUTED,
                     wraplength=430).pack(anchor="w", padx=12)
        self.forge_btn = ctk.CTkButton(fcard, text="Start Forge Link", fg_color=ACCENT,
                                       command=self._toggle_forge)
        self.forge_btn.pack(fill="x", padx=12, pady=8)
        self.forge_addrs = ctk.CTkLabel(fcard, text="", text_color=TEXT,
                                        justify="left")
        self.forge_addrs.pack(anchor="w", padx=12, pady=(0, 10))
        self._show_forge_addrs()

    # ---------------------------------------------------------------- misc
    def _refresh_status(self):
        if not self.root_dir:
            self.status_label.configure(
                text="Engine files not found next to the app - keep DubVault.exe "
                     "in the DubVault folder (see INSTALL.txt).")
        elif not gl.engine_installed(self.root_dir):
            self.status_label.configure(
                text="Engine not installed yet - run setup.bat once, then restart the app.")
        elif not gl.xtts_ready(self.root_dir):
            self.status_label.configure(
                text="Engine installed. Same-voice not marked ready "
                     "(run setup.bat to finish the XTTS step).")
        else:
            self.status_label.configure(text="Engine ready.", text_color=OKC)

    def _show_forge_addrs(self):
        addrs = gl.lan_addresses()
        if addrs:
            txt = "\n".join(f"Type in the Android app:  {ip}:{gl.PORT}" for ip in addrs)
        else:
            txt = "No LAN address found - connect this PC to Wi-Fi first."
        self.forge_addrs.configure(text=txt)

    def _render_video_list(self):
        for w in self.video_list.winfo_children():
            w.destroy()
        if not self.videos:
            ctk.CTkLabel(self.video_list, text="(no videos yet)",
                         text_color=MUTED).pack(anchor="w")
        for v in self.videos:
            ctk.CTkLabel(self.video_list, text=os.path.basename(v),
                         text_color=TEXT).pack(anchor="w")

    def _add_videos(self):
        paths = filedialog.askopenfilenames(
            title="Pick one or more videos",
            filetypes=[("Videos", "*.mp4 *.mkv *.mov *.webm *.avi"), ("All files", "*.*")])
        for p in paths:
            if p not in self.videos:
                self.videos.append(p)
        self._render_video_list()

    def _clear_videos(self):
        self.videos = []
        self._render_video_list()

    def _pick_clone_ref(self):
        p = filedialog.askopenfilename(title="Clean speech reference (wav)",
                                       filetypes=[("WAV", "*.wav"), ("All files", "*.*")])
        if p:
            self.clone_ref_var.set(p)

    def _open_output(self):
        target = self.last_outdir or (os.path.join(self.root_dir, "output")
                                      if self.root_dir else None)
        if target and os.path.exists(target):
            if hasattr(os, "startfile"):
                os.startfile(target)  # Windows
            else:
                subprocess.Popen(["xdg-open", target])

    def _view_script(self):
        base = self.last_outdir or (os.path.join(self.root_dir, "output")
                                    if self.root_dir else "")
        path = gl.newest_script(base) if base else None
        win = ctk.CTkToplevel(self)
        win.title("DubVault - job script")
        win.geometry("720x520")
        box = ctk.CTkTextbox(win, fg_color="#0b0d10", text_color=TEXT)
        box.pack(fill="both", expand=True, padx=10, pady=10)
        if not path:
            box.insert("1.0", "No job script found yet - run a dub first.")
            return
        data = json.load(open(path, encoding="utf-8"))
        lines = [f"{path}", f"mode: {data.get('mode')}   lang: {data.get('lang')}   "
                 f"suffix: {data.get('suffix')}",
                 f"fallback units (not cloned): {data.get('fallback_units')}", ""]
        for it in data.get("items", []):
            lines.append(f"[{it['index']}] {it['start']:.2f}-{it['end']:.2f}s  "
                         f"voice={it.get('voice')}")
            lines.append(f"    src: {it['text']}")
            lines.append(f"    dub: {it['dub']}")
        box.insert("1.0", "\n".join(lines))

    # ---------------------------------------------------------------- job
    def _run_job(self):
        if self.job_proc:
            return
        langs = [c for c, v in self.lang_vars.items() if v.get()]
        try:
            outdir = os.path.join(self.root_dir, "output", "gui-jobs",
                                  uuid.uuid4().hex[:8])
            cmd = gl.build_engine_cmd(
                self.root_dir, list(self.videos), langs,
                mode=self.mode_var.get(), preset=self.preset_var.get(),
                burn=self.burn_var.get(), diarize=self.diar_var.get(),
                clone_ref=self.clone_ref_var.get().strip(), outdir=outdir)
        except Exception as e:
            self._log(f"Cannot start: {e}")
            return
        os.makedirs(outdir, exist_ok=True)
        self.last_outdir = outdir
        for w in self.stage_frame.winfo_children():
            w.destroy()
        self.stage_labels = {}
        self.run_btn.configure(state="disabled", text="Dubbing...")
        self._log("Job started -> " + outdir)

        def worker():
            self.job_proc = subprocess.Popen(
                cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                text=True, encoding="utf-8", errors="replace")
            for line in self.job_proc.stdout:
                self.out_queue.put(("line", line.rstrip()))
            rc = self.job_proc.wait()
            self.job_proc = None
            self.out_queue.put(("done", rc))

        threading.Thread(target=worker, daemon=True).start()

    def _drain_queue(self):
        try:
            while True:
                kind, payload = self.out_queue.get_nowait()
                if kind == "line":
                    self._log(payload)
                    st = gl.parse_stage(payload)
                    if st:
                        self._set_stage(*st)
                elif kind == "done":
                    self.run_btn.configure(state="normal", text="Dub it")
                    files = gl.result_files(self.last_outdir or "")
                    self._log(f"Job finished (exit {payload}). "
                              f"{len(files)} result file(s) in the output folder.")
        except queue.Empty:
            pass
        self.after(120, self._drain_queue)

    def _set_stage(self, name, ok):
        if name in self.stage_labels:
            lbl = self.stage_labels[name]
        else:
            lbl = ctk.CTkLabel(self.stage_frame, text="", text_color=TEXT)
            lbl.pack(anchor="w")
            self.stage_labels[name] = lbl
        lbl.configure(text=("OK  " if ok else "!   ") + name,
                      text_color=OKC if ok else WARC)

    def _log(self, line):
        self.log_box.insert("end", line + "\n")
        self.log_box.see("end")

    # ---------------------------------------------------------------- forge
    def _toggle_forge(self):
        if self.server_proc:
            self.server_proc.terminate()
            self.server_proc = None
            self.forge_btn.configure(text="Start Forge Link", fg_color=ACCENT)
            return
        try:
            cmd = gl.build_server_cmd(self.root_dir, "0.0.0.0")
        except Exception as e:
            self._log(f"Forge Link: {e}")
            return
        self.server_proc = subprocess.Popen(
            cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.forge_btn.configure(text="Stop Forge Link", fg_color="#8a3030")
        self._show_forge_addrs()
        self._log(f"Forge Link server started on 0.0.0.0:{gl.PORT}")

    def _on_close(self):
        for proc in (self.job_proc, self.server_proc):
            if proc:
                try:
                    proc.terminate()
                except Exception:
                    pass
        self.destroy()


if __name__ == "__main__":
    if "--smoke" in sys.argv:
        sys.exit(gl.smoke_test())
    DubVaultApp().mainloop()
