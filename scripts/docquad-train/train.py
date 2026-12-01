#!/usr/bin/env python3
"""Fine-tune DocQuadNet-256 with distillation from the current ORT (T16, S2/S5/S6).

Strategy (documented limitation): the shipped weights are an ORT flatbuffer
(`.ort`, magic `ORTM`), not ONNX protobuf, so there is no official ORT->ONNX
weight path to init a torch model directly. We fine-tune the *behavior* from
the current weights via teacher distillation:
  loss = supervised GT (corners + mask) + distill_w * match(teacher logits)
on a mix of real GT (spreads/hand-held) and procedural synthetic, with the
distillation term anchoring flat/single behavior to prevent forgetting.

Backbone inits from torchvision ImageNet (public weights) for convergence;
heads from scratch. The teacher is the production `.ort` (Apache-2.0).
"""
from __future__ import annotations

import argparse
import json
import random
from pathlib import Path

import cv2
import numpy as np
import torch
import torch.nn.functional as F
from PIL import Image

from model_docquad import DocQuadNet256
from synth import PageTextureBank, make_scene
from targets import LetterboxTransform, generate_corner_heatmaps_64, generate_mask_target_64

IN_SIZE = 256
TEACHER_PATH = Path("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")
DATA_DIR = Path("/tmp/entropia-ml/docquad-train/data")


def pil_letterbox_256(img: Image.Image) -> tuple[torch.Tensor, LetterboxTransform, tuple[int, int, int, int]]:
    w, h = img.size
    lb = LetterboxTransform.create(w, h, IN_SIZE, IN_SIZE)
    rw, rh = int(round(w * lb.scale)), int(round(h * lb.scale))
    small = img.resize((rw, rh), Image.BILINEAR)
    canvas = Image.new("RGB", (IN_SIZE, IN_SIZE), (0, 0, 0))
    px, py = int(round(lb.offset_x)), int(round(lb.offset_y))
    canvas.paste(small, (px, py))
    a = np.asarray(canvas, np.float32) / 255.0
    t = torch.from_numpy(a.transpose(2, 0, 1)).to(torch.float32)
    return t, lb, (rw, rh, px, py)


def load_photos(data_dir: Path | None = None) -> tuple[list[dict], dict[str, dict]]:
    dd = Path(data_dir) if data_dir else DATA_DIR
    photos = json.loads((dd / "photos.json").read_text())
    by_id = {p["id"]: p for p in photos}
    return photos, by_id


class RealSet(torch.utils.data.Dataset):
    def __init__(self, ids: list[str], by_id: dict, sigma: float = 2.0):
        self.ids = list(ids)
        self.by_id = by_id
        self.sigma = sigma
        # T24: real targets are FIXED (same photos every epoch), so
        # precompute once (~160 ms/photo for the mask polygon loop).
        # Same samples and losses as before, no recipe change.
        self.items: list[dict] = []
        for pid in self.ids:
            p = by_id[pid]
            with Image.open(p["png"]) as im:
                im = im.convert("RGB")
                x, lb, _ = pil_letterbox_256(im)
            corners_src = np.array(p["corners"], np.float64)
            c256 = np.clip(lb.forward(corners_src), 0.0, 255.0).astype(np.float32)
            hm = generate_corner_heatmaps_64(c256, self.sigma)
            mk = generate_mask_target_64(c256).astype(np.float32)
            self.items.append({"x": x, "corner": torch.from_numpy(hm),
                               "mask": torch.from_numpy(mk).unsqueeze(0), "pid": pid,
                               "corners_src": corners_src, "w": p["w"], "h": p["h"],
                               "lb": lb})
        print(f"real precomputed: {len(self.items)} photos", flush=True)

    def __len__(self) -> int:
        return len(self.items)

    def __getitem__(self, i: int) -> dict:
        return self.items[int(i)]


class RealSetWithCache(RealSet):
    """RealSet + cached teacher logits (no ORT call at train time)."""
    def __init__(self, ids, by_id, cache: dict, sigma: float = 2.0):
        super().__init__(ids, by_id, sigma)
        for d in self.items:
            t = cache[d["pid"]]
            d["tcorner"] = t["corner"]
            d["tmask"] = t["mask"]
            d["cached"] = True


