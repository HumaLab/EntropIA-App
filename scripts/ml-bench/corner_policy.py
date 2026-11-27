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
# Rescue family (field report: classic finds nothing, confident DQ thrown away).
# Default run (no flags) never touches these: default output stays byte-identical.
RESCUE_SETS = ("eval", "real_eval", "hist_syn", "hist_real", "p33_eval")
RESCUE_TS = (0.6, 0.7, 0.8, 0.9)
RESCUE_KS = (0, 1, 2)
RESCUE_OUT = OUT.with_name("corner_policy_rescue.md")
# Chosen operating point (S6 lexicographic on 4-set pooled, p33 reported
# separately with its eye-GT caveat): T=0.8, k=1%.
RESCUE_T_CHOSEN = 0.8
RESCUE_K_CHOSEN = 1
# Field50 extension (new flag only; default output byte-identical).
# Agreement family where the DQ confidence requirement depends on agreement:
# hull when IoU >= A_hi regardless of DQ conf (low floor), else current P4.
AGREE_HI_GRID = ((0.90, 0.0), (0.90, 0.1), (0.90, 0.2),
                 (0.93, 0.0), (0.93, 0.1), (0.93, 0.2),
                 (0.95, 0.0), (0.95, 0.1), (0.95, 0.2))
FIELD50_RESCUE_TS = (0.4, 0.5, 0.6, 0.7, 0.8, 0.9)
FIELD50_RESCUE_KS = (1, 2)
FIELD50_OUT = OUT.with_name("corner_policy_field50.md")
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


def rescue_outset_px(quad, w, h, k_pct):
    """Safety outset for the rescue path: each corner moves outward from the
    centroid by k% of the image diagonal, clamped to the frame. k=0 is the
    raw DQ quad. Mirrors AutoCorrect.rescueQuadFor (pixel math, then clamp)."""
    import math
    if not quad:
        return None
    if k_pct == 0:
        return [[float(x), float(y)] for x, y in quad]
    cx = sum(p[0] for p in quad) / 4.0
    cy = sum(p[1] for p in quad) / 4.0
    diag = math.hypot(w, h)
    d = k_pct / 100.0 * diag
    out = []
    for x, y in quad:
        vx, vy = x - cx, y - cy
        n = math.hypot(vx, vy)
        if n < 1e-9:
            out.append([float(x), float(y)])
        else:
            out.append([float(x + vx / n * d), float(y + vy / n * d)])
    return [[min(max(px, 0.0), float(w)), min(max(py, 0.0), float(h))]
            for px, py in out]


def rescue_accept_quad(quad, w, h, conf):
    """Geometric validity gate mirroring AutoCorrect.acceptQuad: confidence
    >= 0.60, area 20-90%, convex, interior angles 30-150 deg, not a
    near-identity full frame. Operates in image px."""
    import math
    if quad is None or len(quad) != 4:
        return False
    if not (conf >= 0.60):
        return False
    nq = [(x / w, y / h) for x, y in quad]
    for x, y in nq:
        if not (0.0 <= x <= 1.0 and 0.0 <= y <= 1.0):
            return False
    if len({(round(x, 6), round(y, 6)) for x, y in nq}) != 4:
        return False
    s = 0.0
    for i in range(4):
        a, b = nq[i], nq[(i + 1) % 4]
        s += a[0] * b[1] - b[0] * a[1]
    area = abs(s) / 2.0
    if not (0.20 <= area <= 0.90):
        return False
    sign = 0
    for i in range(4):
        ax, ay = quad[i]
        bx, by = quad[(i + 1) % 4]
        cx, cy = quad[(i + 2) % 4]
        cross = (bx - ax) * (cy - by) - (by - ay) * (cx - bx)
        cur = 1 if cross > 1e-9 else (-1 if cross < -1e-9 else 0)
        if cur == 0:
            return False
        if sign == 0:
            sign = cur
        elif sign != cur:
            return False
    for i in range(4):
        ax, ay = quad[i]
        bx, by = quad[(i + 1) % 4]
        cx, cy = quad[(i + 2) % 4]
        v1x, v1y = ax - bx, ay - by
        v2x, v2y = cx - bx, cy - by
        dot = v1x * v2x + v1y * v2y
        n1, n2 = math.hypot(v1x, v1y), math.hypot(v2x, v2y)
        if n1 < 1e-9 or n2 < 1e-9:
            return False
        cos_a = max(-1.0, min(1.0, dot / (n1 * n2)))
        deg = math.degrees(math.acos(cos_a))
        if deg < 30.0 or deg > 150.0:
            return False
    refs = [(0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0)]
    if all(abs(nq[i][0] - refs[i][0]) <= 0.03 and
           abs(nq[i][1] - refs[i][1]) <= 0.03 for i in range(4)):
        return False
    return True


