use serde::de::DeserializeOwned;
use tauri::{AppHandle, Runtime, plugin::PluginApi};

use crate::{
    DocumentSession, EditCrop, EditQuad, EditedPhoto, PhotoInfo, PhotoInspection, PhotoList,
    RecoveryReport, RecordingInfo, RecordingLevel, RecordingList, RecordingStatus, Result,
    StartResult, StopResult, TestDeleteReport, TestPayloadReport, TestSaveReport, TestZipReport,
    ThumbnailInfo,
};

#[cfg(target_os = "android")]
const PLUGIN_IDENTIFIER: &str = "app.tauri.capture";

/// Initializes the Android plugin classes.
pub fn init<R: Runtime, C: DeserializeOwned>(
    _app: &AppHandle<R>,
    api: PluginApi<R, C>,
) -> Result<Capture<R>> {
    #[cfg(target_os = "android")]
    let handle = api.register_android_plugin(PLUGIN_IDENTIFIER, "CapturePlugin")?;
    Ok(Capture(handle))
}

/// Access to the field-recording APIs on Android.
pub struct Capture<R: Runtime>(tauri::plugin::PluginHandle<R>);

impl<R: Runtime> Clone for Capture<R> {
    fn clone(&self) -> Self {
        Self(self.0.clone())
    }
}

impl<R: Runtime> Capture<R> {
    async fn invoke<T: DeserializeOwned>(
        &self,
        command: &str,
        payload: serde_json::Value,
    ) -> Result<T> {
        self.0
            .run_mobile_plugin_async(command, payload)
            .await
            .map_err(crate::Error::from)
    }

    /// Starts a new recording in the foreground service. Idempotent while recording.
    pub async fn start_recording(&self) -> Result<StartResult> {
        self.invoke("startRecording", serde_json::json!({})).await
    }

    /// Pauses the ongoing recording. Idempotent.
    pub async fn pause_recording(&self) -> Result<()> {
        let _: serde_json::Value = self.invoke("pauseRecording", serde_json::json!({})).await?;
        Ok(())
    }

    /// Resumes a paused recording. Idempotent.
    pub async fn resume_recording(&self) -> Result<()> {
        let _: serde_json::Value = self.invoke("resumeRecording", serde_json::json!({})).await?;
        Ok(())
    }

    /// Stops the recording and returns the finished file.
    pub async fn stop_recording(&self) -> Result<StopResult> {
        self.invoke("stopRecording", serde_json::json!({})).await
    }

    /// Returns the current recording status.
    pub async fn recording_status(&self) -> Result<RecordingStatus> {
        self.invoke("getStatus", serde_json::json!({})).await
    }

    /// Live input level for the recording meter (T5, S2e).
    pub async fn recording_level(&self) -> Result<RecordingLevel> {
        self.invoke("getRecordingLevel", serde_json::json!({})).await
    }

    /// Lists the finished recordings on disk, newest first.
    pub async fn list_recordings(&self) -> Result<Vec<RecordingInfo>> {
        let list: RecordingList = self.invoke("listRecordings", serde_json::json!({})).await?;
        Ok(list.recordings)
    }

    /// Reports the interrupted recordings recovered on app start.
    pub async fn recovery_report(&self) -> Result<RecoveryReport> {
        self.invoke("recoveryReport", serde_json::json!({})).await
    }

    /// Continues an interrupted recording, appending to the same file.
    pub async fn resume_interrupted(&self, path: &str) -> Result<StartResult> {
        self.invoke(
            "resumeInterrupted",
            serde_json::json!({ "path": path }),
        )
        .await
    }

    /// Captures one still with the in-app CameraX activity (max back-camera resolution).
    pub async fn capture_camerax(&self) -> Result<StartResult> {
        self.invoke("captureCamerax", serde_json::json!({})).await
    }

    /// Captures one still with the system camera into `filesDir/photos/`.
    pub async fn capture_system_camera(&self) -> Result<StartResult> {
        self.invoke("captureSystemCamera", serde_json::json!({})).await
    }

    /// Scans one page with the ML Kit document scanner (JPEG output).
    pub async fn capture_mlkit_scanner(&self) -> Result<StartResult> {
        self.invoke("captureMlkitScanner", serde_json::json!({})).await
    }

