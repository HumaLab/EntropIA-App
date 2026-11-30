#!/usr/bin/env python3
"""T23 candidate evaluation (S5, S6, S8): paper-gated rescue candidates.

Reads the RawDumpT23Test dump (raw classic/model signals, JVM-exact
outset quads, JVM v3_ship/legacy baselines at L1-L5), builds candidate
rows for threshold combos, and scores them with the existing ship-rule
scorer (scripts/docquad-train/user_gt_ship_rule_jvm.py).

Candidates (all require the v3_ship baseline to abstain at that level,
a geometrically valid model quad, and bright-paper support):
- C1 containment-paper: classic present + contained, conf >= T1,
  applied = outset(model, hull outset of the level).
- C2 rescue-paper: classic absent, conf >= T2, applied = outset 1.25 %.
- C3 rescue-wide: classic absent, conf >= T3, applied = outset 2.5 %.

Usage: eval_candidates.py <dump.jsonl> <outdir>
Writes <outdir>/rows_<combo>.jsonl + score tables to stdout.
"""
import json
import math
import os
import subprocess
import sys

REPO = "/home/agustin/OpenCode/EntropIA-App"
VENV_PY = "/tmp/entropia-ml/docquad-train/venv/bin/python"
SCORER = [VENV_PY, f"{REPO}/scripts/docquad-train/user_gt_ship_rule_jvm.py"]

HULL_OUTSET = {1: 2.4, 2: 2.4, 3: 2.4, 4: 1.5, 5: 0.5}
OUTSET_KEY = {2.4: "240", 1.5: "150", 0.5: "50", 1.25: "125", 2.5: "250"}


def outset_px(quad, W, H, pct):
    cx = sum(p[0] for p in quad) / 4
    cy = sum(p[1] for p in quad) / 4
    diag = math.hypot(W, H)
    d = pct / 100 * diag
    out = []
    for x, y in quad:
        vx, vy = x - cx, y - cy
        n = math.hypot(vx, vy)
        if n < 1e-9:
            out.append((x, y))
        else:
            out.append((x + vx / n * d, y + vy / n * d))
    return [(min(max(x, 0), W - 1), min(max(y, 0), H - 1)) for x, y in out]


