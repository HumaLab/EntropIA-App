#!/usr/bin/env python3
"""Build synthetic Spanish interviews with reference diarization (T2, S2/S4).

Source: FLEURS es_419 test+validation (public raw tarball on GCS and the
HF parquet mirror; no account needed). FLEURS ships no speaker IDs, only
gender, so speaker identity is established by clustering clip embeddings
from an INDEPENDENT embedding model (NeMo Titanet-small via sherpa-onnx --
a different family from both diarization candidates, so neither candidate
gets an advantage). Clusters are margin-filtered and gender-pure by
construction; method and margins are recorded in manifest.json.

Layout (deterministic, seed 7):
- 24 interviews: 18 x 2 speakers + 6 x 3 speakers, 5-6.5 min each
  (spec: >=14 x 2spk, >=6 x 3spk, 4-8 min).
- Tune split: iv00, iv01, iv02 (2spk) + iv18 (3spk); eval = other 20.
- Turn gaps uniform 0.2-1.5 s; each file has >=2 transition overlaps
  (0.5-1.5 s) plus ~1 backchannel overlay per 45 s (first 0.5-0.9 s of a
  spare clip at -8 dB, flagged partial:true so the ASR bench can skip it).
- Room noise (lowpassed white noise) at SNR 15-25 dB on the 12 even files.

Outputs (scratch, never in the repo):
    /tmp/entropia-ml/asr/interviews/ivNN/mix.wav      16 kHz mono PCM16
    /tmp/entropia-ml/asr/interviews/ivNN/ref.rttm     SPEAKER lines
    /tmp/entropia-ml/asr/interviews/ivNN/turns.json   per-turn transcript
    /tmp/entropia-ml/asr/interviews/manifest.json     seeds, splits, stats

Usage:
    diar-venv/bin/python -I scripts/ml-bench/diar/generate_interviews.py [--force]
"""
import io
import json
import os
import random
import sys

import numpy as np
import soundfile as sf

SR = 16000
SEED = 7
ASR = "/tmp/entropia-ml/asr"
MODELS = os.path.join(ASR, "models")
OUT = os.path.join(ASR, "interviews")
CACHE = os.path.join(ASR, "cache", "titanet_emb.npz")
TITANET = os.path.join(MODELS, "nemo_en_titanet_small.onnx")

N_FILES_2SPK = 18
N_FILES_3SPK = 6
TUNE_IDS = ["iv00", "iv01", "iv02", "iv18"]


def load_clips():
    import pyarrow.parquet as pq

    tables = []
    for name in ("fleurs_es419_test.parquet", "fleurs_es419_dev.parquet"):
        tables.append(
            pq.read_table(os.path.join(ASR, name),
                          columns=["path", "audio", "raw_transcription", "gender"])
        )
    gender_map = {}
    for tsv in ("es_419/test.tsv", "es_419/dev.tsv"):
        with open(os.path.join(ASR, tsv)) as f:
            for line in f:
                p = line.rstrip("\n").split("\t")
                if len(p) >= 7:
                    gender_map[p[1]] = p[6]
    clips = []
    for t in tables:
        paths = t.column("path").to_pylist()
        audios = t.column("audio").to_pylist()
        texts = t.column("raw_transcription").to_pylist()
        genders = t.column("gender").to_pylist()
        for path, a, text, g in zip(paths, audios, texts, genders):
            base = os.path.basename(path)
            raw = a["bytes"] if isinstance(a, dict) else bytes(a)
            y, sr = sf.read(io.BytesIO(raw), dtype="float32")
            assert sr == SR, (base, sr)
            if y.ndim > 1:
                y = y[:, 0]
            clips.append({
                "id": base,
                "audio": y.astype(np.float32),
                "text": text,
                "gender": gender_map.get(base, "MALE" if g == 0 else "FEMALE"),
            })
    clips.sort(key=lambda c: c["id"])
    return clips


