#!/usr/bin/env python3
"""Historical archive eval-set builder (T8/S8: labor-movement collections of Mar del Plata).

Reads the user's local archival images (never copies them anywhere else) and
builds three scored eval dirs under /tmp/entropia-ml/hist_* (scratch only; the
repo gets this script and aggregate numbers, never images):

  hist_ori   orientation set from ALL usable sources (flat + photo):
             lossless 0/90/180/270 rotations of the stored (upright) image,
             plus one degraded variant (illumination gradient, sensor noise,
             slight blur, JPEG q70 cycle), long edge capped at 2048 px.
  hist_syn   corner set: each FLAT page composited as a "photographed document"
             with exact GT corners: random perspective (incl. strong), a
             visible background margin band around the whole archival page,
             varied backgrounds (CC0 photo textures where available, procedural
             wood / dark-desk-with-clutter / low-contrast light-table
             otherwise), shadows and uneven light, sensor noise, blur, JPEG,
             fingers/thumbs on margins in some variants. Ideas are reused from
             make_synthetic.py (never modified); the code below is original.
  hist_real  corner set from the real phone photos with hand-annotated GT
             corners (see gt_real.json); photos without a visible page
             boundary are kept for orientation only, flagged no_corner_gt.

Ground truth orientation labels follow the make_synthetic.py convention:
clockwise rotation present in the image (0 for the stored upright pixels).

Usage:
  python3 -I hist_synth.py ori|syn|real|all
"""
from __future__ import annotations

import io
import json
import random
import sys
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageOps

HIST = Path("/tmp/entropia-ml/hist")
SRC = HIST / "src"
BG = HIST / "bg"
CANVAS_W, CANVAS_H = 1280, 960

# Discrete marginal items spotted by eye near the page rim (S6): stamps,
# handwritten notes/signatures, page numbers, punch holes, binder rings.
MARGINALIA = {
    18: "top: form header; left/bottom: hole punches + marginal stamps",
    19: "top: letterhead; left/bottom: hole punches, binder strip",
    27: "top: form header + stamps; bottom: signature; left: hole punches",
    28: "top: letterhead; bottom: signature",
    29: "top-right: page number 497; top-left: stamp box",
    0: "top: masthead; bottom: date + LA COMISION line",
    1: "top: masthead; bottom: date line",
    2: "top: masthead; bottom: colophon line",
    3: "top: masthead; bottom: date line",
    55: "top: party poster header; two hole punches at top rim",
    56: "top: PARTIDO COMUNISTA masthead",
    57: "top: PARTIDO SOCIALISTA masthead",
    58: "top: Partido Socialista masthead",
    62: "bottom: MAR DEL PLATA colophon line at rim",
}


def load_classes() -> list:
    return json.load(open(HIST / "classes.json"))


def cap_long_edge(img: Image.Image, cap: int = 2048) -> Image.Image:
    w, h = img.size
    if max(w, h) <= cap:
        return img
    s = cap / max(w, h)
    return img.resize((round(w * s), round(h * s)), Image.BICUBIC)


def exif_normal(src: Path) -> Image.Image:
    return ImageOps.exif_transpose(Image.open(src).convert("RGB"))


# ------------------------------------------------------------------ effects
def illumination_gradient(arr: np.ndarray, rng: random.Random) -> np.ndarray:
    h, w = arr.shape[:2]
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    gx = rng.uniform(-0.30, 0.30)
    gy = rng.uniform(-0.35, 0.15)
    mult = 1.0 + gx * (xx / w - 0.5) * 2 + gy * (yy / h - 0.5) * 2
    if rng.random() < 0.6:  # soft shadow blob from one side
        sx = rng.choice([0, w])
        mult *= 0.70 + 0.30 * np.clip(abs(xx - sx) / (w * 0.75), 0, 1)
    return np.clip(arr.astype(np.float32) * mult[..., None], 0, 255).astype(np.uint8)


