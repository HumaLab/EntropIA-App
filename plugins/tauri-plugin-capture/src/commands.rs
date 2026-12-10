use tauri::{AppHandle, Runtime, command};

use crate::{
    AutoCorrectResult, CaptureExt, CurvatureScore, CurrentLocation, DeleteReport, DocumentSession, DownloadOutcome,
    EditCrop,
    EditFilter, EditQuad, EditedPhoto, InputDevice, InstallFilesOutcome, LocationPermission, ModelEntry, ModelsUsage,
    RecognizeTextResult, RecoveryReport, RecordingInfo, RecordingLevel, RecordingStatus, Result, StartResult,
    StopResult, SuggestCornersResult, TestSaveReport, ThumbnailInfo, TranscriptionStart, TranscriptionStatus,
};

/// T6 S5b L1: `lang` (`"es"`/`"en"`) drives the notification language;
/// missing means the device locale.
/// T7 S5c: `input_device_id` selects an external mic; missing keeps the
/// built-in mic with no `setPreferredDevice` call.
#[command]
pub(crate) async fn start_recording<R: Runtime>(
    app: AppHandle<R>,
    lang: Option<String>,
    input_device_id: Option<String>,
) -> Result<StartResult> {
    app.capture()
        .start_recording(lang, input_device_id)
        .await
}

/// T7 S5c recordable inputs (`getDevices(GET_DEVICES_INPUTS)`), built-in first.
#[command]
pub(crate) async fn list_input_devices<R: Runtime>(
    app: AppHandle<R>,
) -> Result<Vec<InputDevice>> {
    app.capture().list_input_devices().await
}

#[command]
pub(crate) async fn pause_recording<R: Runtime>(app: AppHandle<R>) -> Result<()> {
    app.capture().pause_recording().await
}

#[command]
pub(crate) async fn resume_recording<R: Runtime>(app: AppHandle<R>) -> Result<()> {
    app.capture().resume_recording().await
}

#[command]
pub(crate) async fn stop_recording<R: Runtime>(app: AppHandle<R>) -> Result<StopResult> {
    app.capture().stop_recording().await
}

#[command]
pub(crate) async fn recovery_report<R: Runtime>(app: AppHandle<R>) -> Result<RecoveryReport> {
    app.capture().recovery_report().await
}

#[command]
pub(crate) async fn resume_interrupted<R: Runtime>(
    app: AppHandle<R>,
    path: String,
    input_device_id: Option<String>,
) -> Result<StartResult> {
    app.capture()
        .resume_interrupted(&path, input_device_id)
        .await
}

/// Multi-page CameraX session (T3, S2c): captures pages in a row; «Listo»
/// ends the session and returns every captured path.
/// T4 S2: `gps_enabled` travels from Settings; the native side reports
/// per-page `locations` (`"written" | "none"`).
/// R11 S11: `lang` (`"es"`/`"en"`) drives the camera button labels;
/// missing follows the device locale.
/// I8 (c): `batch_name` names the destination batch for the native top
/// bar («va a {lote}»); missing shows only the mode pill.
#[command]
pub(crate) async fn capture_document_session<R: Runtime>(
    app: AppHandle<R>,
    gps_enabled: Option<bool>,
    lang: Option<String>,
    batch_name: Option<String>,
) -> Result<DocumentSession> {
    app.capture()
        .capture_document_session(gps_enabled.unwrap_or(false), lang, batch_name)
        .await
}

/// One CameraX still for a Foto item (T4, S2d): JPEG, no automatic crop.
/// T4 S2: `gps_enabled` travels from Settings; the result reports
/// `location` (`"written" | "none"`).
///
/// R11 S11: «Volver a sacar» stays on this single-shot command; the
/// batch/cover «Foto» flow uses `capture_photos` (burst) instead.
/// `lang` (`"es"`/`"en"`) drives the camera button labels; missing
/// follows the device locale.
#[command]
pub(crate) async fn capture_photo<R: Runtime>(
    app: AppHandle<R>,
    gps_enabled: Option<bool>,
    lang: Option<String>,
) -> Result<StartResult> {
    app.capture()
        .capture_photo(gps_enabled.unwrap_or(false), lang)
        .await
}