    /// Inspects a photo inside `filesDir/photos/` without decoding it fully.
    pub async fn inspect_photo(&self, path: &str) -> Result<PhotoInspection> {
        self.invoke("inspectPhoto", serde_json::json!({ "path": path }))
            .await
    }

    /// Multi-page CameraX session (T3): captures pages in a row until «Listo».
    pub async fn capture_document_session(&self) -> Result<DocumentSession> {
        self.invoke("captureDocumentSession", serde_json::json!({})).await
    }

    /// One CameraX still for a Foto item (T4).
    pub async fn capture_photo(&self) -> Result<StartResult> {
        self.invoke("capturePhoto", serde_json::json!({})).await
    }

    /// Small JPEG thumbnail of a stored photo, written to the cache dir.
    pub async fn thumbnail_photo(
        &self,
        path: &str,
        max_dimension: Option<u32>,
    ) -> Result<ThumbnailInfo> {
        self.invoke(
            "thumbnailPhoto",
            serde_json::json!({ "path": path, "maxDimension": max_dimension }),
        )
        .await
    }

    /// Native page editor: crop, straighten and rotate into a new JPEG.
    #[allow(clippy::too_many_arguments)]
    pub async fn edit_photo(
        &self,
        src_path: &str,
        rotation_degrees: Option<i32>,
        straighten_degrees: Option<f64>,
        crop: Option<EditCrop>,
        quad: Option<EditQuad>,
        quality: Option<u8>,
    ) -> Result<EditedPhoto> {
        self.invoke(
            "editPhoto",
            serde_json::json!({
                "srcPath": src_path,
                "rotationDegrees": rotation_degrees,
                "straightenDegrees": straighten_degrees,
                "crop": crop,
                "quad": quad,
                "quality": quality,
            }),
        )
        .await
    }

    /// Lists the photos saved by the phase-0 comparison.
    pub async fn list_photos(&self) -> Result<Vec<PhotoInfo>> {
        let list: PhotoList = self.invoke("listPhotos", serde_json::json!({})).await?;
        Ok(list.photos)
    }

    /// Deletes one photo inside `filesDir/photos/`.
    pub async fn delete_photo(&self, path: &str) -> Result<()> {
        let _: serde_json::Value = self
            .invoke("deletePhoto", serde_json::json!({ "path": path }))
            .await?;
        Ok(())
    }

    /// Generates the Zip64 test payload (S8e). `None` keeps the native
    /// default (4608 MB, i.e. more than 4 GiB).
    pub async fn make_test_payload(&self, total_mb: Option<u64>) -> Result<TestPayloadReport> {
        self.invoke(
            "makeTestPayload",
            serde_json::json!({ "totalMb": total_mb }),
        )
        .await
    }

    /// Builds the test zip in STORED mode with `manifest-sha256.txt` (S8e).
    pub async fn build_test_zip(&self) -> Result<TestZipReport> {
        self.invoke("buildTestZip", serde_json::json!({})).await
    }

    /// Opens the Android share sheet for the test zip (S8f).
    pub async fn share_test_zip(&self) -> Result<()> {
        let _: serde_json::Value = self.invoke("shareTestZip", serde_json::json!({})).await?;
        Ok(())
    }

    /// Saves the test zip through the Storage Access Framework (S8f).
    pub async fn save_test_zip(&self) -> Result<TestSaveReport> {
        self.invoke("saveTestZip", serde_json::json!({})).await
    }

    /// Deletes the Zip64 test data.
    pub async fn delete_test_data(&self) -> Result<TestDeleteReport> {
        self.invoke("deleteTestData", serde_json::json!({})).await
    }

    /// Shares a T6 export package from `cache/export/` (FileProvider).
    pub async fn share_export(&self, file_name: &str) -> Result<()> {
        let _: serde_json::Value = self
            .invoke("shareExport", serde_json::json!({ "fileName": file_name }))
            .await?;
        Ok(())
    }

    /// Saves a T6 export package through SAF (`ACTION_CREATE_DOCUMENT`).
    pub async fn save_export(&self, file_name: &str) -> Result<TestSaveReport> {
        self.invoke("saveExport", serde_json::json!({ "fileName": file_name }))
            .await
    }
}
