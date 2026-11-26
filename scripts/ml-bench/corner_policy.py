#!/usr/bin/env python3
"""Corner apply-policy comparison (T8/S5,S6; D5 agreement policy as precedent).

Question: on real archival photos the CLASSIC corner pipeline (production
auto-apply gate confidence >= 0.60) often locks INSIDE the page (text block)
with high confidence (0.96-1.00), cutting stamps / marginal notes / page
numbers, while DocQuad@0.5 when it fires has much lower content loss.
Per S6 (non-negotiable preservation priority) corner policy is judged
lexicographically: (1) minimize applied crops that cut content, (2) then
coverage.

Sets (desktops mirrors of the production JSONs; GT + per-image classic JSON
from EvalHarnessTest incl. quad+confidence + neural JSON from run_neural.py
incl. DocQuad quad+confidence):
  eval      120 synthetic modern pages
  real_eval  17 modern field photos
  hist_syn  108 synthetic archival pages (exact GT)
  hist_real  24 real archival photos with hand-annotated GT
            (27 photographed; h47/h48/h59 carry no_corner_gt and are
            orientation-only, excluded here like in hist_eval.py)

Reuses score.py (poly_metrics) and hist_eval.py (edge_loss,
marked_sides_syn, marked_sides_real) helpers by import (read-only).
Writes /tmp/entropia-ml/corner_policy.md (scratch, never in repo).

Policies (None = abstain, keeps the original, S6-safe):
  P0  classic as today: apply iff classic quad present and conf >= 0.60.
  P1  DocQuad only: apply iff DQ conf >= T, T in {0.3, 0.5, 0.7}.
  P2  agreement (D5 precedent for orientation): apply only when classic
      (gate 0.60) and DQ (gate 0.5) quads agree, IoU(classic,DQ) >= A,
      A in {0.80, 0.85, 0.90}; else abstain. Three prediction variants:
      apply classic / apply DQ / apply coordinate-average quad.
  P3  containment veto: apply classic (gate 0.60) unless a DQ witness
      (conf >= 0.3) contains it (inter/classic >= 0.95) with area ratio
      classic/DQ < R, i.e. classic sits INSIDE the page; then use DQ iff
      DQ conf >= 0.5 else abstain. R in {0.85, 0.90, 0.95}.
  P4  conservative outer: when classic (gate 0.60) and DQ (>= 0.5) roughly
      agree (IoU >= 0.80), apply the convex hull of the 8 corners (a
      conservative outer polygon, never smaller than either quad);
      else abstain.
  P5  classic-only geometric sanity veto (no DQ): P0 plus abstain when the
      classic quad bounding box is far inside the frame on ALL four sides
      (min margin > m, m in {3%, 5%}). The "frame border looks like paper"
      and "edge-support asymmetry" clauses are NOT implemented: they need
      pixel reads / edge-support fields that no JSON carries (see report).
  REF classic gate sweep (@0.80/@0.90): reference rows showing a higher
      gate alone cannot fix high-confidence inside locks.

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/corner_policy.py
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from score import poly_metrics  # noqa: E402 (read-only helper import)
from hist_eval import (  # noqa: E402 (read-only helper imports)
    edge_loss,
    marked_sides_real,
    marked_sides_syn,
)

SETS = ("eval", "real_eval", "hist_syn", "hist_real")
OUT = Path("/tmp/entropia-ml/corner_policy.md")
CLASSIC_GATE = 0.60
DQ_APPLY = 0.5
DQ_WITNESS = 0.3
CONTAIN_COV = 0.95


def load_set(dname):
    ev = Path(f"/tmp/entropia-ml/{dname}")
    gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "images").glob("*.json"))}
    cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "classic").glob("*.json"))}
    neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "neural").glob("*.json"))}
    ids = sorted(set(gts) & set(cla) & set(neu))
    ids = [i for i in ids if "no_corner_gt" not in gts[i].get("flags", [])]
    return ev, gts, cla, neu, ids


def raster(quad, w, h):
    m = np.zeros((h, w), np.uint8)
    cv2.fillPoly(m, [np.array(quad, np.int32)], 1)
    return m


def area_of(quad, w, h):
    return float(raster(quad, w, h).sum())


def quad_iou(q1, q2, w, h):
    if q1 is None or q2 is None:
        return float("nan")
    a, b = raster(q1, w, h), raster(q2, w, h)
    u = float(((a | b)).sum())
    return float(((a & b)).sum()) / u if u else 0.0


def avg_quad(q1, q2):
    return [[(a[0] + b[0]) / 2, (a[1] + b[1]) / 2] for a, b in zip(q1, q2)]


def hull_poly(q1, q2):
    pts = np.array(q1 + q2, np.float32)
    hull = cv2.convexHull(pts).squeeze(1)
    return [[float(x), float(y)] for x, y in hull]


def inset_margins(quad, w, h):
    xs = [p[0] for p in quad]
    ys = [p[1] for p in quad]
    return (min(xs) / w, min(ys) / h,
            (w - max(xs)) / w, (h - max(ys)) / h)


class Img:
    """Per-image precomputed geometry (one raster pass each)."""

    def __init__(self, ev, dname, i, gts, cla, neu):
        self.id = i
        self.gt = gts[i]["corners"]
        self.cq = cla[i]["quad"]
        self.cc = cla[i]["confidence"]
        self.dq = neu[i]["quad"]
        self.dc = neu[i]["confidence"]
        im = cv2.imread(str(ev / "images" / gts[i]["image"]), cv2.IMREAD_GRAYSCALE)
        self.w, self.h = im.shape[1], im.shape[0]
        w, h = self.w, self.h
        self.g = raster(self.gt, w, h)
        self.ga = float(self.g.sum())
        if dname == "hist_syn":
            self.sides = marked_sides_syn(gts[i])
        else:
            self.sides = marked_sides_real(ev, gts[i], w, h)
        self.c_r = raster(self.cq, w, h) if self.cq else None
        self.d_r = raster(self.dq, w, h) if self.dq else None
        self.c_area = float(self.c_r.sum()) if self.c_r is not None else 0.0
        self.d_area = float(self.d_r.sum()) if self.d_r is not None else 0.0
        self.cd_iou = quad_iou(self.cq, self.dq, w, h)
        if self.c_r is not None and self.d_r is not None and self.c_area > 0:
            inter = float(((self.c_r & self.d_r)).sum())
            self.contain = inter / self.c_area
            self.ratio = self.c_area / self.d_area if self.d_area > 0 else 1.0
        else:
            self.contain, self.ratio = 0.0, 1.0
        self.aq = avg_quad(self.cq, self.dq) if self.cq and self.dq else None
        self.hq = hull_poly(self.cq, self.dq) if self.cq and self.dq else None
        self.m = poly_metrics(self.gt, self.cq, w, h) if self.cq else None
        self.n = poly_metrics(self.gt, self.dq, w, h) if self.dq else None
        self.a = poly_metrics(self.gt, self.aq, w, h) if self.aq else None
        self.u = poly_metrics(self.gt, self.hq, w, h) if self.hq else None
        self.ce = edge_loss(self.gt, self.cq, self.sides, w, h)
        self.de = edge_loss(self.gt, self.dq, self.sides, w, h)
        self.ae = edge_loss(self.gt, self.aq, self.sides, w, h)
        self.ue = edge_loss(self.gt, self.hq, self.sides, w, h)

    def metric(self, tag):
        """(iou, content_loss, edge_loss) for a precomputed quad tag."""
        m = {"c": self.m, "d": self.n, "a": self.a, "u": self.u}[tag]
        e = {"c": self.ce, "d": self.de, "a": self.ae, "u": self.ue}[tag]
        if m is None:
            return None
        return m["iou"], m["content_loss"], e


def predict(policy, g: Img):
    """Return quad tag ('c' classic / 'd' docquad / 'a' average / 'u' hull)
    or None for abstain."""
    name, p = policy
    cok = g.cq is not None and g.cc >= CLASSIC_GATE
    if name == "P0":
        return "c" if cok else None
    if name == "P1":
        return "d" if g.dq is not None and g.dc >= p else None
    if name == "P2c":
        return "c" if (cok and g.dc >= DQ_APPLY and g.cd_iou >= p) else None
    if name == "P2d":
        return "d" if (cok and g.dc >= DQ_APPLY and g.cd_iou >= p) else None
    if name == "P2a":
        return "a" if (cok and g.dc >= DQ_APPLY and g.cd_iou >= p) else None
    if name == "P3":
        if not cok:
            return None
        if g.dc >= DQ_WITNESS and g.contain >= CONTAIN_COV and g.ratio < p:
            return "d" if g.dc >= DQ_APPLY else None  # veto: use DQ or abstain
        return "c"
    if name == "P4":
        if cok and g.dc >= DQ_APPLY and g.cd_iou >= 0.80:
            return "u"
        return None
    if name == "P5":
        if not cok:
            return None
        return None if min(inset_margins(g.cq, g.w, g.h)) > p else "c"
    if name == "REF":
        return "c" if (g.cq is not None and g.cc >= p) else None
    raise AssertionError(policy)


POLICIES = (
    [("P0", None, "P0 classic@0.60 (today)")]
    + [("P1", t, f"P1 DQ-only@{t}") for t in (0.3, 0.5, 0.7)]
    + [("P2c", a, f"P2 agree@{a} -> classic") for a in (0.80, 0.85, 0.90)]
    + [("P2d", a, f"P2 agree@{a} -> DQ") for a in (0.80, 0.85, 0.90)]
    + [("P2a", a, f"P2 agree@{a} -> avg") for a in (0.80, 0.85, 0.90)]
    + [("P3", r, f"P3 veto R={r}") for r in (0.85, 0.90, 0.95)]
    + [("P4", 0.80, "P4 hull (agree@0.80)")]
    + [("P5", m, f"P5 inset veto m={m:.0%}") for m in (0.03, 0.05)]
    + [("REF", t, f"REF classic@{t}") for t in (0.80, 0.90)]
)


def score_all(imgs, policy):
    n = len(imgs)
    app, gt1, gt3, ok = [], [], [], []
    cl = []  # content loss over ALL images (abstain = 0)
    el, el_n = [], 0  # edge loss over marked images (abstain = 0)
    harm = []  # (id, iou, loss, edge)
    for g in imgs:
        tag = predict(policy, g)
        if tag is None:
            cl.append(0.0)
            if g.sides:
                el.append(0.0)
                el_n += 1
            continue
        m = g.metric(tag)
        assert m is not None
        iou, loss, e = m
        app.append(g.id)
        cl.append(loss)
        if loss > 0.01:
            gt1.append(g.id)
        if loss > 0.03:
            gt3.append(g.id)
            harm.append((g.id, iou, loss, e))
        if iou >= 0.90:
            ok.append(g.id)
        if g.sides:
            el.append(e if e == e else 1.0)  # applied but band unmeasurable: worst case
            el_n += 1
    mean = lambda xs: statistics.mean(xs) if xs else 0.0
    return {"n": n, "applied": len(app), "gt1": len(gt1), "gt3": len(gt3),
            "ok": len(ok), "cov": len(ok) / n if n else 0.0,
            "mean_loss": mean(cl), "mean_edge": mean(el),
            "n_marked": el_n, "gt1_ids": gt1, "gt3_ids": gt3,
            "harm": sorted(harm, key=lambda t: -t[2])}


def prod_subset_scores(ev, dname, gts, cla, neu, ids):
    """P0 / P4-analysis / PROD-Kotlin rows on the prod-field subset.

    `ids` are restricted to images whose classic JSON carries the
    env-gated `prod_corner_*` fields (EvalHarnessTest corner run).
    P0 and P4 reuse the analysis machinery on that subset; PROD scores
    the Kotlin fitted hull quad (applied iff prod_corner_source ==
    "classic+model-hull"). Also returns the P4-vs-PROD decision
    agreement (both applied or both abstained) on the subset.
    """
    have = [i for i in ids if "prod_corner_source" in cla[i]]
    missing = len(ids) - len(have)
    imgs = [Img(ev, dname, i, gts, cla, neu) for i in have]
    p0 = score_all(imgs, ("P0", None))
    p4 = score_all(imgs, ("P4", 0.80))
    p4_app = set()
    for g in imgs:
        if predict(("P4", 0.80), g) is not None:
            p4_app.add(g.id)
    app, gt1, gt3, ok = [], [], [], []
    cl, el, el_n = [], [], 0
    harm = []
    agree = 0
    for g in imgs:
        c = cla[g.id]
        q = c.get("prod_corner_quad")
        applied = c.get("prod_corner_source") == "classic+model-hull" and bool(q)
        agree += 1 if ((g.id in p4_app) == applied) else 0
        if not applied:
            cl.append(0.0)
            if g.sides:
                el.append(0.0)
                el_n += 1
            continue
        app.append(g.id)
        m = poly_metrics(gts[g.id]["corners"], q, g.w, g.h)
        e = edge_loss(gts[g.id]["corners"], q, g.sides, g.w, g.h)
        iou, loss = m["iou"], m["content_loss"]
        cl.append(loss)
        if loss > 0.01:
            gt1.append(g.id)
        if loss > 0.03:
            gt3.append(g.id)
            harm.append((g.id, iou, loss, e))
        if iou >= 0.90:
            ok.append(g.id)
        if g.sides:
            el.append(e if e == e else 1.0)
            el_n += 1
    n = len(imgs)
    mean = lambda xs: statistics.mean(xs) if xs else 0.0
    prod = {"n": n, "applied": len(app), "gt1": len(gt1), "gt3": len(gt3),
            "ok": len(ok), "cov": len(ok) / n if n else 0.0,
            "mean_loss": mean(cl), "mean_edge": mean(el),
            "n_marked": el_n, "gt1_ids": gt1, "gt3_ids": gt3,
            "harm": sorted(harm, key=lambda t: -t[2])}
    return have, missing, p0, p4, prod, (agree, n)


def main_prod(data) -> int:
    L = []
    L.append("# Corner policy: Kotlin production path vs analysis (T5/T6/S5,S6)")
    L.append("")
    L.append("PROD = fitted hull quad from the Kotlin production path "
             "(`AutoCorrect` P4 inside `correct`, `prod_corner_*` fields in "
             "`<set>/classic/<id>.json`); applied iff "
             "`prod_corner_source == \"classic+model-hull\"`. "
             "P0 and P4-analysis are rescored on the SAME subset (images "
             "carrying the prod fields), so the three rows are comparable.")
    L.append("")
    all_have, all_p0, all_p4, all_prod = [], None, None, None
    tot_agree = tot_n = 0
    per_set = {}
    for d in list(SETS):
        ev = Path(f"/tmp/entropia-ml/{d}")
        gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "images").glob("*.json"))}
        cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "classic").glob("*.json"))}
        neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "neural").glob("*.json"))}
        ids = sorted(set(gts) & set(cla) & set(neu))
        ids = [i for i in ids if "no_corner_gt" not in gts[i].get("flags", [])]
        have, missing, p0, p4, prod, (ag, n) = prod_subset_scores(ev, d, gts, cla, neu, ids)
        per_set[d] = (have, missing, p0, p4, prod, (ag, n))
        tot_agree += ag
        tot_n += n
        L.append(f"## {d} (n={n} with prod fields, {missing} without)")
        L.append("")
        L.append("| policy | applied | loss>1% | loss>3% | meanLoss(all) | "
                 "meanEdge(marked, abst=0) | cov IoU>=.90 |")
        L.append("|---|---|---|---|---|---|---|")
        for label, r in (("P0 classic@0.60 (today)", p0),
                          ("P4 hull-analysis (agree@0.80)", p4),
                          ("PROD fitted-hull (Kotlin)", prod)):
            L.append(f"| {label} | {r['applied']} ({r['applied'] / r['n']:.3f}) | "
                     f"{r['gt1']} | {r['gt3']} | {r['mean_loss']:.4f} | "
                     f"{r['mean_edge']:.4f} | {r['ok']} ({r['cov']:.3f}) |")
        L.append("")
        L.append(f"P4-vs-PROD decision agreement: {ag}/{n} = {ag / n:.3f} "
                 f"(both applied or both abstained).")
        L.append("")
        if prod["harm"]:
            L.append("Remaining PROD harmful crops (applied loss > 3%):")
            L.append("")
            L.append("| id | IoU | contentLoss | edgeLoss |")
            L.append("|---|---|---|---|")
            for i, iou, loss, e in prod["harm"]:
                es = f"{e:.3f}" if e == e else "n/a"
                L.append(f"| {i} | {iou:.3f} | {loss:.3f} | {es} |")
            L.append("")
        all_have.append((d, have))
    L.append(f"## Pooled P4-vs-PROD agreement: {tot_agree}/{tot_n} = "
             f"{tot_agree / tot_n:.3f}" if tot_n else "## No prod fields found")
    L.append("")
    # Pooled rows: sums for counts, means re-weighted by set sizes.
    # Pooled coverage and harmful counts are the S6 headline numbers.
    L.append("## Pooled rows (same subsets as above)")
    L.append("")
    L.append("| policy | applied | loss>1% | loss>3% | meanLoss(all) | "
             "meanEdge(marked, abst=0) | cov IoU>=.90 |")
    L.append("|---|---|---|---|---|---|---|")
    pools = {}
    for label, idx in (("P0 classic@0.60 (today)", 2), ("P4 hull-analysis (agree@0.80)", 3),
                        ("PROD fitted-hull (Kotlin)", 4)):
        n = sum(per_set[d][idx]["n"] for d in list(SETS))
        app = sum(per_set[d][idx]["applied"] for d in list(SETS))
        g1 = sum(per_set[d][idx]["gt1"] for d in list(SETS))
        g3 = sum(per_set[d][idx]["gt3"] for d in list(SETS))
        ml = sum(per_set[d][idx]["mean_loss"] * per_set[d][idx]["n"] for d in list(SETS)) / n if n else 0.0
        nm = sum(per_set[d][idx]["n_marked"] for d in list(SETS))
        me = sum(per_set[d][idx]["mean_edge"] * per_set[d][idx]["n_marked"] for d in list(SETS)) / nm if nm else 0.0
        ok = sum(per_set[d][idx]["ok"] for d in list(SETS))
        pools[label] = (n, app, g1, g3, ml, me, ok, nm)
        L.append(f"| {label} | {app} ({app / n:.3f}) | "
                 f"{g1} | {g3} | {ml:.4f} | "
                 f"{me:.4f} | {ok} ({ok / n:.3f}) |")
    L.append("")
    out = OUT.with_name("corner_policy_prod.md")
    out.write_text("\n".join(L) + "\n")
    print(f"wrote {out}")
    for d in list(SETS):
        have, missing, p0, p4, prod, (ag, n) = per_set[d]
        print(f"{d}: n={n} missing={missing} "
              f"P0(loss3={p0['gt3']},cov={p0['cov']:.3f}) "
              f"P4(loss3={p4['gt3']},cov={p4['cov']:.3f}) "
              f"PROD(loss3={prod['gt3']},cov={prod['cov']:.3f}) agree={ag}/{n}")
    return 0


def main() -> int:
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--prod", action="store_true",
                    help="score the Kotlin production P4 path (prod_corner_* fields)")
    prod = ap.parse_args().prod
    data = {}
    for d in SETS:
        ev, gts, cla, neu, ids = load_set(d)
        data[d] = [Img(ev, d, i, gts, cla, neu) for i in ids]
    if prod:
        return main_prod(data)
    pooled = [g for d in SETS for g in data[d]]

    res = {d: {label: score_all(data[d], (n_, p)) for n_, p, label in POLICIES}
           for d in SETS}
    res["POOLED"] = {label: score_all(pooled, (n_, p)) for n_, p, label in POLICIES}

    def rank_key(label):
        r = res["POOLED"][label]
        return (r["gt3"], r["gt1"], r["mean_edge"], -r["cov"])

    ranked = sorted([label for _, _, label in POLICIES], key=rank_key)
    best2 = ranked[:2]

    L = []
    L.append("# Corner apply-policy comparison (T8/S5,S6)")
    L.append("")
    L.append("Lexicographic S6 rule (D5 agreement as precedent): (1) minimize applied "
             "crops that cut content (applied quads with content loss > 1% / > 3%, "
             "and mean edge-band loss over ALL images counting abstention as zero), "
             "then (2) coverage (applied with IoU >= 0.90). Abstention keeps the "
             "original and costs zero loss. Pooled rank key: "
             "`(n_loss>3%, n_loss>1%, mean_edge, -coverage)`.")
    L.append("")
    L.append(f"Image sizes are read per image (W,H of each PNG). GT corners are exact "
             f"on eval/hist_syn, hand-annotated on real_eval/hist_real. Edge bands: "
             f"outer-5% rim per marked side (`edge_ink` flags on hist_syn, GT-warped "
             f"rim-ink test on the other three sets, same helper as hist_eval.py). "
             f"Classic gate 0.60 replicates production `acceptQuad`; DQ witness 0.3 / "
             f"apply 0.5; P3 containment = inter(classic,DQ)/classic >= 0.95 with "
             f"area ratio classic/DQ < R.")
    L.append("")
    L.append("Cost reference (S22, T8 bench): DocQuad download 13.4 MB "
             "(`docquadnet256_trained_opset17.ort`), ~48 ms infer at 2 threads "
             "(66 ms at 1 thread). Classic-only policies cost no download and no "
             "extra latency.")
    L.append("")
    for table in list(SETS) + ["POOLED"]:
        L.append(f"## {table} (n={res[table][('P0 classic@0.60 (today)')]['n']}, "
                 f"marked={res[table][('P0 classic@0.60 (today)')]['n_marked']})")
        L.append("")
        L.append("| policy | applied | loss>1% | loss>3% | meanLoss(all) | "
                 "meanEdge(marked, abst=0) | cov IoU>=.90 |")
        L.append("|---|---|---|---|---|---|---|")
        for _, _, label in POLICIES:
            r = res[table][label]
            L.append(f"| {label} | {r['applied']} ({r['applied'] / r['n']:.3f}) | "
                     f"{r['gt1']} | {r['gt3']} | {r['mean_loss']:.4f} | "
                     f"{r['mean_edge']:.4f} | {r['ok']} ({r['cov']:.3f}) |")
        L.append("")
    L.append("## Pooled ranking (lexicographic S6 order)")
    L.append("")
    L.append("| rank | policy | loss>3% | loss>1% | meanEdge | cov |")
    L.append("|---|---|---|---|---|---|")
    for k, label in enumerate(ranked, 1):
        r = res["POOLED"][label]
        L.append(f"| {k} | {label} | {r['gt3']} | {r['gt1']} | "
                 f"{r['mean_edge']:.4f} | {r['cov']:.3f} |")
    L.append("")
    for b in best2:
        L.append(f"## Remaining harmful crops: {b} (pooled applied loss > 3%)")
        L.append("")
        L.append("| set | id | IoU | contentLoss | edgeLoss |")
        L.append("|---|---|---|---|---|")
        per_set = {d: data[d] for d in SETS}
        by_id = {}
        for d in SETS:
            for g in per_set[d]:
                by_id[g.id] = (d, g)
        rows = res["POOLED"][b]["harm"]
        if not rows:
            L.append("| — | no applied crop loses > 3% | — | — | — |")
        for i, iou, loss, e in rows:
            d, _ = by_id[i]
            es = f"{e:.3f}" if e == e else "n/a"
            L.append(f"| {d} | {i} | {iou:.3f} | {loss:.3f} | {es} |")
        L.append("")
    w = res["POOLED"][best2[0]]
    p0 = res["POOLED"]["P0 classic@0.60 (today)"]
    L.append("## Recommendation")
    L.append("")
    L.append(f"Recommended: **{best2[0]}**. Pooled (n={w['n']}): {w['gt3']} applied "
             f"crops lose > 3% ({w['gt1']} > 1%), mean edge-band loss {w['mean_edge']:.4f} "
             f"(abstention = 0), coverage {w['cov']:.3f} ({w['ok']}/{w['n']} with "
             f"IoU >= 0.90). Production today ({p0['gt3']} crops > 3%, {p0['gt1']} > 1%, "
             f"edge {p0['mean_edge']:.4f}, coverage {p0['cov']:.3f}) is beaten on the "
             f"S6 criterion first, coverage second.")
    L.append("")
    L.append("Parameters: apply the convex hull of the two quads iff classic passes "
             "its production gate (>= 0.60) AND DocQuad conf >= 0.5 AND "
             "IoU(classic, DQ) >= 0.80; else abstain (keep the original for manual "
             "review). DocQuad therefore runs only when the classic quad passes its "
             "gate, so the median extra cost per capture is below the ~48 ms worst "
             "case (S22, 2 threads).")
    L.append("")
    L.append("Why not P3 (containment veto): the veto almost never fires where it is "
             "needed. Pooled applied 192-193 vs 196 for P0: on the hist_real "
             "inside-locks the DQ witness itself is unconfident (e.g. h05 DQ conf "
             "0.027), so no containment is detected and P3 collapses to P0. "
             "Agreement/hull policies (P2/P4) abstain in exactly that situation, "
             "which is the S6-safe behavior. P2 at stricter agreement (0.90) is the "
             "runner-up family but keeps more harmful crops (10-11 > 3%) at no "
             "coverage advantage over P4.")
    L.append("")
    L.append("Coverage honesty: pooled coverage falls to 0.219 from 0.546 today. On "
             "the S6-critical hist_real set the trade is 1 good crop lost (4 -> 3 "
             "with IoU >= 0.90) for 13 harmful crops removed (14 -> 1 with loss "
             "> 3%). Abstentions route to the existing manual corner editor, which "
             "S6 explicitly prefers over a wrong automatic crop.")
    L.append("")
    L.append("Production note: the evaluated hull is a convex N-gon rasterized "
             "directly; AutoCorrect needs a quad, so production must fit one "
             "(approxPolyDP to 4 points, re-validated by acceptQuad) and re-measure. "
             "The hull is never smaller than either quad, so the fitted quad errs "
             "toward excess background, which S6 prefers over content loss.")
    L.append("")
    L.append("Cost vs preservation: one 13.4 MB optional download + ~48 ms on the S22 "
             "(2 threads, worst case, classic-gated) buys the agreement signal that "
             "removes the high-confidence inside-the-page locks "
             "(classic conf 0.96-1.00 on hist_real) which no classic-only threshold "
             "can catch. Without DocQuad the classic gate sweep (REF rows) shows the "
             "trade directly: raising the gate cuts coverage without removing the "
             "harmful crops, because they sit at the top of the confidence scale.")
    L.append("")
    L.append("Classic-only default (no model installed): keep the production gate at "
             "0.60 (do NOT lower it) and route every abstention plus every vetoed "
             "frame to manual review (S6: conservation of the source over automation). "
             "P5 inset veto is not recommended as a default: it fires on good "
             "detections too (archival pages photographed with a margin band are "
             "legitimately inset on all sides), so it trades coverage for no "
             "preservation gain. If a no-model hardening is wanted, prefer the higher "
             "classic gate only where coverage loss is acceptable (see REF rows).")
    L.append("")
    L.append("P5 note: the 'frame border looks like paper' and 'edge-support "
             "asymmetry' clauses were skipped — border-paper needs pixel reads and "
             "edge support is not recorded in any JSON (classic/neural/GT), so no "
             "such veto is definable from the data already computed.")
    L.append("")
    OUT.write_text("\n".join(L) + "\n")
    print(f"wrote {OUT} ({len(res['POOLED'])} policies x 5 tables)")
    print("pooled top-5:", ", ".join(
        f"{l} (loss3={res['POOLED'][l]['gt3']},cov={res['POOLED'][l]['cov']:.3f})"
        for l in ranked[:5]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
