#!/usr/bin/env python3
"""T23 latency stats (S5, S8): p50/p95/max of per-photo correct() wall time.

Usage: latency_stats.py <label> <file.jsonl> [--details]
Rows: {id,set,classic_ms,both_ms,classic_quad,both_quad,...}.
Splits by quad presence of the measured path (page vs frame path).
"""
import json
import sys


def pct(sorted_vals, p):
    if not sorted_vals:
        return float("nan")
    import math
    idx = min(len(sorted_vals) - 1, max(0, math.ceil(p * len(sorted_vals)) - 1))
    return sorted_vals[idx]


def stats(vals):
    s = sorted(vals)
    n = len(s)
    mean = sum(s) / n if n else float("nan")
    return {
        "n": n, "mean": mean,
        "p50": pct(s, 0.50), "p95": pct(s, 0.95),
        "max": max(s) if s else float("nan"),
    }


def main():
    args = [a for a in sys.argv[1:] if a != "--details"]
    details = "--details" in sys.argv[1:]
    label, path = args[0], args[1]
    rows = [json.loads(l) for l in open(path) if l.strip()]
    print(f"[{label}] photos={len(rows)}")
    for col in ("classic_ms", "both_ms"):
        quad_key = "classic_quad" if col.startswith("classic") else "both_quad"
        all_s = stats([r[col] for r in rows])
        q_s = stats([r[col] for r in rows if r[quad_key]])
        f_s = stats([r[col] for r in rows if not r[quad_key]])
        for name, s in (("all", all_s), ("quad", q_s), ("noquad", f_s)):
            print(f"  {col} {name}: n={s['n']} mean={s['mean']:.1f} "
                  f"p50={s['p50']:.1f} p95={s['p95']:.1f} max={s['max']:.1f}")
    if details:
        for r in sorted(rows, key=lambda r: -r["both_ms"])[:15]:
            print(f"  slow {r['set']}:{r['id']} classic={r['classic_ms']:.1f} "
                  f"both={r['both_ms']:.1f} quad={r['both_quad']} src={r['both_src']} "
                  f"method={r['both_method']}")


if __name__ == "__main__":
    main()
