#!/usr/bin/env python3
"""Score RECORDED production votes vs the T17 user GT (S5, S6, S8).

Loads recs from a user_gt root exactly like preset_sweep.load_all (same
classic quad unfold, same den frame, same recorded live DQ votes
prod_dq_quad/prod_dq_conf the JVM tests use), groups by the USER type
flag (spread/single/cover), and scores per crop level L1-L5:
  - prod  = 0.1.4 production presets (spread_eval.prod_quad, no C1)
  - c1    = current production = prod + T13b containment rescue
            (eval_policy.c1_quad; mirrors AutoCorrect C1 gates:
            DQ>=0.70, coverage>=0.95, ratio<0.85, level outset)

Metrics mirror agn_eval.score_level: applied, correct IoU>=0.90,
harm>3% (content_loss), harm>1%. Abstention scores loss 0.

Also prints the mirror-validation line vs the recorded JVM quads
(prod_corner_quad where source is a model path): decided-agree +
mean IoU(mirror,recorded), the same check preset_sweep/agn_eval use.

Usage:
  /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/user_gt_score.py \
    --eval-root /tmp/entropia-ml/user_gt \
    --sets agn1912_eval,capturas_eval,agn1915_eval \
    --out /tmp/entropia-ml/user_gt/prod_recorded.json
"""
from __future__ import annotations

import argparse
import json
import statistics
import sys
from pathlib import Path

REPO_MLB = "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench"
sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, REPO_MLB)
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/docquad-train")

from preset_sweep import precompute_cd, det_stride, unfold_quad  # noqa: E402
from score import poly_metrics  # noqa: E402
import spread_eval as SE  # noqa: E402
import eval_policy as EP  # noqa: E402

USER_TYPES = ("spread", "single", "cover")


def user_type(g: dict) -> str | None:
    for f in g.get("flags", []):
        if f.startswith("type:"):
            t = f[5:]
            if t in USER_TYPES:
                return t
    return None


def load_recorded(root: Path, sets: tuple[str, ...]) -> list[dict]:
    """preset_sweep.load_all logic on another root, user types, recorded DQ."""
    import cv2
    recs = []
    for d in sets:
        ev = root / d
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
            t = user_type(g)
            if t is None:
                continue
            w, h = g["page_w"], g["page_h"]
            cq_folded = cla[i].get("quad")
            cq = (unfold_quad(cq_folded, cla[i].get("applied_trim") or {})
                  if cq_folded and len(cq_folded) == 4 else None)
            dq = cla[i].get("prod_dq_quad")
            dconf = cla[i].get("prod_dq_conf")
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
            pq = cla[i].get("prod_corner_quad")
            ps = cla[i].get("prod_corner_source")
            recs.append({
                "id": f"{d}:{i}", "type": t, "gt": g["corners"], "w": w, "h": h,
                "cq": cq if cq and len(cq) == 4 else None,
                "cc": cla[i].get("confidence", 0.0) or 0.0,
                "dq": dq, "dc": dconf if isinstance(dconf, (int, float)) else 0.0,
                "cn": _cn, "dn": _dn, "den_x": _dx, "den_y": _dy,
                "pq": pq if ps in ("classic+model-hull", "model-rescue",
                                   "model-containment")
                and pq and len(pq) == 4 else None,
                "ps": ps if pq else None,
            })
    return recs


def score_level(rs, qfn, level):
    per = {t: {"n": 0, "app": 0, "ok": 0, "h1": 0, "h3": 0,
               "ious": [], "loss": []} for t in USER_TYPES}
    for r in rs:
        s = per[r["type"]]
        s["n"] += 1
        try:
            q = qfn(r, level)
        except Exception:
            q = None
        if q is None:
            s["loss"].append(0.0)
            continue
        try:
            m = poly_metrics(r["gt"], q, r["w"], r["h"])
        except Exception:
            s["loss"].append(0.0)
            continue
        s["app"] += 1
        s["ious"].append(m["iou"])
        s["loss"].append(m["content_loss"])
        if m["iou"] >= 0.90:
            s["ok"] += 1
        if m["content_loss"] > 0.01:
            s["h1"] += 1
        if m["content_loss"] > 0.03:
            s["h3"] += 1
    return per


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--eval-root", default="/tmp/entropia-ml/user_gt")
    ap.add_argument("--sets", default="agn1912_eval,capturas_eval,agn1915_eval")
    ap.add_argument("--out", default="")
    args = ap.parse_args()
    root = Path(args.eval_root)
    sets = tuple(s for s in args.sets.split(",") if s)
    recs = load_recorded(root, sets)
    print(f"recs: {len(recs)}")
    by_set_type: dict[str, dict[str, int]] = {}
    for r in recs:
        sname = r["id"].split(":", 1)[0]
        by_set_type.setdefault(sname, {}).setdefault(r["type"], 0)
        by_set_type[sname][r["type"]] += 1
    print("counts:", json.dumps(by_set_type))
    precompute_cd(recs)

    # Mirror validation vs recorded JVM quads (same check as agn_eval).
    for name, fn in (("prod", SE.prod_quad), ("c1", EP.c1_quad)):
        agree = tot = 0
        ious = []
        for r in recs:
            m = fn(r, 3)
            tot += 1
            agree += 1 if ((m is not None) == (r["pq"] is not None)) else 0
            if m is not None and r["pq"] is not None:
                try:
                    ious.append(poly_metrics(m, r["pq"], r["w"], r["h"])["iou"])
                except Exception:
                    pass
        mi = statistics.mean(ious) if ious else 0.0
        print(f"mirror validation {name} L3: decided-agree {agree}/{tot} = "
              f"{agree / tot if tot else 0:.4f}; mean IoU(mirror,recorded)={mi:.4f} "
              f"(n={len(ious)})", flush=True)

    out: dict = {"n": len(recs), "counts": by_set_type, "policies": {}}
    for name, fn in (("prod", SE.prod_quad), ("c1", EP.c1_quad)):
        out["policies"][name] = {}
        print(f"===== recorded {name} on user GT =====")
        for lv in (1, 2, 3, 4, 5):
            per = score_level(recs, fn, lv)
            out["policies"][name][str(lv)] = {
                t: {"n": per[t]["n"], "applied": per[t]["app"], "ok90": per[t]["ok"],
                    "harm3": per[t]["h3"], "harm1": per[t]["h1"],
                    "mean_iou": (statistics.mean(per[t]["ious"]) if per[t]["ious"] else 0.0),
                    "mean_loss": (statistics.mean(per[t]["loss"]) if per[t]["loss"] else 0.0)}
                for t in USER_TYPES}
            cells = " | ".join(
                f"{t}: a{per[t]['app']}/ok{per[t]['ok']}/h3={per[t]['h3']}/h1={per[t]['h1']}"
                for t in USER_TYPES)
            print(f"L{lv}: {cells}", flush=True)
    if args.out:
        Path(args.out).write_text(json.dumps(out, indent=1))
        print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
