#!/usr/bin/env python3
"""Shared PP-OCR det+rec pipeline for the T38 desktop bench.

Faithful Python port of the makeacopy pre/post-processing (Apache-2.0,
Christian Kierdorf; source: egdels/makeacopy @ a72a7cf, also the origin of the
latin v5 rec weights):
  Letterbox.compute, DbPostProcessor, PaddleQuadCropper, PaddleRecOrtRunner
  (REC_INPUT_HEIGHT=48, REC_WIDTH_STRIDE=8, REC_MIN_WIDTH=16, RGB /127.5-1,
  mipmap halving, greedy CTC with vocab[0] = blank), PaddleDetOrtRunner
  (BGR ImageNet normalization, black letterbox, sort by minY/minX).

Differences from production (all documented in the README):
  - detection resize: letterbox maxSide 1536 for every candidate (production
    default), not per-model limit_side_len;
  - recognition runs one crop at a time (production path), batch only for the
    optional textline-orientation classifier;
  - DB max_candidates from each model's inference.yml (PaddleOCR sorts by
    score and keeps top-K);
  - no CJK vertical-quad path (Spanish sample only);
  - PP-OCRv6 rec ONNX heads expose dict+2 classes (blank + dict + a trailing
    space class); the trailing class is decoded as a space (verified on XFUND).
"""
from __future__ import annotations

import math
from collections import deque
from dataclasses import dataclass, field

import cv2
import numpy as np
import onnxruntime as ort
import yaml

STRIDE = 32
MIN_AREA = 16
MIN_SIDE = 3
THICKNESS_PERCENTILE = 0.9
MIN_TILT_DEG = 0.3
MAX_TILT_DEG = 30.0
MIN_ELONGATION = 3.0

REC_H = 48
REC_STRIDE = 8
REC_MIN_W = 16

# T52 S4/S8: PaddleOCR TextRecognizer `drop_score` default — lines whose
# recognition confidence falls below this are dropped (noisy-photo
# hallucinations, e.g. the ruled blank GERMANA page). Confidence is the
# mean of the per-step max softmax probability over non-blank CTC steps
# (blank is class 0; the v6 trailing space class counts as non-blank).
# `page_predict` keeps its legacy behavior with `drop_score=0.0`; the
# T52 measurement (`measure_drop.py`) sweeps this constant's candidates
# and the production choice lives in OcrEngine.REC_MIN_CONFIDENCE.
DROP_SCORE = 0.5

MEAN_BGR = np.array([0.406 * 255, 0.456 * 255, 0.485 * 255], np.float32)  # B,G,R
STD_BGR = np.array([0.225 * 255, 0.224 * 255, 0.229 * 255], np.float32)


@dataclass
class DetParams:
    db_thresh: float
    box_thresh: float
    unclip_ratio: float
    max_candidates: int


@dataclass
class Quad:
    xs: np.ndarray  # (4,) TL,TR,BR,BL
    ys: np.ndarray
    score: float


@dataclass
class OrtSessions:
    det: ort.InferenceSession
    rec: ort.InferenceSession
    det_params: DetParams
    vocab: list  # vocab[0] = '' blank
    extra_class_hits: list = field(default_factory=list)  # per-run count of argmax == C-1


def load_det_params(yml_path: str) -> DetParams:
    y = yaml.safe_load(open(yml_path))
    pp = y["PostProcess"]
    assert pp["name"] == "DBPostProcess", pp["name"]
    return DetParams(db_thresh=float(pp["thresh"]), box_thresh=float(pp["box_thresh"]),
                     unclip_ratio=float(pp["unclip_ratio"]),
                     max_candidates=int(pp.get("max_candidates", 3000)))


def load_vocab(yml_path: str) -> list:
    y = yaml.safe_load(open(yml_path))
    return [""] + y["PostProcess"]["character_dict"]


def make_session(path: str, threads: int = 2) -> ort.InferenceSession:
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = threads
    opts.inter_op_num_threads = 1
    opts.log_severity_level = 3
    return ort.InferenceSession(path, opts, providers=["CPUExecutionProvider"])


# --- detection preprocessing (PaddleDetOrtRunner + Letterbox) ---

