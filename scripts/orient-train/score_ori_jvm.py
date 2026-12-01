#!/usr/bin/env python3
"""Score the T24 orientation probe (UserGtShipRuleTest.orientationProbe).

Semantics (to-apply convention; expected = rot_warped):
  correct: rotation == expected
  harm:    rotation != 0 and rotation != expected (wrong rotation applied)
  missed:  rotation == 0 and expected != 0 (no rotation when one was needed)
True negatives (both 0) count as correct.

Reports per cfg (current vs candidate): correct / harm / missed overall,
per set, and on AGN 1919; plus the neural-vote calibration sweep around
the 0.85 neural-alone gate (accuracy/coverage on the raw neural vote).
Ship rule: harm not above current, missed clearly lower; calibration
around 0.85 reported.

Usage: venv/bin/python scripts/orient-train/score_ori_jvm.py rows.jsonl
English code/comments. No app code changes.
"""
from __future__ import annotations

import collections
import json
import sys

THRESHOLDS = [0.5, 0.6, 0.7, 0.75, 0.8, 0.85, 0.9, 0.92, 0.95]


def main() -> int:
    rows = [json.loads(l) for l in open(sys.argv[1])]
    print(f"rows: {len(rows)}")
    # Dedupe: same (cfg,gid,level) may repeat? keep first.
    seen = set()
    uniq = []
    for r in rows:
        k = (r["cfg"], r["gid"], r["level"])
        if k in seen:
            continue
        seen.add(k)
        uniq.append(r)
    rows = uniq
    sets = sorted({r["set"] for r in rows})
    for level in sorted({r["level"] for r in rows}):
        print(f"\n=== level {level} ===")
        for cfg in ("current", "candidate"):
            tot = cor = harm = miss = 0
            per_set = collections.defaultdict(lambda: [0, 0, 0, 0])
            for r in rows:
                if r["cfg"] != cfg or r["level"] != level:
                    continue
                tot += 1
                ok = r["rotation"] == r["expected"]
                h = (not ok) and r["rotation"] != 0
                m = (not ok) and r["rotation"] == 0
                cor += ok
                harm += h
                miss += m
                s = per_set[r["set"]]
                s[0] += 1
                s[1] += ok
                s[2] += h
                s[3] += m
            print(f"{cfg:10s} n={tot} correct={cor} harm={harm} missed={miss}")
            for s in sets:
                t, c, h, m = per_set.get(s, (0, 0, 0, 0))
                if t:
                    print(f"  {s:15s} n={t} correct={c} harm={h} missed={m}")
    # Calibration sweep on the raw neural vote (neural/nprob fields).
    print("\n=== neural-vote calibration (raw vote, all levels pooled) ===")
    for cfg in ("current", "candidate"):
        votes = [(r["neural"], r["nprob"], r["expected"])
                 for r in rows if r["cfg"] == cfg and r["neural"] is not None]
        print(f"-- {cfg}: votes={len(votes)}")
        for thr in THRESHOLDS:
            acc = [1 if v == e else 0 for v, p, e in votes if p >= thr]
            a = (sum(acc) / len(acc)) if acc else float("nan")
            print(f"  thr={thr:.2f} accepted {len(acc)}/{len(votes)} "
                  f"cov={len(acc)/max(1,len(votes)):.3f} acc={a:.3f}")
        cr = [p for v, p, e in votes if v == e]
        cw = [p for v, p, e in votes if v != e]
        import statistics
        print(f"  mean prob correct={statistics.mean(cr):.3f} (n={len(cr)}) "
              f"wrong={statistics.mean(cw):.3f} (n={len(cw)})" if cr and cw else "  n/a")
    # Ship-rule verdict at the production levels.
    print("\n=== SHIP-RULE (candidate vs current) ===")
    bad = 0
    for level in sorted({r["level"] for r in rows}):
        for G in (sets + ["agn1919_eval"] if "agn1919_eval" not in sets else sets):
            acc = {}
            for cfg in ("current", "candidate"):
                sel = [r for r in rows if r["cfg"] == cfg and r["level"] == level
                       and (G == "all" or r["set"] == G)]
                h = sum(1 for r in sel if r["rotation"] != 0 and r["rotation"] != r["expected"])
                m = sum(1 for r in sel if r["rotation"] == 0 and r["expected"] != 0)
                acc[cfg] = (h, m, len(sel))
            hc, mc, nc = acc["current"]
            hn, mn, nn = acc["candidate"]
            flag = ""
            if hn > hc:
                flag = "  <-- HARM INCREASE"
                bad += 1
            print(f"L{level} {G:15s} current h={hc} m={mc} (n={nc}) "
                  f"cand h={hn} m={mn} (n={nn}){flag}")
    print(f"\nHARM-CHECK: {'FAIL' if bad else 'PASS'} ({bad} regressions)")
    return 1 if bad else 0


if __name__ == "__main__":
    raise SystemExit(main())
