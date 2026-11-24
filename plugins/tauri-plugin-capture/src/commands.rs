use tauri::{AppHandle, Runtime, command};

use crate::{
    CaptureExt, PhotoInfo, PhotoInspection, RecoveryReport, RecordingInfo, RecordingStatus, Result,
    StartResult, StopResult,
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

#[command]
pub(crate) async fn list_recordings<R: Runtime>(app: AppHandle<R>) -> Result<Vec<RecordingInfo>> {
    app.capture().list_recordings().await
}