def sensor_noise(arr: np.ndarray, rng: random.Random, sigma: float = 2.5) -> np.ndarray:
    g = np.random.default_rng(rng.randint(0, 1 << 30))
    return np.clip(arr.astype(np.float32) + g.normal(0, sigma, arr.shape), 0, 255).astype(np.uint8)


def jpeg_cycle(arr: np.ndarray, q: int = 70) -> np.ndarray:
    ok, buf = cv2.imencode(".jpg", cv2.cvtColor(arr, cv2.COLOR_RGB2BGR),
                           [cv2.IMWRITE_JPEG_QUALITY, q])
    assert ok
    return cv2.cvtColor(cv2.imdecode(buf, cv2.IMREAD_COLOR), cv2.COLOR_BGR2RGB)


def add_finger(arr: np.ndarray, quad: np.ndarray, rng: random.Random) -> None:
    """Skin-colored thumb overlapping a page margin (in place)."""
    h, w = arr.shape[:2]
    edge = rng.randint(0, 3)
    p0, p1 = quad[edge], quad[(edge + 1) % 4]
    t = rng.uniform(0.25, 0.75)
    cx, cy = (1 - t) * p0 + t * p1
    ccx, ccy = quad.mean(axis=0)
    cx = cx * 0.80 + ccx * 0.20
    cy = cy * 0.80 + ccy * 0.20
    fw, fh = rng.uniform(60, 100), rng.uniform(140, 240)
    ang = rng.uniform(0, 180)
    skin = np.array(rng.choice([[198, 134, 99], [183, 120, 90], [210, 150, 112]]), np.float32)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    ca, sa = np.cos(np.deg2rad(ang)), np.sin(np.deg2rad(ang))
    dx, dy = xx - cx, yy - cy
    ex = ((dx * ca + dy * sa) / fw) ** 2 + ((-dx * sa + dy * ca) / fh) ** 2
    mask = np.clip(1.0 - ex, 0, 1)[..., None]
    shade = 0.92 + 0.08 * (dx * ca + dy * ca) / fw
    arr[:] = (arr.astype(np.float32) * (1 - mask) + (skin * shade[..., None]) * mask).astype(np.uint8)


# ------------------------------------------------------------- backgrounds
def _procedural(kind: str, rng: random.Random) -> np.ndarray:
    h, w = CANVAS_H, CANVAS_W
    g = np.random.default_rng(rng.randint(0, 1 << 30))
    if kind == "wood":
        y = np.linspace(0, 1, h)[:, None]
        grain = np.sin(np.arange(w)[None, :] * 0.09 + g.normal(0, 2, (h, 1)) * 3) * 20
        base = 100 + y * 30 + grain
        bg = np.stack([base * 0.72, base * 0.52, base * 0.34], -1)
        bg += g.normal(0, 7, (h, w, 1))
    elif kind == "dark":
        bg = np.full((h, w, 3), 44, np.float32)
        for _ in range(rng.randint(4, 8)):  # clutter: other papers / objects
            x0, y0 = rng.uniform(0, w), rng.uniform(0, h)
            bw, bh = rng.uniform(60, 340), rng.uniform(40, 240)
            col = rng.choice([200, 210, 220, 60, 90])
            cv2.rectangle(bg, (int(x0), int(y0)), (int(x0 + bw), int(y0 + bh)),
                          (col, col, col), -1)
        bg += g.normal(0, 6, (h, w, 1))
    else:  # light table, close to paper color (the hard low-contrast case)
        bg = np.full((h, w, 3), 0, np.float32)
        bg[..., 0] = 228 + g.normal(0, 5, (h, w))
        bg[..., 1] = 214 + g.normal(0, 5, (h, w))
        bg[..., 2] = 182 + g.normal(0, 5, (h, w))
    return np.clip(bg, 0, 255).astype(np.uint8)


TEXTURES: dict = {}


