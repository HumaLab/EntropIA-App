#!/usr/bin/env python3
"""T30-A3: app-order UVDoc run (research only, no app code).

Pipeline per photo (app order): GT-quad perspective crop (user corners) ->
rotate upright by the user-annotated clockwise rotation -> UVDoc
(production onnx, same pre/post as scripts/uvdoc/run.py).

Fine deskew is SKIPPED: no runnable Python mirror of the app's straighten
image op exists in scripts/ (only the tilt *metric* mirror
scripts/deskew/tilt_metric.py). Residual tilt after GT-quad warp is <= a few
degrees (T22: median <1deg); stated as a limitation in results_upright.md.

Rotation convention (verified visually on 013646ac rot90, Foto00123 rot270,
Foto00174 rot90): annotation "rotation" = clockwise degrees to apply to the
warp so the page reads upright; all 249 labels are multiples of 90.

Inputs: annotation files /tmp/entropia-ml/anotar/annotations{,_agn1917,
_agn1918,_agn1919,_rot127}.json (corners + rotation). rot127 covers
agn1912/agl1915/capturas; the others cover 1917/1918/1919. All 6 sets have
rotation labels, so no fallback path is needed.

Outputs: /tmp/entropia-ml/t30/runs_upright/<set>/{<id>_warp.png (upright
crop), <id>_dewarped.png, <id>.json}.

Usage: python3 -I upright_run.py [--sets agn1912,agn1917] [--ids a,b]
                                 [--threads 2]
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import cv2

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "uvdoc"))
from run import uvdoc_post, uvdoc_pre, warp_quad  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

ANOT = Path("/tmp/entropia-ml/anotar")
OUT = Path("/tmp/entropia-ml/t30/runs_upright")
MAX_SIDE = 1600  # same as the A/A2 runs (max warp dim 1600)

ROT = {
    0: None,
    90: cv2.ROTATE_90_CLOCKWISE,
    180: cv2.ROTATE_180,
    270: cv2.ROTATE_90_COUNTERCLOCKWISE,
}

SET2ANN = {
    "agn1912_eval": "annotations_rot127.json",
    "agn1915_eval": "annotations_rot127.json",
    "capturas_eval": "annotations_rot127.json",
    "agn1917_eval": "annotations_agn1917.json",
    "agn1918_eval": "annotations_agn1918.json",
    "agn1919_eval": "annotations_agn1919.json",
}


def load_items(sets):
    items = []
    cache = {}
    for s in sets:
        fn = SET2ANN[s]
        if fn not in cache:
            cache[fn] = json.load(open(ANOT / fn))
        for key, v in cache[fn].items():
            if v.get("set") != s:
                continue
            eid = key.split(":", 1)[1]
            if v.get("status", "ok") != "ok":
                continue
            items.append({
                "id": eid, "set": s, "png": v["png"],
                "corners": v["corners"],
                "rotation": int(v.get("rotation", 0)) % 360,
            })
    return items


def main() -> int:
    if ort is None:
        print("need onnxruntime")
        return 1
    sets = ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
            "capturas_eval", "agn1919_eval"]
    only = None
    threads = 2
    for i, a in enumerate(sys.argv[1:]):
        if a == "--sets":
            sets = sys.argv[2 + i].split(",")
        elif a == "--ids":
            only = set(sys.argv[2 + i].split(","))
        elif a == "--threads":
            threads = int(sys.argv[2 + i])
    models = Path("/tmp/entropia-ml/models_v4")
    onnx_path = models / "uvdoc" / "inference.onnx"
    manifest = {}
    for e in json.load(open(models / "manifest.json")).get("models", []):
        if e["id"] == "uvdoc" and e["file"].endswith(".onnx"):
            manifest = e
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(onnx_path), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    items = load_items(sets)
    if only:
        items = [it for it in items if it["id"] in only]
    print(f"{len(items)} photos sets={sets} "
          f"model={manifest.get('revision', '?')[:7]} "
          f"sha={manifest.get('sha256', '?')[:12]}")
    n_ok = n_skip = 0
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        outdir = OUT / short
        outdir.mkdir(parents=True, exist_ok=True)
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        if bgr is None:
            print(f"  {it['id']}: unreadable {it['png']}")
            n_skip += 1
            continue
        if it["rotation"] not in ROT:
            print(f"  {it['id']}: bad rotation {it['rotation']}")
            n_skip += 1
            continue
        t0 = time.perf_counter()
        crop = warp_quad(bgr, it["corners"], MAX_SIDE)
        code = ROT[it["rotation"]]
        upright = cv2.rotate(crop, code) if code is not None else crop
        t_warp = (time.perf_counter() - t0) * 1000
        x = uvdoc_pre(upright)
        t0 = time.perf_counter()
        y = sess.run(None, {in_name: x})[0]
        t_inf = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        out = uvdoc_post(y)
        t_post = (time.perf_counter() - t0) * 1000
        cv2.imwrite(str(outdir / f"{it['id']}_dewarped.png"),
                    cv2.cvtColor(out, cv2.COLOR_RGB2BGR))
        cv2.imwrite(str(outdir / f"{it['id']}_warp.png"), upright)
        (outdir / f"{it['id']}.json").write_text(json.dumps({
            "id": it["id"], "quad_source": "gt", "rotation": it["rotation"],
            "deskew": "skipped-no-python-mirror",
            "warp_w": int(upright.shape[1]), "warp_h": int(upright.shape[0]),
            "out_min": float(y.min()), "out_max": float(y.max()),
            "model": {"id": "uvdoc", "revision": manifest.get("revision"),
                      "sha256": manifest.get("sha256")},
            "timings_ms": {"warp_rot": round(t_warp, 1),
                           "infer": round(t_inf, 1),
                           "post": round(t_post, 1)},
        }))
        n_ok += 1
        if (mi + 1) % 20 == 0:
            print(f"  {mi + 1}/{len(items)}", flush=True)
    print(f"done {n_ok} ok {n_skip} skip in "
          f"{time.perf_counter() - t_all:.0f}s -> {OUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
