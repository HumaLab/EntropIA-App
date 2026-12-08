#!/usr/bin/env python3
"""Run the T2 diarization candidates on the synthetic interviews (S2).

Candidates (sherpa-onnx OfflineSpeakerDiarization, pyannote segmentation 3.0):
- wes_known / wes_auto : WeSpeaker ResNet34 embedding
- ere_known / ere_auto : 3D-Speaker ERes2Net (en voxceleb) embedding
"known" passes num_clusters = reference speaker count; "auto" passes a
clustering threshold tuned on the held-out 4-file split (see --mode sweep).

Each (file, config) runs in an isolated subprocess so peak RSS per run is
clean (resource.getrusage RUSAGE_SELF). Fixed CPU threads (default 4).
Progress is appended to *_partial.jsonl so interrupted runs can resume
with --resume; --only filters configs by substring.

Outputs (scratch): /tmp/entropia-ml/asr/diar-results/
    sweep/<config>/<file>.rttm, sweep_runs.json, sweep_partial.jsonl
    hyp/<config>/<file>.rttm, run_log.json, eval_partial.jsonl

Usage:
    diar-venv/bin/python -I scripts/ml-bench/diar/run_diar.py --mode sweep
    diar-venv/bin/python -I scripts/ml-bench/diar/run_diar.py --mode sweep --resume
    diar-venv/bin/python -I scripts/ml-bench/diar/run_diar.py --mode eval [--resume] [--only wes]
"""
import argparse
import concurrent.futures
import json
import os
import resource
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ASR = "/tmp/entropia-ml/asr"
MODELS = os.path.join(ASR, "models")
INTERVIEWS = os.path.join(ASR, "interviews")
RESULTS = os.path.join(ASR, "diar-results")

SEG = os.path.join(MODELS, "sherpa-onnx-pyannote-segmentation-3-0", "model.onnx")
EMBS = {
    "wes": os.path.join(MODELS, "wespeaker_en_voxceleb_resnet34.onnx"),
    "ere": os.path.join(MODELS, "3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx"),
}
THREADS = 4
SWEEP_THRESHOLDS = [0.25, 0.35, 0.45, 0.55, 0.65, 0.75, 0.85]


def run_one(emb, wav, out_rttm, file_id, threads, num_clusters=None, threshold=None):
    import numpy as np
    import soundfile as sf
    import sherpa_onnx

    t0 = time.time()
    seg_cfg = sherpa_onnx.OfflineSpeakerSegmentationModelConfig(
        pyannote=sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(model=SEG))
    emb_cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(
        model=EMBS[emb], num_threads=threads)
    if num_clusters is not None:
        cl_cfg = sherpa_onnx.FastClusteringConfig(num_clusters=num_clusters)
    else:
        cl_cfg = sherpa_onnx.FastClusteringConfig(threshold=threshold)
    cfg = sherpa_onnx.OfflineSpeakerDiarizationConfig(
        segmentation=seg_cfg, embedding=emb_cfg, clustering=cl_cfg)
    assert cfg.validate()
    diar = sherpa_onnx.OfflineSpeakerDiarization(cfg)
    audio, sr = sf.read(wav, dtype="float32")
    assert sr == diar.sample_rate == 16000, (sr, diar.sample_rate)
    if audio.ndim > 1:
        audio = audio[:, 0]
    res = diar.process(audio.astype(np.float32))
    wall = time.time() - t0
    segs = [(s.start, s.end, f"S{s.speaker:02d}") for s in res.sort_by_start_time()]
    sys.path.insert(0, HERE)
    from diar_common import write_rttm
    os.makedirs(os.path.dirname(out_rttm), exist_ok=True)
    write_rttm(out_rttm, segs, file_id)
    maxrss_mb = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024.0
    print(json.dumps({
        "file": file_id, "n_seg": len(segs),
        "n_spk": len({s for _, _, s in segs}),
        "audio_s": round(len(audio) / sr, 2), "wall_s": round(wall, 2),
        "rtf": round(wall / (len(audio) / sr), 4),
        "maxrss_mb": round(maxrss_mb, 1),
    }))


def child(emb, file_id, out_rttm, num_clusters, threshold, threads):
    cmd = [sys.executable, "-I", os.path.abspath(__file__), "--mode", "one",
           "--emb", emb, "--file-id", file_id,
           "--wav", os.path.join(INTERVIEWS, file_id, "mix.wav"),
           "--out-rttm", out_rttm, "--threads", str(threads)]
    if num_clusters is not None:
        cmd += ["--num-clusters", str(num_clusters)]
    else:
        cmd += ["--threshold", str(threshold)]
    env = dict(os.environ, OMP_NUM_THREADS=str(threads),
               ORT_NUM_THREADS=str(threads))
    t0 = time.time()
    p = subprocess.run(cmd, capture_output=True, text=True, env=env)
    return p, time.time() - t0


def load_manifest():
    with open(os.path.join(INTERVIEWS, "manifest.json")) as f:
        return json.load(f)


