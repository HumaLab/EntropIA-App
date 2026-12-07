#!/usr/bin/env python3
"""Fetch (or verify) the T38 OCR candidate models, pinned by revision.

Reuses the ml-bench conventions from ../fetch_models.py: Hugging Face
`PaddlePaddle/<name>_onnx` repos, pinned revision, sha256 + byte size recorded.
The latin v5 rec `.ort` + dict come from the makeacopy clone (same source the
research doc records), extracted with `git show` so no extra download is needed.

Writes /tmp/entropia-ml/ocr/models.json (manifest). Model files live in
/tmp/entropia-ml/models (existing store); the latin dict is extracted next to
the manifest. Idempotent: existing files are verified, not re-downloaded.

Usage: python3 -I scripts/ml-bench/ocr/fetch_ocr_models.py <makeacopy_clone>
"""
from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import urllib.request
from pathlib import Path

HF = "https://huggingface.co"
OCR_DIR = Path("/tmp/entropia-ml/ocr")
MODELS_DIR = Path("/tmp/entropia-ml/models")
UA = {"User-Agent": "entropia-ml-bench"}

# (dir, HF repo, pinned revision, files)
HF_MODELS = [
    ("pp-ocrv6-tiny-det", "PaddlePaddle/PP-OCRv6_tiny_det_onnx",
     "2ba1506c0380b8f0b03dd142459aac66d4421f6c", ["inference.onnx", "inference.yml"]),
    ("pp-ocrv6-small-det", "PaddlePaddle/PP-OCRv6_small_det_onnx",
     "28fe5895c24fd108c19eb3e8479f4ab385fbfc62", ["inference.onnx", "inference.yml"]),
    ("pp-ocrv6-tiny-rec", "PaddlePaddle/PP-OCRv6_tiny_rec_onnx",
     "2612ab37152ae0a677521bae4e1e3d4fb4cf7c30", ["inference.onnx", "inference.yml"]),
    ("pp-ocrv6-small-rec", "PaddlePaddle/PP-OCRv6_small_rec_onnx",
     "b8f84f0b80c529de40b4fbb3544b84fa7233a513", ["inference.onnx", "inference.yml"]),
    ("pp-ocrv5-mobile-det", "PaddlePaddle/PP-OCRv5_mobile_det_onnx",
     "e6f4fa85f00e168c862bc462aebca69eef9b3d3d", ["inference.onnx", "inference.yml"]),
    ("pp-lcnet-textline-ori", "PaddlePaddle/PP-LCNet_x0_25_textline_ori_onnx",
     "aea1f18d97338aaf84b463f90192f2820524a00a", ["inference.onnx", "inference.yml"]),
]

# (asset path inside the makeacopy clone, dest name)
MAKEACOPY_FILES = [
    ("app/src/main/assets/paddleocr/v5/latin_PP-OCRv5_mobile_rec.ort",
     "latin_PP-OCRv5_mobile_rec.ort"),
    ("app/src/main/assets/paddleocr/v5/latin_PP-OCRv5_mobile_rec_dict.txt",
     "latin_PP-OCRv5_mobile_rec_dict.txt"),
]


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def get_json(url: str) -> dict:
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.load(r)


def download(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists():
        return
    tmp = dest.with_suffix(dest.suffix + ".part")
    req = urllib.request.Request(url, headers=UA)
    with urllib.request.urlopen(req, timeout=600) as r, tmp.open("wb") as f:
        while chunk := r.read(1 << 20):
            f.write(chunk)
    tmp.rename(dest)


def main() -> int:
    clone = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else None
    OCR_DIR.mkdir(parents=True, exist_ok=True)
    manifest: list[dict] = []
    errors: list[str] = []

    for model_id, repo, rev, files in HF_MODELS:
        try:
            meta = get_json(f"{HF}/api/models/{repo}")
        except Exception as e:  # noqa: BLE001
            errors.append(f"{repo}: {e}")
            continue
        if meta.get("sha") != rev:
            errors.append(f"{repo}: HEAD moved {meta.get('sha')} != pinned {rev}")
        lic = (meta.get("cardData") or {}).get("license", "unknown")
        for name in files:
            url = f"{HF}/{repo}/resolve/{rev}/{name}"
            dest = MODELS_DIR / model_id / name
            try:
                download(url, dest)
                manifest.append({
                    "id": model_id, "file": str(dest),
                    "url": url, "revision": rev, "license": lic,
                    "bytes": dest.stat().st_size, "sha256": sha256(dest),
                })
            except Exception as e:  # noqa: BLE001 - report and continue
                errors.append(f"{url}: {e}")

    if clone is not None:
        head = subprocess.run(["git", "-C", str(clone), "rev-parse", "HEAD"],
                              capture_output=True, text=True).stdout.strip()
        for rel, dest_name in MAKEACOPY_FILES:
            dest = OCR_DIR / dest_name
            if not dest.exists():
                blob = subprocess.run(["git", "-C", str(clone), "show", f"HEAD:{rel}"],
                                      capture_output=True)
                if blob.returncode != 0:
                    errors.append(f"makeacopy {rel}: {blob.stderr.decode()[:200]}")
                    continue
                dest.write_bytes(blob.stdout)
            manifest.append({
                "id": "pp-ocrv5-latin-rec-ort", "file": str(dest),
                "url": f"https://github.com/egdels/makeacopy/raw/{head}/{rel}",
                "revision": head, "license": "Apache-2.0",
                "bytes": dest.stat().st_size, "sha256": sha256(dest),
            })

    (OCR_DIR / "models.json").write_text(
        json.dumps({"models": manifest, "errors": errors}, indent=2))
    for m in manifest:
        print(f"{m['id']:24} {m['bytes']:>11,} {m['sha256'][:12]} {m['file']}")
    for e in errors:
        print("ERROR", e)
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
