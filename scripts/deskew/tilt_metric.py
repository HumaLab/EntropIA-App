#!/usr/bin/env python3
"""T22 residual-tilt metric (S5, S6, S8).

For each photo, the angle (degrees) of the app's final output page relative
to upright, computed by mapping the user's GT quad into the app's output
frame (output = warp(app quad) -> rotation -> straighten) and measuring the
mean angle of the GT top/bottom edges (and left/right for verticals).

Positive tilt = clockwise (right side lower). Upright = 0.

Inputs (JVM harness layout):
  <evalDir>/images/<id>.json  {"corners": [[x,y]x4 TL,TR,BR,BL] in original px,
                               "orientation": user rotation (CW degrees to apply)}
  <evalDir>/images/<id>.png   original photo (for W,H)
  <evalDir>/classic/<id>.json {"quad": [...] in original px or null,
                               "rotation": deg, "straighten": deg, ...}

The Kotlin math (solveHomography, quadTargetSize, rotateWarped index maps,
straighten CW about the centre) is mirrored exactly; only angles are used,
so absolute pixel scales cancel.

Photos where app rotation != user rotation go to the orientation-mismatch
bucket (tilt ~ +-90/180, not a fine-tilt signal).

Usage:
  tilt_metric.py <evalDir> [--out results.json] [--contact dir] [--ids 87,88,...]
"""
import json
import math
import os
import sys

from PIL import Image, ImageDraw


def solve_homography(out_w, out_h, src_px):
    """Mirror AutoCorrect.solveHomography: dst corners -> src pixels, h33=1."""
    if len(src_px) != 8 or not (out_w > 1.0) or not (out_h > 1.0):
        return None
    dst_x = [0.0, out_w - 1.0, out_w - 1.0, 0.0]
    dst_y = [0.0, 0.0, out_h - 1.0, out_h - 1.0]
    a = [[0.0] * 9 for _ in range(8)]
    for p in range(4):
        x, y = dst_x[p], dst_y[p]
        xp, yp = src_px[2 * p], src_px[2 * p + 1]
        r0 = a[2 * p]
        r0[0], r0[1], r0[2] = -x, -y, -1.0
        r0[6], r0[7], r0[8] = xp * x, xp * y, -xp
        r1 = a[2 * p + 1]
        r1[3], r1[4], r1[5] = -x, -y, -1.0
        r1[6], r1[7], r1[8] = yp * x, yp * y, -yp
    for col in range(8):
        piv = col
        for row in range(col + 1, 8):
            if abs(a[row][col]) > abs(a[piv][col]):
                piv = row
        if abs(a[piv][col]) < 1e-12:
            return None
        a[col], a[piv] = a[piv], a[col]
        for row in range(col + 1, 8):
            f = a[row][col] / a[col][col]
            if f == 0.0:
                continue
            for k in range(col, 9):
                a[row][k] -= f * a[col][k]
    h = [0.0] * 9
    for row in range(7, -1, -1):
        s = a[row][8]
        for k in range(row + 1, 8):
            s -= a[row][k] * h[k]
        if abs(a[row][row]) < 1e-12:
            return None
        h[row] = s / a[row][row]
        if not math.isfinite(h[row]):
            return None
    h[8] = 1.0
    return h


def invert3(h):
    a, b, c, d, e, f, g, hh, i = h
    A = e * i - f * hh
    B = -(d * i - f * g)
    C = d * hh - e * g
    det = a * A + b * B + c * C
    if abs(det) < 1e-18:
        return None
    return [
        A / det, -(b * i - c * hh) / det, (b * f - c * e) / det,
        B / det, (a * i - c * g) / det, -(a * f - c * d) / det,
        C / det, -(a * hh - b * g) / det, (a * e - b * d) / det,
    ]


def apply_h(h, x, y):
    w = h[6] * x + h[7] * y + h[8]
    return ((h[0] * x + h[1] * y + h[2]) / w, (h[3] * x + h[4] * y + h[5]) / w)


def edge_px(ax, ay, bx, by):
    return math.hypot(ax - bx, ay - by)


