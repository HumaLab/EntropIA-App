#!/usr/bin/env python3
"""Desktop latency and memory benchmark for candidate models (phase 0).

Each model runs in its own subprocess so peak RSS is attributable to it.
Numbers are a desktop x86-64 proxy, NOT phone measurements: they rank models
and bound memory, the on-device numbers come from the app benchmark (T8).

Usage: python3 -I bench_latency.py <models_dir> [threads ...]
"""
from __future__ import annotations

import json
import resource
import subprocess
import sys
import time
from pathlib import Path

# id -> (file, typical input description). Shapes follow each model's
# preprocessing: inference.yml or the makeacopy pipeline.
CASES = {
    "docquadnet-256": ("docquadnet-256/docquadnet256_trained_opset17.ort", {"input": (1, 3, 256, 256)}),
    "pp-lcnet-doc-ori": ("pp-lcnet-doc-ori/inference.onnx", {"x": (1, 3, 224, 224)}),
    "pp-lcnet-textline-ori": ("pp-lcnet-textline-ori/inference.onnx", {"x": (8, 3, 80, 160)}),
    "pp-ocrv6-tiny-det@960": ("pp-ocrv6-tiny-det/inference.onnx", {"x": (1, 3, 960, 736)}),
    "pp-ocrv5-mobile-det@960": ("pp-ocrv5-mobile-det/inference.onnx", {"x": (1, 3, 960, 736)}),
    "pp-ocrv6-tiny-rec@8x320": ("pp-ocrv6-tiny-rec/inference.onnx", {"x": (8, 3, 48, 320)}),
    "pp-ocrv5-latin-rec@8x320": ("pp-ocrv5-latin-rec-ort/latin_PP-OCRv5_mobile_rec.ort", {"x": (8, 3, 48, 320)}),
    "uvdoc@712x488": ("uvdoc/inference.onnx", {"image": (1, 3, 712, 488)}),
    "silero-vad-v5@512": ("silero-vad-v5/silero_vad.onnx", "silero5"),
    "silero-vad-v4@512": ("silero-vad-v4/silero_vad.onnx", "silero4"),
}


def child(models: Path, case: str, threads: int) -> dict:
    import numpy as np
    import onnxruntime as ort

    rel, inputs = CASES[case]
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = threads
    opts.inter_op_num_threads = 1
    opts.log_severity_level = 3
    rss0 = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    t0 = time.perf_counter()
    sess = ort.InferenceSession(str(models / rel), opts, providers=["CPUExecutionProvider"])
    load_ms = (time.perf_counter() - t0) * 1000
    rng = np.random.default_rng(0)
    if inputs == "silero5":
        feed = {"input": rng.standard_normal((1, 512), dtype=np.float32) * 0.1,
                "state": np.zeros((2, 1, 128), np.float32), "sr": np.array(16000, np.int64)}
    elif inputs == "silero4":
        feed = {"input": rng.standard_normal((1, 512), dtype=np.float32) * 0.1, "sr": np.array(16000, np.int64),
                "h": np.zeros((2, 1, 64), np.float32), "c": np.zeros((2, 1, 64), np.float32)}
    else:
        feed = {k: rng.random(v, dtype=np.float32) for k, v in inputs.items()}
    sess.run(None, feed)  # warm-up
    runs = []
    n = 200 if isinstance(inputs, str) else 10
    for _ in range(n):
        t = time.perf_counter()
        sess.run(None, feed)
        runs.append((time.perf_counter() - t) * 1000)
    runs.sort()
    rss1 = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    return {
        "case": case,
        "threads": threads,
        "file_bytes": (models / rel).stat().st_size,
        "load_ms": round(load_ms, 1),
        "p50_ms": round(runs[len(runs) // 2], 2),
        "p90_ms": round(runs[int(len(runs) * 0.9) - 1], 2),
        "peak_rss_mb": round(rss1 / 1024, 1),
        "rss_delta_mb": round((rss1 - rss0) / 1024, 1),
    }


def main() -> int:
    if sys.argv[1] == "--child":
        print(json.dumps(child(Path(sys.argv[2]), sys.argv[3], int(sys.argv[4]))))
        return 0
    models = Path(sys.argv[1])
    threads = [int(t) for t in sys.argv[2:]] or [1, 2]
    rows = []
    for case in CASES:
        for t in threads:
            r = subprocess.run([sys.executable, "-I", __file__, "--child", str(models), case, str(t)],
                               capture_output=True, text=True, timeout=600)
            if r.returncode != 0:
                print(f"FAIL {case} t={t}: {r.stderr.strip().splitlines()[-1:]}")
                continue
            row = json.loads(r.stdout.strip().splitlines()[-1])
            rows.append(row)
            print(f"{case:26} t={t} file={row['file_bytes']/1e6:6.2f}MB load={row['load_ms']:7.1f}ms "
                  f"p50={row['p50_ms']:8.2f}ms p90={row['p90_ms']:8.2f}ms rss+={row['rss_delta_mb']:6.1f}MB")
    (models / "bench_latency.json").write_text(json.dumps(rows, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
