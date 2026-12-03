#!/usr/bin/env python3
"""T30-A4: edge-loss metric, calibration on V0, per-variant report (research).

Loss measure: ink-coverage + edge-density retention in the outer 8% band per
side (warp vs flat resized equal), plus added black-wedge fraction.
Calibrate the decision threshold on V0 (upright_run outputs) against the
user's flat_loss labels; require accuracy >= 0.85, else report failure.

Also: materiality (V0 flat vs variant flat meanAbsDiff) for re-judge
selection, and flatness before/after via auto_gate.auto_metrics (expensive;
only for variants in --flat, default none).

Outputs: /tmp/entropia-ml/t30/margin_eval.json, printed tables.
Usage: python3 -I margin_eval.py [--flat v1_m06] [--threads 0]
"""
from __future__ import annotations

import json
import sys
import time
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from upright_run import load_items  # noqa: E402

T30 = Path("/tmp/entropia-ml/t30")
RUNS = T30 / "runs_upright"
WORK = T30 / "runs_margin" / "_work"
LABELS = json.load(open(T30 / "pair_labels.json"))
VARIANTS = ["v0", "v1_m03", "v1_m06", "v1_m10",
            "v2_rep06", "v2_rep10", "v2_gray06", "v2_gray10"]
BAND = 0.08


def side_bands(h, w):
    b = max(int(round(BAND * w)), 1)
    c = max(int(round(BAND * h)), 1)
    return {"L": (slice(None), slice(0, b)), "R": (slice(None), slice(w - b, w)),
            "T": (slice(0, c), slice(None)), "B": (slice(h - c, h), slice(None))}


