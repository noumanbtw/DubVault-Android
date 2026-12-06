#!/usr/bin/env python3
"""DubVault PC product UI v2 — stdlib only (no Flask).

Features (Phase 5):
  * DubVault branding + 'Designed & Developed by M Nouman'
  * Multi-file upload (batch queue — the engine processes videos
    sequentially into per-video folders with a batch summary)
  * Language checkboxes grouped by Proven / Available (engine/languages.json)
  * Mode select: Same-Voice clone (XTTS) / Plain (native Piper voices)
  * Export preset select (original / youtube / shorts 9:16), burn-in
    captions toggle, per-speaker (diarize, prototype) toggle
  * Job page: live stage checklist parsed from the engine log,
    auto-refresh while running, result downloads (MP4 + SRT + script)
  * --host 0.0.0.0 exposes the SAME UI on the LAN — the phone browser
    on the same Wi-Fi can drive the PC engine (Forge Link foundation
    for the Android phase).

Run:  venv/bin/python ui/app.py [--host 127.0.0.1] [--port 8765]
"""
import argparse
import cgi
import html
import json
import os
import subprocess
import sys
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ENGINE = os.path.join(ROOT, "engine", "dubvault.py")
LANGS = json.load(open(os.path.join(ROOT, "engine", "languages.json")))
JOBS = os.path.join(ROOT, "output", "ui-jobs")
os.makedirs(JOBS, exist_ok=True)
jobs = {}  # id -> {status, dir}

CSS = """body{font-family:system-ui;background:#0f1115;color:#e8eaf0;margin:2rem auto;max-width:820px;padding:0 1rem}
.card{background:#171a21;border:1px solid #262b36;border-radius:12px;padding:1.2rem;margin-bottom:1rem}
button{background:#4f7cff;color:#fff;border:0;padding:.6rem 1.4rem;border-radius:8px;cursor:pointer;font-size:1rem}
a{color:#8fb0ff} label{margin-right:1rem;display:inline-block;padding:.15rem 0}
h1{margin-bottom:.1rem} .sub{color:#9aa3b2;margin-top:.1rem}
fieldset{border:1px solid #262b36;border-radius:8px;margin:.7rem 0}
legend{color:#9aa3b2;padding:0 .4rem} pre{background:#0b0d10;padding:.8rem;border-radius:8px;overflow:auto;max-height:300px}
.stage{font-size:1.05rem;padding:.12rem 0} select{background:#0b0d10;color:#e8eaf0;border:1px solid #262b36;border-radius:6px;padding:.35rem}"""

PAGE = """<!doctype html><html><head><meta charset=utf-8><title>DubVault</title>
<style>{css}</style>{refresh}</head><body>
<h1>🎙️ DubVault</h1><p class=sub>Local AI video dubbing — same voice, every language. No APIs, no keys, nothing leaves this machine.<br><b>Designed &amp; Developed by M Nouman</b></p>
<div class=card><form method=post enctype=multipart/form-data action=/run>
<p><b>Videos</b> (pick one or more — batch queue):<br><input type=file name=video accept="video/*" multiple required></p>
<fieldset><legend>Proven languages (full dub tested)</legend>{proven}</fieldset>
<fieldset><legend>Available languages (components tested)</legend>{available}</fieldset>
<p><b>Mode:</b>
<label><input type=radio name=mode value=clone checked> Same-Voice clone (XTTS)</label>
<label><input type=radio name=mode value=plain> Plain (native voice per language)</label></p>
<p><b>Preset:</b> <select name=preset>
<option value=original>Original (video untouched)</option>
<option value=youtube>YouTube (video untouched)</option>
<option value=shorts>Shorts / Reels / TikTok (9:16)</option></select>
<label><input type=checkbox name=burn value=1> Burn captions into video</label>
<label><input type=checkbox name=diarize value=1> Multi-speaker clone (prototype)</label></p>
<p>Clean clone reference (optional, server path to a clean speech wav):<br>
<input type=text name=clone_ref size=60 placeholder="/path/to/clean_speech.wav"></p>
<p><button type=submit>Dub it</button></p></form></div>
{extra}</body></html>"""


