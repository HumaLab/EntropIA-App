#!/usr/bin/env python3
"""T23 ship-rule check: candidate harm vs v3_ship AND legacy, per level x type.

Usage: check_ship.py <scoredir>
Reads score_*.txt tables, prints per-candidate harm deltas and the fate
of the four patterned-background photos. Ship rule: cand h3/h1 <= v3_ship
h3/h1 AND <= legacy h3/h1 in EVERY (group, level, type) cell.
"""
import glob
import json
import os
import sys


def parse(path):
    cells = {}
    jp = path + ".json"
    data = json.load(open(jp))
    for key, v in data.items():
        cfg, group, lv, t = key.split("|")
        cells[(group, lv, t, cfg)] = (v.get("h3", 0), v.get("h1", 0),
                                      v.get("app", 0), v.get("ok", 0))
    return cells


def main():
    d = sys.argv[1]
    targets = ["agn1917_eval:Foto00087", "agn1917_eval:Foto00093",
               "agn1917_eval:Foto00096", "agn1917_eval:Foto00097"]
    for sp in sorted(glob.glob(os.path.join(d, "score_*.txt"))):
        tag = os.path.basename(sp)[6:-4]
        if tag in ("v3_ship", "legacy"):
            continue
        cells = parse(sp)
        cfgs = {c for (_, _, _, c) in cells}
        cand = [c for c in cfgs if c not in ("v3_ship", "legacy")]
        for c in sorted(cand):
            viol, worse = 0, []
            groups = {(g, l, t) for (g, l, t, _) in cells if _ == c}
            for (g, l, t) in sorted(groups):
                ch3, ch1, capp, cok = cells.get((g, l, t, c), (0, 0, 0, 0))
                v3 = cells.get((g, l, t, "v3_ship"), (0, 0, 0, 0))
                le = cells.get((g, l, t, "legacy"), (0, 0, 0, 0))
                if ch3 > v3[0] or ch3 > le[0] or ch1 > v3[1] or ch1 > le[1]:
                    viol += 1
                    worse.append(f"{g} {l} {t}: cand a{capp} ok{cok} h3={ch3} h1={ch1} vs v3 h3={v3[0]} h1={v3[1]} vs leg h3={le[0]} h1={le[1]}")
            print(f"{c}: violating cells={viol}")
            for w in worse[:12]:
                print(f"    {w}")
        # Target fates from the rows file.
        rp = os.path.join(d, f"rows_{tag}.jsonl")
        if os.path.isfile(rp):
            got = {}
            for line in open(rp):
                r = json.loads(line)
                if r["gid"] in targets and r["cfg"] == tag:
                    got.setdefault(r["gid"], {})[r["level"]] = r["quad"] is not None
            for t in targets:
                lv = got.get(t, {})
                cropped = [l for l in range(1, 6) if lv.get(l)]
                print(f"  {t.split(':')[1]} cropped at L{cropped if cropped else 'none'}")


if __name__ == "__main__":
    main()
