#!/usr/bin/env python3
"""Diagnose WHERE silent-fallback harm comes from (English code/comments).

For selected (level, S, C) cells lists every silent-new crop with set,
type, classic/DQ confidences, IoU, content loss, excess background;
also lists the motivating profile (DQ silent + classic present but
production abstains) and what each gate does to it.
"""
from __future__ import annotations

import sys

sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")
sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/crop-check")
from preset_sweep import load_all, precompute_cd  # noqa: E402
from silent_fallback import (  # noqa: E402
    precompute_silent, silent_quad, PRESETS, HULL_H)
from score import poly_metrics  # noqa: E402

CELLS = [(3, 0.05, 0.80), (3, 0.10, 0.80), (3, 0.05, 0.65), (5, 0.05, 0.80)]


def cds(r):
    cd = r.get("_cd", float("nan"))
    return f"{cd:.3f}" if cd == cd else "nan"


def main():
    recs = load_all()
    precompute_cd(recs)
    precompute_silent(recs)
    print("== motivating profile: dc<0.15, cc>=0.60, recorded abstains ==")
    mot = [r for r in recs if r["dc"] < 0.15 and r["cc"] >= 0.60
           and r["cq"] is not None and r["pq"] is None]
    print(f"n={len(mot)}")
    for r in sorted(mot, key=lambda x: x["id"]):
        print("  " + r["id"] + " type=" + r["type"] + " cc="
              + f"{r['cc']:.2f}" + " dc=" + f"{r['dc']:.2f}"
              + " cd=" + cds(r))
    for (lv, s, c) in CELLS:
        ag, dq, hi, rt = PRESETS[lv]
        h = HULL_H[lv]
        print(f"== L{lv} S={s:.2f} C={c:.2f} silent-new crops ==")
        rows = []
        for r in recs:
            q, tag = silent_quad(r, ag, dq, hi, rt, h, s, c)
            if tag != "silent":
                continue
            try:
                m = poly_metrics(r["gt"], q, r["w"], r["h"])
            except Exception:
                continue
            rows.append((r, m))
        harm = [x for x in rows if x[1]["content_loss"] > 0.03]
        ok = [x for x in rows if x[1]["iou"] >= 0.90]
        print(f"new={len(rows)} ok90={len(ok)} harm>3%={len(harm)}")
        for (r, m) in sorted(rows, key=lambda x: -x[1]["content_loss"]):
            loss = m["content_loss"]
            if loss > 0.03:
                flag = "HARM"
            elif loss > 0.01:
                flag = "sliver"
            elif m["iou"] >= 0.90:
                flag = "ok"
            else:
                flag = "miss"
            print("  [" + flag + "] " + r["id"] + " " + r["type"]
                  + " cc=" + f"{r['cc']:.2f}" + " dc=" + f"{r['dc']:.2f}"
                  + " cd=" + cds(r) + " iou=" + f"{m['iou']:.3f}"
                  + " loss=" + f"{loss:.3f}"
                  + " xs=" + f"{m['excess_bg']:.3f}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