def rescue_quad_for_img(g, thresh, k_pct):
    """P4 + DocQuad-alone rescue: hull when classic+DQ agree, else the
    outset DQ quad when classic finds NO quad and DQ conf >= thresh and the
    outset quad passes the geometric gate. Returns ('hull'|'rescue'|None,
    quad-in-px-or-None)."""
    cok = g.cq is not None and g.cc >= CLASSIC_GATE
    agree = (cok and g.dq is not None and g.dc >= DQ_APPLY and
             g.cd_iou is not None and g.cd_iou == g.cd_iou and
             g.cd_iou >= 0.80)
    if agree:
        return ("hull", g.hq)
    if (not cok) and g.dq is not None and g.dc >= thresh:
        rq = rescue_outset_px(g.dq, g.w, g.h, k_pct)
        if rq is not None and rescue_accept_quad(rq, g.w, g.h, g.dc):
            return ("rescue", rq)
    return (None, None)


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
    if name == "P6":
        # Agreement-hi (field50 only): hull when IoU >= A_hi with low DQ floor,
        # else current P4 (IoU >= 0.80 and DQ >= 0.5). p = (A_hi, floor).
        a_hi, floor = p
        if not cok:
            return None
        if g.dq is None or g.cd_iou is None or g.cd_iou != g.cd_iou:
            return None
        if g.cd_iou >= a_hi and g.dc >= floor:
            return "u"
        if g.cd_iou >= 0.80 and g.dc >= DQ_APPLY:
            return "u"
        return None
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


def score_rescue_all(imgs, thresh, k_pct):
    """P4 + DocQuad-alone rescue scored with the S6 lexicographic counters.
    P4 hull when classic+DQ agree; else the outset DQ quad when classic finds
    no quad and DQ conf >= thresh and the outset quad passes the geometric gate."""
    n = len(imgs)
    app, gt1, gt3, ok = [], [], [], []
    cl, el, el_n = [], [], 0
    harm = []
    for g in imgs:
        kind, q = rescue_quad_for_img(g, thresh, k_pct)
        if kind is None or q is None:
            cl.append(0.0)
            if g.sides:
                el.append(0.0)
                el_n += 1
            continue
        app.append(g.id)
        m = poly_metrics(g.gt, q, g.w, g.h)
        e = edge_loss(g.gt, q, g.sides, g.w, g.h)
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
    mean = lambda xs: statistics.mean(xs) if xs else 0.0
    return {"n": n, "applied": len(app), "gt1": len(gt1), "gt3": len(gt3),
            "ok": len(ok), "cov": len(ok) / n if n else 0.0,
            "mean_loss": mean(cl), "mean_edge": mean(el),
            "n_marked": el_n, "gt1_ids": gt1, "gt3_ids": gt3,
            "harm": sorted(harm, key=lambda t: -t[2])}


def load_rescue_set(dname):
    """Rescue-mode loader: same mirrors as load_set, plus p33_eval with only
    the eye-annotated corner-GT images (orientation-only and non-document
    carry placeholder full-frame corners and are excluded from corner scoring)."""
    ev = Path(f"/tmp/entropia-ml/{dname}")
    gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "images").glob("*.json"))}
    cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "classic").glob("*.json"))}
    neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "neural").glob("*.json"))}
    ids = sorted(set(gts) & set(cla) & set(neu))
    keep = []
    for i in ids:
        fl = gts[i].get("flags", [])
        if "no_corner_gt" in fl:
            continue
        if dname == "p33_eval" and ("orientation-only" in fl or "non-document" in fl):
            continue
        keep.append(i)
    return ev, gts, cla, neu, keep