def main():
    dump_p, outdir = sys.argv[1], sys.argv[2]
    os.makedirs(outdir, exist_ok=True)
    dump = [json.loads(l) for l in open(dump_p) if l.strip()]
    print(f"photos={len(dump)}")

    # Mirror validation: Python outset(1.0) vs the JVM rescue100 quad.
    worst = 0.0
    for r in dump:
        if r["dq_quad"] is None or r["rescue100_quad"] is None:
            continue
        W = max(p[0] for p in r["dq_quad"]) + 1
        H = max(p[1] for p in r["dq_quad"]) + 1
        # Original frame size from the GT sidecar instead of the quad bbox.
        pid = r["gid"].split(":")[1]
        g = json.load(open(f"/tmp/entropia-ml/user_gt/{r['set']}/images/{pid}.json"))
        W, H = g["page_w"], g["page_h"]
        mine = outset_px(r["dq_quad"], W, H, 1.0)
        for a, b in zip(mine, r["rescue100_quad"]):
            worst = max(worst, abs(a[0] - b[0]), abs(a[1] - b[1]))
    print(f"outset-mirror max abs diff vs JVM (px): {worst:.4f}")

    combos = []
    for t1 in (0.10, 0.15):
        combos.append(("C1", {"t1": t1, "pi": 0.80, "pe": 0.50}))
    for t2 in (0.35, 0.40):
        combos.append(("C2", {"t2": t2, "pi": 0.80, "pe": 0.50}))
    for t3 in (0.02, 0.05, 0.10):
        combos.append(("C3", {"t3": t3, "pi": 0.80, "pe": 0.50}))
    # Paper-gate sensitivity around the most promising combo (filled in
    # after the first pass; rerun with --paper to sweep).
    if "--paper" in sys.argv:
        for pi in (0.70, 0.90):
            for pe in (0.30, 0.70):
                combos.append(("C1", {"t1": 0.10, "pi": pi, "pe": pe}))

    for variant, th in combos:
        tag = f"{variant}_t{th.get('t1', th.get('t2', th.get('t3')))}_pi{th['pi']}_pe{th['pe']}"
        rows = []
        for r in dump:
            for cfg in ("v3_ship", "legacy"):
                for lv in range(1, 6):
                    b = r["base"][cfg][f"L{lv}"]
                    rows.append({
                        "cfg": cfg, "gid": r["gid"], "set": r["set"],
                        "type": r["type"], "level": lv, "fold": r["fold"],
                        "src": b["src"], "outset": 0.0,
                        "mconf": r["dq_conf"] or 0.0,
                        "iou": r["agree_iou"], "quad": b["quad"],
                    })
            for lv in range(1, 6):
                if r["base"]["v3_ship"][f"L{lv}"]["quad"] is not None:
                    continue
                if r["dq_quad"] is None:
                    continue
                if r["dq_conf"] is None:
                    continue
                # Geometry is decided per variant on the quad that
                # actually applies (the clamped outset quad): the raw
                # model quad may overshoot the frame by a few px.
                pi = r["paper_interior"] or 0.0
                pe = r["paper_exterior"] if r["paper_exterior"] is not None else 1.0
                if pi < th["pi"] or pe > th["pe"]:
                    continue
                quad, src = None, "none"
                if variant == "C1":
                    if r["classic_quad"] is None or not r["contained"]:
                        continue
                    if r["dq_conf"] < th["t1"]:
                        continue
                    key = OUTSET_KEY[HULL_OUTSET[lv]]
                    # The raw model quad may overshoot the frame by a few
                    # px (87: x=-1.4); the clamped outset quad is what
                    # applies, so its geometry decides.
                    if not r["outset_quads"][key]["geom"]:
                        continue
                    quad, src = r["outset_quads"][key]["quad"], "cand-contain-paper"
                elif variant == "C2":
                    if r["classic_quad"] is not None:
                        continue
                    if r["dq_conf"] < th["t2"]:
                        continue
                    if not r["dq_geom_ok"]:
                        continue
                    if not r["outset_quads"]["125"]["geom"]:
                        continue
                    quad, src = r["outset_quads"]["125"]["quad"], "cand-rescue-paper"
                elif variant == "C3":
                    if r["classic_quad"] is not None:
                        continue
                    if r["dq_conf"] < th["t3"]:
                        continue
                    if not r["dq_geom_ok"]:
                        continue
                    if not r["outset_quads"]["250"]["geom"]:
                        continue
                    quad, src = r["outset_quads"]["250"]["quad"], "cand-rescue-wide"
                if quad is None:
                    continue
                rows.append({
                    "cfg": tag, "gid": r["gid"], "set": r["set"],
                    "type": r["type"], "level": lv, "fold": r["fold"],
                    "src": src, "outset": 0.0,
                    "mconf": r["dq_conf"] or 0.0,
                    "iou": r["agree_iou"], "quad": quad,
                })
        rp = os.path.join(outdir, f"rows_{tag}.jsonl")
        with open(rp, "w") as fh:
            for row in rows:
                fh.write(json.dumps(row) + "\n")
        op = os.path.join(outdir, f"score_{tag}.txt")
        res = subprocess.run(SCORER + [rp, op + ".json"], capture_output=True, text=True)
        with open(op, "w") as fh:
            fh.write(res.stdout)
            fh.write(res.stderr)
        print(f"--- {tag}: rows={len(rows)}")
        for line in res.stdout.splitlines():
            if line.startswith("=== ") or "| single" in line or "| stack" in line or "harm" in line.lower():
                print(f"    {line}")
    # Always report the four target photos' fate for the default combos.
    targets = ["agn1917_eval:Foto00087", "agn1917_eval:Foto00093",
               "agn1917_eval:Foto00096", "agn1917_eval:Foto00097"]
    for r in dump:
        if r["gid"] in targets:
            print(f"{r['gid']} classic={r['classic_quad'] is not None} "
                  f"dq_conf={r['dq_conf']} agree={r['agree_iou']} "
                  f"contained={r['contained']} geom={r['dq_geom_ok']} "
                  f"paper_in={r['paper_interior']} paper_ex={r['paper_exterior']}")


if __name__ == "__main__":
    main()
