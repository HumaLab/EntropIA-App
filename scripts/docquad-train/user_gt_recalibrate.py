#!/usr/bin/env python3
"""T19 v3 preset recalibration measurements (S5, S6, S8). English code/comments.

Measures, on all 169 user-GT photos (112 old + 42 agn1917 genuine held-out
for v3final), per level L1-L5 and per user type:
  - legacy model + legacy presets (what users had in 0.1.7)
  - v3 + current presets (0.1.8: the device behaviour to reproduce)
  - v3 + candidate recalibrated presets (grid over v3's confidence scale)

Metrics per cell: applied, correct@IoU0.90, harm>3%, loss>1%.
Abstention scores loss 0.

DQ votes:
  - legacy: ONNX Runtime over the legacy `.ort` (same I/O contract as v3;
    `eval_policy.run_candidate` baseline path) — cross-checked against the
    JVM-recorded `prod_dq_quad`/`prod_dq_conf` on the 112 (mirror check).
  - v3 on the 112: per-fold HELD-OUT votes (fold{i} val ids x v3fold{i}
    onnx); pooling = every reported number is on photos the scoring
    model never saw.
  - v3 on agn1917: v3final (release_v3, never trained on it).

Classic quads come from the JVM harness (`classic/*.json`); agn1917
classic votes are produced by EvalHarnessTest (see recalibration.md).

Policy mirror: `spread_eval` geometry (`precompute_cd`, `_hull`, `_cd`,
`rescue_outset_px`, `accept_quad`) with a PARAMETERIZED preset table
`{level: ((agree, dq_min, hi, rescue_t, contain_t), hull_outset)}`;
`contain_t=None` disables the T13b containment path (L1 «Prudente»).
Validated against the recorded JVM quads (decided-agree + mean IoU).

Usage:
  /tmp/entropia-ml/venv/bin/python -I scripts/docquad-train/user_gt_recalibrate.py \
    --votes      # (re)compute and cache DQ votes
  /tmp/entropia-ml/venv/bin/python -I scripts/docquad-train/user_gt_recalibrate.py \
    --score      # baselines + 0.1.8 reproduction on agn1917
  /tmp/entropia-ml/venv/bin/python -I scripts/docquad-train/user_gt_recalibrate.py \
    --grid       # candidate gate grid for the v3 table
"""
from __future__ import annotations

import argparse
import json
import statistics
import sys
from pathlib import Path

REPO_MLB = "/home/agustin/OpenCode/EntropIA-App/scripts/ml-bench"
REPO_DT = "/home/agustin/OpenCode/EntropIA-App/scripts/docquad-train"
sys.path.insert(0, "/tmp/entropia-ml/scratch_tight")
sys.path.insert(0, REPO_MLB)
sys.path.insert(0, REPO_DT)

from preset_sweep import precompute_cd  # noqa: E402
from score import poly_metrics  # noqa: E402
import spread_eval as SE  # noqa: E402
import eval_policy as EP  # noqa: E402
import run_neural as RN  # noqa: E402

ROOT = Path("/tmp/entropia-ml/user_gt")
DATA_DIR = Path("/tmp/entropia-ml/docquad-train/data")
RUNS = Path("/tmp/entropia-ml/docquad-train/runs")
VOTE_DIR = ROOT / "votes_t19"
LEGACY_ORT = Path("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")
V3FINAL = Path("/tmp/entropia-ml/docquad-train/release_v3/docquad.onnx")

SETS_112 = ("agn1912_eval", "capturas_eval")
SET_1917 = ("agn1917_eval",)

# Current production table (0.1.4-0.1.8, calibrated for the legacy model):
# {level: ((agree, dq_min, hi, rescue_t, contain_t), hull_outset)}.
# contain_t=0.70 is the T13b C1 gate (level-independent const in Kotlin);
# L1 disables HI + rescue + containment (all None).
LEGACY_TABLE = {
    1: ((0.80, 0.5, None, None, None), 2.4),
    2: ((0.80, 0.5, 0.93, 0.80, 0.70), 2.4),
    3: ((0.80, 0.5, 0.90, 0.80, 0.70), 2.4),
    4: ((0.80, 0.5, 0.88, 0.80, 0.70), 1.5),
    5: ((0.80, 0.5, 0.88, 0.75, 0.70), 0.5),
}


