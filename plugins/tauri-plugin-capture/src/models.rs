use serde::{Deserialize, Serialize};

/// State of the field recording.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum RecordingState {
    Idle,
    Recording,
    Paused,
    Error,
}

/// Current status of the recording.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordingStatus {
    pub state: RecordingState,
    #[serde(default)]
    pub path: Option<String>,
    /// T15 P2: path of the original file being resumed (`None` when
    /// this session is not a resume or on older natives). Kotlin
    /// `getStatus` puts it and `capture.ts` declares it; the Rust
    /// bridge carries it so the UI can show the resume source.
    #[serde(default)]
    pub resume_original_path: Option<String>,
    pub elapsed_ms: u64,
    pub size_bytes: u64,
    /// Human-readable failure reason, present only when `state` is `Error`.
    #[serde(default)]
    pub error: Option<String>,
    /// S5a: sticky stop reason (`"low_space"`) kept after a space stop
    /// until the next start. Missing on older natives.
    #[serde(default)]
    pub stop_reason: Option<String>,
    /// T6 S5b: sticky pause reason (`"interruption"`) while a call holds
    /// the recorder paused. A user pause carries no reason. Missing on
    /// older natives.
    #[serde(default)]
    pub pause_reason: Option<String>,
    /// T6 S5b: audio-timeline ms (pauses excluded) frozen at the
    /// auto-pause; the UI adds one marker here through the store.
    #[serde(default)]
    pub interruption_at_ms: Option<u64>,
    /// T6 S5b: true while the call still holds the mic, false once it
    /// ended and the paused recorder waits for the user to tap Resume.
    #[serde(default)]
    pub interruption_active: Option<bool>,
    /// T6 S5b M1 durable session marks (segment-relative audio ms).
    /// Missing on older natives.
    #[serde(default)]
    pub interruption_marks: Option<Vec<u64>>,
    /// T7 S5c currently used input (`{type, name}`). Missing on older natives.
    #[serde(default)]
    pub input_device: Option<InputDeviceRef>,
    /// T7 S5c true when the pick failed and the built-in mic is used.
    /// Missing on older natives.
    #[serde(default)]
    pub input_fallback: Option<bool>,
    /// T7 S5c true after the external mic disconnects mid-recording.
    /// Missing on older natives.
    #[serde(default)]
    pub input_changed: Option<bool>,
    /// S5a: free bytes on the recordings volume. Missing on older natives.
    #[serde(default)]
    pub free_bytes: Option<u64>,
    /// S5a: estimated recording minutes left. Missing on older natives.
    #[serde(default)]
    pub estimated_minutes_left: Option<u64>,
}

/// T7 S5c selectable input bucket, mirroring the Kotlin `InputDevices` map.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum InputDeviceType {
    Builtin,
    Wired,
    Usb,
    Bluetooth,
}

/// T7 S5c one recordable input: stable device `id`, bucket `type`, product `name`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct InputDevice {
    pub id: String,
    #[serde(rename = "type")]
    pub device_type: InputDeviceType,
    pub name: String,
}

/// T7 S5c currently used input reported in status (`{type, name}`).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct InputDeviceRef {
    #[serde(rename = "type")]
    pub device_type: InputDeviceType,
    pub name: String,
}

/// Multi-page CameraX session (T3): every path captured before «Listo».
/// T4 S2 GPS: `locations` parallels `paths` (`"written" | "none"` per page).
/// R6 S6: `latitudes`/`longitudes` parallel `paths` with the fix used for
/// the EXIF write (`None` when the page carries no fix); the UI formats
/// them as the default place. GPS off always yields `None`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DocumentSession {
    pub paths: Vec<String>,
    #[serde(default)]
    pub locations: Vec<String>,
    #[serde(default)]
    pub latitudes: Vec<Option<f64>>,
    #[serde(default)]
    pub longitudes: Vec<Option<f64>>,
    /// S6 provenance: per-shot shutter times (epoch ms) parallel to
    /// `paths` (`None` where a shot's time is unknown). Missing on the
    /// EXIF-fallback branch and on older natives: None, never a
    /// fabricated time (the UI falls back to the session-return time).
    #[serde(default)]
    pub taken_at: Option<Vec<Option<i64>>>,
    /// S6 coarse fallback: per-shot horizontal accuracies (m) parallel
    /// to `paths` (`None` where a shot has no fix or the native
    /// predates the channel). Missing on older natives: None, never a
    /// fabricated number (the UI falls back to status-only).
    #[serde(default)]
    pub accuracies: Option<Vec<Option<f64>>>,
}

/// R6 S6 current GPS fix for interview defaults (`current_location`):
/// `None` when GPS is off or no usable fix is available. The UI never
/// stores or shows coordinates in that case.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CurrentLocation {
    #[serde(default)]
    pub latitude: Option<f64>,
    #[serde(default)]
    pub longitude: Option<f64>,
    /// S6 coarse fallback: horizontal accuracy (m) of the fix. Absent
    /// without a fix or on older natives: None, never a fabricated number.
    #[serde(default)]
    pub accuracy: Option<f64>,
}

/// Precise-location permission request result (T4 S2, Settings GPS switch).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocationPermission {
    pub granted: bool,
    pub precise: bool,
}

/// Small JPEG thumbnail generated on the native side (T3/T4). The UI
/// shows these; full images never cross the bridge.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ThumbnailInfo {
    pub path: String,
    pub width: u32,
    pub height: u32,
}

/// Edited-output filter (T8 S6a): `original` (the default, and the only
/// option for photos) keeps the pre-filter pipeline; `enhanced` lifts
/// the paper and the ink; `bw` binarizes. Applies to the edited file
/// only; the original is never touched.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum EditFilter {
    Original,
    Enhanced,
    Bw,
}

/// Result of the native page editor (T3/T4): a new JPEG file.
/// T4 S2: `location` reports whether the edit kept GPS (`"written"`) or
/// carries none. GPS on copies the source location; GPS off strips it.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditedPhoto {
    pub path: String,
    pub width: u32,
    pub height: u32,
    pub bytes: u64,
    #[serde(default)]
    pub location: Option<String>,
    /// T30-B S6 / JD-A-004 edit receipt: true when the requested dewarp
    /// step produced this JPEG, false when a best-effort flatten fell
    /// back to the geometric edit. None (old natives) is NOT a flatten.
    #[serde(default)]
    pub dewarp_applied: Option<bool>,
    /// Provenance of the weights that actually produced the JPEG
    /// (present only when the flatten applied).
    #[serde(default)]
    pub dewarp_model_id: Option<String>,
    #[serde(default)]
    pub dewarp_model_version: Option<String>,
    #[serde(default)]
    pub dewarp_model_sha256: Option<String>,
    #[serde(default)]
    pub dewarp_tau: Option<f64>,
    #[serde(default)]
    pub dewarp_margin: Option<f64>,
}

/// Arguments of the native `editPhoto` call (see [`edit_photo_payload`]).
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) struct EditPhotoArgs<'a> {
    pub src_path: &'a str,
    pub rotation_degrees: Option<i32>,
    pub straighten_degrees: Option<f64>,
    pub crop: Option<EditCrop>,
    pub quad: Option<EditQuad>,
    pub quality: Option<u8>,
    pub gps_enabled: bool,
    pub filter: Option<EditFilter>,
    pub dewarp: Option<bool>,
    pub ml_mode: Option<String>,
    pub dewarp_best_effort: Option<bool>,
}

/// Native `editPhoto` payload. `filter`, `dewarp`, `mlMode` and
/// `dewarpBestEffort` travel only when set, so the native side never
/// sees a JSON null for them (a missing key keeps the legacy default).
/// JD-A-003: `dewarpBestEffort` lets the background auto path keep the
/// geometric edit when the flatten fails instead of deleting it.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) fn edit_photo_payload(args: EditPhotoArgs<'_>) -> serde_json::Result<serde_json::Value> {
    let mut payload = serde_json::json!({
        "srcPath": args.src_path,
        "rotationDegrees": args.rotation_degrees,
        "straightenDegrees": args.straighten_degrees,
        "crop": args.crop,
        "quad": args.quad,
        "quality": args.quality,
        "gpsEnabled": args.gps_enabled,
    });
    if let Some(filter) = args.filter {
        payload["filter"] = serde_json::to_value(filter)?;
    }
    if let Some(dewarp) = args.dewarp {
        payload["dewarp"] = serde_json::to_value(dewarp)?;
    }
    if let Some(ml_mode) = args.ml_mode {
        payload["mlMode"] = serde_json::to_value(ml_mode)?;
    }
    if let Some(best_effort) = args.dewarp_best_effort {
        payload["dewarpBestEffort"] = serde_json::to_value(best_effort)?;
    }
    Ok(payload)
}

/// Native `autoCorrect` payload. JD-A-002: `mlFlattenAuto` carries the
/// Advanced «Aplanar páginas curvas» switch (null = native default ON).
#[allow(clippy::too_many_arguments)]
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) fn auto_correct_payload(
    path: &str,
    job_key: Option<String>,
    ml_mode: Option<String>,
    ml_doc_orientation: Option<bool>,
    ml_page_corners: Option<bool>,
    ml_crop_level: Option<i32>,
    ml_flatten_auto: Option<bool>,
) -> serde_json::Value {
    serde_json::json!({
        "path": path,
        "jobKey": job_key,
        "mlMode": ml_mode,
        "mlDocOrientation": ml_doc_orientation,
        "mlPageCorners": ml_page_corners,
        "mlCropLevel": ml_crop_level,
        "mlFlattenAuto": ml_flatten_auto,
    })
}

/// Normalized axis-aligned crop (`[0, 1]` relative to the source image).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditCrop {
    pub x: f64,
    pub y: f64,
    pub width: f64,
    pub height: f64,
}

/// One normalized corner of a perspective quad.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditPoint {
    pub x: f64,
    pub y: f64,
}

