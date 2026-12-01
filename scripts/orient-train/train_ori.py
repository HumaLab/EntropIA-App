#!/usr/bin/env python3
"""Fine-tune PP-LCNet doc-ori on user warped page crops (T24, S5/S6/S8).

Data: warped upright page crops from /tmp/entropia-ml/orient-train/
labels_warped.json (219 train photos; AGN 1919 NEVER used here).
Each sample: GT ordered quad -> perspective warp (cv2, edge-length size)
-> rotate upright by rot_warped. Per-epoch augmentation: uniform random
extra quarter-turn r (label = r, since the base crop is upright).

Preprocessing mirrors DocOrientationClassifier.preprocess exactly:
PIL-BILINEAR resize (short side 256), center 224 crop, 1/255, ImageNet
normalize RGB. Labels: model convention (rotation-in-image) 0/90/180/270.

Model: scripts/orient-train/model_pplcnet.py replica, weights transferred
from the shipped Apache-2.0 ONNX (parity 3.6e-7). Fine-tune all layers,
AdamW lr 1e-4, 40 epochs, batch 64, CrossEntropy. 5-fold CV by photo
(folds from docquad-train/data_v4, same held-out photos as corners v4);
--all-data for the release candidate. CPU-friendly (tiny model).

Exports: --export-onnx writes opset-17 ONNX with the same I/O contract
(input `x` [N,3,224,224], output `fetch_name_0` [N,4] softmax probs).

English code/comments. No app code changes.
"""
from __future__ import annotations

import argparse
import json
import random
from pathlib import Path

import cv2
import numpy as np
import torch
import torch.nn.functional as Ftn
from PIL import Image

from model_pplcnet import PPLCNetDocOri, load_from_onnx

LABELS = Path("/tmp/entropia-ml/orient-train/labels_warped.json")
FOLDS = Path("/tmp/entropia-ml/docquad-train/data_v4")
SHIPPED = "/tmp/entropia-ml/models/pp-lcnet-doc-ori/inference.onnx"
OUT_DIR = Path("/tmp/entropia-ml/orient-train")

MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)
LABELS4 = [0, 90, 180, 270]


def warp_upright(png: str, ordered: list, rot_warped: int) -> np.ndarray:
    img = cv2.imread(png, cv2.IMREAD_COLOR)
    assert img is not None, png
    q = np.array(ordered, np.float32)
    top = float(np.linalg.norm(q[1] - q[0]))
    bot = float(np.linalg.norm(q[2] - q[3]))
    lef = float(np.linalg.norm(q[3] - q[0]))
    rig = float(np.linalg.norm(q[2] - q[1]))
    W = max(2, int(round(max(top, bot))))
    H = max(2, int(round(max(lef, rig))))
    dst = np.array([[0, 0], [W, 0], [W, H], [0, H]], np.float32)
    m = cv2.getPerspectiveTransform(q, dst)
    w = cv2.warpPerspective(img, m, (W, H), flags=cv2.INTER_LINEAR,
                            borderMode=cv2.BORDER_REPLICATE)
    r = rot_warped % 360
    if r == 90:
        w = cv2.rotate(w, cv2.ROTATE_90_CLOCKWISE)
    elif r == 180:
        w = cv2.rotate(w, cv2.ROTATE_180)
    elif r == 270:
        w = cv2.rotate(w, cv2.ROTATE_90_COUNTERCLOCKWISE)
    return w


def ori_input(bgr: np.ndarray) -> torch.Tensor:
    rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)
    h, w = rgb.shape[:2]
    s = 256.0 / min(h, w)
    sw, sh = max(1, int(round(w * s))), max(1, int(round(h * s)))
    small = np.asarray(Image.fromarray(rgb).resize((sw, sh), Image.BILINEAR),
                                                  dtype=np.float32) / 255.0
    left, top = (sw - 224) // 2, (sh - 224) // 2
    crop = small[top:top + 224, left:left + 224, :]
    norm = (crop - MEAN) / STD
    return torch.from_numpy(norm.transpose(2, 0, 1)).float()


def rot90cw(bgr: np.ndarray, r: int) -> np.ndarray:
    r = r % 360
    if r == 0:
        return bgr
    if r == 90:
        return cv2.rotate(bgr, cv2.ROTATE_90_CLOCKWISE)
    if r == 180:
        return cv2.rotate(bgr, cv2.ROTATE_180)
    return cv2.rotate(bgr, cv2.ROTATE_90_COUNTERCLOCKWISE)


def load_items() -> dict[str, dict]:
    return json.loads(LABELS.read_text())


def fold_ids(fold: int) -> set[str]:
    return set(json.loads((FOLDS / f"fold{fold}.json").read_text()))