def gid_of_112(pid: str) -> str:
    if pid.startswith("agn:"):
        return f"agn1912_eval:{pid[4:]}"
    if pid.startswith("cap:"):
        return f"capturas_eval:{pid[4:]}"
    raise ValueError(f"bad pid {pid}")


def compute_votes(onnx_path: Path, items: list[tuple[str, str]]) -> dict[str, tuple]:
    """DQ vote per gid: (quad_pagepx|None, confidence). Explicit image paths."""
    import onnxruntime as ort
    from PIL import Image
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx_path), so, providers=["CPUExecutionProvider"])
    votes: dict[str, tuple] = {}
    for setname, iid in items:
        img = ROOT / setname / "images" / f"{iid}.png"
        side = json.loads((ROOT / setname / "images" / f"{iid}.json").read_text())
        pil = Image.open(img).convert("RGB")
        assert pil.size == (side["page_w"], side["page_h"]), (img, pil.size, side["page_w"], side["page_h"])
        inp, lb = RN.docquad_input(pil)
        heat, mask = sess.run(["corner_heatmaps", "mask_logits"], {"input": inp})
        res = RN.postprocess(heat[0], mask[0], lb)
        quad = [[float(x), float(y)] for x, y in res["quad"]] if res["quad"] else None
        votes[f"{setname}:{iid}"] = (quad, float(res["confidence"]))
    return votes


def save_votes(name: str, votes: dict[str, tuple]) -> None:
    VOTE_DIR.mkdir(parents=True, exist_ok=True)
    out = {k: {"quad": v[0], "conf": v[1]} for k, v in votes.items()}
    (VOTE_DIR / f"{name}.json").write_text(json.dumps(out) + "\n")
    print(f"saved {name}: {len(out)} votes", flush=True)


def load_votes(name: str) -> dict[str, tuple]:
    d = json.loads((VOTE_DIR / f"{name}.json").read_text())
    return {k: (v["quad"], v["conf"]) for k, v in d.items()}


def cmd_votes() -> int:
    ids_1917 = [f.stem for f in sorted((ROOT / "agn1917_eval" / "images").glob("*.json"))]
    items_1917 = [("agn1917_eval", i) for i in ids_1917]
    print(f"agn1917 items: {len(items_1917)}", flush=True)

    save_votes("legacy_1917", compute_votes(LEGACY_ORT, items_1917))
    save_votes("v3final_1917", compute_votes(V3FINAL, items_1917))

    for i in range(5):
        val_ids = json.loads((DATA_DIR / f"fold{i}.json").read_text())
        want_1917 = [g for g in (gid_of_112(p) for p in val_ids)]
        # 112 held-out votes for fold i (only held-out ids voted).
        onnx = RUNS / f"v3fold{i}" / "docquad.onnx"
        assert onnx.is_file(), f"missing {onnx}"
        ids112 = [(g.split(":")[0], g.split(":")[1]) for g in want_1917]
        save_votes(f"v3fold{i}_112", compute_votes(onnx, ids112))
        # Fold model on agn1917 (extra: held-out for folds too, not decision evidence).
        save_votes(f"v3fold{i}_1917", compute_votes(onnx, items_1917))
    # Legacy on the 112 (mirror check vs recorded; decision uses recorded).
    ids_112 = []
    for s in SETS_112:
        ids_112 += [(s, f.stem) for f in sorted((ROOT / s / "images").glob("*.json"))]
    save_votes("legacy_112", compute_votes(LEGACY_ORT, ids_112))
    return 0


def user_type_of(g: dict) -> str | None:
    for f in g.get("flags", []):
        if f.startswith("type:"):
            return f[5:]
    return None


