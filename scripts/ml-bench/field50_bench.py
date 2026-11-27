#!/usr/bin/env python3
"""Field50 v2 + pooled type-balanced benchmark (T8/D6; S5/S6/S8). English code/comments.

Compares corner candidates with the user's agnostic requirement: NO tuning
for books. Reports per document type AND a macro-average over types
(single, newspaper, leaflet, stack, cover, spread) across field50 +
hist_real + hist_syn + real_eval + eval + p33_eval. The recommendation is
the policy with the best macro-average correct rate that does not increase
harm (content loss >3% / >1%) on ANY type versus measured current PROD
(Kotlin AutoCorrect prod_* fields: P6-HI hull + rescue@0.8, working tree).

GT with corner quads only (no_corner_gt / orientation-only / non-document
excluded). Type mapping (documented, visual where ambiguous):
  field50: type:single->single, type:stack->stack, type:cover->cover,
    type:spread->spread (v2 re-annotation).
  hist_syn: doctype leaflet/news/typed -> leaflet/newspaper/single.
  hist_real: doctype leaflet/typed/news -> leaflet/single/newspaper;
    book: h06,h07->single (typed pages), h09,h11->newspaper (open-paper
    spreads), h21,h25->spread (bound-book spreads), visually confirmed.
  eval (synthetic): layout newspaper->newspaper,
    letter/record/historical_scan->single.
  real_eval: all single (modern printouts, visually confirmed).
  p33_eval: p33-002,p33-003->single (loose sheets, visually confirmed).

Candidates (quad or None per image):
  classic-P0 (prod classic gate >=0.60), DQ@T (0.3/0.5/0.7/0.8),
  P4-hull (agree IoU>=0.80, DQ>=0.5), P4+rescue@0.8/k1, P6HI-hull
  (IoU>=0.90 any conf, else P4 rule), PROD-kotlin (measured prod_*
  quads), DALI@proxyT (lcnet100/t8, 0.0/0.3/0.5/0.7), DALI-P4/P6HI/
  rescue@0.8 analogs (same gates on the DocAligner quad + proxy conf).
Reuses score.poly_metrics and corner_policy helpers (read-only imports).

Writes /tmp/entropia-ml/field50/results_v2.md. Default outputs of
corner_policy.py / score.py untouched.
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from score import poly_metrics  # noqa: E402
from corner_policy import (  # noqa: E402
    hull_poly, quad_iou, rescue_outset_px, rescue_accept_quad,
)

SETS = ("field50_eval", "eval", "real_eval", "hist_syn", "hist_real", "p33_eval",
        "capturas_eval")
OUT = Path("/tmp/entropia-ml/field50/results_v2.md")
CLASSIC_GATE = 0.60
DQ_APPLY = 0.5
AGREE = 0.80
AGREE_HI = 0.90
RESCUE_T = 0.8
RESCUE_K = 1
DALI_TS = (0.0, 0.3, 0.5, 0.7)
DQ_TS = (0.3, 0.5, 0.7, 0.8)
TYPES = ("single", "newspaper", "leaflet", "stack", "cover", "spread")

HIST_BOOK_SINGLE = {"h06", "h07"}
HIST_BOOK_NEWS = {"h09", "h11"}
HIST_BOOK_SPREAD = {"h21", "h25"}


def img_type(setname: str, g: dict) -> str | None:
    fl = g.get("flags", [])
    if setname == "field50_eval":
        for f in fl:
            if f.startswith("type:"):
                return {"single": "single", "stack": "stack",
                        "cover": "cover", "spread": "spread"}[f[5:]]
        return None
    if setname == "hist_syn":
        return {"leaflet": "leaflet", "news": "newspaper",
                "typed": "single"}.get(g.get("doctype"))
    if setname == "hist_real":
        dt = g.get("doctype")
        if dt in ("leaflet", "typed", "news"):
            return {"leaflet": "leaflet", "typed": "single",
                    "news": "newspaper"}[dt]
        if dt == "book" or "book" in fl:
            if g["id"] in HIST_BOOK_SINGLE:
                return "single"
            if g["id"] in HIST_BOOK_NEWS:
                return "newspaper"
            if g["id"] in HIST_BOOK_SPREAD:
                return "spread"
        return None
    if setname == "eval":
        lay = g.get("layout")
        if lay == "newspaper":
            return "newspaper"
        if lay in ("letter", "record", "historical_scan"):
            return "single"
        return None
    if setname == "real_eval":
        return "single"
    if setname == "p33_eval":
        return "single" if g["id"] in ("p33-002", "p33-003") else None
    if setname == "capturas_eval":
        # Real archival taxonomy -> pooled agnostic types (D6):
        # clippings + bound La Capital volumes read as newspapers;
        # folded multi-panel sheets open flat like a small stack;
        # booklet spreads read as spreads (two-page outer boundary).
        for f in fl:
            if f.startswith("type:"):
                return {"newspaper-clipping": "newspaper",
                        "newspaper-bound-volume": "newspaper",
                        "leaflet": "leaflet",
                        "folded-sheet": "stack",
                        "single": "single",
                        "spread": "spread",
                        "booklet-spread": "spread",
                        "cover": "cover"}.get(f[5:])
        return None
    return None


def load_all():
    recs = {}
    for d in SETS:
        ev = Path(f"/tmp/entropia-ml/{d}")
        gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "images").glob("*.json"))}
        cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "classic").glob("*.json"))}
        neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
               for f in sorted((ev / "neural").glob("*.json"))}
        dali = {}
        for cfg, sub in (("lcnet100", "dali_lcnet"), ("t8", "dali_t8")):
            dd = ev / sub
            dali[cfg] = ({json.loads(f.read_text())["id"]:
                          json.loads(f.read_text())
                          for f in sorted(dd.glob("*.json"))} if dd.is_dir()
                         else {})
        for i, g in gts.items():
            fl = g.get("flags", [])
            if ("no_corner_gt" in fl or "orientation-only" in fl
                    or "non-document" in fl):
                continue
            if i not in cla or i not in neu:
                continue
            t = img_type(d, g)
            if t is None:
                continue
            cq = cla[i].get("quad")
            dq = neu[i].get("quad")
            pq = cla[i].get("prod_corner_quad")
            ps = cla[i].get("prod_corner_source")
            recs[f"{d}:{i}"] = {
                "gt": g["corners"], "w": g["page_w"], "h": g["page_h"],
                "type": t, "set": d,
                "cq": cq if cq and len(cq) == 4 else None,
                "cc": cla[i].get("confidence", 0.0) or 0.0,
                "dq": dq if dq and len(dq) == 4 else None,
                "dc": neu[i].get("confidence", 0.0) or 0.0,
                "pq": (pq if ps in ("classic+model-hull", "model-rescue")
                       and pq and len(pq) == 4 else None),
                "dali": {cfg: (dali[cfg].get(i) or {}) for cfg in dali},
            }
    return recs


def iou_quad(q1, q2, w, h):
    try:
        v = quad_iou(q1, q2, w, h)
        return None if v != v else v
    except Exception:
        return None


def decide(kind, param, r):
    cok = r["cq"] is not None and r["cc"] >= CLASSIC_GATE
    cd = (iou_quad(r["cq"], r["dq"], r["w"], r["h"])
          if (cok and r["dq"] is not None) else None)

    def hull():
        try:
            return hull_poly(r["cq"], r["dq"])
        except Exception:
            return None

    if kind == "PROD-kotlin":
        return r["pq"]
    if kind == "classic":
        return r["cq"] if cok else None
    if kind == "dq":
        return r["dq"] if (r["dq"] is not None and r["dc"] >= param) else None
    if kind == "P4":
        if cok and r["dq"] is not None and r["dc"] >= DQ_APPLY \
                and cd is not None and cd >= AGREE:
            return hull()
        return None
    if kind == "P6HI":
        if cok and r["dq"] is not None and cd is not None:
            if cd >= AGREE_HI or (cd >= AGREE and r["dc"] >= DQ_APPLY):
                return hull()
        return None
    if kind == "rescue":
        t, k = param
        q = decide("P4", None, r)
        if q is not None:
            return q
        if (not cok) and r["dq"] is not None and r["dc"] >= t:
            rq = rescue_outset_px(r["dq"], r["w"], r["h"], k)
            if rq is not None and rescue_accept_quad(rq, r["w"], r["h"], r["dc"]):
                return rq
        return None
    if kind.startswith("dali"):
        cfg = param[0]
        d = r["dali"].get(cfg, {}) or {}
        dq = d.get("quad")
        dc = d.get("proxy_conf", 0.0) or 0.0
        da = iou_quad(r["cq"], dq, r["w"], r["h"]) \
            if (cok and dq is not None) else None

        def dhull():
            try:
                return hull_poly(r["cq"], dq)
            except Exception:
                return None

        if kind == "dali":
            return dq if (dq is not None and dc >= param[1]) else None
        if kind == "daliP4":
            if cok and dq is not None and dc >= DQ_APPLY \
                    and da is not None and da >= AGREE:
                return dhull()
            return None
        if kind == "daliP6HI":
            if cok and dq is not None and da is not None:
                if da >= AGREE_HI or (da >= AGREE and dc >= DQ_APPLY):
                    return dhull()
            return None
        if kind == "daliRescue":
            t, k = param[1], param[2]
            q = decide("daliP4", (cfg,), r)
            if q is not None:
                return q
            if (not cok) and dq is not None and dc >= t:
                rq = rescue_outset_px(dq, r["w"], r["h"], k)
                if rq is not None and rescue_accept_quad(rq, r["w"], r["h"], dc):
                    return rq
            return None
    raise AssertionError(kind)


CANDIDATES = ([("classic-P0", "classic", None)]
              + [(f"DQ@{t:g}", "dq", t) for t in DQ_TS]
              + [("P4-hull", "P4", None),
                 ("P4+rescue@0.8", "rescue", (RESCUE_T, RESCUE_K)),
                 ("P6HI-hull", "P6HI", None),
                 ("PROD-kotlin", "PROD-kotlin", None)]
              + [(f"DALI-{c}@{t:g}", "dali", (c, t))
                 for c in ("lcnet100", "t8") for t in DALI_TS]
              + [(f"DALI-{c}-P4", "daliP4", (c,)) for c in ("lcnet100", "t8")]
              + [(f"DALI-{c}-P6HI", "daliP6HI", (c,))
                 for c in ("lcnet100", "t8")]
              + [(f"DALI-{c}-rescue@0.8", "daliRescue", (c, 0.8, 1))
                 for c in ("lcnet100", "t8")])


def score_subset(recs, kind, param):
    n_all = len(recs)
    app = ok = gt1 = gt3 = errors = 0
    ious, losses = [], []
    for r in recs:
        q = decide(kind, param, r)
        if q is None:
            losses.append(0.0)
            continue
        try:
            m = poly_metrics(r["gt"], q, r["w"], r["h"])
        except Exception:
            # A metric failure is a measurement error, not an abstain:
            # count it and exclude it from n instead of scoring a
            # silent zero loss (which flattered the mean loss).
            errors += 1
            continue
        app += 1
        ious.append(m["iou"])
        losses.append(m["content_loss"])
        if m["iou"] >= 0.90:
            ok += 1
        if m["content_loss"] > 0.01:
            gt1 += 1
        if m["content_loss"] > 0.03:
            gt3 += 1
    mean = lambda xs: statistics.mean(xs) if xs else 0.0
    n = n_all - errors
    return {"n": n, "errors": errors, "applied": app, "det": app / n if n else 0.0,
            "correct": ok, "correct_rate": ok / n if n else 0.0,
            "mean_iou": mean(ious), "harm1": gt1,
            "harm1_rate": gt1 / n if n else 0.0, "harm3": gt3,
            "harm3_rate": gt3 / n if n else 0.0,
            "mean_loss": mean(losses)}


def main() -> int:
    recs = load_all()
    by_type = {t: [r for r in recs.values() if r["type"] == t] for t in TYPES}
    print("counts: " + ", ".join(
        f"{t}={len(by_type[t])}(" + ",".join(
            f"{s}:{sum(1 for r in by_type[t] if r['set'] == s)}"
            for s in SETS if sum(1 for r in by_type[t] if r["set"] == s))
        + ")" for t in TYPES))
    rows = {}
    for label, kind, param in CANDIDATES:
        per = {t: score_subset(by_type[t], kind, param) for t in TYPES}
        f50 = score_subset([r for r in recs.values()
                            if r["set"] == "field50_eval"], kind, param)
        f50t = {t: score_subset([r for r in by_type[t]
                                 if r["set"] == "field50_eval"], kind, param)
                for t in TYPES}
        allr = score_subset(list(recs.values()), kind, param)
        macro_ok = statistics.mean(per[t]["correct_rate"] for t in TYPES
                                   if per[t]["n"])
        rows[label] = {"per": per, "f50": f50, "f50t": f50t, "all": allr,
                       "macro_ok": macro_ok}
        print(f"{label}: macro_ok={macro_ok:.3f} f50={f50['correct']}/{f50['n']} "
              f"all_ok={allr['correct']}/{allr['n']} all_h3={allr['harm3']}")
    prod = rows["PROD-kotlin"]["per"]
    best = None
    for label in rows:
        if label == "PROD-kotlin":
            continue
        p = rows[label]["per"]
        okk = all(p[t]["harm3"] <= prod[t]["harm3"]
                  and p[t]["harm1"] <= prod[t]["harm1"] for t in TYPES
                  if p[t]["n"] and prod[t]["n"])
        if okk and (best is None
                    or rows[label]["macro_ok"] > rows[best]["macro_ok"]):
            best = label
    write_report(by_type, rows, prod, best)
    return 0


def write_report(by_type, rows, prod, best):
    L = []
    L.append("# field50 v2 + pooled type-balanced benchmark (S5/S6/S8; D6)")
    L.append("")
    L.append("Agnostic across document types: no policy or threshold was "
             "tuned for books; all gates (0.60/0.5/0.80/0.90/0.8) come from "
             "previous 4-set precedent. Macro-average = mean of per-type "
             "rates over single / newspaper / leaflet / stack / cover / "
             "spread. Harm = content loss (S6) >1% / >3%; correct = "
             "IoU>=0.90; detection = applied/n; abstains score loss 0. "
             "capturas_eval (62 real archival photos: clippings, a leaflet, "
             "folded sheets, singles incl. 10 handwritten, bound La Capital "
             "volumes, booklet spreads, covers) is the most representative "
             "real material; its taxonomy merges into the pooled types "
             "(clipping/bound-volume->newspaper, folded-sheet->stack, "
             "booklet-spread/spread->spread).")
    L.append("")
    L.append("## Image counts (scored corner GT only)")
    L.append("")
    L.append("| type | field50 | eval | real_eval | hist_syn | hist_real | "
             "p33 | capturas | total |")
    L.append("|---|---|---|---|---|---|---|---|---|")
    for t in TYPES:
        cs = [sum(1 for r in by_type[t] if r["set"] == s) for s in SETS]
        L.append(f"| {t} | {' | '.join(map(str, cs))} | {len(by_type[t])} |")
    L.append("")
    L.append("## field50 v2 per type (new spread-outer GT, n=50)")
    L.append("")
    L.append("| candidate | spread/40 app,ok,h3,h1 | cover/5 | stack/3 | "
             "single/2 | f50 ok/50 |")
    L.append("|---|---|---|---|---|---|")
    for label, _, _ in CANDIDATES:
        f = rows[label]["f50t"]

        def cell(t):
            s = f[t]
            return f"{s['applied']},{s['correct']},{s['harm3']},{s['harm1']}" \
                if s["n"] else "-"
        L.append(f"| {label} | {cell('spread')} | {cell('cover')} | "
                 f"{cell('stack')} | {cell('single')} | "
                 f"{rows[label]['f50']['correct']} |")
    L.append("")
    L.append("## Pooled per type: correct IoU>=0.90 (count/n) / harm>3% "
             "/ harm>1% / applied / meanIoU / meanLoss")
    L.append("")
    L.append("| candidate | " + " | ".join(TYPES) + " | macro_ok |")
    L.append("|---|" + "---|" * (len(TYPES) + 1))
    for label, _, _ in CANDIDATES:
        p = rows[label]["per"]

        def cell(t):
            s = p[t]
            return (f"{s['correct']}/{s['n']},{s['harm3']},{s['harm1']},"
                    f"{s['applied']},{s['mean_iou']:.2f},{s['mean_loss']:.4f}")
        L.append(f"| {label} | " + " | ".join(cell(t) for t in TYPES)
                 + f" | {rows[label]['macro_ok']:.3f} |")
    L.append("")
    L.append("## Measured PROD (Kotlin P6-HI + rescue@0.8) per type")
    L.append("")
    L.append("| type | n | applied | ok | harm>1% | harm>3% | meanIoU |")
    L.append("|---|---|---|---|---|---|---|")
    for t in TYPES:
        s = prod[t]
        L.append(f"| {t} | {s['n']} | {s['applied']} | {s['correct']} | "
                 f"{s['harm1']} | {s['harm3']} | {s['mean_iou']:.3f} |")
    L.append("")
    L.append("## Type conflicts (candidate helps one type, hurts another "
             "vs PROD)")
    L.append("")
    for label, _, _ in CANDIDATES:
        if label == "PROD-kotlin":
            continue
        p = rows[label]["per"]
        better = [t for t in TYPES
                  if p[t]["correct"] > prod[t]["correct"] + max(1, prod[t]["n"] // 20)]
        worse_h = [t for t in TYPES
                   if p[t]["harm3"] > prod[t]["harm3"]
                   or p[t]["harm1"] > prod[t]["harm1"]]
        worse_ok = [t for t in TYPES if p[t]["correct"] < prod[t]["correct"] - max(
            1, prod[t]["n"] // 20)]
        if better or worse_h or worse_ok:
            L.append(f"- {label}: +correct {better or '-'}; "
                     f"+harm {worse_h or '-'}; -correct {worse_ok or '-'}.")
    L.append("")
    L.append("## Recommendation (macro-average, no type worse on harm)")
    L.append("")
    if best is None:
        L.append("Recommended: **PROD-kotlin (current tree: P6-HI hull + "
                 "rescue@0.8) — commit the uncommitted P6-HI change**. No "
                 "challenger passes the harm constraint; conflicts above "
                 "show challengers win isolated types only by raising harm "
                 "elsewhere.")
    else:
        L.append(f"Recommended: **{best}** "
                 f"(macro correct {rows[best]['macro_ok']:.3f} vs PROD "
                 f"{rows['PROD-kotlin']['macro_ok']:.3f}). Constraint: every "
                 "type harm>3% and harm>1% <= measured PROD.")
    L.append("")
    OUT.write_text("\n".join(L) + "\n")
    print(f"wrote {OUT}; recommended={best}")


if __name__ == "__main__":
    sys.exit(main())
