#!/usr/bin/env python3
"""Synthetic phase-0 eval set: flat Spanish document pages composited with random
perspective onto varied backgrounds. Deterministic (seeded). Output (NOT in repo):
  <eval>/images/<id>.jpg + <id>.json  (corners TL,TR,BR,BL in image px, orientation label, flags)

Page kinds: multicolumn newspaper, typewritten record, handwriting-like letter.
Backgrounds: wood-like noise, dark/clutter, similar-color light table (low contrast).
Effects: gradient lighting/shadows, blur, skin finger/thumb occluding a margin (some),
page rotation 0/90/180/270. Some samples reuse real public-domain scans as flat page
textures (flag 'historical_texture').

Usage: python3 -I make_synthetic.py <eval_dir> [--count N] [--seed S]
"""
from __future__ import annotations

import json
import random
import sys
from pathlib import Path

import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

CANVAS_W, CANVAS_H = 1280, 960
PAGE_W, PAGE_H = 880, 1180

SERIF = "/usr/share/fonts/truetype/dejavu/DejaVuSerif.ttf"
SERIF_B = "/usr/share/fonts/truetype/dejavu/DejaVuSerif-Bold.ttf"
MONO = "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf"
HAND = "/usr/share/fonts/truetype/gfonts/henny-penny/henny-penny-v7-latin-regular.woff"
SANS = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"

NEWS_SENT = [
    "El cabildo acordó ayer la tasa del trigo para el presente año.",
    "Llegaron al puerto tres navíos cargados de cacao y de añil.",
    "Se vende una casa de cal y canto con su corral y su huerta.",
    "El correo de la semana trajo noticias favorables de la corte.",
    "Quien hubiere perdido una mula parda acuda a la escribanía.",
    "La cofradía celebrará su fiesta con misa cantada y procesión.",
    "Se arrienda un solar junto al convento, libre de todo censo.",
    "Dícese que la cosecha de este año será mejor que la pasada.",
]
RECORD_SENT = [
    "En la ciudad, a once de agosto de mil setecientos setenta y tres,",
    "ante mí el escribano compareció el otorgante, a quien doy fe conozco,",
    "y dijo: que vende y da en venta real y enajenación perpetua",
    "la estancia referida con sus entradas, salidas, usos y costumbres,",
    "por precio de doscientos pesos de a ocho reales cada uno,",
    "de cuya entrega se da por contento y otorga carta de pago.",
    "Y lo firmó, siendo testigos los vecinos que abajo se expresan.",
]
LETTER_SENT = [
    "Mi muy estimado amigo:",
    "Recibí tu carta del mes pasado y me alegró saber de tu salud.",
    "Por aquí las lluvias han sido buenas y la sementera promete.",
    "Te ruego me escribas largo y me cuentes de tu familia.",
    "Dale mis memorias a tu esposa y un abrazo a los niños.",
    "Queda tuyo afectísimo, que tu mano besa.",
]
MARGIN_NOTES = ["ojo: cotejar firma", "falta sello!", "ver folio 12", "copia fiel", "¡urgente!", "revisar linde N."]
PAGE_NUMS = ["3", "12", "27", "45", "118", "203"]


def font(path: str, size: int) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype(path, size)


def aged_paper(rng: random.Random, w: int, h: int) -> Image.Image:
    base = np.full((h, w, 3), (238, 226, 196), np.float32)
    blotch = np.zeros((h, w), np.float32)
    for _ in range(6):
        cx, cy = rng.uniform(0, w), rng.uniform(0, h)
        r = rng.uniform(w * 0.08, w * 0.3)
        yy, xx = np.mgrid[0:h, 0:w]
        blotch += np.exp(-((xx - cx) ** 2 + (yy - cy) ** 2) / (2 * r * r)) * rng.uniform(4, 14)
    noise = np.random.default_rng(rng.randint(0, 1 << 30)).normal(0, 3.5, (h, w))
    shade = (blotch + noise)[..., None]
    arr = np.clip(base - shade, 150, 250).astype(np.uint8)
    return Image.fromarray(arr, "RGB")


def draw_wrapped(d: ImageDraw.Draw, xy, text: str, fnt, max_w: int, fill, lh: int) -> int:
    words, line, y, x0 = text.split(), "", xy[1], xy[0]
    for wd in words:
        t = (line + " " + wd).strip()
        if d.textlength(t, font=fnt) <= max_w:
            line = t
        else:
            d.text((x0, y), line, font=fnt, fill=fill)
            y += lh
            line = wd
    if line:
        d.text((x0, y), line, font=fnt, fill=fill)
        y += lh
    return y


