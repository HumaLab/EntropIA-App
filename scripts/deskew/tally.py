#!/usr/bin/env python3
"""Final T22 tally: per-photo GT tilt base vs new, with fix/improve/viol buckets."""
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
            # NOTE: TiltProbeTest stores straighten in '<tag>_str'.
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
                "method": r.get(f"{tag}_method"),
            }
    return out


def main():
    base_p, new_p = sys.argv[1], sys.argv[2]
    base, new = rows_of(base_p), rows_of(new_p)
    assert set(base) == set(new)
    fixed, improved, worsened, viol = [], [], [], []
    n_valid = n_over1_base = n_over1_new = 0
    for k in sorted(base):
        b, n = base[k], new[k]
        if not (b["ok"] and n["ok"]) or b["tilt"] is None or n["tilt"] is None:
            continue
        ab, an = abs(b["tilt"]), abs(n["tilt"])
        n_valid += 1
        n_over1_base += ab > 1.0
        n_over1_new += an > 1.0
        d = an - ab
        if d > 0.5:
            viol.append((k, ab, an, b["str"], n["str"], n["method"]))
        elif ab > 1.0 >= an:
            fixed.append((k, ab, an, n["str"], n["method"]))
        elif d <= -0.3:
            improved.append((k, ab, an, n["str"], n["method"]))
    print(f"valid={n_valid} over1: base={n_over1_base} new={n_over1_new}")
    print(f"FIXED ({len(fixed)}):")
    for k, ab, an, st, m in fixed:
        print(f"  {k[0]}:{k[1]} {ab:.2f}->{an:.2f} str={st:+.2f} {m}")
    print(f"IMPROVED ({len(improved)}):")
    for k, ab, an, st, m in improved:
        print(f"  {k[0]}:{k[1]} {ab:.2f}->{an:.2f} str={st:+.2f} {m}")
    print(f"WORSENED>0.5 ({len(viol)}):")
    for k, ab, an, sb, sn, m in viol:
        print(f"  VIOL {k[0]}:{k[1]} {ab:.2f}->{an:.2f} {sb:+.2f}->{sn:+.2f} {m}")


if __name__ == "__main__":
    main()
