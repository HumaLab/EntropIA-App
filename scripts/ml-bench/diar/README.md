# T2 — desktop speaker-diarization bench (S2, S3, S4, S5, S6)

Synthetic Spanish interviews with reference diarization; compares two
sherpa-onnx offline-diarization candidates sharing pyannote segmentation 3.0:

- **wes**: WeSpeaker ResNet34 embedding (`wespeaker_en_voxceleb_resnet34.onnx`)
- **ere**: 3D-Speaker ERes2Net embedding (`3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx`)

each run with (a) speaker count known and (b) clustering-threshold auto
(tuned on 4 held-out files, reported on the other 20). No app changes;
everything runs on desktop CPU. Data and models live under
`/tmp/entropia-ml/asr/` (scratch), never in the repo.

## 0. Environment (exact versions)

- `python3 -m venv /tmp/entropia-ml/asr/diar-venv` (Python 3.12.3), then
  `/tmp/entropia-ml/asr/diar-venv/bin/pip install sherpa-onnx soundfile numpy scipy pyarrow psutil`
  → `sherpa_onnx==2.0.3`, `numpy==2.5.5`, `scipy==1.18.1`,
  `soundfile==0.14.0`, `pyarrow==26.0.1`, `psutil==7.2.2`
  (full freeze: `/tmp/entropia-ml/asr/diar-results/versions.txt`).
- Always run with `-I` (isolated). Desktop: Intel i7-14650HX, 24 threads;
  every timed run pins 4 threads (`num_threads=4`, `OMP/ORT_NUM_THREADS=4`).
- Models (public GitHub releases, no account):
  `segmentation-3-0` tarball + the two embeddings above from
  `k2-fsa/sherpa-onnx` releases `speaker-segmentation-models` and
  `speaker-recongition-models` (upstream typo). Segmentation runs at
  fp32 `model.onnx` (5 992 913 bytes).

## 1. Commands (in order)

```sh
V=/tmp/entropia-ml/asr/diar-venv/bin/python
$V -I scripts/ml-bench/diar/fetch_models.py
$V -I scripts/ml-bench/diar/score_diar.py --mode selftest   # DER unit checks
$V -I scripts/ml-bench/diar/generate_interviews.py          # ~10 min, 1 thread
$V -I scripts/ml-bench/diar/run_diar.py --mode sweep --resume
$V -I scripts/ml-bench/diar/score_diar.py --mode tune        # -> sweep.json
$V -I scripts/ml-bench/diar/run_diar.py --mode eval --resume --only wes_known
$V -I scripts/ml-bench/diar/run_diar.py --mode eval --resume --only ere_known
$V -I scripts/ml-bench/diar/run_diar.py --mode eval --resume --only wes_auto
$V -I scripts/ml-bench/diar/run_diar.py --mode eval --resume --only ere_auto
$V -I scripts/ml-bench/diar/score_diar.py --mode eval        # -> results.md/json
```

`--resume` reuses `*_partial.jsonl`; `--only` filters configs. Eval chunks
fit in one shell timeout each (~15–20 min per 20-file config).

## 2. Data (`/tmp/entropia-ml/asr/interviews/`, 262 MB)

- Source: FLEURS es_419 test+validation (public GCS tarball
  `xtreme_translations/FLEURS102/es_419.tar.gz` for transcripts/gender, audio
  from the HF parquet mirror `google/fleurs`; 1316 clips, 4–30 s, no
  speaker IDs). Speaker identity = greedy leader clustering (seed 7) of
  **NeMo Titanet-small** embeddings (independent family, labelling only),
  gender-pure by construction, margin-filtered → 13 pseudo-speakers
  (7 M / 6 F), 1010 keeper clips. Method + margins in `manifest.json`.
- 24 interviews (`iv00`–`iv23`, `mix.wav` 16 kHz PCM16 + `ref.rttm` +
  `turns.json` with `{speaker,start,end,text}` for ASR reuse): 18×2 spk +
  6×3 spk, 311–394 s each; gaps U(0.2,1.5) s; ≥2 transition overlaps
  (0.5–1.5 s) per file; ~7 backchannel overlays per file (first 0.5–0.9 s of
  a spare clip at −8 dB, flagged `partial:true`); room noise (lowpassed
  white) at SNR 15–25 dB on the 12 even files.
- Splits: tune `iv00,iv01,iv02` (2 spk) + `iv18` (3 spk); eval = other 20.

## 3. Results (20 eval files, desktop CPU, 4 threads, cold load included)

| config | DER c0 | DER c.25 | miss.25 | fa.25 | conf.25 | nspk MAE | nspk exact | RTF | peak RSS |
|---|---|---|---|---|---|---|---|---|---|
| wes_known | 0.302 | 0.265 | 77.4s | 0.0s | 7.1s | 0.00 | 1.00 | 0.534 | 270 MB |
| wes_auto | 0.327 | 0.291 | 77.4s | 0.0s | 15.7s | 0.15 | 0.85 | 0.538 | 269 MB |
| ere_known | 0.314 | 0.278 | 77.4s | 0.0s | 11.1s | 0.05 | 0.95 | 0.571 | 408 MB |
| ere_auto | 0.338 | 0.304 | 77.4s | 0.0s | 18.9s | 0.25 | 0.75 | 0.575 | 409 MB |

Tune (DER c.25, 4 files): both embeddings best at threshold **0.65**
(wes 0.336, ere 0.336; neighboring 0.55/0.75 worse). Threshold is a merge
similarity: 0.25 → 30+ speakers, 0.8 → 2 speakers on iv00.

Behaviour notes (all configs): errors are ~90 % **miss**, FA ≈ 0 — the
pipeline is conservative and drops turn onsets (≈66 % of the first 2 s of
each turn uncovered vs ≈30 % overall; e.g. iv04 turn 1 ref 1.9 s → hyp
4.4 s). Overlap regions: 28 % fully missed (backchannel overlays survive
better: recall 0.94 at ≥50 % coverage). Noise 15–25 dB does not move 2-spk
DER (0.250 clean vs 0.247 noisy); noisy 3-spk degrades (0.452, n=2).

DER = frame-based (10 ms) NIST-style implementation in `diar_common.py`,
documented there as dscore-equivalent (Hungarian mapping, collar excludes
0.25 s each side of every reference boundary, overlap-aware); `--mode
selftest` pins 8 hand-computed cases.

## 4. Recommendation for T3

**pyannote-3.0 + WeSpeaker ResNet34, auto threshold 0.65.** Cheapest and
best on every axis that matters on-device: DER c.25 0.291 vs 0.304,
speaker-count exact 0.85 vs 0.75, RTF 0.54 vs 0.58, peak RSS 269 vs 409 MB
(same 26 MB model download). Known-count mode is only ~2.6 pp better, so
estimating the count on-device is not a big sacrifice.

## 5. Phone-integration risks (for T3)

- sherpa-onnx bundles its own onnxruntime — check against the ORT the app
  uses (version/symbol clash, double native lib size).
- The 2 s onset miss is segmentation/post-processing behaviour, not the
  embedding: worth re-checking on-device with streaming segmentation before
  trusting turn boundaries for the transcript alignment.
- RSS above (270–410 MB, desktop, 4 threads, whole-file offline) is not a
  phone budget; on-device needs chunked/streaming inference + 1–2 threads,
  re-benched on the S22.
- Pseudo-speaker references are embedding-clustered, not ground truth:
  absolute DER has a labelling-noise floor; the *ranking* wes > ere is the
  robust read (same references for all configs).