def prod_subset_scores(ev, dname, gts, cla, neu, ids):
    """P0 / P4-analysis / P4+rescue-analysis / PROD-Kotlin rows on the prod-field subset.

    `ids` are restricted to images whose classic JSON carries the
    env-gated `prod_corner_*` fields (EvalHarnessTest corner run).
    P0, P4 and P4+rescue reuse the analysis machinery on that subset; PROD scores
    the Kotlin quad (applied iff prod_corner_source in
    ("classic+model-hull", "model-rescue")). Also returns the
    P4+rescue-vs-PROD decision agreement (both applied or both abstained).
    """
    have = [i for i in ids if "prod_corner_source" in cla[i]]
    missing = len(ids) - len(have)
    imgs = [Img(ev, dname, i, gts, cla, neu) for i in have]
    p0 = score_all(imgs, ("P0", None))
    p4 = score_all(imgs, ("P4", 0.80))
    p4r = score_rescue_all(imgs, RESCUE_T_CHOSEN, RESCUE_K_CHOSEN)
    p4r_app = set()
    for g in imgs:
        kind, _ = rescue_quad_for_img(g, RESCUE_T_CHOSEN, RESCUE_K_CHOSEN)
        if kind is not None:
            p4r_app.add(g.id)
    app, gt1, gt3, ok = [], [], [], []
    cl, el, el_n = [], [], 0
    harm = []
    agree = 0
    for g in imgs:
        c = cla[g.id]
        q = c.get("prod_corner_quad")
        applied = c.get("prod_corner_source") in (
            "classic+model-hull", "model-rescue") and bool(q)
        agree += 1 if ((g.id in p4r_app) == applied) else 0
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
    return have, missing, p0, p4, p4r, prod, (agree, n)