def embed_clips(clips):
    if os.path.isfile(CACHE):
        z = np.load(CACHE, allow_pickle=True)
        if z["ids"].tolist() == [c["id"] for c in clips] and str(z["model"]) == TITANET:
            print(f"loaded cached embeddings ({len(clips)} clips)")
            return z["emb"]
        print("cache stale (clip set or model changed), recomputing")
    import sherpa_onnx

    cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=TITANET, num_threads=1)
    assert cfg.validate()
    ext = sherpa_onnx.SpeakerEmbeddingExtractor(cfg)
    embs = []
    for i, c in enumerate(clips):
        st = ext.create_stream()
        st.accept_waveform(sample_rate=SR, waveform=c["audio"])
        st.input_finished()
        embs.append(np.array(ext.compute(st), dtype=np.float64))
        if (i + 1) % 200 == 0:
            print(f"  embedded {i + 1}/{len(clips)}")
    embs = np.stack(embs)
    os.makedirs(os.path.dirname(CACHE), exist_ok=True)
    np.savez_compressed(CACHE, emb=np.asarray(embs, dtype=np.float32),
                        ids=np.array([c["id"] for c in clips]), model=np.array(TITANET))
    return embs


def _cluster_once(E, G, T_LEAD):
    assign, assign_cluster, centroids, counts = [], [], [], []
    for i in range(len(E)):
        best, bj = -2.0, -1
        for j in range(len(centroids)):
            if G[assign_cluster[j]] != G[i]:
                continue
            s = float(E[i] @ centroids[j])
            if s > best:
                best, bj = s, j
        if bj >= 0 and best >= T_LEAD:
            assign.append(bj)
            centroids[bj] = centroids[bj] + (E[i] - centroids[bj]) / (counts[bj] + 1)
            counts[bj] += 1
        else:
            bj = len(centroids)
            assign.append(bj)
            assign_cluster.append(i)
            centroids.append(E[i].copy())
            counts.append(1)
    centroids = [c / (np.linalg.norm(c) + 1e-12) for c in centroids]
    return assign, assign_cluster, centroids


def pseudo_speakers(clips, embs):
    E = embs / (np.linalg.norm(embs, axis=1, keepdims=True) + 1e-12)
    G = [c["gender"] for c in clips]
    # margin of each clip vs nearest foreign (same-gender) centroid
    for T_LEAD, MARGIN in ((0.78, 0.15), (0.78, 0.10), (0.72, 0.15), (0.72, 0.10),
                           (0.72, 0.05), (0.66, 0.05), (0.66, 0.0)):
        assign, assign_cluster, centroids = _cluster_once(E, G, T_LEAD)
        keep = []
        for i in range(len(clips)):
            own = float(E[i] @ centroids[assign[i]])
            other = max(
                [float(E[i] @ centroids[j]) for j in range(len(centroids))
                 if j != assign[i] and G[assign_cluster[j]] == G[i]] or [-2.0]
            )
            if own - other >= MARGIN:
                keep.append(i)
        by_cl = {}
        for i in keep:
            by_cl.setdefault(assign[i], []).append(i)
        big = {k: v for k, v in by_cl.items() if len(v) >= 6}
        if len(keep) >= 950 and len(big) >= 8:
            print(f"clustering: T_LEAD={T_LEAD} MARGIN={MARGIN} keepers={len(keep)} "
                  f"clusters>={len(big)}")
            return big, E, T_LEAD, MARGIN
    raise RuntimeError("no clustering params met keeper constraints")


def rms(x):
    return float(np.sqrt(np.mean(x.astype(np.float64) ** 2)) + 1e-12)


def dbfs(x_db):
    return 10.0 ** (x_db / 20.0)


def room_noise(n, rng):
    w = rng.standard_normal(n)
    y = np.zeros(n)
    a, acc = 0.08, 0.0
    for i in range(n):
        acc += a * (w[i] - acc)
        y[i] = acc
    y /= rms(y)
    return y.astype(np.float32)