def estimate_aspect(quad, iw, ih):
    """Mirror EditMath.estimateAspect (focal null). quad = [(x,y)] px."""
    try:
        xs = [p[0] - iw / 2.0 for p in quad]
        ys = [p[1] - ih / 2.0 for p in quad]
        top = math.hypot(xs[0] - xs[1], ys[0] - ys[1])
        bot = math.hypot(xs[2] - xs[3], ys[2] - ys[3])
        left = math.hypot(xs[0] - xs[3], ys[0] - ys[3])
        right = math.hypot(xs[1] - xs[2], ys[1] - ys[2])
        mean_w, mean_h = 0.5 * (top + bot), 0.5 * (left + right)
        if mean_w < 1.0 or mean_h < 1.0:
            return None
        x0, x1, x2, x3 = xs
        y0, y1, y2, y3 = ys
        dx1, dx2 = x2 - x1, x2 - x3
        dy1, dy2 = y2 - y1, y2 - y3
        rhsx = x1 + x3 - x0 - x2
        rhsy = y1 + y3 - y0 - y2
        det = dx1 * dy2 - dx2 * dy1
        if not math.isfinite(det) or abs(det) < 1e-9:
            return None
        g = (rhsx * dy2 - dx2 * rhsy) / det
        hh = (dx1 * rhsy - rhsx * dy1) / det
        if not (math.isfinite(g) and math.isfinite(hh)):
            return None
        if abs(g) < 1e-9 and abs(hh) < 1e-9:
            r = mean_w / mean_h
            return r if 0.2 <= r <= 5.0 else None
        a = (g + 1.0) * x1 - x0
        d = (g + 1.0) * y1 - y0
        b = (hh + 1.0) * x3 - x0
        e = (hh + 1.0) * y3 - y0
        if abs(g) < 1e-9 or abs(hh) < 1e-9:
            return None
        denom = g * hh
        if abs(denom) < 1e-12:
            return None
        f_sq = -(a * b + d * e) / denom
        if not math.isfinite(f_sq) or f_sq <= 0.0:
            return None
        num = (a * a + d * d) / f_sq + g * g
        den = (b * b + e * e) / f_sq + hh * hh
        if den < 1e-12 or num <= 0.0:
            return None
        r = math.sqrt(num / den)
        return r if 0.2 <= r <= 5.0 else None
    except Exception:
        return None


def snap_aspect(aspect):
    papers = [1.0 / math.sqrt(2.0), 216.0 / 340.0, 8.5 / 11.0]
    best, best_err, found = aspect, 0.04, False
    for paper in papers:
        for c in (paper, 1.0 / paper):
            err = abs(aspect - c) / c
            if err <= 0.04 and (not found or err < best_err):
                best, best_err, found = c, err, True
    return best


def is_near_full_frame(quad, margin=0.03):
    ref = [(0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0)]
    for (x, y), (rx, ry) in zip(quad, ref):
        if abs(x - rx) > margin or abs(y - ry) > margin:
            return False
    return True


ASPECT_DISAGREE_TOL = 0.10


def quad_aspect_edge(quad, iw, ih):
    """T26 S5/S6 mirror of EditMath.quadAspectEdge (focal null)."""
    try:
        xs = [p[0] - iw / 2.0 for p in quad]
        ys = [p[1] - ih / 2.0 for p in quad]
        top = math.hypot(xs[0] - xs[1], ys[0] - ys[1])
        bot = math.hypot(xs[2] - xs[3], ys[2] - ys[3])
        left = math.hypot(xs[0] - xs[3], ys[0] - ys[3])
        right = math.hypot(xs[1] - xs[2], ys[1] - ys[2])
        mean_w, mean_h = 0.5 * (top + bot), 0.5 * (left + right)
        if mean_w < 1.0 or mean_h < 1.0:
            return None
        r = mean_w / mean_h
        return r if 0.2 <= r <= 5.0 else None
    except Exception:
        return None


