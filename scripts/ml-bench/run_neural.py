#!/usr/bin/env python3
"""Phase-0 neural runner: DocQuadNet-256 corners+mask and PP-LCNet_x1_0_doc_ori.

Faithful Python port of the makeacopy reference pipeline (Apache-2.0, (c) 2026
Christian Kierdorf; see credit note in README):
  pre:   RGB 0..1 NCHW float32, bilinear resize, black letterbox 256x256
         (DocQuadDetector.renderLetterbox256 + bitmapToNchwFloat01)
  post:  argmax peaks + REFINE_5X5_QUADRATIC subpixel, PCA mask->quad with V1
         canonicalization, choosePath (corners vs mask), letterbox inverse,
         confidence = minPeakProb * cornerMaskIou (DocQuadPostprocessor)
  ori:   PaddleClas ResizeImage(resize_short=256) + CropImage(224) +
         NormalizeImage(scale=1/255, ImageNet mean/std) + ToCHW; labels 0/90/180/270.

Runs on desktop CPU (onnxruntime) — timings are a desktop proxy, NOT phone numbers.
Usage: python3 -I run_neural.py <models_dir> <images_dir> <out_dir>
Writes <out_dir>/<id>.json per image.
"""
from __future__ import annotations

import json
import math
import sys
import time
from pathlib import Path

import cv2
import numpy as np
import onnxruntime as ort
from PIL import Image

LABELS = ["0", "90", "180", "270"]
ORI_MEAN = np.array([0.485, 0.456, 0.406], np.float32)
ORI_STD = np.array([0.229, 0.224, 0.225], np.float32)


# ---------------------------------------------------------------- letterbox
def letterbox(src_w: int, src_h: int, dst: int = 256):
    s = min(dst / src_w, dst / src_h)
    return s, (dst - src_w * s) / 2.0, (dst - src_h * s) / 2.0


def docquad_input(pil_rgb: Image.Image) -> tuple[np.ndarray, tuple]:
    w, h = pil_rgb.size
    s, ox, oy = letterbox(w, h)
    nw, nh = max(1, round(w * s)), max(1, round(h * s))
    small = pil_rgb.resize((nw, nh), Image.BILINEAR)
    canvas = Image.new("RGB", (256, 256), (0, 0, 0))
    canvas.paste(small, (round(ox), round(oy)))
    a = np.asarray(canvas, np.float32) / 255.0
    return a.transpose(2, 0, 1)[None], (s, ox, oy, w, h)


# ---------------------------------------------------------------- postprocess (port of DocQuadPostprocessor)
def _sigmoid(x: float) -> float:
    return 1.0 / (1.0 + math.exp(-x))


def _argmax(hm: np.ndarray) -> tuple[int, int, float]:
    i = int(np.argmax(hm))
    y, x = divmod(i, 64)
    return x, y, float(hm[y, x])


def refine5x5(hm: np.ndarray) -> tuple[float, float]:
    bx, by, _ = _argmax(hm)
    dx, dy = 0.0, 0.0
    okx = okY = False
    if 0 < bx < 63:
        l, c, r = hm[by, bx - 1], hm[by, bx], hm[by, bx + 1]
        den = l - 2 * c + r
        if den < -1e-12:
            dx = min(0.5, max(-0.5, 0.5 * (l - r) / den))
            okx = True
    if 0 < by < 63:
        t, c, b = hm[by - 1, bx], hm[by, bx], hm[by + 1, bx]
        den = (t - 2 * c + b)
        if den < -1e-12:
            dy = min(0.5, max(-0.5, 0.5 * (t - b) / den))
            okY = True
    if okx or okY:
        return (bx + 0.5 + dx) * 4.0, (by + 0.5 + dy) * 4.0
    x0, x1 = max(0, bx - 2), min(63, bx + 2)
    y0, y1 = max(0, by - 2), min(63, by + 2)
    win = hm[y0:y1 + 1, x0:x1 + 1]
    m = float(win.max())
    w = np.exp(win - m)
    xs = np.arange(x0, x1 + 1) + 0.5
    ys = np.arange(y0, y1 + 1) + 0.5
    sw = float(w.sum())
    return float((w.sum(0) * xs).sum() / sw) * 4.0, float((w.sum(1) * ys).sum() / sw) * 4.0


