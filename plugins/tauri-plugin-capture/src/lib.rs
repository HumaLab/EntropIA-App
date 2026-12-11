//! Field capture for EntropIA App: long interview recording and document /
//! photo capture on Android.
//!
//! On Android the recording commands forward to the Kotlin foreground service
//! (`RecordingService`, AAC-LC in ADTS) and the photo commands forward to the
//! Kotlin camera helpers (`CameraXCaptureActivity`, thumbnails, page editor).
//! On any other target they return an "unsupported on this platform" error
//! so the desktop build keeps compiling.

use tauri::{
    Manager, Runtime,
    plugin::{Builder as PluginBuilder, TauriPlugin},
};

mod commands;
#[cfg(not(target_os = "android"))]
mod desktop;
mod error;
#[cfg(target_os = "android")]
mod mobile;
mod models;

pub use error::{Error, Result};
pub use models::{
    AutoCorrectResult, CurvatureScore, CurrentLocation, DeleteReport, DocumentSession, DownloadOutcome, DownloadStatus,
    EditCrop, EditFilter, EditPoint, EditQuad, EditedPhoto, InputDevice, InputDeviceRef, InputDeviceType,
    LocationPermission, ModelEntry, ModelFileEntry, ModelStatus, ModelTier, ModelsUsage, RecognizeTextLine,
    RecognizeTextResult, RecoveryEntry, RecoveryReport, RecordingInfo, RecordingLevel, RecordingList,
    RecordingState, RecordingStatus, StartResult, StopResult, SuggestCornersResult, TestSaveReport,
    ThumbnailInfo, TranscriptionModel, TranscriptionResult, TranscriptionSegment, TranscriptionStart,
    TranscriptionStatus,
};

pub use models::{InstallFilesOutcome, InstallFilesStatus};

#[cfg(not(target_os = "android"))]
pub use desktop::Capture;
#[cfg(target_os = "android")]
pub use mobile::Capture;

/// Extensions to [`tauri::App`], [`tauri::AppHandle`], [`tauri::WebviewWindow`],
/// [`tauri::Webview`] and [`tauri::Window`] to access the capture APIs.
pub trait CaptureExt<R: Runtime> {
    /// Returns the [`Capture`] instance associated with this app/window.
    fn capture(&self) -> &Capture<R>;
}

impl<R: Runtime, T: Manager<R>> CaptureExt<R> for T {
    fn capture(&self) -> &Capture<R> {
        self.state::<Capture<R>>().inner()
    }
}

/// T7 S5c envelope for `listInputDevices` (`{inputs: [...]}`).
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InputDeviceList {
    #[serde(default)]
    pub inputs: Vec<InputDevice>,
}

/// T6 S7 phase-1c envelope for `listModels` (`{models: [...]}`).
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelList {
    #[serde(default)]
    pub models: Vec<ModelEntry>,
}

#[cfg(test)]
mod permission_sync_tests {
    /// B1: every command exposed in `generate_handler!` must be registered
    /// in `build.rs` COMMANDS and allowed in `permissions/default.toml`;
    /// otherwise Tauri denies it at runtime (this is how `current_location`
    /// shipped without working: the command existed, the permission did not).
    const LIB_RS: &str = include_str!("lib.rs");
    const BUILD_RS: &str = include_str!("../build.rs");
    const DEFAULT_TOML: &str = include_str!("../permissions/default.toml");

    fn handler_commands() -> Vec<String> {
        // Built at runtime so the literal never appears in this file: a
        // plain search would hit this test's own source first.
        let needle: String = ["generate", "_handler!["].concat();
        let from = LIB_RS.find(&needle).expect("handler block");
        let block = &LIB_RS[from..];
        let open = block.find('[').expect("handler [");
        let close = block[open..].find(']').expect("handler ]");
        block[open + 1..open + close]
            .split(',')
            .filter_map(|entry| entry.trim().strip_prefix("commands::"))
            .map(str::trim)
            .filter(|name| !name.is_empty())
            .map(str::to_string)
            .collect()
    }

    fn build_commands() -> Vec<String> {
        let from = BUILD_RS.find("const COMMANDS").expect("COMMANDS const");
        let block = &BUILD_RS[from..];
        let open = block.find("= &[").expect("COMMANDS &[");
        let close = block[open..].find("];").expect("COMMANDS ];");
        block[open + 4..open + close]
            .split(',')
            .map(|entry| entry.trim().trim_matches('"').trim().to_string())
            .filter(|name| !name.is_empty())
            .collect()
    }

    #[test]
    fn every_handler_command_is_registered_and_allowed() {
        let handler = handler_commands();
        assert!(!handler.is_empty(), "no commands parsed from generate_handler!");
        let registered = build_commands();
        for cmd in &handler {
            assert!(
                registered.contains(cmd),
                "command `{cmd}` is exposed in generate_handler! but missing from build.rs COMMANDS (Tauri denies it at runtime)"
            );
            let allow = format!("\"allow-{}\"", cmd.replace('_', "-"));
            assert!(
                DEFAULT_TOML.contains(&allow),
                "command `{cmd}` is missing {allow} in permissions/default.toml (Tauri denies it at runtime)"
            );
            let generated = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("permissions/autogenerated/commands")
                .join(format!("{cmd}.toml"));
            assert!(
                generated.is_file(),
                "missing regenerated permission file {}",
                generated.display()
            );
        }
    }

    #[test]
    fn every_registered_command_is_exposed() {
        // No dead registrations either: COMMANDS mirrors the handler.
        let handler = handler_commands();
        for cmd in build_commands() {
            assert!(
                handler.contains(&cmd),
                "build.rs COMMANDS lists `{cmd}` with no generate_handler! exposure"
            );
        }
    }
}

/// Initializes the plugin.
pub fn init<R: Runtime>() -> TauriPlugin<R> {
    PluginBuilder::new("capture")
        .invoke_handler(tauri::generate_handler![
            commands::capture_document_session,
            commands::capture_photo,
            commands::capture_photos,
            commands::current_location,
            commands::request_location_permission,
            commands::thumbnail_photo,
            commands::edit_photo,
            commands::evaluate_curvature,
            commands::recognize_text,
            commands::suggest_corners,
            commands::auto_correct,
            commands::cancel_auto_correct,
            commands::list_models,
            commands::download_model,
            commands::cancel_model_download,
            commands::delete_model,
            commands::install_model_from_file,
            commands::install_model_files_from_picker,
            commands::models_usage,
            commands::list_input_devices,
            commands::start_recording,
            commands::pause_recording,
            commands::resume_recording,
            commands::stop_recording,
            commands::recording_level,
            commands::recording_status,
            commands::list_recordings,
            commands::recovery_report,
            commands::resume_interrupted,
            commands::transcribe_interview,
            commands::transcription_status,
            commands::cancel_transcription,
            commands::share_export,
            commands::save_export,
            commands::open_url,
            commands::open_app_settings,
        ])
        .setup(|app, api| {
            #[cfg(target_os = "android")]
            let capture = mobile::init(app, api)?;
            #[cfg(not(target_os = "android"))]
            let capture = desktop::init(app, api)?;
            app.manage(capture);
            Ok(())
        })
        .build()
}

