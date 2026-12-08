# T1: desktop Spanish ASR benchmark (Moonshine streaming tiny-es vs Whisper)

No app changes. Everything runs on desktop CPU with onnxruntime; models and
data live under `/tmp/entropia-ml/asr/` (never in the repo).

## Candidates and runtime paths (all with the same 4 CPU threads)

- `moonshine-int8`: Moonshine streaming tiny-es (MIT) via the five-graph ONNX
  runtime (`Masterx/moonshine-streaming-tiny-es-ONNX`, official `export.py`
  recipe, opset 17): frontend (fp32) -> encoder -> adapter -> cross_kv ->
  decoder_kv greedy loop, `moonshine_onnx.py`. Encoder runs in the documented
  sliding-window mode (96 past + new frames, 16 lookahead, verified
  transcript-identical to whole-utterance mode on a parity sample; peak RSS on
  79 s drops from ~1.8 GB to ~0.2 GB). int8 graphs used (ORT dynamic quant);
  frontend is fp32-only by design.
- `whisper-tiny/base/small`: sherpa-onnx `OfflineRecognizer.from_whisper`
  (sherpa-onnx 2.0.3), int8 encoder+decoder from
  `csukuangfj/sherpa-onnx-whisper-{tiny,base,small}`, `language="es"`,
  `task="transcribe"`, greedy. sherpa truncates waves to the first 30 s, so
  long-form clips are pre-segmented at oracle pauses (<=30 s) — the same
  chunking a phone integration would need.

## Data (`fetch_data.py`)

- FLEURS es_419 test, raw TSV + `audio/test.tar.gz` from `google/fleurs`
  (908 utterances, 0 seed effects; manifest `data/fleurs_es419_test/`).
- Long-form: 6 x ~5 min concatenations of test utterances with seeded
  0.3-1.0 s digital-silence pauses (seed 7, no utterance reuse across clips);
  reference = joined raw transcripts; `data/longform/boundaries.json` keeps
  oracle pause locations. Two variants: raw oracle segmentation (whisper
  <=30 s packs; moonshine endpointed per-utterance slices = energy-endpointer
  deployment) and a shared Silero VAD front-end (`vad_segment.py`, window-fed
  sherpa VAD over `/tmp/entropia-ml/models/silero-vad-v5/silero_vad.onnx`).
  A <=80 s-pack stress probe for Moonshine documents the early-EOS limit.
- Silence: 3 x 10 s (digital silence, white noise, pink-ish noise).
- Interviews: diarization bench per-turn audio (`/tmp/entropia-ml/asr/
  interviews/iv00-iv03`, 134 turns), decoded per reference turn boundary.

## Normalization (identical for ref and hyp)

normalized: NFKC, lowercase, non-alphanumeric -> space (unicode-aware, keeps
accents/ñ/digits), collapse spaces. Digit strings stay digit tokens
("11:35" -> "11 35"); spelled-out-vs-digits errors remain and are quantified
with the digit-ref split. raw-ish: lowercase + space-collapse only.

## Commands (always `python -I`; venv `/tmp/entropia-ml/venv`)

Versions: sherpa-onnx 2.0.3, onnxruntime 1.32.0, soundfile 0.14.0,
huggingface_hub 2.6.0, tokenizers 0.23.3, jiwer 4.0. Model revisions:
`models/MANIFEST.json` (whisper csukuangfj exports; moonshine Masterx ONNX).

```bash
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/fetch_data.py
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/fetch_models.py
# test set (chunked, resume-safe; moonshine full 908, base 407, small 300)
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/run_bench.py --models moonshine-int8 --sets test
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/run_bench.py --models whisper-base --sets test --offset 30 --count 370
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/run_bench.py --models whisper-small --sets test --offset 30 --count 90  # +92/+59 chunks to 300
# long-form raw + shared-VAD front-end, silence
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/run_bench.py --models MO --sets longform,silence
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/run_vadbench.py --models MO --clips 0,1,2,3,4,5
# interviews (iv00-iv03, 134 turns)
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/run_interviews.py --models MO --ivs iv00,iv01,iv02,iv03
# isolated peak RSS on fixed 60 s clip
/usr/bin/time -v /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/rss_probe.py MO
/tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/asr/score.py  # -> results/results_table.md
```

## Headline results (`results/results_table.md`, `results/scores.json`)

test WER norm: moonshine-int8 0.0655 (n=908), whisper-small 0.0581 (n=300),
whisper-base 0.1216 (n=407), whisper-tiny 0.2165 (n=30 subset).
Long-form VAD WER: moonshine 0.0860, small 0.0623, base 0.1226, tiny 0.2262
(VAD segmentation helps tiny most: 0.3810 -> 0.2262).
Silence raw: every model outputs text on 3/3 probes (moonshine invents fluent
Spanish with repetition loops; whisper emits `[Música]`/`[SILENCIO]`);
with the VAD front-end all are empty (0/3).
Interviews main turns (no partial/backchannel): small 0.0589, moonshine
0.0816, base 0.1263, tiny 0.3253.
Size int8: moonshine 50 MB, tiny 103 MB, base 160 MB, small 375 MB.
Peak RSS (60 s clip, isolated): 444 / 541 / 765 / 1460 MB.
Moonshine <=80 s packs collapse (WER 0.6052, decoder early-EOS at ~90
tokens): the app must endpoint at pauses (<=~30 s), never feed minutes.

## Phone-integration notes

- sherpa Whisper >30 s truncation: the app must chunk + stitch (or VAD).
- Moonshine: ship windowed streaming encoder (flat ~0.2-0.5 GB), endpoint at
  pauses; whole-utterance encoder mode transiently needs ~1.8 GB at 79 s.
- Both need the Silero VAD gate (already in `/tmp/entropia-ml/models/`
  as v4/v5): without it, silence hallucinates on every model.
- Watch ORT version conflict: sherpa-onnx bundles its own ORT; the app's ORT
  must match (bench ORT 1.32.0).
