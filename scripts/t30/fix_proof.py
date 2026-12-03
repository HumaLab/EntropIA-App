#!/usr/bin/env python3
"""T30-A6 proof: fixed (inverse-grid) vs paper10 (grid-A) on worse10 +
10 good controls (research only, no app code).

Per photo: run the frozen pipeline (v2_paper10 + inverse-grid), rebuild
grid-A from the same dew+fmap (lineage check vs served paper10), measure
  - outside_frac: fraction of final pixels whose fmap source lies outside
    the ORIGINAL quad P (all + 2% border band), for paper10 and fixed;
  - ink retention vs the original upright crop (cmp_pair reg ~ 0) and
    edge recovery vs the tight V0 flat (cmp_pair rec);
plus context regs for margin10/paper10 vs orig.
Writes fixed PNGs/warps/sidecars to --out and a ≤1600px contact sheet
orig | margin10 | paper10 | fixed (--sheet).

Usage: python3 -I fix_proof.py --out /tmp/entropia-ml/t30/runs_fix20 \
         --sheet /tmp/entropia-ml/t30/sheet20.jpg [--threads 8]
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
from margin2_fix import (GRID_ONNX, dew_affine_for_grid, outside_frac,  # noqa: E402
                         run_fixed)
from margin2_grid import grid_crop  # noqa: E402
from margin_cmp import cmp_pair  # noqa: E402
from upright_run import load_items  # noqa: E402
from margin2_run import apply_rot_fix  # noqa: E402

try:
    import onnxruntime as ort
except ImportError:  # pragma: no cover
    ort = None

T30 = Path("/tmp/entropia-ml/t30")
WORSE10 = [
    "agn1912/013646ac-7a2e-4b84-a6d4-6aa130245461",
    "agn1912/47a76bf6-eb56-4aa1-a530-ab9d81ac90b5",
    "agn1912/b697bf48-1bd7-41a7-976b-32c393397187",
    "agn1912/f969ef85-13ba-4f0a-a5a0-71d545d47e9e",
    "agn1915/Foto00068",
    "agn1917/Foto00119",
    "agn1918/Foto00150",
    "agn1918/Foto00154",
    "agn1918/Foto00155",
    "capturas/DSC05213",
]
CONTROLS10 = [
    "agn1912/a92f0aea-852e-4e3a-9d56-30ee54f335dc",
    "agn1912/ad318e45-5489-44cd-b9b5-aa7ce70bc5c9",
    "agn1912/c144dfae-9da3-4c3d-a87c-a2214c3b8052",
    "agn1915/Foto00064",
    "agn1915/Foto00065",
    "agn1917/Foto00087",
    "agn1917/Foto00094",
    "agn1918/Foto00133",
    "agn1918/Foto00164",
    "capturas/IMG_20251006_120722",
]


def max_reg(rec_reg):
    rec, reg = rec_reg
    return max(reg.values()), {k: round(v, 4) for k, v in reg.items()}


def main() -> int:
    if ort is None:
        print("need onnxruntime")
        return 1
    out, sheet, threads = None, None, 8
    for i, a in enumerate(sys.argv[1:]):
        if a == "--out":
            out = Path(sys.argv[2 + i])
        elif a == "--sheet":
            sheet = Path(sys.argv[2 + i])
        elif a == "--threads":
            threads = int(sys.argv[2 + i])
    ids = WORSE10 + CONTROLS10
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.intra_op_num_threads = threads
    sess = ort.InferenceSession(str(GRID_ONNX), sess_options=so,
                                providers=["CPUExecutionProvider"])
    in_name = sess.get_inputs()[0].name
    out_names = [o.name for o in sess.get_outputs()]
    by_id = {}
    for it in [apply_rot_fix(x) for x in load_items(
            ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
             "capturas_eval", "agn1919_eval"])]:
        by_id[f"{it['set'][:-5]}/{it['id']}"] = it
    res = {}
    t_all = time.perf_counter()
    for pid in ids:
        it = by_id[pid]
        short, stem = pid.split("/", 1)
        bgr = cv2.imread(it["png"], cv2.IMREAD_COLOR)
        final, up0, side, (dew, fmap, P, remap) = run_fixed(
            sess, in_name, out_names, bgr, it)
        W0, H0 = side["warp_w"], side["warp_h"]
        Hh, Ww = dew.shape[:2]
        # grid-A reconstruction from the same dew+fmap (lineage check)
        crop, ginfo = grid_crop(dew, fmap, P, W0, H0)
        served = cv2.imread(str(T30 / f"runs_margin2/{short}/{stem}"
                                "_dewarped.png"))
        lin = None
        if crop is not None and served is not None:
            aS = cv2.resize(crop, (160, 160)).astype(int)
            bS = cv2.resize(cv2.resize(served, (W0, H0),
                                       interpolation=cv2.INTER_AREA),
                            (160, 160)).astype(int)
            lin = round(float(np.abs(aS - bS).mean()), 2)
        if remap is None:  # fallback central crop mapping
            px, py = int(P[0][0]), int(P[0][1])
            us, vs = np.meshgrid(
                np.arange(W0, dtype=np.float32) + px,
                np.arange(H0, dtype=np.float32) + py)
            remap = np.stack([us, vs], -1)
        m_fixed = outside_frac(final, remap.astype(np.float32),
                               fmap, P, Ww, Hh)
        m_paper, bbox = None, None
        if crop is not None:
            bbox = ginfo.get("bbox")
            m_paper = outside_frac(
                crop, dew_affine_for_grid(bbox, W0, H0), fmap, P, Ww, Hh)
        orig = up0
        v0flat = cv2.imread(str(T30 / f"runs_upright/{short}/{stem}"
                                "_dewarped.png"))
        m10 = cv2.imread(str(T30 / f"runs_margin/{short}/{stem}"
                             "_dewarped.png"))
        r_fix_oreg, _ = max_reg(cmp_pair(final, orig))
        rec_fix_v0, _ = cmp_pair(final, v0flat)
        rec_fix = round(max(rec_fix_v0.values()), 4)
        r_p10_oreg, _ = max_reg(cmp_pair(served, orig)) \
            if served is not None else (None, None)
        r_m10_oreg, _ = max_reg(cmp_pair(m10, orig)) \
            if m10 is not None else (None, None)
        res[pid] = {
            "outside_paper10": m_paper["outside"] if m_paper else None,
            "border_outside_paper10": m_paper["border_outside"]
            if m_paper else None,
            "outside_fixed": m_fixed["outside"],
            "border_outside_fixed": m_fixed["border_outside"],
            "grid_bbox": bbox, "lineage_160diff": lin,
            "inkreg_fixed_vs_orig": r_fix_oreg,
            "inkrec_fixed_vs_V0flat": rec_fix,
            "inkreg_paper10_vs_orig": r_p10_oreg,
            "inkreg_margin10_vs_orig": r_m10_oreg,
            "mapback": side["info"]["mapback"],
            "timings_ms": side["timings_ms"],
        }
        if out is not None:
            d = out / short
            d.mkdir(parents=True, exist_ok=True)
            cv2.imwrite(str(d / f"{stem}_dewarped.png"), final)
            cv2.imwrite(str(d / f"{stem}_warp.png"), up0)
            (d / f"{stem}.json").write_text(json.dumps(
                {"id": stem, **side}, ensure_ascii=False))
        print(f"  {pid}: out_p10={m_paper} out_fix={m_fixed} "
              f"reg_fix={r_fix_oreg} rec={rec_fix} lin={lin}", flush=True)
    print(f"done {len(res)} in {time.perf_counter() - t_all:.0f}s",
          flush=True)
    if out is not None:
        (out / "_proof20.json").write_text(json.dumps(res, indent=1))
    if sheet is not None:
        build_sheet(ids, out, sheet)
    return 0


def build_sheet(ids, fixdir, sheet):
    from PIL import Image, ImageDraw
    CW = 400
    rows = []
    for pid in ids:
        short, stem = pid.split("/", 1)
        cells = [T30 / f"runs_fix20/{short}/{stem}_warp.png",
                 T30 / f"runs_margin/{short}/{stem}_dewarped.png",
                 T30 / f"runs_margin2/{short}/{stem}_dewarped.png",
                 fixdir / short / f"{stem}_dewarped.png"]
        ims = []
        for c in cells:
            im = Image.open(c).convert("RGB")
            im = im.resize((CW, int(round(im.height * CW / im.width))))
            ims.append(im)
        h = max(i.height for i in ims)
        row = Image.new("RGB", (CW * 4, h + 18), (0, 0, 0))
        dr = ImageDraw.Draw(row)
        dr.text((4, 2), f"{pid} | orig|margin10|paper10|fixed",
                fill=(255, 255, 0))
        for j, im in enumerate(ims):
            row.paste(im, (j * CW, 18))
        rows.append(row)
    full = Image.new("RGB", (CW * 4, sum(r.height for r in rows)),
                     (0, 0, 0))
    y = 0
    for r in rows:
        full.paste(r, (0, y))
        y += r.height
    full.save(sheet, quality=88)
    print(f"sheet {full.size} -> {sheet}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
