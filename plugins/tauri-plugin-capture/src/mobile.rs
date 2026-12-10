use serde::de::DeserializeOwned;
use tauri::{AppHandle, Runtime, plugin::PluginApi};

use crate::{
    AutoCorrectResult, CaptureExt, CurvatureScore, CurrentLocation, DeleteReport, DocumentSession, DownloadOutcome,
    EditCrop, EditFilter, EditQuad, EditedPhoto, InputDevice, InputDeviceList, InstallFilesOutcome,
    LocationPermission,
    ModelEntry, ModelsUsage, RecognizeTextResult, RecoveryReport, RecordingInfo, RecordingLevel, RecordingList,
    RecordingStatus, Result, StartResult, StopResult, SuggestCornersResult, TestSaveReport,
    ThumbnailInfo, TranscriptionStart, TranscriptionStatus,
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
    /// T7 S5c: `input_device_id` selects an external mic; `None` keeps the
    /// built-in mic with no `setPreferredDevice` call.
    pub async fn start_recording(
        &self,
        lang: Option<String>,
        input_device_id: Option<String>,
    ) -> Result<StartResult> {
        self.invoke(
            "startRecording",
            serde_json::json!({ "lang": lang, "inputDeviceId": input_device_id }),
        )
        .await
    }

    /// T7 S5c recordable inputs, built-in first.
    pub async fn list_input_devices(&self) -> Result<Vec<InputDevice>> {
        let list: InputDeviceList = self
            .invoke("listInputDevices", serde_json::json!({}))
            .await?;
        Ok(list.inputs)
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
    /// T7 S5c: `input_device_id` selects the mic for the new segment.
    pub async fn resume_interrupted(
        &self,
        path: &str,
        input_device_id: Option<String>,
    ) -> Result<StartResult> {
        self.invoke(
            "resumeInterrupted",
            serde_json::json!({ "path": path, "inputDeviceId": input_device_id }),
        )
        .await
    }

    /// Multi-page CameraX session (T3): captures pages in a row until «Listo».
    /// R11 S11: `lang` drives the camera button labels (None = device locale).
    /// I8 (c): `batch_name` (None = no destination) names the batch for
    /// the native top bar («va a {lote}»).
    pub async fn capture_document_session(
        &self,
        gps_enabled: bool,
        lang: Option<String>,
        batch_name: Option<String>,
    ) -> Result<DocumentSession> {
        let mut payload = serde_json::json!({ "gpsEnabled": gps_enabled, "lang": lang });
        if let Some(batch) = batch_name { payload["batchName"] = serde_json::json!(batch); }
        self.invoke("captureDocumentSession", payload).await
    }

    /// One CameraX still for a Foto item (T4).
    /// R11 S11: `lang` drives the camera button labels (None = device locale).
    pub async fn capture_photo(
        &self,
        gps_enabled: bool,
        lang: Option<String>,
    ) -> Result<StartResult> {
        self.invoke(
            "capturePhoto",
            serde_json::json!({ "gpsEnabled": gps_enabled, "lang": lang }),
        )
        .await
    }

    /// R11 S11 photo burst: every shutter press saves one photo;
    /// «Listo» returns every shot (same shape as a document session).
    /// `lang` drives the camera button labels (None = device locale).
    /// I8 (c): `batch_name` (None = no destination) names the batch for
    /// the native top bar («va a {lote}»).
    pub async fn capture_photos(
        &self,
        gps_enabled: bool,
        lang: Option<String>,
        batch_name: Option<String>,
    ) -> Result<DocumentSession> {
        let mut payload = serde_json::json!({ "gpsEnabled": gps_enabled, "lang": lang });
        if let Some(batch) = batch_name { payload["batchName"] = serde_json::json!(batch); }
        self.invoke("capturePhotos", payload).await
    }

    /// Precise-location runtime permission for the Settings GPS switch.
    /// I8 (a): `lang` (`es`/`en`, None = device locale) drives the
    /// native confirm dialog.
    pub async fn request_location_permission(&self, enable: Option<bool>, lang: Option<String>) -> Result<LocationPermission> {
        let mut payload = serde_json::json!({});
        if let Some(on) = enable { payload["enable"] = serde_json::json!(on); }
        if let Some(l) = lang { payload["lang"] = serde_json::json!(l); }
        self.invoke("requestLocationPermission", payload).await
    }

    /// R6 S6 current GPS fix for interview defaults (nulls when GPS is
    /// off or nothing qualifies).
    pub async fn current_location(&self) -> Result<CurrentLocation> {
        self.invoke("currentLocation", serde_json::json!({})).await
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
    /// T8 S6a: `filter` (None = `original`) transforms only the edited output.
    #[allow(clippy::too_many_arguments)]
    pub async fn edit_photo(
        &self,
        src_path: &str,
        rotation_degrees: Option<i32>,
        straighten_degrees: Option<f64>,
        crop: Option<EditCrop>,
        quad: Option<EditQuad>,
        quality: Option<u8>,
        gps_enabled: bool,
        filter: Option<EditFilter>,
        dewarp: Option<bool>,
        ml_mode: Option<String>,
        dewarp_best_effort: Option<bool>,
    ) -> Result<EditedPhoto> {
        // `filter`/`dewarp`/`mlMode`/`dewarpBestEffort` travel only when
        // set (a missing key keeps the legacy native default).
        let payload = crate::models::edit_photo_payload(crate::models::EditPhotoArgs {
            src_path,
            rotation_degrees,
            straighten_degrees,
            crop,
            quad,
            quality,
            gps_enabled,
            filter,
            dewarp,
            ml_mode,
            dewarp_best_effort,
        })?;
        self.invoke("editPhoto", payload).await
    }

    /// T12 B S5: curvature evaluation for the suggestion chip.
    pub async fn evaluate_curvature(
        &self,
        path: &str,
        rotation_degrees: Option<i32>,
        straighten_degrees: Option<f64>,
        crop: Option<EditCrop>,
        quad: Option<EditQuad>,
    ) -> Result<CurvatureScore> {
        self.invoke(
            "evaluateCurvature",
            serde_json::json!({ "path": path, "rotationDegrees": rotation_degrees, "straightenDegrees": straighten_degrees, "crop": crop, "quad": quad }),
        )
        .await
    }

    /// Shares a T6 export package from `cache/export/` (FileProvider).
    pub async fn share_export(&self, file_name: &str) -> Result<()> {
        let _: serde_json::Value = self
            .invoke("shareExport", serde_json::json!({ "fileName": file_name }))
            .await?;
        Ok(())
    }

    /// Automatic corner suggestion (T10 S6c): preloaded handles plus
    /// confidence, or a null quad below the floor. Never auto-applies.
    pub async fn suggest_corners(&self, path: &str) -> Result<SuggestCornersResult> {
        self.invoke(
            "suggestCorners",
            serde_json::json!({ "path": path }),
        )
        .await
    }

    /// T40 S6/S7: on-demand text recognition over one absolute image
    /// path (the same file the editor reads). No mode gate (D1).
    ///
    /// T50 S4/S6: the optional `model` picks the weights (`"ocr"`
    /// default | `"ocr-fast"`); `None` omits the key so old natives
    /// keep the legacy default.
    pub async fn recognize_text(&self, path: &str, model: Option<String>) -> Result<RecognizeTextResult> {
        self.invoke(
            "recognizeText",
            crate::models::recognize_text_payload(path, model),
        )
        .await
    }

    /// S9d automatic capture correction: native-computed edit params
    /// (high-confidence quad, straightening, margin crop). `job_key`
    /// lets the UI cancel the job when its page/item is deleted.
    /// T6 S7 phase-1c: `ml_mode`/`ml_doc_orientation` travel from
    /// Settings like `gps_enabled` does; the native side gates the
    /// neural orientation on them (classic default when missing).
    /// T5/T6 S5-S6: `ml_page_corners` travels the same way for the
    /// optional corner model (Smart/Advanced P4 hull agreement).
    /// D6 step 3: `ml_crop_level` (1..5, 3 when missing) travels the
    /// same way for the «Recorte automático» slider.
    pub async fn auto_correct(
        &self,
        path: &str,
        job_key: Option<String>,
        ml_mode: Option<String>,
        ml_doc_orientation: Option<bool>,
        ml_page_corners: Option<bool>,
        ml_crop_level: Option<i32>,
        ml_flatten_auto: Option<bool>,
    ) -> Result<AutoCorrectResult> {
        self.invoke(
            "autoCorrect",
            crate::models::auto_correct_payload(
                path,
                job_key,
                ml_mode,
                ml_doc_orientation,
                ml_page_corners,
                ml_crop_level,
                ml_flatten_auto,
            ),
        )
        .await
    }

    /// T6 S7 phase-1c catalog entries with on-disk status and progress.
    pub async fn list_models(&self) -> Result<Vec<ModelEntry>> {
        let list: crate::ModelList = self.invoke("listModels", serde_json::json!({})).await?;
        Ok(list.models)
    }

    /// T6 S7 phase-1c: starts (or resumes) one model download off the
    /// main thread; resolves when it settles (progress pollable via
    /// `list_models`).
    pub async fn download_model(&self, id: &str) -> Result<DownloadOutcome> {
        self.invoke("downloadModel", serde_json::json!({ "id": id }))
            .await
    }

    /// T6 S7 phase-1c: cancels a running `download_model` job.
    pub async fn cancel_model_download(&self, id: &str) -> Result<()> {
        let _: serde_json::Value = self
            .invoke("cancelModelDownload", serde_json::json!({ "id": id }))
            .await?;
        Ok(())
    }

    /// T6 S7 phase-1c: deletes every installed file of one model.
    pub async fn delete_model(&self, id: &str) -> Result<DeleteReport> {
        self.invoke("deleteModel", serde_json::json!({ "id": id }))
            .await
    }

    /// T6 S7 phase-1c: installs one model from a user-picked file
    /// through SAF (`ACTION_OPEN_DOCUMENT`); the stream must match the
    /// catalog sha256 exactly.
    pub async fn install_model_from_file(&self, id: &str) -> Result<DownloadOutcome> {
        self.invoke("installModelFromFile", serde_json::json!({ "id": id }))
            .await
    }

    /// T53 S4/S7: installs a multi-file model from user-picked files
    /// (`ACTION_OPEN_DOCUMENT` with multi selection); the receipt
    /// carries the now installed, still missing and skipped names.
    pub async fn install_model_files_from_picker(&self, id: &str) -> Result<InstallFilesOutcome> {
        self.invoke("installModelFilesFromPicker", serde_json::json!({ "id": id }))
            .await
    }

    /// T6 S7 phase-1c: total bytes under the model store.
    pub async fn models_usage(&self) -> Result<ModelsUsage> {
        self.invoke("modelsUsage", serde_json::json!({})).await
    }

    /// S9d drops a pending/running `auto_correct` job (best-effort).
    pub async fn cancel_auto_correct(&self, job_key: &str) -> Result<()> {
        let _: serde_json::Value = self
            .invoke("cancelAutoCorrect", serde_json::json!({ "jobKey": job_key }))
            .await?;
        Ok(())
    }

    /// Saves a T6 export package through SAF (`ACTION_CREATE_DOCUMENT`).
    pub async fn save_export(&self, file_name: &str) -> Result<TestSaveReport> {
        self.invoke("saveExport", serde_json::json!({ "fileName": file_name }))
            .await
    }

    /// T33 S7: opens an https URL in the system browser (https-only,
    /// rejected natively otherwise).
    pub async fn open_url(&self, url: &str) -> Result<()> {
        let _: serde_json::Value = self
            .invoke("openUrl", serde_json::json!({ "url": url }))
            .await?;
        Ok(())
    }

    /// I8 (b): opens the app's page in the system settings
    /// (`ACTION_APPLICATION_DETAILS_SETTINGS`).
    pub async fn open_app_settings(&self) -> Result<()> {
        let _: serde_json::Value = self
            .invoke("openAppSettings", serde_json::json!({}))
            .await?;
        Ok(())
    }

    /// T5 S6: starts one on-device interview transcription (rejects
    /// while busy; rejects `models_missing:<ids>` when installs are
    /// missing). `diarize` separates speakers.
    pub async fn transcribe_interview(
        &self,
        item_id: &str,
        audio_path: &str,
        diarize: bool,
    ) -> Result<TranscriptionStart> {
        self.invoke(
            "transcribeInterview",
            serde_json::json!({ "itemId": item_id, "audioPath": audio_path, "diarize": diarize }),
        )
        .await
    }

    /// T5 S6: transcription state/progress/phase/result-or-error.
    pub async fn transcription_status(&self, item_id: Option<&str>) -> Result<TranscriptionStatus> {
        self.invoke("transcriptionStatus", serde_json::json!({ "itemId": item_id }))
            .await
    }

    /// T5 S6: cancels the running transcription (best-effort).
    pub async fn cancel_transcription(&self) -> Result<()> {
        let _: serde_json::Value = self.invoke("cancelTranscription", serde_json::json!({})).await?;
        Ok(())
    }
}
