#!/usr/bin/env python3
"""Score the T2 diarization bench: DER, speaker-count error, RTF/RSS (S3).

Reads reference RTTMs from /tmp/entropia-ml/asr/interviews/ and hypothesis
RTTMs + timings from /tmp/entropia-ml/asr/diar-results/.

Modes:
    --mode selftest   verify diar_common.der on hand-computed cases
    --mode tune       DER@0.25 on the sweep runs -> best threshold per
                      embedding -> sweep.json
    --mode eval       full report on the 20 eval files -> results.json/md

Usage:
    diar-venv/bin/python -I scripts/ml-bench/diar/score_diar.py --mode selftest
    diar-venv/bin/python -I scripts/ml-bench/diar/score_diar.py --mode tune
    diar-venv/bin/python -I scripts/ml-bench/diar/score_diar.py --mode eval
"""
import argparse
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from diar_common import der, read_rttm, speaker_count_error  # noqa: E402

ASR = "/tmp/entropia-ml/asr"
INTERVIEWS = os.path.join(ASR, "interviews")
RESULTS = os.path.join(ASR, "diar-results")


def approx(a, b, tol=0.02):
    return abs(a - b) <= tol


def selftest():
    cases = [
        ("perfect-permuted",
         [(0, 2, "A"), (2, 4, "B")], [(0, 2, "X"), (2, 4, "Y")], 0.0, 0.0),
        ("pure-fa",
         [(0, 2, "A")], [(0, 2, "A"), (2, 4, "B")], 0.0, 1.0),
        ("pure-miss",
         [(0, 2, "A")], [(0, 1, "A")], 0.0, 0.5),
        ("swapped-labels",
         [(0, 2, "A"), (2, 4, "B")], [(0, 2, "B"), (2, 4, "A")], 0.0, 0.0),
        ("merged-speakers",
         [(0, 3, "A"), (3, 5, "B")], [(0, 5, "A")], 0.0, 0.4),
        ("overlap-single-hyp",
         [(0, 2, "A"), (1, 3, "B")], [(0, 3, "A")], 0.0, 0.5),
        ("collar-forgives",
         [(0, 2, "A"), (2, 4, "B")], [(0, 2.1, "A"), (2.1, 4, "B")], 0.25, 0.0),
        ("collar-zero-scores",
         [(0, 2, "A"), (2, 4, "B")], [(0, 2.1, "A"), (2.1, 4, "B")], 0.0, 0.025),
    ]
    ok = True
    for name, ref, hyp, collar, want in cases:
        got = der(ref, hyp, collar=collar)["der"]
        status = "OK " if approx(got, want) else "FAIL"
        if got != got or not approx(got, want):
            ok = False
        print(f"{status} {name}: got {got:.4f} want {want:.4f}")
    # component check on merged-speakers
    d = der([(0, 3, "A"), (3, 5, "B")], [(0, 5, "A")])
    assert approx(d["confusion"], 2.0) and d["miss"] == 0.0 and d["fa"] == 0.0, d
    print(("PASS" if ok else "FAIL") + ": selftest")
    return 0 if ok else 1


def ref_of(fi):
    return read_rttm(os.path.join(INTERVIEWS, fi, "ref.rttm"))


def overlap_miss_rate(ref, hyp):
    """Fraction of multi-speaker reference time with no hypothesis speech."""
    import numpy as np

    end = max(e for _, e, _ in ref + hyp) + 0.01
    f = 0.01
    n = int(np.ceil(end / f))
    H = np.zeros(n, dtype=bool)
    for s, e, _ in hyp:
        H[int(s / f):int(np.ceil(e / f))] = True
    ov = np.asarray([sum(1 for s, e, _ in ref if s <= i * f < e)
                     for i in range(n)]) >= 2
    if ov.sum() == 0:
        return 0.0, 0.0
    miss = float((ov & ~H).sum()) / float(ov.sum())
    return miss, float(ov.sum()) * f