/// R11 S11 photo burst: the camera stays open and every shutter press
/// saves one photo (same post-processing as the single shot); «Listo»
/// returns every shot with per-shot `locations`/`latitudes`/`longitudes`.
/// Reuses the [`DocumentSession`] shape: one photo item per path.
/// `lang` (`"es"`/`"en"`) drives the camera button labels; missing
/// follows the device locale.
/// I8 (c): `batch_name` names the destination batch for the native top
/// bar («va a {lote}»); missing shows only the mode pill.
#[command]
pub(crate) async fn capture_photos<R: Runtime>(
    app: AppHandle<R>,
    gps_enabled: Option<bool>,
    lang: Option<String>,
    batch_name: Option<String>,
) -> Result<DocumentSession> {
    app.capture()
        .capture_photos(gps_enabled.unwrap_or(false), lang, batch_name)
        .await
}

/// Precise-location runtime permission for the Settings GPS switch (T4 S2).
/// I8 (a): `lang` (`"es"`/`"en"`) drives the native confirm dialog;
/// missing follows the device locale.
#[command]
pub(crate) async fn request_location_permission<R: Runtime>(
    app: AppHandle<R>,
    enable: Option<bool>,
    lang: Option<String>,
) -> Result<LocationPermission> {
    app.capture().request_location_permission(enable, lang).await
}

/// R6 S6 current GPS fix for interview defaults: the freshest usable
/// last-known fix, or nulls when GPS is off or nothing qualifies. Never
/// throws for a missing fix; the UI falls back to the Ajustes place.
#[command]
pub(crate) async fn current_location<R: Runtime>(
    app: AppHandle<R>,
) -> Result<CurrentLocation> {
    app.capture().current_location().await
}

/// Small JPEG thumbnail for a stored photo, written to the cache dir (T3).
#[command]
pub(crate) async fn thumbnail_photo<R: Runtime>(
    app: AppHandle<R>,
    path: String,
    max_dimension: Option<u32>,
) -> Result<ThumbnailInfo> {
    app.capture().thumbnail_photo(&path, max_dimension).await
}

/// Native page editor (T3/T4): crop, straighten and rotate into a new JPEG.
/// T4 S2: `gps_enabled` travels from Settings; with GPS on the edit keeps
/// the source location, with GPS off it carries none.
/// T8 S6a: `filter` (`original | enhanced | bw`, default `original`)
/// transforms only the edited output, after every geometric step.
/// T30-B S6: `dewarp_best_effort` (absent = reject on flatten failure)
/// lets the background auto path keep the geometric edit instead.
#[allow(clippy::too_many_arguments)]
#[command]
pub(crate) async fn edit_photo<R: Runtime>(
    app: AppHandle<R>,
    src_path: String,
    rotation_degrees: Option<i32>,
    straighten_degrees: Option<f64>,
    crop: Option<EditCrop>,
    quad: Option<EditQuad>,
    quality: Option<u8>,
    gps_enabled: Option<bool>,
    filter: Option<EditFilter>,
    dewarp: Option<bool>,
    ml_mode: Option<String>,
    dewarp_best_effort: Option<bool>,
) -> Result<EditedPhoto> {
    app.capture()
        .edit_photo(
            &src_path,
            rotation_degrees,
            straighten_degrees,
            crop,
            quad,
            quality,
            gps_enabled.unwrap_or(false),
            filter,
            dewarp,
            ml_mode,
            dewarp_best_effort,
        )
        .await
}

/// T12 B S5: curvature evaluation for the suggestion chip. Replays the
/// current geometric params (same shapes as `edit_photo`; quad wins)
/// and reports the gate metrics plus the advisory `curved` flag.
#[allow(clippy::too_many_arguments)]
#[command]
pub(crate) async fn evaluate_curvature<R: Runtime>(
    app: AppHandle<R>,
    path: String,
    rotation_degrees: Option<i32>,
    straighten_degrees: Option<f64>,
    crop: Option<EditCrop>,
    quad: Option<EditQuad>,
) -> Result<CurvatureScore> {
    app.capture()
        .evaluate_curvature(&path, rotation_degrees, straighten_degrees, crop, quad)
        .await
}

/// T40 S6/S7: on-demand text recognition over one absolute image path
/// (the same file the editor reads). No mode gate (D1): only the
/// installed model and the ORT runtime gate it, and the native
/// side rejects naming the missing model. Returns the page text (lines
/// joined with `"\n"` in reading order) with per-line geometry and
/// the weights provenance.
///
/// T50 S4/S6: the optional `model` picks the weights (`"ocr"`
/// default | `"ocr-fast"`); `None` omits the key so old natives keep
/// the legacy default. Unknown values are rejected natively with the
/// `OCR_ERR_FAILED` literal.
#[command]
pub(crate) async fn recognize_text<R: Runtime>(
    app: AppHandle<R>,
    path: String,
    model: Option<String>,
) -> Result<RecognizeTextResult> {
    app.capture().recognize_text(&path, model).await
}