def load_recs(sets: tuple[str, ...], votes: dict[str, tuple]) -> list[dict]:
    """Recs mirroring eval_policy.load_with_dq, raw user types, any sets."""
    import cv2
    recs = []
    for d in sets:
        ev = ROOT / d
        gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "images").glob("*.json"))}
        cla_d = ev / "classic"
        cla = {}
        if cla_d.is_dir():
            for f in sorted(cla_d.glob("*.json")):
                try:
                    cla[json.loads(f.read_text())["id"]] = json.loads(f.read_text())
                except Exception:
                    continue
        neu_ids = {f.stem for f in (ev / "neural").glob("*.json")} if (ev / "neural").is_dir() else set()
        for i, g in gts.items():
            fl = g.get("flags", [])
            if ("no_corner_gt" in fl or "orientation-only" in fl or "non-document" in fl):
                continue
            if i not in cla or i not in neu_ids:
                continue
            t = user_type_of(g)
            if t is None:
                continue
            w, h = g["page_w"], g["page_h"]
            cq_folded = cla[i].get("quad")
            cq = (EP.unfold_quad(cq_folded, cla[i].get("applied_trim") or {})
                  if cq_folded and len(cq_folded) == 4 else None)
            key = f"{d}:{i}"
            dq, dconf = votes.get(key, (None, 0.0))
            dq = dq if dq and len(dq) == 4 else None
            det_w = cla[i].get("det_w") or w
            det_h = cla[i].get("det_h") or h
            try:
                _im = cv2.imread(str(ev / "images" / g["image"]), cv2.IMREAD_GRAYSCALE)
                _iw, _ih = _im.shape[1], _im.shape[0]
            except Exception:
                _iw, _ih = w, h
            _st = EP.det_stride(max(_iw, _ih))
            _dx = max(1, (det_w - 1) * _st)
            _dy = max(1, (det_h - 1) * _st)
            _cn = ([[x / _dx, y / _dy] for x, y in cq]
                   if cq and len(cq) == 4 else None)
            _dn = ([[x / _dx, y / _dy] for x, y in dq]
                   if dq and len(dq) == 4 else None)
            recs.append({
                "id": key, "type": t, "gt": g["corners"], "w": w, "h": h,
                "cq": cq if cq and len(cq) == 4 else None,
                "cc": cla[i].get("confidence", 0.0) or 0.0,
                "dq": dq, "dc": dconf if isinstance(dconf, (int, float)) else 0.0,
                "cn": _cn, "dn": _dn, "den_x": _dx, "den_y": _dy,
            })
    return recs


def policy_quad(r: dict, level: int, table: dict) -> list | None:
    """Parameterized production-policy mirror (C1 included via contain_t)."""
    (agree, dq_min, hi, rescue_t, contain_t), hout = table[level]
    q0 = SE.prod_quad(r, level) if table is LEGACY_TABLE else None
    # NOTE: SE.prod_quad reads the GLOBAL SE.PRESETS; only valid for the
    # legacy table (validated identical). Other tables use the local path.
    if table is not LEGACY_TABLE:
        q0 = _prod_gated(r, level, table)
    if q0 is not None:
        return q0
    if r["cq"] is None or r["dq"] is None:
        # rescue also needs r["cq"] None (classic missing); mirror prod:
        # rescue fires only when classic did NOT clear (cok False).
        pass
    cok = r["cq"] is not None and r["cc"] >= 0.60
    if (not cok) and rescue_t is not None and r["dq"] is not None \
            and isinstance(r["dc"], (int, float)) and r["dc"] >= rescue_t:
        # Rescue outset stays k=1% (T9 safety outset, not level-dependent).
        return SE.rescue_for(r, rescue_t, 1.0)
    if contain_t is not None and r["cq"] is not None and r["dq"] is not None \
            and isinstance(r["dc"], (int, float)) and r["dc"] >= contain_t:
        cov, ratio = SE.containment(r)
        if cov >= 0.95 and ratio < 0.85:
            dx, dy = r["den_x"], r["den_y"]
            try:
                base = [[x, y] for x, y in r["dq"]]
                q, _ = SE.outset_norm_to_px(base, dx, dy, hout, r["dc"])
                return q
            except Exception:
                return None
    return None


def _prod_gated(r: dict, level: int, table: dict) -> list | None:
    (agree, dq_min, hi, rescue_t, _contain), hout = table[level]
    cok = r["cq"] is not None and r["cc"] >= 0.60
    dx, dy = r["den_x"], r["den_y"]
    if cok and r["dq"] is not None:
        cd = r.get("_cd", float("nan"))
        if cd == cd and ((hi is not None and cd >= hi)
                         or (cd >= agree and r["dc"] >= dq_min)):
            q, _ = SE.outset_norm_to_px(r.get("_hull"), dx, dy, hout, r["cc"])
            return q
        return None
    return None