def main_prod(data) -> int:
    L = []
    L.append("# Corner policy: Kotlin production path vs analysis (T5/T6/S5,S6)")
    L.append("")
    L.append("PROD = Kotlin production path (`AutoCorrect` P4 hull plus the "
             "DocQuad-alone rescue, `prod_corner_*` fields in "
             "`<set>/classic/<id>.json`); applied iff "
             "`prod_corner_source in (\"classic+model-hull\", \"model-rescue\")`. "
             "P0, P4-analysis and P4+rescue-analysis (T=0.8, k=1%) are rescored on the SAME "
             "subset (images carrying the prod fields), so the rows are comparable.")
    L.append("")
    all_have, all_p0, all_p4, all_prod = [], None, None, None
    tot_agree = tot_n = 0
    per_set = {}
    for d in list(RESCUE_SETS):
        ev = Path(f"/tmp/entropia-ml/{d}")
        gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "images").glob("*.json"))}
        cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "classic").glob("*.json"))}
        neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "neural").glob("*.json"))}
        ids = sorted(set(gts) & set(cla) & set(neu))
        ids = [i for i in ids if "no_corner_gt" not in gts[i].get("flags", [])]
        if d == "p33_eval":
            ids = [i for i in ids if "orientation-only" not in gts[i].get("flags", [])
                   and "non-document" not in gts[i].get("flags", [])]
        have, missing, p0, p4, p4r, prod, (ag, n) = prod_subset_scores(ev, d, gts, cla, neu, ids)
        per_set[d] = (have, missing, p0, p4, p4r, prod, (ag, n))
        tot_agree += ag
        tot_n += n
        L.append(f"## {d} (n={n} with prod fields, {missing} without)")
        L.append("")
        L.append("| policy | applied | loss>1% | loss>3% | meanLoss(all) | "
                 "meanEdge(marked, abst=0) | cov IoU>=.90 |")
        L.append("|---|---|---|---|---|---|---|")
        for label, r in (("P0 classic@0.60 (today)", p0),
                          ("P4 hull-analysis (agree@0.80)", p4),
                          (f"P4+rescue-analysis (T={RESCUE_T_CHOSEN}, k={RESCUE_K_CHOSEN}%)", p4r),
                          ("PROD (Kotlin hull or rescue)", prod)):
            L.append(f"| {label} | {r['applied']} ({r['applied'] / r['n']:.3f}) | "
                     f"{r['gt1']} | {r['gt3']} | {r['mean_loss']:.4f} | "
                     f"{r['mean_edge']:.4f} | {r['ok']} ({r['cov']:.3f}) |")
        L.append("")
        L.append(f"P4+rescue-vs-PROD decision agreement: {ag}/{n} = {ag / n:.3f} "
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
    L.append(f"## Pooled P4+rescue-vs-PROD agreement: {tot_agree}/{tot_n} = "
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
                        (f"P4+rescue-analysis (T={RESCUE_T_CHOSEN}, k={RESCUE_K_CHOSEN}%)", 4),
                        ("PROD (Kotlin hull or rescue)", 5)):
        n = sum(per_set[d][idx]["n"] for d in list(RESCUE_SETS))
        app = sum(per_set[d][idx]["applied"] for d in list(RESCUE_SETS))
        g1 = sum(per_set[d][idx]["gt1"] for d in list(RESCUE_SETS))
        g3 = sum(per_set[d][idx]["gt3"] for d in list(RESCUE_SETS))
        ml = sum(per_set[d][idx]["mean_loss"] * per_set[d][idx]["n"] for d in list(RESCUE_SETS)) / n if n else 0.0
        nm = sum(per_set[d][idx]["n_marked"] for d in list(RESCUE_SETS))
        me = sum(per_set[d][idx]["mean_edge"] * per_set[d][idx]["n_marked"] for d in list(RESCUE_SETS)) / nm if nm else 0.0
        ok = sum(per_set[d][idx]["ok"] for d in list(RESCUE_SETS))
        pools[label] = (n, app, g1, g3, ml, me, ok, nm)
        L.append(f"| {label} | {app} ({app / n:.3f}) | "
                 f"{g1} | {g3} | {ml:.4f} | "
                 f"{me:.4f} | {ok} ({ok / n:.3f}) |")
    L.append("")
    out = OUT.with_name("corner_policy_prod.md")
    out.write_text("\n".join(L) + "\n")
    print(f"wrote {out}")
    for d in list(RESCUE_SETS):
        have, missing, p0, p4, p4r, prod, (ag, n) = per_set[d]
        print(f"{d}: n={n} missing={missing} "
              f"P0(loss3={p0['gt3']},cov={p0['cov']:.3f}) "
              f"P4(loss3={p4['gt3']},cov={p4['cov']:.3f}) "
              f"P4R(loss3={p4r['gt3']},cov={p4r['cov']:.3f}) "
              f"PROD(loss3={prod['gt3']},cov={prod['cov']:.3f}) agree={ag}/{n}")
    return 0


def main_rescue() -> int:
    L = []
    L.append("# Corner rescue-policy comparison: P4 + DocQuad-alone rescue (S5/S6)")
    L.append("")
    L.append("Field report (Play 0.1.0, Galaxy S22, Smart mode): 5 photos where classic "
             "found NO quad while DocQuad was confident (0.73, 0.82, 0.86, 0.49, 0.21) "
             "-> P4 hull-agreement abstained (no crop). P4 is too strict when classic "
             "finds nothing and a confident DQ quad is thrown away.")
    L.append("")
    L.append("Rescue rule: P4 hull when classic (gate 0.60) and DQ (>= 0.5) agree "
             "(IoU >= 0.80); ELSE, when classic finds NO quad and DQ conf >= T, apply "
             "the DQ quad expanded outward by k% of the image diagonal (safety outset, "
             "clamped to the frame) iff it passes the geometric validity gate "
             "`acceptQuad` (conf >= 0.60, area 20-90%, convex, angles 30-150 deg, not "
             "near-full-frame); else abstain (S6: ambiguity keeps the original).")
    L.append("")
    L.append("Lexicographic S6 rule (D5 agreement precedent): (1) harmful crops first "
             "(applied loss > 3% / > 1% and mean edge-band loss over ALL images, "
             "abstention = 0), then (2) coverage (applied IoU >= 0.90). Pooled rank key: "
             "`(n_loss>3%, n_loss>1%, mean_edge, -coverage)`.")
    L.append("")
    L.append("p33_eval: only the 2 eye-annotated corner-GT images score for corners "
             "(`corner-gt-eye-25px`); the 9 `orientation-only` and 1 `non-document` rows "
             "carry placeholder full-frame corners and are excluded (GT uncertainty "
             "~25 px, curved spread: loss numbers are noisy, reported separately). "
             "Cost: DocQuad 13.4 MB download, ~48 ms infer at 2 threads (S22).")
    L.append("")
    rdata = {}
    for d in RESCUE_SETS:
        ev, gts, cla, neu, keep = load_rescue_set(d)
        rdata[d] = [Img(ev, d, i, gts, cla, neu) for i in keep]
    pooled4 = [g for d in [s for s in RESCUE_SETS if s != "p33_eval"] for g in rdata[d]]
    pooled5 = [g for d in RESCUE_SETS for g in rdata[d]]
    labels = ["P4 hull (agree@0.80)"] + \
        [f"P4+rescue T={t} k={k}%" for t in RESCUE_TS for k in RESCUE_KS]
    res4 = {d: {"P4 hull (agree@0.80)": score_all(rdata[d], ("P4", 0.80))} for d in RESCUE_SETS}
    for d in RESCUE_SETS:
        for t in RESCUE_TS:
            for k in RESCUE_KS:
                res4[d][f"P4+rescue T={t} k={k}%"] = score_rescue_all(rdata[d], t, k)
    pooled4r = {"P4 hull (agree@0.80)": score_all(pooled4, ("P4", 0.80))}
    pooled5r = {"P4 hull (agree@0.80)": score_all(pooled5, ("P4", 0.80))}
    for t in RESCUE_TS:
        for k in RESCUE_KS:
            pooled4r[f"P4+rescue T={t} k={k}%"] = score_rescue_all(pooled4, t, k)
            pooled5r[f"P4+rescue T={t} k={k}%"] = score_rescue_all(pooled5, t, k)
    for table, rmap, _plist in [("4-set pooled (n=269: eval+real_eval+hist_syn+hist_real)", pooled4r, None)] + \
            [(d, res4[d], None) for d in RESCUE_SETS]:
        n0 = rmap["P4 hull (agree@0.80)"]["n"]
        mk = rmap["P4 hull (agree@0.80)"]["n_marked"]
        L.append(f"## {table} (n={n0}, marked={mk})")
        L.append("")
        L.append("| policy | applied | loss>1% | loss>3% | meanLoss(all) | "
                 "meanEdge(marked, abst=0) | cov IoU>=.90 |")
        L.append("|---|---|---|---|---|---|---|")
        for label in labels:
            r = rmap[label]
            L.append(f"| {label} | {r['applied']} ({r['applied'] / r['n']:.3f}) | "
                     f"{r['gt1']} | {r['gt3']} | {r['mean_loss']:.4f} | "
                     f"{r['mean_edge']:.4f} | {r['ok']} ({r['cov']:.3f}) |")
        L.append("")
    def rank_key(label):
        r = pooled4r[label]
        return (r["gt3"], r["gt1"], r["mean_edge"], -r["cov"])
    ranked = sorted(labels, key=rank_key)
    L.append("## 4-set pooled ranking (lexicographic S6 order)")
    L.append("")
    L.append("| rank | policy | loss>3% | loss>1% | meanEdge | cov |")
    L.append("|---|---|---|---|---|---|")
    for ki, label in enumerate(ranked, 1):
        r = pooled4r[label]
        L.append(f"| {ki} | {label} | {r['gt3']} | {r['gt1']} | "
                 f"{r['mean_edge']:.4f} | {r['cov']:.3f} |")
    L.append("")
    L.append("## 5-set pooled (n=271, incl. p33 eye-GT x2, caveat above)")
    L.append("")
    L.append("| policy | applied | loss>1% | loss>3% | meanLoss(all) | "
             "meanEdge(marked, abst=0) | cov IoU>=.90 |")
    L.append("|---|---|---|---|---|---|---|")
    for label in labels:
        r = pooled5r[label]
        L.append(f"| {label} | {r['applied']} ({r['applied'] / r['n']:.3f}) | "
                 f"{r['gt1']} | {r['gt3']} | {r['mean_loss']:.4f} | "
                 f"{r['mean_edge']:.4f} | {r['ok']} ({r['cov']:.3f}) |")
    L.append("")
    chosen = f"P4+rescue T={RESCUE_T_CHOSEN} k={RESCUE_K_CHOSEN}%"
    w = pooled4r[chosen]
    p0 = pooled4r["P4 hull (agree@0.80)"]
    L.append("## Recommendation")
    L.append("")
    L.append(f"Recommended: **{chosen}**. 4-set pooled (n={w['n']}): {w['gt3']} applied "
             f"crops lose > 3% ({w['gt1']} > 1%), mean edge-band loss {w['mean_edge']:.4f} "
             f"(abstention = 0), coverage {w['cov']:.3f} ({w['ok']}/{w['n']} with IoU >= 0.90). "
             f"P4 alone ({p0['gt3']} > 3%, {p0['gt1']} > 1%, edge {p0['mean_edge']:.4f}, "
             f"coverage {p0['cov']:.3f}) is matched on the S6 harm criterion first, with "
             f"+{w['applied'] - p0['applied']} applied crops and +{w['ok'] - p0['ok']} good crops "
             "(all 3 rescues clean: loss <= 1%, IoU >= 0.90 on hist_syn). "
             "Field case covered: classic-null + confident DQ now crops instead of abstaining.")
    L.append("")
    L.append("Why this point: T=0.8 excludes the one harmful 4-set rescue (hist_real h30, "
             "DQ 0.747, loss 0.16 at k=1%) that T=0.6/0.7 would add; k=1% zeroes the "
             "hist_syn s42_v2 loss (0.038 -> 0.007) that k=0% keeps, while k=2% drops "
             "coverage (excess background pushes IoU below 0.90). T=0.9 keeps the same harm "
             "but rescues fewer (+1 vs +3). p33 (eye-GT, curved spread) is reported, not "
             "pooled for the decision: both rescues fire (DQ 0.94) with IoU 0.90/0.93 and "
             "loss 0.066/0.050 at k=1% (GT noise ~25 px inflates the loss; visually the "
             "crops are the wanted page crops where P4 abstains).")
    L.append("")
    L.append("Production note: the rescue quad is already a quad (outset DQ, clamped to "
             "the frame, re-validated by acceptQuad), so no hull fitting is needed; it "
             "applies as-is with no trim folding (S6 prefers the excess background), "
             "provenance `cornerSource=\"model-rescue\"` with confidence and outset.")
    L.append("")
    RESCUE_OUT.write_text("\n".join(L) + "\n")
    print(f"wrote {RESCUE_OUT} ({len(labels)} policies x {len(RESCUE_SETS) + 2} tables)")
    print("4-set pooled top-5:", ", ".join(
        f"{lb} (loss3={pooled4r[lb]['gt3']},cov={pooled4r[lb]['cov']:.3f})"
        for lb in ranked[:5]))
    return 0


def load_field50_sets():
    """Field50 primary set: singles (corner GT) + nocrop (no single page edge).
    Returns (singles_imgs, nocrop_infos, pooled_prev_imgs). nocrop_infos are
    lightweight (id, classic quad/conf, DQ quad/conf, IoU) for wrong-crop
    counting: any applied crop on a no-crop-expected photo is harmful (S6)."""
    ev = Path("/tmp/entropia-ml/field50_eval")
    gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "images").glob("*.json"))}
    cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "classic").glob("*.json"))}
    neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "neural").glob("*.json"))}
    ids = sorted(set(gts) & set(cla) & set(neu))
    single_ids = [i for i in ids if "no_corner_gt" not in gts[i].get("flags", [])]
    nocrop_ids = [i for i in ids if "no_crop_expected" in gts[i].get("flags", [])]
    singles = [Img(ev, "field50_eval", i, gts, cla, neu) for i in single_ids]
    # Nocrop wrong-crop infos: reuse Img for IoU math but never score loss vs
    # full-frame placeholder; only decision (applied vs abstain) matters.
    nocrop = [Img(ev, "field50_eval", i, gts, cla, neu) for i in nocrop_ids]
    prev = []
    for d in SETS:
        ev2, g2, c2, n2, keep = load_set(d)
        prev.extend([Img(ev2, d, i, g2, c2, n2) for i in keep])
    return singles, nocrop, prev, single_ids, nocrop_ids