def corner_id(key: str) -> str:
    """Orient label key -> data_v4 corner-fold id."""
    if key.startswith("agn1917:"):
        return "1917:" + key.split(":", 1)[1]
    if key.startswith("agn1918:"):
        return "1918:" + key.split(":", 1)[1]
    return key


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fold", type=int, required=True)
    ap.add_argument("--epochs", type=int, default=40)
    ap.add_argument("--batch", type=int, default=64)
    ap.add_argument("--lr", type=float, default=1e-4)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--out", type=str, default="")
    ap.add_argument("--all-data", action="store_true")
    ap.add_argument("--export-onnx", type=str, default="")
    args = ap.parse_args()

    items = load_items()
    train_keys = [k for k in items if not k.startswith("agn1919:")]
    assert len(train_keys) == 219, len(train_keys)
    if args.all_data:
        tr, va = train_keys, list(train_keys)
    else:
        held = fold_ids(args.fold)
        tr = [k for k in train_keys if corner_id(k) not in held]
        va = [k for k in train_keys if corner_id(k) in held]
        assert len(tr) + len(va) == len(train_keys), (len(tr), len(va))
    print(f"train={len(tr)} val={len(va)}", flush=True)

    # Pre-warp upright base crops once (fast; ~219 warps).
    base: dict[str, np.ndarray] = {}
    for k in train_keys:
        L = items[k]
        base[k] = warp_upright(L["png"], L["ordered"], L["rot_warped"])
    print("warps cached", flush=True)

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"device={device}", flush=True)
    model = PPLCNetDocOri()
    load_from_onnx(model, SHIPPED)
    model = model.to(device)
    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)

    out = Path(args.out) if args.out else OUT_DIR / f"ori_fold{args.fold}"
    out.mkdir(parents=True, exist_ok=True)
    log = (out / "metrics.jsonl").open("w")
    best_acc, best_state = -1.0, None

    rng = random.Random(args.seed)
    for epoch in range(1, args.epochs + 1):
        model.train()
        # Fresh uniform quarter-turn per sample per epoch (balances classes).
        order = tr[:]
        rng.shuffle(order)
        tot, nb = 0.0, 0
        for i in range(0, len(order), args.batch):
            chunk = order[i:i + args.batch]
            xs, ys = [], []
            for k in chunk:
                r = rng.choice([0, 1, 2, 3])
                xs.append(ori_input(rot90cw(base[k], r * 90)))
                ys.append(r)
            xb = torch.stack(xs).to(device)
            yb = torch.tensor(ys, dtype=torch.long, device=device)
            opt.zero_grad(set_to_none=True)
            probs = model(xb)
            loss = Ftn.cross_entropy(torch.log(probs.clamp_min(1e-9)), yb)
            loss.backward()
            opt.step()
            tot += float(loss.item())
            nb += 1
        # Validation: all four turns, deterministic.
        model.eval()
        correct, total, conf_ok, conf_tot = 0, 0, 0, 0
        confs_right, confs_wrong = [], []
        with torch.no_grad():
            for i in range(0, len(va), args.batch):
                chunk = va[i:i + args.batch]
                xs, ys = [], []
                for k in chunk:
                    for r in range(4):
                        xs.append(ori_input(rot90cw(base[k], r * 90)))
                        ys.append(r)
                xb = torch.stack(xs).to(device)
                probs = model(xb)
                pred = probs.argmax(-1).cpu().numpy()
                conf = probs.max(-1).values.cpu().numpy()
                for p, y, c in zip(pred, ys, conf):
                    total += 1
                    if int(p) == int(y):
                        correct += 1
                        confs_right.append(float(c))
                    else:
                        confs_wrong.append(float(c))
                    if float(c) >= 0.85:
                        conf_tot += 1
                        if int(p) == int(y):
                            conf_ok += 1
        acc = correct / max(1, total)
        rec = {"epoch": epoch, "train_loss": tot / max(1, nb), "val_acc": acc,
               "val_cov85": conf_tot / max(1, total),
               "val_acc85": (conf_ok / conf_tot) if conf_tot else 0.0,
               "mean_conf_right": float(np.mean(confs_right)) if confs_right else 0.0,
               "mean_conf_wrong": float(np.mean(confs_wrong)) if confs_wrong else 0.0}
        log.write(json.dumps(rec) + "\n")
        log.flush()
        print(f"fold{args.fold} epoch{epoch:02d} loss={rec['train_loss']:.4f} "
              f"acc={acc:.3f} cov85={rec['val_cov85']:.3f} "
              f"acc85={rec['val_acc85']:.3f}", flush=True)
        if acc > best_acc:
            best_acc = acc
            best_state = {k: v.cpu() for k, v in model.state_dict().items()}
    torch.save({"state": best_state, "acc": best_acc}, out / "best.pt")
    print(f"fold{args.fold} best val acc: {best_acc:.3f}", flush=True)

    if args.export_onnx:
        m2 = PPLCNetDocOri()
        obj = torch.load(str(out / "best.pt"), map_location="cpu")
        m2.load_state_dict(obj["state"], strict=True)
        m2.eval()
        dummy = torch.zeros(1, 3, 224, 224)
        torch.onnx.export(m2, dummy, args.export_onnx, dynamo=False,
                          input_names=["x"], output_names=["fetch_name_0"],
                          opset_version=17, do_constant_folding=True,
                          dynamic_axes={"x": {0: "N"}})
        import onnxruntime as ort
        so = ort.SessionOptions()
        so.log_severity_level = 3
        sess = ort.InferenceSession(args.export_onnx, so,
                                    providers=["CPUExecutionProvider"])
        rng2 = np.random.default_rng(0)
        xa = rng2.random((2, 3, 224, 224), dtype=np.float32)
        with torch.no_grad():
            pt = m2(torch.from_numpy(xa)).numpy()
        (oo,) = sess.run(["fetch_name_0"], {"x": xa})
        print(f"parity max={float(np.abs(pt - oo).max()):.2e}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
