#!/usr/bin/env python3
"""Curvature gate: cheap classic detector deciding "curved enough to dewarp".

Runs on the perspective-warped page crop (GT quad here; production use would
feed the classic-quad crop), so perspective is already removed and any curve
left is non-planar warp. Features come from scripts/uvdoc/lines.py:
  bow      median text-line bow (sagitta / page height)
  angvar   circular variance of doubled line angles (fan = curl)
  tilt     mirror-tilt: median right-third angle minus left-third angle
  kink     median within-line center kink (right-half minus left-half)
  coverage line support (0 when fewer than 5 lines: signal abstains)

Decision: curved if (>= 5 lines) AND (angle fan OR mirror tilt).
Recommended operating point T_ANG=0.005, T_TILT=0.1 (see results.md).
Known confounder: handwriting wander fires the fan, so the gate is
ADVISORY — the app confirms with the user before dewarping (S6).
Ambiguity -> flat (do nothing).

Usage: python3 -I gate.py <eval_dir>... [--out scores.json] [--show]
       python3 -I gate.py --tune <eval_dir>... (grid-search thresholds)
Sidecars: <eval_dir>/images/*.json with flags ("curved") + corners.
"""
from __future__ import annotations

import itertools
import json
import sys
from pathlib import Path
import collections

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from lines import gate_score, page_metrics  # noqa: E402

def warp_quad(bgr: np.ndarray, quad, max_side: int = 800) -> np.ndarray:
    q = np.array(quad, np.float32)
    e01 = float(np.linalg.norm(q[1] - q[0]))
    e12 = float(np.linalg.norm(q[2] - q[1]))
    e23 = float(np.linalg.norm(q[3] - q[2]))
    e30 = float(np.linalg.norm(q[0] - q[3]))
    w = int(round(max((e01 + e23) / 2, 1)))
    h = int(round(max((e12 + e30) / 2, 1)))
    if max_side and max(w, h) > max_side:
        s = max_side / max(w, h)
        w, h = int(round(w * s)), int(round(h * s))
    m = cv2.getPerspectiveTransform(
        q, np.array([[0, 0], [w, 0], [w, h], [0, h]], np.float32))
    return cv2.warpPerspective(bgr, m, (w, h), flags=cv2.INTER_LINEAR)


def score_dir(evdir: Path, quad_src: str = "gt") -> list[dict]:
    rows = []
    for mf in sorted(evdir.glob("images/*.json")):
        meta = json.loads(mf.read_text())
        quad = meta["corners"]
        if quad_src == "classic":
            cf = evdir / "classic" / f"{meta['id']}.json"
            cmeta = json.loads(cf.read_text()) if cf.exists() else {}
            quad = cmeta.get("quad")  # None when the classic pass abstained
            if not quad:
                continue  # ambiguity -> do nothing (no gate verdict)
        bgr = cv2.imread(str(evdir / "images" / meta["image"]), cv2.IMREAD_COLOR)
        if bgr is None:
            continue
        crop = warp_quad(bgr, quad)
        m = page_metrics(crop)
        rows.append({"id": meta["id"], "set": evdir.name,
                     "quad": quad_src,
                     "curved": "curved" in meta.get("flags", []),
                     "flags": meta.get("flags", []), **m})
    return rows
    return rows


def pr(rows: list[dict], t_ang: float = 0.01,
       t_tilt: float = 0.1) -> dict:
    tp = fp = tn = fn = 0
    for r in rows:
        pred = gate_score(r, t_ang, t_tilt) >= 1.0
        if r["curved"] and pred:
            tp += 1
        elif r["curved"]:
            fn += 1
        elif pred:
            fp += 1
        else:
            tn += 1
    prec = tp / (tp + fp) if tp + fp else 1.0
    rec = tp / (tp + fn) if tp + fn else 1.0
    return {"tp": tp, "fp": fp, "tn": tn, "fn": fn,
            "precision": round(prec, 3), "recall": round(rec, 3)}


def main() -> int:
    # positional eval dirs; consume flag values so they are never mistaken
    # for directories.
    dirs: list[str] = []
    skip_next = False
    tune = show = False
    quad_src = "gt"
    t_ang, t_tilt = 0.005, 0.1
    out = None
    it = iter(sys.argv[1:])
    for a in it:
        if skip_next:
            skip_next = False
            continue
        if a == "--tune":
            tune = True
        elif a == "--show":
            show = True
        elif a in ("--quad", "--out", "--t"):
            if a == "--quad":
                quad_src = next(it, "gt")
            elif a == "--out":
                out = Path(next(it, "scores.json"))
            else:
                t_ang, t_tilt = float(next(it, 0.01)), float(next(it, 0.1))
            skip_next = False
        elif a.startswith("--"):
            continue
        else:
            dirs.append(a)
    rows = []
    for d in dirs:
        rows += score_dir(Path(d), quad_src)
    nq = collections.Counter((r["set"], r["quad"]) for r in rows)
    print("images:", dict(nq))
    if out:
        out.write_text(json.dumps(rows, indent=1))
    if tune:
        print(f"n={len(rows)} positives={sum(r['curved'] for r in rows)}")
        best = None
        for ta, tt in itertools.product([0.005, 0.01, 0.02],
                                        [0.05, 0.1, 0.2]):
            m = pr(rows, ta, tt)
            f1 = 2 * m["precision"] * m["recall"] / max(1e-9, m["precision"] + m["recall"])
            tag = (f"T_ANG={ta} T_TILT={tt} "
                   f"P={m['precision']} R={m['recall']} {m}")
            if best is None or (f1, m["precision"]) > (best[0], best[1]):
                best = (f1, m["precision"], tag)
                print(" *", tag, f"F1={f1:.3f}")
        print("BEST:", best[2])
        return 0
    m = pr(rows, t_ang, t_tilt)
    print(f"n={len(rows)} pos={sum(r['curved'] for r in rows)} "
          f"T_ANG={t_ang} T_TILT={t_tilt} -> {m}")
    by_set: dict[str, list] = {}
    for r in rows:
        by_set.setdefault(r["set"], []).append(r)
    for s, rs in by_set.items():
        print(f"  {s}: n={len(rs)} pos={sum(r['curved'] for r in rs)} "
              f"{pr(rs, t_ang, t_tilt)}")
    if show:
        for r in sorted(rows,
                        key=lambda r: max(r["angvar"], abs(r["tilt"])))[-12:]:
            print(f"  angvar={r['angvar']:.4f} tilt={r['tilt']:+.3f} "
                  f"curved={r['curved']} {r['set']}/{r['id']} "
                  f"cov={r['coverage']:.2f} nlines={r['nlines']}")
        print("  ... weakest positives:")
        pos = sorted([r for r in rows if r["curved"]],
                     key=lambda r: max(r["angvar"], abs(r["tilt"])))
        for r in pos[:12]:
            print(f"  angvar={r['angvar']:.4f} tilt={r['tilt']:+.3f} "
                  f"{r['set']}/{r['id']} "
                  f"cov={r['coverage']:.2f} nlines={r['nlines']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
