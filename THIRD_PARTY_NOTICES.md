# Third-party notices

EntropIA App is MIT-licensed. This file lists third-party source code copied or adapted into this repository, and the rules for adding more.

## Rules for reusing third-party code

1. Only copy code whose repository ships a license file with an OSI-approved permissive license: MIT, Apache-2.0, BSD-2-Clause or BSD-3-Clause. A `license` field in `Cargo.toml` or `package.json` without the license text is not enough; such code is treated as all rights reserved and is not copied.
2. Do not copy or link copyleft code (GPL, AGPL, LGPL) or code under proprietary terms (for example Google ML Kit or Play services).
3. Take code from its original author. If a project ports code from another project, copy it from the original so the license chain stays clean. Exception: when the port and the original are by the same sole copyright holder and that author states in writing that the ported code is contributed under a permissive license, the permissively licensed port may be taken directly — the entry must cite the written grant as evidence.
4. Apache-2.0 code keeps its license header, gains a notice saying it was modified, and is listed below together with the upstream `NOTICE` file contents, if any.
5. AI models need the same check: the model card must state a permissive license, and the exact revision and its sha256 are recorded here.
6. Every entry records the upstream repository, the commit, the license, the copied paths and the local paths.

## Copied or adapted code

### MakeACopy document raster (`Gray`, `LazyGradients`, `Enhance`, `BlackWhite`)

- Upstream: https://github.com/egdels/makeacopy, commit
  `a72a7cfd9edeec888f6d02efad4f74790fc80777` (2026-11-20).
- License: Apache-2.0 (`LICENSE` copied to
  `plugins/tauri-plugin-capture/android/third_party/makeacopy/LICENSE`).
- Upstream paths:
  `app/src/main/java/de/schliweb/makeacopy/utils/image/raster/Gray.java`,
  `.../raster/LazyGradients.java`, `.../raster/Enhance.java`,
  `.../raster/BlackWhite.java`.
- Local paths:
  `plugins/tauri-plugin-capture/android/src/main/java/app/tauri/capture/raster/Gray.java`,
  `.../raster/LazyGradients.java`, `.../raster/Enhance.java`,
  `.../raster/BlackWhite.java` (package renamed to
  `app.tauri.capture.raster`, noted in each file per Apache-2.0 §4(b)).
