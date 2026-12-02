#!/usr/bin/env python3
"""Score the T27 user-table probe (UserGtShipRuleTest.probeV4 output).

Compares the T27 user table ("v4" cfg: the table backing production for
the cb76c2f v4 weights) against the shipped T24 calibration ("v4_ship"
cfg: pinned PRESETS_V4 rows on the same held-out per-fold v4 weights,
v4final on AGN 1919) level by level, plus v3_ship/legacy for context.

Same harm semantics as user_gt_ship_rule_v4.py (poly_metrics on the GT
quad): per level L1-L5 x user type, applied / correct@IoU0.90 / h3
(loss>3%) / h1 (loss>1%) / max loss, and the photo list with loss>3%
(with values). This scorer never gates: T27 is a USER decision, it
reports the measured costs precisely (including whether L3 loses
content beyond what the user accepted in L44).

Usage: venv/bin/python scripts/t27/t27_ship_rule.py rows.jsonl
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
        lambda: dict(n=0, app=0, ok=0, h1=0, h3=0, maxloss=0.0,
                     bad=[], srcs=collections.Counter()))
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
                c["bad"].append((r["gid"], round(m["content_loss"], 4),
                                 round(m["iou"], 3), r["src"]))
            c["maxloss"] = max(c["maxloss"], float(m["content_loss"]))

    def cell(c):
        if not c:
            return "-"
        return (f"a{c['app']} ok{c['ok']} h3={c['h3']} h1={c['h1']} "
                f"max={c['maxloss']:.3f}")

    sets = sorted({r["gid"].split(":")[0] for r in rows}) + ["all"]
    cfgs = ["v4", "v4_ship", "v3_ship", "legacy"]
    for G in sets:
        print(f"\n=== {G} (user table v4 vs shipped v4, v3/legacy context) ===")
        for lv in range(1, 6):
            for cfg in cfgs:
                line = f"L{lv} {cfg:8s}"
                for t in TYPES:
                    c = cells.get((cfg, G, lv, t))
                    if c:
                        line += f" | {t}[n{c['n']}] {cell(c)}"
                print(line)

    print("\n=== DELTA user-table minus shipped-v4 (pooled `all`) ===")
    for lv in range(1, 6):
        for t in TYPES:
            u = cells.get(("v4", "all", lv, t))
            s = cells.get(("v4_ship", "all", lv, t))
            if not u and not s:
                continue
            u = u or dict(app=0, ok=0, h3=0, h1=0)
            s = s or dict(app=0, ok=0, h3=0, h1=0)
            print(f"L{lv} {t:10s} applied {u['app']}-{s['app']}=+{u['app']-s['app']} "
                  f"ok {u['ok']}-{s['ok']}=+{u['ok']-s['ok']} "
                  f"h3 {u['h3']}-{s['h3']}=+{u['h3']-s['h3']} "
                  f"h1 {u['h1']}-{s['h1']}=+{u['h1']-s['h1']}")

    print("\n=== PHOTOS WITH LOSS > 3% (user table, per level, with values) ===")
    for lv in range(1, 6):
        print(f"-- L{lv} user table --")
        seen = False
        for t in TYPES:
            for G in sets:
                if G == "all":
                    continue
                c = cells.get(("v4", G, lv, t))
                if c and c["bad"]:
                    for gid, loss, iou, src in sorted(c["bad"]):
                        print(f"  {gid} type={t} loss={loss} iou={iou} src={src}")
                        seen = True
        if not seen:
            print("  none")
    print("\n=== PHOTOS WITH LOSS > 3% (shipped v4, per level, with values) ===")
    for lv in range(1, 6):
        print(f"-- L{lv} shipped v4 --")
        seen = False
        for t in TYPES:
            for G in sets:
                if G == "all":
                    continue
                c = cells.get(("v4_ship", G, lv, t))
                if c and c["bad"]:
                    for gid, loss, iou, src in sorted(c["bad"]):
                        print(f"  {gid} type={t} loss={loss} iou={iou} src={src}")
                        seen = True
        if not seen:
            print("  none")

    print("\n=== L3 HONESTY (default level: user table vs shipped v4 vs L44 cost) ===")
    for t in TYPES:
        u = cells.get(("v4", "all", 3, t))
        s = cells.get(("v4_ship", "all", 3, t))
        if not u and not s:
            continue
        print(f"single/pooled L3 {t:10s} user: {cell(u)} | shipped: {cell(s)}")
    print("L44 accepted cost: 5 cells with one extra 1.3-1.9% margin shave "
          "(h1, text intact), zero h3 at every level x type. "
          "Any user-table L3 h3, or h1 beyond those photos, is NEW loss "
          "beyond what the user accepted: check the L3 lists above.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
