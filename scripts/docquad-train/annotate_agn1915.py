#!/usr/bin/env python3
"""AGN 1915 annotation helpers (T16 extra held-out test, NEVER train).

Step 1 (proposals): run the CURRENT shipped ORT over the 15 PNGs,
write sidecars with corners=model proposal + provenance UNVERIFIED,
render overlay JPGs for visual verification.
Step 2 (verify/fix): human (visual) pass over every overlay; hand-fix
bad quads in the JSONs (corner zoom crops on request via --zooms ID),
re-render, re-verify until all 15 are tight. Only then flip
provenance to hand-verified.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO))
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")

import run_neural as RN
from PIL import Image, ImageDraw

ROOT = Path("/tmp/entropia-ml/agn1915_eval")
OLD = Path("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")


def overlay(png: Path, quad, out: Path, scale: float = 1.0):
    with Image.open(png).convert("RGB") as im:
        w, h = im.size
        d = ImageDraw.Draw(im)
        pts = [(x, y) for x, y in quad] + [(quad[0][0], quad[0][1])]
        d.line(pts, fill=(255, 40, 40), width=max(2, int(3 * scale)))
        for x, y in quad:
            d.ellipse([x - 6, y - 6, x + 6, y + 6], outline=(255, 255, 0), width=2)
        im.save(out, quality=90)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--propose", action="store_true")
    ap.add_argument("--render", action="store_true")
    ap.add_argument("--zooms", type=str, default="")
    args = ap.parse_args()
    (ROOT / "overlays").mkdir(exist_ok=True)
    if args.propose:
        import onnxruntime as ort
        so = ort.SessionOptions()
        so.log_severity_level = 3
        sess = ort.InferenceSession(str(OLD), so, providers=["CPUExecutionProvider"])
        for f in sorted((ROOT / "images").glob("*.json")):
            j = json.loads(f.read_text())
            if j.get("corners"):
                continue
            pil = Image.open(ROOT / "images" / j["image"]).convert("RGB")
            inp, lb = RN.docquad_input(pil)
            heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
            res = RN.postprocess(heat[0], mask[0], lb)
            j["corners"] = [[round(float(x), 1), round(float(y), 1)] for x, y in res["quad"]]
            j["gt_provenance"] = {"corners": "current-model-proposal-UNVERIFIED",
                                  "model_confidence": round(float(res["confidence"]), 3),
                                  "orientation": "read-from-text-TODO"}
            f.write_text(json.dumps(j, indent=1))
            print(f"{j['id']}: conf={res['confidence']:.3f}")
    if args.render:
        for f in sorted((ROOT / "images").glob("*.json")):
            j = json.loads(f.read_text())
            if not j.get("corners"):
                print(f"{j['id']}: UNANNOTATED")
                continue
            overlay(ROOT / "images" / j["image"], j["corners"],
                    ROOT / "overlays" / f"{j['id']}.jpg")
        print(f"overlays in {ROOT / 'overlays'}")
    if args.zooms:
        gid = args.zooms
        f = ROOT / "images" / f"{gid}.json"
        j = json.loads(f.read_text())
        png = ROOT / "images" / j["image"]
        with Image.open(png).convert("RGB") as im:
            w, h = im.size
            for k, (x, y) in enumerate(j["corners"]):
                box = (max(0, int(x) - 150), max(0, int(y) - 150),
                       min(w, int(x) + 150), min(h, int(y) + 150))
                crop = im.crop(box).resize((600, 600), Image.NEAREST)
                dd = ImageDraw.Draw(crop)
                cx, cy = (x - box[0]) * 600 / (box[2] - box[0]), (y - box[1]) * 600 / (box[3] - box[1])
                dd.line([cx - 20, cy, cx + 20, cy], fill=(255, 0, 0), width=2)
                dd.line([cx, cy - 20, cx, cy + 20], fill=(255, 0, 0), width=2)
                crop.save(ROOT / "overlays" / f"{gid}_c{k}.jpg", quality=90)
        print(f"zooms for {gid} in {ROOT / 'overlays'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