/// Four corners winding [topLeft, topRight, bottomRight, bottomLeft].
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditQuad {
    pub top_left: EditPoint,
    pub top_right: EditPoint,
    pub bottom_right: EditPoint,
    pub bottom_left: EditPoint,
}

/// S9d automatic capture correction: the native side computes the
/// params (high-confidence quad, straightening angle, margin crop)
/// off the main thread; the UI applies them through the editor path.
/// `quad` is null when no page cleared the gate; `crop` travels only
/// when there is no quad (with a quad the trim folds into it).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutoCorrectResult {
    pub quad: Option<EditQuad>,
    pub straighten_degrees: f64,
    #[serde(default)]
    pub crop: Option<EditCrop>,
    pub confidence: f64,
    /// R9e quarter-turn correction that makes the page upright
    /// (0/90/180/270, 0 when the orientation gate fails). Older
    /// natives omit it: None means no rotation.
    #[serde(default)]
    pub rotation_degrees: i32,
    /// R9e |ascender score| for the decision log (0 when gated).
    #[serde(default)]
    pub orientation_confidence: f64,
    /// T6 S7/D8 provenance: which engine decided (`"neural" |
    /// "classic" | "none"`, missing on older natives), plus the
    /// model id/version/sha256 and the max-class probability when the
    /// neural model decided. The UI stores them in the phone-local
    /// `edit_state.edit_json` under `processing.orientation`.
    #[serde(default)]
    pub orientation_source: Option<String>,
    #[serde(default)]
    pub orientation_model_id: Option<String>,
    #[serde(default)]
    pub orientation_model_version: Option<String>,
    #[serde(default)]
    pub orientation_model_sha256: Option<String>,
    #[serde(default)]
    pub orientation_probability: Option<f64>,
    /// B/D8 consulted vote: true when the neural model was consulted
    /// for this decision (model present and a warp to vote on), even
    /// when the vote lost (disagreement veto, S6) or inference failed
    /// (then the rotation/probability stay missing). Missing (None)
    /// on older natives and in classic mode, where the merge keeps
    /// byte-identical output.
    #[serde(default)]
    pub orientation_neural_consulted: Option<bool>,
    /// Raw neural vote: rotation the model voted for (0/90/180/270).
    #[serde(default)]
    pub orientation_neural_rotation: Option<i32>,
    /// Raw neural vote: max-class probability of that vote.
    #[serde(default)]
    pub orientation_neural_probability: Option<f64>,
    /// T5c/T9 A: scope of the orientation decision (`"full-frame"`
    /// when the rotation was decided on the whole unwarped frame with
    /// no quad; missing (None) on the page path and on older natives.
    /// The UI stores it in the phone-local `edit_state.edit_json`
    /// under `processing.orientation.scope`.
    #[serde(default)]
    pub orientation_scope: Option<String>,
    /// T12 A S5-S6: best-candidate quad on policy abstain (additive).
    /// The preferred proposal (agreement hull, else classic quad,
    /// else a confident model quad) with its source
    /// (`"agreement-hull" | "classic" | "model"`) and confidence.
    /// The editor button reads it; the background job never applies
    /// it (`quad` stays null). Missing (None) on older natives and in
    /// classic mode, where the merge keeps byte-identical output.
    #[serde(default)]
    pub corner_candidate_quad: Option<EditQuad>,
    #[serde(default)]
    pub corner_candidate_source: Option<String>,
    #[serde(default)]
    pub corner_candidate_confidence: Option<f64>,
    /// T5/T6 S5-S6/D8 corner provenance: which engine decided the
    /// corners (`"classic+model-hull"` when the hull of the classic
    /// and model quads applied, else `"none"`), plus the corner
    /// model id/version/sha256, its confidence and the quad
    /// IoU(classic, model) the agreement gate read. The UI stores
    /// them in the phone-local `edit_state.edit_json` under
    /// `processing.corners`. Missing (None) on older natives and in
    /// classic mode, where the merge keeps byte-identical output.
    #[serde(default)]
    pub corner_source: Option<String>,
    #[serde(default)]
    pub corner_model_id: Option<String>,
    #[serde(default)]
    pub corner_model_version: Option<String>,
    #[serde(default)]
    pub corner_model_sha256: Option<String>,
    #[serde(default)]
    pub corner_model_confidence: Option<f64>,
    /// The `IoU` acronym keeps its capitals on the wire
    /// (`cornerAgreementIoU`, like the Kotlin `put` and the TS key).
    #[serde(default, rename = "cornerAgreementIoU")]
    pub corner_agreement_iou: Option<f64>,
    /// T5/T6 S6/D8: true when a corner model was present and ran on
    /// the detection input, even when the vote lost (abstain, S6) or
    /// inference failed (then the model fields stay missing).
    #[serde(default)]
    pub corner_consulted: Option<bool>,
    /// Outward safety margin (% of the page diagonal) applied to a
    /// model-rescue quad; absent on other corner paths and old natives.
    #[serde(default)]
    pub corner_outset_pct: Option<f64>,
    /// D6 step 3: the «Recorte automático» slider level (1..5) the
    /// native side applied, plus the measured gates of that preset.
    /// Present only when a corner model ran (consulted, whatever the
    /// outcome); missing (None) on older natives and in classic mode,
    /// where the TS merge keeps byte-identical output. Null gates mean
    /// that path is off (L1 «Prudente»: P4 only).
    #[serde(default)]
    pub corner_policy_level: Option<i32>,
    #[serde(default)]
    pub corner_policy_agreement_iou: Option<f64>,
    #[serde(default)]
    pub corner_policy_model_confidence: Option<f64>,
    #[serde(default)]
    pub corner_policy_high_agreement_iou: Option<f64>,
    #[serde(default)]
    pub corner_policy_rescue_confidence: Option<f64>,
    #[serde(default)]
    pub corner_policy_rescue_outset_pct: Option<f64>,
    /// D6 step 4: the hull/agreement-quad safety outset (% of the page
    /// diagonal) of the applied preset. Present exactly when the other
    /// policy keys are; missing (None) on older natives.
    #[serde(default)]
    pub corner_policy_hull_outset_pct: Option<f64>,
    /// T30-B S5/S6 / JD-A-001: the worker's automatic flatten decision
    /// (frozen A7 variant) plus the weights it expects to run. Missing
    /// (None) on older natives and outside Advanced auto mode.
    #[serde(default)]
    pub dewarp_auto: Option<bool>,
    #[serde(default)]
    pub dewarp_model_id: Option<String>,
    #[serde(default)]
    pub dewarp_model_version: Option<String>,
    #[serde(default)]
    pub dewarp_model_sha256: Option<String>,
    #[serde(default)]
    pub dewarp_tau: Option<f64>,
    #[serde(default)]
    pub dewarp_margin: Option<f64>,
}

/// T6 S7 phase-1c download tier: which capture mode may pull the model
/// (models are downloaded on demand, never bundled in the APK).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ModelTier {
    Intelligent,
    Advanced,
}

/// T6 S7 phase-1c on-disk integrity state of one catalog model.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ModelStatus {
    Installed,
    Partial,
    NotInstalled,
    Corrupt,
}

/// T6 S7 phase-1c one downloadable weight file (pinned revision).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelFileEntry {
    pub name: String,
    pub bytes: u64,
    pub sha256: String,
}

/// T6 S7 phase-1c one catalog entry with its on-disk state, as
/// returned by `list_models` (progress for a `partial` entry travels
/// in `bytes_done`/`total_bytes`).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelEntry {
    pub id: String,
    pub version: String,
    pub task: String,
    pub display_name: String,
    pub tier: ModelTier,
    pub format: String,
    pub license: String,
    pub license_url: String,
    pub source_url: String,
    pub files: Vec<ModelFileEntry>,
    pub status: ModelStatus,
    pub bytes_done: u64,
    pub total_bytes: u64,
    /// T18 S4/S6 true when verified legacy weights back inference while
    /// the current revision is missing (old native omits it: false).
    #[serde(default)]
    pub update_available: bool,
    /// T18 S4/S6 installed weights version backing inference (current or
    /// legacy; missing on old natives and when nothing is installed).
    #[serde(default)]
    pub installed_version: Option<String>,
}

/// T6 S7 phase-1c download/install outcome (mirrors DownloadResult).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum DownloadStatus {
    Installed,
    Cancelled,
    Failed,
    ChecksumMismatch,
}

/// T6 S7 phase-1c outcome of `download_model` and
/// `install_model_from_file`: `reason` carries the failure cause when
/// `status` is `failed`; `bytes_done` how far a cancelled download got.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadOutcome {
    pub status: DownloadStatus,
    #[serde(default)]
    pub reason: Option<String>,
    #[serde(default)]
    pub bytes_done: Option<u64>,
}

/// T6 S7 phase-1c outcome of `delete_model`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeleteReport {
    pub deleted: bool,
}

/// T6 S7 phase-1c outcome of `models_usage`: total bytes under the
/// model store, including partial downloads and old versions.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelsUsage {
    pub bytes: u64,
}

/// T53 S4/S7 outcome status of `install_model_files_from_picker`
/// (mirrors the Kotlin `installFilesStatus` decision): `installed`
/// when every catalog file verifies, `partial` for a clean verified
/// subset (resumable), `failed` for any other failure, and
/// `checksumMismatch` for wrong bytes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum InstallFilesStatus {
    Installed,
    Partial,
    Failed,
    ChecksumMismatch,
}