def predict_field(kind, param, g: Img):
    """Field50 policy decision returning ('hull'|'rescue'|None, quad-or-tag).
    kind in ('P4', 'P6', 'rescue'): P4 = current hull; P6 = agree-hi hull;
    rescue = P4 hull else DQ-alone rescue (classic absent, DQ>=T, outset k%)."""
    cok = g.cq is not None and g.cc >= CLASSIC_GATE
    if kind == "P4":
        if cok and g.dq is not None and g.dc >= DQ_APPLY \
                and g.cd_iou == g.cd_iou and g.cd_iou >= 0.80:
            return ("hull", "u")
        return (None, None)
    if kind == "P6":
        a_hi, floor = param
        if not cok or g.dq is None or g.cd_iou is None or g.cd_iou != g.cd_iou:
            return (None, None)
        if (g.cd_iou >= a_hi and g.dc >= floor) or \
                (g.cd_iou >= 0.80 and g.dc >= DQ_APPLY):
            return ("hull", "u")
        return (None, None)
    if kind == "rescue":
        thresh, k_pct = param
        # P4 hull first (same as current production)
        if cok and g.dq is not None and g.dc >= DQ_APPLY \
                and g.cd_iou == g.cd_iou and g.cd_iou >= 0.80:
            return ("hull", "u")
        if (not cok) and g.dq is not None and g.dc >= thresh:
            rq = rescue_outset_px(g.dq, g.w, g.h, k_pct)
            if rq is not None and rescue_accept_quad(rq, g.w, g.h, g.dc):
                return ("rescue", rq)
        return (None, None)
    raise AssertionError((kind, param))


