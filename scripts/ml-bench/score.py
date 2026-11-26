#!/usr/bin/env python3
"""Phase-0 scorer (T3/S5,S6,S8): CLASSIC vs NEURAL vs HYBRID on the same images.

Metrics per method and per subset (finger, clutter, low-contrast,
historical_texture, handwriting, rotated, upright):
  detection rate, mean/max corner error (% of image diagonal), polygon IoU,
  content-loss (fraction of GT page area CUT AWAY by the predicted quad —
  the S6-critical metric: marginal notes/stamps/page numbers live at the rim),
  excess-background fraction, orientation accuracy (classic abstains: coverage
  and accuracy are reported separately), per-image timings.

Hybrids: H1 neural-first with classic fallback when DocQuad confidence < thr
(sweep); H2 classic-first, neural only when classic returns no quad or
confidence < 0.60. Orientation: classic-first (PP-LCNet only on abstain) vs
PP-LCNet-always.

Usage: python3 -I score.py <eval_dir>   (reads images/*.json, neural/, classic/;
writes results.md)
"""
from __future__ import annotations

import json
import statistics
import sys
from pathlib import Path

import cv2
import numpy as np

THRESHOLDS = [0.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8, 0.9]
SUBSETS = ["finger", "clutter", "low-contrast", "historical_texture", "handwriting", "rotated"]


def raster(quad, w, h):
    m = np.zeros((h, w), np.uint8)
    cv2.fillPoly(m, [np.array(quad, np.int32)], 1)
    return m


def poly_metrics(gt, pred, w, h):
    g = raster(gt, w, h)
    p = raster(pred, w, h)
    ga, pa = float(g.sum()), float(p.sum())
    inter = float(((g & p)).sum())
    union = float(((g | p)).sum())
    diag = float(np.hypot(w, h))
    ce = [float(np.hypot(a[0] - b[0], a[1] - b[1])) / diag * 100 for a, b in zip(gt, pred)]
    return {
        "iou": inter / union if union else 0.0,
        "content_loss": 1 - inter / ga if ga else 0.0,
        "excess_bg": (pa - inter) / ga if ga else 0.0,
        "mean_err": sum(ce) / 4,
        "max_err": max(ce),
    }


def ori_correct_classic(gt_ori, rotation):
    return (gt_ori + rotation) % 360 == 0


