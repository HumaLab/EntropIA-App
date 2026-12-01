#!/usr/bin/env python3
"""Release artifacts for DocQuadNet v4 (T24, S2/S4/S5/S6/S8).

- exports runs/v4final/checkpoints/best.pt -> release_v4/docquad.onnx
  (opset 17, parity check via export_onnx.py)
- writes SHA256SUMS, SIZE, model_card.md (license/provenance/metrics/
  limits; NO private paths or photo names)
- stages the HF-ready folder /tmp/entropia-ml/hf-upload/
  docquadnet-256-entropia-v4/{docquad.onnx, README.md} (README carries a
  YAML license header).

Run only after the ship rule passes (see /tmp/entropia-ml/t24/results.md).
English code/comments. No app code changes.
"""
from __future__ import annotations

import argparse
import hashlib
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO))


def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 16), b""):
            h.update(c)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--checkpoint", required=True)
    ap.add_argument("--evidence", required=True,
                    help="ship-rule evidence summary (results.md section path or file)")
    ap.add_argument("--out", default="/tmp/entropia-ml/docquad-train/release_v4")
    ap.add_argument("--hf-dir", default="/tmp/entropia-ml/hf-upload/docquadnet-256-entropia-v4")
    ap.add_argument("--version", default="t24v4")
    a = ap.parse_args()

    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    onnx = out / "docquad.onnx"
    r = subprocess.run([sys.executable, str(REPO / "export_onnx.py"),
                        "--checkpoint", a.checkpoint, "--out", str(onnx)],
                       capture_output=True, text=True)
    print(r.stdout[-2000:] if r.stdout else "")
    if r.returncode != 0:
        print(r.stderr[-2000:] if r.stderr else "")
        return 1
    digest = sha256(onnx)
    size = onnx.stat().st_size
    (out / "SHA256SUMS").write_text(f"{digest}  docquad.onnx\n")
    (out / "SIZE").write_text(f"{size}\n")
    card = f"""# DocQuadNet-256 v4 retrained on user GT (T24) — model card

- Base: v3 weights (release_v3, Apache-2.0, sha256
  ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7),
  themselves distilled from MakeACopy docquadnet256_trained_opset17.ort
  @ a72a7cf (Apache-2.0). Same architecture (MobileNetV3-Large + FPN-96,
  256 in, corner_heatmaps [1,4,64,64] + mask_logits [1,1,64,64]).
- Training (T24, S2/S5/S6/S8): supervised GT = the user's own 219 private
  photos (open books, loose sheets, covers, stacks, newspapers, receipts
  and other documents on desks, wood, fabric and patterned tablecloths;
  hand annotation, never redistributed) + fully procedural synthetic
  (own code: wood/desk/cloth/marble plus NEW check/floral/stripe/heavy-
  fabric patterned backgrounds for the fabric failure class). 5-fold CV
  stratified by set/type; the 15 pilot photos held out of v3 joined
  training now (documented in results.md). Recipe: T17 (synth 800/epoch,
  real x6, batch 16, lr 2e-4, 18 epochs, distill-corner-w 0.1 /
  distill-mask-w 0.3) with the v3 weights as init and the v3 ONNX as the
  distillation teacher. AGN 1919 (30 fabric photos) NEVER in training.
- Export: ONNX opset 17, inputs/outputs identical to the shipped model
  (drop-in I/O). sha256: {digest}
  size: {size} bytes. Version: {a.version}.
- Held-out evidence: {a.evidence} (5-fold CV pooled held-out + AGN 1919
  final through the production policy in the real AutoCorrect JVM path).
  Ship rule: no level x type harm (h3, h1) increase vs shipped v3+v3
  table on held-out data, clearly more applied/correct crops on
  fabric/patterned photos. Decision recorded in results.md.
- Limits: quad-only (no dewarp); finger-occluded corners remain
  estimates; the orientation model is separate (see the orientation
  release). Confidence gates live in the app's per-model preset table.
"""
    (out / "model_card.md").write_text(card)
    hf = Path(a.hf_dir)
    hf.mkdir(parents=True, exist_ok=True)
    (hf / "docquad.onnx").write_bytes(onnx.read_bytes())
    (hf / "README.md").write_text(f"""---
license: apache-2.0
library_name: onnx
tags:
- page-detection
- document-capture
- entropia
---

# DocQuadNet-256 EntropIA v4 (T24)

Page-corner detector for the EntropIA App capture pipeline (T24
retraining of the v3 weights on 219 user-annotated photos + procedural
patterned/fabric synthetic). Drop-in replacement for the shipped
DocQuadNet-256: input `input` [1,3,256,256] float32 RGB 0..1 NCHW (black
256 letterbox), outputs `corner_heatmaps` [1,4,64,64] logits and
`mask_logits` [1,1,64,64] logits; confidence = minPeakProb x
cornerMaskIou (postprocessing unchanged).

- ONNX opset 17, sha256 `{digest}`, {size} bytes.
- License: Apache-2.0 (base weights: MakeACopy @ a72a7cf, Apache-2.0;
  retraining by the EntropIA project on private user GT + procedural
  synthetic, no redistributed third-party pixels).
- Limits: quad-only (no dewarp); finger-occluded corners remain
  estimates. See `model_card.md` in the training release for the full
  provenance, metrics and limits.
""")
    (hf / "SHA256SUMS").write_text(f"{digest}  docquad.onnx\n")
    print(f"release in {out}; HF folder in {hf}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