def lang_checks(status):
    out = ""
    for code, cfg in LANGS.items():
        if code == "en" or cfg.get("status") != status:
            continue
        out += f"<label><input type=checkbox name=lang value={code}> {cfg['name']}</label>"
    return out or "<i>none</i>"


def run_job(jid, video_paths, langs, opts, jdir):
    jobs[jid]["status"] = "running"
    jobs[jid]["inputs"] = [os.path.basename(p) for p in video_paths]
    cmd = [sys.executable, ENGINE, *video_paths, "--to", *langs, "--out", jdir]
    if opts["mode"] == "clone":
        cmd.append("--same-voice")
    if opts["preset"] != "original":
        cmd += ["--preset", opts["preset"]]
    if opts["burn"]:
        cmd.append("--burn-captions")
    if opts["diarize"]:
        cmd.append("--diarize")
    if opts["clone_ref"]:
        cmd += ["--clone-ref", opts["clone_ref"]]
    with open(os.path.join(jdir, "log.txt"), "w") as log:
        p = subprocess.run(cmd, stdout=log, stderr=subprocess.STDOUT, text=True)
    jobs[jid]["status"] = "done" if p.returncode == 0 else "failed"
    if p.returncode != 0:
        jobs[jid]["error"] = f"engine exited with code {p.returncode}"


def job_files(jdir, exclude=()):
    out = []
    for dirpath, _, names in os.walk(jdir):
        for f in sorted(names):
            if f.endswith((".mp4", ".srt", "_script.json")):
                rel = os.path.relpath(os.path.join(dirpath, f), jdir)
                if rel not in exclude:
                    out.append(rel)
    return sorted(out)


def job_stages(log_text):
    stages, seen = [], set()
    for line in log_text.splitlines():
        line = line.strip()
        if line.startswith("[✓]") or line.startswith("[!]"):
            name = line[3:].strip().split(" — ")[0]
            if name and name not in seen:
                seen.add(name)
                stages.append({"name": name, "ok": line.startswith("[✓]")})
    return stages


