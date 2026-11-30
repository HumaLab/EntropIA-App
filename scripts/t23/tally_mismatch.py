#!/usr/bin/env python3
"""T23: T22 no-worsen rule measured ALSO on orientation-mismatched photos.

For each photo the tilt metric maps the user GT quad into the app output
frame; on orientation-mismatched photos the residual tilt sits near
+-90/180 (not a fine-tilt signal), but a straighten regression there would
still show as a worsened residual. This script reports, for the matched
base/new probe pair, the worsened>0.5deg counts separately for the
orientation-ok bucket (the T22 rule) and the orientation-mismatched bucket
(the T23 advisory), per path (classic/both) and overall.

Usage: tally_mismatch.py <base.jsonl> <new.jsonl> [--details]
"""
import json
import sys

sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/deskew")
from tilt_metric import map_gt_to_output, tilt_of  # noqa: E402


def rows_of(path):
    out = {}
    for ln in open(path):
        ln = ln.strip()
        if not ln:
            continue
        r = json.loads(ln)
        den_x = float((r["dw"] - 1) * r["stride"])
        den_y = float((r["dh"] - 1) * r["stride"])
        gt = [(p[0], p[1]) for p in r["gt"]]
        uid = (r["set"], r["id"])
        for tag in ("classic", "both"):
            q = r[f"{tag}_quad"]
            st = float(r[f"{tag}_str"] or 0.0)
            rot = int(r[f"{tag}_rot"] or 0)
            qn = [(p[0] / den_x, p[1] / den_y) for p in q] if q is not None else None
            pts, _, _ = map_gt_to_output(gt, qn, den_x, den_y, rot, st)
            mean, _ = tilt_of(pts, rot)
            out[(uid, tag)] = {
                "tilt": mean,
                "ok": (rot % 360) == (int(r["user_rot"]) % 360),
                "str": st,
            }
    return out


def main():
    base_p, new_p = sys.argv[1], sys.argv[2]
    details = "--details" in sys.argv
    base, new = rows_of(base_p), rows_of(new_p)
    assert set(base) == set(new), "probe photo sets differ"
    for bucket in ("ok", "mismatched"):
        sel = [k for k in sorted(base)
               if (base[k]["ok"] and new[k]["ok"]) == (bucket == "ok")
               and base[k]["tilt"] is not None and new[k]["tilt"] is not None]
        n_viol = 0
        worst = []
        for k in sel:
            d = abs(new[k]["tilt"]) - abs(base[k]["tilt"])
            if d > 0.5:
                n_viol += 1
                worst.append((k, base[k]["tilt"], new[k]["tilt"],
                              base[k]["str"], new[k]["str"]))
        print(f"bucket={bucket} n={len(sel)} worsened_gt_0.5deg={n_viol}")
        if details:
            for k, ab, an, sb, sn in sorted(worst, key=lambda r: -(abs(r[2]) - abs(r[1])))[:15]:
                print(f"  {k[0]}:{k[1]} {k[2]} {ab:+.2f}->{an:+.2f} "
                      f"str {sb:+.2f}->{sn:+.2f}")


if __name__ == "__main__":
    main()
