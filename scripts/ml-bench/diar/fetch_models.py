#!/usr/bin/env python3
"""Fetch (and verify) the diarization models used by the T2 desktop bench.

Public downloads only, no accounts. Everything lands under
/tmp/entropia-ml/asr/models/ (scratch, never in the repo).

- Segmentation: pyannote segmentation 3.0 converted to ONNX, MIT-licensed
  upstream, converted weights from the k2-fsa GitHub release
  "speaker-segmentation-models" (no Hugging Face account needed, unlike the
  gated pyannote source repo).
- Embeddings: WeSpeaker ResNet34 (voxceleb) and 3D-Speaker ERes2Net
  (en voxceleb) from the k2-fsa release "speaker-recongition-models"
  (note the upstream typo in the tag name).
- Pseudo-speaker labelling for the synthetic interviews (NOT a candidate):
  NeMo Titanet-small from the same release, used only by
  generate_interviews.py to group FLEURS clips into speaker-like clusters.

Usage:
    diar-venv/bin/python -I scripts/ml-bench/diar/fetch_models.py [--models DIR]

Idempotent: files that already exist with the right size are skipped.
Writes <models>/diar_models.json with URLs, sizes and sha256
(does NOT touch the ASR bench MANIFEST.json owned by T1).
"""
import argparse
import hashlib
import json
import os
import sys
import tarfile
import urllib.request

BASE_SEG = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-segmentation-models"
BASE_EMB = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models"

FILES = {
    "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2": BASE_SEG + "/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
    "wespeaker_en_voxceleb_resnet34.onnx": BASE_EMB + "/wespeaker_en_voxceleb_resnet34.onnx",
    "3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx": BASE_EMB + "/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx",
    "nemo_en_titanet_small.onnx": BASE_EMB + "/nemo_en_titanet_small.onnx",
}

# Reference sizes in bytes (from the GitHub release pages, 2026-12-08).
EXPECTED_SIZES = {
    "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2": 6958444,
    "wespeaker_en_voxceleb_resnet34.onnx": 26534404,
    "3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx": 26485264,
    "nemo_en_titanet_small.onnx": 40257283,
}

SEG_EXTRACT_DIR = "sherpa-onnx-pyannote-segmentation-3-0"


def fetch(url, dest):
    req = urllib.request.Request(url, headers={"User-Agent": "entropia-ml-bench"})
    with urllib.request.urlopen(req, timeout=600) as r, open(dest, "wb") as f:
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            f.write(chunk)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", default="/tmp/entropia-ml/asr/models")
    args = ap.parse_args()
    os.makedirs(args.models, exist_ok=True)

    record = {}
    for name, url in FILES.items():
        dest = os.path.join(args.models, name)
        if os.path.isfile(dest) and os.path.getsize(dest) == EXPECTED_SIZES[name]:
            print(f"skip {name} (already present, size ok)")
        else:
            print(f"fetch {name} ...")
            fetch(url, dest)
            size = os.path.getsize(dest)
            if size != EXPECTED_SIZES[name]:
                print(f"WARNING: {name} size {size} != expected {EXPECTED_SIZES[name]}")
        record[name] = {
            "url": url,
            "bytes": os.path.getsize(dest),
            "sha256": sha256(dest),
        }
        print(f"  {name}: {record[name]['bytes']} bytes sha256={record[name]['sha256'][:16]}...")

    seg_tar = os.path.join(args.models, "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2")
    seg_dir = os.path.join(args.models, SEG_EXTRACT_DIR)
    seg_onnx = os.path.join(seg_dir, "model.onnx")
    if not os.path.isfile(seg_onnx):
        print("extract segmentation tarball ...")
        with tarfile.open(seg_tar, "r:bz2") as t:
            t.extractall(args.models)
    record["segmentation_model.onnx"] = {
        "path": os.path.relpath(seg_onnx, args.models),
        "bytes": os.path.getsize(seg_onnx),
        "sha256": sha256(seg_onnx),
    }
    print(f"  segmentation model.onnx: {record['segmentation_model.onnx']['bytes']} bytes")

    with open(os.path.join(args.models, "diar_models.json"), "w") as f:
        json.dump(record, f, indent=1)
    print("wrote diar_models.json")


if __name__ == "__main__":
    sys.exit(main())
