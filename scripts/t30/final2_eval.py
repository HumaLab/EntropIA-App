#!/usr/bin/env python3
"""T30-A7 self-checks C1/C2/C3 + contact sheet (research only, no app code).

C1 flattening preserved: auto_metrics (lines-style bow & angvar) of the
upright crop U, the plain margin10 dewarp D10 (runs_margin/_work/v1_m10)
and the new final F. F must match D10 flatness (not U). Reports medians
and the count of photos where F is closer to U than to D10 (~0 expected).
agn1918/Foto00129 reported as a named example.

C2 outside-page area in F (pixels with M=0): median and max per tau;
<=2% typical.

C3 edge retention: 25 margin flat_loss + 15 margin2-judged-loss photos.
cmp_pair(F,U) border reg (ink in U missing in F) vs cmp_pair(D10,U);
plus a visual sheet U | D10 | F (12 photos, <=1600px).

Usage: python3 -I final2_eval.py [--sheet /tmp/x.jpg] [--threads 8]
Writes /tmp/entropia-ml/t30/final2_eval.json + prints the report.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from auto_gate import auto_metrics  # noqa: E402
from margin_cmp import cmp_pair  # noqa: E402
from margin2_run import apply_rot_fix  # noqa: E402
from upright_run import load_items  # noqa: E402

T30 = Path("/tmp/entropia-ml/t30")
WORK = T30 / "runs_final2_work"
D10W = T30 / "runs_margin" / "_work" / "v1_m10"
UP = T30 / "runs_upright"
CACHE = T30 / "final2_eval_cache.json"

SHEET12 = [
    "agn1918/Foto00129",   # named example (L70: A6 showed no flattening)
    "agn1918/Foto00158",   # previous loss: ULTIMO MOMENTO strip
    "agn1918/Foto00133",   # previous loss
    "capturas/IMG_20251006_120342",  # previous loss
    "agn1917/Foto00103",   # previous loss
    "agn1918/Foto00164",   # good control (fix_proof)
    "agn1917/Foto00087",   # good control
    "agn1915/Foto00064",   # good control
    "agn1912/a92f0aea-852e-4e3a-9d56-30ee54f335dc",  # good control
    "agn1918/Foto00150",   # paper-fill shift case (A6)
    "agn1919/Foto00180",   # rotfix 180
    "capturas/DSC05213",   # worse10 case
]


def am_cached(cache, key, img):
    if key not in cache:
        cache[key] = {k: round(float(v), 6)
                      for k, v in auto_metrics(img).items()}
    return cache[key]


def ncc(a_bgr, b_bgr):
    """Zero-mean normalized cross-correlation on luma ("""
    a = cv2.cvtColor(a_bgr, cv2.COLOR_BGR2GRAY).astype(np.float64)
    b = cv2.cvtColor(b_bgr, cv2.COLOR_BGR2GRAY).astype(np.float64)
    if a.shape != b.shape:
        b = cv2.resize(b, (a.shape[1], a.shape[0]),
                       interpolation=cv2.INTER_AREA)
    a, b = a - a.mean(), b - b.mean()
    d = np.sqrt((a ** 2).sum() * (b ** 2).sum())
    return float((a * b).sum() / (d + 1e-12))


def main() -> int:
    sheet = None
    for i, a in enumerate(sys.argv[1:]):
        if a == "--sheet":
            sheet = Path(sys.argv[2 + i])
    taus = sorted(p.name for p in WORK.iterdir() if p.is_dir())
    items = [apply_rot_fix(it) for it in load_items(
        ["agn1912_eval", "agn1915_eval", "agn1917_eval", "agn1918_eval",
         "capturas_eval", "agn1919_eval"])]
    cache = json.load(open(CACHE)) if CACHE.exists() else {}
    mlabels = json.load(open(T30 / "pair_labels_margin.json"))
    loss25 = {k for k, v in mlabels.items() if v.get("flat_loss")}
    m2labels = json.load(open(T30 / "pair_labels_margin2.json"))
    loss15 = loss25 & set(m2labels)
    assert len(loss25) == 25, len(loss25)
    assert len(loss15) == 15, len(loss15)
    c3ids = sorted(loss25 | loss15)
    rows, c3 = {}, {}
    n_d10_missing = 0
    for it in items:
        short, stem = it["set"][:-5], it["id"]
        pid = f"{short}/{stem}"
        U = cv2.imread(str(UP / short / f"{stem}_warp.png"))
        D10 = cv2.imread(str(D10W / short / f"{stem}_dewarped.png"))
        if U is None or D10 is None:
            n_d10_missing += 1
            continue
        au = am_cached(cache, f"U:{pid}", U)
        ad = am_cached(cache, f"D10:{pid}", D10)
        r = {"pid": pid, "U": au, "D10": ad, "F": {}}
        for tau in taus:
            sj = WORK / tau / short / f"{stem}.json"
            if not sj.exists():
                continue
            s = json.load(open(sj))
            if s.get("box") is None:
                continue
            Fp = WORK / tau / short / f"{stem}_dewarped.png"
            F = cv2.imread(str(Fp))
            if F is None:
                continue
            af = am_cached(cache, f"F:{tau}:{pid}", F)
            r["F"][tau] = {"auto": af, "outside_in_F": s["outside_in_F"],
                           "box": s["box"], "final_wh": s["final_wh"],
                           "dew_wh": s["dew_wh"]}
        rows[pid] = r
        if pid in c3ids:
            Ff = cv2.imread(str(WORK / taus[0] / short /
                                f"{stem}_dewarped.png"))
            c3[pid] = {
                "F_reg": max(cmp_pair(Ff, U)[1].values()),
                "D10_reg": max(cmp_pair(D10, U)[1].values())}
    CACHE.write_text(json.dumps(cache))
    out = {"n": len(rows), "n_d10_missing": n_d10_missing, "taus": taus}
    print(f"n={len(rows)} d10_missing={n_d10_missing}", flush=True)
    for tau in taus:
        pids = sorted(p for p in rows if tau in rows[p]["F"])
        bu = np.array([rows[p]["U"]["bow"] for p in pids])
        bd = np.array([rows[p]["D10"]["bow"] for p in pids])
        bf = np.array([rows[p]["F"][tau]["auto"]["bow"] for p in pids])
        au = np.array([rows[p]["U"]["angvar"] for p in pids])
        ad = np.array([rows[p]["D10"]["angvar"] for p in pids])
        af = np.array([rows[p]["F"][tau]["auto"]["angvar"] for p in pids])
        closer_bow = int((np.abs(bf - bu) < np.abs(bf - bd)).sum())
        closer_ang = int((np.abs(af - au) < np.abs(af - ad)).sum())
        # Informative subset: photos where U and D10 actually differ
        # under the instrument (top half of |U-D10| in bow+ang space).
        # Elsewhere the ruler has no markings and "closer" is noise.
        sep = np.abs(bu - bd) + np.abs(au - ad)
        thr = float(np.median(sep))
        info = sep > thr
        cb_i = int(((np.abs(bf - bu) < np.abs(bf - bd)) & info).sum())
        ca_i = int(((np.abs(af - au) < np.abs(af - ad)) & info).sum())
        outs = np.array([rows[p]["F"][tau]["outside_in_F"] for p in pids])
        # NCC cross-check: F must match D10 geometry better than curved U.
        # Under the A6 failure (F unflattened, ~=U) s_FD would ~= s_UD.
        def _img(kind, p):
            sh, st = p.split("/", 1)
            if kind == "F":
                return cv2.imread(str(WORK / tau / sh / f"{st}_dewarped.png"))
            if kind == "D10":
                return cv2.imread(str(D10W / sh / f"{st}_dewarped.png"))
            return cv2.imread(str(UP / sh / f"{st}_warp.png"))
        sf = np.array([ncc(_img("F", p), _img("D10", p)) for p in pids])
        su = np.array([ncc(_img("U", p), _img("D10", p)) for p in pids])
        n129 = rows.get("agn1918/Foto00129")
        e129 = None
        if n129 and tau in n129["F"]:
            e129 = {"U_bow": n129["U"]["bow"],
                    "D10_bow": n129["D10"]["bow"],
                    "F_bow": n129["F"][tau]["auto"]["bow"],
                    "U_ang": n129["U"]["angvar"],
                    "D10_ang": n129["D10"]["angvar"],
                    "F_ang": n129["F"][tau]["auto"]["angvar"]}
        out[tau] = {
            "med_bow_U": round(float(np.median(bu)), 5),
            "med_bow_D10": round(float(np.median(bd)), 5),
            "med_bow_F": round(float(np.median(bf)), 5),
            "med_ang_U": round(float(np.median(au)), 5),
            "med_ang_D10": round(float(np.median(ad)), 5),
            "med_ang_F": round(float(np.median(af)), 5),
            "closer_to_U_bow": closer_bow,
            "closer_to_U_ang": closer_ang,
            "informative_n": int(info.sum()),
            "informative_closer_bow": cb_i,
            "informative_closer_ang": ca_i,
            "ncc_med_FD10": round(float(np.median(sf)), 4),
            "ncc_med_UD10": round(float(np.median(su)), 4),
            "ncc_FD10_gt_UD10": int((sf > su).sum()),
            "ncc_n": len(pids),
            "outside_med": round(float(np.median(outs)), 4),
            "outside_max": round(float(outs.max()), 4),
            "Foto00129": e129}
        print(f"[{tau}] bow med U={out[tau]['med_bow_U']} "
              f"D10={out[tau]['med_bow_D10']} F={out[tau]['med_bow_F']} | "
              f"ang med U={out[tau]['med_ang_U']} "
              f"D10={out[tau]['med_ang_D10']} F={out[tau]['med_ang_F']}",
              flush=True)
        print(f"[{tau}] closer-to-U: bow {closer_bow}/{len(bf)}, "
              f"ang {closer_ang}/{len(af)} | outside med "
              f"{out[tau]['outside_med']} max {out[tau]['outside_max']}",
              flush=True)
        s129 = None
        if "agn1918/Foto00129" in pids:
            j = pids.index("agn1918/Foto00129")
            s129 = {"s_FD": round(float(sf[j]), 4),
                    "s_UD": round(float(su[j]), 4)}
        print(f"[{tau}] Foto00129 {e129} NCC {s129}", flush=True)
        print(f"[{tau}] informative(|U-D10|>med, n={int(info.sum())}): "
              f"closer-to-U bow {cb_i}, ang {ca_i} | NCC med "
              f"F-D10 {float(np.median(sf)):.3f} vs U-D10 "
              f"{float(np.median(su)):.3f}; F-D10>U-D10 "
              f"{int((sf > su).sum())}/{len(pids)}", flush=True)
    fr = np.array([c3[p]["F_reg"] for p in c3])
    dr = np.array([c3[p]["D10_reg"] for p in c3])
    out["C3"] = {
        "n": len(c3), "F_reg_max": round(float(fr.max()), 4),
        "D10_reg_max": round(float(dr.max()), 4),
        "F_reg_med": round(float(np.median(fr)), 4),
        "D10_reg_med": round(float(np.median(dr)), 4),
        "worse_than_D10": sorted(
            p for p in c3 if c3[p]["F_reg"] > c3[p]["D10_reg"] + 0.01),
        "per_photo": {p: {k: round(v, 4) for k, v in c3[p].items()}
                      for p in c3}}
    print(f"C3 n={len(c3)} F_reg med/max "
          f"{out['C3']['F_reg_med']}/{out['C3']['F_reg_max']} vs D10 "
          f"{out['C3']['D10_reg_med']}/{out['C3']['D10_reg_max']}",
          flush=True)
    print(f"C3 worse-than-D10(+0.01): {out['C3']['worse_than_D10']}",
          flush=True)
    (T30 / "final2_eval.json").write_text(json.dumps(out, indent=1))
    if sheet is not None:
        build_sheet(sheet, taus[0])
    return 0


def build_sheet(sheet, tau):
    from PIL import Image, ImageDraw
    CW = 520
    rows = []
    for pid in SHEET12:
        short, stem = pid.split("/", 1)
        cells = [UP / short / f"{stem}_warp.png",
                 D10W / short / f"{stem}_dewarped.png",
                 WORK / tau / short / f"{stem}_dewarped.png"]
        ims = []
        for c in cells:
            im = Image.open(c).convert("RGB")
            im = im.resize((CW, int(round(im.height * CW / im.width))))
            ims.append(im)
        h = max(i.height for i in ims)
        row = Image.new("RGB", (CW * 3, h + 18), (0, 0, 0))
        dr = ImageDraw.Draw(row)
        dr.text((4, 2), f"{pid} | U | D10(v1_m10) | F({tau})",
                fill=(255, 255, 0))
        for j, im in enumerate(ims):
            row.paste(im, (j * CW, 18))
        rows.append(row)
    W = CW * 3
    full = Image.new("RGB", (W, sum(r.height for r in rows)), (0, 0, 0))
    y = 0
    for r in rows:
        full.paste(r, (0, y))
        y += r.height
    if full.width > 1600:
        full = full.resize((1600, int(round(full.height * 1600 / full.width))))
    full.save(sheet, quality=88)
    print(f"sheet {full.size} -> {sheet}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