def background(kind: str, rng: random.Random) -> np.ndarray:
    if kind in TEXTURES:
        t = TEXTURES[kind]
        tw, th = t.size
        x = rng.randint(0, max(0, tw - CANVAS_W))
        y = rng.randint(0, max(0, th - CANVAS_H))
        crop = t.crop((x, y, x + CANVAS_W, y + CANVAS_H))
        if crop.size != (CANVAS_W, CANVAS_H):
            crop = crop.resize((CANVAS_W, CANVAS_H), Image.BICUBIC)
        arr = np.array(crop)
        if kind == "dark_wood":
            arr = (arr.astype(np.float32) * 0.55).astype(np.uint8)
            g = np.random.default_rng(rng.randint(0, 1 << 30))
            for _ in range(rng.randint(3, 6)):  # clutter on the dark desk
                x0, y0 = rng.uniform(0, CANVAS_W), rng.uniform(0, CANVAS_H)
                bw, bh = rng.uniform(60, 300), rng.uniform(40, 200)
                col = rng.choice([200, 210, 220])
                cv2.rectangle(arr, (int(x0), int(y0)), (int(x0 + bw), int(y0 + bh)),
                              (col, col, col), -1)
            arr = np.clip(arr.astype(np.float32) + g.normal(0, 5, arr.shape), 0, 255).astype(np.uint8)
        return arr
    return _procedural("wood" if kind == "wood" else ("dark" if kind == "dark" else "table"), rng)


def load_textures() -> None:
    for name, fn in [("wood", "wood_table_001_1k.jpg"),
                     ("dark_wood", "dark_wood_1k.jpg"),
                     ("concrete", "painted_concrete_1k.jpg")]:
        p = BG / fn
        if p.exists():
            TEXTURES[name] = Image.open(p).convert("RGB")


# ------------------------------------------------------------------ rim ink
def rim_ink_flags(img: Image.Image, frac: float = 0.05, thr: float = 0.005) -> dict:
    """True per side when ink touches the outer rim band (S6 edge content)."""
    g = np.array(img.convert("L"), np.float32)
    bl = float(np.percentile(g, 5))
    ink = g < min(200.0, bl + 25.0)
    h, w = ink.shape
    b = max(2, int(min(h, w) * frac))
    return {
        "top": bool(ink[:b, :].mean() > thr),
        "bottom": bool(ink[-b:, :].mean() > thr),
        "left": bool(ink[:, :b].mean() > thr),
        "right": bool(ink[:, -b:].mean() > thr),
    }


# ------------------------------------------------------------------ ori set
def build_ori() -> None:
    out = Path("/tmp/entropia-ml/hist_ori")
    imgdir = out / "images"
    imgdir.mkdir(parents=True, exist_ok=True)
    rng = random.Random(20261126)
    n = 0
    for c in load_classes():
        src = HIST / c["file"]
        base = cap_long_edge(exif_normal(src))
        W, H = base.size
        for rot in (0, 90, 180, 270):
            tp = {0: None, 90: Image.Transpose.ROTATE_270,
                  180: Image.Transpose.ROTATE_180,
                  270: Image.Transpose.ROTATE_90}[rot]
            im = base.copy() if tp is None else base.transpose(tp)
            w, h = im.size
            sid = f"o{c['id']:02d}_r{rot}"
            im.save(str(imgdir / f"{sid}.png"))
            meta = {"id": sid, "image": f"{sid}.png", "page_w": w, "page_h": h,
                    "corners": [[0, 0], [w, 0], [w, h], [0, h]],
                    "orientation": rot, "layout": "hist_" + c["kind"],
                    "background": "fullframe", "doctype": c["doctype"],
                    "flags": (["hist_" + c["kind"], c["doctype"], "clean"]
                              + (["rotated"] if rot else ["upright"]))}
            (imgdir / f"{sid}.json").write_text(json.dumps(meta, indent=1))
            n += 1
        # degraded variant of the upright view
        arr = np.array(base)
        arr = illumination_gradient(arr, rng)
        arr = cv2.GaussianBlur(arr, (0, 0), 0.6)
        arr = sensor_noise(arr, rng, 2.5)
        arr = jpeg_cycle(arr, 70)
        sid = f"o{c['id']:02d}_r0_deg"
        Image.fromarray(arr).save(str(imgdir / f"{sid}.png"))
        meta = {"id": sid, "image": f"{sid}.png", "page_w": W, "page_h": H,
                "corners": [[0, 0], [W, 0], [W, H], [0, H]],
                "orientation": 0, "layout": "hist_" + c["kind"],
                "background": "fullframe", "doctype": c["doctype"],
                "flags": ["hist_" + c["kind"], c["doctype"], "upright", "degraded"]}
        (imgdir / f"{sid}.json").write_text(json.dumps(meta, indent=1))
        n += 1
    print(f"ori: {n} images in {imgdir}")


