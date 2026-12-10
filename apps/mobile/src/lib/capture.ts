/**
 * Typed wrappers over the capture plugin photo commands (T3/T4).
 *
 * Plugin commands follow the plugin's own convention: the command name
 * after the pipe is snake_case, but the argument names are camelCase
 * (the plugin's `#[command]`s carry no `rename_all`, unlike the store
 * commands in `store.ts` which use snake_case args).
 */

import { invoke } from "@tauri-apps/api/core";
import { DETAIL_PREVIEW_MAX_DIMENSION } from "./photo-viewer-math";
import type { Coordinates } from "./gps";
import { normalizeAppLang, normalizeBatchName } from "./gps";
import type { MlMode } from "./settings";

export type CaptureLocation = "written" | "approximate" | "none";

export interface DocumentSession {
  paths: string[];
  /** Per-page location report, parallel to `paths`. */
  locations?: CaptureLocation[];
  /**
   * R6 S6 per-page fix latitude, parallel to `paths` (`null` = no fix).
   * Missing on older natives; GPS off always yields no fix.
   */
  latitudes?: (number | null)[];
  /** R6 S6 per-page fix longitude, parallel to `paths`. */
  longitudes?: (number | null)[];
  /**
   * S6 coarse fallback: per-page horizontal accuracy (meters),
   * parallel to `paths` (`null` = no fix or an older native without
   * the channel). Missing on the EXIF-fallback branch and on older
   * natives; GPS off always yields no accuracies.
   */
  accuracies?: (number | null)[];
  /**
   * Per-shot shutter times (epoch ms), parallel to `paths` (`null`
   * where a shot's time is unknown). Present on new natives; omitted
   * on the EXIF-fallback branch and by older natives (the app falls
   * back to the session-return time).
   */
  takenAt?: (number | null)[];
}

export interface CapturePhotoResult {
  path: string;
  /** `"written"` precise, `"approximate"` coarse, else `"none"`. */
  location?: CaptureLocation;
  /** R6 S6 fix behind the EXIF write; absent when GPS is off or no fix. */
  latitude?: number | null;
  /** R6 S6 fix behind the EXIF write; absent when GPS is off or no fix. */
  longitude?: number | null;
  /**
   * S6 coarse fallback: horizontal accuracy (meters) behind the EXIF
   * write; absent when GPS is off, without a fix, or on older natives.
   */
  accuracy?: number | null;
}

/** R6 S6 current-fix payload (`current_location`): nulls = no fix. */
export interface CurrentLocation {
  latitude?: number | null;
  longitude?: number | null;
  /** S6 coarse fallback: horizontal accuracy (meters); absent without a fix. */
  accuracy?: number | null;
}

export interface LocationPermissionResult {
  granted: boolean;
  precise: boolean;
}

export interface ThumbnailInfo {
  path: string;
  width: number;
  height: number;
}

export interface EditedPhoto {
  path: string;
  width: number;
  height: number;
  bytes: number;
  /** `"written"` when the edit kept the original GPS, else `"none"`. */
  location?: CaptureLocation;
  /**
   * T30-B S6: true when the requested dewarp step applied (the
   * response also carries the model provenance below); false when a
   * best-effort flatten fell back to the geometric edit. Absent on
   * old natives: only read when `dewarpBestEffort` was sent.
   */
  dewarpApplied?: boolean | null;
  /** T30-B S6 provenance of the applied flatten (absent unless applied). */
  dewarpModelId?: string | null;
  dewarpModelVersion?: string | null;
  dewarpModelSha256?: string | null;
  /** T30-B S5 rectangle-rule tau and margin of the A7 grid path. */
  dewarpTau?: number | null;
  dewarpMargin?: number | null;
}

