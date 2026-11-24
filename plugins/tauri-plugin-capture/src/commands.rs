use tauri::{AppHandle, Runtime, command};

use crate::{
    CaptureExt, RecoveryReport, RecordingInfo, RecordingStatus, Result, StartResult, StopResult,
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
pub(crate) async fn recording_status<R: Runtime>(app: AppHandle<R>) -> Result<RecordingStatus> {
    app.capture().recording_status().await
}

#[command]
pub(crate) async fn list_recordings<R: Runtime>(app: AppHandle<R>) -> Result<Vec<RecordingInfo>> {
    app.capture().list_recordings().await
}