def _orient(ax, ay, bx, by, cx, cy) -> float:
    return (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)


def _on_seg(ax, ay, bx, by, px, py, eps=1e-9) -> bool:
    return (abs(_orient(ax, ay, bx, by, px, py)) <= eps
            and min(ax, bx) - eps <= px <= max(ax, bx) + eps
            and min(ay, by) - eps <= py <= max(ay, by) + eps)


def _sign(v: float, eps=1e-9) -> int:
    return 0 if abs(v) <= eps else (1 if v > 0 else -1)


def _seg_int(a, b, c, d) -> bool:
    o1, o2 = _orient(*a, *b, *c), _orient(*a, *b, *d)
    o3, o4 = _orient(*c, *d, *a), _orient(*c, *d, *b)
    s = (_sign(o1), _sign(o2), _sign(o3), _sign(o4))
    if s[0] == 0 and _on_seg(*a, *b, *c):
        return True
    if s[1] == 0 and _on_seg(*a, *b, *d):
        return True
    if s[2] == 0 and _on_seg(*c, *d, *a):
        return True
    if s[3] == 0 and _on_seg(*c, *d, *b):
        return True
    return (s[0] != s[1]) and (s[2] != s[3])


def self_intersects(q) -> bool:
    return _seg_int(q[0], q[1], q[2], q[3]) or _seg_int(q[1], q[2], q[3], q[0])


def is_convex(q) -> bool:
    s = 0
    for i in range(4):
        cr = _orient(*q[i], *q[(i + 1) % 4], *q[(i + 2) % 4])
        if abs(cr) <= 1e-9:
            return False
        sgn = 1 if cr > 0 else -1
        if s == 0:
            s = sgn
        elif s != sgn:
            return False
    return True


def _oob1d(v, lo, hi) -> float:
    return (lo - v) if v < lo else ((v - hi) if v > hi else 0.0)


def oob_sum(q, w=256.0, h=256.0, tol=2.0) -> float:
    return sum(_oob1d(x, -tol, w - 1 + tol) + _oob1d(y, -tol, h - 1 + tol) for x, y in q)


def oob_max(q, w=256.0, h=256.0, tol=2.0) -> float:
    return max(_oob1d(x, -tol, w - 1 + tol) + _oob1d(y, -tol, h - 1 + tol) for x, y in q)


def _area(q) -> float:
    return abs(sum(q[i][0] * q[(i + 1) % 4][1] - q[(i + 1) % 4][0] * q[i][1] for i in range(4))) / 2


def _edges(q) -> tuple[float, float]:
    ds = [math.hypot(q[i][0] - q[(i + 1) % 4][0], q[i][1] - q[(i + 1) % 4][1]) for i in range(4)]
    return min(ds), max(ds)


def quad_penalty_geom(q) -> float:
    try:
        if q is None or len(q) != 4 or any(len(p) != 2 for p in q):
            return 1e6
        if any(not math.isfinite(v) for p in q for v in p):
            return 1e6
    except TypeError:
        return 1e6
    pen = 0.0
    oob = oob_sum(q)
    if oob > 0:
        pen += oob * 10.0
    om = oob_max(q)
    if om > 16.0:
        pen += 1e5 + (om - 16.0) * 1000.0
    if self_intersects(q):
        pen += 1e6
    if not is_convex(q):
        pen += 1e6
    if not (_area(q) > 1.0):
        pen += 1e6
    emin, emax = _edges(q)
    if emin < 8.0:
        pen += (8.0 - emin) * 1000.0
    r = emax / max(emin, 1e-9)
    if r > 25.0:
        pen += (r - 25.0) * 100.0
    return pen


def _point_in_poly(q, px, py) -> bool:
    for i in range(4):
        j = (i + 1) % 4
        if _on_seg(*q[i], *q[j], px, py):
            return True
    inside = False
    for i, j in [(0, 3), (1, 0), (2, 1), (3, 2)]:
        xi, yi = q[i]
        xj, yj = q[j]
        if ((yi > py) != (yj > py)) and (px < (xj - xi) * (py - yi) / (yj - yi) + xi):
            inside = not inside
    return inside


