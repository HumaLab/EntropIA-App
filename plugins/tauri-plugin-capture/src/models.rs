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
    pub elapsed_ms: u64,
    pub size_bytes: u64,
    /// Human-readable failure reason, present only when `state` is `Error`.
    #[serde(default)]
    pub error: Option<String>,
}

/// Multi-page CameraX session (T3): every path captured before «Listo».
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DocumentSession {
    pub paths: Vec<String>,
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

/// Result of the native page editor (T3/T4): a new JPEG file.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EditedPhoto {
    pub path: String,
    pub width: u32,
    pub height: u32,
    pub bytes: u64,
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

/// One photo saved by the phase-0 camera comparison (S8d).
///
/// `method` is the filename prefix (`camerax`, `system` or `mlkit`).
/// `format` is sniffed from the first bytes: `"jpeg"`, `"heic"` or `"other"`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PhotoInfo {
    pub name: String,
    pub path: String,
    pub method: String,
    pub size_bytes: u64,
    pub format: String,
    pub mime: String,
    pub width: u32,
    pub height: u32,
    pub megapixels: f64,
    pub has_gps: bool,
    pub modified_ms: i64,
}

/// Response envelope for the photo list.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PhotoList {
    pub photos: Vec<PhotoInfo>,
}

/// Full inspection of a single photo file.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PhotoInspection {
    pub path: String,
    pub size_bytes: u64,
    pub format: String,
    pub mime: String,
    pub width: u32,
    pub height: u32,
    pub megapixels: f64,
    pub has_gps: bool,
}

/// Result of starting a recording: the file being written.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartResult {
    pub path: String,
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

/// Report for the phase-0 Zip64 test payload (S8e): N files of 512 MiB of
/// deterministic pseudo-random bytes under `filesDir/zip-test/payload/`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TestPayloadReport {
    pub files_count: u32,
    pub total_bytes: u64,
    pub elapsed_ms: u64,
    pub free_before_bytes: u64,
    pub free_after_bytes: u64,
}

/// Report for the phase-0 Zip64 test zip (S8e): entries in STORED mode with
/// a `manifest-sha256.txt` entry, plus the peak Java heap sampled while
/// streaming so the phone test can show memory stayed flat.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TestZipReport {
    pub entries: u32,
    pub zip_bytes: u64,
    pub elapsed_ms: u64,
    pub peak_heap_bytes: u64,
    pub free_before_bytes: u64,
    pub free_after_bytes: u64,
    pub path: String,
}

/// Report for saving the test zip through the Storage Access Framework (S8f).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TestSaveReport {
    pub bytes_written: u64,
    pub elapsed_ms: u64,
}

/// Report for deleting the phase-0 zip test data.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TestDeleteReport {
    pub deleted_files: u32,
    pub freed_bytes: u64,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn status_round_trips_through_camel_case_json() {
        let status = RecordingStatus {
            state: RecordingState::Paused,
            path: Some("/data/data/com.entropia.app/files/recordings/x.aac".to_string()),
            elapsed_ms: 3_661_000,
            size_bytes: 58_720,
            error: None,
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
    fn error_state_without_message_deserializes() {
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"error","elapsedMs":0,"sizeBytes":0}"#).unwrap();
        assert_eq!(status.state, RecordingState::Error);
        assert_eq!(status.error, None);
    }

    #[test]
    fn photo_inspection_round_trips_through_camel_case_json() {
        let inspection = PhotoInspection {
            path: "/data/data/com.entropia.app/files/photos/camerax-20261124-120000-abcd.jpg"
                .to_string(),
            size_bytes: 4_210_331,
            format: "jpeg".to_string(),
            mime: "image/jpeg".to_string(),
            width: 4000,
            height: 3000,
            megapixels: 12.0,
            has_gps: false,
        };
        let value = serde_json::to_value(&inspection).unwrap();
        assert_eq!(value["sizeBytes"], 4_210_331);
        assert_eq!(value["format"], "jpeg");
        assert_eq!(value["hasGps"], false);
        let back: PhotoInspection = serde_json::from_value(value).unwrap();
        assert_eq!(back.path, inspection.path);
        assert_eq!(back.width, 4000);
        assert_eq!(back.megapixels, 12.0);
    }

    #[test]
    fn photo_info_round_trips_with_method_and_gps() {
        let info = PhotoInfo {
            name: "system-20261124-120000-abcd.jpg".to_string(),
            path: "/data/data/com.entropia.app/files/photos/system-20261124-120000-abcd.jpg"
                .to_string(),
            method: "system".to_string(),
            size_bytes: 1024,
            format: "heic".to_string(),
            mime: "image/heic".to_string(),
            width: 0,
            height: 0,
            megapixels: 0.0,
            has_gps: true,
            modified_ms: 1_700_000_000_000,
        };
        let value = serde_json::to_value(&info).unwrap();
        assert_eq!(value["method"], "system");
        assert_eq!(value["modifiedMs"], 1_700_000_000_000i64);
        let back: PhotoInfo = serde_json::from_value(value).unwrap();
        assert_eq!(back.name, info.name);
        assert!(back.has_gps);
    }

    #[test]
    fn test_payload_report_round_trips_through_camel_case_json() {
        let report = TestPayloadReport {
            files_count: 9,
            total_bytes: 4_831_838_208,
            elapsed_ms: 120_000,
            free_before_bytes: 22_548_578_304,
            free_after_bytes: 17_716_740_096,
        };
        let value = serde_json::to_value(&report).unwrap();
        assert_eq!(value["filesCount"], 9);
        assert_eq!(value["totalBytes"], 4_831_838_208u64);
        assert_eq!(value["freeAfterBytes"], 17_716_740_096u64);
        let back: TestPayloadReport = serde_json::from_value(value).unwrap();
        assert_eq!(back.files_count, 9);
        assert_eq!(back.total_bytes, report.total_bytes);
    }

    #[test]
    fn test_zip_report_round_trips_through_camel_case_json() {
        let report = TestZipReport {
            entries: 9,
            zip_bytes: 4_831_966_000,
            elapsed_ms: 300_000,
            peak_heap_bytes: 33_554_432,
            free_before_bytes: 17_716_740_096,
            free_after_bytes: 12_884_773_696,
            path: "/data/user/0/com.entropia.app/cache/export/zip-test.zip".to_string(),
        };
        let value = serde_json::to_value(&report).unwrap();
        assert_eq!(value["entries"], 9);
        assert_eq!(value["peakHeapBytes"], 33_554_432u64);
        let back: TestZipReport = serde_json::from_value(value).unwrap();
        assert_eq!(back.entries, 9);
        assert_eq!(back.path, report.path);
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
    fn test_delete_report_round_trips_through_camel_case_json() {
        let report = TestDeleteReport {
            deleted_files: 10,
            freed_bytes: 9_663_804_208,
        };
        let value = serde_json::to_value(&report).unwrap();
        assert_eq!(value["deletedFiles"], 10);
        assert_eq!(value["freedBytes"], 9_663_804_208u64);
        let back: TestDeleteReport = serde_json::from_value(value).unwrap();
        assert_eq!(back.deleted_files, 10);
    }
}
