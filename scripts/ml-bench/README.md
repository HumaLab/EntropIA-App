# ml-bench — Phase-0 CLASSIC vs NEURAL document eval (desktop proxy)

Compares EntropIA's CLASSIC capture pipeline (`AutoCorrect` + `PageOrientation`,
Kotlin) against NEURAL candidates (DocQuadNet-256 corners+mask, PP-LCNet_x1_0_doc_ori)
on the same synthetic images. No device is used: everything runs on a desktop
CPU (onnxruntime / OpenJDK 17, x86-64). Numbers rank methods and bound cost;
on-device latency/RAM/energy are T8.

`fetch_models.py` and `bench_latency.py` already existed and were **not modified**.

## Layout (repo vs scratch)

- Repo (this dir): `make_synthetic.py`, `run_neural.py`, `score.py`,
  `hist_synth.py`, `hist_eval.py`, `README.md`.
- Scratch (never in repo): `/tmp/entropia-ml/` with `venv/`, `models/`,
  `eval/{real_src,images,neural,classic,results.md}`, plus the historical
  archive set below (`hist/`, `hist_ori/`, `hist_syn/`, `hist_real/`).

## Historical archive set (T8; real EntropIA Lite/Pro field material)

63 images from a local EntropIA Lite/Pro store (labor-movement
collections of Mar del Plata: strike bulletins, leaflets, newspaper
clippings, typed resolutions with stamps and signatures, yellowed paper,
bound books). Privacy: every image (source and derived) stays under
`/tmp/entropia-ml/hist*`. The repo gets only `hist_synth.py` (eval-set
builder), `hist_eval.py` (scorer, imports helpers from `score.py`
read-only) and aggregate numbers — never images.

Rebuild from a local store (the manifest maps each `NN.jpg/png` back to
its asset path; the contact sheet `hist/sheet.jpg` shows all sources):

    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/hist_synth.py all  # hist_ori (315) + hist_syn (108) + hist_real (27)
    for d in hist_ori hist_syn hist_real; do
      /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/run_neural.py /tmp/entropia-ml/models /tmp/entropia-ml/$d/images /tmp/entropia-ml/$d/neural
done
    cd apps/mobile/src-tauri/gen/android
    for d in hist_ori hist_syn hist_real; do
      ENTROPIA_EVAL_DIR=/tmp/entropia-ml/$d ENTROPIA_ML_MODELS=/tmp/entropia-ml/models ANDROID_HOME=$HOME/Android/Sdk \
        ./gradlew --offline :tauri-plugin-capture:cleanTestDebugUnitTest :tauri-plugin-capture:testDebugUnitTest --tests '*EvalHarnessTest*'
done
    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/hist_eval.py  # writes hist/eval_tables.md + hist/eval_summary.json

What it builds: `hist_ori` (lossless 0/90/180/270 rotations of all 63
upright sources + one degraded upright variant each), `hist_syn` (each
of the 36 flat pages composited as a photographed document with exact
GT corners: perspective incl. strong, visible paper margin band,
wood/dark/clutter/light-table backgrounds — CC0 Poly Haven textures in
`hist/bg/` with `LICENSES`, or procedural — shadows, noise, blur, JPEG,
fingers), `hist_real` (the 27 phone photos with hand-annotated GT
corners in `hist/gt_real.json`; close-ups without a usable page
boundary are orientation-only). Full tables, method and limits:
`/tmp/entropia-ml/hist/results.md` (scratch). Headline: production
orientation agreement @0.90 applies 83/315 with 5 wrong (all one tiny
source); corners D6 holds (classic detects ~2x DocQuad, DocQuad precise
when it fires); rim edge-content loss is 2-3x plain content loss.

## 0. One-time setup

Python venv (needs `onnxruntime`, `numpy`, `pillow`, `opencv-python-headless`):

    python3 -m venv /tmp/entropia-ml/venv
    /tmp/entropia-ml/venv/bin/pip install onnxruntime numpy pillow opencv-python-headless

Always run python with `-I` (isolated, reproducible imports).

Weights + manifest (already prepared; see `fetch_models.py`):

- `docquadnet-256/docquadnet256_trained_opset17.ort` — input `input`
  [1,3,256,256] float32 RGB 0..1 NCHW, black letterbox; outputs
  `corner_heatmaps` [1,4,64,64] (TL,TR,BR,BL) and `mask_logits` [1,1,64,64].
- `pp-lcnet-doc-ori/inference.{onnx,yml}` — `x` [N,3,224,224], resize_short 256
  + center crop 224, ImageNet mean/std, scale 1/255; labels 0/90/180/270.