# ------------------------------------------------------------------ syn set
def composite_page(page: Image.Image, rot: int, rng: random.Random,
                   bg_kind: str, strong: bool, finger: bool) -> tuple[np.ndarray, list]:
    if rot:
        page = page.transpose({90: Image.Transpose.ROTATE_270,
                               180: Image.Transpose.ROTATE_180,
                               270: Image.Transpose.ROTATE_90}[rot])
    pw, ph = page.size
    fit = min((CANVAS_W - 120) / pw, (CANVAS_H - 120) / ph)
    s = fit * rng.uniform(0.80, 1.0)
    dw, dh = pw * s, ph * s
    cx = rng.uniform(CANVAS_W * 0.5 - 110, CANVAS_W * 0.5 + 110)
    cy = rng.uniform(CANVAS_H * 0.5 - 80, CANVAS_H * 0.5 + 80)
    tilt = rng.uniform(-15, 15) if strong else rng.uniform(-8, 8)
    ca, sa = np.cos(np.deg2rad(tilt)), np.sin(np.deg2rad(tilt))
    hw, hh = dw / 2, dh / 2
    base_q = np.array([[-hw, -hh], [hw, -hh], [hw, hh], [-hw, hh]])
    dst = np.stack([base_q[:, 0] * ca - base_q[:, 1] * sa,
                    base_q[:, 0] * sa + base_q[:, 1] * ca], 1) + np.array([cx, cy])
    spread = min(dw, dh) * (0.10 if strong else 0.04)
    dst += np.random.default_rng(rng.randint(0, 1 << 30)).normal(0, spread, (4, 2))
    dst[:, 0] = np.clip(dst[:, 0], 15, CANVAS_W - 15)
    dst[:, 1] = np.clip(dst[:, 1], 15, CANVAS_H - 15)
    src = np.array([[0, 0], [pw, 0], [pw, ph], [0, ph]], np.float32)
    bg = background(bg_kind, rng)
    M = cv2.getPerspectiveTransform(src, dst.astype(np.float32))
    warped = cv2.warpPerspective(np.array(page), M, (CANVAS_W, CANVAS_H),
                                 flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_TRANSPARENT)
    m = cv2.warpPerspective(np.ones((ph, pw), np.uint8) * 255, M, (CANVAS_W, CANVAS_H),
                            flags=cv2.INTER_NEAREST, borderMode=cv2.BORDER_CONSTANT, borderValue=0)
    m3 = (m[..., None] > 127).astype(np.float32)
    comp = (bg.astype(np.float32) * (1 - m3) + warped.astype(np.float32) * m3).astype(np.uint8)
    if finger:
        add_finger(comp, dst, rng)
    comp = illumination_gradient(comp, rng)
    if rng.random() < 0.4:
        comp = cv2.GaussianBlur(comp, (0, 0), rng.uniform(0.4, 1.0))
    comp = sensor_noise(comp, rng, rng.uniform(1.5, 3.0))
    if rng.random() < 0.6:
        comp = jpeg_cycle(comp, 70)
    return comp, [[round(float(x), 1), round(float(y), 1)] for x, y in dst.tolist()]


