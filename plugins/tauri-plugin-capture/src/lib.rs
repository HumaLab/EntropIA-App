//! Field capture for EntropIA App: long interview recording and camera
//! comparison (phase 0) on Android.
//!
//! On Android the recording commands forward to the Kotlin foreground service
//! (`RecordingService`, AAC-LC in ADTS) and the photo commands forward to the
//! Kotlin camera helpers (`CameraX`, system camera, ML Kit document scanner).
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
    DocumentSession, EditCrop, EditPoint, EditQuad, EditedPhoto, PhotoInfo, PhotoInspection,
    PhotoList, RecoveryEntry, RecoveryReport, RecordingInfo, RecordingLevel, RecordingList,
    RecordingState, RecordingStatus, StartResult, StopResult, TestDeleteReport, TestPayloadReport,
    TestSaveReport, TestZipReport, ThumbnailInfo,
};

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

/// Initializes the plugin.
pub fn init<R: Runtime>() -> TauriPlugin<R> {
    PluginBuilder::new("capture")
        .invoke_handler(tauri::generate_handler![
            commands::capture_document_session,
            commands::capture_photo,
            commands::thumbnail_photo,
            commands::edit_photo,
            commands::start_recording,
            commands::pause_recording,
            commands::resume_recording,
            commands::stop_recording,
            commands::recording_level,
            commands::recording_status,
            commands::list_recordings,
            commands::recovery_report,
            commands::resume_interrupted,
            commands::capture_camerax,
            commands::capture_system_camera,
            commands::capture_mlkit_scanner,
            commands::inspect_photo,
            commands::list_photos,
            commands::delete_photo,
            commands::make_test_payload,
            commands::build_test_zip,
            commands::share_test_zip,
            commands::save_test_zip,
            commands::delete_test_data,
            commands::share_export,
            commands::save_export,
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
