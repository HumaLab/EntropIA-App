/**
 * Third-party code notices shown in Settings (T8 S6a fix A4, offline).
 *
 * The Apache-2.0 text is bundled as a static asset (`?raw`, compiled into
 * the JS) so the section works with no network — mirroring
 * `THIRD_PARTY_NOTICES.md`, which stays the authoritative record.
 */

import apacheText from "../assets/licenses/apache-2.0.txt?raw";

export const APACHE_2_0_TEXT: string = apacheText;

export interface ThirdPartyLicense {
  /** Stable id for tests and anchors. */
  id: string;
  /** Upstream project name. */
  project: string;
  /** Upstream repository URL. */
  repository: string;
  /** Pinned upstream commit. */
  commit: string;
  /** SPDX license id. */
  license: string;
  /** Short human-readable notice (paths, grant, NOTICE check). */
  notice: string;
}

export const THIRD_PARTY_LICENSES: ThirdPartyLicense[] = [
  {
    id: "makeacopy-raster",
    project: "MakeACopy",
    repository: "https://github.com/egdels/makeacopy",
    commit: "a72a7cfd9edeec888f6d02efad4f74790fc80777",
    license: "Apache-2.0",
    notice:
      "Document raster (Gray, LazyGradients, Enhance, BlackWhite) copied " +
      "2026-11-24 into the capture plugin " +
      "(plugins/tauri-plugin-capture/android/.../capture/raster/, package " +
      "renamed, modification noted per Apache-2.0 §4(b)). The Enhance code " +
      "is ported from Sheet by the same sole author and contributed to " +
      "MakeACopy by its author under Apache-2.0 (see THIRD_PARTY_NOTICES.md " +
      "for the full license chain). The upstream NOTICE was checked: none " +
      "of its items applies to these files.",
  },
  {
    // T6 S3/S6: on-device speech transcription (Moonshine streaming
    // tiny-es int8, six files) behind the interview «Transcribir»
    // action. Exact revision from ModelCatalog
    // (`asr-moonshine-tiny-es@8779ea4`).
    id: "moonshine-streaming-tiny-es",
    project: "Moonshine",
    repository: "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX",
    commit: "8779ea4b55053cb4ed0343399e2f30d02ba2f994",
    license: "MIT",
    notice:
      "Speech transcription graphs (frontend, int8 encoder/adapter/cross_kv/" +
      "decoder_kv plus tokenizer.json) downloaded on demand by the app " +
      "(plugins/tauri-plugin-capture ModelCatalog `asr-moonshine-tiny-es`, " +
      "see THIRD_PARTY_NOTICES.md). Upstream project moonshine-ai, MIT per " +
      "https://github.com/moonshine-ai/moonshine/blob/main/LICENSE. " +
      "The upstream NOTICE was checked: none of its items applies to these files.",
  },
  {
    // T6 S3/S6: voice activity detection for the transcription job.
    // Exact revision from ModelCatalog (`vad-silero-v5@5cd2ba5`).
    id: "silero-vad-v5",
    project: "Silero VAD",
    repository: "https://github.com/snakers4/silero-vad",
    commit: "5cd2ba54db059f961e7545d4f211b44f005a6dfb",
    license: "MIT",
    notice:
      "Voice activity detection graph (silero_vad.onnx) downloaded on " +
      "demand by the app (plugins/tauri-plugin-capture ModelCatalog " +
      "`vad-silero-v5`, see THIRD_PARTY_NOTICES.md). Upstream project " +
      "snakers4/silero-vad, MIT per " +
      "https://github.com/snakers4/silero-vad/blob/master/LICENSE. " +
      "The upstream NOTICE was checked: none of its items applies to this file.",
  },
  {
    // T6 S3/S6: speaker segmentation for «Separar hablantes». Exact
    // revision from ModelCatalog (`diar-pyannote-seg-3@3.0`, direct
    // `model.onnx` download).
    id: "pyannote-segmentation-3",
    project: "pyannote segmentation",
    repository:
      "https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0",
    commit: "9403a6902bb58e3d5ae8c7e77c3422de279db2e0",
    license: "MIT",
    notice:
      "Speaker segmentation graph (model.onnx) downloaded on demand by " +
      "the app (plugins/tauri-plugin-capture ModelCatalog " +
      "`diar-pyannote-seg-3`, see THIRD_PARTY_NOTICES.md). Upstream " +
      "project pyannote-audio, MIT per " +
      "https://github.com/pyannote/pyannote-audio/blob/develop/LICENSE. " +
      "The upstream NOTICE was checked: none of its items applies to this file.",
  },
  {
    // T6 S3/S6: speaker embeddings for «Separar hablantes». Exact
    // source and revision from ModelCatalog
    // (`diar-wespeaker-resnet34`, upstream release asset from the k2-fsa
    // `speaker-recongition-models` tag — upstream typo kept as-is).
    id: "wespeaker-resnet34",
    project: "WeSpeaker",
    repository: "https://github.com/wenet-e2e/wespeaker",
    commit: "resnet34",
    license: "Apache-2.0",
    notice:
      "Speaker embedding graph (wespeaker_en_voxceleb_resnet34.onnx, k2-fsa " +
      "release asset) downloaded on demand by the app " +
      "(plugins/tauri-plugin-capture ModelCatalog " +
      "`diar-wespeaker-resnet34`, see THIRD_PARTY_NOTICES.md). Upstream " +
      "project wenet-e2e/wespeaker, Apache-2.0 per " +
      "https://github.com/wenet-e2e/wespeaker/blob/master/LICENSE. " +
      "The upstream NOTICE was checked: none of its items applies to this file.",
  },
];
