#!/usr/bin/env python3
"""T22 diagnosis: per photo, why tilt remains (S5, S8).

(a) quad corners off: app quad edge directions vs GT in the original frame.
(b) no quad (full frame).
(c) skew abstained (straighten 0 with residual tilt).
(d) skew estimated wrong (straighten applied, residual remains).
Usage: diagnose.py <probe.jsonl> [more ...]
"""
import json
import math
import sys

sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/deskew")
from tilt_probe import ASSUMED  # noqa: E402
from tilt_metric import map_gt_to_output, tilt_of, reorder_for_rotation  # noqa: E402


def ang(ax, ay, bx, by, horiz=True):
    if horiz:
        return math.degrees(math.atan2(by - ay, bx - ax))
    return math.degrees(math.atan2(-(bx - ax), by - ay))


def wrap180(v):
    return ((v + 90) % 180) - 90


def main():
    files = sys.argv[1:]
    for f in files:
        print(f"### {f}")
        for ln in open(f):
            r = json.loads(ln)
            if r["both_quad"] is None:
                print(f"  {r['set']}:{r['id']} NO-QUAD both_rot={r['both_rot']} user={r['user_rot']}")
                continue
            g = r["gt"]
            a = r["both_quad"]
            diffs = {}
            for name, i, j, h in [("top", 0, 1, True), ("bot", 3, 2, True),
                                  ("l", 0, 3, False), ("r", 1, 2, False)]:
                ga = wrap180(ang(g[i][0], g[i][1], g[j][0], g[j][1], h))
                aa = wrap180(ang(a[i][0], a[i][1], a[j][0], a[j][1], h))
                diffs[name] = wrap180(aa - ga)
            print(f"  {r['set']}:{r['id']} rot={r['both_rot']}/u={r['user_rot']} "
                  f"str={r['both_str']:+.2f} src={r['both_src']} qdiff=" +
                  ",".join(f"{k}={v:+.2f}" for k, v in diffs.items()))


if __name__ == "__main__":
    main()