/// T53 S4/S7 receipt of `install_model_files_from_picker`: the catalog
/// file names now installed and verified (`installed`), the catalog
/// file names still missing (`missing`, empty when usable), and the
/// picked names with no catalog match (`unknown`, skipped, never
/// installed). `reason` carries the failure cause only when `status`
/// is `failed`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InstallFilesOutcome {
    pub status: InstallFilesStatus,
    #[serde(default)]
    pub installed: Vec<String>,
    #[serde(default)]
    pub missing: Vec<String>,
    #[serde(default)]
    pub unknown: Vec<String>,
    #[serde(default)]
    pub reason: Option<String>,
}
/// T12 B S5: curvature evaluation for the suggestion chip.
/// The native side replays the current geometric params and measures
/// the gate; `curved` is advisory only (manual confirm follows).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CurvatureScore {
    pub nlines: i32,
    #[serde(default)]
    pub bow: f64,
    #[serde(default)]
    pub angvar: f64,
    #[serde(default)]
    pub tilt: f64,
    #[serde(default)]
    pub kink: f64,
    #[serde(default)]
    pub coverage: f64,
    pub curved: bool,
}
/// T40 S6/S7: one recognized text line: the text, the detector mean
/// probability and the page-space quadrilateral (TL,TR,BR,BL, 8 numbers).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecognizeTextLine {
    pub text: String,
    #[serde(default)]
    pub score: f64,
    #[serde(rename = "box")]
    pub text_box: [f64; 8],
}
/// T40 S6/S7: result of `recognize_text` over one image: the page text
/// (lines joined with `"\n"` in reading order) plus per-line geometry
/// and the weights provenance that produced it.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecognizeTextResult {
    pub text: String,
    #[serde(default)]
    pub lines: Vec<RecognizeTextLine>,
    pub width: u32,
    pub height: u32,
    pub model_id: String,
    pub model_version: String,
    pub model_sha256: String,
    pub ms: u64,
    /// T52 S4: true when the page is partial (the 45 s budget cut
    /// the run or the 300-box cap dropped lines). Older payloads
    /// omit it: false, the page is whole.
    #[serde(default)]
    pub truncated: bool,
}
/// T50 S4/S6: `recognize_text` payload: the image `path` plus the
/// optional `model` (`"ocr"` default | `"ocr-fast"`). `None` omits
/// the key so old natives keep the legacy default; unknown values are
/// rejected natively with the `OCR_ERR_FAILED` literal, never guessed.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
pub(crate) fn recognize_text_payload(path: &str, model: Option<String>) -> serde_json::Value {
    let mut payload = serde_json::json!({ "path": path });
    if let Some(m) = model.as_deref() {
        payload["model"] = serde_json::to_value(m).unwrap_or(serde_json::Value::Null);
    }
    payload
}
/// Automatic corner suggestion (T10 S6c): the native `suggest_corners`
/// command returns the preloaded handles (`quad`) plus a 0..1 confidence.
/// `quad` is null when no page-like quad clears the confidence floor —
/// the UI then starts from the full image minus a small inset. The
/// suggestion never auto-applies: the user must tap Apply.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SuggestCornersResult {
    pub quad: Option<EditQuad>,
    pub confidence: f64,
}

/// T5 S5: one transcript segment (absolute ms, trimmed text, optional
/// speaker label; present on every segment iff `diarized`). Mirrors
/// the store `TranscriptSegment` (camelCase) so `persistTranscript`
/// can forward it unchanged to `store_set_transcript`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptionSegment {
    pub start_ms: i64,
    pub end_ms: i64,
    pub text: String,
    #[serde(default)]
    pub speaker: Option<String>,
}

/// T5 S5: one model that produced (part of) a transcript (multi-file
/// models join file shas with "+" in catalog file order, like
/// `recognized_text`).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptionModel {
    pub model_id: String,
    pub model_version: String,
    pub model_sha256: String,
}

/// T5 S5: the finished transcription delivered to JS (persisted via
/// the existing `store_set_transcript` command).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptionResult {
    pub segments: Vec<TranscriptionSegment>,
    pub models: Vec<TranscriptionModel>,
    pub diarized: bool,
}

/// T5 S6: `transcribe_interview` receipt (the job itself polls via
/// `transcription_status`).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptionStart {
    pub started: bool,
    pub state: String,
}

/// T5 S6: `transcription_status` snapshot: state/progress/phase plus
/// the result or the stable error code (`models_missing`,
/// `audio_unreadable`, `cancelled`, `out_of_memory`, `internal`,
/// `busy` — mapped to i18n keys in `transcription.ts`).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptionStatus {
    pub state: String,
    #[serde(default)]
    pub item_id: Option<String>,
    #[serde(default)]
    pub progress: i64,
    #[serde(default)]
    pub phase: Option<String>,
    #[serde(default)]
    pub result: Option<TranscriptionResult>,
    #[serde(default)]
    pub error: Option<String>,
    #[serde(default)]
    pub missing_model_ids: Option<Vec<String>>,
}

/// Result of starting a recording: the file being written.
/// T4 S2: photo captures reuse this shape with an optional `location`
/// report (`"written" | "none"`); recordings leave it empty.
/// R6 S6: photo captures also carry the fix (`latitude`/`longitude`)
/// used for the EXIF write (`None` when GPS is off or without a fix).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartResult {
    pub path: String,
    #[serde(default)]
    pub location: Option<String>,
    #[serde(default)]
    pub latitude: Option<f64>,
    #[serde(default)]
    pub longitude: Option<f64>,
    /// S6 coarse fallback: horizontal accuracy (m) behind the EXIF
    /// write. Absent when GPS is off, without a fix, or on older
    /// natives: None, never a fabricated number.
    #[serde(default)]
    pub accuracy: Option<f64>,
}

/// Result of stopping a recording. `duration_ms` counts the ADTS frames
/// (1024 samples each), so the store can register the audio duration from
/// the frame line instead of the wall clock (pauses excluded either way).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StopResult {
    pub path: String,
    pub elapsed_ms: u64,
    pub size_bytes: u64,
    pub duration_ms: u64,
}

/// Live input level from `MediaRecorder.getMaxAmplitude()` (0-32767),
/// polled ~4×/s for the recording meter. Zero while paused or idle.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordingLevel {
    pub amplitude: u32,
}

/// One finished recording on disk.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordingInfo {
    pub name: String,
    pub size_bytes: u64,
    pub modified_ms: i64,
    /// `"finished"` or `"interrupted"` (recovered up to the last frame).
    #[serde(default)]
    pub status: Option<String>,
    /// Recovered audio duration in ms (0 when unknown, e.g. legacy files).
    #[serde(default)]
    pub duration_ms: Option<u64>,
    /// Trailing bytes discarded by truncation (0 when unknown).
    #[serde(default)]
    pub discarded_bytes: Option<u64>,
    /// S5a: `"low_space"` when space stopped the recording. Missing (None)
    /// on older natives and on normal stops.
    #[serde(default)]
    pub stop_reason: Option<String>,
    /// T6 S5b M1 joined-timeline marks on finished sessions, so the UI
    /// syncs missing markers after the stop. Missing on older natives.
    #[serde(default)]
    pub interruption_marks: Option<Vec<u64>>,
}

/// Response envelope for the recording list.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordingList {
    pub recordings: Vec<RecordingInfo>,
}

/// One interrupted recording recovered on app start.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecoveryEntry {
    pub path: String,
    pub frames: u64,
    pub duration_ms: u64,
    pub discarded_bytes: u64,
    /// Worst-case audio loss of the cut in ms (at most one frame).
    pub max_loss_ms: u64,
}

/// Response envelope for the recovery report.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecoveryReport {
    pub reports: Vec<RecoveryEntry>,
}