Reference implementation of the DocQuad pre/post-processing (ported faithfully
to Python in `run_neural.py`): makeacopy clone at
`/tmp/entropia-audit/repos/egdels__makeacopy` — read with
`git -C <clone> show HEAD:<path>` (blob-filtered clone, no checkout), e.g.
`app/src/main/java/de/schliweb/makeacopy/ml/docquad/DocQuadPostprocessor.java`,
`DocQuadLetterbox.java`, `DocQuadScore.java` and
`.../ml/corners/DocQuadDetector.java` (corner order, peak mode
`REFINE_5X5_QUADRATIC`, black letterbox, confidence = minPeakProb × cornerMaskIou).
makeacopy is Apache-2.0 (c) 2026 Christian Kierdorf; credit is kept here and
no makeacopy code is vendored into the repo.

## 1. Eval set (`make_synthetic.py`)

    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/make_synthetic.py /tmp/entropia-ml/eval --count 120 --seed 7

Renders flat Spanish-text pages (multicolumn newspaper, typewritten record,
handwriting-like letter via Henny Penny) on aged paper with stains, a red
archive stamp, marginal handwritten notes near the edges and corner page
numbers; composites them with random perspective onto wood-like / dark-clutter /
light-table (low contrast) backgrounds, with gradient lighting, shadows, blur,
a skin-colored finger/thumb occluding a margin in ~30 %, and page rotations
0/90/180/270. Saves `<eval>/images/<id>.png + <id>.json` (corners TL,TR,BR,BL
in image px, orientation label, flags). Deterministic for a given seed.

Real scans: place public-domain JPGs in `<eval>/real_src/` (Wikimedia
`Special:FilePath` URLs, user-agent `entropia-ml-bench`); every 6th sample
reuses one as the flat page texture (flag `historical_texture`). If the
download fails, generation continues without that subset.

Note: PNG (not JPEG) — `javax.imageio` is unavailable on the android.jar
unit-test classpath, so the Kotlin harness ships a minimal pure-JVM PNG
reader; there is no JPEG recompression inside the loop.

## 2. Neural runner (`run_neural.py`)

    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/run_neural.py /tmp/entropia-ml/models /tmp/entropia-ml/eval/images /tmp/entropia-ml/eval/neural

Writes `<eval>/neural/<id>.json`: DocQuad quad + confidence + source + mask
stats + suspicious flags, PP-LCNet label/prob on the full image and on the GT
crop, and per-stage timings.

## 3. Classic runner (JVM unit-test harness)

`plugins/tauri-plugin-capture/android/src/test/java/app/tauri/capture/EvalHarnessTest.kt`
is gated by the `entropia.evalDir` system property or `ENTROPIA_EVAL_DIR`
(it self-skips otherwise, so normal runs are unaffected; no `build.gradle.kts`
change was needed). It mirrors `CapturePlugin`'s two decodes (power-of-two
subsample to <=800 px detect / ~1600 px refine, focal null), runs
`AutoCorrect.correct`, plus an oracle `PageOrientation.estimate` on the GT
quad warped at full detail, and writes `<eval>/classic/<id>.json`
(quad in original image px, confidence, rotation, orientation reason, trims,
timings).

    cd apps/mobile/src-tauri/gen/android
    ENTROPIA_EVAL_DIR=/tmp/entropia-ml/eval ANDROID_HOME=$HOME/Android/Sdk \
      ./gradlew :tauri-plugin-capture:cleanTestDebugUnitTest :tauri-plugin-capture:testDebugUnitTest --tests '*EvalHarnessTest*'

## 4. Scorer (`score.py`)

    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/score.py /tmp/entropia-ml/eval  # writes results.md

Detection rate, mean/max corner error (% of image diagonal), polygon IoU,
content-loss (GT page area cut away — the S6-critical metric), excess
background, orientation accuracy (classic abstains: coverage reported
separately), timings; H1 (neural-first, classic fallback below the DocQuad
threshold, abstaining when both miss) and H2 (classic-first, neural when
classic misses or confidence < 0.60); DocQuad threshold sweep.

## Key findings (desktop proxy, 120 images)

- CLASSIC detects 0.667 with IoU 0.982 / content-loss 0.017, but scores 0.00
  detection on light-table (low-contrast) backgrounds; NEURAL@0.5 detects
  0.333 at similar precision (IoU 0.974 / loss 0.021).
- H1/H2 both land at ~0.68 detection with ~0.98 IoU: the neural net adds a few
  pages the classic path misses without hurting the S6 content-loss budget.