def mask_disagreement(q256, mask: np.ndarray) -> float:
    q64 = [(x / 4.0, y / 4.0) for x, y in q256]
    bad = 0
    for gy in (0, 8, 16, 24, 32, 40, 48, 56):
        for gx in (0, 8, 16, 24, 32, 40, 48, 56):
            in_q = _point_in_poly(q64, gx + 0.5, gy + 0.5)
            in_m = _sigmoid(float(mask[gy, gx])) > 0.5
            if in_q != in_m:
                bad += 1
    return bad * 10.0


def canonical_v1(pts) -> list:
    cx = sum(p[0] for p in pts) / 4
    cy = sum(p[1] for p in pts) / 4
    order = sorted(range(4), key=lambda i: (math.atan2(pts[i][1] - cy, pts[i][0] - cx), i))
    tl = min(range(4), key=lambda k: (pts[order[k]][0] + pts[order[k]][1], k))
    return [list(pts[order[(tl + i) % 4]]) for i in range(4)]


def quad_from_mask(mask: np.ndarray, fallback) -> tuple[list, bool]:
    prob = 1.0 / (1.0 + np.exp(-mask.astype(np.float64)))
    ys, xs = np.nonzero(prob > 0.5)
    if len(xs) == 0:
        return [list(map(float, p)) for p in fallback], True
    cx, cy = xs.mean() + 0.5, ys.mean() + 0.5
    dx, dy = xs + 0.5 - cx, ys + 0.5 - cy
    n = len(xs)
    sxx, sxy, syy = (dx * dx).sum() / n, (dx * dy).sum() / n, (dy * dy).sum() / n
    if not (math.isfinite(sxx + syy)) or (sxx + syy) < 1e-12:
        return [list(map(float, p)) for p in fallback], True
    tr = sxx + syy
    disc = math.sqrt(max(0.0, tr * tr / 4 - (sxx * syy - sxy * sxy)))
    lam1 = tr / 2 + disc
    if abs(sxy) > 1e-12:
        v1x, v1y = lam1 - syy, sxy
    else:
        v1x, v1y = (1.0, 0.0) if sxx >= syy else (0.0, 1.0)
    nn = math.hypot(v1x, v1y)
    if nn == 0 or not math.isfinite(nn):
        return [list(map(float, p)) for p in fallback], True
    v1x, v1y = v1x / nn, v1y / nn
    v2x, v2y = -v1y, v1x
    u = dx * v1x + dy * v1y
    v = dx * v2x + dy * v2y
    umin, umax, vmin, vmax = u.min(), u.max(), v.min(), v.max()
    if not all(map(math.isfinite, (umin, umax, vmin, vmax))) or umax - umin < 1e-12 or vmax - vmin < 1e-12:
        return [list(map(float, p)) for p in fallback], True
    q64 = [[cx + umax * v1x + vmax * v2x, cy + umax * v1y + vmax * v2y],
           [cx + umin * v1x + vmax * v2x, cy + umin * v1y + vmax * v2y],
           [cx + umin * v1x + vmin * v2x, cy + umin * v1y + vmin * v2y],
           [cx + umax * v1x + vmin * v2x, cy + umax * v1y + vmin * v2y]]
    return [[p[0] * 4.0, p[1] * 4.0] for p in canonical_v1(q64)], False


def corner_mask_iou(corners256, mask: np.ndarray) -> float:
    q = [(x / 4.0, y / 4.0) for x, y in corners256]
    inter = union = 0
    for y in range(64):
        cy = y + 0.5
        cuts = []
        for i in range(4):
            ax, ay = q[i]
            bx, by = q[(i + 1) % 4]
            if (ay > cy) != (by > cy):
                cuts.append(ax + (cy - ay) * (bx - ax) / (by - ay))
        cuts.sort()
        k, inside = 0, False
        for x in range(64):
            cx = x + 0.5
            while k < len(cuts) and cuts[k] <= cx:
                inside = not inside
                k += 1
            in_m = float(mask[y, x]) > 0.0
            if inside and in_m:
                inter += 1
            if inside or in_m:
                union += 1
    return inter / union if union else 0.0


