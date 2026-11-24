use tauri::{AppHandle, Runtime, command};

use crate::{
    CaptureExt, PhotoInfo, PhotoInspection, RecoveryReport, RecordingInfo, RecordingStatus, Result,
    StartResult, StopResult, TestDeleteReport, TestPayloadReport, TestSaveReport, TestZipReport,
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

#[command]
pub(crate) async fn recording_status<R: Runtime>(app: AppHandle<R>) -> Result<RecordingStatus> {
    app.capture().recording_status().await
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

#[command]
pub(crate) async fn list_recordings<R: Runtime>(app: AppHandle<R>) -> Result<Vec<RecordingInfo>> {
    app.capture().list_recordings().await
}
