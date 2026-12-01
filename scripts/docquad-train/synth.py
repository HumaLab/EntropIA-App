#!/usr/bin/env python3
"""Procedural synthetic documents for DocQuad retraining (T16, S5/S6).

License-clean by construction:
- Backgrounds (wood/desk/cloth) are fully procedural (own code, no assets).
- Document textures are either procedural paper (own code) or warped page
  interiors from the user's own private photos under /tmp/entropia-ml
  (never redistributed, never in the repo).
- No DTD/SmartDoc/CORD/DTD pixels are used.

Layouts: single, two-page spread with gutter, page stack (T17 GT = the top /
documented sheet, not the stack below, per L29), fingers/hands occluding
edges, shadows, lighting gradients.
A share (~30%) stays in the original-training style (flat single doc on
a dark background, mild perspective) to prevent forgetting.
"""
from __future__ import annotations

import math
import random
from dataclasses import dataclass
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFilter

from targets import LetterboxTransform, generate_corner_heatmaps_64, generate_mask_target_64

IN_SIZE = 256
SCENE_W, SCENE_H = 640, 480


def _wood_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    base = np.zeros((h, w, 3), np.float32)
    tone = rng.uniform(0.25, 0.45)
    base[:, :] = (tone, tone * 0.72, tone * 0.5)
    # Planks: horizontal bands with slight tone shifts + grain lines.
    planks = rng.randint(3, 6)
    ys = sorted(rng.randint(0, h) for _ in range(planks - 1))
    bounds = [0] + ys + [h]
    for i in range(len(bounds) - 1):
        shift = rng.uniform(-0.06, 0.06)
        base[bounds[i]:bounds[i + 1], :] += shift
        # Grain: a few dark wavy lines per plank.
        for _ in range(rng.randint(4, 9)):
            y0 = rng.randint(bounds[i], max(bounds[i], bounds[i + 1] - 1))
            amp = rng.uniform(1.0, 4.0)
            dark = rng.uniform(0.03, 0.10)
            for x in range(w):
                y = int(y0 + amp * math.sin(x * 0.02 + rng.uniform(0, 0.1)))
                if bounds[i] <= y < bounds[i + 1]:
                    base[y, x, :] -= dark
    return np.clip(base, 0.02, 1.0)


def _desk_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    tone = rng.uniform(0.15, 0.5)
    warm = rng.uniform(-0.05, 0.08)
    base = np.zeros((h, w, 3), np.float32)
    base[:, :] = (tone + warm, tone, tone - warm * 0.5)
    base += rng.uniform(-0.02, 0.02)
    # Vignette.
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    cx, cy = w / 2, h / 2
    d = np.sqrt(((xx - cx) / (w / 2)) ** 2 + ((yy - cy) / (h / 2)) ** 2) / math.sqrt(2)
    base *= (1.0 - 0.25 * d[..., None])
    return np.clip(base, 0.02, 1.0)


def _cloth_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    tone = rng.uniform(0.2, 0.55)
    base = np.zeros((h, w, 3), np.float32)
    base[:, :] = (tone, tone * 0.98, tone * 0.95)
    freq = rng.uniform(0.25, 0.5)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    weave = 0.03 * np.sin(xx * freq) * np.sin(yy * freq)
    base += weave[..., None]
    base += rng.uniform(-0.015, 0.015)
    return np.clip(base, 0.02, 1.0)