def score_field_singles(singles, kind, param):
    """Standard S6 counters on singles (GT corners exist)."""
    n = len(singles)
    app = gt1 = gt3 = ok = 0
    cl_all, el_all, el_n = [], [], 0
    harm = []
    for g in singles:
        dec, val = predict_field(kind, param, g)
        if dec is None:
            cl_all.append(0.0)
            if g.sides:
                el_all.append(0.0)
                el_n += 1
            continue
        if dec == "hull":
            m = g.metric("u")
        else:
            m = (lambda qq: (poly_metrics(g.gt, qq, g.w, g.h)["iou"],
                             poly_metrics(g.gt, qq, g.w, g.h)["content_loss"],
                             edge_loss(g.gt, qq, g.sides, g.w, g.h)))(val)
            # poly_metrics called twice for clarity; cheap for n=10
        assert m is not None
        iou, loss, e = m
        app += 1
        cl_all.append(loss)
        if loss > 0.01:
            gt1 += 1
        if loss > 0.03:
            gt3 += 1
            harm.append((g.id, iou, loss, e))
        if iou >= 0.90:
            ok += 1
        if g.sides:
            el_all.append(e if e == e else 1.0)
            el_n += 1
    mean = lambda xs: statistics.mean(xs) if xs else 0.0
    return {"n": n, "applied": app, "gt1": gt1, "gt3": gt3, "ok": ok,
            "cov": ok / n if n else 0.0, "mean_loss": mean(cl_all),
            "mean_edge": mean(el_all), "n_marked": el_n,
            "harm": sorted(harm, key=lambda t: -t[2])}