def render_newspaper(rng: random.Random, w: int, h: int) -> Image.Image:
    img = aged_paper(rng, w, h)
    d = ImageDraw.Draw(img)
    m = 56
    d.text((m, 34), "GAZETA DE LA CIUDAD", font=font(SERIF_B, 44), fill=(40, 30, 25))
    d.text((m, 92), "Núm. %s  —  Año de 1773" % rng.choice(PAGE_NUMS), font=font(SERIF, 24), fill=(60, 50, 45))
    d.line([(m, 130), (w - m, 130)], fill=(60, 50, 45), width=2)
    col_w = (w - 2 * m - 30) // 2
    for ci in range(2):
        x = m + ci * (col_w + 30)
        y = 150
        y = draw_wrapped(d, (x, y), " ".join(rng.sample(NEWS_SENT, 4)), font(SERIF_B, 25), col_w, (35, 28, 25), 34)
        y += 6
        for _ in range(rng.randint(9, 12)):
            y = draw_wrapped(d, (x, y), rng.choice(NEWS_SENT), font(SERIF, 21), col_w, (45, 38, 32), 29)
            y += 4
            if y > h - 130:
                break
    return img


def render_record(rng: random.Random, w: int, h: int) -> Image.Image:
    img = aged_paper(rng, w, h)
    d = ImageDraw.Draw(img)
    m = 70
    d.text((m, 50), "LIBRO COPIADOR  —  AÑO 1773", font=font(MONO, 26), fill=(45, 40, 35))
    d.line([(m, 92), (w - m, 92)], fill=(45, 40, 35), width=1)
    y = 120
    for s in RECORD_SENT:
        y = draw_wrapped(d, (m, y), s, font(MONO, 23), w - 2 * m, (50, 42, 36), 34)
    y += 30
    d.text((m, y), "Testigos: " + "  —  ".join(rng.sample(["J. Peralta", "M. Sosa", "A. Luna"], 2)),
           font=font(MONO, 22), fill=(50, 42, 36))
    return img


def render_letter(rng: random.Random, w: int, h: int) -> Image.Image:
    img = aged_paper(rng, w, h)
    d = ImageDraw.Draw(img)
    m = 80
    y = 90
    for s in LETTER_SENT:
        y = draw_wrapped(d, (m, y), s, font(HAND, 34), w - 2 * m, (55, 45, 60), 48)
        y += 8
    return img


def decorate_page(rng: random.Random, img: Image.Image, pagenum: str) -> None:
    """Stamps, marginal notes near edges, corner page number (S6-critical content)."""
    w, h = img.size
    img = img.convert("RGBA")
    d = ImageDraw.Draw(img, "RGBA")
    # Stains.
    for _ in range(rng.randint(1, 3)):
        cx, cy = rng.uniform(0, w), rng.uniform(0, h)
        rx, ry = rng.uniform(30, 110), rng.uniform(20, 70)
        d.ellipse([cx - rx, cy - ry, cx + rx, cy + ry], fill=(150, 110, 60, 40))
    # Stamp (rotated red seal, top-right area).
    stamp = Image.new("RGBA", (220, 110), (0, 0, 0, 0))
    ds = ImageDraw.Draw(stamp)
    ds.rectangle([6, 6, 213, 103], outline=(150, 40, 35, 220), width=4)
    ds.text((22, 30), "ARCHIVO", font=font(SERIF_B, 30), fill=(150, 40, 35, 220))
    ds.text((30, 64), "*** 1773 ***", font=font(SERIF, 22), fill=(150, 40, 35, 220))
    stamp = stamp.rotate(rng.uniform(-18, 18), expand=True, resample=Image.BICUBIC)
    img.alpha_composite(stamp, (w - stamp.width - 30, 150))
    # Marginal handwritten notes near the left/right edges (inside page, close to rim).
    for _ in range(rng.randint(2, 3)):
        side = rng.choice(["l", "r"])
        x = 14 if side == "l" else w - 14
        y = rng.uniform(h * 0.15, h * 0.85)
        note = Image.new("RGBA", (260, 44), (0, 0, 0, 0))
        dn = ImageDraw.Draw(note)
        dn.text((4, 2), rng.choice(MARGIN_NOTES), font=font(HAND, 30), fill=(70, 40, 120, 235))
        note = note.rotate(rng.uniform(-90 if side == "l" else -95, -85 if side == "l" else 85),
                           expand=True, resample=Image.BICUBIC)
        if side == "r":
            x -= note.width
        img.alpha_composite(note, (int(x), int(y)))
    # Page number tucked in a bottom corner.
    d.text((w - 60, h - 52), pagenum, font=font(SERIF, 26), fill=(60, 50, 45))