def quad_target_size(quad_n, iw, ih, max_long_edge=800, max_pixels=100_000_000, guard=False):
    """Mirror AutoCorrect.warpQuad sizing (focal null). quad_n normalized.

    T26 S5/S6: guard=False keeps the legacy projective sizing (pre-fix
    code); guard=True mirrors the fixed EditMath.quadTargetSize
    (projective vs edge disagreement beyond ASPECT_DISAGREE_TOL with
    paper arbitration falls back to the legacy max-edge size).
    """
    quad = [(p[0] * iw, p[1] * ih) for p in quad_n]
    top = edge_px(quad[0][0], quad[0][1], quad[1][0], quad[1][1])
    bot = edge_px(quad[2][0], quad[2][1], quad[3][0], quad[3][1])
    left = edge_px(quad[0][0], quad[0][1], quad[3][0], quad[3][1])
    right = edge_px(quad[1][0], quad[1][1], quad[2][0], quad[2][1])
    long_px = max(top, bot, left, right)
    asp = estimate_aspect(quad, iw, ih)
    if guard and asp is not None:
        # T26 guarded sizing: mirror EditMath.quadAspectDecision.
        edge = quad_aspect_edge(quad, iw, ih)
        keep = True
        if edge is None:
            keep = True
        elif abs(asp - edge) / edge <= ASPECT_DISAGREE_TOL:
            keep = True
        elif snap_aspect(asp) != asp:
            keep = True
        else:
            keep = False
        if not keep:
            asp = None
    if asp is not None and not is_near_full_frame(quad_n):
        asp = snap_aspect(asp)
    else:
        asp = None if asp is None else asp
    if asp is None:
        tw0, th0 = max(top, bot), max(left, right)
    elif asp >= 1.0:
        tw0, th0 = long_px, long_px / asp
    else:
        th0, tw0 = long_px, long_px * asp
    longest = max(tw0, th0)
    scale = max_long_edge / longest if longest > max_long_edge else 1.0
    tw, th = max(1, round(tw0 * scale)), max(1, round(th0 * scale))
    return tw, th


def rotate_point_cw(x, y, w, h, rotation):
    """Mirror AutoCorrect.rotateWarped index maps (CW, y-down).

    All points of one image share the same (w, h); the caller swaps the
    frame dimensions once, never per point.
    """
    rot = ((rotation % 360) + 360) % 360
    if rot == 0:
        return x, y
    if rot == 180:
        return w - 1 - x, h - 1 - y
    if rot == 90:
        return h - 1 - y, x
    if rot == 270:
        return y, w - 1 - x
    raise ValueError(rotation)


def rotated_dims(w, h, rotation):
    rot = ((rotation % 360) + 360) % 360
    if rot in (90, 270):
        return h, w
    return w, h


def rot_cw_about_center(x, y, cx, cy, deg):
    """Small CW straightening rotation (y-down) about (cx, cy)."""
    r = math.radians(deg)
    c, s = math.cos(r), math.sin(r)
    dx, dy = x - cx, y - cy
    # CW in y-down coords: (dx, dy) -> (dx*c - dy*s, dx*s + dy*c)
    return cx + dx * c - dy * s, cy + dx * s + dy * c


def map_gt_to_output(gt, app_quad_n, iw, ih, rotation, straighten, guard=False):
    """GT corners (px) -> app output frame. Returns list of (x, y)."""
    if app_quad_n is None:
        # No quad: output = original frame rotated by `rotation`.
        out = [rotate_point_cw(x, y, iw, ih, rotation) for (x, y) in gt]
        w, h = rotated_dims(iw, ih, rotation)
        if straighten:
            cx, cy = (w - 1) / 2.0, (h - 1) / 2.0
            out = [rot_cw_about_center(x, y, cx, cy, straighten) for (x, y) in out]
        return out, w, h
    tw, th = quad_target_size(app_quad_n, iw, ih, guard=guard)
    src_px = []
    for (nx, ny) in app_quad_n:
        src_px += [nx * (iw - 1), ny * (ih - 1)]
    hmat = solve_homography(float(tw), float(th), src_px)
    if hmat is None:
        return None, 0, 0
    inv = invert3(hmat)
    if inv is None:
        return None, 0, 0
    pts = [apply_h(inv, x, y) for (x, y) in gt]
    w, h = rotated_dims(tw, th, rotation)
    out = [rotate_point_cw(x, y, tw, th, rotation) for (x, y) in pts]
    if straighten:
        cx, cy = (w - 1) / 2.0, (h - 1) / 2.0
        out = [rot_cw_about_center(x, y, cx, cy, straighten) for (x, y) in out]
    return out, w, h


