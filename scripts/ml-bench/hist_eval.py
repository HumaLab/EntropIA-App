#!/usr/bin/env python3
"""Historical archive scorer (T8/S5,S6,S8): classic vs neural on hist_ori/syn/real.

Reads the eval dirs built by hist_synth.py plus run_neural.py (neural/) and
EvalHarnessTest (classic/, with the production orientation path when
ENTROPIA_ML_MODELS was set). Imports only raster/metric helpers from
score.py (read-only); score.py itself is never modified.

Orientation (hist_ori): classic-only accuracy/coverage, PP-LCNet-alone
accuracy, and the production agreement policy (D5, threshold 0.90):
applied / wrong / kept-original, split per rotation, per degradation
(clean vs degraded) and per collection type (doctype).
Corners (hist_syn exact GT, hist_real hand-annotated GT): detection rate,
polygon IoU, content loss (S6-critical), loss on marked edge-content
regions (stamps/notes/numbers near rims), excess background, for CLASSIC,
DocQuad at 0.3/0.5/0.7 and H2 (classic-first, DocQuad rescue at 0.5).
Also a per-image failure table (visual reasons are added by hand in
results.md from failure montages).

Usage: python3 -I hist_eval.py   (writes /tmp/entropia-ml/hist/eval_tables.md
and /tmp/entropia-ml/hist/eval_summary.json)
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from score import poly_metrics  # noqa: E402  (read-only helper import)

HIST = Path("/tmp/entropia-ml/hist")
DOCTYPES = {"news": "newspaper clipping", "typed": "typed document",
            "leaflet": "leaflet", "book": "book page"}


def load(dname: str):
    ev = Path(f"/tmp/entropia-ml/{dname}")
    gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "images").glob("*.json"))}
    neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "neural").glob("*.json"))}
    cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "classic").glob("*.json"))}
    ids = sorted(set(gts) & set(neu) & set(cla))
    if not ids:
        sys.exit(f"hist_eval: no evaluable images in {dname} "
                   "(GT/neural/classic id sets do not overlap)")
    im = cv2.imread(str(ev / "images" / gts[ids[0]]["image"]), cv2.IMREAD_GRAYSCALE)
    return ev, gts, neu, cla, ids, im.shape[1], im.shape[0]


def cla_abstains(c) -> bool:
    return c["rotation"] == 0 and c["orientation_reason"] != "upright"


def ori_ok(gt_ori: int, rotation: int) -> bool:
    return (gt_ori + rotation) % 360 == 0


def neural_label_ok(n, gt_ori: int, which: str, sem: str) -> bool:
    pred = n[which]["label"]
    return pred == gt_ori if sem == "pred==GT_label" else pred == (-gt_ori) % 360


def detect_sem(neu, ids, gts) -> str:
    acc_eq = sum(1 for i in ids if neu[i]["ori_full"]["label"] == gts[i]["orientation"]) / len(ids)
    acc_inv = sum(1 for i in ids if neu[i]["ori_full"]["label"] == (-gts[i]["orientation"]) % 360) / len(ids)
    return "pred==GT_label" if acc_eq >= acc_inv else "pred==correction_angle"


# ------------------------------------------------------- edge-content loss
def band_poly(quad, side: str, frac: float = 0.05):
    tl, tr, br, bl = [np.array(p, float) for p in quad]
    if side == "top":
        return [tl, tr, tr + (br - tr) * frac, tl + (bl - tl) * frac]
    if side == "bottom":
        return [bl + (tl - bl) * frac, br + (tr - br) * frac, br, bl]
    if side == "left":
        return [tl, tl + (tr - tl) * frac, bl + (br - bl) * frac, bl]
    return [tr + (tl - tr) * frac, tr, br, br + (bl - br) * frac]


def rasterize(poly, w, h):
    m = np.zeros((h, w), np.uint8)
    cv2.fillPoly(m, [np.array(poly, np.int32)], 1)
    return m


def edge_loss(gt_quad, pred_quad, sides, w, h):
    """Mean over marked sides of rim-band content cut away (nan if none)."""
    if pred_quad is None or not sides:
        return float("nan")
    g = rasterize(gt_quad, w, h)
    p = rasterize(pred_quad, w, h)
    losses = []
    for s in sides:
        b = rasterize(band_poly(gt_quad, s), w, h)
        denom = float((b & g).sum())
        if denom <= 0:
            continue
        losses.append(1.0 - float((b & g & p).sum()) / denom)
    return statistics.mean(losses) if losses else float("nan")


# Upright page side -> composite GT-quad side for the clockwise rotation
# recorded in metadata (hist_synth transposes the upright page with
# ROTATE_270/180/90 for rot 90/180/270, i.e. a clockwise turn by rot).
_SIDE_REMAP = {
    0: {"top": "top", "right": "right", "bottom": "bottom", "left": "left"},
    90: {"top": "right", "right": "bottom", "bottom": "left", "left": "top"},
    180: {"top": "bottom", "right": "left", "bottom": "top", "left": "right"},
    270: {"top": "left", "right": "top", "bottom": "right", "left": "bottom"},
}


def img_dims(meta, fb_w, fb_h):
    """Per-image raster canvas from the sidecar, falling back to the set canvas."""
    w, h = meta.get("page_w"), meta.get("page_h")
    if isinstance(w, int) and isinstance(h, int) and w > 0 and h > 0:
        return w, h
    return fb_w, fb_h


def marked_sides_syn(meta) -> list:
    ink = meta.get("edge_ink", {})
    upright = sorted(s for s, v in ink.items() if v)
    rot = meta.get("orientation", 0) % 360
    remap = _SIDE_REMAP.get(rot, _SIDE_REMAP[0])
    return sorted(remap[s] for s in upright if s in remap)


def marked_sides_real(ev, meta, w, h) -> list:
    """Rim ink on the GT-warped page rect (deterministic, documented)."""
    q = np.array(meta["corners"], np.float32)
    e01 = float(np.linalg.norm(q[1] - q[0]))
    e12 = float(np.linalg.norm(q[2] - q[1]))
    W, H = max(1, int(round((e01 + float(np.linalg.norm(q[3] - q[2]))) / 2))), \
        max(1, int(round((e12 + float(np.linalg.norm(q[0] - q[3]))) / 2)))
    W, H = min(W, 800), min(H, 800)
    M = cv2.getPerspectiveTransform(q, np.array([[0, 0], [W, 0], [W, H], [0, H]], np.float32))
    img = cv2.imread(str(ev / "images" / meta["image"]), cv2.IMREAD_GRAYSCALE)
    warp = cv2.warpPerspective(img, M, (W, H), flags=cv2.INTER_LINEAR)
    bl = float(np.percentile(warp, 5))
    ink = warp < min(200.0, bl + 25.0)
    b = max(2, int(min(H, W) * 0.05))
    out = []
    if ink[:b, :].mean() > 0.005:
        out.append("top")
    if ink[-b:, :].mean() > 0.005:
        out.append("bottom")
    if ink[:, :b].mean() > 0.005:
        out.append("left")
    if ink[:, -b:].mean() > 0.005:
        out.append("right")
    return sorted(out)


# ------------------------------------------------------------------ metrics
def corner_row(gts, cla, neu, ids, w, h, quad_fn, sides_fn):
    dets, ious, losses, elosses, excess = [], [], [], [], []
    for i in ids:
        q = quad_fn(i)
        if q is None:
            continue
        dets.append(i)
        wi, hi = img_dims(gts[i], w, h)
        m = poly_metrics(gts[i]["corners"], q, wi, hi)
        ious.append(m["iou"])
        losses.append(m["content_loss"])
        excess.append(m["excess_bg"])
        el = edge_loss(gts[i]["corners"], q, sides_fn(i), wi, hi)
        if el == el:
            elosses.append(el)
    n = len(ids)
    avg = lambda xs: statistics.mean(xs) if xs else float("nan")
    return {"n": n, "det": len(dets) / n if n else 0.0, "iou": avg(ious),
            "loss": avg(losses), "edge_loss": avg(elosses), "excess": avg(excess),
            "det_ids": dets}


def main() -> int:
    L = []
    S = {}
    f2 = lambda v: "n/a" if v != v else f"{v:.2f}"
    f3 = lambda v: "n/a" if v != v else f"{v:.3f}"

    # ---------------------------------------------------------- orientation
    ev, gts, neu, cla, ids, W, H = load("hist_ori")
    sem = detect_sem(neu, ids, gts)
    S["ori_semantics"] = sem
    L.append("# hist_ori: orientation (63 sources x 4 rotations + degraded upright = 315)\n")
    L.append(f"PP-LCNet semantics: {sem}.\n")

    def ori_split(pred, idset):
        ok = sum(1 for i in idset if pred(i))
        return ok, len(idset), (ok / len(idset) if idset else float("nan"))

    # classic-only / neural-alone overall
    cok = sum(1 for i in ids if not cla_abstains(cla[i]) and ori_ok(gts[i]["orientation"], cla[i]["rotation"]))
    cvol = sum(1 for i in ids if not cla_abstains(cla[i]))
    nok = sum(1 for i in ids if neural_label_ok(neu[i], gts[i]["orientation"], "ori_full", sem))
    S["ori"] = {"classic_acc": cok / cvol if cvol else float("nan"), "classic_cov": cvol / len(ids),
                "neural_acc": nok / len(ids)}
    L.append("## Orientation overall\n")
    L.append("| method | acc | coverage | n |")
    L.append("|---|---|---|---|")
    L.append(f"| CLASSIC-only | {f3(cok / cvol if cvol else float('nan'))} ({cok}/{cvol}) | {cvol / len(ids):.3f} | {len(ids)} |")
    L.append(f"| PP-LCNet-alone (full) | {nok / len(ids):.3f} ({nok}/{len(ids)}) | 1.000 | {len(ids)} |")

    # production agreement @0.90
    has_prod = any("prod_rotation" in cla[i] for i in ids)
    S["ori"]["has_prod"] = has_prod
    if has_prod:
        L.append("\n## Production agreement policy @0.90 (D5)\n")
        L.append("| slice | n | applied(neural) | wrong | kept-original | missed(GT!=0, kept) |")
        L.append("|---|---|---|---|---|---|")

        def prod_row(idset, name):
            app = [i for i in idset if cla[i].get("prod_orientation_source") == "neural"]
            wrong = [i for i in app if not ori_ok(gts[i]["orientation"], cla[i]["prod_rotation"])]
            kept = [i for i in idset if cla[i].get("prod_orientation_source") != "neural"]
            missed = [i for i in kept if gts[i]["orientation"] != 0 and
                       not ori_ok(gts[i]["orientation"], cla[i]["prod_rotation"])]
            S["ori"].setdefault("slices", {})[name] = {
                "n": len(idset), "applied": len(app), "wrong": len(wrong),
                "wrong_ids": wrong, "kept": len(kept), "missed": len(missed), "missed_ids": missed,
                "acc": sum(1 for i in idset
                            if ori_ok(gts[i]["orientation"], cla[i]["prod_rotation"])) / len(idset)}
            L.append(f"| {name} | {len(idset)} | {len(app)} | {len(wrong)} "
                     f"{wrong} | {len(kept)} | {len(missed)} {missed} |")

        prod_row(ids, "all")
        for rot in (0, 90, 180, 270):
            prod_row([i for i in ids if gts[i]["orientation"] == rot], f"rot{rot}")
        prod_row([i for i in ids if "degraded" in gts[i]["flags"]], "degraded")
        prod_row([i for i in ids if "degraded" not in gts[i]["flags"]], "clean")
        for dt, name in DOCTYPES.items():
            prod_row([i for i in ids if gts[i].get("doctype") == dt], name)

        # classic-only and neural-alone per rotation/degradation/doctype too
        L.append("\n## Orientation detail: classic-only and PP-LCNet-alone\n")
        L.append("| slice | n | classic acc/cov | neural-alone acc |")
        L.append("|---|---|---|---|")

        def det_row(idset, name):
            ck = sum(1 for i in idset if not cla_abstains(cla[i]) and
                     ori_ok(gts[i]["orientation"], cla[i]["rotation"]))
            cv = sum(1 for i in idset if not cla_abstains(cla[i]))
            nk = sum(1 for i in idset if neural_label_ok(neu[i], gts[i]["orientation"], "ori_full", sem))
            L.append(f"| {name} | {len(idset)} | {f3(ck / cv if cv else float('nan'))} ({ck}/{cv}) / {cv / len(idset):.3f} | "
                     f"{nk / len(idset):.3f} ({nk}/{len(idset)}) |")

        det_row(ids, "all")
        for rot in (0, 90, 180, 270):
            det_row([i for i in ids if gts[i]["orientation"] == rot], f"rot{rot}")
        det_row([i for i in ids if "degraded" in gts[i]["flags"]], "degraded")
        det_row([i for i in ids if "degraded" not in gts[i]["flags"]], "clean")
        for dt, name in DOCTYPES.items():
            det_row([i for i in ids if gts[i].get("doctype") == dt], name)
        # PP-LCNet threshold sweep on full image
        L.append("\n## PP-LCNet threshold sweep (full image; voted = prob >= thr)\n")
        L.append("| thr | acc | coverage | nVoted |")
        L.append("|---|---|---|---|")
        for thr in (0.5, 0.7, 0.8, 0.9, 0.95):
            voted = [i for i in ids if neu[i]["ori_full"]["prob"] >= thr]
            okv = sum(1 for i in voted if neural_label_ok(neu[i], gts[i]["orientation"], "ori_full", sem))
            acc = okv / len(voted) if voted else float("nan")
            L.append(f"| {thr:.2f} | {acc:.3f} | {len(voted) / len(ids):.3f} | {len(voted)} |")

    # ------------------------------------------------------------- corners
    for dname in ("hist_syn", "hist_real"):
        ev, gts, neu, cla, ids, W, H = load(dname)
        if dname == "hist_real":
            corner_ids = [i for i in ids if "no_corner_gt" not in gts[i]["flags"]]
        else:
            corner_ids = ids
        sides = (lambda i: marked_sides_syn(gts[i])) if dname == "hist_syn" else \
                (lambda i: marked_sides_real(ev, gts[i], W, H))
        L.append(f"\n# {dname}: corners (n={len(corner_ids)}"
                 + ("; no_corner_gt excluded" if dname == "hist_real" else "") + ")\n")
        L.append("| method | det.rate | IoU | contentLoss | edgeLoss | excessBG |")
        L.append("|---|---|---|---|---|---|")
        rows = {}
        rows["CLASSIC"] = corner_row(gts, cla, neu, corner_ids, W, H,
                                     lambda i: cla[i]["quad"], sides)
        for thr in (0.3, 0.5, 0.7):
            rows[f"DocQuad@{thr}"] = corner_row(
                gts, cla, neu, corner_ids, W, H,
                lambda i, t=thr: neu[i]["quad"] if neu[i]["confidence"] >= t else None, sides)

        def h2q(i):
            if cla[i]["quad"] is None or cla[i]["confidence"] < 0.60:
                return neu[i]["quad"] if neu[i]["confidence"] >= 0.5 else cla[i]["quad"]
            return cla[i]["quad"]
        rows["H2"] = corner_row(gts, cla, neu, corner_ids, W, H, h2q, sides)
        for name, r in rows.items():
            L.append(f"| {name} | {r['det']:.3f} ({len(r['det_ids'])}/{r['n']}) | {f3(r['iou'])} | "
                     f"{f3(r['loss'])} | {f3(r['edge_loss'])} | {f3(r['excess'])} |")
            S.setdefault(dname, {})[name] = {k: r[k] for k in ("n", "det", "iou", "loss", "edge_loss", "excess")}
        # per-doctype for CLASSIC and DocQuad@0.5
        L.append(f"\n## {dname} per collection type (CLASSIC / DocQuad@0.5)\n")
        L.append("| type | n | CLASSIC det/IoU/loss | DocQuad@0.5 det/IoU/loss |")
        L.append("|---|---|---|---|")
        for dt, name in DOCTYPES.items():
            sub = [i for i in corner_ids if gts[i].get("doctype") == dt]
            if not sub:
                continue
            rc = corner_row(gts, cla, neu, sub, W, H, lambda i: cla[i]["quad"], sides)
            rn = corner_row(gts, cla, neu, sub, W, H,
                            lambda i: neu[i]["quad"] if neu[i]["confidence"] >= 0.5 else None, sides)
            L.append(f"| {name} | {len(sub)} | {rc['det']:.2f} / {f3(rc['iou'])} / {f3(rc['loss'])} | "
                     f"{rn['det']:.2f} / {f3(rn['iou'])} / {f3(rn['loss'])} |")
        # timings
        t_neu = statistics.mean(neu[i]["timings_ms"]["total"] for i in ids)
        t_cla = statistics.mean(cla[i]["timings_ms"]["correct"] for i in ids)
        L.append(f"\nDesktop CPU means (NOT phone numbers): neural total {t_neu:.1f} ms, "
                 f"classic correct {t_cla:.1f} ms per image.\n")
        # per-image failure table
        L.append(f"\n## {dname} per-image failures (quad ok = detected and IoU >= 0.90)\n")
        L.append("| id | doctype | flags | classic (det/conf/IoU/loss) | dq0.5 (conf/IoU) | ori GT | classicRot | prodRot/src |")
        L.append("|---|---|---|---|---|---|---|---|---|")
        fails = []
        for i in corner_ids:
            wi, hi = img_dims(gts[i], W, H)
            cq = cla[i]["quad"]
            ciou = poly_metrics(gts[i]["corners"], cq, wi, hi)["iou"] if cq else float("nan")
            closs = poly_metrics(gts[i]["corners"], cq, wi, hi)["content_loss"] if cq else float("nan")
            cok = cq is not None and ciou >= 0.90
            nq, nc = neu[i]["quad"], neu[i]["confidence"]
            niou = poly_metrics(gts[i]["corners"], nq, wi, hi)["iou"]
            nok = nc >= 0.5 and niou >= 0.90
            if not cok or not nok:
                fails.append(i)
            src = cla[i].get("prod_orientation_source", "-")
            L.append(f"| {i} | {gts[i].get('doctype')} | {','.join(gts[i]['flags'])} | "
                     f"{'ok' if cok else 'FAIL'} det={cq is not None} conf={cla[i]['confidence']:.2f} "
                     f"IoU={f3(ciou)} loss={f3(closs)} | {'ok' if nok else 'FAIL'} conf={nc:.3f} IoU={f3(niou)} | "
                     f"{gts[i]['orientation']} | {cla[i]['rotation']} ({cla[i]['orientation_reason']}) | "
                     f"{cla[i].get('prod_rotation', '-')}/{src} |")
        S.setdefault(dname, {})["n_fail_both_or_either"] = len(fails)

    (HIST / "eval_tables.md").write_text("\n".join(L) + "\n")
    (HIST / "eval_summary.json").write_text(json.dumps(S, indent=1, default=str))
    print("\n".join(L[:40]))
    print("... wrote eval_tables.md + eval_summary.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