class SynthSet(torch.utils.data.Dataset):
    def __init__(self, bank: PageTextureBank, n: int, seed: int, sigma: float = 2.0):
        self.bank = bank
        self.n = n
        self.seed = seed
        self.sigma = sigma

    def __len__(self) -> int:
        return self.n

    def __getitem__(self, i: int) -> dict:
        rng = random.Random(self.seed + int(i) * 7919)
        s = make_scene(rng, self.bank)
        im = Image.fromarray((np.clip(s.scene, 0, 1) * 255).astype(np.uint8))
        x, lb, _ = pil_letterbox_256(im)
        c256 = np.clip(lb.forward(s.quad.astype(np.float64)), 0.0, 255.0).astype(np.float32)
        hm = generate_corner_heatmaps_64(c256, self.sigma)
        mk = generate_mask_target_64(c256).astype(np.float32)
        return {"x": x, "corner": torch.from_numpy(hm),
                "mask": torch.from_numpy(mk).unsqueeze(0), "cached": False,
                "tcorner": None, "tmask": None}


def collate(batch: list[dict]) -> dict:
    out = {"x": torch.stack([b["x"] for b in batch]),
           "corner": torch.stack([b["corner"] for b in batch]),
           "mask": torch.stack([b["mask"] for b in batch]),
           "cached": torch.tensor([bool(b.get("cached")) for b in batch])}
    if out["cached"].any():
        tc = [b["tcorner"] if b.get("cached") else torch.zeros(4, 64, 64) for b in batch]
        tm = [b["tmask"] if b.get("cached") else torch.zeros(1, 64, 64) for b in batch]
        out["tcorner"] = torch.stack(tc)
        out["tmask"] = torch.stack(tm)
    else:
        out["tcorner"] = None
        out["tmask"] = None
    return out


class Teacher:
    def __init__(self, onnx_path: Path | str | None = None):
        import onnxruntime as ort
        so = ort.SessionOptions()
        so.log_severity_level = 3
        self.sess = ort.InferenceSession(str(onnx_path or TEACHER_PATH), so,
                                         providers=["CPUExecutionProvider"])

    def logits(self, x: torch.Tensor) -> tuple[torch.Tensor, torch.Tensor]:
        import numpy as np
        xa = x.detach().cpu().numpy().astype(np.float32)
        # The shipped .ort has fixed batch 1 (no dynamic axes): run one by one.
        hs, ms = [], []
        for i in range(len(xa)):
            h, m = self.sess.run(["corner_heatmaps", "mask_logits"],
                                  {"input": xa[i:i + 1]})
            hs.append(h)
            ms.append(m)
        hc = np.concatenate(hs, axis=0)
        mc = np.concatenate(ms, axis=0)
        return (torch.from_numpy(hc).to(x.device), torch.from_numpy(mc).to(x.device))