def reorder_for_rotation(pts, rotation):
    """Page corners (TL,TR,BR,BL) -> output corners (TL,TR,BR,BL).

    The warp puts quad[0] at the output top-left; the quarter-turn then
    moves every corner rigidly (AutoCorrect.rotateWarped index maps).
    After a 90/270 rotation the output top edge is a different page edge.
    """
    rot = ((rotation % 360) + 360) % 360
    tl, tr, br, bl = pts
    if rot == 0:
        return (tl, tr, br, bl)
    if rot == 90:
        return (bl, tl, tr, br)
    if rot == 180:
        return (br, bl, tl, tr)
    if rot == 270:
        return (tr, br, bl, tl)
    raise ValueError(rotation)


def tilt_of(pts, rotation=0):
    """Mean edge angle vs upright, degrees, + = CW. Returns (mean, detail)."""
    if pts is None:
        return None, {}
    tl, tr, br, bl = reorder_for_rotation(pts, rotation)
    def horiz(a, b):
        return math.degrees(math.atan2(b[1] - a[1], b[0] - a[0]))
    def vert(a, b):
        # upright direction = +y (down); + = CW
        return math.degrees(math.atan2(-(b[0] - a[0]), b[1] - a[1]))
    det = {
        "top": horiz(tl, tr),
        "bottom": horiz(bl, br),
        "left": vert(tl, bl),
        "right": vert(tr, br),
    }
    # Undirected lines: a horizontal edge pointing -x is still horizontal.
    # Wrap each to [-90, 90) (mod 180); a true 90-degree orientation error
    # keeps ~+-90 and is bucketed via orient_ok, never averaged away.
    wrapped = {k: ((v + 90.0) % 180.0) - 90.0 for k, v in det.items()}
    mean = sum(wrapped.values()) / 4.0
    return mean, det


def load_json(path):
    with open(path) as f:
        return json.load(f)