#[command]
pub(crate) async fn recording_status<R: Runtime>(app: AppHandle<R>) -> Result<RecordingStatus> {
    app.capture().recording_status().await
}

/// Live input level for the recording meter (T5, S2e).
#[command]
pub(crate) async fn recording_level<R: Runtime>(app: AppHandle<R>) -> Result<RecordingLevel> {
    app.capture().recording_level().await
}

/// T5 S6: starts one on-device interview transcription (rejects while
/// busy; rejects `models_missing:<ids>` when installs are missing).
/// `diarize` (missing = false) separates speakers. The audio path is
/// confined natively to `recordings/*.aac` (`audio_unreadable`
/// otherwise); the 6 h/day `mediaProcessing` cap ends the job as
/// `time_limit` (mapped in JS later; the status just carries the code).
#[command]
pub(crate) async fn transcribe_interview<R: Runtime>(
    app: AppHandle<R>,
    item_id: String,
    audio_path: String,
    diarize: Option<bool>,
) -> Result<TranscriptionStart> {
    app.capture()
        .transcribe_interview(&item_id, &audio_path, diarize.unwrap_or(false))
        .await
}

/// T5 S6: transcription state/progress/phase/result-or-error (`item_id`
/// filters: another item reads idle; missing reads the running job).
#[command]
pub(crate) async fn transcription_status<R: Runtime>(
    app: AppHandle<R>,
    item_id: Option<String>,
) -> Result<TranscriptionStatus> {
    app.capture().transcription_status(item_id.as_deref()).await
}

/// T5 S6: cancels the running transcription (best-effort, never throws
/// for an idle job).
#[command]
pub(crate) async fn cancel_transcription<R: Runtime>(app: AppHandle<R>) -> Result<()> {
    app.capture().cancel_transcription().await
}

/// Automatic corner suggestion (T10 S6c): pure-Kotlin detector over a
/// downscaled copy (long edge ~640 px). Returns the preloaded handles
/// plus confidence, or a null quad below the floor. Never auto-applies.
#[command]
pub(crate) async fn suggest_corners<R: Runtime>(
    app: AppHandle<R>,
    path: String,
) -> Result<SuggestCornersResult> {
    app.capture().suggest_corners(&path).await
}

/// S9d automatic capture correction: computes the edit params natively
/// (high-confidence quad, straightening angle, margin crop) off the
/// main thread. `job_key` lets the UI cancel the job when its page or
/// item is deleted; the UI applies the result through the editor path.
/// T6 S7 phase-1c: `ml_mode` (`"classic" | "smart" | "advanced"`,
/// classic when missing) and `ml_doc_orientation` (true when missing)
/// travel from Settings like `gps_enabled` does; the native side
/// enables the neural orientation only when the mode, the toggle, the
/// ORT runtime and the installed model all agree.
/// T5/T6 S5-S6: `ml_page_corners` (true when missing) travels the same
/// way for the optional corner model (Smart/Advanced P4 hull agreement).
/// D6 step 3: `ml_crop_level` (1..5, 3 when missing) travels the same
/// way for the «Recorte automático» slider; the native side clamps it
/// and maps it to the measured preset (default 3 = current gates).
/// T30-B S7: `ml_flatten_auto` (true when missing) carries the Advanced
/// «Aplanar páginas curvas» switch; an explicit false disables the flatten.
#[command]
pub(crate) async fn auto_correct<R: Runtime>(
    app: AppHandle<R>,
    path: String,
    job_key: Option<String>,
    ml_mode: Option<String>,
    ml_doc_orientation: Option<bool>,
    ml_page_corners: Option<bool>,
    ml_crop_level: Option<i32>,
    ml_flatten_auto: Option<bool>,
) -> Result<AutoCorrectResult> {
    app.capture()
        .auto_correct(
            &path,
            job_key,
            ml_mode,
            ml_doc_orientation,
            ml_page_corners,
            ml_crop_level,
            ml_flatten_auto,
        )
        .await
}

/// T6 S7 phase-1c model management: catalog entries with on-disk
/// status and partial-download progress, for the Models screen.
#[command]
pub(crate) async fn list_models<R: Runtime>(app: AppHandle<R>) -> Result<Vec<ModelEntry>> {
    app.capture().list_models().await
}