def count_wrong_crop(nocrop, kind, param):
    """Any applied crop on a no-crop-expected photo is harmful (S6)."""
    wrong = []
    for g in nocrop:
        dec, _ = predict_field(kind, param, g)
        if dec is not None:
            wrong.append(g.id)
    return wrong


def score_field_pooled(prev, singles, kind, param):
    """Pooled previous sets (269) + field50 singles (10) with standard counters."""
    # Reuse score_all with equivalent classic policies for pooled prev part is
    # complex (P6/rescue differ); instead score prev+singles uniformly here.
    all_imgs = prev + singles
    n = len(all_imgs)
    app = gt1 = gt3 = ok = 0
    cl_all, el_all, el_n = [], [], 0
    for g in all_imgs:
        dec, val = predict_field(kind, param, g)
        if dec is None:
            cl_all.append(0.0)
            if g.sides:
                el_all.append(0.0)
                el_n += 1
            continue
        if dec == "hull":
            m = g.metric("u")
        else:
            qq = val
            pm = poly_metrics(g.gt, qq, g.w, g.h)
            e = edge_loss(g.gt, qq, g.sides, g.w, g.h)
            m = (pm["iou"], pm["content_loss"], e)
        assert m is not None
        iou, loss, e = m
        app += 1
        cl_all.append(loss)
        if loss > 0.01:
            gt1 += 1
        if loss > 0.03:
            gt3 += 1
        if iou >= 0.90:
            ok += 1
        if g.sides:
            el_all.append(e if e == e else 1.0)
            el_n += 1
    mean = lambda xs: statistics.mean(xs) if xs else 0.0
    return {"n": n, "applied": app, "gt1": gt1, "gt3": gt3, "ok": ok,
            "cov": ok / n if n else 0.0, "mean_loss": mean(cl_all),
            "mean_edge": mean(el_all), "n_marked": el_n}