export interface EditCrop {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface EditPoint {
  x: number;
  y: number;
}

export interface EditQuad {
  topLeft: EditPoint;
  topRight: EditPoint;
  bottomRight: EditPoint;
  bottomLeft: EditPoint;
}

/**
 * Edited-output filter (T8 S6a): `original` (default) keeps the pre-filter
 * pipeline; `enhanced` lifts the paper and the ink; `bw` binarizes.
 * Document pages only; photos always use `original`.
 */
export type EditFilter = "original" | "enhanced" | "bw";

export interface EditOptions {
  rotationDegrees?: number;
  straightenDegrees?: number;
  crop?: EditCrop;
  quad?: EditQuad;
  quality?: number;
  filter?: EditFilter;
  /**
   * T12 B: page-dewarp step (UVDoc, Advanced mode). True re-encodes
   * the derived file through the dewarper after perspective/rotation;
   * absent keeps the geometric edit exactly as before.
   */
  dewarp?: boolean | null;
  /**
   * T12 B: effective ml mode travelling with a dewarp request (the
   * native side gates the model on it). Wire-only, never persisted.
   */
  mlMode?: MlMode | null;
  /**
   * T26 S5/S6: enables the aspect guard in the native final warp.
   * The auto-correct autosave passes true only for model-path quads
   * (cornerSource set); classic, manual and old callers omit it and
   * keep the legacy sizing. Wire-only, never persisted.
   */
  aspectGuard?: boolean | null;
  /**
   * T30-B S6: best-effort flatten for the background auto path. When
   * true a failed flatten keeps the geometric edit (the response
   * reports `dewarpApplied: false`) instead of rejecting; false or
   * absent rejects so the editor can say the flatten failed.
   * Wire-only, never persisted.
   */
  dewarpBestEffort?: boolean | null;
}

/** T7 S5c one recordable input (`list_input_devices`, built-in first). */
export type InputDeviceType = "builtin" | "wired" | "usb" | "bluetooth";

export interface InputDevice {
  id: string;
  type: InputDeviceType;
  name: string;
}

export interface InputDeviceRef {
  type: InputDeviceType;
  name: string;
}

/** Live input state of the foreground interview recorder (T5, S2e). */
export type RecordingState = "idle" | "recording" | "paused" | "error";

export interface CaptureRecordingStatus {
  state: RecordingState;
  path?: string | null;
  elapsedMs: number;
  sizeBytes: number;
  /** T7 S5c currently used input (`{type,name}`); builtin when default. */
  inputDevice?: InputDeviceRef | null;
  /** T7 S5c true when the pick failed and the built-in mic is used. */
  inputFallback?: boolean | null;
  /** T7 S5c true after the external mic disconnects mid-recording. */
  inputChanged?: boolean | null;
  error?: string | null;
  resumeOriginalPath?: string | null;
  /** S5a sticky stop reason (`low_space`) kept until the next start. */
  stopReason?: string | null;
  /** S5a free bytes on the recordings volume. */
  freeBytes?: number | null;
  /** S5a estimated recording minutes left. */
  estimatedMinutesLeft?: number | null;
  /**
   * T6 S5b sticky pause reason (`interruption`) while a call holds the
   * recorder paused. A user pause carries no reason.
   */
  pauseReason?: string | null;
  /** T6 S5b audio-timeline ms (pauses excluded) frozen at the auto-pause. */
  interruptionAtMs?: number | null;
  /**
   * T6 S5b true while the call still holds the mic, false once it ended
   * and the paused recorder waits for the user to tap Resume.
   */
  interruptionActive?: boolean | null;
  /**
   * T6 S5b M1 durable session marks (segment-relative audio ms).
   */
  interruptionMarks?: number[] | null;
}

export interface RecordingStart {
  path: string;
}

export interface RecordingStop {
  path: string;
  elapsedMs: number;
  sizeBytes: number;
  /** Audio duration counting ADTS frames (store `duration_ms`). */
  durationMs: number;
}

export interface RecordingLevel {
  amplitude: number;
}

export interface RecordingInfo {
  name: string;
  sizeBytes: number;
  modifiedMs: number;
  status?: string | null;
  durationMs?: number | null;
  discardedBytes?: number | null;
  /** S5a M1: `"low_space"` when space stopped the recording. */
  stopReason?: string | null;
  /** T6 S5b M1 joined-timeline marks on finished sessions. */
  interruptionMarks?: number[] | null;
}

export interface RecoveryEntry {
  path: string;
  frames: number;
  durationMs: number;
  discardedBytes: number;
  maxLossMs: number;
}

/**
 * Starts the foreground interview recorder (AAC-LC in ADTS).
 * T6 S5b L1: `lang` drives the notification language (else device locale).
 * T7 S5c: `inputDeviceId` selects an external mic; omitted keeps the
 * built-in mic with no `setPreferredDevice` call.
 */
export function startRecording(lang?: string, inputDeviceId?: string | null): Promise<RecordingStart> {
  return invoke<RecordingStart>("plugin:capture|start_recording", {
    lang: lang ?? null,
    inputDeviceId: inputDeviceId ?? null,
  });
}

/**
 * T7 S5c recordable inputs from `AudioManager.getDevices(GET_DEVICES_INPUTS)`,
 * built-in first. Empty on desktop/`vite dev` (no native bridge).
 */
export function listInputDevices(): Promise<InputDevice[]> {
  return invoke<InputDevice[]>("plugin:capture|list_input_devices", {});
}

/** Pauses the ongoing recording. */
export function pauseRecording(): Promise<void> {
  return invoke<void>("plugin:capture|pause_recording", {});
}

/** Resumes a paused recording. */
export function resumeRecording(): Promise<void> {
  return invoke<void>("plugin:capture|resume_recording", {});
}

/**
 * Stops the recorder. The returned `durationMs` counts ADTS frames, ready
 * for `store_register_file` with `role: audio`.
 */
export function stopRecording(): Promise<RecordingStop> {
  return invoke<RecordingStop>("plugin:capture|stop_recording", {});
}

/** Current recorder state, elapsed time (pauses excluded) and size. */
export function recordingStatus(): Promise<CaptureRecordingStatus> {
  return invoke<CaptureRecordingStatus>("plugin:capture|recording_status", {});
}

/** Live input level (`MediaRecorder.getMaxAmplitude()`, 0-32767). */
export function recordingLevel(): Promise<RecordingLevel> {
  return invoke<RecordingLevel>("plugin:capture|recording_level", {});
}

/** Finished recordings on disk, newest first. */
export function listRecordings(): Promise<RecordingInfo[]> {
  return invoke<RecordingInfo[]>("plugin:capture|list_recordings", {});
}

/** Interrupted recordings recovered on app start. */
export function recoveryReport(): Promise<{ reports: RecoveryEntry[] }> {
  return invoke<{ reports: RecoveryEntry[] }>("plugin:capture|recovery_report", {});
}

/**
 * Continues an interrupted recording, appending to the same file.
 * T7 S5c: `inputDeviceId` selects the mic for the new segment.
 */
export function resumeInterrupted(path: string, inputDeviceId?: string | null): Promise<RecordingStart> {
  return invoke<RecordingStart>("plugin:capture|resume_interrupted", {
    path,
    inputDeviceId: inputDeviceId ?? null,
  });
}

/**
 * Settings GPS switch: omit `enable` to take the native confirm path
 * (only "Permitir" persists the switch and reports `precise: true`);
 * pass `false` to clear the native switch without a dialog.
 */
/**
 * R6 S6 current GPS fix for interview defaults. Null when GPS is off
 * or no fix qualifies; never throws (the caller falls back to the
 * Ajustes place). GPS-off privacy: the caller skips this call entirely
 * when the setting is off, and the native side returns no fix then.
 */
export async function currentLocation(): Promise<Coordinates | null> {
  try {
    const raw = await invoke<CurrentLocation>("plugin:capture|current_location", {});
    const latitude = raw?.latitude;
    const longitude = raw?.longitude;
    if (typeof latitude === "number" && Number.isFinite(latitude) && typeof longitude === "number" && Number.isFinite(longitude)) {
      return { latitude, longitude };
    }
    return null;
  } catch {
    return null;
  }
}

export function requestLocationPermission(enable?: boolean, lang?: string | null): Promise<LocationPermissionResult> {
  // I8 (a): the app language travels for the native confirm dialog;
  // absent keeps the legacy wire exactly (device locale natively).
  const payload: { enable?: boolean; lang?: string } = {};
  if (enable !== undefined) payload.enable = enable;
  const normalized = normalizeAppLang(lang);
  if (normalized !== null) payload.lang = normalized;
  return invoke<LocationPermissionResult>("plugin:capture|request_location_permission", payload);
}

/**
 * I8 (b): opens the app's page in the system settings
 * (`ACTION_APPLICATION_DETAILS_SETTINGS`) so the user can unblock a
 * denied permission. `PermissionScreen` invokes exactly this command
 * and keeps its manual steps as the fallback when it rejects.
 */
export function openAppSettings(): Promise<void> {
  return invoke<void>("plugin:capture|open_app_settings", {});
}

/**
 * Multi-page CameraX session (Documento): captures pages in a row; «Listo»
 * ends the session and returns every captured path (absolute, inside the
 * app files dir, ready for `store_add_page`).
 *
 * T4 S2: `gpsEnabled` travels from Settings; the native side reports
 * per-page `locations` (`"written" | "none"`) for the no-fix notice.
 *
 * I8 (c): `batchName` names the destination batch for the native top
 * bar («va a {lote}»); absent/blank shows only the mode pill.
 */
export function captureDocumentSession(
  gpsEnabled = false,
  lang?: string,
  batchName?: string | null,
): Promise<DocumentSession> {
  const payload: Record<string, unknown> = {
    gpsEnabled,
    lang: lang ?? null,
  };
  const batch = normalizeBatchName(batchName);
  if (batch !== null) payload.batchName = batch;
  return invoke<DocumentSession>("plugin:capture|capture_document_session", payload);
}

/**
 * One CameraX still for a Foto item (JPEG, no automatic crop).
 *
 * T4 S2: `gpsEnabled` travels from Settings; the result reports `location`.
 */
export function capturePhoto(
  gpsEnabled = false,
  lang?: string,
): Promise<CapturePhotoResult> {
  return invoke<CapturePhotoResult>("plugin:capture|capture_photo", {
    gpsEnabled,
    lang: lang ?? null,
  });
}

/**
 * R11 S11 photo burst: the camera stays open and every shutter press
 * saves one photo (same post-processing as the single shot); «Listo»
 * returns every shot. The app language travels for the camera button
 * labels (`es`/`en`); absent follows the device locale natively.
 * «Volver a sacar» stays on {@link capturePhoto} (single-shot).
 *
 * I8 (c): `batchName` names the destination batch for the native top
 * bar («va a {lote}»); absent/blank shows only the mode pill.
 */
export function capturePhotos(gpsEnabled = false, lang?: string, batchName?: string | null): Promise<DocumentSession> {
  const payload: Record<string, unknown> = {
    gpsEnabled,
    lang: lang ?? null,
  };
  const batch = normalizeBatchName(batchName);
  if (batch !== null) payload.batchName = batch;
  return invoke<DocumentSession>("plugin:capture|capture_photos", payload);
}

/** Small JPEG thumbnail written to the cache dir (never a full image). */
export function thumbnailPhoto(path: string, maxDimension?: number): Promise<ThumbnailInfo> {
  return invoke<ThumbnailInfo>("plugin:capture|thumbnail_photo", {
    path,
    maxDimension: maxDimension ?? null,
  });
}

/**
 * Screen-size preview for the item/page view (T3/T4 blur fix): a natively
 * generated JPEG cached under the same `cacheDir/thumbs` dir, so the
 * `$APPCACHE/thumbs/**` asset scope keeps working. Lists keep the small
 * 512 px thumbnails; only the detail view uses this size.
 */
export function previewPhoto(path: string): Promise<ThumbnailInfo> {
  return thumbnailPhoto(path, DETAIL_PREVIEW_MAX_DIMENSION);
}

/**
 * Native page edit (crop/straighten/rotate/filter) into a NEW JPEG file.
 *
 * T4 S2: `gpsEnabled` travels from Settings; with GPS on the edit keeps
 * the source location, with GPS off it carries none.
 * T8 S6a: `options.filter` transforms only the edited output; omitted
 * (null on the wire) means `original`, exactly the pre-filter pipeline.
 */
export function editPhoto(
  srcPath: string,
  options?: EditOptions,
  gpsEnabled = false,
): Promise<EditedPhoto> {
  const payload: Record<string, unknown> = {
    srcPath,
    rotationDegrees: options?.rotationDegrees ?? null,
    straightenDegrees: options?.straightenDegrees ?? null,
    crop: options?.crop ?? null,
    quad: options?.quad ?? null,
    quality: options?.quality ?? null,
    filter: options?.filter ?? null,
    gpsEnabled,
  };
  // T12 B: the dewarp step and its mode gate travel only when set
  // (absent keeps the pre-T12 wire exactly as before, like `filter`).
  if (options?.dewarp != null) payload["dewarp"] = options.dewarp;
  if (options?.mlMode != null) payload["mlMode"] = options.mlMode;
  // T26 S5/S6: the aspect-guard flag travels only when set (absent
  // keeps the legacy sizing, like `dewarp`).
  if (options?.aspectGuard != null) payload["aspectGuard"] = options.aspectGuard;
  // T30-B S6: best-effort travels only when set (absent rejects on
  // flatten failure, like before).
  if (options?.dewarpBestEffort != null) payload["dewarpBestEffort"] = options.dewarpBestEffort;
  return invoke<EditedPhoto>("plugin:capture|edit_photo", payload);
}

/**
 * S9d automatic capture correction: computes the edit params natively
 * (high-confidence quad, straightening angle, margin crop) on a single
 * daemon executor, one job at a time. `jobKey` lets the UI cancel the
 * job when its page or item is deleted. The returned shape mirrors
 * `edit_photo` inputs: `quad` is null below the gate, `crop` travels
 * only without a quad (with a quad the trim folds into its corners).
 *
 * T6 S7 phase-1c: `ml` carries the effective Settings (`mode` + the
 * `docOrientation` toggle) to the native side, the same way `gpsEnabled`
 * and `lang` travel; the native enables the neural orientation only when
 * the mode, the toggle, the ORT runtime and the installed model agree.
 * Missing (old callers) means classic. The provenance fields
 * (`orientationSource` et al.) feed `edit_state.edit_json` via
 * `withOrientationProvenance` (phone-local, never exported).
 */
export interface AutoCorrectResult {
  quad: EditQuad | null;
  straightenDegrees: number;
  crop?: EditCrop | null;
  confidence: number;
  /** R9d quarter-turn correction (0/90/180/270, 0 when gated). */
  rotationDegrees: number;
  /** R9d |ascender score| for the log (0 when gated). */
  orientationConfidence: number;
  /** T6 S7/D8 provenance: `"neural" | "classic" | "none"`. */
  orientationSource?: string | null;
  /** T6 S7/D8 provenance: model id/version/sha256 (neural only). */
  orientationModelId?: string | null;
  orientationModelVersion?: string | null;
  orientationModelSha256?: string | null;
  /** T6 S7/D8 provenance: max-class probability (neural) or classic score. */
  orientationProbability?: number | null;
  /**
   * B/D8 consulted vote: true when the native side consulted the
   * neural model, even when the vote lost or inference failed.
   * Absent on old natives and in classic mode.
   */
  orientationNeuralConsulted?: boolean | null;
  /** B/D8 raw neural vote: rotation the model voted for. */
  orientationNeuralRotation?: number | null;
  /** B/D8 raw neural vote: max-class probability of that vote. */
  orientationNeuralProbability?: number | null;
  /**
   * T5c/T9 A: scope of the orientation decision (`"full-frame"`
   * when the rotation was decided on the whole unwarped frame with
   * no quad; absent on the page path and on old natives.
   */
  orientationScope?: string | null;
  /**
   * T5/T6 S5-S6/D8 corner provenance: `"classic+model-hull"` when
   * the hull of the classic and model quads applied, else `"none"`.
   */
  cornerSource?: string | null;
  /** T5/T6 S5-S6/D8 corner model id/version/sha256 (when consulted). */
  cornerModelId?: string | null;
  cornerModelVersion?: string | null;
  cornerModelSha256?: string | null;
  /** T5/T6 S5-S6/D8 corner model confidence of the consulted guess. */
  cornerModelConfidence?: number | null;
  /** T5/T6 S5-S6/D8 quad IoU(classic, model) the agreement gate read. */
  cornerAgreementIoU?: number | null;
  /**
   * T9 rescue/hull safety outset (% of the page diagonal) the native
   * side applied (0 when no outset quad applied). Present exactly
   * when the corner policy keys are; absent on old natives.
   */
  cornerOutsetPct?: number | null;
  /**
   * D6 step 3: the «Recorte automático» slider level (1..5) the native
   * side applied, plus the measured gates of that preset. Present only
   * when a corner model ran; absent on old natives and in classic mode.
   */
  cornerPolicyLevel?: number | null;
  /** T19 S5-S8: preset-table identity (`"legacy-v1"` | `"v3-v1"`). */
  cornerPolicyTable?: string | null;
  cornerPolicyAgreementIou?: number | null;
  cornerPolicyModelConfidence?: number | null;
  /** Null when the high-agreement path is off (L1 «Prudente»). */
  cornerPolicyHighAgreementIou?: number | null;
  /** Null when the rescue is off (L1 «Prudente»). */
  cornerPolicyRescueConfidence?: number | null;
  cornerPolicyRescueOutsetPct?: number | null;
  /**
   * D6 step 4: the hull/agreement-quad safety outset (% of the page
   * diagonal) of the applied preset. Present exactly when the other
   * policy keys are; absent on old natives.
   */
  cornerPolicyHullOutsetPct?: number | null;
  /**
   * T30-B S5/S6: the background worker decided the automatic flatten
   * (frozen A7 variant, reversible `dewarp` edit param). Present only
   * in Advanced auto mode with the grid weights; absent/false on old
   * natives and outside it.
   */
  dewarpAuto?: boolean | null;
  /** T30-B S6 provenance of the flatten weights that will run. */
  dewarpModelId?: string | null;
  dewarpModelVersion?: string | null;
  dewarpModelSha256?: string | null;
  /** T30-B S5 rectangle-rule tau and margin of the A7 grid path. */
  dewarpTau?: number | null;
  dewarpMargin?: number | null;
  /**
   * T5/T6 S6/D8: true when a corner model was present and ran on the
   * detection input, even when the vote lost (abstain, S6) or
   * inference failed. Absent on old natives and in classic mode.
   */
  cornerConsulted?: boolean | null;
  /**
   * T12 A: best-candidate quad on policy abstain (additive). The
   * preferred proposal (agreement hull, else classic quad, else a
   * confident model quad) with its source and confidence. The editor
   * button reads it; the background job never applies it. Absent on
   * old natives and in classic mode.
   */
  cornerCandidateQuad?: EditQuad | null;
  cornerCandidateSource?: string | null;
  cornerCandidateConfidence?: number | null;
}

/**
 * T6 S7 phase-1c: the effective Settings (`mode` + the `docOrientation`
 * toggle) travelling to the native `auto_correct` job. Single
 * definition (R2-005): `auto-correct.ts` reuses this one instead of
 * declaring its own. Missing/null (old callers) means classic.
 * T5/T6 S5-S6: `pageCorners` travels the same way for the optional
 * corner model (Smart/Advanced P4 hull agreement).
 */
export interface MlOrientationRequest {
  mode?: MlMode | null;
  docOrientation?: boolean | null;
  pageCorners?: boolean | null;
  /**
   * D6 step 3: the «Recorte automático» slider level (1..5, default 3)
   * travelling to the native `auto_correct` job like `pageCorners`;
   * the native side clamps it and maps it to the measured preset.
   * Missing/null (old callers) means 3 (the current measured gates).
   */
  cropLevel?: number | null;
  /**
   * T30-B S7: the «Aplanar páginas curvas automáticamente» switch
   * travelling to the native `auto_correct` job like `pageCorners`.
   * Missing/null (old callers) means true (the default ON).
   */
  flattenAuto?: boolean | null;
}

export async function autoCorrectPhoto(
  path: string,
  jobKey: string,
  ml?: MlOrientationRequest,
): Promise<AutoCorrectResult> {
  const raw = await invoke<{
    quad?: EditQuad | null;
    straightenDegrees?: number;
    crop?: EditCrop | null;
    confidence?: number;
    rotationDegrees?: number;
    orientationConfidence?: number;
    orientationSource?: string | null;
    orientationModelId?: string | null;
    orientationModelVersion?: string | null;
    orientationModelSha256?: string | null;
    orientationProbability?: number | null;
    orientationNeuralConsulted?: boolean | null;
    orientationNeuralRotation?: number | null;
    orientationNeuralProbability?: number | null;
    orientationScope?: string | null;
    cornerSource?: string | null;
    cornerModelId?: string | null;
    cornerModelVersion?: string | null;
    cornerModelSha256?: string | null;
    cornerModelConfidence?: number | null;
    cornerAgreementIoU?: number | null;
    cornerOutsetPct?: number | null;
    cornerConsulted?: boolean | null;
    cornerCandidateQuad?: EditQuad | null;
    cornerCandidateSource?: string | null;
    cornerCandidateConfidence?: number | null;
    cornerPolicyLevel?: number | null;
    cornerPolicyTable?: string | null;
    cornerPolicyAgreementIou?: number | null;
    cornerPolicyModelConfidence?: number | null;
    cornerPolicyHighAgreementIou?: number | null;
    cornerPolicyRescueConfidence?: number | null;
    cornerPolicyRescueOutsetPct?: number | null;
    cornerPolicyHullOutsetPct?: number | null;
    dewarpAuto?: boolean | null;
    dewarpModelId?: string | null;
    dewarpModelVersion?: string | null;
    dewarpModelSha256?: string | null;
    dewarpTau?: number | null;
    dewarpMargin?: number | null;
  }>(`plugin:capture|auto_correct`, {
    path,
    jobKey,
    mlMode: ml?.mode ?? null,
    mlDocOrientation: ml?.docOrientation ?? null,
    mlPageCorners: ml?.pageCorners ?? null,
    mlCropLevel: ml?.cropLevel ?? null,
    mlFlattenAuto: ml?.flattenAuto ?? null,
  });
  return {
    quad: raw?.quad ?? null,
    straightenDegrees: raw?.straightenDegrees ?? 0,
    crop: raw?.crop ?? null,
    confidence: raw?.confidence ?? 0,
    rotationDegrees: raw?.rotationDegrees ?? 0,
    orientationConfidence: raw?.orientationConfidence ?? 0,
    orientationSource: raw?.orientationSource ?? null,
    orientationModelId: raw?.orientationModelId ?? null,
    orientationModelVersion: raw?.orientationModelVersion ?? null,
    orientationModelSha256: raw?.orientationModelSha256 ?? null,
    orientationProbability: raw?.orientationProbability ?? null,
    orientationNeuralConsulted: raw?.orientationNeuralConsulted ?? null,
    orientationNeuralRotation: raw?.orientationNeuralRotation ?? null,
    orientationNeuralProbability: raw?.orientationNeuralProbability ?? null,
    orientationScope: raw?.orientationScope ?? null,
    cornerSource: raw?.cornerSource ?? null,
    cornerModelId: raw?.cornerModelId ?? null,
    cornerModelVersion: raw?.cornerModelVersion ?? null,
    cornerModelSha256: raw?.cornerModelSha256 ?? null,
    cornerModelConfidence: raw?.cornerModelConfidence ?? null,
    cornerAgreementIoU: raw?.cornerAgreementIoU ?? null,
    cornerOutsetPct: raw?.cornerOutsetPct ?? null,
    cornerConsulted: raw?.cornerConsulted ?? null,
    cornerCandidateQuad: raw?.cornerCandidateQuad ?? null,
    cornerCandidateSource: raw?.cornerCandidateSource ?? null,
    cornerCandidateConfidence: raw?.cornerCandidateConfidence ?? null,
    cornerPolicyLevel: raw?.cornerPolicyLevel ?? null,
    cornerPolicyTable: raw?.cornerPolicyTable ?? null,
    cornerPolicyAgreementIou: raw?.cornerPolicyAgreementIou ?? null,
    cornerPolicyModelConfidence: raw?.cornerPolicyModelConfidence ?? null,
    cornerPolicyHighAgreementIou: raw?.cornerPolicyHighAgreementIou ?? null,
    cornerPolicyRescueConfidence: raw?.cornerPolicyRescueConfidence ?? null,
    cornerPolicyRescueOutsetPct: raw?.cornerPolicyRescueOutsetPct ?? null,
    cornerPolicyHullOutsetPct: raw?.cornerPolicyHullOutsetPct ?? null,
    dewarpAuto: raw?.dewarpAuto ?? null,
    dewarpModelId: raw?.dewarpModelId ?? null,
    dewarpModelVersion: raw?.dewarpModelVersion ?? null,
    dewarpModelSha256: raw?.dewarpModelSha256 ?? null,
    dewarpTau: raw?.dewarpTau ?? null,
    dewarpMargin: raw?.dewarpMargin ?? null,
  };
}

/** S9d drops a pending/running `auto_correct` job (best-effort). */
export function cancelAutoCorrectJob(jobKey: string): Promise<void> {
  return invoke<void>(`plugin:capture|cancel_auto_correct`, { jobKey });
}
/**
 * Automatic corner suggestion (T10 S6c): pure-Kotlin detector over a
 * downscaled copy (long edge ~640 px). Returns the preloaded handles
 * plus confidence, or a null quad below the floor. The UI preloads the
 * handles and shows the «suggested» notice; it never auto-applies.
 */
export interface SuggestCornersResult {
  quad: EditQuad | null;
  confidence: number;
}

export async function suggestCorners(path: string): Promise<SuggestCornersResult> {
  const raw = await invoke<{ quad?: EditQuad | null; confidence?: number }>(
    "plugin:capture|suggest_corners",
    { path },
  );
  // The native side omits `quad` below the floor: normalize to null so
  // the UI falls back to the inset default (never auto-applies).
  return { quad: raw?.quad ?? null, confidence: raw?.confidence ?? 0 };
}

/**
 * T12 B S5: curvature evaluation for the «Página curva detectada»
 * suggestion chip. Replays the current geometric params (quad wins)
 * and reports the gate metrics plus the advisory `curved` flag.
 * `options` mirrors `edit_photo` geometry; `null`/missing means the
 * unwarped frame. Never auto-applies: the user confirms any dewarp.
 */
export interface CurvatureScore {
  nlines: number;
  bow: number;
  angvar: number;
  tilt: number;
  kink: number;
  coverage: number;
  curved: boolean;
}

export async function evaluateCurvature(
  path: string,
  options?: EditOptions,
): Promise<CurvatureScore> {
  const raw = await invoke<{
    nlines?: number;
    bow?: number;
    angvar?: number;
    tilt?: number;
    kink?: number;
    coverage?: number;
    curved?: boolean;
  }>(`plugin:capture|evaluate_curvature`, {
    path,
    rotationDegrees: options?.rotationDegrees ?? null,
    straightenDegrees: options?.straightenDegrees ?? null,
    crop: options?.crop ?? null,
    quad: options?.quad ?? null,
  });
  return {
    nlines: raw?.nlines ?? 0,
    bow: raw?.bow ?? 0,
    angvar: raw?.angvar ?? 0,
    tilt: raw?.tilt ?? 0,
    kink: raw?.kink ?? 0,
    coverage: raw?.coverage ?? 0,
    curved: raw?.curved ?? false,
  };
}

export interface ExportSaveReport {
  bytesWritten: number;
  elapsedMs: number;
}

/**
 * T6 Export (S2f): share the v1 package from `cache/export/` through the
 * Android share sheet (FileProvider). The zip stays when the sheet returns.
 */
export function shareExport(fileName: string): Promise<void> {
  return invoke<void>("plugin:capture|share_export", { fileName });
}

/**
 * T6 Export (S2f): save the v1 package through SAF
 * (`ACTION_CREATE_DOCUMENT`). No `resolveActivity` pre-check (phase-0 fix).
 */
export function saveExport(fileName: string): Promise<ExportSaveReport> {
  return invoke<ExportSaveReport>("plugin:capture|save_export", { fileName });
}

/**
 * T42 S7 one recognized text line with its confidence and quad box.
 */
export interface OcrLine {
  text: string;
  score: number;
  /** Four corner points (x1,y1,…,x4,y4) in image pixels. */
  box: number[];
}

/** T42 S7 `recognize_text` result: full text plus per-line detail. */
export interface OcrResult {
  text: string;
  lines: OcrLine[];
  width: number;
  height: number;
  modelId: string;
  modelVersion: string;
  modelSha256: string;
  ms: number;
  /**
   * T52 S4 partial page: the 45 s budget cut the run or the 300-box
   * cap dropped lines; `text` holds what was read. Absent on older
   * natives (a missing key means a whole page, never partial).
   */
  truncated?: boolean;
}

/**
 * T42 S7 on-demand text recognition over one page image (D2: never
 * automatic). `path` is the page's current image — the edited file
 * when it exists, else the original — and follows the capture
 * convention (camelCase arg, like `thumbnailPhoto`). Rejects with
 * the Kotlin `OCR_ERR_*` literals when the model is missing or the
 * recognition fails.
 *
 * T49 S7: optional `model` selects the weights (`"ocr"` good,
 * `"ocr-fast"` fast). Passed as `model` only when given, so the
 * call shape without it stays exactly `{path}` (the Kotlin side
 * defaults to the good model); the parallel Kotlin worker accepts it.
 */
export function recognizeText(path: string, opts?: { model?: string }): Promise<OcrResult> {
  if (opts?.model != null) {
    return invoke<OcrResult>("plugin:capture|recognize_text", { path, model: opts.model });
  }
  return invoke<OcrResult>("plugin:capture|recognize_text", { path });
}
