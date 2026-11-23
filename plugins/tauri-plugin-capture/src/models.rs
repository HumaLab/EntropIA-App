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

/// Result of starting a recording: the file being written.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartResult {
    pub path: String,
}

/// Result of stopping a recording.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StopResult {
    pub path: String,
    pub elapsed_ms: u64,
    pub size_bytes: u64,
}

/// One finished recording on disk.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordingInfo {
    pub name: String,
    pub size_bytes: u64,
    pub modified_ms: i64,
}

/// Response envelope for the recording list.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordingList {
    pub recordings: Vec<RecordingInfo>,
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
    fn error_state_without_message_deserializes() {
        let status: RecordingStatus =
            serde_json::from_str(r#"{"state":"error","elapsedMs":0,"sizeBytes":0}"#).unwrap();
        assert_eq!(status.state, RecordingState::Error);
        assert_eq!(status.error, None);
    }
}
