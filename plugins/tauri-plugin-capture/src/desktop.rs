use serde::de::DeserializeOwned;
use tauri::{AppHandle, Runtime, plugin::PluginApi};

use crate::{
    DocumentSession, EditCrop, EditQuad, EditedPhoto, PhotoInfo, PhotoInspection, RecoveryReport,
    RecordingInfo, RecordingLevel, RecordingStatus, Result, StartResult, StopResult,
    TestDeleteReport, TestPayloadReport, TestSaveReport, TestZipReport, ThumbnailInfo,
};

/// Initializes the desktop stub: every command reports unsupported.
pub fn init<R: Runtime, C: DeserializeOwned>(
    app: &AppHandle<R>,
    _api: PluginApi<R, C>,
) -> Result<Capture<R>> {
    Ok(Capture(app.clone()))
}

/// Desktop stub. Recording needs the Android foreground service.
#[derive(Debug, Clone)]
pub struct Capture<R: Runtime>(AppHandle<R>);

impl<R: Runtime> Capture<R> {
    async fn unsupported<T>() -> Result<T> {
        Err(crate::Error::UnsupportedPlatform)
    }

    pub async fn start_recording(&self) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn pause_recording(&self) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn resume_recording(&self) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn stop_recording(&self) -> Result<StopResult> {
        Self::unsupported().await
    }

    pub async fn recording_status(&self) -> Result<RecordingStatus> {
        Self::unsupported().await
    }

    pub async fn recording_level(&self) -> Result<RecordingLevel> {
        Self::unsupported().await
    }

    pub async fn list_recordings(&self) -> Result<Vec<RecordingInfo>> {
        Self::unsupported().await
    }

    pub async fn recovery_report(&self) -> Result<RecoveryReport> {
        Self::unsupported().await
    }

    pub async fn resume_interrupted(&self, _path: &str) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn capture_camerax(&self) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn capture_system_camera(&self) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn capture_mlkit_scanner(&self) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn inspect_photo(&self, _path: &str) -> Result<PhotoInspection> {
        Self::unsupported().await
    }

    pub async fn list_photos(&self) -> Result<Vec<PhotoInfo>> {
        Self::unsupported().await
    }

    pub async fn delete_photo(&self, _path: &str) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn capture_document_session(&self) -> Result<DocumentSession> {
        Self::unsupported().await
    }

    pub async fn capture_photo(&self) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn thumbnail_photo(
        &self,
        _path: &str,
        _max_dimension: Option<u32>,
    ) -> Result<ThumbnailInfo> {
        Self::unsupported().await
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn edit_photo(
        &self,
        _src_path: &str,
        _rotation_degrees: Option<i32>,
        _straighten_degrees: Option<f64>,
        _crop: Option<EditCrop>,
        _quad: Option<EditQuad>,
        _quality: Option<u8>,
    ) -> Result<EditedPhoto> {
        Self::unsupported().await
    }

    pub async fn make_test_payload(&self, _total_mb: Option<u64>) -> Result<TestPayloadReport> {
        Self::unsupported().await
    }

    pub async fn build_test_zip(&self) -> Result<TestZipReport> {
        Self::unsupported().await
    }

    pub async fn share_test_zip(&self) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn save_test_zip(&self) -> Result<TestSaveReport> {
        Self::unsupported().await
    }

    pub async fn delete_test_data(&self) -> Result<TestDeleteReport> {
        Self::unsupported().await
    }

    pub async fn share_export(&self, _file_name: &str) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn save_export(&self, _file_name: &str) -> Result<TestSaveReport> {
        Self::unsupported().await
    }
}
