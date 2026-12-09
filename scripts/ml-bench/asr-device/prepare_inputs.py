#!/usr/bin/env python3
"""T4/S3: stage device inputs + desktop references for parity/scoring.

Reads the desktop bench outputs; writes /tmp/entropia-ml/asr/device-work/staging/:
  audio/utt/<id>.wav            20 FLEURS es_419 test utterances (first 20 manifest rows)
  audio/longform/clip_0{0,1}.wav  2 full ~5-min clips (device VAD input)
  audio/longform/pieces/<clip>_pXX.wav  VAD pieces (same cached segments as
      results/vad_segments/, i.e. identical pieces to the desktop vad bench)
  audio/iv/<iv>/mix.wav + ref.rttm  4 eval interviews (2spk clean/noisy,
      3spk clean/noisy)
  audio/silence/*.wav           3 silence probes
  models/                       moonshine 5 graphs (int8 + fp32 frontend),
      silero v5, pyannote-seg-3.0 fp32, wespeaker resnet34
  refs.json                     refs + desktop hyps/RTTMs for parity + WER/DER

Usage: python3 -I prepare_inputs.py  (uses /tmp/entropia-ml/venv)
"""
from __future__ import annotations

import json
import shutil
import sys
from pathlib import Path

ASR = Path("/tmp/entropia-ml/asr")
STAGE = ASR / "device-work" / "staging"
N_UTT = 20
IVS = ["iv04", "iv05", "iv19", "iv20"]  # 2spk noisy/clean, 3spk clean/noisy
CLIPS = ["clip_00", "clip_01"]
SR = 16000


def main() -> None:
    import soundfile as sf

    for d in ("audio/utt", "audio/longform/pieces", "audio/iv",
              "audio/silence", "models"):
        (STAGE / d).mkdir(parents=True, exist_ok=True)

    refs: dict = {"utts": [], "longform": {}, "ivs": IVS}

    # ---- 20 utterances (same ids as desktop: first 20 manifest rows) ----
    man = [json.loads(l) for l in
           open(ASR / "data/fleurs_es419_test/manifest.jsonl")]
    desktop_hyp = {}
    for l in open(ASR / "results/moonshine-int8.test.jsonl"):
        r = json.loads(l)
        desktop_hyp[r["id"]] = r["hyp"]
    for m in man[:N_UTT]:
        dst = STAGE / "audio/utt" / (m["id"] + ".wav")
        if not dst.exists():
            shutil.copy(m["wav"], dst)
        refs["utts"].append({"id": m["id"], "ref": m["ref_raw"],
                             "dur_s": m["dur_s"],
                             "desktop_hyp": desktop_hyp.get(m["id"], "")})

    # ---- longform: full clips + VAD pieces (desktop-identical segments) ----
    for clip in CLIPS:
        src = ASR / "data/longform" / (clip + ".wav")
        dst = STAGE / "audio/longform" / (clip + ".wav")
        if not dst.exists():
            shutil.copy(src, dst)
        ref = (ASR / "data/longform" / (clip + ".txt")).read_text()
        segs = json.loads(
            (ASR / "results/vad_segments" / (clip + ".json")).read_text())
        y, sr = sf.read(str(src), dtype="float32")
        assert sr == SR
        pieces = []
        for i, (a, b) in enumerate(segs):
            name = f"{clip}_p{i:02d}.wav"
            p = STAGE / "audio/longform/pieces" / name
            if not p.exists():
                sf.write(str(p), y[int(a * SR):int(b * SR)], SR,
                         subtype="PCM_16")
            pieces.append({"wav": name, "start_s": a, "end_s": b,
                           "dur_s": round(b - a, 3)})
        desktop_row = None
        for l in open(ASR / "results/moonshine-int8.longform-vad.jsonl"):
            r = json.loads(l)
            if r["id"] == clip + "-vad":
                desktop_row = r
        refs["longform"][clip] = {"ref": ref, "segments": segs,
                                  "pieces": pieces,
                                  "desktop_hyp": (desktop_row or {}).get(
                                      "hyp", "")}

    # ---- 4 interviews ----
    for iv in IVS:
        d = STAGE / "audio/iv" / iv
        d.mkdir(exist_ok=True)
        for f in ("mix.wav", "ref.rttm"):
            dst = d / f
            if not dst.exists():
                shutil.copy(ASR / "interviews" / iv / f, dst)
        # desktop hyp RTTM for DER comparison (eval wes_auto)
        hyp = ASR / "diar-results" / "hyp" / "wes_auto" / (iv + ".rttm")
        refs.setdefault("iv_desktop_rttm", {})[iv] = (
            hyp.read_text() if hyp.exists() else "")

    # ---- silence ----
    for p in sorted((ASR / "data/silence").glob("*.wav")):
        dst = STAGE / "audio/silence" / p.name
        if not dst.exists():
            shutil.copy(p, dst)

    # ---- models ----
    mdir = ASR / "models"
    pairs = [
        (mdir / "moonshine-streaming-tiny-es" / "frontend.onnx", "frontend.onnx"),
        (mdir / "moonshine-streaming-tiny-es" / "encoder_int8.onnx", "encoder_int8.onnx"),
        (mdir / "moonshine-streaming-tiny-es" / "adapter_int8.onnx", "adapter_int8.onnx"),
        (mdir / "moonshine-streaming-tiny-es" / "cross_kv_int8.onnx", "cross_kv_int8.onnx"),
        (mdir / "moonshine-streaming-tiny-es" / "decoder_kv_int8.onnx", "decoder_kv_int8.onnx"),
        (Path("/tmp/entropia-ml/models/silero-vad-v5/silero_vad.onnx"), "silero_vad.onnx"),
        (mdir / "sherpa-onnx-pyannote-segmentation-3-0" / "model.onnx", "segmentation.onnx"),
        (mdir / "wespeaker_en_voxceleb_resnet34.onnx", "wespeaker.onnx"),
    ]
    total = 0
    for src, name in pairs:
        assert src.exists(), src
        dst = STAGE / "models" / name
        if not dst.exists() or dst.stat().st_size != src.stat().st_size:
            shutil.copy(src, dst)
        total += dst.stat().st_size
    refs["models_bytes"] = {name: (STAGE / "models" / name).stat().st_size
                            for _, name in pairs}

    (STAGE / "refs.json").write_text(json.dumps(refs, ensure_ascii=False,
                                                indent=1))
    au = sum(p.stat().st_size for p in (STAGE / "audio").rglob("*.wav"))
    print(f"staging: audio {au/1e6:.1f} MB, models {total/1e6:.1f} MB")
    print(f"utts={len(refs['utts'])} "
          f"pieces={sum(len(v['pieces']) for v in refs['longform'].values())} "
          f"ivs={IVS}")


if __name__ == "__main__":
    sys.exit(main())
