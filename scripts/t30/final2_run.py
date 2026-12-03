#!/usr/bin/env python3
"""T30-A7: output-space axis crop of the v2_paper10 dewarp (research only).

Lesson from A6 (L70): the inverse-grid remap back to the original quad
UNDID the flattening (it follows the curved page outline) -- the user
judged all 249 pairs identical. This variant keeps UVDoc's FLATTENED
geometry and only chooses the final crop RECTANGLE in the dewarped output
image D (padded extent, NO remapping, NO resize):

  GT quad -> annotated rotation (ROT_FIX 00167/00180 -> 180) -> tight warp
  -> upright (W0,H0) -> +10% paper pad -> UVDoc grid model -> D at padded
  extent + full-res backward map fmap.

Mask M in output space: each D pixel whose fmap source lies inside the
ORIGINAL (unexpanded) quad P (central rect in padded coords). When
flattening worked, M is roughly a rectangle. Final F = axis-aligned crop
of D: each side sits at the OUTERMOST row/column whose M coverage along
that line is >= tau (tau in {0.90, 0.97}). No warping, no resize.

Outputs: /tmp/entropia-ml/t30/runs_final2_work/t<tau>/<short>/
         <stem>_dewarped.png + .json (box, sizes, outside-in-F,
         auto_metrics of F, timings).

Usage: python3 -I final2_run.py [--sets ...] [--taus 0.90,0.97]
         [--ids s/i,...] [--threads 8]
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from auto_gate import auto_metrics  # noqa: E402
from margin2_fix import GRID_ONNX, build_padded  # noqa: E402
from margin2_run import apply_rot_fix  # noqa: E402
from margin_grid import inside_convex_quad  # noqa: E402
from upright_run import load_items  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

T30 = Path("/tmp/entropia-ml/t30")
WORK = T30 / "runs_final2_work"
TAUS = (0.90, 0.97)


def output_mask(fmap, P, Ww, Hh):
    """Bool mask M (Hh,Ww): D pixel samples from inside original quad P."""
    sx = (fmap[..., 0] + 1) / 2 * Ww - 0.5
    sy = (fmap[..., 1] + 1) / 2 * Hh - 0.5
    pts = np.stack([sx.ravel(), sy.ravel()], -1).astype(np.float64)
    return inside_convex_quad(pts, np.asarray(P, np.float64)).reshape(Hh, Ww)


def axis_crop(M, tau):
    """Outermost rows/cols with along-line M coverage >= tau.

    Returns (x0,y0,x1,y1) exclusive, or None when no line qualifies."""
    row = M.mean(1)
    col = M.mean(0)
    ys = np.where(row >= tau)[0]
    xs = np.where(col >= tau)[0]
    if len(ys) == 0 or len(xs) == 0:
        return None
    return (int(xs[0]), int(ys[0]), int(xs[-1]) + 1, int(ys[-1]) + 1)


def main() -> int:
    if ort is None:
        print("need onnxruntime")
        return 1
    sets = ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
            "capturas_eval", "agn1919_eval"]
    taus = list(TAUS)
    threads = 8
    only = None
    for i, a in enumerate(sys.argv[1:]):
        if a == "--sets":
            sets = sys.argv[2 + i].split(",")
        elif a == "--taus":
            taus = [float(t) for t in sys.argv[2 + i].split(",")]
        elif a == "--threads":
            threads = int(sys.argv[2 + i])
        elif a == "--ids":
            only = set(sys.argv[2 + i].split(","))
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(GRID_ONNX), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    out_names = [o.name for o in sess.get_outputs()]
    sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "uvdoc"))
    from run import uvdoc_post, uvdoc_pre  # noqa: E402
    items = [apply_rot_fix(it) for it in load_items(sets)]
    if only:
        items = [it for it in items
                 if f"{it['set'][:-5]}/{it['id']}" in only]
    print(f"{len(items)} photos taus={taus} threads={threads}", flush=True)
    n_ok = n_nobox = 0
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        if bgr is None:
            print(f"  {short}/{it['id']}: unreadable")
            continue
        t = {}
        t0 = time.perf_counter()
        try:
            padded, P, (W0, H0), paper, _up0 = build_padded(bgr, it)
        except AssertionError as e:
            print(f"  {short}/{it['id']}: SHAPE {e}")
            continue
        Hh, Ww = padded.shape[:2]
        t["warp_pad"] = round((time.perf_counter() - t0) * 1000, 1)
        x = uvdoc_pre(padded)
        t0 = time.perf_counter()
        y = sess.run(out_names, {in_name: x})
        t["infer"] = round((time.perf_counter() - t0) * 1000, 1)
        t0 = time.perf_counter()
        dew = cv2.cvtColor(uvdoc_post(np.asarray(y[0])),
                           cv2.COLOR_RGB2BGR)
        fmap = np.asarray(y[2])[0].astype(np.float64)
        assert dew.shape[:2] == (Hh, Ww) and fmap.shape[:2] == (Hh, Ww), \
            f"dew {dew.shape} fmap {fmap.shape} vs padded {(Hh, Ww)}"
        M = output_mask(fmap, P, Ww, Hh)
        t["mask"] = round((time.perf_counter() - t0) * 1000, 1)
        mfrac = round(float(M.mean()), 4)
        for tau in taus:
            tag = f"t{tau:.2f}"
            box = axis_crop(M, tau)
            outdir = WORK / tag / short
            outdir.mkdir(parents=True, exist_ok=True)
            if box is None:
                n_nobox += 1
                (outdir / f"{it['id']}.json").write_text(json.dumps({
                    "id": it["id"], "tau": tau, "box": None,
                    "fallback": "no-line-meets-tau (not saved)",
                    "mask_frac": mfrac, "rotation": it["rotation"]}))
                continue
            x0, y0, x1, y1 = box
            F = dew[y0:y1, x0:x1]
            inside_F = float(M[y0:y1, x0:x1].mean())
            am = auto_metrics(F)
            cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"), F)
            (outdir / f"{it['id']}.json").write_text(json.dumps({
                "id": it["id"], "tau": tau, "box": list(box),
                "dew_wh": [Ww, Hh], "final_wh": [x1 - x0, y1 - y0],
                "mask_frac": mfrac,
                "outside_in_F": round(1 - inside_F, 4),
                "auto": {k: round(v, 5) for k, v in am.items()},
                "rotation": it["rotation"], "timings_ms": t}))
            n_ok += 1
        if (mi + 1) % 25 == 0:
            print(f"  {mi + 1}/{len(items)} nobox={n_nobox}", flush=True)
    print(f"done {n_ok} crops {n_nobox} nobox in "
          f"{time.perf_counter() - t_all:.0f}s -> {WORK}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