def has_low_peak_margin(heat: np.ndarray) -> bool:
    for c in range(4):
        hm = heat[c]
        mean = float(hm.mean())
        std = float(hm.std())
        if std > 1e-6 and (float(hm.max()) - mean) / std < 5.0:
            return True
    return False


def postprocess(heat: np.ndarray, mask: np.ndarray, lb) -> dict:
    corners256 = [list(refine5x5(heat[c])) for c in range(4)]
    m = mask[0]
    cnt = int((1.0 / (1.0 + np.exp(-m.astype(np.float64))) > 0.5).sum())
    mean = float((1.0 / (1.0 + np.exp(-m.astype(np.float64)))).mean())
    mq, used_fb = quad_from_mask(m, corners256)
    pA_geom = quad_penalty_geom(corners256)
    pA = pA_geom + mask_disagreement(corners256, m)
    if used_fb:
        chosen, src, pB = corners256, "CORNERS", float("inf")
    else:
        pB = quad_penalty_geom(mq)
        if pA_geom >= 1e5 and pB < 1e5:
            chosen, src = mq, "MASK"
        elif pB >= 1e5:
            chosen, src = corners256, "CORNERS"
        else:
            md = max(math.hypot(a[0] - b[0], a[1] - b[1]) for a, b in zip(corners256, mq))
            if md > 32.0:
                chosen, src = corners256, "CORNERS"
            elif pB < pA_geom - 50.0:
                chosen, src = mq, "MASK"
            else:
                chosen, src = corners256, "CORNERS"
    s, ox, oy, _, _ = lb
    chosen_orig = [[(x - ox) / s, (y - oy) / s] for x, y in chosen]
    min_peak = min(_sigmoid(float(heat[c].max())) for c in range(4))
    iou = corner_mask_iou(corners256, m)
    conf = min_peak * iou
    susp = None
    if has_low_peak_margin(heat):
        susp = "LOW_PEAK_MARGIN"
    elif mean > 0.45 and cnt < 100:
        susp = "MASK_DIFFUSE"
    elif used_fb and pA >= 1e4:
        susp = "MASK_FALLBACK_AND_PCORNER"
    elif not used_fb and src == "CORNERS":
        md = max(math.hypot(a[0] - b[0], a[1] - b[1]) for a, b in zip(chosen, mq))
        if md > 64.0:
            susp = "DISAGREE_64PX"
    if susp is None:
        pen = pB if src == "MASK" else pA
        if pen >= 1e4:
            susp = "GEOMETRY_IMPLAUSIBLE"
    return {"quad": chosen_orig, "source": src, "penalty_corners": pA,
            "penalty_mask": pB, "confidence": conf, "min_peak_prob": min_peak,
            "corner_mask_iou": iou, "mask_count": cnt, "mask_mean": mean,
            "mask_fallback": used_fb, "suspicious": susp}


# ---------------------------------------------------------------- orientation (PaddleClas port)
def ori_input(pil_rgb: Image.Image) -> np.ndarray:
    w, h = pil_rgb.size
    sc = 256.0 / min(w, h)
    img = pil_rgb.resize((round(w * sc), round(h * sc)), Image.BILINEAR)
    w2, h2 = img.size
    l, t = (w2 - 224) // 2, (h2 - 224) // 2
    crop = img.crop((l, t, l + 224, t + 224))
    a = np.asarray(crop, np.float32) / 255.0
    a = (a - ORI_MEAN) / ORI_STD
    return a.transpose(2, 0, 1)[None].astype(np.float32)


def softmax(x: np.ndarray) -> np.ndarray:
    e = np.exp(x - x.max(-1, keepdims=True))
    return e / e.sum(-1, keepdims=True)


def to_probs(raw: np.ndarray) -> np.ndarray:
    """Probability handling for PP-LCNet_x1_0_doc_ori `fetch_name_0`.

    The published model output is ALREADY a softmax probability vector
    (rows sum to 1.0, clear pages peak above 0.8), so it passes through
    unchanged. Anything else (non-negative but off-sum, or with negative
    entries, e.g. bare logits from a re-export) falls back to a softmax.
    Mirrors DocOrientationClassifier.probabilitiesFromOutput (Kotlin).
    """
    v = np.asarray(raw, dtype=np.float64).reshape(-1)
    if v.size and bool((v >= 0).all()) and abs(float(v.sum()) - 1.0) <= 1e-3:
        return v.astype(np.float32)
    return softmax(v).astype(np.float32)