def build_syn() -> None:
    load_textures()
    out = Path("/tmp/entropia-ml/hist_syn")
    imgdir = out / "images"
    imgdir.mkdir(parents=True, exist_ok=True)
    flats = [c for c in load_classes() if c["kind"] == "flat"]
    bg_sets = [["wood", "dark", "table"],
               ["dark_wood", "concrete", "wood"],
               ["table", "dark", "dark_wood"]]
    n = 0
    for c in flats:
        page = cap_long_edge(exif_normal(HIST / c["file"]), 1180)
        rim = rim_ink_flags(page)
        for v in range(3):
            rng = random.Random(1000 * c["id"] + v)
            rot = [0, 90, 180][v] if v < 3 else 0
            if c["id"] % 2 and v == 2:
                rot = 270
            comp, quad = composite_page(page, rot, rng, bg_sets[v % 3][c["id"] % 3],
                                        strong=(v == 1), finger=(rng.random() < 0.35))
            sid = f"s{c['id']:02d}_v{v}"
            cv2.imwrite(str(imgdir / f"{sid}.png"), cv2.cvtColor(comp, cv2.COLOR_RGB2BGR),
                        [cv2.IMWRITE_PNG_COMPRESSION, 3])
            flags = ["hist_synth", "synthetic", c["doctype"]]
            if rot:
                flags.append("rotated")
            else:
                flags.append("upright")
            if v == 1:
                flags.append("strong-perspective")
            meta = {"id": sid, "image": f"{sid}.png",
                    "page_w": CANVAS_W, "page_h": CANVAS_H,
                    "corners": quad, "orientation": rot,
                    "layout": "hist_flat", "background": bg_sets[v % 3][c["id"] % 3],
                    "doctype": c["doctype"], "flags": sorted(flags),
                    "src_id": c["id"], "src_file": c["file"],
                    "edge_ink": rim, "marginalia": MARGINALIA.get(c["id"], "")}
            (imgdir / f"{sid}.json").write_text(json.dumps(meta, indent=1))
            n += 1
    print(f"syn: {n} images in {imgdir}")


# ----------------------------------------------------------------- real set
def build_real() -> None:
    gt = json.load(open(HIST / "gt_real.json"))
    out = Path("/tmp/entropia-ml/hist_real")
    imgdir = out / "images"
    imgdir.mkdir(parents=True, exist_ok=True)
    n = 0
    for c in load_classes():
        if c["kind"] != "photo":
            continue
        i = str(c["id"])
        img = exif_normal(HIST / c["file"])
        W, H = img.size
        img.save(str(imgdir / f"h{c['id']:02d}.png"))
        g = gt[i]
        if g["corners"] is None:
            quad = [[0, 0], [W, 0], [W, H], [0, H]]
            flags = ["hist_photo", "real_photo", c["doctype"], "upright", "no_corner_gt"]
        else:
            quad = g["corners"]
            flags = ["hist_photo", "real_photo", c["doctype"], "upright"] + \
                    [f"cut_{s}" for s in g["edge_cut"]]
        meta = {"id": f"h{c['id']:02d}", "image": f"h{c['id']:02d}.png",
                "page_w": W, "page_h": H, "corners": quad, "orientation": 0,
                "layout": "real_photo", "background": "field",
                "doctype": c["doctype"], "flags": sorted(flags),
                "src_id": c["id"], "gt_provenance": g["provenance"], "gt_note": g["note"]}
        (imgdir / f"h{c['id']:02d}.json").write_text(json.dumps(meta, indent=1))
        n += 1
    print(f"real: {n} images in {imgdir}")


def main() -> int:
    which = sys.argv[1] if len(sys.argv) > 1 else "all"
    if which not in ("ori", "syn", "real", "all"):
        print(f"Usage: {sys.argv[0]} ori|syn|real|all", file=sys.stderr)
        return 2
    if which in ("ori", "all"):
        build_ori()
    if which in ("syn", "all"):
        build_syn()
    if which in ("real", "all"):
        build_real()
    return 0


if __name__ == "__main__":
    sys.exit(main())