def tune():
    with open(os.path.join(RESULTS, "sweep_runs.json")) as f:
        runs = json.load(f)["runs"]
    with open(os.path.join(INTERVIEWS, "manifest.json")) as f:
        manifest = json.load(f)
    table = {}
    for r in runs:
        if r["returncode"] != 0:
            continue
        ref = ref_of(r["file"])
        hyp = read_rttm(os.path.join(RESULTS, "sweep", r["config"], r["file"] + ".rttm"))
        d = der(ref, hyp, collar=0.25)["der"]
        table.setdefault((r["emb"], r["threshold"]), []).append((r["file"], d))
    best = {}
    print("threshold sweep (mean DER collar 0.25 on 4 tune files):")
    for emb in ("wes", "ere"):
        rows = sorted(((th, vals) for (e, th), vals in table.items() if e == emb),
                      key=lambda x: x[0])
        for th, vals in rows:
            m = sum(v for _, v in vals) / len(vals)
            nspk = [read_rttm(os.path.join(RESULTS, "sweep", f"{emb}_t{th:g}", fi + ".rttm")) for fi, _ in vals]
            print(f"  {emb} thr={th:g}: DER={m:.3f} " +
                  " ".join(f"{fi}={v:.3f}" for fi, v in vals))
        th_best = min(rows, key=lambda x: sum(v for _, v in x[1]) / len(x[1]))[0]
        best[emb] = th_best
        m = sum(v for _, v in table[(emb, th_best)]) / 4
        print(f"  -> best {emb}: threshold={th_best:g} (mean DER {m:.3f})")
    with open(os.path.join(RESULTS, "sweep.json"), "w") as f:
        json.dump({"best": best,
                   "table": {f"{e}_t{th:g}": vals for (e, th), vals in table.items()}}, f, indent=1)
    print("wrote sweep.json:", best)
    return 0