def main():
    force = "--force" in sys.argv
    if os.path.isfile(os.path.join(OUT, "manifest.json")) and not force:
        print("interviews already exist (use --force to rebuild)")
        return 0
    rng = random.Random(SEED)
    nrng = np.random.default_rng(SEED)

    print("loading FLEURS clips ...")
    clips = load_clips()
    print(f"{len(clips)} clips")
    print("embedding clips (titanet-small, 1 thread, deterministic) ...")
    embs = np.asarray(embed_clips(clips), dtype=np.float64)
    print("clustering pseudo-speakers ...")
    big, E, T_LEAD, MARGIN = pseudo_speakers(clips, embs)

    # pseudo-speaker ids ordered by size desc (deterministic)
    order = sorted(big, key=lambda k: (-len(big[k]), k))
    spk_ids = [f"SPK{i:02d}" for i in range(len(order))]
    cl_of = dict(zip(order, spk_ids))
    pools, ptr = {}, {}
    reuse = {"n": 0}
    for k, sid in zip(order, spk_ids):
        members = sorted(big[k])
        rng.shuffle(members)
        pools[sid] = members
        ptr[sid] = 0

    def take(sid):
        if ptr[sid] >= len(pools[sid]):
            extra = pools[sid][:len(pools[sid]) // 2] or pools[sid][:]
            rng.shuffle(extra)
            pools[sid] = pools[sid] + extra
            reuse["n"] += len(extra)
        i = pools[sid][ptr[sid]]
        ptr[sid] += 1
        return i

    gender_of = {sid: clips[big[k][0]]["gender"] for k, sid in zip(order, spk_ids)}
    males = sorted(s for s in spk_ids if gender_of[s] == "MALE")
    females = sorted(s for s in spk_ids if gender_of[s] == "FEMALE")
    usage = {s: 0 for s in spk_ids}

    def pick(need_m, need_f):
        sel = []
        for pool, n in ((males, need_m), (females, need_f)):
            cand = sorted(pool, key=lambda s: (usage[s], s))
            sel.extend(cand[:n])
        for s in sel:
            usage[s] += 1
        return sel

    plan = []
    for i in range(N_FILES_2SPK):
        if i % 2 == 0:
            plan.append(pick(1, 1))
        else:
            plan.append(pick(2, 0) if (i // 2) % 2 == 0 else pick(0, 2))
    for i in range(N_FILES_3SPK):
        plan.append(pick(2, 1) if i % 2 == 0 else pick(1, 2))
    assert len(plan) == N_FILES_2SPK + N_FILES_3SPK

    file_ids = [f"iv{i:02d}" for i in range(len(plan))]
    manifest_files = {}
    total_bc = 0
    for fi, roles in zip(file_ids, plan):
        noisy = (int(fi[2:]) % 2 == 0)  # 12 of 24 files
        target = rng.uniform(300, 390)
        segs, turns = [], []  # (start, end, spk, clip_idx, kind)
        cursor = 0.5
        prev_spk = None
        n_over = 0
        while cursor < target:
            if prev_spk is None:
                spk = roles[0]
            elif rng.random() < 0.72:
                others = [r for r in roles if r != prev_spk]
                spk = rng.choice(others)
            else:
                spk = prev_spk
            ci = take(spk)
            dur = len(clips[ci]["audio"]) / SR
            gap = rng.uniform(0.2, 1.5)
            start = cursor + gap
            if turns and rng.random() < 0.10:
                ov = rng.uniform(0.5, 1.5)
                start = max(0.0, cursor - ov)
                if start < turns[-1][0] + 0.5:
                    start = cursor + gap
                else:
                    n_over += 1
            segs.append((start, start + dur, spk, ci, "turn"))
            cursor = start + dur
            prev_spk = spk
        # enforce >=2 transition overlaps
        tries = 0
        while n_over < 2 and tries < 50:
            tries += 1
            j = rng.randrange(1, len(segs))
            ps, pe, _, _, _ = segs[j - 1]
            s, e, spk, ci, kind = segs[j]
            if kind != "turn" or pe - ps < 3.0:
                continue
            ov = rng.uniform(0.5, 1.5)
            ns = max(ps + 0.5, pe - ov)
            shift = ns - s
            if shift >= 0:
                continue
            segs[j] = (ns, e + shift, spk, ci, kind)
            for k in range(j + 1, len(segs)):
                a, b, sp2, ci2, k2 = segs[k]
                segs[k] = (a + shift, b + shift, sp2, ci2, k2)
            n_over += 1
            cursor += shift
        # backchannel overlays on long turns
        long_idx = [j for j, (s, e, _, _, k) in enumerate(segs)
                    if k == "turn" and e - s >= 6.0]
        rng.shuffle(long_idx)
        n_bc = max(2, int(cursor // 45))
        bc_added = 0
        for j in long_idx[:n_bc]:
            s, e, spk, _, _ = segs[j]
            others = [r for r in roles if r != spk]
            bspk = rng.choice(others)
            bci = take(bspk)
            blen = rng.uniform(0.5, 0.9)
            bs = rng.uniform(s + 1.0, max(s + 1.1, e - 1.5 - blen))
            segs.append((bs, bs + blen, bspk, bci, "backchannel"))
            bc_added += 1
        total_bc += bc_added
        segs.sort()
        # levels + mix
        gains = {spk: rng.uniform(-3, 3) for spk in roles}
        total = cursor + 1.0
        mix = np.zeros(int(total * SR) + 1, dtype=np.float64)
        ref, turn_list = [], []
        for s, e, spk, ci, kind in segs:
            y = clips[ci]["audio"].astype(np.float64)
            if kind == "backchannel":
                y = y[:int((e - s) * SR)]
            y = y / rms(y) * dbfs(-23 + gains[spk] + (-8 if kind == "backchannel" else 0))
            a, b = int(s * SR), int(s * SR) + len(y)
            mix[a:b] += y[:max(0, len(y) - max(0, b - len(mix)))]
            ref.append((s, s + len(y) / SR, spk))
            turn_list.append({
                "speaker": spk, "start": round(s, 3), "end": round(s + len(y) / SR, 3),
                "text": clips[ci]["text"], "clip_id": clips[ci]["id"],
                "gender": clips[ci]["gender"], "partial": kind == "backchannel",
                "backchannel": kind == "backchannel",
            })
        if noisy:
            snr = rng.uniform(15, 25)
            nz = room_noise(len(mix), nrng)
            # speech rms over active regions only
            active = np.zeros(len(mix), dtype=bool)
            for s, e, _ in ref:
                active[int(s * SR):int(e * SR)] = True
            sp_rms = rms(mix[active])
            mix += nz * (sp_rms / dbfs(snr))
        else:
            snr = None
        mix = mix / max(1e-9, np.max(np.abs(mix))) * 0.708
        dur_out = len(mix) / SR
        d = os.path.join(OUT, fi)
        os.makedirs(d, exist_ok=True)
        sf.write(os.path.join(d, "mix.wav"), mix.astype(np.float32), SR, subtype="PCM_16")
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        from diar_common import write_rttm
        write_rttm(os.path.join(d, "ref.rttm"), ref, fi)
        with open(os.path.join(d, "turns.json"), "w") as f:
            json.dump(turn_list, f, indent=1, ensure_ascii=False)
        manifest_files[fi] = {
            "n_speakers": len(roles), "speakers": roles,
            "duration_s": round(dur_out, 2), "n_turns": sum(1 for t in turn_list if not t["backchannel"]),
            "n_backchannels": bc_added, "n_transition_overlaps": n_over,
            "noise_snr_db": round(snr, 1) if snr is not None else None,
            "tune": fi in TUNE_IDS,
        }

    margins = []
    for k, v in big.items():
        c = E[v].mean(axis=0)
        c /= np.linalg.norm(c) + 1e-12
        margins.append(float(np.mean([E[i] @ c for i in v])))
    manifest = {
        "seed": SEED,
        "sources": {
            "fleurs": "https://storage.googleapis.com/xtreme_translations/FLEURS102/es_419.tar.gz "
                      "(dev.tsv/test.tsv transcripts+gender; audio from HF parquet mirror "
                      "google/fleurs es_419 test/validation, no account)",
            "label_embedding": f"nemo_en_titanet_small.onnx (independent family, labelling only)",
        },
        "clustering": {"T_LEAD": T_LEAD, "margin": MARGIN,
                       "n_pseudo_speakers": len(spk_ids), "mean_centroid_sim": margins},
        "pseudo_speakers": [
            {"id": sid, "gender": clips[big[k][0]]["gender"], "n_clips": len(big[k])}
            for k, sid in zip(order, spk_ids)
        ],
        "clip_reuse_refills": reuse["n"],
        "n_backchannel_overlays": total_bc,
        "tune_ids": TUNE_IDS,
        "files": manifest_files,
        "versions": {"numpy": np.__version__, "soundfile": sf.__version__},
    }
    with open(os.path.join(OUT, "manifest.json"), "w") as f:
        json.dump(manifest, f, indent=1)
    durs = [v["duration_s"] for v in manifest_files.values()]
    print(f"wrote {len(plan)} interviews, durations {min(durs):.0f}-{max(durs):.0f}s, "
          f"backchannels {total_bc}, clip refills {reuse['n']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
