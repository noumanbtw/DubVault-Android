#!/usr/bin/env python3
"""DubVault OpenVoice V2 tone-conversion worker.

Run with the OpenVoice spike venv python (OV_HOME points at the spike
install, used READ-ONLY — nothing in the WhatsApp bot project is modified;
run with PYTHONDONTWRITEBYTECODE=1 so no .pyc files are written there).

Usage:
    python3 ov_convert.py <target_ref.wav> <base_ref.wav> <slots_list.txt>

Design copied from the proven ~/workspace/whatsapp-bot/voice_convert.py
(2026-11-10, phone-confirmed): load ToneColorConverter once, extract the
target speaker embedding (original person) and base embedding (Piper
voice), convert every slot toward the target timbre with tau=0.3, writing
<slot>_c.wav next to each. NEVER use openvoice.se_extractor.get_se (its
silero VAD step blocks on a torch.hub trust prompt). This revision's
converter rejects the enable_watermark kwarg — set watermark_model=None
after construction. Prints CONVERTED <ok>/<total>.
"""
import os
import sys
import time

OV_HOME = os.environ.get("OV_HOME", os.path.expanduser("~/workspace/whatsapp-bot/tmp/ovspike"))
sys.path.insert(0, os.path.join(OV_HOME, "repo"))

import torch

torch.set_num_threads(3)


def main():
    if len(sys.argv) != 4:
        print("usage: ov_convert.py <target_ref.wav> <base_ref.wav> <slots_list.txt>", file=sys.stderr)
        sys.exit(2)
    target_ref, base_ref, list_path = sys.argv[1:4]
    from openvoice.api import ToneColorConverter

    conv = ToneColorConverter(os.path.join(OV_HOME, "ckpt_v2", "converter", "config.json"), device="cpu")
    conv.watermark_model = None
    conv.load_ckpt(os.path.join(OV_HOME, "ckpt_v2", "converter", "checkpoint.pth"))

    with open(list_path) as fh:
        slots = [ln.strip() for ln in fh if ln.strip()]
    if not slots:
        print("CONVERTED 0/0")
        return

    t0 = time.time()
    tgt_se = conv.extract_se([target_ref])
    src_se = conv.extract_se([base_ref])
    print(f"embeddings ready in {time.time() - t0:.1f}s", flush=True)

    ok = 0
    for slot in slots:
        out = slot[:-4] + "_c.wav" if slot.endswith(".wav") else slot + "_c.wav"
        try:
            conv.convert(audio_src_path=slot, src_se=src_se, tgt_se=tgt_se, output_path=out, tau=0.3)
            if os.path.exists(out) and os.path.getsize(out) > 1000:
                ok += 1
            else:
                print(f"slot failed (no output): {slot}", file=sys.stderr)
        except Exception as e:
            print(f"slot failed: {slot}: {str(e)[:160]}", file=sys.stderr)
    print(f"CONVERTED {ok}/{len(slots)}")


if __name__ == "__main__":
    main()
