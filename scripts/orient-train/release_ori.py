#!/usr/bin/env python3
"""Release artifacts for the fine-tuned PP-LCNet doc-ori (T24).

- stages ori_final/model.onnx -> release/model.onnx (already exported
  with the shipped I/O contract + parity check)
- writes SHA256SUMS, SIZE, model_card.md (license/provenance/metrics/
  limits; NO private paths or photo names)
- stages the HF-ready folder /tmp/entropia-ml/hf-upload/
  pp-lcnet-doc-ori-entropia/{model.onnx, README.md} (README carries a
  YAML license header).

Run only after the ship rule passes (see /tmp/entropia-ml/t24/results.md).
English code/comments. No app code changes.
"""
from __future__ import annotations

import argparse
import hashlib
import shutil
from pathlib import Path


def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 16), b""):
            h.update(c)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--onnx", required=True,
                    help="fine-tuned model.onnx (ori_final)")
    ap.add_argument("--evidence", required=True)
    ap.add_argument("--out", default="/tmp/entropia-ml/orient-train/release")
    ap.add_argument("--hf-dir",
                    default="/tmp/entropia-ml/hf-upload/pp-lcnet-doc-ori-entropia")
    ap.add_argument("--version", default="t24ori")
    a = ap.parse_args()

    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    src = Path(a.onnx)
    dst = out / "model.onnx"
    shutil.copyfile(src, dst)
    digest = sha256(dst)
    size = dst.stat().st_size
    (out / "SHA256SUMS").write_text(f"{digest}  model.onnx\n")
    (out / "SIZE").write_text(f"{size}\n")
    card = f"""# PP-LCNet_x1_0 doc-ori fine-tuned on user warped pages (T24) — model card

- Base: PaddlePaddle PP-LCNet_x1_0_doc_ori_onnx @ 7330ab7 (Apache-2.0,
  verified via the Hugging Face API: license tag + cardData
  `apache-2.0`; sha256 af9a0a4f317ff0709ce752067f819cb15d883f8ecad9c28d6ee).
  Bit-close PyTorch replica (parity 3.6e-7 vs the shipped ONNX) used for
  fine-tuning; the release is exported back to ONNX opset 17.
- Training (T24, S2/S5/S6/S8): supervised GT = warped upright page crops
  from the user's own 219 private annotated photos (rotation labels
  converted to the warped-page frame with the app's own corner ordering
  and visually verified), free 0/90/180/270 augmentation, 5-fold CV by
  photo; AGN 1919 (30 fabric photos) NEVER in training. Recipe: full
  fine-tune, AdamW lr 1e-4, 40 epochs, batch 64, CrossEntropy.
- Export: ONNX opset 17, same I/O contract as the shipped model (input
  `x` [N,3,224,224] float32, output `fetch_name_0` [N,4] softmax probs
  over labels ['0','90','180','270']). sha256: {digest}
  size: {size} bytes. Version: {a.version}.
- Held-out evidence: {a.evidence} (5-fold CV pooled held-out through the
  0.1.12 production orientation policy in the real AutoCorrect JVM path,
  + AGN 1919 final). Ship rule: harm not above current, missed clearly
  lower; calibration around the 0.85 neural-alone gate reported.
  Decision recorded in results.md.
- Limits: votes on the warped page only; the agreement/DQ-crop/full-frame
  policy gates live in the app. Non-document frames (people, landscapes)
  remain unmeasured — same caveat as the shipped model.
"""
    (out / "model_card.md").write_text(card)
    hf = Path(a.hf_dir)
    hf.mkdir(parents=True, exist_ok=True)
    (hf / "model.onnx").write_bytes(dst.read_bytes())
    (hf / "README.md").write_text(f"""---
license: apache-2.0
library_name: onnx
tags:
- orientation-classification
- document-capture
- entropia
---

# PP-LCNet doc-ori EntropIA (T24)

Page-orientation classifier for the EntropIA App capture pipeline (T24
fine-tune of PP-LCNet_x1_0_doc_ori on 219 user-annotated warped page
crops). Drop-in replacement for the shipped weights: input `x`
[N,3,224,224] float32 (short side 256 resize, center 224 crop, 1/255,
ImageNet normalize RGB), output `fetch_name_0` [N,4] softmax
probabilities over rotation-in-image labels `['0','90','180','270']`;
correction = `(360 - label) % 360`.

- ONNX opset 17, sha256 `{digest}`, {size} bytes.
- License: Apache-2.0 (base: PaddlePaddle @ 7330ab7, Apache-2.0).
- Limits: warped-page input; policy gates live in the app. See
  `model_card.md` in the training release for provenance and metrics.
""")
    (hf / "SHA256SUMS").write_text(f"{digest}  model.onnx\n")
    print(f"release in {out}; HF folder in {hf}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