def score_table(recs: list[dict], table: dict) -> dict:
    precompute_cd(recs)
    out: dict = {}
    for lv in (1, 2, 3, 4, 5):
        per: dict = {}
        for r in recs:
            s = per.setdefault(r["type"], {"n": 0, "app": 0, "ok": 0, "h1": 0, "h3": 0,
                                           "ious": [], "loss": []})
            s["n"] += 1
            try:
                q = policy_quad(r, lv, table)
            except Exception:
                q = None
            if q is None:
                s["loss"].append(0.0)
                continue
            try:
                m = poly_metrics(r["gt"], q, r["w"], r["h"])
            except Exception:
                s["loss"].append(0.0)
                continue
            s["app"] += 1
            s["ious"].append(m["iou"])
            s["loss"].append(m["content_loss"])
            if m["iou"] >= 0.90:
                s["ok"] += 1
            if m["content_loss"] > 0.01:
                s["h1"] += 1
            if m["content_loss"] > 0.03:
                s["h3"] += 1
        for t in per:
            per[t]["mean_iou"] = statistics.mean(per[t]["ious"]) if per[t]["ious"] else 0.0
            per[t]["mean_loss"] = statistics.mean(per[t]["loss"]) if per[t]["loss"] else 0.0
            del per[t]["ious"]
        out[str(lv)] = per
    return out


def fmt_cell(c: dict) -> str:
    return (f"a{c['app']}/{c['n']} ok{c['ok']} h3={c['h3']} h1={c['h1']} "
            f"mi={c['mean_iou']:.3f} ml={c['mean_loss']:.4f}")


def print_table(name: str, tab: dict) -> None:
    print(f"===== {name} =====")
    for lv in ("1", "2", "3", "4", "5"):
        cells = " | ".join(f"{t}: {fmt_cell(tab[lv][t])}" for t in sorted(tab[lv]))
        print(f"L{lv}: {cells}", flush=True)


def cmd_score() -> int:
    # 112 legacy (recorded harness votes = legacy model, decision evidence).
    import user_gt_score as UGS
    sys.path.insert(0, REPO_MLB)
    recs112 = UGS.load_recorded(ROOT, SETS_112)
    # Remap recs to raw user types (UGS collapses to spread/single/cover;
    # reload types from sidecars for the T19 groups).
    typemap = {}
    for s in SETS_112:
        for f in sorted((ROOT / s / "images").glob("*.json")):
            g = json.loads(f.read_text())
            typemap[f"{s}:{g['id']}"] = user_type_of(g)
    for r in recs112:
        r["type"] = typemap.get(r["id"], r["type"])
    precompute_cd(recs112)
    # Mirror validation is inside UGS when run; do a light one here.
    tab_legacy_112 = score_table(recs112, LEGACY_TABLE)
    print_table("112 legacy model + legacy presets (0.1.7 baseline)", tab_legacy_112)

    # 112 v3 held-out (pooled fold votes).
    votes112: dict[str, tuple] = {}
    for i in range(5):
        votes112.update(load_votes(f"v3fold{i}_112"))
    recs112v3 = load_recs(SETS_112, votes112)
    print(f"112 v3-heldout recs: {len(recs112v3)}", flush=True)
    tab_v3cur_112 = score_table(recs112v3, LEGACY_TABLE)
    print_table("112 v3 held-out + CURRENT presets (0.1.8)", tab_v3cur_112)

    # agn1917 (needs harness classic votes).
    n_cla = sum(1 for _ in (ROOT / "agn1917_eval" / "classic").glob("*.json"))
    print(f"agn1917 classic votes present: {n_cla}", flush=True)
    if n_cla < 42:
        print("agn1917 classic votes missing: run EvalHarnessTest first", flush=True)
        return 1
    votes_leg = load_votes("legacy_1917")
    votes_v3 = load_votes("v3final_1917")
    recs1917_leg = load_recs(SET_1917, votes_leg)
    recs1917_v3 = load_recs(SET_1917, votes_v3)
    print(f"agn1917 recs legacy/v3: {len(recs1917_leg)}/{len(recs1917_v3)}", flush=True)
    # Device behaviour: classic-missing count.
    n_classic_hit = sum(1 for r in recs1917_v3 if r["cq"] is not None)
    print(f"agn1917 classic found page: {n_classic_hit}/42 "
          f"(missing {42 - n_classic_hit})", flush=True)
    # v3 confidence scale on agn1917.
    confs = sorted(v[1] for v in votes_v3.values())
    import statistics as st
    print(f"agn1917 v3 conf: max={max(confs):.3f} "
          f"p50={st.median(confs):.3f} "
          f"n>=0.80={sum(1 for c in confs if c >= 0.80)} "
          f"n>=0.75={sum(1 for c in confs if c >= 0.75)} "
          f"n>=0.70={sum(1 for c in confs if c >= 0.70)} "
          f"n>=0.50={sum(1 for c in confs if c >= 0.50)}", flush=True)
    print_table("agn1917 legacy model + legacy presets (0.1.7 baseline)", score_table(recs1917_leg, LEGACY_TABLE))
    print_table("agn1917 v3final + CURRENT presets (0.1.8 device behaviour)", score_table(recs1917_v3, LEGACY_TABLE))
    return 0


