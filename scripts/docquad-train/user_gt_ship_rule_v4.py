#!/usr/bin/env python3
"""Score the T24 v4 corner probe (UserGtShipRuleTest.probeV4 output).

Same harm semantics as user_gt_ship_rule_jvm.py (poly_metrics on the GT
quad): per level L1-L5 x type, applied/correct-IoU>=0.90/harm>3%/harm>1%,
grouped by eval set + pooled. Compares cfgs v3_ship (baseline) vs v4
(and legacy for context). Ship rule: no level x type harm (h3, h1)
increase vs shipped v3+v3 table on held-out data, and clearly more
applied/correct crops on fabric/patterned photos (AGN 1917 87/93/96/97
class + AGN 1919).

Usage: venv/bin/python scripts/docquad-train/user_gt_ship_rule_v4.py rows.jsonl
English code/comments. No app code changes.
"""
from __future__ import annotations

import collections
import json
import sys
from pathlib import Path

sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench")
from score import poly_metrics  # noqa: E402

ROOT = "/tmp/entropia-ml/user_gt"
TYPES = ["spread", "single", "cover", "stack", "newspaper", "other", "receipt"]


def main() -> int:
    rows = [json.loads(l) for l in open(sys.argv[1])]
    gt: dict[str, tuple] = {}

    def getgt(r):
        s, i = r["gid"].split(":", 1)
        if r["gid"] not in gt:
            g = json.load(open(f"{ROOT}/{s}/images/{i}.json"))
            gt[r["gid"]] = (g["corners"], g["page_w"], g["page_h"])
        return gt[r["gid"]]

    cells: dict = collections.defaultdict(
        lambda: dict(n=0, app=0, ok=0, h1=0, h3=0, bad=[], srcs=collections.Counter()))
    for r in rows:
        g, w, h = getgt(r)
        for G in (r["set"], "all"):
            c = cells[(r["cfg"], G, r["level"], r["type"])]
            c["n"] += 1
            if r["quad"] is None:
                continue
            m = poly_metrics(g, r["quad"], w, h)
            c["app"] += 1
            c["srcs"][r["src"]] += 1
            if m["iou"] >= 0.90:
                c["ok"] += 1
            if m["content_loss"] > 0.01:
                c["h1"] += 1
            if m["content_loss"] > 0.03:
                c["h3"] += 1
            if m["content_loss"] > 0.03:
                c["bad"].append((r["gid"], round(m["content_loss"], 4),
                                 round(m["iou"], 3), r["src"]))

    def cell(c):
        return f"a{c['app']} ok{c['ok']} h3={c['h3']} h1={c['h1']}" if c else "-"

    sets = sorted({r["set"] for r in rows}) + ["all"]
    for G in sets:
        print(f"\n=== {G} ===")
        for lv in range(1, 6):
            for cfg in ("v3_ship", "legacy", "v4"):
                line = f"L{lv} {cfg:8s}"
                for t in TYPES:
                    c = cells.get((cfg, G, lv, t))
                    if c:
                        line += f" | {t}[n{c['n']}] {cell(c)}"
                print(line)
    # Ship-rule harm check: v4 vs v3_ship per level x type on non-1919 sets.
    print("\n=== SHIP-RULE harm check (v4 vs v3_ship, held-out sets, no 1919) ===")
    harm_sets = [s for s in sets if s not in ("all", "agn1919_eval")]
    bad = 0
    for lv in range(1, 6):
        for t in TYPES:
            h3b = h1b = h3v = h1v = 0
            nb = nv = 0
            for s in harm_sets:
                b = cells.get(("v3_ship", s, lv, t))
                v = cells.get(("v4", s, lv, t))
                if b:
                    h3b += b["h3"]
                    h1b += b["h1"]
                    nb += b["n"]
                if v:
                    h3v += v["h3"]
                    h1v += v["h1"]
                    nv += v["n"]
            if nb == 0 and nv == 0:
                continue
            flag = ""
            if h3v > h3b or h1v > h1b:
                flag = "  <-- HARM INCREASE"
                bad += 1
            print(f"L{lv} {t:10s} v3: h3={h3b} h1={h1b} (n={nb}) "
                  f"v4: h3={h3v} h1={h1v} (n={nv}){flag}")
    # Fabric class + 1919 applied/correct summary.
    print("\n=== fabric/patterned applied+correct (L5) ===")
    for G in ("agn1917_eval", "agn1918_eval", "agn1919_eval"):
        for cfg in ("v3_ship", "v4"):
            tot_a = tot_o = tot_n = 0
            for t in TYPES:
                c = cells.get((cfg, G, 5, t))
                if c:
                    tot_a += c["app"]
                    tot_o += c["ok"]
                    tot_n += c["n"]
            print(f"{G} {cfg:8s} L5 applied {tot_a}/{tot_n} ok {tot_o}")
    print(f"\nHARM-CHECK: {'FAIL' if bad else 'PASS'} ({bad} regressions)")
    return 1 if bad else 0


if __name__ == "__main__":
    raise SystemExit(main())