/// T6 S7 phase-1c: starts (or resumes) the download of one model off
/// the main thread and resolves when it settles; progress is pollable
/// through `list_models` while it runs. Downloads only happen here,
/// on explicit user action, never automatically.
#[command]
pub(crate) async fn download_model<R: Runtime>(
    app: AppHandle<R>,
    id: String,
) -> Result<DownloadOutcome> {
    app.capture().download_model(&id).await
}

/// T6 S7 phase-1c: cancels a running `download_model` job (best-effort).
#[command]
pub(crate) async fn cancel_model_download<R: Runtime>(
    app: AppHandle<R>,
    id: String,
) -> Result<()> {
    app.capture().cancel_model_download(&id).await
}

/// T6 S7 phase-1c: deletes every installed file of one model.
#[command]
pub(crate) async fn delete_model<R: Runtime>(
    app: AppHandle<R>,
    id: String,
) -> Result<DeleteReport> {
    app.capture().delete_model(&id).await
}

/// T6 S7 phase-1c: installs one model from a user-picked file through
/// SAF (`ACTION_OPEN_DOCUMENT`, mirroring save/export); the stream
/// must match the catalog sha256 exactly (D11: no network involved).
#[command]
pub(crate) async fn install_model_from_file<R: Runtime>(
    app: AppHandle<R>,
    id: String,
) -> Result<DownloadOutcome> {
    app.capture().install_model_from_file(&id).await
}

/// T53 S4/S7: installs a multi-file model from user-picked files
/// through SAF (`ACTION_OPEN_DOCUMENT` with multi selection). Every
/// picked file is matched to the catalog by name (exact catalog file
/// name, else the original HF file name when the catalog renames it)
/// and each match installs through the hashed/atomic native install
/// (size AND sha256 verified; wrong bytes read `checksumMismatch`).
/// Unknown names are skipped and reported, never installed; verified
/// siblings stay on disk (resumable). The receipt carries the now
/// installed names, the still-missing names and the skipped unknown
/// picks; `reason` travels only when `status` is `failed`.
#[command]
pub(crate) async fn install_model_files_from_picker<R: Runtime>(
    app: AppHandle<R>,
    id: String,
) -> Result<InstallFilesOutcome> {
    app.capture().install_model_files_from_picker(&id).await
}

/// T6 S7 phase-1c: total bytes under the model store, including
/// partial downloads and old versions.
#[command]
pub(crate) async fn models_usage<R: Runtime>(app: AppHandle<R>) -> Result<ModelsUsage> {
    app.capture().models_usage().await
}
/// S9d drops a pending/running `auto_correct` job (page/item deleted).
/// Best-effort: a late native result is ignored via the UI epoch guard.
#[command]
pub(crate) async fn cancel_auto_correct<R: Runtime>(
    app: AppHandle<R>,
    job_key: String,
) -> Result<()> {
    app.capture().cancel_auto_correct(&job_key).await
}

/// Shares a T6 export package from `cache/export/` through the Android
/// share sheet (FileProvider). The zip stays when the sheet returns; it
/// leaves only on receipt confirmation or user delete (T7).
#[command]
pub(crate) async fn share_export<R: Runtime>(
    app: AppHandle<R>,
    file_name: String,
) -> Result<()> {
    app.capture().share_export(&file_name).await
}

/// Saves a T6 export package through the Storage Access Framework
/// (`ACTION_CREATE_DOCUMENT`). No `resolveActivity` pre-check: on Android
/// 11+ package visibility hides the picker without a `<queries>` entry.
#[command]
pub(crate) async fn save_export<R: Runtime>(
    app: AppHandle<R>,
    file_name: String,
) -> Result<TestSaveReport> {
    app.capture().save_export(&file_name).await
}

/// T33 S7: opens an https URL in the system browser (privacy policy in
/// Ajustes). The native side rejects anything but `https:` before
/// touching the browser; desktop reports unsupported (the TS side
/// falls back to `window.open`).
#[command]
pub(crate) async fn open_url<R: Runtime>(
    app: AppHandle<R>,
    url: String,
) -> Result<()> {
    app.capture().open_url(&url).await
}

/// I8 (b): opens the app's page in the system settings
/// (`ACTION_APPLICATION_DETAILS_SETTINGS`) so the user can unblock a
/// denied permission. `PermissionScreen` invokes it with manual steps
/// as the fallback; desktop reports unsupported.
#[command]
pub(crate) async fn open_app_settings<R: Runtime>(
    app: AppHandle<R>,
) -> Result<()> {
    app.capture().open_app_settings().await
}

#[command]
pub(crate) async fn list_recordings<R: Runtime>(app: AppHandle<R>) -> Result<Vec<RecordingInfo>> {
    app.capture().list_recordings().await
}