def gt_crop(pil_rgb: Image.Image, corners) -> Image.Image:
    q = np.array(corners, np.float32)
    e01 = np.linalg.norm(q[1] - q[0])
    e12 = np.linalg.norm(q[2] - q[1])
    e23 = np.linalg.norm(q[3] - q[2])
    e30 = np.linalg.norm(q[0] - q[3])
    W = int(round(max((e01 + e23) / 2, 1)))
    H = int(round(max((e12 + e30) / 2, 1)))
    M = cv2.getPerspectiveTransform(q, np.array([[0, 0], [W, 0], [W, H], [0, H]], np.float32))
    w = cv2.warpPerspective(cv2.cvtColor(np.array(pil_rgb), cv2.COLOR_RGB2BGR), M, (W, H),
                           flags=cv2.INTER_LINEAR)
    return Image.fromarray(cv2.cvtColor(w, cv2.COLOR_BGR2RGB))


def main() -> int:
    models, imgdir, outdir = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
    outdir.mkdir(parents=True, exist_ok=True)
    so = ort.SessionOptions()
    so.log_severity_level = 3
    dq = ort.InferenceSession(str(models / "docquadnet-256" / "docquadnet256_trained_opset17.ort"),
                              so, providers=["CPUExecutionProvider"])
    po = ort.InferenceSession(str(models / "pp-lcnet-doc-ori" / "inference.onnx"),
                              so, providers=["CPUExecutionProvider"])
    metas = sorted(imgdir.glob("*.json"))
    print(f"{len(metas)} images")
    for mi, mf in enumerate(metas):
        meta = json.loads(mf.read_text())
        t_all = time.perf_counter()
        pil = Image.open(str(imgdir / meta["image"])).convert("RGB")
        t0 = time.perf_counter()
        inp, lb = docquad_input(pil)
        t_pre = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        heat, mask = dq.run(None, {"input": inp})
        t_inf = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        res = postprocess(heat[0], mask[0], lb)
        t_post = (time.perf_counter() - t0) * 1000
        t0 = time.perf_counter()
        oi = ori_input(pil)
        pf = to_probs(po.run(None, {"x": oi})[0][0])
        li_f = int(pf.argmax())
        crop = gt_crop(pil, meta["corners"])
        oc = ori_input(crop)
        pc = to_probs(po.run(None, {"x": oc})[0][0])
        li_c = int(pc.argmax())
        t_ori = (time.perf_counter() - t0) * 1000
        out = {
            "id": meta["id"],
            "quad": [[round(float(x), 1), round(float(y), 1)] for x, y in res["quad"]],
            "source": res["source"],
            "confidence": res["confidence"],
            "min_peak_prob": res["min_peak_prob"],
            "corner_mask_iou": res["corner_mask_iou"],
            "mask_count": res["mask_count"],
            "mask_mean": res["mask_mean"],
            "mask_fallback": res["mask_fallback"],
            "suspicious": res["suspicious"],
            "penalty_corners": res["penalty_corners"] if math.isfinite(res["penalty_corners"]) else None,
            "penalty_mask": res["penalty_mask"] if math.isfinite(res["penalty_mask"]) else None,
            "ori_full": {"label": int(LABELS[li_f]), "prob": float(pf[li_f])},
            "ori_crop": {"label": int(LABELS[li_c]), "prob": float(pc[li_c])},
            "timings_ms": {"docquad_pre": round(t_pre, 1), "docquad_inf": round(t_inf, 1),
                           "docquad_post": round(t_post, 1),
                           "ori_inf_x2": round(t_ori, 1),
                           "total": round((time.perf_counter() - t_all) * 1000, 1)},
        }
        (outdir / f"{meta['id']}.json").write_text(json.dumps(out))
        if (mi + 1) % 20 == 0:
            print(f"  {mi + 1}/{len(metas)}")
    print(f"wrote {len(metas)} to {outdir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