def _check_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    """T24 gingham/check tablecloth (AGN 1917/1919 fabric class).

    Two-tone overlapping bands (classic red/white or blue/white picnic
    cloth); the checks give strong straight edges the corner model must
    learn to ignore. Fully procedural."""
    palettes = [((0.80, 0.10, 0.12), (0.92, 0.90, 0.86)),
                ((0.10, 0.25, 0.65), (0.90, 0.91, 0.92)),
                ((0.15, 0.45, 0.20), (0.90, 0.92, 0.88))]
    dark, light = rng.choice(palettes)
    cell = rng.randint(28, 70)
    yy, xx = np.mgrid[0:h, 0:w]
    bx = ((xx // cell) % 2).astype(np.float32)
    by = ((yy // cell) % 2).astype(np.float32)
    m = (bx + by) % 2  # checkerboard
    base = np.zeros((h, w, 3), np.float32)
    for c in range(3):
        base[:, :, c] = light[c] * (1.0 - m) + dark[c] * m
    # Gingham overlap: soften with a translucent white band set.
    band = (((xx // cell) % 2) * 0.5 + ((yy // cell) % 2) * 0.5) / 2.0
    base = base * 0.85 + 0.15 * (1.0 - band[..., None])
    base += rng.uniform(-0.015, 0.015)
    return np.clip(base, 0.02, 1.0)


def _floral_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    """T24 small floral/fruit print on cloth (AGN 1919 tablecloth class).

    Light base with scattered two-tone dots/blossoms plus a weave;
    prints are small relative to the page so they read as texture, not
    structure. Fully procedural."""
    tone = rng.uniform(0.75, 0.90)
    base = np.zeros((h, w, 3), np.float32)
    base[:, :] = (tone, tone * rng.uniform(0.96, 1.0),
                    tone * rng.uniform(0.93, 0.98))
    # Weave.
    freq = rng.uniform(0.35, 0.6)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    base += (0.02 * np.sin(xx * freq) * np.sin(yy * freq))[..., None]
    # Blossoms: petal ring + contrasting center, random small sizes.
    for _ in range(rng.randint(60, 140)):
        cx, cy = rng.uniform(0, w), rng.uniform(0, h)
        r = rng.uniform(4, 12)
        petal = np.array([rng.uniform(0.5, 0.8), rng.uniform(0.1, 0.3),
                          rng.uniform(0.1, 0.3)], np.float32)
        center = np.array([rng.uniform(0.15, 0.35), rng.uniform(0.35, 0.5),
                           rng.uniform(0.1, 0.25)], np.float32)
        for px, col in ((r, petal), (r * 0.45, center)):
            cv2.circle(base, (int(cx), int(cy)), max(1, int(px)),
                       (float(col[0]), float(col[1]), float(col[2])), -1)
    # Leaves: small green ellipses.
    for _ in range(rng.randint(40, 90)):
        cx, cy = rng.uniform(0, w), rng.uniform(0, h)
        cv2.ellipse(base, (int(cx), int(cy)),
                    (rng.randint(3, 7), rng.randint(6, 12)),
                    rng.uniform(0, 180), 0, 360,
                    (0.25, rng.uniform(0.4, 0.55), 0.25), -1)
    base += rng.uniform(-0.012, 0.012)
    return np.clip(base, 0.02, 1.0)


def _stripe_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    """T24 striped ticking/tablecloth fabric (AGN 1917 class)."""
    tone = rng.uniform(0.55, 0.8)
    base = np.zeros((h, w, 3), np.float32)
    base[:, :] = (tone, tone * 0.98, tone * 0.95)
    period = rng.randint(18, 46)
    stripe_w = rng.randint(3, 8)
    yy, xx = np.mgrid[0:h, 0:w]
    vert = rng.random() < 0.5
    coord = xx if vert else yy
    dark = (coord % period) < stripe_w
    col = rng.uniform(0.35, 0.6)
    base[dark] *= col
    # Cross-thread weave + slight wrinkle shading.
    yyf, xxf = yy.astype(np.float32), xx.astype(np.float32)
    base += (0.025 * np.sin(xxf * 0.5) * np.sin(yyf * 0.5))[..., None]
    wr = np.sin(xxf * 0.01 + rng.uniform(0, 6.0)) * rng.uniform(0.02, 0.06)
    base += wr[..., None]
    base += rng.uniform(-0.012, 0.012)
    return np.clip(base, 0.02, 1.0)


def _fabric_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    """T24 heavy linen/canvas weave with wrinkles (fabric close-ups)."""
    tone = rng.uniform(0.35, 0.65)
    warm = rng.uniform(-0.04, 0.06)
    base = np.zeros((h, w, 3), np.float32)
    base[:, :] = (tone + warm, tone, tone - warm * 0.5)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    thread = 0.05 * np.sin(xx * 0.9) * np.sin(yy * 0.9)
    thread += 0.03 * np.sin(xx * 0.23 + 1.0) * np.sin(yy * 0.31)
    base += thread[..., None]
    # Wrinkle folds: a few soft dark diagonal bands.
    for _ in range(rng.randint(2, 5)):
        x0, y0 = rng.uniform(0, w), rng.uniform(0, h)
        ang = rng.uniform(0, math.pi)
        dist = np.abs((xx - x0) * math.sin(ang) - (yy - y0) * math.cos(ang))
        band = np.exp(-(dist / rng.uniform(15, 45)) ** 2)
        base *= (1.0 - band * rng.uniform(0.05, 0.16))[..., None]
    base += rng.uniform(-0.015, 0.015)
    return np.clip(base, 0.02, 1.0)


def _patterned_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    """T24 dispatcher: textured/fabric/patterned backgrounds.

    The v4 target domain (AGN 1917 87/93/96/97 class, AGN 1919): pages
    on checks, florals, stripes, heavy fabric — not just wood/desk."""
    return rng.choice([_check_bg, _floral_bg, _stripe_bg, _fabric_bg,
                        _check_bg, _floral_bg])(rng, w, h)


def _procedural_paper(rng: random.Random, w: int, h: int) -> np.ndarray:
    paper = rng.uniform(0.82, 0.95)
    img = np.zeros((h, w, 3), np.float32)
    img[:, :] = (paper, paper * rng.uniform(0.97, 1.0), paper * rng.uniform(0.92, 0.98))
    # Text lines block with margins (never cut by GT: GT is the paper edge).
    pil = Image.fromarray((img * 255).astype(np.uint8))
    d = ImageDraw.Draw(pil)
    mx, my = int(w * rng.uniform(0.08, 0.14)), int(h * rng.uniform(0.07, 0.12))
    y = my + rng.randint(0, 10)
    ink = int(rng.uniform(30, 90))
    while y < h - my - 4:
        x = mx + (rng.randint(0, 20) if rng.random() < 0.2 else 0)
        line_h = rng.randint(3, 6)
        # Words with gaps.
        while x < w - mx - 10:
            ww = rng.randint(8, 40)
            if x + ww > w - mx:
                break
            d.rectangle([x, y, x + ww, y + line_h], fill=(ink, ink, ink))
            x += ww + rng.randint(3, 10)
        y += line_h + rng.randint(4, 9)
    # Occasional stamp / page number (content that must be kept).
    if rng.random() < 0.4:
        sx, sy = rng.randint(mx, w - mx - 30), rng.randint(my, h - my - 30)
        d.ellipse([sx, sy, sx + 28, sy + 20], outline=(150, 30, 30), width=2)
    if rng.random() < 0.6:
        d.text((w // 2, h - my // 2), str(rng.randint(1, 400)), fill=(ink, ink, ink))
    return np.asarray(pil).astype(np.float32) / 255.0


class PageTextureBank:
    """Warped page interiors from the user's own photos (private, /tmp only)."""

    def __init__(self, photos: list[dict], tw: int = 300, th: int = 400):
        self.items: list[np.ndarray] = []
        for p in photos:
            try:
                img = cv2.imread(p["png"], cv2.IMREAD_COLOR)
                if img is None:
                    continue
                img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
                q = np.array(p["corners"], np.float32)
                dst = np.array([[0, 0], [tw, 0], [tw, th], [0, th]], np.float32)
                m = cv2.getPerspectiveTransform(q, dst)
                warp = cv2.warpPerspective(img, m, (tw, th), flags=cv2.INTER_LINEAR,
                                           borderMode=cv2.BORDER_REPLICATE)
                self.items.append((warp.astype(np.float32) / 255.0))
            except Exception:
                continue

    def __len__(self) -> int:
        return len(self.items)

    def sample(self, rng: random.Random) -> np.ndarray | None:
        if not self.items:
            return None
        return self.items[rng.randrange(len(self.items))]


def _paste_quad(scene: np.ndarray, tex: np.ndarray, quad: np.ndarray) -> None:
    h, w = scene.shape[:2]
    th, tw = tex.shape[:2]
    src = np.array([[0, 0], [tw, 0], [tw, th], [0, th]], np.float32)
    m = cv2.getPerspectiveTransform(src, quad.astype(np.float32))
    warp = cv2.warpPerspective((tex * 255).astype(np.uint8), m, (w, h),
                               flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_TRANSPARENT)
    mask = np.zeros((h, w), np.uint8)
    cv2.fillConvexPoly(mask, quad.astype(np.int32), 1)
    scene[mask > 0] = warp[mask > 0].astype(np.float32) / 255.0


def _gutter_shadow(scene: np.ndarray, p_top: np.ndarray, p_bot: np.ndarray, width: int = 14,
                   strength: float = 0.35) -> None:
    h, w = scene.shape[:2]
    overlay = scene.copy()
    cv2.line(overlay, tuple(p_top.astype(int)), tuple(p_bot.astype(int)), (0, 0, 0), width)
    alpha = np.zeros((h, w, 1), np.float32)
    cv2.line(alpha, tuple(p_top.astype(int)), tuple(p_bot.astype(int)), (1.0,), width)
    alpha = cv2.GaussianBlur(alpha, (21, 21), 0)[..., None]
    scene[:] = scene * (1.0 - alpha * strength)


def _finger_occlusion(scene: np.ndarray, rng: random.Random, edge_mid: np.ndarray,
                      edge_dir: np.ndarray) -> None:
    h, w = scene.shape[:2]
    n = rng.randint(1, 3)
    for _ in range(n):
        t = rng.uniform(0.15, 0.85)
        cx, cy = edge_mid + edge_dir * (t - 0.5) * 2
        # Skin tone ellipse overlapping the edge from outside.
        skin = np.array([rng.uniform(0.55, 0.8), rng.uniform(0.4, 0.6), rng.uniform(0.3, 0.5)])
        ax1, ax2 = rng.randint(14, 34), rng.randint(22, 46)
        ang = rng.uniform(0, 180)
        yy, xx = np.mgrid[0:h, 0:w]
        ca, sa = math.cos(math.radians(ang)), math.sin(math.radians(ang))
        dx, dy = xx - cx, yy - cy
        ex = (dx * ca + dy * sa) / ax1
        ey = (-dx * sa + dy * ca) / ax2
        m = (ex * ex + ey * ey) <= 1.0
        scene[m] = skin


def _marble_bg(rng: random.Random, w: int, h: int) -> np.ndarray:
    """Pale stone/desk background (T17b: DSC05212 is a pale sheet on pale
    marble, so frame-filling sheets need weak-edge light cases)."""
    tone = rng.uniform(0.62, 0.84)
    base = np.zeros((h, w, 3), np.float32)
    base[:, :] = (tone, tone * rng.uniform(0.97, 1.0), tone * rng.uniform(0.93, 0.99))
    # Faint veins: a few soft darker strokes.
    for _ in range(rng.randint(2, 5)):
        x0, y0 = rng.uniform(0, w), rng.uniform(0, h)
        x1, y1 = rng.uniform(0, w), rng.uniform(0, h)
        cv2.line(base, (int(x0), int(y0)), (int(x1), int(y1)),
                 (float(tone * 0.88),) * 3, 1)
    base = cv2.GaussianBlur(base, (5, 5), 0)
    base += rng.uniform(-0.01, 0.01)
    return np.clip(base, 0.02, 1.0)


def _dog_ear(scene: np.ndarray, rng: random.Random, quad: np.ndarray) -> None:
    """Folded page corner (dog-ear): pale paper-BACK triangle + crease shadow.

    T17b fix: v2 darkened the ear (multiply 0.72-0.88), but a real folded
    corner like DSC05212 shows the blank paper BACK, which is LIGHTER than
    the printed front (pale paper, faint edge on marble). The GT quad stays
    the OUTER boundary; the model must learn that the interior diagonal
    crease plus a paler corner triangle does not end the page."""
    h, w = scene.shape[:2]
    k = rng.randrange(4)
    corner = quad[k].astype(float)
    e1 = quad[(k + 1) % 4].astype(float)
    e2 = quad[(k - 1) % 4].astype(float)
    f1 = rng.uniform(0.08, 0.24)
    f2 = rng.uniform(0.08, 0.24)
    p1 = corner + (e1 - corner) * f1
    p2 = corner + (e2 - corner) * f2
    tri = np.array([corner, p1, p2], np.int32)
    m = np.zeros((h, w), np.uint8)
    cv2.fillPoly(m, [tri], 1)
    m = cv2.GaussianBlur(m.astype(np.float32), (3, 3), 0)[..., None]
    # Paper back: pale, near-white, slightly neutral (blank, unprinted).
    back = rng.uniform(0.88, 0.96)
    tint = rng.uniform(0.97, 1.0)
    scene[:] = scene * (1.0 - m) + m * np.array([back, back * tint, back * tint],
                                                np.float32)
    # Crease shadow: soft dark line along the fold (the lifted ear casts a
    # narrow shadow on the page side).
    crease = np.zeros((h, w), np.float32)
    cv2.line(crease, tuple(p1.astype(int)), tuple(p2.astype(int)), (1.0,), 2)
    crease = cv2.GaussianBlur(crease, (5, 5), 0)[..., None]
    scene[:] = scene * (1.0 - crease * rng.uniform(0.18, 0.32))
    np.clip(scene, 0.0, 1.0, out=scene)


def _lighting_and_shadow(scene: np.ndarray, rng: random.Random) -> None:
    h, w = scene.shape[:2]
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    # Global directional gradient.
    ang = rng.uniform(0, 2 * math.pi)
    g = (xx * math.cos(ang) + yy * math.sin(ang))
    g = (g - g.min()) / max(1.0, (g.max() - g.min()))
    scene *= (0.85 + 0.3 * g[..., None])
    # Soft shadow blob on one side.
    if rng.random() < 0.7:
        sx = rng.uniform(0, w)
        sy = rng.uniform(0, h)
        r = rng.uniform(150, 400)
        d2 = ((xx - sx) ** 2 + (yy - sy) ** 2) / (r * r)
        shade = np.clip(1.0 - 0.45 * np.exp(-d2 * 2.0), 0.4, 1.0)
        scene *= shade[..., None]
    np.clip(scene, 0.0, 1.0, out=scene)


@dataclass
class SynthSample:
    scene: np.ndarray  # HxWx3 float32 0..1 in scene coords
    quad: np.ndarray  # (4,2) GT outer boundary in scene coords


def make_scene(rng: random.Random, bank: PageTextureBank | None,
               force_style: str | None = None) -> SynthSample:
    w, h = SCENE_W, SCENE_H
    style_roll = rng.random()
    if force_style is not None:
        kind = force_style
    elif style_roll < 0.25:
        kind = "flat"  # original-distribution style: keep to prevent forgetting
    else:
        kind = rng.choice(["single", "single", "spread", "spread", "stack",
                           "handheld", "framefill", "framefill"])
    bg_fn = rng.choice([_wood_bg, _desk_bg, _cloth_bg, _desk_bg,
                        _patterned_bg, _patterned_bg])
    scene = bg_fn(rng, w, h).astype(np.float32)

    def pick_tex(pw: int, ph: int) -> np.ndarray:
        use_real = bank is not None and len(bank) > 0 and rng.random() < 0.6
        if use_real:
            t = bank.sample(rng)
            if t is not None:
                return cv2.resize(t, (pw, ph), interpolation=cv2.INTER_LINEAR)
        return _procedural_paper(rng, pw, ph)

    margin = 30 if kind == "flat" else (0 if kind == "framefill" else 12)
    if kind == "framefill":
        # Page spans the frame (weak border edges, light backgrounds):
        # the DSC05212 failure mode (frame-filling sheet the model cuts).
        # Light-desk bias: the failure case is a pale sheet on pale marble.
        # T24: frame-filling sheets on pale marble AND on fabric/patterned
        # cloth (the AGN 1917/1919 failure class: v3 conf 0.03-0.43).
        bg_fn = rng.choice([_desk_bg, _cloth_bg, _marble_bg, _marble_bg,
                            _patterned_bg, _patterned_bg])
        scene = bg_fn(rng, w, h).astype(np.float32)
        pw, ph = rng.randint(420, 560), rng.randint(560, 640)
        tex = pick_tex(pw, ph)
        cx, cy = w / 2 + rng.uniform(-15, 15), h / 2 + rng.uniform(-10, 10)
        tilt = rng.uniform(-4, 4)
        ca, sa = math.cos(math.radians(tilt)), math.sin(math.radians(tilt))
        hw, hh = pw / 2 * rng.uniform(0.92, 1.02), ph / 2 * rng.uniform(0.92, 1.02)
        corners = []
        for sx, sy in [(-1, -1), (1, -1), (1, 1), (-1, 1)]:
            dx, dy = sx * hw, sy * hh
            corners.append([cx + dx * ca - dy * sa, cy + dx * sa + dy * ca])
        quad = np.array(corners, np.float32)
        quad[:, 0] = np.clip(quad[:, 0], 0, w - 1)
        quad[:, 1] = np.clip(quad[:, 1], 0, h - 1)
        _paste_quad(scene, tex, quad)
    elif kind == "flat":
        pw, ph = rng.randint(280, 420), rng.randint(360, 440)
        tex = pick_tex(pw, ph)
        cx, cy = w / 2 + rng.uniform(-30, 30), h / 2 + rng.uniform(-20, 20)
        tilt = rng.uniform(-6, 6)
        ca, sa = math.cos(math.radians(tilt)), math.sin(math.radians(tilt))
        hw, hh = pw / 2 * rng.uniform(0.75, 0.95), ph / 2 * rng.uniform(0.75, 0.95)
        corners = []
        for sx, sy in [(-1, -1), (1, -1), (1, 1), (-1, 1)]:
            dx, dy = sx * hw, sy * hh
            corners.append([cx + dx * ca - dy * sa, cy + dx * sa + dy * ca])
        quad = np.array(corners, np.float32)
        _paste_quad(scene, tex, quad)
    elif kind in ("single", "handheld"):
        pw, ph = rng.randint(260, 430), rng.randint(340, 450)
        tex = pick_tex(pw, ph)
        # Stronger perspective for hand-held: random quad near frame.
        quad = np.array([
            [rng.uniform(margin, w * 0.35), rng.uniform(margin, h * 0.3)],
            [rng.uniform(w * 0.65, w - margin), rng.uniform(margin, h * 0.3)],
            [rng.uniform(w * 0.6, w - margin), rng.uniform(h * 0.7, h - margin)],
            [rng.uniform(margin, w * 0.4), rng.uniform(h * 0.7, h - margin)],
        ], np.float32)
        # Keep convex + inside frame.
        quad[:, 0] = np.clip(quad[:, 0], 2, w - 3)
        quad[:, 1] = np.clip(quad[:, 1], 2, h - 3)
        _paste_quad(scene, tex, quad)
        if kind == "handheld" or rng.random() < 0.45:
            mid = (quad[0] + quad[1]) / 2 if rng.random() < 0.5 else (quad[1] + quad[2]) / 2
            direction = quad[1] - quad[0] if rng.random() < 0.5 else quad[2] - quad[1]
            n = np.linalg.norm(direction) + 1e-6
            _finger_occlusion(scene, rng, mid, direction / n)
    elif kind == "spread":
        # Two pages side by side with gutter; GT = outer boundary of both.
        gw = rng.randint(240, 300)
        gh = rng.randint(360, 440)
        left = pick_tex(gw, gh)
        right = pick_tex(gw, gh)
        spread_w = gw * 2 + rng.randint(-6, 10)
        x0 = rng.uniform(20, w - spread_w - 20)
        y0 = rng.uniform(15, h - gh - 15)
        # Slight perspective: top narrower than bottom (open book).
        squash = rng.uniform(0.92, 1.0)
        quad = np.array([
            [x0 + (gw * 2 - spread_w * squash) / 2, y0],
            [x0 + spread_w - (gw * 2 - spread_w * squash) / 2, y0],
            [x0 + spread_w, y0 + gh],
            [x0, y0 + gh],
        ], np.float32)
        quad[:, 0] = np.clip(quad[:, 0], 2, w - 3)
        quad[:, 1] = np.clip(quad[:, 1], 2, h - 3)
        # Paste halves.
        mid_top = (quad[0] + quad[1]) / 2
        mid_bot = (quad[3] + quad[2]) / 2
        left_quad = np.array([quad[0], mid_top, mid_bot, quad[3]], np.float32)
        right_quad = np.array([mid_top, quad[1], quad[2], mid_bot], np.float32)
        _paste_quad(scene, left, left_quad)
        _paste_quad(scene, right, right_quad)
        _gutter_shadow(scene, mid_top, mid_bot)
        if rng.random() < 0.5:
            _finger_occlusion(scene, rng, (quad[0] + quad[3]) / 2, quad[3] - quad[0])
    else:  # stack
        n_sheets = rng.randint(2, 3)
        quads = []
        for i in range(n_sheets):
            ox, oy = rng.uniform(-18, 18), rng.uniform(-14, 14)
            pw, ph = rng.randint(260, 400), rng.randint(340, 430)
            tex = pick_tex(pw, ph)
            cx, cy = w / 2 + ox, h / 2 + oy
            hw, hh = pw / 2 * rng.uniform(0.7, 0.9), ph / 2 * rng.uniform(0.7, 0.9)
            tilt = rng.uniform(-8, 8)
            ca, sa = math.cos(math.radians(tilt)), math.sin(math.radians(tilt))
            q = []
            for sx, sy in [(-1, -1), (1, -1), (1, 1), (-1, 1)]:
                dx, dy = sx * hw, sy * hh
                q.append([cx + dx * ca - dy * sa, cy + dx * sa + dy * ca])
            q = np.clip(np.array(q, np.float32), 2, w - 3 if False else None)
            q[:, 0] = np.clip(q[:, 0], 2, w - 3)
            q[:, 1] = np.clip(q[:, 1], 2, h - 3)
            _paste_quad(scene, tex, q)
            quads.append(q)
        # T17 GT = the DOCUMENTED (top) sheet, not the stack below (L29:
        # the crop covers the sheet being recorded). The last pasted sheet
        # is fully on top by construction, already ordered TL,TR,BR,BL.
        quad = quads[-1].astype(np.float32)
    # Dog-ear (folded corner): the GT stays the outer boundary (v2: the
    # DSC05212 failure — the model cut a folded corner as the page edge).
    # Flat keeps the original-distribution look (no ears) to anchor memory.
    if kind != "flat" and rng.random() < 0.30:
        _dog_ear(scene, rng, quad)
    _lighting_and_shadow(scene, rng)
    # Mild blur + noise (sensor).
    if rng.random() < 0.4:
        k = rng.choice([3, 3, 5])
        scene = cv2.GaussianBlur(scene, (k, k), 0)
    noise = np.random.default_rng(rng.randrange(1 << 30)).normal(0, 0.008, scene.shape).astype(np.float32)
    scene += noise
    np.clip(scene, 0.0, 1.0, out=scene)
    return SynthSample(scene=scene, quad=quad.astype(np.float32))