- Orientation: PP-LCNet-always 0.908 acc vs classic-first hybrid 0.808 — the
  classic orientation vote is precise when confident (coverage 0.592) but its
  confident errors drag the hybrid below the neural-only score.
- Timings are desktop-only and not phone-predictive (see `results.md`).

## 5. Real-photo eval (T8; no images in repo)

Field photos stay outside the repo under `/tmp/entropia-ml/real/`
(original 3060x4080 JPEGs in `files/photos/`, hand-verified GT in
`gt/<id>.json` with `corners`, `orientation` = clockwise rotation
present in the image, and `gt_provenance`). Only this script and
aggregate numbers enter the repo — never the photos.

Build the eval dir (EXIF-applied, 0.5 BICUBIC downscale to 1530x2040
PNG so the harness subsample math matches a full-res input; GT
corners scaled to PNG px):

    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/real_eval.py  # writes /tmp/entropia-ml/real_eval/{images,scale.json}

Then the same three stages, pointed at the real set (the harness
additionally runs the production orientation path when
`ENTROPIA_ML_MODELS` names a models dir, recording `prod_*` fields
— raw neural vote included — over the SAME warp input production
uses):

    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/run_neural.py /tmp/entropia-ml/models /tmp/entropia-ml/real_eval/images /tmp/entropia-ml/real_eval/neural
    cd apps/mobile/src-tauri/gen/android
    ENTROPIA_EVAL_DIR=/tmp/entropia-ml/real_eval ENTROPIA_ML_MODELS=/tmp/entropia-ml/models ANDROID_HOME=$HOME/Android/Sdk \
      ./gradlew :tauri-plugin-capture:cleanTestDebugUnitTest :tauri-plugin-capture:testDebugUnitTest --tests '*EvalHarnessTest*'
    /tmp/entropia-ml/venv/bin/python -I scripts/ml-bench/score.py /tmp/entropia-ml/real_eval --extra  # appends real-photo sections to results.md

`score.py --extra` never runs without the flag, so the default
synthetic output is byte-identical. It adds: an H2 DocQuad-threshold
sweep, the production-path table, a PP-LCNet threshold sweep
(thresholds 0.5-0.95, true-probability regime) with correct-vs-wrong
probability detail at the production gate 0.90, and a per-image table.

GT fixes are curated in the open: two photos whose pages are visibly
sideways (90 deg CW rotation confirmed by rotating the image back to
readable text, and by both engines agreeing on correction 270) were
labelled `orientation: 0`; they now read `90` with a `rotated` flag
(`real_eval/images/doc-20261124-224316-002.json`,
`doc-20261124-224331-003.json`; source GT under
`/tmp/entropia-ml/real/gt/` fixed identically so rebuilds keep it).

## T2b — Minimal ORT build (status: still blocked, 2026-11-27)

Re-check 2026-11-27 (`git ls-remote https://github.com/microsoft/onnxruntime HEAD`):

    remote: Repository not found.
    fatal: repositorio 'https://github.com/microsoft/onnxruntime/' no encontrado

`curl -I https://github.com/microsoft/onnxruntime` answers HTTP 404 and
`api.github.com/repos/microsoft/onnxruntime` answers `{"message": "Not Found"}`;
the `onnx/onnxruntime` spelling 404s identically, while a control repo
(`torvalds/linux`) answers 200, so this is not a local network failure.
The reduced build was NOT run; no `.so` sizes to report against the
official AAR (36.3 MB installed on arm64, 13.7 MB compressed, per L5).

Readiness if the upstream returns: `build_ort_minimal.sh <work> <models> [abi]`
(JDK/NDK at `~/Android/Sdk`, python at `/tmp/entropia-ml/venv`) already stages
EVERY catalog model the ops config needs — `pp-lcnet-doc-ori`,
`pp-lcnet-textline-ori`, `pp-ocrv6-tiny-det`, `pp-ocrv6-tiny-rec`, `uvdoc`
(Advanced mode), `silero-vad-v5`, plus the `docquadnet-256` operator merge —
then runs `build.py --minimal_build extended --include_ops_by_config` for
`arm64-v8a` and `armeabi-v7a`, printing each `lib*.so` size for the table.

Gradle integration (NOT switched yet): the plugin currently takes
`implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")`
(switchable to `compileOnly` with `-Pentropia.neural=false`). A minimal build
would land as versioned JNI libs beside the plugin (checksums enrolled in the
model catalog like any other weight file), keeping the single-engine layout
and the `consumer-rules.pro` keep rules unchanged. Compare at switch time:
per-ABI installed `.so` bytes vs 36.3 MB (arm64 official), AAB delta, and the
S22 bench (`bench_latency.py` + T8 numbers) before flipping the dependency.
