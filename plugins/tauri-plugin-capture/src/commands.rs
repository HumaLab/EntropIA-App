use tauri::{AppHandle, Runtime, command};

use crate::{
    CaptureExt, DocumentSession, EditCrop, EditQuad, EditedPhoto, PhotoInfo, PhotoInspection,
    RecoveryReport, RecordingInfo, RecordingLevel, RecordingStatus, Result, StartResult, StopResult,
    TestDeleteReport, TestPayloadReport, TestSaveReport, TestZipReport, ThumbnailInfo,
};

#[command]
pub(crate) async fn start_recording<R: Runtime>(app: AppHandle<R>) -> Result<StartResult> {
    app.capture().start_recording().await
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
) -> Result<StartResult> {
    app.capture().resume_interrupted(&path).await
}

#[command]
pub(crate) async fn capture_camerax<R: Runtime>(app: AppHandle<R>) -> Result<StartResult> {
    app.capture().capture_camerax().await
}

#[command]
pub(crate) async fn capture_system_camera<R: Runtime>(app: AppHandle<R>) -> Result<StartResult> {
    app.capture().capture_system_camera().await
}

#[command]
pub(crate) async fn capture_mlkit_scanner<R: Runtime>(app: AppHandle<R>) -> Result<StartResult> {
    app.capture().capture_mlkit_scanner().await
}

#[command]
pub(crate) async fn inspect_photo<R: Runtime>(
    app: AppHandle<R>,
    path: String,
) -> Result<PhotoInspection> {
    app.capture().inspect_photo(&path).await
}

#[command]
pub(crate) async fn list_photos<R: Runtime>(app: AppHandle<R>) -> Result<Vec<PhotoInfo>> {
    app.capture().list_photos().await
}

#[command]
pub(crate) async fn delete_photo<R: Runtime>(app: AppHandle<R>, path: String) -> Result<()> {
    app.capture().delete_photo(&path).await
}

/// Multi-page CameraX session (T3, S2c): captures pages in a row; «Listo»
/// ends the session and returns every captured path.
#[command]
pub(crate) async fn capture_document_session<R: Runtime>(
    app: AppHandle<R>,
) -> Result<DocumentSession> {
    app.capture().capture_document_session().await
}

/// One CameraX still for a Foto item (T4, S2d): JPEG, no automatic crop.
#[command]
pub(crate) async fn capture_photo<R: Runtime>(app: AppHandle<R>) -> Result<StartResult> {
    app.capture().capture_photo().await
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
) -> Result<EditedPhoto> {
    app.capture()
        .edit_photo(
            &src_path,
            rotation_degrees,
            straighten_degrees,
            crop,
            quad,
            quality,
        )
        .await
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

/// Generates the deterministic pseudo-random payload for the phase-0
/// Zip64 test (S8e). `total_mb` defaults to 4608 on the native side.
#[command]
pub(crate) async fn make_test_payload<R: Runtime>(
    app: AppHandle<R>,
    total_mb: Option<u64>,
) -> Result<TestPayloadReport> {
    app.capture().make_test_payload(total_mb).await
}

/// Builds `cacheDir/export/zip-test.zip` in STORED mode with a
/// `manifest-sha256.txt` entry (S8e).
#[command]
pub(crate) async fn build_test_zip<R: Runtime>(app: AppHandle<R>) -> Result<TestZipReport> {
    app.capture().build_test_zip().await
}

/// Opens the Android share sheet for the test zip (S8f). The temp zip is
/// kept when the sheet returns.
#[command]
pub(crate) async fn share_test_zip<R: Runtime>(app: AppHandle<R>) -> Result<()> {
    app.capture().share_test_zip().await
}

/// Lets the user pick a destination with the Storage Access Framework and
/// streams the test zip there (S8f).
#[command]
pub(crate) async fn save_test_zip<R: Runtime>(app: AppHandle<R>) -> Result<TestSaveReport> {
    app.capture().save_test_zip().await
}

/// Deletes the phase-0 zip test data.
#[command]
pub(crate) async fn delete_test_data<R: Runtime>(app: AppHandle<R>) -> Result<TestDeleteReport> {
    app.capture().delete_test_data().await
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

#[command]
pub(crate) async fn list_recordings<R: Runtime>(app: AppHandle<R>) -> Result<Vec<RecordingInfo>> {
    app.capture().list_recordings().await
}
