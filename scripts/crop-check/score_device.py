#!/usr/bin/env python3
"""Score on-device crop JSONs against GT (T8 crop-check; English code/comments).

Reads device per-image JSONs (MlDeviceCropTest output, pulled under
DEVICE_ROOT/<set>_L<level>/<id>.json), GT sidecars in
/tmp/entropia-ml/<set>/images/<id>.json and the JVM harness quads in
/tmp/entropia-ml/<set>/classic/<id>.json (prod_corner_* fields, default
level 3). Metrics mirror scripts/ml-bench/field50_bench.py (correct
IoU>=0.90 and >=0.85, harm content-loss >3%/>1%, mean excess background,
per type via field50_bench.img_type) plus device-vs-JVM decision
agreement and quad IoU, and per-image latency p50/p90.

Imports field50_bench/score/corner_policy helpers read-only (no writes
to those modules, no output changes there).

Usage: /tmp/entropia-ml/venv/bin/python -I scripts/crop-check/score_device.py [--device-root DIR]
Writes score_device.json + score_device.md under /tmp/entropia-ml/crop-check/.
"""
from __future__ import annotations

import argparse
import json
import statistics
import sys
from pathlib import Path

HERE = Path(__file__).resolve()
REPO_ROOT = HERE.parents[2]
sys.path.insert(0, str(REPO_ROOT / "scripts" / "ml-bench"))
from field50_bench import TYPES, img_type  # noqa: E402 (read-only helpers)
from score import poly_metrics  # noqa: E402 (read-only helper)
from corner_policy import quad_iou  # noqa: E402 (read-only helper)

SETS = ("capturas_eval", "field50_eval")
LEVELS = (1, 3, 5)
OUT_DIR = Path("/tmp/entropia-ml/crop-check")
THRESHOLDS = (0.90, 0.85)


def load_gt(setname: str) -> dict:
    out = {}
    for f in sorted((Path(f"/tmp/entropia-ml/{setname}") / "images").glob("*.json")):
        g = json.loads(f.read_text())
        if "no_corner_gt" in g.get("flags", []) or "orientation-only" in g.get("flags", []) \
                or "non-document" in g.get("flags", []):
            continue
        out[g["id"]] = g
    return out


def load_device(device_root: Path, setname: str, level: int) -> dict:
    out = {}
    d = device_root / f"{setname}_L{level}"
    if not d.is_dir():
        return out
    for f in sorted(d.glob("*.json")):
        try:
            r = json.loads(f.read_text())
        except Exception:
            continue
        if r.get("id"):
            out[r["id"]] = r
    return out


def load_jvm(setname: str) -> dict:
    """JVM harness prod corner quads (level-3 default policy)."""
    out = {}
    for f in sorted((Path(f"/tmp/entropia-ml/{setname}") / "classic").glob("*.json")):
        try:
            c = json.loads(f.read_text())
        except Exception:
            continue
        q = c.get("prod_corner_quad")
        src = c.get("prod_corner_source")
        applied = src in ("classic+model-hull", "model-rescue") and isinstance(q, list) and len(q) == 4
        out[c["id"]] = q if applied else None
    return out


def metrics_for(ids: list, gt: dict, quads: dict) -> dict:
    n = len(ids)
    applied = 0
    ok90 = ok85 = h3 = h1 = 0
    ious, excesses, losses = [], [], []
    for i in ids:
        g = gt.get(i)
        q = quads.get(i)
        if g is None or q is None:
            losses.append(0.0)
            continue
        try:
            m = poly_metrics(g["corners"], q, g["page_w"], g["page_h"])
        except Exception:
            losses.append(0.0)
            continue
        applied += 1
        ious.append(m["iou"])
        excesses.append(m["excess_bg"])
        losses.append(m["content_loss"])
        if m["iou"] >= 0.90:
            ok90 += 1
        if m["iou"] >= 0.85:
            ok85 += 1
        if m["content_loss"] > 0.01:
            h1 += 1
        if m["content_loss"] > 0.03:
            h3 += 1
    mean = lambda xs: statistics.mean(xs) if xs else 0.0  # noqa: E731
    return {"n": n, "applied": applied, "det_rate": applied / n if n else 0.0,
            "ok90": ok90, "ok90_rate": ok90 / n if n else 0.0,
            "ok85": ok85, "ok85_rate": ok85 / n if n else 0.0,
            "harm3": h3, "harm3_rate": h3 / n if n else 0.0,
            "harm1": h1, "harm1_rate": h1 / n if n else 0.0,
            "mean_iou": mean(ious), "mean_excess": mean(excesses),
            "mean_loss": mean(losses)}