def main() -> int:
    ev = Path(sys.argv[1])
    gts = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "images").glob("*.json"))}
    neu = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "neural").glob("*.json"))}
    cla = {json.loads(f.read_text())["id"]: json.loads(f.read_text())
           for f in sorted((ev / "classic").glob("*.json"))}
    ids = sorted(set(gts) & set(neu) & set(cla))
    print(f"scored {len(ids)} images")

    W = H = 0
    for i in ids:
        im = cv2.imread(str(ev / "images" / gts[i]["image"]), cv2.IMREAD_GRAYSCALE)
        W, H = im.shape[1], im.shape[0]
        break

    def subset_ids(flag):
        if flag == "rotated":
            return [i for i in ids if gts[i]["orientation"] != 0]
        if flag == "upright":
            return [i for i in ids if gts[i]["orientation"] == 0]
        return [i for i in ids if flag in gts[i]["flags"]]

    # ---- orientation label semantics check for PP-LCNet (predicts image rotation?)
    acc_eq = sum(1 for i in ids if neu[i]["ori_full"]["label"] == gts[i]["orientation"]) / len(ids)
    acc_inv = sum(1 for i in ids if neu[i]["ori_full"]["label"] == (-gts[i]["orientation"]) % 360) / len(ids)
    ori_sem = "pred==GT_label" if acc_eq >= acc_inv else "pred==correction_angle"

    def ori_neural_correct(i, which="ori_full"):
        pred = neu[i][which]["label"]
        return pred == gts[i]["orientation"] if ori_sem == "pred==GT_label" else pred == (-gts[i]["orientation"]) % 360

    # ---- per-method rows at fixed operating points
    def method_rows(quad_fn, conf_fn, det_fn, ori_fn, ids_):
        dets, errs, errs_max, ious, losses, excess = [], [], [], [], [], []
        ori_ok, ori_n = 0, 0
        for i in ids_:
            q = quad_fn(i)
            if det_fn(i) and q is not None:
                dets.append(i)
                m = poly_metrics(gts[i]["corners"], q, W, H)
                errs.append(m["mean_err"])
                errs_max.append(m["max_err"])
                ious.append(m["iou"])
                losses.append(m["content_loss"])
                excess.append(m["excess_bg"])
            ok, voted = ori_fn(i)
            if voted:
                ori_n += 1
                ori_ok += ok
        n = len(ids_)
        if n == 0:
            return None  # empty subset (real-photo evals lack synthetic flags)
        avg = lambda xs: statistics.mean(xs) if xs else float("nan")
        return {
            "n": n, "det": len(dets) / n if n else 0.0,
            "mean_err": avg(errs),
            "max_err": avg(errs_max),
            "iou": avg(ious),
            "loss": avg(losses),
            "excess": avg(excess),
            "ori_acc": ori_ok / ori_n if ori_n else float("nan"),
            "ori_cov": ori_n / n if n else 0.0,
        }

    neu_quad = lambda i: neu[i]["quad"]  # noqa: E731
    cla_quad = lambda i: cla[i]["quad"]  # noqa: E731

    def cla_abstains(i):
        return cla[i]["rotation"] == 0 and cla[i]["orientation_reason"] != "upright"

    neu_rows = method_rows(neu_quad, lambda i: neu[i]["confidence"], lambda i: neu[i]["confidence"] >= 0.5,
                           lambda i: (ori_neural_correct(i), True), ids)
    cla_rows = method_rows(cla_quad, lambda i: cla[i]["confidence"], lambda i: cla[i]["quad"] is not None,
                           lambda i: (ori_correct_classic(gts[i]["orientation"], cla[i]["rotation"]),
                                      not cla_abstains(i)), ids)
    # classic oracle warp (detection isolated from orientation)
    ora_rows = method_rows(cla_quad, lambda i: cla[i]["confidence"], lambda i: cla[i]["quad"] is not None,
                           lambda i: (ori_correct_classic(gts[i]["orientation"], cla[i]["oracle_rotation"]),
                                      cla[i]["oracle_reason"] not in ("no-warp", "failed")), ids)

    # H1 / H2 quads (S6: when both miss, yield NO quad — never force a bad cut)
    def h1_quad(thr):
        return lambda i: neu[i]["quad"] if neu[i]["confidence"] >= thr else cla[i]["quad"]

    def h1_rows(thr):
        qf = h1_quad(thr)
        return method_rows(qf, lambda i: 1.0, lambda i: qf(i) is not None,
                           lambda i: (ori_correct_classic(gts[i]["orientation"], cla[i]["rotation"])
                                      if not cla_abstains(i) else ori_neural_correct(i), True), ids)

    def h2_quad(i):
        if cla[i]["quad"] is None or cla[i]["confidence"] < 0.60:
            return neu[i]["quad"] if neu[i]["confidence"] >= 0.5 else cla[i]["quad"]
        return cla[i]["quad"]
    h2_rows = method_rows(h2_quad, lambda i: 1.0, lambda i: h2_quad(i) is not None,
                          lambda i: (ori_correct_classic(gts[i]["orientation"], cla[i]["rotation"])
                                     if not cla_abstains(i) else ori_neural_correct(i), True), ids)

    # threshold sweep (neural quad quality on detected subset)
    sweep = []
    for thr in THRESHOLDS:
        r = method_rows(neu_quad, lambda i: neu[i]["confidence"],
                        lambda i, t=thr: neu[i]["confidence"] >= t,
                        lambda i: (ori_neural_correct(i), True), ids)
        sweep.append((thr, r))

    # ---- timings
    t_neu = statistics.mean(neu[i]["timings_ms"]["total"] for i in ids)
    t_dq = statistics.mean(neu[i]["timings_ms"]["docquad_inf"] for i in ids)
    t_ori = statistics.mean(neu[i]["timings_ms"]["ori_inf_x2"] for i in ids)
    t_cla = statistics.mean(cla[i]["timings_ms"]["correct"] for i in ids)
    t_oracle = statistics.mean(cla[i]["timings_ms"]["oracle"] for i in ids)

    f2 = lambda v: "n/a" if v != v else f"{v:.2f}"  # noqa: E731
    f3 = lambda v: "n/a" if v != v else f"{v:.3f}"  # noqa: E731

    def extra_sections():
        """T8 real-photo extras (`score.py <dir> --extra`): per-image table,
        H2 DocQuad-threshold sweep, production orientation path, PP-LCNet
        threshold sweep + correct-vs-wrong probabilities. Never runs without
        the flag, so default output (synthetic eval) is byte-identical."""
        E = []
        E.append("\n## A note on this eval dir (real photos, not synthetic)\n")
        E.append(f"The header above describes the phase-0 synthetic set; THIS run scored "
                 f"{len(ids)} REAL field photos (1530x2040 PNG at scale 0.5 from 3060x4080 "
                 f"JPEG originals, EXIF-normal, focal null; see ../real/gt/ provenance and "
                 f"scale.json). Base rows keep synthetic-era labels; subset rows below only "
                 f"list flags present here (real_photo/rotated/upright). Timings are desktop "
                 f"CPU means, NOT phone numbers.\n")
        # H2 with the DocQuad rescue at 0.3/0.5/0.7 (base H2 pins 0.5).
        E.append("\n## H2 detail (classic-first, DocQuad rescue at thr)\n")
        E.append("| neuralThr | det.rate | meanErr% | IoU | contentLoss | excessBG |")
        E.append("|---|---|---|---|---|---|")
        for thr in [0.3, 0.5, 0.7]:
            def h2t(i, t=thr):
                if cla[i]["quad"] is None or cla[i]["confidence"] < 0.60:
                    return neu[i]["quad"] if neu[i]["confidence"] >= t else cla[i]["quad"]
                return cla[i]["quad"]
            r = method_rows(h2t, lambda i: 1.0, lambda i: h2t(i) is not None,
                            lambda i: (False, False), ids)
            if r is None:  # empty eval set: method_rows abstains, keep the row readable
                E.append(f"| {thr:.1f} | n/a | n/a | n/a | n/a | n/a |")
                continue
            E.append(f"| {thr:.1f} | {r['det']:.3f} | {f2(r['mean_err'])} | "
                     f"{f3(r['iou'])} | {f3(r['loss'])} | {f3(r['excess'])} |")
        # Production orientation path (AutoCorrect agreement policy + PP-LCNet@0.90) vs classic-only.
        prod_ids = [i for i in ids if "prod_rotation" in cla[i]]
        E.append("\n## Orientation: production path (AutoCorrect agreement policy, neural-abstain gate @0.90)\n")
        if prod_ids:
            ok_p = sum(1 for i in prod_ids
                       if ori_correct_classic(gts[i]["orientation"], cla[i]["prod_rotation"]))
            cov_p = sum(1 for i in prod_ids if cla[i].get("prod_orientation_source") == "neural")
            ok_c = sum(1 for i in prod_ids if not cla_abstains(i) and
                       ori_correct_classic(gts[i]["orientation"], cla[i]["rotation"]))
            voted_c = sum(1 for i in prod_ids if not cla_abstains(i))
            acc_c = ok_c / voted_c if voted_c else float("nan")  # all-abstain classic: no rate to report
            E.append(f"n with prod fields: {len(prod_ids)} / {len(ids)}. "
                     f"PROD (agreement policy inside AutoCorrect): acc {ok_p / len(prod_ids):.3f} "
                     f"({ok_p}/{len(prod_ids)}), neural-coverage {cov_p / len(prod_ids):.3f} "
                     f"({cov_p}/{len(prod_ids)} voted neural). "
                     f"CLASSIC-only on the same images: acc {f3(acc_c)} "
                     f"({ok_c}/{voted_c}) at coverage {voted_c / len(prod_ids):.3f}.\n")
            E.append("| id | oriGT | classicRot | prodRot/prob/src | prodOk |")
            E.append("|---|---|---|---|---|")
            for i in prod_ids:
                ok = ori_correct_classic(gts[i]["orientation"], cla[i]["prod_rotation"])
                E.append(f"| {i} | {gts[i]['orientation']} | {cla[i]['rotation']} "
                         f"({cla[i]['orientation_reason']}) | {cla[i]['prod_rotation']} / "
                         f"{cla[i]['prod_orientation_probability']:.3f} / "
                         f"{cla[i]['prod_orientation_source']} | {'ok' if ok else 'MISS'} |")
        else:
            E.append("no prod_* fields (harness ran without ENTROPIA_ML_MODELS).\n")
        # PP-LCNet standalone threshold sweep on full image and on GT crop.
        E.append("\n## PP-LCNet threshold sweep (standalone; voted = prob >= thr)\n")
        E.append("| input | thr | acc | coverage | nVoted | meanProbOk | meanProbMiss |")
        E.append("|---|---|---|---|---|---|---|")
        for which in ["ori_full", "ori_crop"]:
            for thr in [0.5, 0.7, 0.8, 0.9, 0.95]:
                voted = [i for i in ids if neu[i][which]["prob"] >= thr]
                ok = [i for i in voted if (neu[i][which]["label"] == gts[i]["orientation"]
                                            if ori_sem == "pred==GT_label"
                                            else neu[i][which]["label"] == (-gts[i]["orientation"]) % 360)]
                miss = [i for i in voted if i not in ok]
                acc = len(ok) / len(voted) if voted else float("nan")
                mp = lambda js: (sum(neu[j][which]["prob"] for j in js) / len(js)) if js else float("nan")
                E.append(f"| {which} | {thr:.2f} | {acc:.3f} | {len(voted) / len(ids):.3f} | "
                         f"{len(voted)} | {mp(ok):.3f} | {mp(miss):.3f} |")
        # Correct-vs-wrong probability detail at the production threshold.
        E.append("\n## PP-LCNet probabilities at thr=0.90 (correct vs wrong)\n")
        E.append("| input | id | prob | pred | GT | verdict |")
        E.append("|---|---|---|---|---|---|")
        for which in ["ori_full", "ori_crop"]:
            for i in ids:
                p, pred = neu[i][which]["prob"], neu[i][which]["label"]
                good = (pred == gts[i]["orientation"] if ori_sem == "pred==GT_label"
                        else pred == (-gts[i]["orientation"]) % 360)
                if p >= 0.90:
                    E.append(f"| {which} | {i} | {p:.3f} | {pred} | "
                             f"{gts[i]['orientation']} | {'ok' if good else 'MISS'} |")
        # Per-image table. Quad ok = detected and IoU >= 0.90.
        E.append("\n## Per-image results (quad ok = detected and IoU >= 0.90)\n")
        E.append("| id | oriGT | classicQuad (det/conf/IoU) | classicOk | classicRot | "
                 "neuralConf/IoU | neuralOk | oriFull (pred/prob) | oriCrop (pred/prob) |")
        E.append("|---|---|---|---|---|---|---|---|---|")
        for i in ids:
            gt_ori = gts[i]["orientation"]
            cq = cla[i]["quad"]
            ciou = poly_metrics(gts[i]["corners"], cq, W, H)["iou"] if cq else float("nan")
            cok = cq is not None and ciou >= 0.90
            crot_ok = ori_correct_classic(gt_ori, cla[i]["rotation"])
            crot = f"{cla[i]['rotation']}{' (abs)' if cla_abstains(i) else ''}"
            nq, nc = neu[i]["quad"], neu[i]["confidence"]
            niou = poly_metrics(gts[i]["corners"], nq, W, H)["iou"]
            nok = nc >= 0.5 and niou >= 0.90
            E.append(f"| {i} | {gt_ori} | det={cq is not None} conf={cla[i]['confidence']:.2f} "
                     f"IoU={f3(ciou)} | {'ok' if cok else '--'} | {crot} "
                     f"{'ok' if crot_ok else 'MISS'} | conf={nc:.3f} IoU={f3(niou)} | "
                     f"{'ok' if nok else '--'} | {neu[i]['ori_full']['label']}/{neu[i]['ori_full']['prob']:.3f} "
                     f"{'ok' if ori_neural_correct(i) else 'MISS'} | "
                     f"{neu[i]['ori_crop']['label']}/{neu[i]['ori_crop']['prob']:.3f} "
                     f"{'ok' if ori_neural_correct(i, 'ori_crop') else 'MISS'} |")
        return E

    L = []
    L.append("# Phase-0 eval: CLASSIC vs NEURAL vs HYBRID (desktop proxy, no device)\n")
    L.append(f"Images: {len(ids)} synthetic (1280x960 PNG) + 2 public-domain scans reused as "
             "textures (`historical_texture`). Runtimes: onnxruntime 1.32 / OpenJDK 17 on x86-64 "
             "desktop CPU — NOT phone numbers (T8). Classic = `AutoCorrect.correct` + "
             "`PageOrientation` on <=800px detect / ~1600px refine decodes, focal null. "
             f"Neural = DocQuadNet-256 + PP-LCNet_x1_0_doc_ori. PP-LCNet semantics: {ori_sem} "
             f"(full-image acc {max(acc_eq, acc_inv):.3f} vs inverted {min(acc_eq, acc_inv):.3f}).\n")
    L.append("## Overall (neural @ conf>=0.5, H2 @ classic<0.60 -> neural>=0.5)\n")
    L.append("| method | det.rate | meanErr% | maxErr% | IoU | contentLoss | excessBG | oriAcc | oriCov |")
    L.append("|---|---|---|---|---|---|---|---|---|")
    for name, r in [("CLASSIC", cla_rows), ("CLASSIC-oracle-warp", ora_rows),
                    ("NEURAL", neu_rows), ("H1 thr=0.5", h1_rows(0.5)), ("H2", h2_rows)]:
        L.append(f"| {name} | {r['det']:.3f} | {f2(r['mean_err'])} | {f2(r['max_err'])} | "
                 f"{f3(r['iou'])} | {f3(r['loss'])} | {f3(r['excess'])} | {f3(r['ori_acc'])} | {r['ori_cov']:.3f} |")
    L.append("\ncorner errors are % of image diagonal. contentLoss = GT page area cut away (S6-critical). "
             "oriCov = fraction not abstaining (classic abstains unless confident).\n")
    L.append("## Per-subset quad quality (IoU / contentLoss / det.rate)\n")
    L.append("| subset | n | CLASSIC | NEURAL@0.5 | H2 |")
    L.append("|---|---|---|---|---|")
    for s in ["upright"] + SUBSETS:
        sids = subset_ids(s)
        if not sids:
            continue  # flag absent from this eval set (real photos lack synthetic flags)
        c = method_rows(cla_quad, lambda i: 0.0, lambda i: cla[i]["quad"] is not None,
                        lambda i: (False, False), sids)
        n_ = method_rows(neu_quad, lambda i: 0.0, lambda i: neu[i]["confidence"] >= 0.5,
                         lambda i: (False, False), sids)
        h_ = method_rows(h2_quad, lambda i: 0.0, lambda i: h2_quad(i) is not None,
                         lambda i: (False, False), sids)
        assert c is not None and n_ is not None and h_ is not None
        L.append(f"| {s} | {len(sids)} | {f3(c['iou'])} / {f3(c['loss'])} / {c['det']:.2f} | "
                 f"{f3(n_['iou'])} / {f3(n_['loss'])} / {n_['det']:.2f} | "
                 f"{f3(h_['iou'])} / {f3(h_['loss'])} / {h_['det']:.2f} |")
    L.append("\n## Orientation accuracy (GT = page rotation in image; classic correction must satisfy (GT+rot)%360==0)\n")
    L.append("| method | acc | coverage |")
    L.append("|---|---|---|")
    if ori_sem == "pred==GT_label":
        acc_crop = sum(1 for i in ids if neu[i]["ori_crop"]["label"] == gts[i]["orientation"]) / len(ids)
    else:
        acc_crop = sum(1 for i in ids if neu[i]["ori_crop"]["label"] == (-gts[i]["orientation"]) % 360) / len(ids)
    L.append(f"| CLASSIC (on own warp) | {f3(cla_rows['ori_acc'])} | {cla_rows['ori_cov']:.3f} |")
    L.append(f"| CLASSIC (oracle GT warp) | {f3(ora_rows['ori_acc'])} | {ora_rows['ori_cov']:.3f} |")
    L.append(f"| PP-LCNet full image (always) | {f3(neu_rows['ori_acc'])} | 1.000 |")
    L.append(f"| PP-LCNet GT crop | {acc_crop:.3f} | 1.000 |")
    ok_h = sum(1 for i in ids if (ori_correct_classic(gts[i]['orientation'], cla[i]['rotation'])
                                  if not cla_abstains(i) else ori_neural_correct(i))) / len(ids)
    L.append(f"| HYBRID classic-first + PP-LCNet on abstain | {ok_h:.3f} | 1.000 |")
    L.append("\n## DocQuad confidence sweep (H1 operating points)\n")
    L.append("| thr | det.rate | meanErr% | IoU | contentLoss |")
    L.append("|---|---|---|---|---|")
    for thr, r in sweep:
        L.append(f"| {thr:.1f} | {r['det']:.3f} | {f2(r['mean_err'])} | {f3(r['iou'])} | {f3(r['loss'])} |")
    L.append("\n## H1 detail (neural-first, classic fallback below thr)\n")
    L.append("| thr | det.rate | meanErr% | IoU | contentLoss |")
    L.append("|---|---|---|---|---|")
    for thr in [0.3, 0.5, 0.7]:
        r = h1_rows(thr)
        L.append(f"| {thr:.1f} | {r['det']:.3f} | {f2(r['mean_err'])} | {f3(r['iou'])} | {f3(r['loss'])} |")
    L.append("\n## Timings (desktop CPU mean ms/image; NOT phone numbers)\n")
    L.append("| stage | ms |")
    L.append("|---|---|")
    L.append(f"| DocQuad infer (256px) | {t_dq:.1f} |")
    L.append(f"| PP-LCNet ori x2 (full+crop) | {t_ori:.1f} |")
    L.append(f"| neural total (pre+infer+post, python) | {t_neu:.1f} |")
    L.append(f"| classic AutoCorrect.correct (JVM) | {t_cla:.1f} |")
    L.append(f"| classic oracle warp+orientation (JVM) | {t_oracle:.1f} |")
    L.append("\n## Caveats\n")
    L.append("- Synthetic pages + procedural backgrounds: cleaner edges and flatter lighting than "
             "real desk photos; absolute detection rates will drop on device photos.")
    L.append("- PNG eval set (javax.imageio is unavailable on the android.jar unit-test "
             "classpath, so the harness ships a minimal pure-JVM PNG reader); no JPEG "
             "recompression in the loop.")
    L.append("- Classic decode approximates `inSampleSize` by nearest subsampling (no smoothing), "
             "matching the plugin's power-of-two path for these 1280px images (stride 1).")
    L.append("- Finger occlusion is synthetic skin-colored geometry without texture/pores.")
    L.append("- PP-LCNet was trained on cropped pages; full-image scores are off-label use "
             f"(crop acc {acc_crop:.3f}).")
    if "--extra" in sys.argv[2:]:
        L.extend(extra_sections())
    (ev / "results.md").write_text("\n".join(L) + "\n")
    print("\n".join(L[:6]))
    print("... wrote results.md")
    return 0


if __name__ == "__main__":
    sys.exit(main())
