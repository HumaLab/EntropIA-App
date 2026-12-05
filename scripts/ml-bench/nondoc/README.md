# T35 non-document orientation probe (S5, S6, S8; measurement only)

Answers review caveat L37: the production orientation path (AutoCorrect in
Smart/Advanced mode with the orientation model, T21 confident-model rule,
full-frame scope when no page applies) had never been measured on photos
that are NOT documents.

## What it is

- 40 freely licensed non-document photos (Lorem Picsum, Unsplash License):
  7 people/portraits, 8 landscapes, 7 animals, 7 objects, 4 indoor,
  7 street/city. 3 with legible incidental text (mug label, clock numerals,
  billboards), 4 with minor text (small plates/blurred signs), all labelled.
  One e-reader photo (a book page on screen) was excluded as document-like.
- Lossless 0/90/180/270 rotations of each (160 PNGs) with GT = rotation
  present (same convention as `make_synthetic.py`: a correction is right
  iff `(present + applied) % 360 == 0`).
- Reuses the existing `EvalHarnessTest` unchanged
  (`ENTROPIA_EVAL_DIR=/tmp/entropia-ml/nondoc/rot`,
  `ENTROPIA_ML_MODELS=/tmp/entropia-ml/models_v4`): classic fields plus
  `prod_*` (orientation model) and `prod_both_*` (both models = the real
  Smart/Advanced path: corner v4 `cb76c2f` + orientation `7330ab7`).
  No new JVM test was needed, so none was added.
- `score_nondoc.py` reports per-rotation tables (rotated / correct /
  wrong / unchanged), the incidental-text split, decision source x scope,
  confident stay-upright votes, held close calls, the raw wrong-vote
  ceiling, and the two key questions.

## Result (2026-12-05, `/tmp/entropia-ml/nondoc/rot/results.md`)

Production path (`prod_both_*`, all 160 full-frame scope, no quad applied):

| present | n | rotated | correct | wrong | unchanged |
|---|---|---|---|---|---|
| 0 | 40 | 0 | 0 | 0 | 40 |
| 90 | 40 | 10 | 10 | 0 | 30 |
| 180 | 40 | 12 | 12 | 0 | 28 |
| 270 | 40 | 11 | 11 | 0 | 29 |
| all | 160 | 33 | 33 | 0 | 127 |

- Upright non-documents rotated (all damage): **0/40**.
- Rotated non-documents: helped 33/120, hurt 0/120, unchanged 87/120.
- Classic alone rotated 0/160. Orientation-model-only path == both-models
  path here (the corner model abstained on all 160: `prod_corner_source`
  always `none`, so Smart == Advanced on non-documents).
- Sources of the 45 confident decisions: 21 agreement `neural`, 24 T21
  `neural-alone`, all full-frame; 12 more confident votes said "stay
  upright" on r0 photos (all correct). 7 held votes in [0.80, 0.85) would
  all have been RIGHT (missed helps, no damage). 36 raw wrong model votes,
  max prob 0.791 (below the 0.85 alone-gate; classic never agreed, so none
  applied). Closest calls that stayed safe: 274_r90 (0.847), 30_r180
  (0.846), 1025_r90 (0.841) — all would-have-been-right.
- Text split: plain 25/132 rotated (all right), minor 7/16, text 1/12 —
  no wrong rotations in any group.

## Conclusion

On this probe the full-frame orientation path never damages non-documents
(0 wrong out of 160, 0 rotations of upright photos) and fixes 33/120
rotated ones. The gates (agreement + 0.85 alone) held under a 0.791
wrong-vote ceiling. No rule change is proposed: requiring text evidence in
full-frame scope would only trade the 33 helps (and 12 confident upright
votes) for zero measured damage. Re-check on AGN 1917/1918 still applies
before any future change (no regression run needed: nothing changed).

## Layout (scratch vs repo)

- Scratch (never in the repo): `/tmp/entropia-ml/nondoc/` with `orig/`
  (40 JPGs), `orig_extra/` (22 unused downloads), `sources.csv` (40 rows:
  per-photo source URL, author, Unsplash License), `rot/images/` (160 PNGs
  + GT sidecars), `rot/classic/` (harness output), `rot/results.md`.
- Repo (this dir): `fetch_nondoc.py`, `make_nondoc_eval.py`,
  `score_nondoc.py`, `README.md` — scripts and aggregate method only,
  never photos.

Reproduce:

    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/nondoc/fetch_nondoc.py
    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/nondoc/make_nondoc_eval.py
    cd apps/mobile/src-tauri/gen/android
    ENTROPIA_EVAL_DIR=/tmp/entropia-ml/nondoc/rot ENTROPIA_ML_MODELS=/tmp/entropia-ml/models_v4 \
      ANDROID_HOME=$HOME/Android/Sdk ./gradlew --offline -q \
      :tauri-plugin-capture:cleanTestDebugUnitTest :tauri-plugin-capture:testDebugUnitTest \
      --tests '*EvalHarnessTest*'
    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/nondoc/score_nondoc.py