def pct(xs: list, p: float) -> float:
    if not xs:
        return float("nan")
    s = sorted(xs)
    idx = min(max(0, int(__import__("math").ceil(p * len(s))) - 1), len(s) - 1)
    return s[idx]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--device-root", default=str(OUT_DIR / "device"))
    args = ap.parse_args()
    device_root = Path(args.device_root)

    report = {"sets": {}, "latency": {}, "agreement": {}}
    lines = []
    lines.append("# Device crop scores (MlDeviceCropTest vs GT, vs JVM harness)")
    lines.append("")
    for setname in SETS:
        gt = load_gt(setname)
        jvm = load_jvm(setname)
        lines.append(f"## {setname} (GT corner images n={len(gt)})")
        lines.append("")
        lines.append("| level | n | applied | ok90 | ok85 | harm>3% | harm>1% | meanIoU | meanExcess | meanLoss |")
        lines.append("|---|---|---|---|---|---|---|---|---|---|---|")
        for level in LEVELS:
            dev = load_device(device_root, setname, level)
            ids = sorted(set(gt) & set(dev)) or sorted(gt)
            quads = {i: (dev.get(i) or {}).get("quad") for i in ids}
            # Keep only length-4 quads as applied.
            quads = {i: (q if isinstance(q, list) and len(q) == 4 else None) for i, q in quads.items()}
            m = metrics_for(ids, gt, quads)
            lat = sorted([(dev.get(i) or {}).get("ms") for i in ids
                          if isinstance((dev.get(i) or {}).get("ms"), (int, float))])
            p50 = pct(lat, 0.5) if lat else float("nan")
            p90 = pct(lat, 0.9) if lat else float("nan")
            report.setdefault("sets", {}).setdefault(setname, {})[f"L{level}"] = {
                **m, "ids": len(ids), "missing": sorted(set(gt) - set(dev)),
                "lat_ms": {"n": len(lat), "p50": p50, "p90": p90,
                           "min": min(lat) if lat else None, "max": max(lat) if lat else None}}
            report.setdefault("latency", {}).setdefault(setname, {})[f"L{level}"] = {
                "n": len(lat), "p50_ms": p50, "p90_ms": p90}
            f2 = lambda v: f"{v:.2f}"  # noqa: E731
            f4 = lambda v: f"{v:.4f}"  # noqa: E731
            lines.append(f"| L{level} | {m['n']} | {m['applied']} | {m['ok90']} ({m['ok90_rate']:.3f}) | "
                         f"{m['ok85']} ({m['ok85_rate']:.3f}) | {m['harm3']} | {m['harm1']} | "
                         f"{f2(m['mean_iou'])} | {f2(m['mean_excess'])} | {f4(m['mean_loss'])} |")
            # Per-type row detail goes to JSON + the type table below.
        lines.append("")
        # Per-type table (pooled L3 + L5 + L1 in JSON; markdown shows L3).
        for level in LEVELS:
            dev = load_device(device_root, setname, level)
            gt_all = load_gt(setname)
            by_type: dict = {}
            for i, g in gt_all.items():
                t = img_type(setname, g)
                if t is None:
                    continue
                by_type.setdefault(t, []).append(i)
            lines.append(f"### {setname} L{level} per type")
            lines.append("")
            lines.append("| type | n | applied | ok90 | ok85 | harm>3% | harm>1% | meanIoU |")
            lines.append("|---|---|---|---|---|---|---|---|")
            type_rows = {}
            for t in TYPES:
                ids = by_type.get(t, [])
                if not ids:
                    continue
                quads = {i: ((dev.get(i) or {}).get("quad")) for i in ids}
                quads = {i: (q if isinstance(q, list) and len(q) == 4 else None) for i, q in quads.items()}
                m = metrics_for(ids, gt_all, quads)
                type_rows[t] = m
                lines.append(f"| {t} | {m['n']} | {m['applied']} | {m['ok90']} | {m['ok85']} | "
                             f"{m['harm3']} | {m['harm1']} | {m['mean_iou']:.2f} |")
            report["sets"][setname][f"L{level}"]["per_type"] = type_rows
            lines.append("")
        # Device vs JVM agreement (L3 only: JVM harness runs the default policy).
        dev3 = load_device(device_root, setname, 3)
        common = sorted(set(gt) & set(dev3) & set(jvm))
        agree = both = 0
        ious = []
        for i in common:
            dq = (dev3.get(i) or {}).get("quad")
            dq = dq if isinstance(dq, list) and len(dq) == 4 else None
            jq = jvm.get(i)
            if (dq is None) == (jq is None):
                agree += 1
            if dq is not None and jq is not None:
                both += 1
                try:
                    v = quad_iou(dq, jq, gt[i]["page_w"], gt[i]["page_h"])
                    if v == v:
                        ious.append(v)
                except Exception:
                    pass
        agr = agree / len(common) if common else 0.0
        report["agreement"][setname] = {"n": len(common), "agree": agree, "agree_rate": agr,
                                        "both_applied": both,
                                        "mean_dj_iou": statistics.mean(ious) if ious else 0.0,
                                        "min_dj_iou": min(ious) if ious else None}
        lines.append(f"Device-vs-JVM L3 decision agreement on {setname}: "
                     f"{agree}/{len(common)} = {agr:.3f} (both applied {both}, "
                     f"mean device-JVM IoU {statistics.mean(ious) if ious else 0.0:.4f}).")
        lines.append("")
    (OUT_DIR / "score_device.json").write_text(json.dumps(report, indent=1, default=str))
    (OUT_DIR / "score_device.md").write_text("\n".join(lines) + "\n")
    print("\n".join(lines))
    print(f"wrote {OUT_DIR / 'score_device.json'} + {OUT_DIR / 'score_device.md'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