def eval_all():
    with open(os.path.join(RESULTS, "run_log.json")) as f:
        log = json.load(f)
    with open(os.path.join(INTERVIEWS, "manifest.json")) as f:
        manifest = json.load(f)
    files = manifest["files"]
    run_by = {(r["config"], r["file"]): r for r in log["runs"]}
    configs = ["wes_known", "wes_auto", "ere_known", "ere_auto"]
    per_config, per_file = {}, {}
    for config in configs:
        rows = []
        for fi, meta in sorted(files.items()):
            if meta["tune"]:
                continue
            r = run_by.get((config, fi))
            if r is None or r["returncode"] != 0:
                rows.append({"file": fi, "failed": True})
                continue
            ref = ref_of(fi)
            hyp = read_rttm(os.path.join(RESULTS, "hyp", config, fi + ".rttm"))
            d0 = der(ref, hyp, collar=0.0)
            d25 = der(ref, hyp, collar=0.25)
            err, nref, nhyp = speaker_count_error(ref, hyp)
            ovmiss, ovtime = overlap_miss_rate(ref, hyp)
            rows.append({
                "file": fi, "der0": d0["der"], "der25": d25["der"],
                "miss0": d0["miss"], "fa0": d0["fa"], "conf0": d0["confusion"],
                "total_s": d0["total"],
                "miss25": d25["miss"], "fa25": d25["fa"], "conf25": d25["confusion"],
                "nspk_err": err, "n_ref": nref, "n_hyp": nhyp,
                "rtf": r["rtf"], "maxrss_mb": r["maxrss_mb"],
                "overlap_miss": ovmiss, "overlap_s": ovtime,
                "noisy": meta["noise_snr_db"] is not None,
                "n_speakers": meta["n_speakers"],
            })
        ok = [x for x in rows if "failed" not in x]
        tot = sum(x["total_s"] for x in ok)
        per_config[config] = {
            "n_files": len(ok),
            "der0_mean": sum(x["der0"] for x in ok) / len(ok),
            "der25_mean": sum(x["der25"] for x in ok) / len(ok),
            "der0_micro": sum(x["der0"] * x["total_s"] for x in ok) / tot,
            "der25_micro": sum(x["der25"] * x["total_s"] for x in ok) / tot,
            "miss25_mean_s": sum(x["miss25"] for x in ok) / len(ok),
            "fa25_mean_s": sum(x["fa25"] for x in ok) / len(ok),
            "conf25_mean_s": sum(x["conf25"] for x in ok) / len(ok),
            "nspk_mae": sum(x["nspk_err"] for x in ok) / len(ok),
            "nspk_exact": sum(1 for x in ok if x["nspk_err"] == 0) / len(ok),
            "rtf_mean": sum(x["rtf"] for x in ok) / len(ok),
            "rtf_max": max(x["rtf"] for x in ok),
            "maxrss_mean": sum(x["maxrss_mb"] for x in ok) / len(ok),
            "maxrss_max": max(x["maxrss_mb"] for x in ok),
            "overlap_miss_mean": sum(x["overlap_miss"] for x in ok) / len(ok),
        }
        per_file[config] = rows
    # short-segment (backchannel, <1s) recall from reference turns
    bc_recall = {}
    for config in configs:
        hits, tot_bc = 0, 0
        for fi, meta in files.items():
            if meta["tune"]:
                continue
            with open(os.path.join(INTERVIEWS, fi, "turns.json")) as f:
                turns = json.load(f)
            hyp = read_rttm(os.path.join(RESULTS, "hyp", config, fi + ".rttm"))
            for t in turns:
                if not t["backchannel"]:
                    continue
                tot_bc += 1
                s, e = t["start"], t["end"]
                ov = sum(max(0.0, min(e, he) - max(s, hs)) for hs, he, _ in hyp)
                if ov >= 0.5 * (e - s):
                    hits += 1
        bc_recall[config] = {"recall": hits / tot_bc if tot_bc else 0.0, "n": tot_bc}
    results = {"env": log["env"], "per_config": per_config,
               "per_file": per_file, "backchannel_recall": bc_recall}
    with open(os.path.join(RESULTS, "results.json"), "w") as f:
        json.dump(results, f, indent=1)
    lines = ["# T2 diarization bench — results (desktop, 20 eval files)",
             "",
             "| config | DER c0 | DER c.25 | miss.25 | fa.25 | conf.25 | "
             "nspk MAE | nspk exact | RTF | peak RSS |",
             "|---|---|---|---|---|---|---|---|---|---|"]
    for config in configs:
        c = per_config[config]
        lines.append(
            f"| {config} | {c['der0_mean']:.3f} | {c['der25_mean']:.3f} | "
            f"{c['miss25_mean_s']:.1f}s | {c['fa25_mean_s']:.1f}s | {c['conf25_mean_s']:.1f}s | "
            f"{c['nspk_mae']:.2f} | {c['nspk_exact']:.2f} | {c['rtf_mean']:.3f} | "
            f"{c['maxrss_mean']:.0f} MB |")
    lines += ["",
              "DER = mean over files; miss/fa/conf = mean seconds per file @collar 0.25; "
              "RTF/RSS on desktop CPU with 4 fixed threads, cold model load included.",
              ""]
    for config in configs:
        c = per_config[config]
        lines.append(f"- {config}: overlap-miss {c['overlap_miss_mean']:.2f}, "
                     f"backchannel recall {bc_recall[config]['recall']:.2f} "
                     f"(n={bc_recall[config]['n']})")
    with open(os.path.join(RESULTS, "results.md"), "w") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines))
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["selftest", "tune", "eval"], required=True)
    args = ap.parse_args()
    if args.mode == "selftest":
        return selftest()
    if args.mode == "tune":
        return tune()
    return eval_all()


if __name__ == "__main__":
    sys.exit(main())
