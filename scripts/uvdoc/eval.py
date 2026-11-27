#!/usr/bin/env python3
"""UVDoc quality eval: straightness before/after, content preservation.

For each dewarped pair (<id>_warp.png + <id>_dewarped.png from run.py):
  straightness: page_metrics() (scripts/uvdoc/lines.py) on both at the same
      long side; reports bow/angvar/tilt/kink before -> after.
  preserved:  ink fraction after/before (adaptive ink mask ratio; dewarp must
      not drop page content) and black-border fraction of the output
      (grid_sample pads out-of-bounds with zeros = lost/clipped content).
  faithful:   output dims == input warp dims (pure resample, no crop/scale);
      output pixels are resampled source pixels by construction (the ONNX
      graph IS grid_sample at full input resolution; no generative path
      exists in the graph). Any exact-black output pixel is padding.
Gallery: per-type contact sheets (before|after) under --gallery for eyeball
  failure review (fold artifacts, gutter tearing, text distortion, spreads
  handled as one). Images stay under /tmp; only aggregate JSON is printed.

Usage: python3 -I eval.py <eval_dir> <run_dir> --gallery <dir> [--out json]
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from lines import _ink_mask, page_metrics  # noqa: E402


def ink_masks(bgr: np.ndarray, long_side: int = 800) -> np.ndarray:
    """Binary ink mask at a fixed long side."""
    h, w = bgr.shape[:2]
    s = long_side / max(h, w)
    small = cv2.resize(bgr, (max(1, int(round(w * s))), max(1, int(round(h * s)))),
                       interpolation=cv2.INTER_AREA)
    return (_ink_mask(cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)) > 0)


def preservation(before: np.ndarray, after: np.ndarray) -> dict:
    """Content preservation under a geometric reframe.

    Raw ink-fraction ratios confound resample softness with content loss,
    and binary-ink registration fails under non-rigid warp, so:
      dil_ink_ratio: ink pixel counts after heavy dilation (15 px at 800)
        over before; resample softness vanishes under dilation while
        grid_sample conserves ink mass, so ~1.0 means nothing dropped.
      ncc100: normalized cross-correlation of 100-px grayscale thumbs;
        high values mean the same content (no invented pixels).
      shift: phase-correlation translation on blurred grayscale + response
        (informational: how much the page was reframed; low response =
        unreliable when the warp is strongly non-rigid).
    """
    mb = ink_masks(before, 800)
    ma = ink_masks(after, 800)
    kern = np.ones((15, 15), np.uint8)
    cb = float(cv2.dilate(mb.astype(np.uint8), kern).sum())
    ca = float(cv2.dilate(ma.astype(np.uint8), kern).sum())
    gb = cv2.resize(cv2.cvtColor(before, cv2.COLOR_BGR2GRAY), (100, 100))
    ga = cv2.resize(cv2.cvtColor(after, cv2.COLOR_BGR2GRAY), (100, 100))
    gb = gb.astype(np.float32).ravel()
    ga = ga.astype(np.float32).ravel()
    gb -= gb.mean()
    ga -= ga.mean()
    ncc = float((gb @ ga) / max(1e-9, np.linalg.norm(gb) * np.linalg.norm(ga)))
    sb = cv2.GaussianBlur(cv2.resize(
        cv2.cvtColor(before, cv2.COLOR_BGR2GRAY), (400, 400)), (0, 0), 3)
    sa = cv2.GaussianBlur(cv2.resize(
        cv2.cvtColor(after, cv2.COLOR_BGR2GRAY), (400, 400)), (0, 0), 3)
    win = cv2.createHanningWindow((400, 400), cv2.CV_32F)
    shift, resp = cv2.phaseCorrelate(sb.astype(np.float32) * win,
                                     sa.astype(np.float32) * win)
    return {"dil_ink_ratio": round(ca / cb, 4) if cb > 0 else None,
            "ncc100": round(ncc, 4),
            "shift": (round(float(shift[0]) * 2, 1),
                      round(float(shift[1]) * 2, 1)),
            "shift_resp": round(float(resp), 3),
            "scale": "px at 800px long side"}


def main() -> int:
    evdir, rundir = Path(sys.argv[1]), Path(sys.argv[2])
    gallery = Path(sys.argv[sys.argv.index("--gallery") + 1]) \
        if "--gallery" in sys.argv else None
    out = Path(sys.argv[sys.argv.index("--out") + 1]) \
        if "--out" in sys.argv else None
    if gallery:
        gallery.mkdir(parents=True, exist_ok=True)
    rows = []
    for mf in sorted(evdir.glob("images/*.json")):
        meta = json.loads(mf.read_text())
        iid = meta["id"]
        run_meta_p = rundir / f"{iid}.json"
        if not run_meta_p.exists():
            continue
        rmeta = json.loads(run_meta_p.read_text())
        if rmeta.get("skipped"):
            continue
        if not (rundir / f"{iid}_warp.png").exists():
            continue
        before = cv2.imread(str(rundir / f"{iid}_warp.png"), cv2.IMREAD_COLOR)
        after = cv2.imread(str(rundir / f"{iid}_dewarped.png"), cv2.IMREAD_COLOR)
        if before is None or after is None:
            continue
        mb = page_metrics(before)
        ma = page_metrics(after)
        pv = preservation(before, after)
        black = float(((after[:, :, 0] < 8) & (after[:, :, 1] < 8)
                       & (after[:, :, 2] < 8)).mean())
        same_dims = (before.shape == after.shape)
        types = sorted(t[5:] for t in meta.get("flags", [])
                       if t.startswith("type:"))
        rows.append({
            "id": iid, "set": evdir.name,
            "type": types[0] if types else meta.get("doctype", "?"),
            "curved": "curved" in meta.get("flags", []),
            "quad": rmeta["quad_source"],
            "w": rmeta["warp_w"], "h": rmeta["warp_h"],
            "before": {k: round(v, 5) if isinstance(v, float) else v
                       for k, v in mb.items()},
            "after": {k: round(v, 5) if isinstance(v, float) else v
                      for k, v in ma.items()},
            "ink_before": None, "preservation": pv,
            "black_frac": round(black, 4),
            "same_dims": bool(same_dims),
            "infer_ms": rmeta["timings_ms"]["infer"],
        })
    if out:
        out.write_text(json.dumps(rows, indent=1))
    # per-type table
    by_type: dict[str, list] = {}
    for r in rows:
        by_type.setdefault(f"{r['set']}/{r['type']}", []).append(r)
    print(f"n={len(rows)}")
    print(f"{'set/type':42s} {'n':>3} {'bow b->a':>15} {'angv b->a':>15} "
          f"{'dilInk':>7} {'ncc100':>7} {'|shift|':>7} {'black':>7}")
    for t in sorted(by_type):
        rs = by_type[t]
        bb = np.mean([r["before"]["bow"] for r in rs])
        ba = np.mean([r["after"]["bow"] for r in rs])
        vb = np.mean([r["before"]["angvar"] for r in rs])
        va = np.mean([r["after"]["angvar"] for r in rs])
        lost = np.mean([r["preservation"]["dil_ink_ratio"] for r in rs
                         if r["preservation"]["dil_ink_ratio"] is not None])
        add = np.mean([r["preservation"]["ncc100"] for r in rs])
        sh = np.mean([abs(r["preservation"]["shift"][0])
                       + abs(r["preservation"]["shift"][1]) for r in rs])
        bl = np.mean([r["black_frac"] for r in rs])
        print(f"{t:42s} {len(rs):>3} {bb:.4f}->{ba:.4f}   "
              f"{vb:.4f}->{va:.4f}   {lost:.4f} {add:.4f} {sh:6.1f} {bl:.4f}")
    print(f"same_dims violations: "
          f"{sum(1 for r in rows if not r['same_dims'])}/{len(rows)}")
    print(f"infer_ms p50: {float(np.median([r['infer_ms'] for r in rows])):.0f} "
          f"p90: {float(np.quantile([r['infer_ms'] for r in rows], 0.9)):.0f}")
    if gallery:
        import math
        per_type: dict[str, list] = {}
        for r in rows:
            per_type.setdefault(f"{r['set']}/{r['type']}", []).append(r)
        for t, rs in per_type.items():
            sel = rs[:15]
            cols = 4
            thumbs = []
            for r in sel:
                for suf in ("_warp.png", "_dewarped.png"):
                    img = cv2.imread(str(rundir / f"{r['id']}{suf}"),
                                     cv2.IMREAD_COLOR)
                    h, w = img.shape[:2]
                    s = 300 / max(h, w)
                    thumbs.append(cv2.resize(
                        img, (max(1, int(w * s)), max(1, int(h * s)))))
            if not thumbs:
                continue
            rows_n = math.ceil(len(thumbs) / cols)
            cw = max(t.shape[1] for t in thumbs)
            chh = max(t.shape[0] for t in thumbs)
            sheet = np.zeros((rows_n * (chh + 22), cols * (cw + 6), 3),
                             np.uint8)
            for i, th in enumerate(thumbs):
                y0 = (i // cols) * (chh + 22)
                x0 = (i % cols) * (cw + 6)
                tag = f"{rs[i // 2]['id'][:18]} {'BEF' if i % 2 == 0 else 'AFT'}" \
                    f"{' CURVED' if (i % 2 == 0 and rs[i // 2]['curved']) else ''}"
                cv2.putText(sheet, tag, (x0 + 2, y0 + 14),
                            cv2.FONT_HERSHEY_SIMPLEX, 0.42, (255, 255, 255), 1)
                sheet[y0 + 18:y0 + 18 + th.shape[0], x0:x0 + th.shape[1]] = th
            name = t.replace("/", "_")
            cv2.imwrite(str(gallery / f"{name}.png"), sheet)
            print(f"gallery {name}: {len(sel)} pairs")
    return 0


if __name__ == "__main__":
    sys.exit(main())