def stage_checklist(log_text):
    stages = []
    for line in log_text.splitlines():
        line = line.strip()
        if line.startswith("[✓]") or line.startswith("[!]"):
            name = line[3:].strip().split(" — ")[0]
            if name and (not stages or stages[-1][0] != name):
                stages.append((name, line.startswith("[✓]")))
    if not stages:
        return ""
    out = "<div class=card><h3>Stages</h3>"
    for name, ok in stages:
        out += f"<div class=stage>{'✅' if ok else '⚠️'} {html.escape(name)}</div>"
    return out + "</div>"


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _page(self, extra="", refresh=""):
        return PAGE.format(css=CSS, refresh=refresh, proven=lang_checks("proven"),
                           available=lang_checks("available"), extra=extra)

    def _json(self, obj, code=200):
        data = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers(); self.wfile.write(data)

    def do_GET(self):
        if self.path == "/api/ping":
            self._json({"app": "DubVault", "ok": True,
                        "credit": "Designed & Developed by M Nouman"})
        elif self.path.startswith("/api/jobs/"):
            jid = self.path.split("/")[3].split("?")[0]
            j = jobs.get(jid)
            if not j:
                self._json({"error": "unknown job"}, 404); return
            log = ""
            lp = os.path.join(j["dir"], "log.txt")
            if os.path.exists(lp):
                log = open(lp).read()
            resp = {"job_id": jid, "status": j["status"],
                    "stages": job_stages(log),
                    "files": [{"path": rel,
                               "url": f"/file/{jid}/{rel}",
                               "size": os.path.getsize(os.path.join(j["dir"], rel))}
                              for rel in job_files(j["dir"], exclude=set(j.get("inputs", [])))]}
            if j["status"] == "failed":
                resp["error"] = j.get("error", "job failed")
                resp["log_tail"] = log[-1500:]
            self._json(resp)
        elif self.path == "/":
            self._send(self._page())
        elif self.path.startswith("/job/"):
            jid = self.path.split("/")[2].split("?")[0]
            j = jobs.get(jid)
            if not j:
                self._send("unknown job", 404); return
            log = ""
            lp = os.path.join(j["dir"], "log.txt")
            if os.path.exists(lp):
                log = open(lp).read()
            files = ""
            for dirpath, _, names in os.walk(j["dir"]):
                for f in sorted(names):
                    if f.endswith((".mp4", ".srt", "_script.json")):
                        rel = os.path.relpath(os.path.join(dirpath, f), j["dir"])
                        files += f"<p><a href='/file/{jid}/{rel}'>⬇️ {html.escape(rel)}</a></p>"
            refresh = "<meta http-equiv=refresh content=5>" if j["status"] in ("queued", "running") else ""
            extra = (f"<div class=card><h3>Job {jid}: {j['status']}</h3>{files}</div>"
                     + stage_checklist(log)
                     + f"<div class=card><h3>Log</h3><pre>{html.escape(log[-6000:])}</pre></div>")
            self._send(self._page(extra=extra, refresh=refresh))
        elif self.path.startswith("/file/"):
            parts = self.path.split("/", 3)
            jid, rel = parts[2], parts[3]
            fp = os.path.normpath(os.path.join(JOBS, jid, rel))
            if not fp.startswith(os.path.join(JOBS, jid)) or not os.path.exists(fp):
                self._send("not found", 404); return
            data = open(fp, "rb").read()
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Disposition", f"attachment; filename={os.path.basename(fp)}")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers(); self.wfile.write(data)
        else:
            self._send("not found", 404)

    def do_POST(self):
        if self.path not in ("/run", "/api/jobs"):
            self._send("not found", 404); return
        api = self.path == "/api/jobs"
        form = cgi.FieldStorage(fp=self.rfile, headers=self.headers,
                                environ={"REQUEST_METHOD": "POST",
                                         "CONTENT_TYPE": self.headers.get("Content-Type")})
        langs = form.getlist("lang") or ["es"]
        items = form["video"]
        if not isinstance(items, list):
            items = [items]
        jid = uuid.uuid4().hex[:8]
        jdir = os.path.join(JOBS, jid); os.makedirs(jdir)
        paths = []
        for item in items:
            if not getattr(item, "filename", None):
                continue
            vp = os.path.join(jdir, os.path.basename(item.filename))
            with open(vp, "wb") as fh:
                fh.write(item.file.read())
            paths.append(vp)
        if not paths:
            if api:
                self._json({"error": "no video uploaded"}, 400)
            else:
                self._send("no video uploaded", 400)
            return
        opts = {"mode": form.getfirst("mode", "clone"),
                "preset": form.getfirst("preset", "original"),
                "burn": bool(form.getfirst("burn")),
                "diarize": bool(form.getfirst("diarize")),
                "clone_ref": form.getfirst("clone_ref", "").strip()}
        jobs[jid] = {"status": "queued", "dir": jdir}
        threading.Thread(target=run_job, args=(jid, paths, langs, opts, jdir), daemon=True).start()
        if api:
            self._json({"job_id": jid, "status": "queued",
                        "job_url": f"/api/jobs/{jid}"}, 201)
        else:
            self.send_response(303); self.send_header("Location", f"/job/{jid}"); self.end_headers()

    def _send(self, body, code=200):
        data = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers(); self.wfile.write(data)


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description="DubVault UI v2")
    ap.add_argument("--host", default="127.0.0.1",
                    help="127.0.0.1 = this PC only; 0.0.0.0 = reachable from phone on same Wi-Fi (Forge Link)")
    ap.add_argument("--port", type=int, default=int(os.environ.get("DUBVAULT_PORT", "8765")))
    a = ap.parse_args()
    print(f"DubVault UI v2 on http://{a.host}:{a.port}  (Designed & Developed by M Nouman)")
    ThreadingHTTPServer((a.host, a.port), H).serve_forever()