def make_background(rng: random.Random, kind: str) -> np.ndarray:
    h, w = CANVAS_H, CANVAS_W
    g = np.random.default_rng(rng.randint(0, 1 << 30))
    if kind == "wood":
        y = np.linspace(0, 1, h)[:, None]
        grain = (np.sin(np.arange(w)[None, :] * 0.11 + g.normal(0, 2, (h, 1)) * 3) * 18)
        base = 96 + y * 30 + grain
        bg = np.stack([base * 0.72, base * 0.52, base * 0.34], -1)
        bg += g.normal(0, 7, (h, w, 1))
    elif kind == "dark":
        bg = np.full((h, w, 3), 42, np.float32)
        for _ in range(rng.randint(6, 10)):
            x0, y0 = rng.uniform(0, w), rng.uniform(0, h)
            bw, bh = rng.uniform(40, 300), rng.uniform(30, 200)
            col = rng.choice([25, 60, 80, 110])
            cv2.rectangle(bg, (int(x0), int(y0)), (int(x0 + bw), int(y0 + bh)), (col, col, col), -1)
        for _ in range(40):
            cv2.circle(bg, (rng.randint(0, w), rng.randint(0, h)), rng.randint(2, 9),
                       (int(rng.uniform(20, 120)),) * 3, -1)
        bg += g.normal(0, 6, (h, w, 1))
    else:  # light table, similar color to paper (low contrast)
        bg = np.full((h, w, 3), 0, np.float32)
        bg[..., 0] = 228 + g.normal(0, 5, (h, w))
        bg[..., 1] = 214 + g.normal(0, 5, (h, w))
        bg[..., 2] = 182 + g.normal(0, 5, (h, w))
        cv2.ellipse(bg, (w // 3, h // 2), (300, 200), 20, 0, 360, (205, 192, 160), -1)
    return np.clip(bg, 0, 255).astype(np.uint8)


def add_lighting(rng: random.Random, img: np.ndarray) -> np.ndarray:
    h, w = img.shape[:2]
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    gx = rng.uniform(-0.25, 0.25)
    gy = rng.uniform(-0.3, 0.1)
    mult = 1.0 + gx * (xx / w - 0.5) * 2 + gy * (yy / h - 0.5) * 2
    if rng.random() < 0.5:  # soft shadow blob from one side
        sx = rng.choice([0, w])
        mult *= (0.72 + 0.28 * np.clip(abs(xx - sx) / (w * 0.75), 0, 1))
    return np.clip(img.astype(np.float32) * mult[..., None], 0, 255).astype(np.uint8)


def add_finger(rng: random.Random, img: np.ndarray, quad: np.ndarray) -> bool:
    """Skin-colored thumb occluding a page margin. Returns True if drawn."""
    h, w = img.shape[:2]
    edge = rng.randint(0, 3)
    p0, p1 = quad[edge], quad[(edge + 1) % 4]
    t = rng.uniform(0.25, 0.75)
    cx, cy = (1 - t) * p0 + t * p1
    # Push center slightly inside the page so the finger covers the margin.
    ccx, ccy = quad.mean(axis=0)
    cx = cx * 0.85 + ccx * 0.15
    cy = cy * 0.85 + ccy * 0.15
    fw, fh = rng.uniform(70, 110), rng.uniform(150, 260)
    ang = rng.uniform(0, 180)
    skin = np.array(rng.choice([[198, 134, 99], [183, 120, 90], [210, 150, 112]]), np.float32)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    ca, sa = np.cos(np.deg2rad(ang)), np.sin(np.deg2rad(ang))
    dx, dy = xx - cx, yy - cy
    ex = ((dx * ca + dy * sa) / fw) ** 2 + ((-dx * sa + dy * ca) / fh) ** 2
    mask = np.clip(1.0 - ex, 0, 1)[..., None]
    shade = 0.92 + 0.08 * (dx * ca + dy * sa) / fw
    img[:] = (img.astype(np.float32) * (1 - mask) + (skin * shade[..., None]) * mask).astype(np.uint8)
    # Fingertip highlight band.
    return True


def main() -> int:
    out = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else Path("/tmp/entropia-ml/eval")
    count = int(sys.argv[sys.argv.index("--count") + 1]) if "--count" in sys.argv else 120
    seed = int(sys.argv[sys.argv.index("--seed") + 1]) if "--seed" in sys.argv else 7
    rng = random.Random(seed)
    imgdir = out / "images"
    imgdir.mkdir(parents=True, exist_ok=True)
    real = sorted((out / "real_src").glob("*.jpg"))
    have_real = len(real) > 0
    print(f"real_src scans: {len(real)}")

    orientations = [0] * 60 + [90] * 20 + [180] * 20 + [270] * 20
    rng.shuffle(orientations)
    bgs = ["wood"] * 40 + ["dark"] * 40 + ["table"] * 40
    rng.shuffle(bgs)
    layouts = ["newspaper", "record", "letter"]
    made = 0
    i = 0
    while made < count:
        i += 1
        ori = orientations[(made) % len(orientations)]
        bg_kind = bgs[made % len(bgs)]
        layout = layouts[made % 3]
        historical = have_real and (made % 6 == 5)  # ~1/6 reuse real scans as texture
        flags = []
        if bg_kind == "dark":
            flags.append("clutter")
        if bg_kind == "table":
            flags.append("low-contrast")

        if historical:
            page = Image.open(str(real[made % len(real)])).convert("RGB")
            page = page.resize((PAGE_W, PAGE_H), Image.BICUBIC)
            flags.append("historical_texture")
        elif layout == "newspaper":
            page = render_newspaper(rng, PAGE_W, PAGE_H)
        elif layout == "record":
            page = render_record(rng, PAGE_W, PAGE_H)
        else:
            page = render_letter(rng, PAGE_W, PAGE_H)
            flags.append("handwriting")
        if not historical:
            decorate_page(rng, page, rng.choice(PAGE_NUMS))
        if ori != 0:
            page = page.rotate(-ori, expand=True, resample=Image.BICUBIC)
            flags.append("rotated")
        pw, ph = page.size

        # Random placement: scale + in-plane rotation + perspective skew.
        s = rng.uniform(0.52, 0.88)
        dw, dh = pw * s, ph * s
        cx = rng.uniform(CANVAS_W * 0.5 - 130, CANVAS_W * 0.5 + 130)
        cy = rng.uniform(CANVAS_H * 0.5 - 90, CANVAS_H * 0.5 + 90)
        tilt = rng.uniform(-10, 10)
        ca, sa = np.cos(np.deg2rad(tilt)), np.sin(np.deg2rad(tilt))
        hw, hh = dw / 2, dh / 2
        base = np.array([[-hw, -hh], [hw, -hh], [hw, hh], [-hw, hh]])
        rot = np.stack([base[:, 0] * ca - base[:, 1] * sa, base[:, 0] * sa + base[:, 1] * ca], 1)
        dst = rot + np.array([cx, cy])
        dst += np.random.default_rng(rng.randint(0, 1 << 30)).normal(0, min(dw, dh) * 0.03, (4, 2))
        dst[:, 0] = np.clip(dst[:, 0], 8, CANVAS_W - 8)
        dst[:, 1] = np.clip(dst[:, 1], 8, CANVAS_H - 8)

        src = np.array([[0, 0], [pw, 0], [pw, ph], [0, ph]], np.float32)
        bg = make_background(rng, bg_kind)
        M = cv2.getPerspectiveTransform(src, dst.astype(np.float32))
        warped = cv2.warpPerspective(np.array(page), M, (CANVAS_W, CANVAS_H),
                                     flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_TRANSPARENT)
        m = cv2.warpPerspective(np.ones((ph, pw), np.uint8) * 255, M, (CANVAS_W, CANVAS_H),
                                flags=cv2.INTER_NEAREST, borderMode=cv2.BORDER_CONSTANT, borderValue=0)
        m3 = (m[..., None] > 127).astype(np.float32)
        comp = (bg.astype(np.float32) * (1 - m3) + warped.astype(np.float32) * m3).astype(np.uint8)

        if rng.random() < 0.28:
            add_finger(rng, comp, dst)
            flags.append("finger")
        comp = add_lighting(rng, comp)
        if rng.random() < 0.4:
            comp = cv2.GaussianBlur(comp, (0, 0), rng.uniform(0.4, 1.1))

        sid = f"s{made:03d}"
        cv2.imwrite(str(imgdir / f"{sid}.png"), cv2.cvtColor(comp, cv2.COLOR_RGB2BGR),
                    [cv2.IMWRITE_PNG_COMPRESSION, 3])
        meta = {
            "id": sid,
            "image": f"{sid}.png",
            "page_w": pw,
            "page_h": ph,
            "corners": [[round(float(x), 1), round(float(y), 1)] for x, y in dst.tolist()],
            "orientation": ori,
            "layout": "historical_scan" if historical else layout,
            "background": bg_kind,
            "flags": sorted(flags),
        }
        (imgdir / f"{sid}.json").write_text(json.dumps(meta, indent=1))
        made += 1
    print(f"wrote {made} samples to {imgdir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
