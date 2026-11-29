#!/usr/bin/env python3
"""Production-policy scoring for retrained DocQuad (T16, S5/S6/S8).

Mirror of the validated harness (never modifies it):
- rec building mirrors preset_sweep.load_all (/tmp/entropia-ml/scratch_tight)
  with agn_eval.img_type3 types; the ONLY difference is the DQ vote, which
  comes from the candidate ONNX via run_neural.postprocess instead of the
  recorded prod_dq_quad.
- geometry/gates reuse preset_sweep.precompute_cd, spread_eval.prod_quad /
  containment / outset_norm_to_px / PRESETS, score.poly_metrics (imports).
- C1 containment rule mirrors agn_eval.cand_c1_contain70 (DQ>=0.70,
  coverage>=0.95, ratio<0.85, level outset): C1 IS current production.
- scoring mirrors agn_eval.score_level: applied, correct IoU>=0.90,
  harm>3% (content_loss), harm>1%; abstention scores loss 0.

Usage:
  venv/bin/python scripts/docquad-train/eval_policy.py \
    --onnx runs/fold0/docquad.onnx --out runs/fold0/policy.json
  Baseline check (must reproduce results.md C1 row):
  venv/bin/python scripts/docquad-train/eval_policy.py \
    --onnx /tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort \
    --out /tmp/entropia-ml/docquad-train/baseline_policy.json
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

REPO_MLB = "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench"
sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, REPO_MLB)
sys.path.insert(0, str(Path(__file__).resolve().parent))

from preset_sweep import (  # noqa: E402
    precompute_cd, TYPES, kotlin_iou, det_stride, unfold_quad,
)
from field50_bench import img_type as base_img_type  # noqa: E402
from corner_policy import rescue_outset_px  # noqa: E402 (re-export check)
from score import poly_metrics  # noqa: E402
import spread_eval as SE  # noqa: E402
import run_neural as RN  # noqa: E402

EVAL_ROOT = Path("/tmp/entropia-ml")
SETS_DEFAULT = ("agn1912_eval", "capturas_eval", "field50_eval")
USER_TYPES = ("spread", "single", "cover")
USER_TYPES_MODE = False


def img_type3(setname: str, g: dict):
    if USER_TYPES_MODE:
        # T17: the user's own taxonomy (spread/single/cover) is the reference.
        for f in g.get("flags", []):
            if f.startswith("type:"):
                t = f[5:]
                if t in USER_TYPES:
                    return t
        return None
    if setname == "agn1912_eval":
        for f in g.get("flags", []):
            if f.startswith("type:"):
                t = f[5:]
                if t in ("spread", "single", "stack", "cover"):
                    return t
        return None
    return base_img_type(setname, g)


def run_candidate(onnx_path: Path, temp: float = 1.0, sets=None, root: Path | None = None) -> dict[str, tuple]:
    """New-model DQ vote per '<set>:<id>': (quad_pagepx, confidence).

    temp: logit temperature (T>1 sharpens). Geometry is ~invariant
    (argmax/parabolic); confidence = minPeakProb x cornerMaskIou moves.
    The release bakes the chosen T into the head conv weights."""
    import onnxruntime as ort
    from PIL import Image
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx_path), so, providers=["CPUExecutionProvider"])
    votes = {}
    for d in (sets if sets is not None else SETS_DEFAULT):
        for f in sorted(((root or EVAL_ROOT) / d / "images").glob("*.json")):
            j = json.loads(f.read_text())
            pil = Image.open(EVAL_ROOT / d / "images" / j["image"]).convert("RGB")
            inp, lb = RN.docquad_input(pil)
            heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
            res = RN.postprocess(heat[0] * temp, mask[0] * temp, lb)
            votes[f"{d}:{j['id']}"] = (res["quad"], float(res["confidence"]))
    return votes


def load_with_dq(votes: dict[str, tuple], sets, root: Path | None = None) -> list[dict]:
    """Rec building mirroring preset_sweep.load_all, DQ from votes."""
    import cv2
    recs = []
    for d in sets:
        ev = (root or EVAL_ROOT) / d
        gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "images").glob("*.json"))}
        cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "classic").glob("*.json"))}
        neu_ids = {f.stem for f in (ev / "neural").glob("*.json")}
        for i, g in gts.items():
            fl = g.get("flags", [])
            if ("no_corner_gt" in fl or "orientation-only" in fl or "non-document" in fl):
                continue
            if i not in cla or i not in neu_ids:
                continue
            t = img_type3(d, g)
            if t is None:
                continue
            w, h = g["page_w"], g["page_h"]
            cq_folded = cla[i].get("quad")
            cq = (unfold_quad(cq_folded, cla[i].get("applied_trim") or {})
                  if cq_folded and len(cq_folded) == 4 else None)
            key = f"{d}:{i}"
            dq, dconf = votes.get(key, (None, 0.0))
            dq = dq if dq and len(dq) == 4 else None
            det_w = cla[i].get("det_w") or w
            det_h = cla[i].get("det_h") or h
            try:
                _im = cv2.imread(str(ev / "images" / g["image"]), cv2.IMREAD_GRAYSCALE)
                _iw, _ih = _im.shape[1], _im.shape[0]
            except Exception:
                _iw, _ih = w, h
            _st = det_stride(max(_iw, _ih))
            _dx = max(1, (det_w - 1) * _st)
            _dy = max(1, (det_h - 1) * _st)
            _cn = ([[x / _dx, y / _dy] for x, y in cq]
                   if cq and len(cq) == 4 else None)
            _dn = ([[x / _dx, y / _dy] for x, y in dq]
                   if dq and len(dq) == 4 else None)
            recs.append({
                "id": key, "type": t, "gt": g["corners"], "w": w, "h": h,
                "cq": cq if cq and len(cq) == 4 else None,
                "cc": cla[i].get("confidence", 0.0) or 0.0,
                "dq": dq, "dc": dconf if isinstance(dconf, (int, float)) else 0.0,
                "cn": _cn, "dn": _dn, "den_x": _dx, "den_y": _dy,
                "pq": None, "ps": None,
            })
    return recs


def c1_quad(r, level):
    """Current production (C1): mirrors agn_eval.cand_c1_contain70."""
    q0 = SE.prod_quad(r, level)
    if q0 is not None:
        return q0
    if r["cq"] is None or r["dq"] is None:
        return None
    if not isinstance(r["dc"], (int, float)) or r["dc"] < 0.70:
        return None
    cov, ratio = SE.containment(r)
    if not (cov >= 0.95 and ratio < 0.85):
        return None
    dx, dy = r["den_x"], r["den_y"]
    try:
        base = [[x, y] for x, y in r["dq"]]
        q, _ = SE.outset_norm_to_px(base, dx, dy, SE.PRESETS[level][1], r["dc"])
        return q
    except Exception:
        return None


def score_level(rs, qfn, level):
    per = {}
    for r in rs:
        s = per.setdefault(r["type"], {"n": 0, "app": 0, "ok": 0, "h1": 0, "h3": 0})
        s["n"] += 1
        try:
            q = qfn(r, level)
        except Exception:
            q = None
        if q is None:
            continue
        try:
            m = poly_metrics(r["gt"], q, r["w"], r["h"])
        except Exception:
            continue
        s["app"] += 1
        if m["iou"] >= 0.90:
            s["ok"] += 1
        if m["content_loss"] > 0.01:
            s["h1"] += 1
        if m["content_loss"] > 0.03:
            s["h3"] += 1
    return per


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--onnx", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--sets", default=",".join(SETS_DEFAULT))
    ap.add_argument("--filter-ids", default="",
                    help="JSON list of '<set>:<id>' gids to keep (held-out filter)")
    ap.add_argument("--temp", type=float, default=1.0,
                    help="logit temperature for calibration probe (default 1.0)")
    ap.add_argument("--eval-root", default=str(EVAL_ROOT),
                    help="eval root dir (default /tmp/entropia-ml; T17 user_gt)")
    ap.add_argument("--user-types", action="store_true",
                    help="T17: group by the user type flag (spread/single/cover)")
    args = ap.parse_args()
    global USER_TYPES_MODE
    USER_TYPES_MODE = bool(args.user_types)
    root = Path(args.eval_root)
    sets = tuple(s for s in args.sets.split(",") if s)
    keep = set(json.loads(Path(args.filter_ids).read_text())) if args.filter_ids else None
    votes = run_candidate(Path(args.onnx), temp=args.temp, sets=sets, root=root)
    recs = load_with_dq(votes, sets, root=root)
    if keep is not None:
        recs = [r for r in recs if r["id"] in keep]
    precompute_cd(recs)
    report = {"onnx": args.onnx, "n": len(recs), "sets": list(sets), "levels": {}}
    for lv in (1, 2, 3, 4, 5):
        per = score_level(recs, c1_quad, lv)
        by_set: dict[str, dict] = {}
        for r in recs:
            sname = r["id"].split(":", 1)[0]
            b = by_set.setdefault(sname, {})
            t = b.setdefault(r["type"], {"n": 0, "app": 0, "ok": 0, "h1": 0, "h3": 0})
            t["n"] += 1
            try:
                q = c1_quad(r, lv)
            except Exception:
                q = None
            if q is None:
                continue
            try:
                m = poly_metrics(r["gt"], q, r["w"], r["h"])
            except Exception:
                continue
            t["app"] += 1
            if m["iou"] >= 0.90:
                t["ok"] += 1
            if m["content_loss"] > 0.01:
                t["h1"] += 1
            if m["content_loss"] > 0.03:
                t["h3"] += 1
        report["levels"][str(lv)] = {"pooled": per, "by_set": by_set}
        cells = " | ".join(f"{t}: a{per.get(t, {}).get('app', 0)}/"
                            f"ok{per.get(t, {}).get('ok', 0)}/"
                            f"h3={per.get(t, {}).get('h3', 0)}/"
                            f"h1={per.get(t, {}).get('h1', 0)}"
                            for t in sorted(per))
        print(f"L{lv}: {cells}", flush=True)
    Path(args.out).write_text(json.dumps(report, indent=1))
    print(f"wrote {args.out} (n={len(recs)})", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
