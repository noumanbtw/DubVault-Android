#!/usr/bin/env python3
"""DubVault Phase 5 — segment-level speaker diarization prototype.

Run with the OpenVoice spike venv python (OV_HOME read-only):
    OV venv python engine/diarize.py <vocals.wav> <segments.json> <out.json>

Method: slice the vocal stem per Whisper segment (padded to >=1.5 s),
extract an OpenVoice speaker embedding per slice, then greedy cosine
clustering (assign to a cluster if cos >= THRESH to its centroid, else
start a new cluster). Output: [{"index": i, "speaker": k}, ...] plus a
printed pairwise-centroid cosine matrix for honesty checks.
This is a PROTOTYPE: it ships in the engine only behind --diarize and
only when it actually finds >1 cluster.
"""
import json
import os
import subprocess
import sys
import tempfile

OV_HOME = os.environ.get("OV_HOME", os.path.expanduser("~/workspace/whatsapp-bot/tmp/ovspike"))
sys.path.insert(0, os.path.join(OV_HOME, "repo"))
import torch  # noqa: E402
import torch.nn.functional as F  # noqa: E402

torch.set_num_threads(3)
from openvoice.api import ToneColorConverter  # noqa: E402

THRESH = 0.60


def main():
    voc_p, seg_p, out_p = sys.argv[1], sys.argv[2], sys.argv[3]
    segs = json.load(open(seg_p))
    if isinstance(segs, dict):
        segs = segs["segments"]
    conv = ToneColorConverter(os.path.join(OV_HOME, "ckpt_v2", "converter", "config.json"), device="cpu")
    conv.watermark_model = None
    conv.load_ckpt(os.path.join(OV_HOME, "ckpt_v2", "converter", "checkpoint.pth"))
    tmp = tempfile.mkdtemp(prefix="diar_")
    embs = []
    for i, s in enumerate(segs):
        dur = s["end"] - s["start"]
        a = max(0.0, s["start"] - max(0.0, (1.5 - dur) / 2))
        sl = os.path.join(tmp, f"slice_{i}.wav")
        subprocess.run(["ffmpeg", "-y", "-v", "error", "-ss", f"{a:.2f}", "-t", "2.5",
                        "-i", voc_p, "-ac", "1", "-ar", "22050", sl], check=True)
        embs.append(conv.extract_se([sl]).flatten().float())
    clusters = []  # list of (centroid, [indices])
    assign = []
    for i, e in enumerate(embs):
        best, best_cos = -1, -2.0
        for k, (cent, _) in enumerate(clusters):
            c = F.cosine_similarity(e, cent, dim=0).item()
            if c > best_cos:
                best, best_cos = k, c
        if best >= 0 and best_cos >= THRESH:
            cent, members = clusters[best]
            members.append(i)
            clusters[best] = (F.normalize(cent * (len(members) - 1) + e, dim=0), members)
            assign.append(best)
        else:
            clusters.append((F.normalize(e, dim=0), [i]))
            assign.append(len(clusters) - 1)
    cents = [c for c, _ in clusters]
    print(f"DIARIZE segments={len(segs)} speakers={len(clusters)} sizes={[len(m) for _, m in clusters]}")
    for a in range(len(cents)):
        for b in range(a + 1, len(cents)):
            print(f"  cos(centroid{a}, centroid{b}) = {F.cosine_similarity(cents[a], cents[b], dim=0).item():.4f}")
    json.dump([{"index": i, "speaker": assign[i]} for i in range(len(segs))],
              open(out_p, "w"))
    print(f"DIARIZE_OUT {out_p}")


if __name__ == "__main__":
    main()
