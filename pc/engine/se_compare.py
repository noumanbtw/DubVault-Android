#!/usr/bin/env python3
"""Compare OpenVoice speaker embeddings: how close is a dub's voice to the
source speaker vs the plain Piper dub? Run with the OpenVoice spike venv
python (OV_HOME read-only, PYTHONDONTWRITEBYTECODE=1).
Usage: se_compare.py <target_ref.wav> <plain.wav> <converted.wav>
Prints cosine similarities (higher = closer timbre embedding)."""
import os, sys
OV_HOME = os.environ.get("OV_HOME", os.path.expanduser("~/workspace/whatsapp-bot/tmp/ovspike"))
sys.path.insert(0, os.path.join(OV_HOME, "repo"))
import torch
torch.set_num_threads(3)
from openvoice.api import ToneColorConverter
conv = ToneColorConverter(os.path.join(OV_HOME, "ckpt_v2", "converter", "config.json"), device="cpu")
conv.watermark_model = None
conv.load_ckpt(os.path.join(OV_HOME, "ckpt_v2", "converter", "checkpoint.pth"))
def emb(p):
    se = conv.extract_se([p])
    return se.flatten().float()
tgt, plain, convd = emb(sys.argv[1]), emb(sys.argv[2]), emb(sys.argv[3])
import torch.nn.functional as F
print(f"cos(source, plain Piper dub)   = {F.cosine_similarity(tgt, plain, dim=0).item():.4f}")
print(f"cos(source, same-voice dub)    = {F.cosine_similarity(tgt, convd, dim=0).item():.4f}")
print(f"cos(plain, same-voice)         = {F.cosine_similarity(plain, convd, dim=0).item():.4f}")