def feats_for(warp_bgr, flat_bgr) -> dict:
    """Edge content-retention: share of each image's own ink living in the
    outer 8% bands (per-image Otsu, self-normalizing against UVDoc tone
    shifts). drop_s > 0 means the flat moved ink out of side s."""
    h, w = warp_bgr.shape[:2]
    if flat_bgr.shape[:2] != (h, w):
        flat_bgr = cv2.resize(flat_bgr, (w, h), interpolation=cv2.INTER_AREA)
    gw = cv2.cvtColor(warp_bgr, cv2.COLOR_BGR2GRAY)
    gf = cv2.cvtColor(flat_bgr, cv2.COLOR_BGR2GRAY)
    thr_w, _ = cv2.threshold(gw, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    thr_f, _ = cv2.threshold(gf, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
    iw, inf_ = (gw < thr_w), (gf < thr_f)
    tot_w, tot_f = float(iw.sum()), float(inf_.sum())
    drops = {}
    for s, sl in side_bands(h, w).items():
        if tot_w < 1 or float(iw[sl].sum()) < 0.002 * tot_w:
            continue
        share_w = float(iw[sl].sum()) / tot_w
        share_f = float(inf_[sl].sum()) / max(1.0, tot_f)
        drops[s] = share_w - share_f
    drop = max(drops.values()) if drops else 0.0
    ew = cv2.Canny(gw, 50, 150) > 0
    ef = cv2.Canny(gf, 50, 150) > 0
    etot_w, etot_f = float(ew.sum()), float(ef.sum())
    edrops = {}
    for s, sl in side_bands(h, w).items():
        if etot_w < 1 or float(ew[sl].sum()) < 0.002 * etot_w:
            continue
        edrops[s] = (float(ew[sl].sum()) / etot_w
                     - float(ef[sl].sum()) / max(1.0, etot_f))
    edrop = max(edrops.values()) if edrops else 0.0
    blk = lambda im: float((im < 8).all(-1).mean())  # noqa: E731
    black_add = max(0.0, blk(flat_bgr) - blk(warp_bgr))
    return {"drop": drop, "drops": drops, "edrop": edrop,
            "black_add": black_add, "n_sides": len(drops),
            "score": max(drop, edrop) + black_add}


def flat_path(variant, short, stem):
    if variant == "v0":
        return RUNS / short / f"{stem}_dewarped.png"
    return WORK / variant / short / f"{stem}_dewarped.png"


def main() -> int:
    do_flat = []
    for i, a in enumerate(sys.argv[1:]):
        if a == "--flat":
            do_flat = sys.argv[2 + i].split(",")
    items = load_items(["agn1912_eval", "agn1915_eval", "agn1917_eval",
                        "agn1918_eval", "capturas_eval", "agn1919_eval"])
    # --- features for V0 + all variants ---
    rows = []
    t_all = time.perf_counter()
    for mi, it in enumerate(items):
        short = it["set"][:-5]
        pid = f"{short}/{it['id']}"
        warp = cv2.imread(str(RUNS / short / f"{it['id']}_warp.png"))
        if warp is None:
            continue
        lab = LABELS.get(pid, {})
        truth = bool(lab.get("flat_loss"))
        rec = {"id": pid, "truth": truth,
               "verdict": lab.get("verdict", "?"), "feats": {}}
        for v in VARIANTS:
            p = flat_path(v, short, it["id"])
            fl = cv2.imread(str(p))
            if fl is None:
                rec["feats"][v] = None
                continue
            rec["feats"][v] = feats_for(warp, fl)
        # materiality later; store v0-vs-best diff in second pass
        rows.append(rec)
        if (mi + 1) % 25 == 0:
            print(f"  feats {mi + 1}/{len(items)}", flush=True)
    print(f"feats done in {time.perf_counter() - t_all:.0f}s", flush=True)
    # --- calibrate on V0 ---
    best = None
    for T in [round(0.01 + x * 0.005, 3) for x in range(0, 24)]:
        tp = fp = tn = fn = 0
        for r in rows:
            f = r["feats"]["v0"]
            if f is None:
                continue
            pred = f["score"] >= T
            if pred and r["truth"]:
                tp += 1
            elif pred:
                fp += 1
            elif r["truth"]:
                fn += 1
            else:
                tn += 1
        acc = (tp + tn) / max(1, tp + fp + tn + fn)
        prec = tp / max(1, tp + fp)
        rec_ = tp / max(1, tp + fn)
        tag = ""
        if best is None or acc > best[0]:
            best = (acc, T, tp, fp, tn, fn, prec, rec_)
            tag = " *"
        print(f"T={T:.2f} acc={acc:.3f} P={prec:.2f} R={rec_:.2f} "
              f"tp={tp} fp={fp} tn={tn} fn={fn}{tag}")
    acc, T, tp, fp, tn, fn, prec, rec_ = best
    print(f"CALIBRATED T={T:.2f} acc={acc:.3f} P={prec:.2f} R={rec_:.2f} "
          f"{'PASS>=0.85' if acc >= 0.85 else 'FAIL<0.85'}", flush=True)
    # --- per-variant predicted loss rates ---
    loss_ids = [r["id"] for r in rows if r["truth"]]
    better_ids = [r["id"] for r in rows
                  if r["verdict"] == "flat_better"]
    print(f"n_loss={len(loss_ids)} n_better={len(better_ids)} n_all={len(rows)}")
    summary = {"threshold": T, "calibration": {
        "acc": round(acc, 3), "P": round(prec, 3), "R": round(rec_, 3),
        "tp": tp, "fp": fp, "tn": tn, "fn": fn,
        "pass": bool(acc >= 0.85)}, "variants": {}}
    by_id = {r["id"]: r for r in rows}
    for v in VARIANTS:
        def rate(ids):
            dd = [by_id[i] for i in ids if by_id[i]["feats"][v] is not None]
            return sum(1 for r in dd if r["feats"][v]["score"] >= T) / max(1, len(dd))
        rl, rb, ra = rate(loss_ids), rate(better_ids), rate(list(by_id))
        print(f"{v}: pred-loss on user-loss={rl:.2f} on user-better={rb:.2f} "
              f"on all={ra:.2f}")
        summary["variants"][v] = {"loss_set": round(rl, 3),
                                  "better_set": round(rb, 3),
                                  "all": round(ra, 3)}
    # --- materiality: |V0flat - variant flat| meanAbsDiff ---
    v0cache = {}
    for v in VARIANTS[1:]:
        diffs = []
        for r in rows:
            short, stem = r["id"].split("/", 1)
            a = v0cache.get(r["id"])
            if a is None:
                a = cv2.imread(str(RUNS / short / f"{stem}_dewarped.png"),
                               cv2.IMREAD_GRAYSCALE)
                v0cache[r["id"]] = a
            b = cv2.imread(str(flat_path(v, short, stem)),
                           cv2.IMREAD_GRAYSCALE)
            if a is None or b is None:
                continue
            if b.shape != a.shape:
                b = cv2.resize(b, (a.shape[1], a.shape[0]),
                               interpolation=cv2.INTER_AREA)
            # shift-robust: compare at 160px
            s = 160 / max(a.shape)
            aS = cv2.resize(a, (max(1, int(round(a.shape[1] * s))),
                                max(1, int(round(a.shape[0] * s)))))
            bS = cv2.resize(b, (aS.shape[1], aS.shape[0]))
            diffs.append(float(np.abs(aS.astype(int) - bS.astype(int)).mean()))
        diffs.sort()
        summary["variants"][v]["matdiff_mean"] = round(float(np.mean(diffs)), 2)
        summary["variants"][v]["matdiff_p50"] = round(float(diffs[len(diffs) // 2]), 2)
        print(f"{v}: matdiff mean={np.mean(diffs):.2f} p50={diffs[len(diffs)//2]:.2f}")
    json.dump(summary, open(T30 / "margin_eval.json", "w"), indent=1)
    print("wrote margin_eval.json", flush=True)
    # --- flatness (expensive): auto_metrics on variant flats ---
    if do_flat:
        from auto_gate import auto_metrics  # noqa: E402
        ev = {}
        for f in sorted(T30.glob("eval_upright_*.json")):
            for r in json.load(open(f)):
                ev[(r["set"][:-5], r["id"])] = r
        flat_rows = []
        for v in do_flat:
            b_bow = b_aft = n = 0
            for (short, stem), r in ev.items():
                p = flat_path(v, short, stem)
                fl = cv2.imread(str(p))
                if fl is None:
                    continue
                m = auto_metrics(fl)
                flat_rows.append({"id": f"{short}/{stem}", "variant": v,
                                  "bow_before": r["before"]["bow"],
                                  "angvar_before": r["before"]["angvar"],
                                  "nlines_before": r["before"]["nlines"],
                                  "bow_after": m["bow"],
                                  "angvar_after": m["angvar"],
                                  "nlines_after": m["nlines"]})
                b_bow += r["before"]["bow"]
                b_aft += m["bow"]
                n += 1
            print(f"FLAT {v}: mean bow warp={b_bow / n:.4f} "
                  f"flat={b_aft / n:.4f} n={n}", flush=True)
            v_bow = sum(r["after"]["bow"] for r in ev.values()) / len(ev)
            w_bow = sum(r["before"]["bow"] for r in ev.values()) / len(ev)
            print(f"FLAT v0: mean bow warp={w_bow:.4f} flat={v_bow:.4f} "
                  f"n={len(ev)}", flush=True)
        # V0 per-photo after-rows for benefit-rule comparison
        for (short, stem), r in ev.items():
            flat_rows.append({"id": f"{short}/{stem}", "variant": "v0",
                              "bow_before": r["before"]["bow"],
                              "angvar_before": r["before"]["angvar"],
                              "nlines_before": r["before"]["nlines"],
                              "bow_after": r["after"]["bow"],
                              "angvar_after": r["after"]["angvar"],
                              "nlines_after": r["after"]["nlines"]})
        json.dump(flat_rows, open(T30 / "margin_flat.json", "w"))
        print("wrote margin_flat.json", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