def main_field50() -> int:
    singles, nocrop, prev, single_ids, nocrop_ids = load_field50_sets()
    labels = []
    specs = []  # (label, kind, param)
    specs.append(("P4 hull (agree@0.80)", "P4", None))
    for a_hi, floor in AGREE_HI_GRID:
        labels.append(f"P6 agree-hi A={a_hi:.2f} floor={floor:.1f}")
        specs.append((f"P6 agree-hi A={a_hi:.2f} floor={floor:.1f}", "P6", (a_hi, floor)))
    for t in FIELD50_RESCUE_TS:
        for k in FIELD50_RESCUE_KS:
            specs.append((f"P4+rescue T={t} k={k}%", "rescue", (t, k)))
    # Score
    rows_f = {}
    rows_p = {}
    wrongs = {}
    for label, kind, param in specs:
        r = score_field_singles(singles, kind, param)
        w = count_wrong_crop(nocrop, kind, param)
        p = score_field_pooled(prev, singles, kind, param)
        rows_f[label] = r
        wrongs[label] = w
        rows_p[label] = p
    def harm_key(label):
        r = rows_f[label]
        # S6 harm first: wrong crops on no-crop-expected + loss>3% + loss>1%, then coverage
        return (len(wrongs[label]), r["gt3"], r["gt1"], r["mean_edge"], -r["cov"])
    ranked = sorted([lb for lb, _, _ in specs], key=harm_key)
    L = []
    L.append("# Field50 corner-policy comparison (S5/S6; 80%-question answered)")
    L.append("")
    L.append("Field50 (AGN 1912, Galaxy S22, PLAY 0.1.0 Smart): 10 single-page GT "
             "(hand-verified DQ-eye <10px + 1 manual grid+zoom for 00014; orientation "
             "by reading text, 49/50 neural correct, 00010 270->0) + 40 no-crop-expected "
             "(spreads/stacks on black cradle or desk; any applied crop is harmful, S6). "
             "Pooled = previous 4 sets (269) + field50 singles (10) = 279 with standard counters.")
    L.append("")
    L.append("Agreement family P6: hull when IoU >= A_hi with low DQ floor "
             "(0.0/0.1/0.2), else current P4 (IoU >= 0.80 and DQ >= 0.5). Rescue: "
             "P4 hull else DQ-alone when classic absent and DQ >= T with outset k% "
             "(T=0.4/0.5/0.6/0.7/0.8/0.9, k=1/2). No-crop-expected: any applied counts as harmful.")
    L.append("")
    L.append(f"## field50 singles (n={len(singles)}) + wrong-crop on nocrop (n={len(nocrop)})")
    L.append("")
    L.append("| policy | applied (singles) | correct IoU>=.90 | harm>1% | harm>3% | wrong-crop on nocrop (40) | meanEdge |")
    L.append("|---|---|---|---|---|---|---|")
    for label, _, _ in specs:
        r = rows_f[label]
        L.append(f"| {label} | {r['applied']} | {r['ok']} | {r['gt1']} | {r['gt3']} | {len(wrongs[label])} | {r['mean_edge']:.4f} |")
    L.append("")
    L.append("## pooled prev+field50-singles (n=279)")
    L.append("")
    L.append("| policy | applied | correct | harm>1% | harm>3% | meanEdge | cov |")
    L.append("|---|---|---|---|---|---|---|")
    for label, _, _ in specs:
        p = rows_p[label]
        L.append(f"| {label} | {p['applied']} | {p['ok']} | {p['gt1']} | {p['gt3']} | {p['mean_edge']:.4f} | {p['cov']:.3f} |")
    L.append("")
    L.append("## field50 ranking (S6 harm first: wrong-crop, loss>3%, loss>1%, edge, coverage)")
    L.append("")
    L.append("| rank | policy | wrong | loss>3% | loss>1% | cov |")
    L.append("|---|---|---|---|---|---|---|")
    for k, label in enumerate(ranked, 1):
        r = rows_f[label]
        L.append(f"| {k} | {label} | {len(wrongs[label])} | {r['gt3']} | {r['gt1']} | {r['cov']:.3f} |")
    L.append("")
    best = ranked[0]
    rb = rows_f[best]
    L.append("## Recommendation (field50 primary, S6 harm first)")
    L.append("")
    L.append(f"Recommended: **{best}**. field50 singles (n={rb['n']}): applied {rb['applied']}, "
             f"correct {rb['ok']}, harm>3% {rb['gt3']}, harm>1% {rb['gt1']}, "
             f"wrong-crop on nocrop {len(wrongs[best])}/40. Pooled (n=279): applied "
             f"{rows_p[best]['applied']}, correct {rows_p[best]['ok']}, harm>3% {rows_p[best]['gt3']}.")
    L.append("")
    FIELD50_OUT.write_text("\n".join(L) + "\n")
    print(f"wrote {FIELD50_OUT} ({len(specs)} policies)")
    for label in ranked[:6]:
        r = rows_f[label]
        print(f"{label}: applied={r['applied']} correct={r['ok']} harm3={r['gt3']} wrong={len(wrongs[label])} pooled_cov={rows_p[label]['cov']:.3f}")
    return 0


def main() -> int:
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--prod", action="store_true",
                    help="score the Kotlin production P4 path (prod_corner_* fields)")
    ap.add_argument("--rescue", action="store_true",
                    help="score the P4 + DocQuad-alone rescue family (T x k), "
                    "writes corner_policy_rescue.md; default output untouched")
    ap.add_argument("--field50", action="store_true",
                    help="score the field50 agreement-hi + rescue families, "
                    "writes corner_policy_field50.md; default output untouched")
    args = ap.parse_args()
    if args.field50:
        return main_field50()
    if args.rescue:
        return main_rescue()
    prod = args.prod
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
