# ml-bench/ocr — T38 desktop OCR bench (PP-OCRv6 tiny/small vs latin v5)

Measurement only: page-level CER/WER of four det+rec candidates on a ~25-page
public Spanish sample, plus a 60-line Castilian rec-only set. No app change.

## Scripts

| script | what |
|---|---|
| `fetch_ocr_models.py <makeacopy_clone>` | verify/download pinned ONNX + latin `.ort`/dict, write `/tmp/entropia-ml/ocr/models.json` (revision, sha256, bytes, license) |
| `fetch_data.py` | build the sample in `/tmp/entropia-ml/ocr` (pages, `gt.jsonl`, `sources.csv`) |
| `ocr_pipeline.py` | shared det+rec pipeline: faithful port of the makeacopy pre/post-processing (letterbox stride 32, BGR ImageNet norm, DB post-process with oriented unclip, perspective white-bg crop, rec 48 px/RGB /127.5-1/mipmap, greedy CTC; v6 trailing class = space) |
| `run_ocr.py [--cand A,B,C,D] [--no-ori] [--limit N] [--threads 2]` | run candidates, write `pred_<cand>[_noori].jsonl` |
| `score_ocr.py` | jiwer CER/WER (NFC + collapsed whitespace; primary keeps case+punct, secondary lowercases without punct), per-subset micro+mean, writes `scores.json` |

Needs system `unzip`, `pdftoppm`; venv packages `jiwer`, `pyyaml`, `pyarrow`.

## Candidates

A) v6 tiny det + v6 small rec · B) v6 tiny + v6 tiny · C) v6 small + v6 small ·
D) v5 mobile det + latin v5 rec (reference).
2 CPU threads. Detection letterbox maxSide 1536 for all (production default);
each model's own dict + DB params (0.2/0.4/1.4 tiny, 0.2/0.45/1.4 small,
0.3/0.6/1.5 v5). Optional textline-ori pre-rotation (`--no-ori` disables).

## Results (no-ori; primary normalization; micro CER / WER, mean in results.md)

| cand | forms (10) | handwritten (9) | catmus rec-only (60) | ms/page f/h | size |
|---|---|---|---|---|---|
| A | 0.120 / 0.178 | **0.172** / **0.523** | 0.371 / 0.812 | 3461 / 2096 | 22.94 MB |
| B | 0.120 / 0.182 | 0.256 / 0.701 | 0.464 / 0.927 | 1204 / 1033 | 6.24 MB |
| C | 0.124 / 0.187 | 0.222 / 0.546 | 0.371 / 0.812 | 3559 / 2331 | 31.04 MB |
| D | **0.116** / **0.178** | 0.328 / 0.652 | **0.276** / **0.734** | 3832 / 2671 | 12.98 MB |

Textline-ori pre-rotation hurts forms (+0.03–0.09 CER, flips upright display
type) and helps nothing: do not add it. Blank ruled page (GERMANA p0180,
excluded from CER): emitted chars A 13, B 9, C 2, D 28.

Recommendation: take **A** to the S22 (best handwriting, tied-best forms);
B only if latency forces it; C never beats A; D stays a reference.
Reading order is top-then-left (fails on value-right-of-label/two-column
form layouts — page CER absorbs it as moves).

Full tables, qualitative error notes, model pins and reproduce steps:
`/tmp/entropia-ml/ocr/results.md`.