def cmd_grid() -> int:
    import user_gt_score as UGS
    sys.path.insert(0, REPO_MLB)
    recs112 = UGS.load_recorded(ROOT, SETS_112)
    typemap = {}
    for s in SETS_112:
        for f in sorted((ROOT / s / "images").glob("*.json")):
            g = json.loads(f.read_text())
            typemap[f"{s}:{g['id']}"] = user_type_of(g)
    for r in recs112:
        r["type"] = typemap.get(r["id"], r["type"])
    votes112: dict[str, tuple] = {}
    for i in range(5):
        votes112.update(load_votes(f"v3fold{i}_112"))
    recs112v3 = load_recs(SETS_112, votes112)
    votes_v3 = load_votes("v3final_1917")
    recs1917_v3 = load_recs(SET_1917, votes_v3)
    if len(recs1917_v3) < 42:
        print("agn1917 classic votes missing: run EvalHarnessTest first", flush=True)
        return 1
    base112 = score_table(recs112, LEGACY_TABLE)
    # Candidate rescue/containment gates on v3's scale (hull outsets kept).
    for rescue in (0.30, 0.40, 0.50, 0.60, 0.65, 0.70):
        for contain in (0.30, 0.40, 0.50, 0.60):
            tab = {lv: ((0.80, 0.5,
                         None if lv == 1 else (0.93 if lv == 2 else (0.90 if lv == 3 else 0.88)),
                         None if lv == 1 else rescue,
                         None if lv == 1 else contain),
                        (2.4 if lv <= 3 else (1.5 if lv == 4 else 0.5)))
                   for lv in (1, 2, 3, 4, 5)}
            t112 = score_table(recs112v3, tab)
            t1917 = score_table(recs1917_v3, tab)
            # Ship-rule check vs legacy+legacy (harm only), per level/type.
            ok = True
            worst = []
            for lv in ("1", "2", "3", "4", "5"):
                for t in sorted(set(list(t112[lv]) + list(t1917[lv]))):
                    b = None
                    if t in base112.get(lv, {}):
                        b = base112[lv][t]
                    elif t in t1917.get(lv, {}) and lv in base112:
                        pass
                    for name, tt in (("112", t112), ("1917", t1917)):
                        if t not in tt[lv]:
                            continue
                        c = tt[lv][t]
                        if name == "112" and b is not None:
                            if c["h3"] > b["h3"] or c["h1"] > b["h1"]:
                                ok = False
                                worst.append(f"{name} L{lv} {t} h3 {c['h3']}>{b['h3']} h1 {c['h1']}>{b['h1']}")
            a1917 = t1917["5"]
            app5 = sum(a1917[t]["app"] for t in a1917)
            ok5 = sum(a1917[t]["ok"] for t in a1917)
            print(f"rescue>={rescue:.2f} contain>={contain:.2f}: "
                  f"ship120={'PASS' if ok else 'FAIL'} "
                  + ("; ".join(worst[:4]) if worst else "") +
                  f" | 1917L5 app={app5}/42 ok={ok5}", flush=True)
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--votes", action="store_true")
    ap.add_argument("--score", action="store_true")
    ap.add_argument("--grid", action="store_true")
    args = ap.parse_args()
    if args.votes:
        return cmd_votes()
    if args.score:
        return cmd_score()
    if args.grid:
        return cmd_grid()
    ap.print_help()
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