/// Report for saving a T6 export package through the Storage Access Framework.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TestSaveReport {
    pub bytes_written: u64,
    pub elapsed_ms: u64,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn status_carries_resume_original_path_from_kotlin() {
        // T15 P2: Kotlin `getStatus` puts `resumeOriginalPath` and
        // `capture.ts` declares it; the Rust bridge used to drop it.
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"paused","elapsedMs":1000,"sizeBytes":16000,"resumeOriginalPath":"/data/data/com.entropia.app/files/recordings/orig.aac"}"#,
        )
        .unwrap();
        assert_eq!(
            status.resume_original_path.as_deref(),
            Some("/data/data/com.entropia.app/files/recordings/orig.aac")
        );
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(
            value["resumeOriginalPath"],
            "/data/data/com.entropia.app/files/recordings/orig.aac"
        );
        // Older natives omit it: None, never a fabricated path.
        let legacy: RecordingStatus =
            serde_json::from_str(r#"{"state":"recording","elapsedMs":1000,"sizeBytes":16000}"#)
                .unwrap();
        assert_eq!(legacy.resume_original_path, None);
    }

    #[test]
    fn status_round_trips_through_camel_case_json() {
        let status = RecordingStatus {
            state: RecordingState::Paused,
            path: Some("/data/data/com.entropia.app/files/recordings/x.aac".to_string()),
            resume_original_path: None,
            elapsed_ms: 3_661_000,
            size_bytes: 58_720,
            error: None,
            stop_reason: None,
            pause_reason: None,
            interruption_at_ms: None,
            interruption_active: None,
            interruption_marks: None,
            input_device: None,
            input_fallback: None,
            input_changed: None,
            free_bytes: None,
            estimated_minutes_left: None,
        };
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["state"], "paused");
        assert_eq!(value["elapsedMs"], 3_661_000);
        assert_eq!(value["sizeBytes"], 58_720);
        let back: RecordingStatus = serde_json::from_value(value).unwrap();
        assert_eq!(back.state, RecordingState::Paused);
        assert_eq!(back.path, status.path);
    }

    #[test]
    fn stop_result_carries_frame_count_duration() {
        let stopped: StopResult = serde_json::from_str(
            r#"{"path":"/data/x.aac","elapsedMs":48200,"sizeBytes":1024,"durationMs":48192}"#,
        )
        .unwrap();
        assert_eq!(stopped.duration_ms, 48_192);
        let value = serde_json::to_value(&stopped).unwrap();
        assert_eq!(value["durationMs"], 48_192);
    }

    #[test]
    fn recording_level_round_trips() {
        let level: RecordingLevel =
            serde_json::from_str(r#"{"amplitude":12345}"#).unwrap();
        assert_eq!(level.amplitude, 12_345);
        let value = serde_json::to_value(&level).unwrap();
        assert_eq!(value["amplitude"], 12_345);
    }

    #[test]
    fn status_without_path_deserializes() {
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"idle","elapsedMs":0,"sizeBytes":0}"#).unwrap();
        assert_eq!(status.state, RecordingState::Idle);
        assert_eq!(status.path, None);
    }

    #[test]
    fn error_state_deserializes_with_message() {
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"error","elapsedMs":0,"sizeBytes":0,"error":"No se pudo iniciar la grabación"}"#,
        )
        .unwrap();
        assert_eq!(status.state, RecordingState::Error);
        assert_eq!(
            status.error.as_deref(),
            Some("No se pudo iniciar la grabación")
        );
    }

    #[test]
    fn interrupted_listing_deserializes_with_optional_fields() {
        let info: RecordingInfo = serde_json::from_str(
            r#"{"name":"20240101-120000-abcd.aac","sizeBytes":1024,"modifiedMs":1700000000000,"status":"interrupted","durationMs":56235,"discardedBytes":20}"#,
        )
        .unwrap();
        assert_eq!(info.status.as_deref(), Some("interrupted"));
        assert_eq!(info.duration_ms, Some(56_235));
        assert_eq!(info.discarded_bytes, Some(20));
    }

    #[test]
    fn finished_listing_carries_low_space_stop_reason() {
        // S5a M1: init adopts finished-but-unregistered files; the reason
        // tells the UI to show the low-space message once.
        let info: RecordingInfo = serde_json::from_str(
            r#"{"name":"20240101-120000-abcd.aac","sizeBytes":1024,"modifiedMs":1700000000000,"status":"finished","durationMs":56235,"discardedBytes":0,"stopReason":"low_space"}"#,
        )
        .unwrap();
        assert_eq!(info.status.as_deref(), Some("finished"));
        assert_eq!(info.stop_reason.as_deref(), Some("low_space"));
        let value = serde_json::to_value(&info).unwrap();
        assert_eq!(value["stopReason"], "low_space");
    }

    #[test]
    fn listing_without_stop_reason_defaults_to_none() {
        // Backward compatible: natives without S5a omit the reason.
        let info: RecordingInfo = serde_json::from_str(
            r#"{"name":"old.aac","sizeBytes":512,"modifiedMs":1700000000000,"status":"finished","durationMs":10,"discardedBytes":0}"#,
        )
        .unwrap();
        assert_eq!(info.stop_reason, None);
    }

    #[test]
    fn legacy_listing_without_new_fields_deserializes() {
        let info: RecordingInfo = serde_json::from_str(
            r#"{"name":"old.aac","sizeBytes":512,"modifiedMs":1700000000000}"#,
        )
        .unwrap();
        assert_eq!(info.status, None);
        assert_eq!(info.duration_ms, None);
        assert_eq!(info.discarded_bytes, None);
    }

    #[test]
    fn recovery_report_round_trips() {
        let report = RecoveryReport {
            reports: vec![RecoveryEntry {
                path: "/data/x.aac".to_string(),
                frames: 2636,
                duration_ms: 56_235,
                discarded_bytes: 20,
                max_loss_ms: 21,
            }],
        };
        let value = serde_json::to_value(&report).unwrap();
        assert_eq!(value["reports"][0]["durationMs"], 56_235);
        assert_eq!(value["reports"][0]["maxLossMs"], 21);
        let back: RecoveryReport = serde_json::from_value(value).unwrap();
        assert_eq!(back.reports.len(), 1);
        assert_eq!(back.reports[0].frames, 2636);
    }

    #[test]
    fn edit_filter_wire_values_match_documented_contract() {
        // T8 S6a wire values: `original | enhanced | bw`.
        assert_eq!(serde_json::to_value(EditFilter::Original).unwrap(), "original");
        assert_eq!(serde_json::to_value(EditFilter::Enhanced).unwrap(), "enhanced");
        assert_eq!(serde_json::to_value(EditFilter::Bw).unwrap(), "bw");
        let back: EditFilter = serde_json::from_str("\"enhanced\"").unwrap();
        assert_eq!(back, EditFilter::Enhanced);
    }

    #[test]
    fn edit_filter_missing_means_original_for_backward_compat() {
        // Older callers omit the filter: None keeps the pre-filter pipeline.
        let missing: Option<EditFilter> = serde_json::from_str("null").unwrap();
        assert_eq!(missing, None);
    }

    #[test]
    fn error_state_without_message_deserializes() {
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"error","elapsedMs":0,"sizeBytes":0}"#).unwrap();
        assert_eq!(status.state, RecordingState::Error);
        assert_eq!(status.error, None);
    }

    #[test]
    fn photo_result_location_defaults_to_none_for_recordings() {
        // Recordings reuse StartResult without a location field.
        let started: StartResult =
            serde_json::from_str(r#"{"path":"/data/x.aac"}"#).unwrap();
        assert_eq!(started.location, None);
        let photo: StartResult =
            serde_json::from_str(r#"{"path":"/data/p.jpg","location":"written"}"#).unwrap();
        assert_eq!(photo.location.as_deref(), Some("written"));
        let value = serde_json::to_value(&photo).unwrap();
        assert_eq!(value["location"], "written");
    }

    #[test]
    fn document_session_locations_default_to_empty_for_legacy_natives() {
        let session: DocumentSession =
            serde_json::from_str(r#"{"paths":["/data/a.jpg"]}"#).unwrap();
        assert!(session.locations.is_empty());
        assert!(session.latitudes.is_empty());
        assert!(session.longitudes.is_empty());
        let with_gps: DocumentSession = serde_json::from_str(
            r#"{"paths":["/data/a.jpg"],"locations":["written"],"latitudes":[-34.90569],"longitudes":[null]}"#,
        )
        .unwrap();
        assert_eq!(with_gps.locations, vec!["written".to_string()]);
        assert_eq!(with_gps.latitudes, vec![Some(-34.90569)]);
        assert_eq!(with_gps.longitudes, vec![None]);
    }

    #[test]
    fn photo_result_coordinates_default_to_none() {
        // GPS off (or an older native): no fix travels with the photo.
        let photo: StartResult =
            serde_json::from_str(r#"{"path":"/data/p.jpg","location":"none"}"#).unwrap();
        assert_eq!(photo.latitude, None);
        assert_eq!(photo.longitude, None);
        let with_fix: StartResult = serde_json::from_str(
            r#"{"path":"/data/p.jpg","location":"written","latitude":-34.90569,"longitude":-56.16447}"#,
        )
        .unwrap();
        assert_eq!(with_fix.latitude, Some(-34.90569));
        assert_eq!(with_fix.longitude, Some(-56.16447));
    }

    #[test]
    fn current_location_round_trips_with_missing_fix() {
        // No fix (GPS off): both stay null, never a fabricated zero.
        let empty: CurrentLocation = serde_json::from_str(r#"{}"#).unwrap();
        assert_eq!(empty.latitude, None);
        assert_eq!(empty.longitude, None);
        let fix: CurrentLocation = serde_json::from_str(
            r#"{"latitude":-34.90569,"longitude":-56.16447}"#,
        )
        .unwrap();
        assert_eq!(fix.latitude, Some(-34.90569));
        assert_eq!(fix.longitude, Some(-56.16447));
        let value = serde_json::to_value(&fix).unwrap();
        assert_eq!(value["latitude"], -34.90569);
    }

    #[test]
    fn edit_result_location_defaults_to_none() {
        let edited: EditedPhoto = serde_json::from_str(
            r#"{"path":"/data/e.jpg","width":4000,"height":3000,"bytes":1024}"#,
        )
        .unwrap();
        assert_eq!(edited.location, None);
    }

    #[test]
    fn location_permission_round_trips() {
        let perm: LocationPermission =
            serde_json::from_str(r#"{"granted":true,"precise":true}"#).unwrap();
        assert!(perm.granted && perm.precise);
        let value = serde_json::to_value(&perm).unwrap();
        assert_eq!(value["precise"], true);
    }

    #[test]
    fn status_with_storage_fields_round_trips() {
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"recording","elapsedMs":1000,"sizeBytes":16000,"stopReason":"low_space","freeBytes":123456,"estimatedMinutesLeft":12}"#,
        )
        .unwrap();
        assert_eq!(status.stop_reason.as_deref(), Some("low_space"));
        assert_eq!(status.free_bytes, Some(123_456));
        assert_eq!(status.estimated_minutes_left, Some(12));
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["stopReason"], "low_space");
        assert_eq!(value["freeBytes"], 123_456);
        assert_eq!(value["estimatedMinutesLeft"], 12);
    }

    #[test]
    fn status_without_storage_fields_defaults_to_none() {
        // Backward compatible: natives without S5a omit the new fields.
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"recording","elapsedMs":1000,"sizeBytes":16000}"#)
                .unwrap();
        assert_eq!(status.stop_reason, None);
        assert_eq!(status.free_bytes, None);
        assert_eq!(status.estimated_minutes_left, None);
    }

    #[test]
    fn interruption_status_round_trips() {
        // T6 S5b: sticky interruption pause (reason + audio-timeline ms +
        // whether the call is still active), camelCase like the Kotlin side.
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"paused","elapsedMs":612000,"sizeBytes":58720,"pauseReason":"interruption","interruptionAtMs":612000,"interruptionActive":true}"#,
        )
        .unwrap();
        assert_eq!(status.state, RecordingState::Paused);
        assert_eq!(status.pause_reason.as_deref(), Some("interruption"));
        assert_eq!(status.interruption_at_ms, Some(612_000));
        assert_eq!(status.interruption_active, Some(true));
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["pauseReason"], "interruption");
        assert_eq!(value["interruptionAtMs"], 612_000);
        assert_eq!(value["interruptionActive"], true);
    }

    #[test]
    fn call_ended_status_reports_inactive() {
        // The call ended: the recorder stays paused, no auto-resume.
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"paused","elapsedMs":612000,"sizeBytes":58720,"pauseReason":"interruption","interruptionAtMs":612000,"interruptionActive":false}"#,
        )
        .unwrap();
        assert_eq!(status.interruption_active, Some(false));
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["interruptionActive"], false);
    }

    #[test]
    fn status_without_interruption_fields_defaults_to_none() {
        // Backward compatible: natives without T6 S5b omit the new fields,
        // and a user pause carries no reason.
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"paused","elapsedMs":1000,"sizeBytes":16000}"#)
                .unwrap();
        assert_eq!(status.pause_reason, None);
        assert_eq!(status.interruption_at_ms, None);
        assert_eq!(status.interruption_active, None);
    }

    #[test]
    fn interruption_marks_round_trip() {
        // T6 S5b M1 durable session marks (segment-relative audio ms).
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"paused","elapsedMs":612000,"sizeBytes":58720,"pauseReason":"interruption","interruptionAtMs":612000,"interruptionActive":true,"interruptionMarks":[612000]}"#,
        )
        .unwrap();
        assert_eq!(status.interruption_marks, Some(vec![612_000]));
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["interruptionMarks"], serde_json::json!([612000]));
    }

    #[test]
    fn listing_carries_joined_interruption_marks() {
        // T6 S5b M1 finished listings expose joined-timeline marks so the
        // UI syncs missing markers after the stop.
        let info: RecordingInfo = serde_json::from_str(
            r#"{"name":"x.aac","sizeBytes":1024,"modifiedMs":1,"status":"finished","durationMs":56235,"discardedBytes":0,"interruptionMarks":[612000]}"#,
        )
        .unwrap();
        assert_eq!(info.interruption_marks, Some(vec![612_000]));
        let value = serde_json::to_value(&info).unwrap();
        assert_eq!(value["interruptionMarks"], serde_json::json!([612000]));
    }

    #[test]
    fn listing_without_interruption_marks_defaults_to_none() {
        // Backward compatible: older natives omit the list.
        let info: RecordingInfo = serde_json::from_str(
            r#"{"name":"old.aac","sizeBytes":512,"modifiedMs":1700000000000}"#,
        )
        .unwrap();
        assert_eq!(info.interruption_marks, None);
    }

    #[test]
    fn normal_stop_still_reports_without_reason() {
        // A normal user stop carries no stop_reason, before and after S5a.
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"idle","elapsedMs":0,"sizeBytes":0}"#).unwrap();
        assert_eq!(status.state, RecordingState::Idle);
        assert_eq!(status.stop_reason, None);
    }

    #[test]
    fn input_device_list_round_trips() {
        // T7 S5c: `list_input_devices` returns stable ids with a type bucket.
        let device: InputDevice = serde_json::from_str(
            r#"{"id":"5","type":"wired","name":"Wired Headset"}"#,
        )
        .unwrap();
        assert_eq!(device.device_type, InputDeviceType::Wired);
        assert_eq!(device.id, "5");
        let value = serde_json::to_value(&device).unwrap();
        assert_eq!(value["type"], "wired");
        assert_eq!(value["id"], "5");
    }

    #[test]
    fn input_status_fields_default_to_none_for_backward_compat() {
        // Older natives omit every T7 field; the UI treats them as builtin.
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"recording","elapsedMs":1000,"sizeBytes":16000}"#)
                .unwrap();
        assert_eq!(status.input_device, None);
        assert_eq!(status.input_fallback, None);
        assert_eq!(status.input_changed, None);
    }

    #[test]
    fn input_status_round_trips_with_fallback() {
        // The pick failed: status reports the built-in mic in use plus the flag.
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"recording","elapsedMs":1000,"sizeBytes":16000,"inputDevice":{"type":"builtin","name":"Built-in"},"inputFallback":true}"#,
        )
        .unwrap();
        let used = status.input_device.as_ref().unwrap();
        assert_eq!(used.device_type, InputDeviceType::Builtin);
        assert_eq!(status.input_fallback, Some(true));
        assert_eq!(status.input_changed, None);
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["inputDevice"]["type"], "builtin");
        assert_eq!(value["inputFallback"], true);
    }

    #[test]
    fn input_changed_reports_without_markers() {
        // A disconnect keeps recording on the default mic: only the flag.
        let status: RecordingStatus = serde_json::from_str(
            r#"{"state":"recording","elapsedMs":1000,"sizeBytes":16000,"inputDevice":{"type":"builtin","name":"Built-in"},"inputChanged":true}"#,
        )
        .unwrap();
        assert_eq!(status.input_changed, Some(true));
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["inputChanged"], true);
    }

    #[test]
    fn test_save_report_round_trips_through_camel_case_json() {
        let report = TestSaveReport {
            bytes_written: 4_831_966_000,
            elapsed_ms: 180_000,
        };
        let value = serde_json::to_value(&report).unwrap();
        assert_eq!(value["bytesWritten"], 4_831_966_000u64);
        let back: TestSaveReport = serde_json::from_value(value).unwrap();
        assert_eq!(back.bytes_written, report.bytes_written);
        assert_eq!(back.elapsed_ms, 180_000);
    }

    #[test]
    fn suggest_corners_result_round_trips_with_quad() {
        // T10 S6c: `suggest_corners` returns the preloaded handles plus
        // confidence; the quad winds TL, TR, BR, BL in camelCase.
        let result: SuggestCornersResult = serde_json::from_str(
            r#"{"quad":{"topLeft":{"x":0.2,"y":0.15},"topRight":{"x":0.82,"y":0.22},"bottomRight":{"x":0.75,"y":0.88},"bottomLeft":{"x":0.12,"y":0.8}},"confidence":0.87}"#,
        )
        .unwrap();
        let quad = result.quad.as_ref().unwrap();
        assert_eq!(quad.top_left.x, 0.2);
        assert_eq!(quad.bottom_right.y, 0.88);
        assert_eq!(result.confidence, 0.87);
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["quad"]["topLeft"]["x"], 0.2);
        assert_eq!(value["confidence"], 0.87);
    }

    #[test]
    fn suggest_corners_null_quad_means_no_page_found() {
        // Below the confidence floor the native returns null: the UI
        // starts from the inset default instead of auto-applying.
        let result: SuggestCornersResult =
            serde_json::from_str(r#"{"quad":null,"confidence":0.12}"#).unwrap();
        assert!(result.quad.is_none());
        assert_eq!(result.confidence, 0.12);
        let value = serde_json::to_value(&result).unwrap();
        assert!(value["quad"].is_null());
    }

    #[test]
    fn auto_correct_result_round_trips_with_quad() {
        // S9d: quad + straightening + confidence; no crop travels with
        // a quad (the native folds the trim into its corners).
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":{"topLeft":{"x":0.2,"y":0.15},"topRight":{"x":0.82,"y":0.22},"bottomRight":{"x":0.75,"y":0.88},"bottomLeft":{"x":0.12,"y":0.8}},"straightenDegrees":-3.5,"confidence":0.87}"#,
        )
        .unwrap();
        let quad = result.quad.as_ref().unwrap();
        assert_eq!(quad.top_left.x, 0.2);
        assert_eq!(quad.bottom_right.y, 0.88);
        assert_eq!(result.straighten_degrees, -3.5);
        assert!(result.crop.is_none());
        assert_eq!(result.confidence, 0.87);
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["quad"]["topLeft"]["x"], 0.2);
        assert_eq!(value["straightenDegrees"], -3.5);
        assert!(value["crop"].is_null());
    }

    #[test]
    fn auto_correct_result_carries_rotation_and_orientation_confidence() {
        // R9e: the quarter-turn correction and the ascender confidence
        // survive the native bridge (they used to be dropped, so a 270
        // stayed a sideways page on the device).
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":1.5,"confidence":0.85,"rotationDegrees":270,"orientationConfidence":0.28}"#,
        )
        .unwrap();
        assert_eq!(result.rotation_degrees, 270);
        assert_eq!(result.orientation_confidence, 0.28);
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["rotationDegrees"], 270);
        assert_eq!(value["orientationConfidence"], 0.28);
        // Older natives omit both: None means no rotation.
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0}"#)
                .unwrap();
        assert_eq!(legacy.rotation_degrees, 0);
        assert_eq!(legacy.orientation_confidence, 0.0);
    }

    #[test]
    fn auto_correct_result_carries_neural_provenance() {
        // T6 S7/D8 phase-1c: the orientation provenance survives the
        // native bridge; older natives omit every new field (None).
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.85,"rotationDegrees":90,"orientationConfidence":0.28,"orientationSource":"neural","orientationModelId":"pp-lcnet-doc-ori","orientationModelVersion":"7330ab7","orientationModelSha256":"af9a","orientationProbability":0.91}"#,
        )
        .unwrap();
        assert_eq!(result.orientation_source.as_deref(), Some("neural"));
        assert_eq!(result.orientation_model_id.as_deref(), Some("pp-lcnet-doc-ori"));
        assert_eq!(result.orientation_model_version.as_deref(), Some("7330ab7"));
        assert_eq!(result.orientation_model_sha256.as_deref(), Some("af9a"));
        assert_eq!(result.orientation_probability, Some(0.91));
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["orientationSource"], "neural");
        assert_eq!(value["orientationModelId"], "pp-lcnet-doc-ori");
        assert_eq!(value["orientationProbability"], 0.91);
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0}"#)
                .unwrap();
        assert_eq!(legacy.orientation_source, None);
        assert_eq!(legacy.orientation_model_id, None);
        assert_eq!(legacy.orientation_probability, None);
    }

    #[test]
    fn auto_correct_result_carries_consulted_vote() {
        // B/D8: the consulted vote travels the bridge (Kotlin
        // CapturePlugin -> Rust -> TS), including when the vote lost
        // (source "none"): consulted + raw vote + nothing else new.
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.85,"rotationDegrees":0,"orientationConfidence":0.0,"orientationSource":"none","orientationProbability":0.0,"orientationNeuralConsulted":true,"orientationNeuralRotation":90,"orientationNeuralProbability":0.42}"#,
        )
        .unwrap();
        assert_eq!(result.orientation_source.as_deref(), Some("none"));
        assert_eq!(result.orientation_neural_consulted, Some(true));
        assert_eq!(result.orientation_neural_rotation, Some(90));
        assert_eq!(result.orientation_neural_probability, Some(0.42));
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["orientationNeuralConsulted"], true);
        assert_eq!(value["orientationNeuralRotation"], 90);
        assert_eq!(value["orientationNeuralProbability"], 0.42);
    }

    #[test]
    fn auto_correct_result_without_consulted_vote_stays_legacy_compatible() {
        // Legacy natives (and classic mode) omit every new key: None,
        // and the old keys keep their shape.
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0}"#)
                .unwrap();
        assert_eq!(legacy.orientation_neural_consulted, None);
        assert_eq!(legacy.orientation_neural_rotation, None);
        assert_eq!(legacy.orientation_neural_probability, None);
        assert_eq!(legacy.corner_source, None);
        assert_eq!(legacy.corner_model_id, None);
        assert_eq!(legacy.corner_consulted, None);
        let value = serde_json::to_value(&legacy).unwrap();
        assert!(value["orientationNeuralConsulted"].is_null());
        assert!(value["cornerSource"].is_null());
    }

    #[test]
    fn auto_correct_result_carries_the_rescue_outset() {
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0,"rotationDegrees":0,"orientationConfidence":0.0,"cornerSource":"model-rescue","cornerOutsetPct":1.0}"#,
        )
        .unwrap();
        assert_eq!(result.corner_source.as_deref(), Some("model-rescue"));
        assert_eq!(result.corner_outset_pct, Some(1.0));
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["cornerOutsetPct"], 1.0);
    }

    #[test]
    fn auto_correct_result_carries_corner_provenance() {
        // T5/T6 S5-S6/D8: the corner provenance travels the bridge
        // (Kotlin CapturePlugin -> Rust -> TS), applied hull or
        // abstain alike: source + model + confidence + agreement +
        // consulted flag.
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0,"rotationDegrees":0,"orientationConfidence":0.0,"cornerSource":"classic+model-hull","cornerModelId":"docquadnet-256","cornerModelVersion":"a72a7cf","cornerModelSha256":"f0f2","cornerModelConfidence":0.9,"cornerAgreementIoU":0.92,"cornerConsulted":true}"#,
        )
        .unwrap();
        assert_eq!(result.corner_source.as_deref(), Some("classic+model-hull"));
        assert_eq!(result.corner_model_id.as_deref(), Some("docquadnet-256"));
        assert_eq!(result.corner_model_version.as_deref(), Some("a72a7cf"));
        assert_eq!(result.corner_model_sha256.as_deref(), Some("f0f2"));
        assert_eq!(result.corner_model_confidence, Some(0.9));
        assert_eq!(result.corner_agreement_iou, Some(0.92));
        assert_eq!(result.corner_consulted, Some(true));
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["cornerSource"], "classic+model-hull");
        assert_eq!(value["cornerConsulted"], true);
    }

    #[test]
    fn auto_correct_result_carries_crop_policy_provenance() {
        // D6 step 3: the crop-policy level + measured gates travel the
        // bridge (Kotlin CapturePlugin -> Rust -> TS) whenever a corner
        // model ran; older natives omit every key (None, legacy serde).
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0,"rotationDegrees":0,"orientationConfidence":0.0,"cornerSource":"classic+model-hull","cornerModelId":"docquadnet-256","cornerConsulted":true,"cornerPolicyLevel":3,"cornerPolicyAgreementIou":0.8,"cornerPolicyModelConfidence":0.5,"cornerPolicyHighAgreementIou":0.9,"cornerPolicyRescueConfidence":0.8,"cornerPolicyRescueOutsetPct":1.0,"cornerPolicyHullOutsetPct":2.4}"#,
        )
        .unwrap();
        assert_eq!(result.corner_policy_level, Some(3));
        assert_eq!(result.corner_policy_agreement_iou, Some(0.8));
        assert_eq!(result.corner_policy_model_confidence, Some(0.5));
        assert_eq!(result.corner_policy_high_agreement_iou, Some(0.9));
        assert_eq!(result.corner_policy_rescue_confidence, Some(0.8));
        assert_eq!(result.corner_policy_rescue_outset_pct, Some(1.0));
        assert_eq!(result.corner_policy_hull_outset_pct, Some(2.4));
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["cornerPolicyLevel"], 3);
        assert_eq!(value["cornerPolicyHighAgreementIou"], 0.9);
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0}"#)
                .unwrap();
        assert_eq!(legacy.corner_policy_level, None);
        assert_eq!(legacy.corner_policy_high_agreement_iou, None);
        assert_eq!(legacy.corner_policy_hull_outset_pct, None);
        let value = serde_json::to_value(&legacy).unwrap();
        assert!(value["cornerPolicyLevel"].is_null());
    }

    #[test]
    fn auto_correct_result_carries_full_frame_scope() {
        // T5c/T9 A: the rotation-only fallback reports its scope;
        // older natives omit it (None), where the TS merge omits the key.
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0,"rotationDegrees":180,"orientationSource":"neural","orientationProbability":0.93,"orientationNeuralConsulted":true,"orientationNeuralRotation":180,"orientationNeuralProbability":0.93,"orientationScope":"full-frame","cornerSource":"none","cornerConsulted":true}"#,
        )
        .unwrap();
        assert_eq!(result.orientation_scope.as_deref(), Some("full-frame"));
        assert_eq!(result.rotation_degrees, 180);
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["orientationScope"], "full-frame");
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.0}"#)
                .unwrap();
        assert_eq!(legacy.orientation_scope, None);
        let value = serde_json::to_value(&legacy).unwrap();
        assert!(value["orientationScope"].is_null());
    }

    #[test]
    fn model_entry_round_trips_with_status_and_progress() {
        // T6 S7: `list_models` entries carry the catalog data plus the
        // on-disk status and the partial-download progress.
        let entry: ModelEntry = serde_json::from_str(
            r#"{"id":"pp-lcnet-doc-ori","version":"7330ab7","task":"doc-orientation","displayName":"Orientación de páginas","tier":"intelligent","format":"onnx","license":"Apache-2.0","licenseUrl":"https://example.invalid/l","sourceUrl":"https://example.invalid/s","files":[{"name":"inference.onnx","bytes":6788069,"sha256":"af9a"}],"status":"partial","bytesDone":1024,"totalBytes":6788069}"#,
        )
        .unwrap();
        assert_eq!(entry.tier, ModelTier::Intelligent);
        assert_eq!(entry.status, ModelStatus::Partial);
        assert_eq!(entry.bytes_done, 1024);
        assert_eq!(entry.total_bytes, 6_788_069);
        let value = serde_json::to_value(&entry).unwrap();
        assert_eq!(value["displayName"], "Orientación de páginas");
        assert_eq!(value["status"], "partial");
        assert_eq!(value["tier"], "intelligent");
        let back: ModelEntry = serde_json::from_value(value).unwrap();
        assert_eq!(back.files.len(), 1);
        assert_eq!(back.files[0].name, "inference.onnx");
    }

    #[test]
    fn download_outcome_carries_failure_reason() {
        // T6 S7: cancelled/failed outcomes carry why (and how far the
        // download got); installed carries neither.
        let failed: DownloadOutcome = serde_json::from_str(
            r#"{"status":"failed","reason":"http 404 for pp-lcnet-doc-ori/inference.onnx"}"#,
        )
        .unwrap();
        assert_eq!(failed.status, DownloadStatus::Failed);
        assert!(failed.reason.as_deref().unwrap().contains("404"));
        let value = serde_json::to_value(&failed).unwrap();
        assert_eq!(value["status"], "failed");
        let cancelled: DownloadOutcome = serde_json::from_str(
            r#"{"status":"cancelled","bytesDone":1024}"#,
        )
        .unwrap();
        assert_eq!(cancelled.status, DownloadStatus::Cancelled);
        assert_eq!(cancelled.bytes_done, Some(1024));
        let installed: DownloadOutcome =
            serde_json::from_str(r#"{"status":"installed"}"#).unwrap();
        assert_eq!(installed.status, DownloadStatus::Installed);
        assert_eq!(installed.reason, None);
        let mismatch: DownloadOutcome =
            serde_json::from_str(r#"{"status":"checksumMismatch"}"#).unwrap();
        assert_eq!(mismatch.status, DownloadStatus::ChecksumMismatch);
        let value = serde_json::to_value(&mismatch).unwrap();
        assert_eq!(value["status"], "checksumMismatch");
    }

    #[test]
    fn model_status_camel_case_values_match_the_kotlin_side() {
        // The Kotlin side sends these exact strings in `list_models`.
        assert_eq!(serde_json::to_value(ModelStatus::Installed).unwrap(), "installed");
        assert_eq!(serde_json::to_value(ModelStatus::Partial).unwrap(), "partial");
        assert_eq!(serde_json::to_value(ModelStatus::NotInstalled).unwrap(), "notInstalled");
        assert_eq!(serde_json::to_value(ModelStatus::Corrupt).unwrap(), "corrupt");
        let back: ModelStatus = serde_json::from_str("\"notInstalled\"").unwrap();
        assert_eq!(back, ModelStatus::NotInstalled);
    }

    #[test]
    fn delete_report_and_usage_round_trip() {
        let deleted: DeleteReport =
            serde_json::from_str(r#"{"deleted":true}"#).unwrap();
        assert!(deleted.deleted);
        let value = serde_json::to_value(&deleted).unwrap();
        assert_eq!(value["deleted"], true);
        let usage: ModelsUsage =
            serde_json::from_str(r#"{"bytes":6788069}"#).unwrap();
        assert_eq!(usage.bytes, 6_788_069);
        let value = serde_json::to_value(&usage).unwrap();
        assert_eq!(value["bytes"], 6_788_069);
    }

    #[test]
    fn photo_burst_reuses_document_session_shape() {
        // R11 S11: `capture_photos` returns the `DocumentSession` shape
        // (one photo item per path); a burst of `photo-` files with
        // per-shot reports deserializes exactly like a document session.
        let session: DocumentSession = serde_json::from_str(
            r#"{"paths":["/data/photo-20240101-120000-001.jpg","/data/photo-20240101-120000-002.jpg"],"locations":["written","none"],"latitudes":[-34.90569,null],"longitudes":[-56.16447,null]}"#,
        )
        .unwrap();
        assert_eq!(session.paths.len(), 2);
        assert!(session.paths[0].contains("photo-"));
        assert_eq!(session.locations, vec!["written".to_string(), "none".to_string()]);
        assert_eq!(session.latitudes, vec![Some(-34.90569), None]);
        assert_eq!(session.longitudes, vec![Some(-56.16447), None]);
        let value = serde_json::to_value(&session).unwrap();
        assert_eq!(value["paths"][1], "/data/photo-20240101-120000-002.jpg");
    }

    #[test]
    fn document_session_taken_at_and_accuracies_round_trip() {
        // Per-shot capture times (epoch ms) and horizontal accuracies
        // (m) travel parallel to `paths` (`null` where unknown); the
        // plugin always sends both arrays on the aligned branch.
        let session: DocumentSession = serde_json::from_str(
            r#"{"paths":["/data/a.jpg","/data/b.jpg"],"locations":["written","approximate"],"latitudes":[-34.90569,-34.9057],"longitudes":[-56.16447,-56.16448],"takenAt":[1700000000000,null],"accuracies":[30.0,200.4]}"#,
        )
        .unwrap();
        assert_eq!(session.taken_at, Some(vec![Some(1_700_000_000_000), None]));
        assert_eq!(session.accuracies, Some(vec![Some(30.0), Some(200.4)]));
        let value = serde_json::to_value(&session).unwrap();
        assert_eq!(value["takenAt"], serde_json::json!([1700000000000i64, null]));
        assert_eq!(value["accuracies"], serde_json::json!([30.0, 200.4]));
        let back: DocumentSession = serde_json::from_value(value).unwrap();
        assert_eq!(back.taken_at, session.taken_at);
        assert_eq!(back.accuracies, session.accuracies);
    }

    #[test]
    fn document_session_without_taken_at_or_accuracies_stays_legacy_compatible() {
        // Older natives (and the EXIF-fallback branch) omit both keys:
        // None, never a fabricated time or accuracy.
        let session: DocumentSession =
            serde_json::from_str(r#"{"paths":["/data/a.jpg"]}"#).unwrap();
        assert_eq!(session.taken_at, None);
        assert_eq!(session.accuracies, None);
    }

    #[test]
    fn single_photo_accuracy_round_trips() {
        // Single-shot horizontal accuracy (m); absent when GPS is off,
        // the fix is precise-but-unrecorded, or the native predates it.
        let photo: StartResult = serde_json::from_str(
            r#"{"path":"/data/p.jpg","location":"approximate","latitude":-34.90569,"longitude":-56.16447,"accuracy":200.4}"#,
        )
        .unwrap();
        assert_eq!(photo.accuracy, Some(200.4));
        let value = serde_json::to_value(&photo).unwrap();
        assert_eq!(value["accuracy"], 200.4);
    }

    #[test]
    fn single_photo_without_accuracy_defaults_to_none() {
        let photo: StartResult =
            serde_json::from_str(r#"{"path":"/data/p.jpg","location":"none"}"#).unwrap();
        assert_eq!(photo.accuracy, None);
    }

    #[test]
    fn current_location_accuracy_round_trips() {
        let fix: CurrentLocation = serde_json::from_str(
            r#"{"latitude":-34.90569,"longitude":-56.16447,"accuracy":200.4}"#,
        )
        .unwrap();
        assert_eq!(fix.accuracy, Some(200.4));
        let value = serde_json::to_value(&fix).unwrap();
        assert_eq!(value["accuracy"], 200.4);
        let legacy: CurrentLocation = serde_json::from_str(r#"{}"#).unwrap();
        assert_eq!(legacy.accuracy, None);
    }

    #[test]
    fn auto_correct_result_carries_trim_crop_without_quad() {
        // No page found: only a margin crop and no straightening.
        // Older natives omit `crop`: None means no trim.
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"crop":{"x":0.02,"y":0.0,"width":0.96,"height":1.0},"confidence":0.0}"#,
        )
        .unwrap();
        assert!(result.quad.is_none());
        let crop = result.crop.as_ref().unwrap();
        assert_eq!(crop.x, 0.02);
        assert_eq!(crop.width, 0.96);
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":1.0,"confidence":0.4}"#)
                .unwrap();
        assert!(legacy.crop.is_none());
        assert_eq!(legacy.straighten_degrees, 1.0);
    }


    #[test]
    fn auto_correct_result_carries_the_abstain_candidate_quad() {
        // T12 A: on policy abstain the native side returns the best
        // candidate quad (agreement hull, classic, or confident
        // DocQuad) flagged with its source — the editor button uses
        // it, the background job never applies it.
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.2,"cornerCandidateQuad":{"topLeft":{"x":0.25,"y":0.2},"topRight":{"x":0.8,"y":0.2},"bottomRight":{"x":0.8,"y":0.9},"bottomLeft":{"x":0.25,"y":0.9}},"cornerCandidateSource":"classic","cornerCandidateConfidence":0.65}"#,
        )
        .unwrap();
        let quad = result.corner_candidate_quad.as_ref().unwrap();
        assert_eq!(quad.top_left.x, 0.25);
        assert_eq!(result.corner_candidate_source.as_deref(), Some("classic"));
        assert_eq!(result.corner_candidate_confidence, Some(0.65));
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["cornerCandidateSource"], "classic");
        // Legacy natives omit every candidate key: None, never a guess.
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.2}"#)
                .unwrap();
        assert!(legacy.corner_candidate_quad.is_none());
        assert!(legacy.corner_candidate_source.is_none());
        assert!(legacy.corner_candidate_confidence.is_none());
    }

    #[test]
    fn curvature_score_round_trips_with_gate_fields() {
        // T12 B: `evaluate_curvature` reports the gate metrics plus the
        // suggestion flag; old natives omit it entirely.
        let score: CurvatureScore = serde_json::from_str(
            r#"{"nlines":48,"bow":0.0004,"angvar":0.0005,"tilt":0.02,"kink":0.001,"coverage":1.0,"curved":false}"#,
        )
        .unwrap();
        assert_eq!(score.nlines, 48);
        assert!(!score.curved);
        let value = serde_json::to_value(&score).unwrap();
        assert_eq!(value["angvar"], 0.0005);
    }

    #[test]
    fn recognize_text_result_keeps_the_contract_keys() {
        // T40 S6/S7: the Kotlin `recognize_text` receipt resolves
        // exactly {text, lines:[{text, score, box:[8]}], width,
        // height, modelId, modelVersion, modelSha256, ms}; the typed
        // bridge must keep every key (camelCase, `box` unrenamed).
        let result: RecognizeTextResult = serde_json::from_str(
            r#"{"text":"hola\nmundo","lines":[{"text":"hola","score":0.9,"box":[1.0,2.0,3.0,4.0,5.0,6.0,7.0,8.0]},{"text":"mundo","score":0.8,"box":[1.0,12.0,3.0,14.0,5.0,16.0,7.0,18.0]}],"width":2480,"height":3508,"modelId":"ocr","modelVersion":"2ba1506+b8f84f0","modelSha256":"det+rec","ms":2100}"#,
        )
        .unwrap();
        assert_eq!(result.text, "hola\nmundo");
        assert_eq!(result.lines.len(), 2);
        assert_eq!(result.lines[0].text_box, [1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0]);
        assert_eq!(result.width, 2480);
        assert_eq!(result.model_version, "2ba1506+b8f84f0");
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["lines"][0]["box"][7], 8.0);
        assert_eq!(value["modelSha256"], "det+rec");
        assert_eq!(value["ms"], 2100);
    }

    #[test]
    fn recognize_text_result_truncated_defaults_to_false() {
        // T52 S4: `truncated` marks a partial page (the 45 s budget
        // cut the run or the 300-box cap dropped lines). Older
        // payloads omit it: the page is whole, never partial.
        let legacy: RecognizeTextResult = serde_json::from_str(
            r#"{"text":"hola","lines":[],"width":100,"height":200,"modelId":"ocr","modelVersion":"v","modelSha256":"s","ms":10}"#,
        )
        .unwrap();
        assert!(!legacy.truncated);
        let partial: RecognizeTextResult = serde_json::from_str(
            r#"{"text":"hola","lines":[],"width":100,"height":200,"modelId":"ocr","modelVersion":"v","modelSha256":"s","ms":45000,"truncated":true}"#,
        )
        .unwrap();
        assert!(partial.truncated);
        let value = serde_json::to_value(&partial).unwrap();
        assert_eq!(value["truncated"], true);
    }

    #[test]
    fn auto_correct_result_carries_the_auto_flatten_decision() {
        // JD-A-001: the Kotlin worker puts the A7 flatten decision on
        // the autoCorrect result; the typed bridge used to drop it, so
        // the TS adapter never requested the dewarp step.
        let result: AutoCorrectResult = serde_json::from_str(
            r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.9,"dewarpAuto":true,"dewarpModelId":"uvdoc","dewarpModelVersion":"8d5f0e6","dewarpModelSha256":"e09d","dewarpTau":0.9,"dewarpMargin":0.1}"#,
        )
        .unwrap();
        assert_eq!(result.dewarp_auto, Some(true));
        let value = serde_json::to_value(&result).unwrap();
        assert_eq!(value["dewarpAuto"], true);
        assert_eq!(value["dewarpModelId"], "uvdoc");
        assert_eq!(value["dewarpModelVersion"], "8d5f0e6");
        assert_eq!(value["dewarpModelSha256"], "e09d");
        assert_eq!(value["dewarpTau"], 0.9);
        assert_eq!(value["dewarpMargin"], 0.1);
        // Old natives omit the decision: None, never a flatten.
        let legacy: AutoCorrectResult =
            serde_json::from_str(r#"{"quad":null,"straightenDegrees":0.0,"confidence":0.2}"#)
                .unwrap();
        assert!(legacy.dewarp_auto.is_none());
        assert!(legacy.dewarp_model_version.is_none());
    }

    #[test]
    fn edited_photo_carries_the_dewarp_receipt() {
        // JD-A-004: the edit receipt (applied flag + the weights that
        // actually produced the JPEG) must reach the TS side.
        let edited: EditedPhoto = serde_json::from_str(
            r#"{"path":"/e.jpg","width":10,"height":12,"bytes":99,"location":"none","dewarpApplied":true,"dewarpModelId":"uvdoc","dewarpModelVersion":"8d5f0e6","dewarpModelSha256":"e09d","dewarpTau":0.9,"dewarpMargin":0.1}"#,
        )
        .unwrap();
        let value = serde_json::to_value(&edited).unwrap();
        assert_eq!(value["dewarpApplied"], true);
        assert_eq!(value["dewarpModelId"], "uvdoc");
        assert_eq!(value["dewarpModelVersion"], "8d5f0e6");
        assert_eq!(value["dewarpModelSha256"], "e09d");
        assert_eq!(value["dewarpTau"], 0.9);
        assert_eq!(value["dewarpMargin"], 0.1);
        let fallback: EditedPhoto = serde_json::from_str(
            r#"{"path":"/e.jpg","width":10,"height":12,"bytes":99,"dewarpApplied":false}"#,
        )
        .unwrap();
        assert_eq!(fallback.dewarp_applied, Some(false));
        assert!(fallback.dewarp_model_version.is_none());
        // No receipt at all stays None (the TS side reads it as not flattened).
        let legacy: EditedPhoto =
            serde_json::from_str(r#"{"path":"/e.jpg","width":1,"height":1,"bytes":1}"#).unwrap();
        assert!(legacy.dewarp_applied.is_none());
    }

    #[test]
    fn auto_correct_payload_carries_the_flatten_switch() {
        // JD-A-002: an explicit OFF must reach Kotlin (`mlFlattenAuto`
        // defaults to true natively when the key is missing).
        let off = auto_correct_payload("/p.jpg", Some("k".into()), Some("advanced".into()), Some(true), Some(true), Some(3), Some(false));
        assert_eq!(off["mlFlattenAuto"], false);
        assert_eq!(off["mlMode"], "advanced");
        assert_eq!(off["mlCropLevel"], 3);
        let on = auto_correct_payload("/p.jpg", None, None, None, None, None, Some(true));
        assert_eq!(on["mlFlattenAuto"], true);
        let missing = auto_correct_payload("/p.jpg", None, None, None, None, None, None);
        assert!(missing["mlFlattenAuto"].is_null());
    }

    #[test]
    fn transcription_status_keeps_the_contract_keys() {
        // T5 S6: the Kotlin `transcriptionStatus` snapshot resolves
        // exactly {state, itemId?, progress, phase?, result?, error?,
        // missingModelIds?}; the typed bridge must keep every key.
        let status: TranscriptionStatus = serde_json::from_str(
            r#"{"state":"done","itemId":"it-1","progress":100,"phase":"diarizing","result":{"segments":[{"startMs":500,"endMs":2000,"text":"hola","speaker":"1"}],"models":[{"modelId":"asr-moonshine-tiny-es","modelVersion":"8779ea4","modelSha256":"aa+bb"}],"diarized":true}}"#,
        )
        .unwrap();
        assert_eq!(status.state, "done");
        assert_eq!(status.item_id.as_deref(), Some("it-1"));
        let result = status.result.as_ref().unwrap();
        assert_eq!(result.segments.len(), 1);
        assert_eq!(result.segments[0].start_ms, 500);
        assert_eq!(result.segments[0].speaker.as_deref(), Some("1"));
        assert_eq!(result.models[0].model_sha256, "aa+bb");
        assert!(result.diarized);
        let value = serde_json::to_value(&status).unwrap();
        assert_eq!(value["result"]["segments"][0]["startMs"], 500);
        assert_eq!(value["result"]["models"][0]["modelSha256"], "aa+bb");
        // Error payloads carry the stable code; missing ids travel
        // only on models_missing.
        let err: TranscriptionStatus = serde_json::from_str(
            r#"{"state":"error","progress":12,"phase":"decoding","error":"models_missing:vad-silero-v5","missingModelIds":["vad-silero-v5"]}"#,
        )
        .unwrap();
        assert_eq!(err.error.as_deref(), Some("models_missing:vad-silero-v5"));
        assert!(err.result.is_none());
        let idle: TranscriptionStatus =
            serde_json::from_str(r#"{"state":"idle","progress":0}"#).unwrap();
        assert!(idle.item_id.is_none());
        assert!(idle.phase.is_none());
    }

    #[test]
    fn recognize_text_payload_carries_model_only_when_set() {
        // T50 S4/S6: the `model` pick travels only when set (missing
        // keeps the native `ocr` default); unknown values travel too
        // and are rejected natively, never guessed here.
        let default = recognize_text_payload("/p.jpg", None);
        assert_eq!(default["path"], "/p.jpg");
        assert!(default.get("model").is_none());
        let fast = recognize_text_payload("/p.jpg", Some("ocr-fast".to_string()));
        assert_eq!(fast["model"], "ocr-fast");
        let full = recognize_text_payload("/p.jpg", Some("ocr".to_string()));
        assert_eq!(full["model"], "ocr");
    }

    #[test]
    fn edit_photo_payload_carries_best_effort_only_when_set() {
        // JD-A-003: the background auto path's best-effort flag must
        // reach Kotlin, else a failed flatten deletes the geometric edit.
        let payload = edit_photo_payload(EditPhotoArgs {
            src_path: "/p.jpg",
            rotation_degrees: None,
            straighten_degrees: None,
            crop: None,
            quad: None,
            quality: None,
            gps_enabled: false,
            filter: None,
            dewarp: Some(true),
            ml_mode: Some("advanced".into()),
            dewarp_best_effort: Some(true),
        })
        .unwrap();
        assert_eq!(payload["dewarp"], true);
        assert_eq!(payload["mlMode"], "advanced");
        assert_eq!(payload["dewarpBestEffort"], true);
        let manual = edit_photo_payload(EditPhotoArgs {
            src_path: "/p.jpg",
            rotation_degrees: None,
            straighten_degrees: None,
            crop: None,
            quad: None,
            quality: None,
            gps_enabled: false,
            filter: None,
            dewarp: Some(true),
            ml_mode: None,
            dewarp_best_effort: None,
        })
        .unwrap();
        assert!(manual.get("dewarpBestEffort").is_none());
        assert!(manual.get("filter").is_none());
    }

    #[test]
    fn install_files_status_wire_values_match_kotlin() {
        // T53 S4/S7 wire values: `installed | partial | failed |
        // checksumMismatch` (Kotlin `installFilesStatus`).
        assert_eq!(serde_json::to_value(InstallFilesStatus::Installed).unwrap(), "installed");
        assert_eq!(serde_json::to_value(InstallFilesStatus::Partial).unwrap(), "partial");
        assert_eq!(serde_json::to_value(InstallFilesStatus::Failed).unwrap(), "failed");
        assert_eq!(
            serde_json::to_value(InstallFilesStatus::ChecksumMismatch).unwrap(),
            "checksumMismatch"
        );
        let back: InstallFilesStatus = serde_json::from_str("\"partial\"").unwrap();
        assert_eq!(back, InstallFilesStatus::Partial);
    }

    #[test]
    fn install_files_outcome_round_trips() {
        // T53 S4/S7: the multi-file picker receipt carries the now
        // installed names, the still-missing names and the skipped
        // unknown picks; the failure cause travels only on `failed`.
        let outcome: InstallFilesOutcome = serde_json::from_str(
            r#"{"status":"partial","installed":["pp-ocrv6-tiny-det.onnx"],"missing":["pp-ocrv6-small-rec.onnx","pp-ocrv6-small-rec-inference.yml"],"unknown":["random.bin"]}"#,
        )
        .unwrap();
        assert_eq!(outcome.status, InstallFilesStatus::Partial);
        assert_eq!(outcome.installed, vec!["pp-ocrv6-tiny-det.onnx".to_string()]);
        assert_eq!(outcome.missing.len(), 2);
        assert_eq!(outcome.unknown, vec!["random.bin".to_string()]);
        assert_eq!(outcome.reason, None);
        let value = serde_json::to_value(&outcome).unwrap();
        assert_eq!(value["status"], "partial");
        assert_eq!(value["missing"], serde_json::json!(["pp-ocrv6-small-rec.onnx", "pp-ocrv6-small-rec-inference.yml"]));
        // A complete install carries empty missing/unknown lists.
        let done: InstallFilesOutcome = serde_json::from_str(
            r#"{"status":"installed","installed":["a","b"],"missing":[],"unknown":[]}"#,
        )
        .unwrap();
        assert_eq!(done.status, InstallFilesStatus::Installed);
        assert!(done.missing.is_empty());
        // Older payloads omit every new list: empty, never fabricated.
        let legacy: InstallFilesOutcome =
            serde_json::from_str(r#"{"status":"failed","reason":"No se pudo leer el archivo elegido"}"#).unwrap();
        assert_eq!(legacy.status, InstallFilesStatus::Failed);
        assert!(legacy.installed.is_empty());
        assert!(legacy.missing.is_empty());
        assert_eq!(legacy.reason.as_deref(), Some("No se pudo leer el archivo elegido"));
    }
}
