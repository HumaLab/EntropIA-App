#!/usr/bin/env python3
"""T30-A5: expand + PAD candidates (research only, no app code).

H1: the expanded quad is CLAMPED at the image border (189/249 at m=10%),
so the missing margin is never seen by UVDoc. Fix: expand WITHOUT clamp
and fill the out-of-image part, so UVDoc always sees a full margin.

Variants (per photo, same GT quad + rotation as upright_run.py, with
ROT_FIX for Foto00167/Foto00180):
  v3_paper10 / v3_paper15: expand quad by m% of diag (no clamp), warp with
      BORDER_CONSTANT paper fill (median of the tight-warp page-edge ring),
      rotate, UVDoc, method-B geometric inset (same as margin_run V1).
  v2_paper10: tight warp + m% paper-color pad per side (fill-type ablation
      vs v2_rep10 replicate), UVDoc, exact central crop.

Paper color (deterministic, shared with margin2_grid.py): median BGR of the
outer 3px ring of the tight warp at <=400px.

Outputs: /tmp/entropia-ml/t30/runs_margin2/_work/<variant>/<short>/
         <stem>_dewarped.png + .json (params, clamp_avoided, timings).

Usage: python3 -I margin2_run.py --sets ... --variants ... --ids s/i,...
         --threads 8
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "uvdoc"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
from run import uvdoc_post, uvdoc_pre  # noqa: E402
from margin_run import MAX_SIDE, ROT, warp_quad_ex  # noqa: E402
from upright_run import load_items  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

WORK = Path("/tmp/entropia-ml/t30/runs_margin2/_work")

# Rotation fixes (task brief): true rotation 180 for both.
ROT_FIX = {("agn1918_eval", "Foto00167"): 180,
           ("agn1919_eval", "Foto00180"): 180}

VARIANTS = ["v3_paper10", "v3_paper15", "v2_paper10"]


def apply_rot_fix(it):
    key = (it["set"], it["id"])
    if key in ROT_FIX:
        it = dict(it, rotation=ROT_FIX[key])
    return it


def paper_color(bgr, corners):
    """Median BGR of the tight page-warp outer ring (= paper estimate)."""
    small, _, _ = warp_quad_ex(bgr, corners, 400)
    h, w = small.shape[:2]
    ring = np.zeros((h, w), bool)
    ring[:3, :] = ring[-3:, :] = ring[:, :3] = ring[:, -3:] = True
    px = small[ring].reshape(-1, 3)
    return tuple(int(v) for v in np.median(px, axis=0))


def expand_noclamp(corners, m):
    """Push each corner outward from centroid by m*diag. No clamping."""
    q = np.array(corners, np.float64)
    c = q.mean(0)
    d = (np.linalg.norm(q[0] - q[2]) + np.linalg.norm(q[1] - q[3])) / 2.0
    out = []
    for p in q:
        v = p - c
        n = np.linalg.norm(v)
        out.append((p + (v / (n + 1e-9)) * m * d).tolist())
    return out, {"diag": round(float(d), 1), "push_px": round(float(m * d), 1)}


def rot_pt(x, y, W, H, rot):
    if rot == 90:
        return (H - 1 - y, x)
    if rot == 180:
        return (W - 1 - x, H - 1 - y)
    if rot == 270:
        return (y, W - 1 - x)
    return (x, y)


def run_variant(sess, in_name, bgr, it, variant):
    W0, H0 = int(it["v0_w"]), int(it["v0_h"])
    rot = it["rotation"]
    t = {}
    if variant.startswith("v3_"):
        m = float(variant.split("_paper")[1]) / 100.0
        paper = paper_color(bgr, it["corners"])
        qx, info = expand_noclamp(it["corners"], m)
        info["paper_bgr"] = list(paper)
        t0 = time.perf_counter()
        q = np.array(qx, np.float32)
        e01 = float(np.linalg.norm(q[1] - q[0]))
        e12 = float(np.linalg.norm(q[2] - q[1]))
        e23 = float(np.linalg.norm(q[3] - q[2]))
        e30 = float(np.linalg.norm(q[0] - q[3]))
        w = int(round(max((e01 + e23) / 2, 1)))
        h = int(round(max((e12 + e30) / 2, 1)))
        if MAX_SIDE and max(w, h) > MAX_SIDE:
            s = MAX_SIDE / max(w, h)
            w, h = int(round(w * s)), int(round(h * s))
        M1 = cv2.getPerspectiveTransform(
            q, np.array([[0, 0], [w, 0], [w, h], [0, h]], np.float32))
        warp1 = cv2.warpPerspective(bgr, M1, (w, h), flags=cv2.INTER_LINEAR,
                                    borderMode=cv2.BORDER_CONSTANT,
                                    borderValue=paper)
        W1, H1 = w, h
        P = cv2.perspectiveTransform(
            np.array(it["corners"], np.float32).reshape(4, 1, 2), M1
        ).reshape(4, 2)
        code = ROT[rot]
        up1 = cv2.rotate(warp1, code) if code is not None else warp1
        P = np.array([rot_pt(x, y, W1, H1, rot) for x, y in P], np.float32)
        t["warp"] = round((time.perf_counter() - t0) * 1000, 1)
        x = uvdoc_pre(up1)
        t0 = time.perf_counter()
        y = sess.run(None, {in_name: x})[0]
        t["infer"] = round((time.perf_counter() - t0) * 1000, 1)
        out = uvdoc_post(y)
        out = cv2.cvtColor(out, cv2.COLOR_RGB2BGR)
        Wt, Ht = (H0, W0) if rot in (90, 270) else (W0, H0)
        dst = np.array([rot_pt(x, y, Wt, Ht, rot)
                        for x, y in [(0, 0), (Wt, 0), (Wt, Ht), (0, Ht)]],
                       np.float32)
        M2 = cv2.getPerspectiveTransform(P, dst)
        final = cv2.warpPerspective(out, M2, (W0, H0), flags=cv2.INTER_LINEAR)
        info.update({"W1": W1, "H1": H1, "mapback": "geometric-inset"})
        return final, info, t
    # v2_paper10: tight warp + paper pad, central crop
    m = float(variant.split("_paper")[1]) / 100.0
    paper = paper_color(bgr, it["corners"])
    t0 = time.perf_counter()
    tight, _, (Wt, Hh) = warp_quad_ex(bgr, it["corners"], MAX_SIDE)
    code = ROT[rot]
    up0 = cv2.rotate(tight, code) if code is not None else tight
    assert (up0.shape[1], up0.shape[0]) == (W0, H0), \
        f"tight {up0.shape} != V0 {(W0, H0)}"
    px, py = int(round(m * W0)), int(round(m * H0))
    padded = cv2.copyMakeBorder(up0, py, py, px, px,
                                cv2.BORDER_CONSTANT, value=paper)
    t["warp"] = round((time.perf_counter() - t0) * 1000, 1)
    x = uvdoc_pre(padded)
    t0 = time.perf_counter()
    y = sess.run(None, {in_name: x})[0]
    t["infer"] = round((time.perf_counter() - t0) * 1000, 1)
    out = uvdoc_post(y)
    out = cv2.cvtColor(out, cv2.COLOR_RGB2BGR)
    final = out[py:py + H0, px:px + W0]
    assert final.shape[:2] == (H0, W0), f"crop {final.shape} != {(H0, W0)}"
    return final, {"pad_x": px, "pad_y": py, "paper_bgr": list(paper),
                   "mapback": "central-crop"}, t


def main() -> int:
    if ort is None:
        print("need onnxruntime")
        return 1
    sets = ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
            "capturas_eval", "agn1919_eval"]
    variants = list(VARIANTS)
    threads = 8
    only = None
    for i, a in enumerate(sys.argv[1:]):
        if a == "--sets":
            sets = sys.argv[2 + i].split(",")
        elif a == "--variants":
            variants = sys.argv[2 + i].split(",")
        elif a == "--threads":
            threads = int(sys.argv[2 + i])
        elif a == "--ids":
            only = set(sys.argv[2 + i].split(","))
    models = Path("/tmp/entropia-ml/models_v4")
    onnx_path = models / "uvdoc" / "inference.onnx"
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(onnx_path), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    V0 = Path("/tmp/entropia-ml/t30/runs_upright")
    items = [apply_rot_fix(it) for it in load_items(sets)]
    if only:
        items = [it for it in items
                 if f"{it['set'][:-5]}/{it['id']}" in only]
    print(f"{len(items)} photos sets={sets} variants={variants}", flush=True)
    n_ok = n_skip = 0
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        if bgr is None:
            print(f"  {it['id']}: unreadable")
            n_skip += 1
            continue
        sj = V0 / short / f"{it['id']}.json"
        if not sj.exists():
            print(f"  {it['id']}: no V0 sidecar")
            n_skip += 1
            continue
        v0_meta = json.load(open(sj))
        # Upright dims derive from the (possibly fixed) rotation class,
        # not blindly from the V0 sidecar (ROT_FIX may swap 90<->180).
        _, _, (Wt, Hh) = warp_quad_ex(bgr, it["corners"], MAX_SIDE)
        if it["rotation"] in (90, 270):
            W0, H0 = Hh, Wt
        else:
            W0, H0 = Wt, Hh
        it = dict(it, v0_w=W0, v0_h=H0)
        for variant in variants:
            outdir = WORK / variant / short
            outdir.mkdir(parents=True, exist_ok=True)
            try:
                final, info, t = run_variant(sess, in_name, bgr, it,
                                             variant)
            except AssertionError as e:
                print(f"  {it['id']}/{variant}: SHAPE {e}")
                n_skip += 1
                continue
            cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"), final)
            (outdir / f"{it['id']}.json").write_text(json.dumps({
                "id": it["id"], "variant": variant,
                "rotation": it["rotation"],
                "warp_w": final.shape[1], "warp_h": final.shape[0],
                "info": info, "timings_ms": t}))
            n_ok += 1
        if (mi + 1) % 10 == 0:
            print(f"  {mi + 1}/{len(items)}", flush=True)
    print(f"done {n_ok} ok {n_skip} skip in "
          f"{time.perf_counter() - t_all:.0f}s -> {WORK}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
