const COMMANDS: &[&str] = &[
    "capture_document_session",
    "capture_photo",
    "capture_photos",
    "current_location",
    "request_location_permission",
    "thumbnail_photo",
    "edit_photo",
    "evaluate_curvature",
    "recognize_text",
    "suggest_corners",
    "auto_correct",
    "cancel_auto_correct",
    "list_models",
    "download_model",
    "cancel_model_download",
    "delete_model",
    "install_model_from_file",
    "install_model_files_from_picker",
    "models_usage",
    "list_input_devices",
    "start_recording",
    "pause_recording",
    "resume_recording",
    "stop_recording",
    "recording_status",
    "recording_level",
    "list_recordings",
    "recovery_report",
    "resume_interrupted",
    "transcribe_interview",
    "transcription_status",
    "cancel_transcription",
    "share_export",
    "save_export",
    "open_url",
    "open_app_settings",
];

fn main() {
    tauri_plugin::Builder::new(COMMANDS)
        .android_path("android")
        .try_build()
        .expect("failed to build tauri-plugin-capture");
}
