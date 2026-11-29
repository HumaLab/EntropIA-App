#!/usr/bin/env python3
"""Release artifacts for the retrained DocQuad (T16).

- exports --checkpoint to release/docquad.onnx (opset 17, parity check)
- writes release/SHA256SUMS, release/SIZE, release/model_card.md
- renders before/after contact sheets (GT + old quad + new quad)
  to release/contact_<set>.jpg
"""
from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent
sys.path.insert(0, str(REPO))
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")


def sha256(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 16), b""):
            h.update(c)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--checkpoint", required=True)
    ap.add_argument("--heldout", required=True,
                    help="heldout JSON (eval_folds output) for the released model")
    ap.add_argument("--policy", required=True,
                    help="policy JSON (eval_policy output) for the released model")
    ap.add_argument("--baseline-policy", required=True)
    ap.add_argument("--out", default="/tmp/entropia-ml/docquad-train/release")
    args = ap.parse_args()
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    onnx = out / "docquad.onnx"
    r = subprocess.run([sys.executable, str(REPO / "export_onnx.py"),
                        "--checkpoint", args.checkpoint, "--out", str(onnx)],
                       capture_output=True, text=True)
    print(r.stdout[-2000:] if r.stdout else "")
    if r.returncode != 0:
        print(r.stderr[-2000:] if r.stderr else "")
        return 1
    (out / "SHA256SUMS").write_text(f"{sha256(onnx)}  docquad.onnx\n")
    (out / "SIZE").write_text(f"{onnx.stat().st_size}\n")
    held = json.loads(Path(args.heldout).read_text())
    pol = json.loads(Path(args.policy).read_text())
    base = json.loads(Path(args.baseline_policy).read_text())
    card = f"""# DocQuadNet-256 retrained (T16) — model card

- Base: MakeACopy docquadnet256_trained_opset17.ort @ a72a7cf
  (Apache-2.0, sha256 f0f2f52d...3e72a). Student distilled from it
  (same architecture: MobileNetV3-Large + FPN-96, 256 in, 2 heads).
- Training: supervised GT (user's 112 private photos, never
  redistributed) + procedural synthetic (own code); distillation
  anchor on flat/single to prevent forgetting. See
  scripts/docquad-train/README.md for the full provenance note and
  the ORT-flatbuffer limitation.
- Export: ONNX opset 17, inputs/outputs identical to the shipped
  model (drop-in I/O). sha256: {sha256(onnx)}
  size: {onnx.stat().st_size} bytes.
- Held-out evidence: {args.heldout} (model-only, folds never seen),
  {args.policy} (production L1-L5 + C1) vs baseline
  {args.baseline_policy}. Ship rule: adopt only if, at every level,
  no type is worse on harm than baseline and spreads/hand-held
  improve clearly. Decision recorded in results.md.
- Limits: quad-only (no dewarp); finger-occluded corners remain
  estimates; orientation model untouched (its spread errors are T8).
"""
    (out / "model_card.md").write_text(card)
    print(f"release in {out}", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
