#!/usr/bin/env python3
"""T22 ship-rule check: per-photo |tilt| base (0.1.11) vs new, orientation
and crop invariance, >1deg share. Usage:
  compare.py <base.jsonl> <new.jsonl> [--details]
Ship rule: no photo worsens by >0.5 deg; >1deg share clearly drops;
orientation outcomes unchanged; crops unchanged (quad identical).
"""
import json
import sys

sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/deskew")
from tilt_metric import map_gt_to_output, tilt_of  # noqa: E402


def rows_of(path):
    rows = {}
    for ln in open(path):
        ln = ln.strip()
        if not ln:
            continue
        r = json.loads(ln)
        den_x = float((r["dw"] - 1) * r["stride"])
        den_y = float((r["dh"] - 1) * r["stride"])
        gt = [(p[0], p[1]) for p in r["gt"]]
        user_rot = int(r["user_rot"])
        for tag in ("classic", "both"):
            q = r[f"{tag}_quad"]
            rot = int(r[f"{tag}_rot"])
            st = float(r[f"{tag}_str"])
            qn = [(p[0] / den_x, p[1] / den_y) for p in q] if q is not None else None
            pts, _, _ = map_gt_to_output(gt, qn, den_x, den_y, rot, st)
            mean, det = tilt_of(pts, rot)
            rows[(r["id"], tag)] = {
                "tilt": mean,
                "orient_ok": (rot % 360) == (user_rot % 360),
                "has_quad": q is not None,
                "rot": rot,
                "str": st,
                "quad": q,
                "scope": r.get("both_scope") if tag == "both" else None,
                "osrc": r.get("both_osrc") if tag == "both" else None,
                "csrc": r.get("both_src") if tag == "both" else None,
                "method": None,
            }
    return rows


def main():
    base_p, new_p = sys.argv[1], sys.argv[2]
    details = "--details" in sys.argv
    base = rows_of(base_p)
    new = rows_of(new_p)
    assert set(base) == set(new), "photo sets differ"
    viol = []
    n_base_over1 = n_new_over1 = n_valid = 0
    orient_changes = []
    crop_changes = []
    for key in sorted(base):
        b, n_ = base[key], new[key]
        if b["rot"] != n_["rot"] or b.get("scope") != n_.get("scope") or b.get("osrc") != n_.get("osrc"):
            orient_changes.append((key, b["rot"], n_["rot"], b.get("scope"), n_.get("scope")))
        if json.dumps(b["quad"]) != json.dumps(n_["quad"]):
            crop_changes.append(key)
        if not (b["orient_ok"] and n_["orient_ok"]):
            continue
        if b["tilt"] is None or n_["tilt"] is None:
            continue
        n_valid += 1
        ab, an = abs(b["tilt"]), abs(n_["tilt"])
        n_base_over1 += ab > 1.0
        n_new_over1 += an > 1.0
        d = an - ab
        if d > 0.5:
            viol.append((key, ab, an, b["str"], n_["str"]))
        if details and (ab > 1.0 or an > 1.0):
            print(f"  {key[0]}:{key[1]} base={ab:.2f}(str={b['str']:+.2f}) "
                  f"new={an:.2f}(str={n_['str']:+.2f})")
    print(f"valid={n_valid} over1: base={n_base_over1} new={n_new_over1}")
    print(f"worsened>0.5: {len(viol)}")
    for key, ab, an, sb, sn in viol:
        print(f"  VIOL {key[0]}:{key[1]} {ab:.2f}->{an:.2f} str {sb:+.2f}->{sn:+.2f}")
    print(f"orientation changes: {len(orient_changes)}")
    for c in orient_changes[:10]:
        print(f"  ORIENT {c}")
    print(f"crop(quad) changes: {len(crop_changes)}")
    for c in crop_changes[:10]:
        print(f"  CROP {c}")


if __name__ == "__main__":
    main()
