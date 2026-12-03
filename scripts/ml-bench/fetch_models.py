#!/usr/bin/env python3
"""Fetch candidate model weights pinned by revision and write a manifest.

Phase 0 tool for docs/research/2026-11-modelos-neuronales-locales.md. It never
writes into the repository: the output directory is an argument (use a scratch
directory). Each entry records the upstream URL, pinned revision, byte size and
sha256, so the app catalog can be built from measured values only.

Usage: python3 -I fetch_models.py <out_dir> [<makeacopy_clone>]
"""
from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import urllib.request
from pathlib import Path

HF = "https://huggingface.co"

# (id, hf repo, files)
HF_MODELS = [
    ("pp-lcnet-doc-ori", "PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx", ["inference.onnx", "inference.yml"]),
    ("pp-lcnet-textline-ori", "PaddlePaddle/PP-LCNet_x0_25_textline_ori_onnx", ["inference.onnx", "inference.yml"]),
    ("pp-ocrv6-tiny-det", "PaddlePaddle/PP-OCRv6_tiny_det_onnx", ["inference.onnx", "inference.yml"]),
    ("pp-ocrv6-tiny-rec", "PaddlePaddle/PP-OCRv6_tiny_rec_onnx", ["inference.onnx", "inference.yml"]),
    ("pp-ocrv5-mobile-det", "PaddlePaddle/PP-OCRv5_mobile_det_onnx", ["inference.onnx", "inference.yml"]),
    ("pp-doclayout-s", "PaddlePaddle/PP-DocLayout-S_onnx", ["inference.onnx", "inference.yml"]),
    ("uvdoc", "PaddlePaddle/UVDoc_onnx", ["inference.onnx", "inference.yml"]),
    # T30-B S4/S8: grid-exposing UVDoc for the automatic flatten
    # (frozen A7 variant). Pinned by revision in the app catalog
    # (`ModelCatalog` uvdoc@8d5f0e6, file `uvdoc-grid-entropia.onnx`).
    ("uvdoc-grid-entropia", "agusnieto77/uvdoc-grid-entropia", ["uvdoc-grid-entropia.onnx"]),
]

GH_FILES = [
    ("silero-vad-v5", "https://github.com/snakers4/silero-vad/raw/refs/tags/v5.0/files/silero_vad.onnx", "silero_vad.onnx", "v5.0"),
    ("silero-vad-v4", "https://github.com/snakers4/silero-vad/raw/refs/tags/v4.0/files/silero_vad.onnx", "silero_vad.onnx", "v4.0"),
]

MAKEACOPY_FILES = [
    ("docquadnet-256", "app/src/main/assets/docquad/docquadnet256_trained_opset17.ort"),
    ("docquadnet-256", "app/src/main/assets/docquad/docquadnet256_trained_opset17.required_operators.config"),
    ("pp-ocrv5-latin-rec-ort", "app/src/main/assets/paddleocr/v5/latin_PP-OCRv5_mobile_rec.ort"),
    ("pp-ocrv5-det-ort", "app/src/main/assets/paddleocr/v5/det.ort"),
]


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def get_json(url: str) -> dict:
    req = urllib.request.Request(url, headers={"User-Agent": "entropia-ml-bench"})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)


def download(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists():
        return
    tmp = dest.with_suffix(dest.suffix + ".part")
    req = urllib.request.Request(url, headers={"User-Agent": "entropia-ml-bench"})
    with urllib.request.urlopen(req, timeout=300) as r, tmp.open("wb") as f:
        while chunk := r.read(1 << 20):
            f.write(chunk)
    tmp.rename(dest)


def entry(model_id: str, url: str, revision: str, license_: str, path: Path, out: Path) -> dict:
    return {
        "id": model_id,
        "file": str(path.relative_to(out)),
        "url": url,
        "revision": revision,
        "license": license_,
        "bytes": path.stat().st_size,
        "sha256": sha256(path),
    }


def main() -> int:
    out = Path(sys.argv[1]).resolve()
    clone = Path(sys.argv[2]).resolve() if len(sys.argv) > 2 else None
    out.mkdir(parents=True, exist_ok=True)
    manifest: list[dict] = []
    errors: list[str] = []

    for model_id, repo, files in HF_MODELS:
        try:
            meta = get_json(f"{HF}/api/models/{repo}")
        except Exception as e:  # noqa: BLE001 - report and continue
            errors.append(f"{repo}: {e}")
            continue
        rev = meta.get("sha", "")
        lic = (meta.get("cardData") or {}).get("license", "unknown")
        names = {s["rfilename"] for s in meta.get("siblings", [])}
        for name in files:
            if name not in names:
                errors.append(f"{repo}: missing {name} (has {sorted(names)})")
                continue
            url = f"{HF}/{repo}/resolve/{rev}/{name}"
            dest = out / model_id / name
            try:
                download(url, dest)
                manifest.append(entry(model_id, url, rev, lic, dest, out))
            except Exception as e:  # noqa: BLE001
                errors.append(f"{url}: {e}")

    for model_id, url, name, rev in GH_FILES:
        dest = out / model_id / name
        try:
            download(url, dest)
            manifest.append(entry(model_id, url, rev, "MIT", dest, out))
        except Exception as e:  # noqa: BLE001
            errors.append(f"{url}: {e}")

    if clone:
        head = subprocess.run(["git", "-C", str(clone), "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
        for model_id, rel in MAKEACOPY_FILES:
            dest = out / model_id / Path(rel).name
            if not dest.exists():
                dest.parent.mkdir(parents=True, exist_ok=True)
                blob = subprocess.run(["git", "-C", str(clone), "show", f"HEAD:{rel}"], capture_output=True)
                if blob.returncode != 0:
                    errors.append(f"makeacopy {rel}: {blob.stderr.decode()[:200]}")
                    continue
                dest.write_bytes(blob.stdout)
            url = f"https://github.com/egdels/makeacopy/raw/{head}/{rel}"
            manifest.append(entry(model_id, url, head, "Apache-2.0", dest, out))

    (out / "manifest.json").write_text(json.dumps({"models": manifest, "errors": errors}, indent=2))
    for m in manifest:
        print(f"{m['id']:24} {m['bytes']:>11,} {m['sha256'][:12]} {m['file']}")
    for e in errors:
        print("ERROR", e)
    return 0


if __name__ == "__main__":
    sys.exit(main())