def corner_mae_px(pred_logits: torch.Tensor, items: list[dict]) -> float:
    b = pred_logits.shape[0]
    flat = pred_logits.detach().cpu().reshape(b, 4, -1).argmax(-1)
    py, px = (flat // 64).float(), (flat % 64).float()
    pred64 = torch.stack([px + 0.5, py + 0.5], -1).numpy() * 4.0
    tot, n = 0.0, 0
    for i, it in enumerate(items):
        lb: LetterboxTransform = it["lb"]
        pred_src = lb.inverse(pred64[i])
        gt = np.asarray(it["corners_src"], np.float64)
        tot += float(np.abs(pred_src - gt).sum())
        n += 8
    return tot / max(1, n)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--fold", type=int, required=True)
    ap.add_argument("--epochs", type=int, default=25)
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--lr", type=float, default=2e-4)
    ap.add_argument("--synth-per-epoch", type=int, default=1500)
    ap.add_argument("--real-repeat", type=int, default=8)
    ap.add_argument("--distill-w", type=float, default=0.3)
    ap.add_argument("--distill-corner-w", type=float, default=None,
                    help="T17a: distill weight on corner heatmaps (heatmap peaks "
                    "carry the confidence collapse; default = --distill-w)")
    ap.add_argument("--distill-mask-w", type=float, default=None,
                    help="T17a: distill weight on the mask head "
                    "(shape anchor against forgetting; default = --distill-w)")
    ap.add_argument("--data-dir", type=str, default=str(DATA_DIR),
                    help="photo index dir (T17 user GT: data_user)")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--out", type=str, default="")
    ap.add_argument("--resume", action="store_true",
                    help="resume from out/checkpoints/last.pt (model+optimizer+epoch)")
    ap.add_argument("--workers", type=int, default=8,
                    help="T24: dataloader workers (synth scenes ~130 ms each)")
    ap.add_argument("--teacher-cache", type=str, default="",
                    help="runs/teacher_cache.pt with cached ORT logits for real photos")
    ap.add_argument("--init-from", type=str, default="",
                    help="T24: init weights from a torch checkpoint (fine-tune "
                    "from v3 release_v3/weights.pt); falls back to ImageNet "
                    "backbone init when empty")
    ap.add_argument("--all-data", action="store_true",
                    help="train on ALL photos (release model); validates on train")
    args = ap.parse_args()

    torch.manual_seed(args.seed)
    np.random.seed(args.seed)
    random.seed(args.seed)
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"device={device}", flush=True)

    _, by_id = load_photos(Path(args.data_dir))
    if args.all_data:
        train_ids = list(by_id.keys())
        val_ids = list(by_id.keys())
        print(f"all-data: train={len(train_ids)} val={len(val_ids)} (release)", flush=True)
    else:
        fold_ids = json.loads((Path(args.data_dir) / f"fold{args.fold}.json").read_text())
        fold_set = set(fold_ids)
        train_ids = [pid for pid in by_id if pid not in fold_set]
        val_ids = [pid for pid in by_id if pid in fold_set]
        print(f"fold{args.fold}: train={len(train_ids)} val={len(val_ids)}", flush=True)

    out_dir = Path(args.out) if args.out else Path(
        f"/tmp/entropia-ml/docquad-train/runs/fold{args.fold}")
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "checkpoints").mkdir(parents=True, exist_ok=True)

    train_photos = [by_id[pid] for pid in train_ids]
    bank = PageTextureBank(train_photos)
    print(f"texture bank: {len(bank)} interiors", flush=True)

    tcache = None
    if args.teacher_cache:
        tcache = torch.load(str(Path(args.teacher_cache)), map_location="cpu")
        print(f"teacher cache: {len(tcache)} photos", flush=True)
    real_ds = RealSetWithCache(train_ids, by_id, tcache) if tcache else RealSet(train_ids, by_id)
    val_ds = RealSet(val_ids, by_id)
    teacher = Teacher()

    # Backbone from public ImageNet weights (torchvision) for convergence.
    import torchvision
    model = DocQuadNet256(backbone="large", fpn_channels=96)
    backbone_from_imagenet = True
    if args.init_from:
        obj0 = torch.load(str(Path(args.init_from)), map_location="cpu")
        model.load_state_dict(obj0["model_state"]
                              if "model_state" in obj0 else obj0, strict=True)
        print(f"init: weights from {args.init_from}", flush=True)
        backbone_from_imagenet = False
    if backbone_from_imagenet:
        try:
            ref = torchvision.models.mobilenet_v3_large(
                weights=torchvision.models.MobileNet_V3_Large_Weights.IMAGENET1K_V1)
            model.backbone_features.load_state_dict(ref.features.state_dict(), strict=False)
            print("backbone: ImageNet init", flush=True)
        except Exception as e:
            print(f"backbone: random init ({e})", flush=True)
    model = model.to(device)
    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)

    gen = torch.Generator()
    gen.manual_seed(args.seed)
    val_loader = torch.utils.data.DataLoader(val_ds, batch_size=16, shuffle=False,
                                             collate_fn=lambda b: (
                                                 collate(b),
                                                 [{"lb": x["lb"], "corners_src": x["corners_src"]} for x in b]))

    best_mae: float | None = None
    start_epoch = 1
    log_path = out_dir / "metrics.jsonl"
    if args.resume:
        last = out_dir / "checkpoints" / "last.pt"
        if last.is_file():
            obj = torch.load(str(last), map_location="cpu")
            model.load_state_dict(obj["model_state"], strict=True)
            try:
                opt.load_state_dict(obj["opt_state"])
            except Exception as e:
                print(f"resume: optimizer state not restored ({e}), re-init kept", flush=True)
            start_epoch = int(obj.get("epoch", 0)) + 1
            print(f"resume: loaded {last} epoch={obj.get('epoch')} -> start_epoch={start_epoch}", flush=True)
            if log_path.is_file():
                try:
                    seen = None
                    for line in log_path.read_text().splitlines():
                        if line.strip():
                            v = json.loads(line).get("val_mae_px")
                            if v is not None and (seen is None or float(v) < seen):
                                seen = float(v)
                    best_mae = seen
                except Exception:
                    best_mae = None
        else:
            print(f"resume: no checkpoint at {last}, starting fresh", flush=True)
    log_mode = "a" if (args.resume and log_path.is_file()) else "w"
    with log_path.open(log_mode) as log:
        for epoch in range(start_epoch, args.epochs + 1):
            model.train()
            synth_ds = SynthSet(bank, args.synth_per_epoch, seed=args.seed * 1000 + epoch)
            # Mix: repeated real + fresh synthetic each epoch.
            real_rep = torch.utils.data.ConcatDataset([real_ds] * args.real_repeat)
            mixed = torch.utils.data.ConcatDataset([real_rep, synth_ds])
            loader = torch.utils.data.DataLoader(mixed, batch_size=args.batch, shuffle=True,
                                                 num_workers=args.workers, collate_fn=collate,
                                                 generator=gen)
            s_cor = s_msk = s_dis = s_tot = 0.0
            nb = 0
            for batch in loader:
                x = batch["x"].to(device)
                tc = batch["corner"].to(device)
                tm = batch["mask"].to(device)
                out = model(x)
                l_cor = F.binary_cross_entropy_with_logits(out.corner_heatmaps, tc)
                l_msk = F.binary_cross_entropy_with_logits(out.mask_logits, tm)
                # Distillation: cached ORT logits for real samples, live ORT
                # only for synthetic ones (shipped .ort is batch-1 fixed).
                with torch.no_grad():
                    is_cached = batch["cached"]  # CPU bool mask
                    th_full = torch.empty_like(out.corner_heatmaps).cpu()
                    tm_full = torch.empty_like(out.mask_logits).cpu()
                    if is_cached.any():
                        th_full[is_cached] = batch["tcorner"][is_cached]
                        tm_full[is_cached] = batch["tmask"][is_cached]
                    if (~is_cached).any():
                        th_s, tm_s = teacher.logits(x[~is_cached])
                        th_full[~is_cached] = th_s.cpu()
                        tm_full[~is_cached] = tm_s.cpu()
                    th_full = th_full.to(device)
                    tm_full = tm_full.to(device)
                wc = args.distill_corner_w if args.distill_corner_w is not None else args.distill_w
                wm = args.distill_mask_w if args.distill_mask_w is not None else args.distill_w
                l_dis_c = F.binary_cross_entropy_with_logits(out.corner_heatmaps, th_full.sigmoid())
                l_dis_m = F.binary_cross_entropy_with_logits(out.mask_logits, tm_full.sigmoid())
                l_dis = (wc * l_dis_c + wm * l_dis_m) / 2.0
                loss = l_cor + l_msk + l_dis
                opt.zero_grad(set_to_none=True)
                loss.backward()
                opt.step()
                s_cor += float(l_cor.item())
                s_msk += float(l_msk.item())
                s_dis += float(l_dis.item())
                s_tot += float(loss.item())
                nb += 1
            # Validation (real held-out only, no teacher).
            model.eval()
            v_cor = v_msk = v_mae = 0.0
            vnb = 0
            with torch.no_grad():
                for b, meta in val_loader:
                    x = b["x"].to(device)
                    tc, tm = b["corner"].to(device), b["mask"].to(device)
                    out = model(x)
                    v_cor += float(F.binary_cross_entropy_with_logits(out.corner_heatmaps, tc).item())
                    v_msk += float(F.binary_cross_entropy_with_logits(out.mask_logits, tm).item())
                    v_mae += corner_mae_px(out.corner_heatmaps, meta)
                    vnb += 1
            v_mae /= max(1, vnb)
            rec = {"epoch": epoch, "train_loss": s_tot / max(1, nb),
                   "train_corner": s_cor / max(1, nb), "train_mask": s_msk / max(1, nb),
                   "train_distill": s_dis / max(1, nb),
                   "val_corner": v_cor / max(1, vnb), "val_mask": v_msk / max(1, vnb),
                   "val_mae_px": v_mae}
            log.write(json.dumps(rec) + "\n")
            log.flush()
            print(f"fold{args.fold} epoch{epoch:02d} train={rec['train_loss']:.4f} "
                  f"val_mae={v_mae:.2f}px", flush=True)
            ckpt = {"epoch": epoch, "model_state": {k: v.cpu() for k, v in model.state_dict().items()},
                    "opt_state": opt.state_dict(),
                    "config": {"backbone": "large", "fpn_channels": 96, "sigma": 2.0}}
            torch.save(ckpt, out_dir / "checkpoints" / "last.pt")
            if best_mae is None or v_mae < best_mae:
                best_mae = v_mae
                torch.save(ckpt, out_dir / "checkpoints" / "best.pt")
    print(f"fold{args.fold} best val MAE: {best_mae:.2f}px", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