- License chain (rule 3 exception): `Enhance.java` says it is ported
  from Sheet's `core.image.Enhance`; Sheet
  (https://github.com/egdels/sheet, GPL-3.0-or-later) is by the same
  sole author (Christian Kierdorf), and the MakeACopy README
  (`README.md:384-402` at the pinned commit) states that code ported
  from Sheet is contributed to MakeACopy by its author under the Apache
  License 2.0. That written grant is the evidence the exception
  requires, so the Apache-2.0 grant here is direct from the
  rightsholder. `BlackWhite` uses `Enhance.flatten` and `Gray.luma`
  from the same set.
- Upstream `NOTICE` checked at the pinned commit: its items are OpenCV
  (no longer used — the raster is plain Java), ONNX Runtime (a build-time
  submodule only, not used by these files) and Noto fonts (no longer
  bundled). None applies to the copied files, so no NOTICE text is
  reproduced beyond this record.

### MakeACopy DocQuad pre/post-processing (Kotlin port)

- Upstream: https://github.com/egdels/makeacopy, commit
  `a72a7cfd9edeec888f6d02efad4f74790fc80777` (2026-11-20).
- License: Apache-2.0 (header kept in the ported file, modification
  noted there per Apache-2.0 §4(b)).
- Upstream paths:
  `app/src/main/java/de/schliweb/makeacopy/ml/corners/DocQuadDetector.java`,
  `.../ml/docquad/DocQuadPostprocessor.java`,
  `.../ml/docquad/DocQuadLetterbox.java`,
  `.../ml/docquad/DocQuadScore.java`,
  `.../ml/docquad/DocQuadOrtRunner.java`.
- Local path:
  `plugins/tauri-plugin-capture/android/src/main/java/app/tauri/capture/ml/DocQuadDetector.kt`
  (modified Kotlin port: pure-Kotlin ARGB preprocessing, no
  Bitmap/Canvas, JVM-testable; inference through the shared
  `OnnxEngine` instead of the Android-bound runner; output in
  normalized detection-frame coordinates for the P4 hull policy).
- Upstream `NOTICE` checked at the pinned commit: same record as
  above (OpenCV, ONNX Runtime build-time submodule, Noto fonts —
  none used by these files), so no NOTICE text is reproduced beyond
  this record.

## Runtime-downloaded AI models (not bundled)

These weights are never copied into this repository or the APK. The app
downloads them only when the user asks, pins the revision below and
verifies the sha256 before use (see `ModelCatalog.kt` / `ModelStore.kt`
under `plugins/tauri-plugin-capture/android/src/main/java/app/tauri/capture/ml/`).

### PP-LCNet_x1_0_doc_ori (page orientation)

- Upstream: https://huggingface.co/PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx,
  revision `7330ab7039123e46af2dc03154b9969aa412c61d`.
- File: `inference.onnx` (6 788 069 bytes, sha256
  `af9a0a4f317ff0709ce752067807f819cb15d883f8ecad89f28df1c6ee2d9c92`).
- License: Apache-2.0 for code and weights; license text at
  https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE.
- Used by: the optional INTELLIGENT-mode page-orientation classifier. The
  app keeps all its features without this model.

### DocQuadNet-256 (page corners) — v4 retrained

- Upstream: https://huggingface.co/agusnieto77/docquadnet-256-entropia,
  revision `cb76c2faba994e330e6f272ea5f1af24d388c926` (pinned download URL:
  `.../resolve/cb76c2faba994e330e6f272ea5f1af24d388c926/docquadnet256-entropia-v4.onnx`).
- File: `docquadnet256-entropia-v4.onnx` (13 317 188 bytes, sha256
  `700b533eb6069342c4ab661ac308c5cd38fefcf483443883d8375d3905ef9021`,
  verified by download on 2026-12-01; `license: apache-2.0` on the model card).
- License: Apache-2.0 for code and weights; license text at
  https://github.com/egdels/makeacopy/blob/main/LICENSE.
- Derivative notice (rule 5): v4 is a retrain (derivative) of the v3
  retrain (`docquadnet256-entropia-v3.onnx`, revision
  `3af429a69cccc68a999f736ce73b38de7f425eaa`), itself a derivative of
  MakeACopy DocQuadNet-256 at commit
  `a72a7cfd9edeec888f6d02efad4f74790fc80777` (© 2026 Christian Kierdorf
  / MakeACopy, Apache-2.0). Retrained on the user's 219 annotated field
  photos (agn1912/capturas/agn1915/agn1917/agn1918 ground truth) plus
  synthetics including procedural patterned/fabric weaves; same
  MobileNetV3+FPN I/O contract (ONNX). Previous weights
  (`docquadnet256-entropia-v3.onnx`, 13 317 188 bytes, sha256
  `ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7`)
  and the original
  (`docquadnet256_trained_opset17.ort`, 13 404 960 bytes, sha256
  `f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a`)
  stay usable until the user explicitly updates (atomic swap).
- Training data (per the upstream NOTICE, none of it redistributed
  here): UVDoc (MIT), SmartDoc 2015 (CC-BY-4.0), CORD (CC-BY-4.0) and
  DTD (no explicit license text in the original distribution); the
  weights were trained from scratch (no pretrained backbone).
- Used by: the optional INTELLIGENT-mode page-corner model behind the
  `ml.pageCorners` toggle (Smart/Advanced P4 hull-agreement policy).
  The app keeps all its features without this model.

### UVDoc (curved-page dewarp)

- Upstream: https://huggingface.co/PaddlePaddle/UVDoc_onnx,
  revision `3bcf535371727d11e783101f79a504c68848aae3` (full revision
  resolved from the Hugging Face API on 2026-11-27; the pinned
  download URL is
  `.../resolve/3bcf535371727d11e783101f79a504c68848aae3/inference.onnx`).
- File: `inference.onnx` (31 684 150 bytes, sha256
  `54cab30dc2cf347b4f3d6971c833b1c3d84f5ef17280f1f6d15796bff20e63d6`,
  verified by download to `/tmp` on 2026-11-27).
- License: Apache-2.0 for the ported pipeline code (PaddleX, verified
  in the paddlex 3.7.2 wheel: `image_unwarping/` modules carry
  Apache-2.0 headers) and for the weights (model card `license:
  apache-2.0`); license text at
  https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE.
  The upstream research code (https://github.com/tanguymagne/UVDoc) is
  MIT-licensed (© 2023 Tanguy MAGNE); none of it is copied here, only
  the trained weights descend from it.
- Used by: the optional ADVANCED-mode page dewarp behind the PageEditor
  «Aplanar página» toggle (manual confirm only, suggestion chip from
  the classic curvature gate). The app keeps all its features without
  this model.

## Dependencies

Gradle, Cargo and npm dependencies are listed in their own manifests and lock files. None of them may be proprietary or copyleft; see `docs/research/2026-11-auditoria-reutilizacion.md` («Licencias») for the review.
