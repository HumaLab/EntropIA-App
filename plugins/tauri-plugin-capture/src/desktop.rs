use serde::de::DeserializeOwned;
use tauri::{AppHandle, Runtime, plugin::PluginApi};

use crate::{
    AutoCorrectResult, CurvatureScore, CurrentLocation, DeleteReport, DocumentSession, DownloadOutcome, EditCrop,
    EditFilter, EditQuad, EditedPhoto, InstallFilesOutcome, LocationPermission, ModelEntry, ModelsUsage,
    RecognizeTextResult,
    RecoveryEntry, RecoveryReport, RecordingInfo, RecordingLevel, RecordingStatus, Result, StartResult, StopResult,
    SuggestCornersResult, TestSaveReport, ThumbnailInfo, TranscriptionStart, TranscriptionStatus,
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

    pub async fn start_recording(
        &self,
        _lang: Option<String>,
        _input_device_id: Option<String>,
    ) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn list_input_devices(
        &self,
    ) -> Result<Vec<crate::InputDevice>> {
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

    pub async fn resume_interrupted(
        &self,
        _path: &str,
        _input_device_id: Option<String>,
    ) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn capture_document_session(
        &self,
        _gps_enabled: bool,
        _lang: Option<String>,
        _batch_name: Option<String>,
    ) -> Result<DocumentSession> {
        Self::unsupported().await
    }

    pub async fn capture_photo(
        &self,
        _gps_enabled: bool,
        _lang: Option<String>,
    ) -> Result<StartResult> {
        Self::unsupported().await
    }

    pub async fn capture_photos(
        &self,
        _gps_enabled: bool,
        _lang: Option<String>,
        _batch_name: Option<String>,
    ) -> Result<DocumentSession> {
        Self::unsupported().await
    }

    pub async fn request_location_permission(&self, _enable: Option<bool>, _lang: Option<String>) -> Result<LocationPermission> {
        Self::unsupported().await
    }

    pub async fn current_location(&self) -> Result<CurrentLocation> {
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
        _gps_enabled: bool,
        _filter: Option<EditFilter>,
        _dewarp: Option<bool>,
        _ml_mode: Option<String>,
        _dewarp_best_effort: Option<bool>,
    ) -> Result<EditedPhoto> {
        Self::unsupported().await
    }

    /// T12 B S5: curvature evaluation for the suggestion chip.
    pub async fn evaluate_curvature(
        &self,
        _path: &str,
        _rotation_degrees: Option<i32>,
        _straighten_degrees: Option<f64>,
        _crop: Option<EditCrop>,
        _quad: Option<EditQuad>,
    ) -> Result<CurvatureScore> {
        Self::unsupported().await
    }

    pub async fn share_export(&self, _file_name: &str) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn suggest_corners(&self, _path: &str) -> Result<SuggestCornersResult> {
        Self::unsupported().await
    }

    /// T40 S6/S7: on-demand text recognition (desktop stub).
    ///
    /// T50 S4: the optional `model` mirrors the Android pick.
    pub async fn recognize_text(&self, _path: &str, _model: Option<String>) -> Result<RecognizeTextResult> {
        Self::unsupported().await
    }

    pub async fn auto_correct(
        &self,
        _path: &str,
        _job_key: Option<String>,
        _ml_mode: Option<String>,
        _ml_doc_orientation: Option<bool>,
        _ml_page_corners: Option<bool>,
        _ml_crop_level: Option<i32>,
        _ml_flatten_auto: Option<bool>,
    ) -> Result<AutoCorrectResult> {
        Self::unsupported().await
    }

    pub async fn cancel_auto_correct(&self, _job_key: &str) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn list_models(&self) -> Result<Vec<ModelEntry>> {
        Self::unsupported().await
    }

    pub async fn download_model(&self, _id: &str) -> Result<DownloadOutcome> {
        Self::unsupported().await
    }

    pub async fn cancel_model_download(&self, _id: &str) -> Result<()> {
        Self::unsupported().await
    }

    pub async fn delete_model(&self, _id: &str) -> Result<DeleteReport> {
        Self::unsupported().await
    }

    pub async fn install_model_from_file(&self, _id: &str) -> Result<DownloadOutcome> {
        Self::unsupported().await
    }

    /// T53 S4/S7 desktop stub: file installs need SAF on Android.
    pub async fn install_model_files_from_picker(&self, _id: &str) -> Result<InstallFilesOutcome> {
        Self::unsupported().await
    }

    pub async fn models_usage(&self) -> Result<ModelsUsage> {
        Self::unsupported().await
    }

    pub async fn save_export(&self, _file_name: &str) -> Result<TestSaveReport> {
        Self::unsupported().await
    }

    /// T33 S7 desktop stub: the TS side falls back to `window.open`.
    pub async fn open_url(&self, _url: &str) -> Result<()> {
        Self::unsupported().await
    }

    /// I8 (b) desktop stub: no system settings page on desktop.
    pub async fn open_app_settings(&self) -> Result<()> {
        Self::unsupported().await
    }

    /// T5 S6 desktop stub: transcription needs the Android service.
    pub async fn transcribe_interview(
        &self,
        _item_id: &str,
        _audio_path: &str,
        _diarize: bool,
    ) -> Result<TranscriptionStart> {
        Self::unsupported().await
    }

    /// T5 S6 desktop stub: transcription needs the Android service.
    pub async fn transcription_status(&self, _item_id: Option<&str>) -> Result<TranscriptionStatus> {
        Self::unsupported().await
    }

    /// T5 S6 desktop stub: transcription needs the Android service.
    pub async fn cancel_transcription(&self) -> Result<()> {
        Self::unsupported().await
    }
}
