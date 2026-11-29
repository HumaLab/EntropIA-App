#!/usr/bin/env python3
"""AGN1915 NEVER-trained test (T16 extra evidence).

Scores current vs retrained model quads vs the hand-verified GT
(14 corner photos; Foto00076 is orientation-only and excluded here).
Reports per-photo IoU / content-loss / confidence for both models.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO))
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")

import run_neural as RN
from score import poly_metrics

ROOT = Path("/tmp/entropia-ml/agn1915_eval")
OLD = Path("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")


def quads(onnx: Path) -> dict:
    import onnxruntime as ort
    from PIL import Image
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx), so, providers=["CPUExecutionProvider"])
    out = {}
    for f in sorted((ROOT / "images").glob("Foto*.png")):
        gid = f.stem
        j = json.loads((ROOT / "images" / f"{gid}.json").read_text())
        if not j.get("corners"):
            continue
        pil = Image.open(f).convert("RGB")
        inp, lb = RN.docquad_input(pil)
        heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
        res = RN.postprocess(heat[0], mask[0], lb)
        out[gid] = {"quad": res["quad"], "conf": float(res["confidence"]),
                    "gt": j["corners"], "w": j["page_w"], "h": j["page_h"],
                    "flags": j["flags"]}
    return out


def main() -> int:
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--new-onnx", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    old, new = quads(OLD), quads(Path(args.new_onnx))
    rows = []
    for gid in sorted(set(old) & set(new)):
        g = new[gid]
        mo = poly_metrics(g["gt"], old[gid]["quad"], g["w"], g["h"])
        mn = poly_metrics(g["gt"], new[gid]["quad"], g["w"], g["h"])
        rows.append({"id": gid, "old": {"iou": mo["iou"], "loss": mo["content_loss"],
                                       "conf": old[gid]["conf"]},
                     "new": {"iou": mn["iou"], "loss": mn["content_loss"],
                             "conf": new[gid]["conf"]}})
        print(f"{gid}: OLD IoU={mo['iou']:.3f} loss={mo['content_loss']:.3f} "
              f"conf={old[gid]['conf']:.2f} | NEW IoU={mn['iou']:.3f} "
              f"loss={mn['content_loss']:.3f} conf={new[gid]['conf']:.2f}")
    Path(args.out).write_text(json.dumps(rows, indent=1))
    print(f"wrote {args.out} ({len(rows)} photos)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