def letterbox(src_w: int, src_h: int, max_side: int):
    max_side_n = max(STRIDE, (max_side // STRIDE) * STRIDE)
    long_side = max(src_w, src_h)
    scale = min(1.0, max_side_n / long_side)
    dst_w = math.ceil(max(STRIDE, round(src_w * scale)) / STRIDE) * STRIDE
    dst_h = math.ceil(max(STRIDE, round(src_h * scale)) / STRIDE) * STRIDE
    return scale, (dst_w - src_w * scale) / 2.0, (dst_h - src_h * scale) / 2.0, dst_w, dst_h


def det_preprocess(bgr: np.ndarray, max_side: int = 1536):
    h, w = bgr.shape[:2]
    scale, pad_x, pad_y, dst_w, dst_h = letterbox(w, h, max_side)
    canvas = np.zeros((dst_h, dst_w, 3), np.uint8)  # black RGB padding
    sw, sh = max(1, round(w * scale)), max(1, round(h * scale))
    small = cv2.resize(bgr[:, :, ::-1], (sw, sh), interpolation=cv2.INTER_LINEAR)  # -> RGB
    x0, y0 = int(round(pad_x)), int(round(pad_y))
    canvas[y0:y0 + sh, x0:x0 + sw] = small
    t = ((canvas.astype(np.float32) - MEAN_BGR[::-1]) / STD_BGR[::-1])  # RGB order
    # NOTE: MEAN_BGR/STD_BGR are stored B,G,R; canvas is RGB so reverse them.
    t = t.transpose(2, 0, 1)[None]
    return t, (scale, pad_x, pad_y, w, h)


# --- DB post-processing (DbPostProcessor) ---

def _span_percentile(spans: dict) -> float:
    vals = sorted(e - s + 1 for s, e in spans.values())
    return vals[min(len(vals) - 1, int(math.floor(THICKNESS_PERCENTILE * (len(vals) - 1))))]


def _principal_angle(px: np.ndarray, py: np.ndarray) -> float:
    cx, cy = px.mean(), py.mean()
    dx, dy = px - cx, py - cy
    return 0.5 * math.atan2(2.0 * (dx * dy).sum(), (dx * dx - dy * dy).sum())


def _oriented_unclip(px, py, mnx, mxx, mny, mxy, count, mean_prob, ratio):
    angle = _principal_angle(px.astype(float), py.astype(float))
    if not (MIN_TILT_DEG <= abs(math.degrees(angle)) <= MAX_TILT_DEG):
        return None
    ux, uy, vx, vy = math.cos(angle), math.sin(angle), -math.sin(angle), math.cos(angle)
    u = (px + 0.5) * ux + (py + 0.5) * uy
    u_min, u_max = u.min(), u.max()
    cells = max(1, int(math.floor(u_max - u_min)) + 1)
    lo = np.full(cells, np.inf)
    hi = np.full(cells, -np.inf)
    v = (px + 0.5) * vx + (py + 0.5) * vy
    cell = np.clip(((px + 0.5) * ux + (py + 0.5) * uy - u_min + 1e-9).astype(int), 0, cells - 1)
    np.minimum.at(lo, cell, v)
    np.maximum.at(hi, cell, v)
    spans = (hi - lo + 1.0)[lo != np.inf]
    spans.sort()
    thickness = max(1.0, spans[min(len(spans) - 1,
                                   int(math.floor(THICKNESS_PERCENTILE * (len(spans) - 1))))])
    length = max(1.0, u_max - u_min + 1.0)
    if length / thickness < MIN_ELONGATION:
        return None
    d = length * thickness * max(0.0, ratio) / (2.0 * (length + thickness))
    v_min, v_max = v.min(), v.max()
    u0, u1 = u_min - 0.5 - d, u_max + 0.5 + d
    v0, v1 = v_min - 0.5 - d, v_max + 0.5 + d
    xs = np.array([u0 * ux + v0 * vx, u1 * ux + v0 * vx, u1 * ux + v1 * vx, u0 * ux + v1 * vx])
    ys = np.array([u0 * uy + v0 * vy, u1 * uy + v0 * vy, u1 * uy + v1 * vy, u0 * uy + v1 * vy])
    return Quad(xs, ys, mean_prob)


def _axis_unclip(box_w, box_h, mnx, mxx, mny, mxy, row_spans, col_spans, count,
                 mean_prob, ratio):
    horizontal = box_w >= box_h
    length = max(1.0, box_w if horizontal else box_h)
    thickness = max(1.0, _span_percentile(col_spans if horizontal else row_spans))
    area = length * thickness
    d = area * max(0.0, ratio) / (2.0 * (length + thickness))
    xs = np.array([mnx - d, mxx + 1 + d, mxx + 1 + d, mnx - d])
    ys = np.array([mny - d, mny - d, mxy + 1 + d, mxy + 1 + d])
    return Quad(xs, ys, mean_prob)


def db_postprocess(prob: np.ndarray, p: DetParams) -> list:
    h, w = prob.shape
    binary = prob >= p.db_thresh
    visited = np.zeros_like(binary, bool)
    quads: list[Quad] = []
    for y in range(h):
        for x in range(w):
            if not binary[y, x] or visited[y, x]:
                continue
            # flood fill, 4-neighbourhood
            q: deque = deque([(x, y)])
            visited[y, x] = True
            xs: list[int] = []
            ys: list[int] = []
            s = 0.0
            while q:
                cx, cy = q.popleft()
                xs.append(cx)
                ys.append(cy)
                s += float(prob[cy, cx])
                for nx, ny in ((cx + 1, cy), (cx - 1, cy), (cx, cy + 1), (cx, cy - 1)):
                    if 0 <= nx < w and 0 <= ny < h and binary[ny, nx] and not visited[ny, nx]:
                        visited[ny, nx] = True
                        q.append((nx, ny))
            count = len(xs)
            mean_prob = s / count
            if mean_prob < p.box_thresh or count < MIN_AREA:
                continue
            px = np.array(xs)
            py = np.array(ys)
            mnx, mxx, mny, mxy = px.min(), px.max(), py.min(), py.max()
            if (mxx - mnx + 1) < MIN_SIDE or (mxy - mny + 1) < MIN_SIDE:
                continue
            row_spans: dict = {}
            col_spans: dict = {}
            for cx, cy in zip(xs, ys):
                r = row_spans.get(cy)
                row_spans[cy] = (cx if r is None else min(r[0], cx),
                                 cx if r is None else max(r[1], cx))
                c = col_spans.get(cx)
                col_spans[cx] = (cy if c is None else min(c[0], cy),
                                 cy if c is None else max(c[1], cy))
            bw, bh = mxx - mnx + 1, mxy - mny + 1
            quad = None
            if bw >= bh:
                quad = _oriented_unclip(px, py, mnx, mxx, mny, mxy, count,
                                        mean_prob, p.unclip_ratio)
            if quad is None:
                quad = _axis_unclip(bw, bh, mnx, mxx, mny, mxy, row_spans,
                                    col_spans, count, mean_prob, p.unclip_ratio)
            quads.append(quad)
    quads.sort(key=lambda q: q.score, reverse=True)
    return quads[:p.max_candidates]


# --- quad crop (PaddleQuadCropper: perspective warp, white bg, bilinear) ---

def quad_crop(bgr: np.ndarray, q: Quad) -> np.ndarray:
    x, y = q.xs, q.ys
    src_w = max(1, int(round(math.hypot(x[1] - x[0], y[1] - y[0]))))
    src_h = max(1, int(round(math.hypot(x[3] - x[0], y[3] - y[0]))))
    src = np.array([[x[0], y[0]], [x[1], y[1]], [x[2], y[2]], [x[3], y[3]]], np.float32)
    dst = np.array([[0, 0], [src_w, 0], [src_w, src_h], [0, src_h]], np.float32)
    m, _ = cv2.findHomography(src, dst)
    if m is None:
        x0, y0 = max(0, int(math.floor(x.min()))), max(0, int(math.floor(y.min())))
        x1, y1 = min(bgr.shape[1], int(math.ceil(x.max()))), min(bgr.shape[0],
                                                                 int(math.ceil(y.max())))
        return bgr[y0:y1, x0:x1].copy()
    return cv2.warpPerspective(bgr, m, (src_w, src_h), flags=cv2.INTER_LINEAR,
                               borderValue=(255, 255, 255))


# --- recognition preprocessing + CTC decode (PaddleRecOrtRunner + CtcDecoder) ---

def rec_preprocess(bgr_crop: np.ndarray):
    src_h, src_w = bgr_crop.shape[:2]
    scale = REC_H / max(1, src_h)
    scaled_w = max(REC_MIN_W, round(src_w * scale))
    img = bgr_crop
    while img.shape[0] > 2 * REC_H and img.shape[1] >= 2:  # mipmap, like production
        img = cv2.resize(img, (max(1, img.shape[1] // 2), max(1, img.shape[0] // 2)),
                         interpolation=cv2.INTER_LINEAR)
    small = cv2.resize(img, (scaled_w, REC_H), interpolation=cv2.INTER_LINEAR)
    padded_w = ((scaled_w + REC_STRIDE - 1) // REC_STRIDE) * REC_STRIDE
    canvas = np.full((REC_H, padded_w, 3), 255, np.uint8)
    canvas[:, :scaled_w] = small
    t = (canvas[:, :, ::-1].astype(np.float32) / 127.5 - 1.0).transpose(2, 0, 1)[None]
    return t


def ctc_decode(logits: np.ndarray, vocab: list) -> tuple[str, int, float]:
    """Greedy CTC (CtcDecoder). Returns (text, space_hits, confidence).

    Blank is index 0. The PP-OCRv6 ONNX heads expose len(dict)+2 classes:
    blank + dict + one trailing class. Verified empirically on XFUND
    es_val_0 (B, tiny+tiny): the trailing class fires at word gaps and
    decoding it as a space turns 'FORMULARIODESOLICITUDDECOPIADESTESTAMENTO'
    into 'FORMULARIO DE SOLICITUD DE COPIA DE TESTAMENTO'. Space is a
    regular CTC token (repeats collapse, a repeated char after a space is
    emitted).

    T52 S4: `confidence` is the PaddleOCR-style recognition confidence —
    the mean of the per-step max softmax probability over non-blank CTC
    steps (argmax != 0, repeats included, collapsed or not); 0.0 when no
    step decodes to a non-blank class. Computed from the same logits the
    text comes from, no extra inference."""
    spaces = 0
    out: list[str] = []
    prev = -1
    last = len(vocab)
    if len(logits) == 0:
        return "", 0, 0.0
    am_all = logits.argmax(axis=1)
    # T52 S4: the v6 rec heads emit softmax probabilities (rows sum to 1,
    # verified on XFUND: min ~1e-20, max 1.0, mean 1/18710), so the max
    # probability is the row max directly. If a head ever emitted raw
    # logits instead, softmax them first — either way `maxprob` is the
    # "max softmax/prob" PaddleOCR averages for `drop_score`.
    if (np.all(logits >= 0.0) and np.all(logits <= 1.0)
            and np.allclose(logits.sum(axis=1), 1.0, atol=1e-3)):
        maxprob = logits.max(axis=1)
    else:
        m = logits.max(axis=1, keepdims=True)
        maxprob = 1.0 / np.exp(logits - m).sum(axis=1)
    mask = am_all != 0
    confidence = float(maxprob[mask].mean()) if mask.any() else 0.0
    for am in am_all:
        am = int(am)
        if am == last:
            am = -2  # v6 trailing class = space
            spaces += 1
        tok = " " if am == -2 else ("" if am == 0 else vocab[am])
        if tok != "" and am != prev:
            out.append(tok)
        prev = am
    return "".join(out), spaces, confidence


# --- textline orientation (PP-LCNet_x0_25_textline_ori, 0/180) ---

def textline_preprocess(bgr_crop: np.ndarray):
    small = cv2.resize(bgr_crop[:, :, ::-1], (160, 80), interpolation=cv2.INTER_LINEAR)
    t = small.astype(np.float32) / 255.0
    mean = np.array([0.485, 0.456, 0.406], np.float32)
    std = np.array([0.229, 0.224, 0.225], np.float32)
    t = ((t - mean) / std).transpose(2, 0, 1)[None]
    return t


def page_predict(bgr: np.ndarray, sess: OrtSessions, max_side: int = 1536,
                 ori_sess: ort.InferenceSession | None = None,
                 drop_score: float = 0.0) -> tuple[str, list, dict]:
    """Returns (page_text, quads_xyxy_list, timings).

    T52 S4: lines whose recognition confidence (see `ctc_decode`) falls
    below `drop_score` are dropped — same rule as PaddleOCR's
    TextRecognizer `drop_score` (default 0.5 there). 0.0 keeps everything
    (legacy behavior)."""
    import time
    t0 = time.perf_counter()
    t_in, (scale, pad_x, pad_y, w, h) = det_preprocess(bgr, max_side)
    det_out = sess.det.run(None, {"x": t_in})[0][0, 0]
    det_ms = (time.perf_counter() - t0) * 1000
    quads = db_postprocess(det_out, sess.det_params)
    # de-letterbox + clamp, then reading order (minY, minX) like production
    page_quads = []
    for q in quads:
        xs = np.clip((q.xs - pad_x) / scale, 0, w - 1)
        ys = np.clip((q.ys - pad_y) / scale, 0, h - 1)
        page_quads.append(Quad(xs, ys, q.score))
    page_quads.sort(key=lambda q: (q.ys.min(), q.xs.min()))
    t1 = time.perf_counter()
    lines = []
    rec_ms = 0.0
    ori_ms = 0.0
    for q in page_quads:
        crop = quad_crop(bgr, q)
        if crop.size == 0:
            continue
        if ori_sess is not None:
            o0 = time.perf_counter()
            [logits_o] = ori_sess.run(None, {"x": textline_preprocess(crop)})
            ori_ms += (time.perf_counter() - o0) * 1000
            if int(logits_o.argmax()) == 1:
                crop = cv2.rotate(crop, cv2.ROTATE_180)
        r0 = time.perf_counter()
        [logits] = sess.rec.run(None, {"x": rec_preprocess(crop)})
        rec_ms += (time.perf_counter() - r0) * 1000
        text, extra, conf = ctc_decode(logits[0], sess.vocab)
        sess.extra_class_hits.append(extra)
        if conf < drop_score:
            continue
        lines.append(text.strip())
    total_ms = (time.perf_counter() - t0) * 1000
    return "\n".join(lines), [(q.xs.tolist(), q.ys.tolist(), q.score) for q in page_quads], {
        "det_ms": det_ms, "rec_ms": rec_ms, "ori_ms": ori_ms, "total_ms": total_ms,
        "n_boxes": len(page_quads)}
