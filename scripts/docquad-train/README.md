#!/usr/bin/env python3
"""DocQuadNet-256 retraining (T16: S2, S5, S6, S8).

Goal: retrain/fine-tune DocQuadNet-256 (the corner model used by
AutoCorrect.kt) so it is confident and accurate on open books / bound
volumes / hand-held documents on desks, WITHOUT getting worse on other
document types. Adoption only if, at every crop level L1-L5, no type is
worse on harm than the current model and spreads/hand-held improve
clearly (ship rule, parent task).

Provenance / licensing (verified 2026-11-28):
- Architecture + training code: MakeACopy, commit
  a72a7cfd9edeec888f6d02efad4f74790fc80777
  (https://github.com/egdels/makeacopy), Apache-2.0 (repo LICENSE).
  model_docquad.py / targets.py are verbatim ports of
  training/docquad_m2/model.py and training/docquad_m1/{letterbox,
  targets}.py at that commit (same math, English comments kept).
- Base weights: app/src/main/assets/docquad/
  docquadnet256_trained_opset17.ort at the same commit, sha256
  f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a,
  (c) 2026 Christian Kierdorf, Apache-2.0 (NOTICE section 12:
  "independently created work", MobileNetV3-Large + FPN, 256 in,
  corner_heatmaps [1,4,64,64] + mask_logits [1,1,64,64], opset 17).
- Upstream training data (NOT redistributed here, per their NOTICE 10):
  UVDoc (MIT), SmartDoc 2015 (CC-BY-4.0), CORD (CC-BY-4.0), DTD
  (no explicit license text; background-only, never redistributed).
- This retraining uses NO upstream pixels: real GT = the user's own
  112 private photos under /tmp/entropia-ml (agn1912_eval 50 with
  adjudicated quads + capturas_eval 62; never in the repo) plus fully
  procedural synthetic (own code: wood/desk/cloth backgrounds,
  procedural paper or warped interiors of the user's own photos).
- Limitation (documented, not hidden): the shipped weights are an ORT
  flatbuffer (.ort, magic ORTM), not ONNX protobuf, so there is no
  official ORT->torch weight path. Fine-tuning uses teacher
  distillation from the current ORT (same Apache-2.0 weights,
  same architecture) + supervised GT: the student is anchored to
  current behavior on flat/single documents while GT pulls
  spreads/hand-held. Release artifacts carry the new sha256/size and
  this note in the model card.

I/O contract (drop-in replacement, verified against
DocQuadDetector.kt + run_neural.py):
- input `input` [1,3,256,256] float32 RGB 0..1 NCHW, black 256
  letterbox, PIL-BILINEAR-equivalent resize.
- outputs `corner_heatmaps` [1,4,64,64] logits,
  `mask_logits` [1,1,64,64] logits; confidence =
  minPeakProb * cornerMaskIou (postprocessing unchanged).

Pipeline:
1. data_real.py      GT index + stratified 5-fold splits (data/).
2. cache_teacher.py  ORT logits for the 112 real photos (runs/).
3. train.py          fine-tune per fold (distill_w 0.3, ImageNet
                     backbone init, synth + real mix). Supports
                     --resume from checkpoints/last.pt. Launch
                     DETACHED: nohup setsid ... > runs/<n>/stdout.log
                     2>&1 & (never block one call on a full run).
4. export_onnx.py    checkpoint -> ONNX (opset 17, parity check).
5. eval_folds.py     held-out model-only metrics (MAE/IoU/calibration).
6. eval_policy.py    production-policy mirror L1-L5 + C1 per type/set
                     (validates against results.md C1 row on the
                     current weights).
7. JVM: vote-swap + restore protocol over /tmp eval classic JSONs,
   AutoCorrectFieldLevelsTest / AgnEvalSpreadTest (read-only tests);
   md5-verified restore. Catalog/app code untouched (sha-pinned).

Budgets: all data/checkpoints under /tmp/entropia-ml/docquad-train,
below ~10 GB; each training run <= ~2 h; user photos never in repo.
"""
