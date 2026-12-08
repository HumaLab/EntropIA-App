#!/usr/bin/env python3
"""T1/S1,S5: fetch benchmark models (public HF repos, MIT) into <root>/models/.

Whisper (sherpa-onnx int8 exports, phone-comparable ORT path):
  csukuangfj/sherpa-onnx-whisper-{tiny,base,small}:
    {tiny,base,small}-{encoder,decoder}.int8.onnx + {…}-tokens.txt
    (+ fp32 encoder/decoder for size comparison)
Moonshine streaming tiny-es (official five-graph ONNX runtime recipe):
  Masterx/moonshine-streaming-tiny-es-ONNX (MIT, base model MIT):
    frontend/encoder/adapter/cross_kv/decoder_kv (.onnx + _int8.onnx,
    frontend fp32 only) + tokenizer.json + configs.
    The *_int8.onnx graphs are onnxruntime dynamic-quantized MatMul/Gemm.

Writes models/MANIFEST.json {repo, revision, files{name, bytes}}.

Usage: python3 -I fetch_models.py [--root /tmp/entropia-ml/asr]
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from huggingface_hub import HfApi, snapshot_download

WHISPER_REPOS = {
    "tiny": "csukuangfj/sherpa-onnx-whisper-tiny",
    "base": "csukuangfj/sherpa-onnx-whisper-base",
    "small": "csukuangfj/sherpa-onnx-whisper-small",
}
MOONSHINE_REPO = "Masterx/moonshine-streaming-tiny-es-ONNX"


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="/tmp/entropia-ml/asr")
    args = ap.parse_args()
    mdir = Path(args.root) / "models"
    mdir.mkdir(parents=True, exist_ok=True)
    api = HfApi()
    manifest: dict = {}

    for size, repo in WHISPER_REPOS.items():
        files = [f"{size}-encoder.int8.onnx", f"{size}-decoder.int8.onnx",
                 f"{size}-encoder.onnx", f"{size}-decoder.onnx",
                 f"{size}-tokens.txt"]
        dst = snapshot_download(repo, local_dir=str(mdir / f"whisper-{size}"),
                                allow_patterns=files)
        rev = api.model_info(repo).sha
        manifest[f"whisper-{size}"] = {"repo": repo, "revision": rev,
                                       "files": _sizes(Path(dst), files)}

    mfiles = ["frontend.onnx", "encoder.onnx", "encoder_int8.onnx",
              "adapter.onnx", "adapter_int8.onnx", "cross_kv.onnx",
              "cross_kv_int8.onnx", "decoder_kv.onnx", "decoder_kv_int8.onnx",
              "tokenizer.json", "tokenizer_config.json", "config.json",
              "streaming_config.json", "preprocessor_config.json",
              "processor_config.json", "generation_config.json"]
    dst = snapshot_download(MOONSHINE_REPO,
                            local_dir=str(mdir / "moonshine-streaming-tiny-es"),
                            allow_patterns=mfiles)
    rev = api.model_info(MOONSHINE_REPO).sha
    manifest["moonshine-streaming-tiny-es"] = {
        "repo": MOONSHINE_REPO, "revision": rev,
        "files": _sizes(Path(dst), mfiles)}

    with open(mdir / "MANIFEST.json", "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=1)
    total = sum(e["bytes"] for m in manifest.values() for e in m["files"].values())
    print(f"models total: {total / 1e6:.1f} MB")
    print(json.dumps({k: {n: e["bytes"] for n, e in m["files"].items()}
                      for k, m in manifest.items()}, indent=1))


def _sizes(d: Path, files: list[str]) -> dict:
    out = {}
    for n in files:
        p = d / n
        if not p.exists():  # e.g. extra patterns not in repo
            print(f"  MISSING {p}")
            continue
        out[n] = {"bytes": p.stat().st_size}
        print(f"  {p.name}: {p.stat().st_size / 1e6:.1f} MB")
    return out


if __name__ == "__main__":
    main()
