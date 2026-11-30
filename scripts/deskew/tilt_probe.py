#!/usr/bin/env python3
"""T22 probe summarizer: residual tilt from TiltProbeTest JSONL (S5, S6, S8).

Usage:
  tilt_probe.py <label> <file1.jsonl> [file2.jsonl ...] [--details]

Each line: {id, set, dw, dh, stride, gt, user_rot,
            classic_quad, classic_rot, classic_str, classic_reason,
            both_quad, both_rot, both_str, both_src, both_scope, both_osrc}.
"""
import json
import sys

sys.path.insert(0, "/home/agustin/OpenCode/EntropIA-App/scripts/deskew")
from tilt_metric import map_gt_to_output, tilt_of  # noqa: E402

ASSUMED = ("agn1912_eval", "capturas_eval", "agn1915_eval")


def main():
    args = [a for a in sys.argv[1:] if a != "--details"]
    details = "--details" in sys.argv[1:]
    label = args[0]
    files = args[1:]
    lines = []
    for f in files:
        with open(f) as fh:
            lines += [ln for ln in fh.read().splitlines() if ln.strip()]
    rows = []
    for ln in lines:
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
            rows.append({
                "id": f"{r['set']}:{r['id']}", "path": tag,
                "user_rot": user_rot, "app_rot": rot,
                "orient_ok": (rot % 360) == (user_rot % 360),
                "has_quad": q is not None, "straighten": st,
                "tilt": mean, "edges": det,
                "reason": r.get("classic_reason", ""),
                "csrc": r.get("both_src", ""),
            })
    # All 219 photos carry user rotation GT (orient dirs: user-annotated;
    # user_gt dirs: read-from-text, T17). orient_ok = app rot == user rot.
    # Quad photos: output = warp(app quad) -> rotation -> straighten.
    # No-quad photos with correct orientation: output = rotated original;
    # GT tilt there is the shooting tilt F2 (full-frame deskew) targets.
    valid = [row for row in rows
             if row["orient_ok"] and row["tilt"] is not None]
    def stats(sub):
        at = sorted(abs(x["tilt"]) for x in sub)
        if not at:
            return {"n": 0}
        median = at[len(at) // 2] if len(at) % 2 else (at[len(at) // 2 - 1] + at[len(at) // 2]) / 2
        return {
            "n": len(at), "median": median, "mean": sum(at) / len(at),
            "max": max(at), "over1": sum(1 for v in at if v > 1.0),
            "over2": sum(1 for v in at if v > 2.0),
            "nq": sum(1 for x in sub if not x["has_quad"]),
        }
    by_path = {}
    for tag in ("classic", "both"):
        sub = [x for x in valid if x["path"] == tag]
        by_path[tag] = stats(sub)
        q = stats([x for x in sub if x["has_quad"]])
        f = stats([x for x in sub if not x["has_quad"]])
        by_path[tag + "-quad"] = q
        by_path[tag + "-frame"] = f
    nphotos = len({r["id"] for r in rows})
    nmism = len({r["id"] for r in rows if not r["orient_ok"] and r["path"] == "both"})
    print(f"[{label}] photos={nphotos} valid-both={by_path['both'].get('n', 0)} "
          f"valid-classic={by_path['classic'].get('n', 0)} both-mismatch={nmism}")
    for tag in ("classic", "both"):
        for k in (tag, tag + "-quad", tag + "-frame"):
            s = by_path[k]
            if s["n"]:
                print(f"  {k}: n={s['n']} median={s['median']:.2f} mean={s['mean']:.2f} "
                      f"max={s['max']:.2f} >1deg={s['over1']} >2deg={s['over2']}")
    if details:
        for row in sorted([x for x in valid if x["path"] == "both"], key=lambda x: -abs(x["tilt"])):
            e = row["edges"]
            print(f"  {row['id']} tilt={row['tilt']:+.2f} str={row['straighten']:+.2f} "
                  f"rot={row['app_rot']} csrc={row['csrc']} "
                  f"top={e['top']:+.2f} bot={e['bottom']:+.2f} "
                  f"l={e['left']:+.2f} r={e['right']:+.2f}")
    json.dump(rows, open(f"/tmp/entropia-ml/deskew/tilt_{label}.json", "w"), indent=1)


if __name__ == "__main__":
    main()