def main():
    args = sys.argv[1:]
    if not args:
        print(__doc__)
        return 2
    eval_dir = args[0]
    out_path = None
    contact_dir = None
    only_ids = None
    i = 1
    while i < len(args):
        if args[i] == "--out":
            out_path = args[i + 1]
            i += 2
        elif args[i] == "--contact":
            contact_dir = args[i + 1]
            i += 2
        elif args[i] == "--ids":
            only_ids = set(args[i + 1].split(","))
            i += 2
        else:
            i += 1
    img_dir = os.path.join(eval_dir, "images")
    cls_dir = os.path.join(eval_dir, "classic")
    results = []
    for name in sorted(os.listdir(img_dir)):
        if not name.endswith(".json"):
            continue
        pid = name[:-5]
        if only_ids and pid not in only_ids and pid.replace("Foto", "") not in only_ids:
            continue
        gt_doc = load_json(os.path.join(img_dir, name))
        gt = [(p[0], p[1]) for p in gt_doc["corners"]]
        user_rot = int(gt_doc.get("orientation", 0))
        png_path = os.path.join(img_dir, pid + ".png")
        if not os.path.isfile(png_path):
            png_path = os.path.join(img_dir, gt_doc.get("image", ""))
        with Image.open(png_path) as im:
            iw, ih = im.size
        cls_path = os.path.join(cls_dir, pid + ".json")
        if not os.path.isfile(cls_path):
            continue
        cls = load_json(cls_path)
        app_quad = cls.get("quad")
        rotation = int(cls.get("rotation", 0) or 0)
        straighten = float(cls.get("straighten", 0.0) or 0.0)
        app_quad_n = None
        if app_quad is not None:
            app_quad_n = [(p[0] / iw, p[1] / ih) for p in app_quad]
        pts, ow, oh = map_gt_to_output(gt, app_quad_n, iw, ih, rotation, straighten)
        mean, det = tilt_of(pts, rotation)
        orient_ok = (rotation % 360) == (user_rot % 360)
        results.append({
            "id": pid,
            "user_rotation": user_rot,
            "app_rotation": rotation,
            "orient_ok": orient_ok,
            "has_quad": app_quad is not None,
            "straighten": straighten,
            "tilt": mean,
            "edges": det,
            "out_w": ow,
            "out_h": oh,
        })
    results.sort(key=lambda r: r["id"])
    ok = [r for r in results if r["orient_ok"] and r["tilt"] is not None and r["has_quad"]]
    mism = [r for r in results if not r["orient_ok"]]
    noquad = [r for r in results if r["orient_ok"] and not r["has_quad"]]
    print(f"evalDir={eval_dir} photos={len(results)} "
          f"orient_ok_quad={len(ok)} orient_mismatch={len(mism)} noquad_ok={len(noquad)}")
    if ok:
        at = sorted(abs(r["tilt"]) for r in ok)
        median = at[len(at) // 2] if len(at) % 2 else (at[len(at) // 2 - 1] + at[len(at) // 2]) / 2
        print(f"|tilt| orient-ok + quad: n={len(at)} median={median:.2f} "
              f"mean={sum(at)/len(at):.2f} max={max(at):.2f} "
              f">1deg={sum(1 for v in at if v > 1.0)} >2deg={sum(1 for v in at if v > 2.0)}")
        print("per-photo |tilt| (orient-ok + quad):")
        for r in ok:
            print(f"  {r['id']} tilt={r['tilt']:+.2f} |.|={abs(r['tilt']):.2f} "
                  f"rot={r['app_rotation']} straighten={r['straighten']:+.2f} "
                  f"edges=" + ",".join(f"{k}={v:+.2f}" for k, v in r["edges"].items()))
    if mism:
        print("orientation mismatches (app vs user):")
        for r in mism:
            print(f"  {r['id']} app={r['app_rotation']} user={r['user_rotation']}")
    if noquad:
        print("no-quad but orient-ok:")
        for r in noquad:
            print(f"  {r['id']} app_rot={r['app_rotation']}")
    if out_path:
        with open(out_path, "w") as f:
            json.dump(results, f, indent=1)
        print(f"wrote {out_path}")
    if contact_dir:
        os.makedirs(contact_dir, exist_ok=True)
        for r in results:
            make_contact(eval_dir, cls_dir, r, contact_dir)
        print(f"contact sheets in {contact_dir}")


def make_contact(eval_dir, cls_dir, r, contact_dir):
    """Render the app output warp + rotation + straighten with a grid."""
    from PIL import Image
    pid = r["id"]
    img_path = os.path.join(eval_dir, "images", pid + ".png")
    im = Image.open(img_path).convert("RGB")
    iw, ih = im.size
    cls = load_json(os.path.join(cls_dir, pid + ".json"))
    app_quad = cls.get("quad")
    rotation = int(cls.get("rotation", 0) or 0)
    straighten = float(cls.get("straighten", 0.0) or 0.0)
    if app_quad is None:
        out = im.rotate(-rotation, expand=True, fillcolor=(255, 255, 255))
    else:
        app_quad_n = [(p[0] / iw, p[1] / ih) for p in app_quad]
        tw, th = quad_target_size(app_quad_n, iw, ih)
        src_px = []
        for (nx, ny) in app_quad_n:
            src_px += [nx * (iw - 1), ny * (ih - 1)]
        hmat = solve_homography(float(tw), float(th), src_px)
        # PIL PERSPECTIVE maps output->input, so feed the homography
        # itself (dst->src, h[8] is 1 by construction).
        coeffs = list(hmat[:8])
        out = im.transform((tw, th), Image.PERSPECTIVE, coeffs, Image.BICUBIC)
        if rotation:
            out = out.rotate(-rotation, expand=True, fillcolor=(255, 255, 255))
        if straighten:
            out = out.rotate(-straighten, expand=True, fillcolor=(255, 255, 255),
                             resample=Image.BICUBIC)
    d = ImageDraw.Draw(out)
    step = max(40, min(out.size) // 12)
    for y in range(0, out.height, step):
        d.line([(0, y), (out.width, y)], fill=(255, 0, 0), width=1)
    d.text((8, 8), f"{pid} tilt={r['tilt']:+.2f} rot={rotation} str={straighten:+.2f}",
           fill=(255, 0, 0))
    out.thumbnail((900, 900))
    out.save(os.path.join(contact_dir, f"{pid}.jpg"), quality=88)


if __name__ == "__main__":
    sys.exit(main())