def cpu_model():
    try:
        with open("/proc/cpuinfo") as f:
            for line in f:
                if line.startswith("model name"):
                    return line.split(":", 1)[1].strip()
    except OSError:
        pass
    return "unknown"


def env_block():
    import hashlib

    def sha(p):
        h = hashlib.sha256()
        with open(p, "rb") as f:
            for c in iter(lambda: f.read(1 << 20), b""):
                h.update(c)
        return h.hexdigest()[:16]

    return {
        "cpu": cpu_model(), "threads": THREADS, "time": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "segmentation": {"path": os.path.relpath(SEG, MODELS),
                         "bytes": os.path.getsize(SEG), "sha256_16": sha(SEG)},
        "embeddings": {k: {"path": os.path.relpath(v, MODELS),
                           "bytes": os.path.getsize(v), "sha256_16": sha(v)}
                       for k, v in EMBS.items()},
    }


def do_job(job_outdir_threads):
    job, out_dir, threads = job_outdir_threads
    config, fi, emb, n, th = job
    out_rttm = os.path.join(out_dir, config, fi + ".rttm")
    p, parent_wall = child(emb, fi, out_rttm, n, th, threads)
    rec = {"config": config, "file": fi, "emb": emb,
           "num_clusters": n, "threshold": th,
           "returncode": p.returncode,
           "parent_wall_s": round(parent_wall, 1)}
    if p.returncode == 0:
        try:
            rec.update(json.loads(p.stdout.strip().splitlines()[-1]))
        except (json.JSONDecodeError, IndexError):
            rec["stderr_tail"] = p.stderr[-2000:]
    else:
        rec["stderr_tail"] = p.stderr[-2000:]
    print(f"{config} {fi}: rc={p.returncode} "
          f"{rec.get('rtf', '?')} RTF {rec.get('maxrss_mb', '?')} MB", flush=True)
    return rec


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["sweep", "eval", "one"], required=True)
    ap.add_argument("--emb", choices=["wes", "ere"], default="wes")
    ap.add_argument("--file-id", default="")
    ap.add_argument("--wav", default="")
    ap.add_argument("--out-rttm", default="")
    ap.add_argument("--threads", type=int, default=THREADS)
    ap.add_argument("--num-clusters", type=int, default=None)
    ap.add_argument("--threshold", type=float, default=None)
    ap.add_argument("--resume", action="store_true",
                    help="skip jobs already recorded in the partial jsonl")
    ap.add_argument("--only", default="",
                    help="only run jobs whose config contains this substring")
    args = ap.parse_args()

    if args.mode == "one":
        run_one(args.emb, args.wav, args.out_rttm, args.file_id, args.threads,
                args.num_clusters, args.threshold)
        return 0

    manifest = load_manifest()
    files = manifest["files"]
    tune = manifest["tune_ids"]

    if args.mode == "sweep":
        raw = [(emb, fi, None, th)
               for emb in ("wes", "ere")
               for th in SWEEP_THRESHOLDS for fi in tune]
        work = [(f"{emb}_t{th:g}", fi, emb, None, th) for (emb, fi, _, th) in raw]
        out_dir = os.path.join(RESULTS, "sweep")
        partial_path = os.path.join(RESULTS, "sweep_partial.jsonl")
        final_path = os.path.join(RESULTS, "sweep_runs.json")
    else:
        with open(os.path.join(RESULTS, "sweep.json")) as f:
            sweep = json.load(f)
        best = sweep["best"]  # {emb: threshold}
        work = []
        for fi, meta in sorted(files.items()):
            if fi in tune:
                continue
            n = meta["n_speakers"]
            for emb in ("wes", "ere"):
                work.append((emb + "_known", fi, emb, n, None))
        for fi, meta in sorted(files.items()):
            if fi in tune:
                continue
            for emb in ("wes", "ere"):
                work.append((emb + "_auto", fi, emb, None, best[emb]))
        out_dir = os.path.join(RESULTS, "hyp")
        partial_path = os.path.join(RESULTS, "eval_partial.jsonl")
        final_path = os.path.join(RESULTS, "run_log.json")

    if args.only:
        work = [j for j in work if args.only in j[0]]
    records = []
    if args.resume and os.path.isfile(partial_path):
        with open(partial_path) as f:
            for line in f:
                try:
                    records.append(json.loads(line))
                except json.JSONDecodeError:
                    pass
        done = {(r["config"], r["file"]) for r in records}
        work = [j for j in work if (j[0], j[1]) not in done]
        print(f"resume: {len(done)} done, {len(work)} remaining")
    partial = open(partial_path, "a" if args.resume else "w")
    tasks = [(j, out_dir, args.threads) for j in work]
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for rec in ex.map(do_job, tasks):
            records.append(rec)
            partial.write(json.dumps(rec) + "\n")
            partial.flush()
    partial.close()

    with open(final_path, "w") as f:
        json.dump({"env": env_block(), "runs": records}, f, indent=1)
    print(f"wrote {final_path} ({len(records)} records)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
