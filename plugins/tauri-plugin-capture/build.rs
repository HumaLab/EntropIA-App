const COMMANDS: &[&str] = &[
    "capture_document_session",
    "capture_photo",
    "capture_photos",
    "current_location",
    "request_location_permission",
    "thumbnail_photo",
    "edit_photo",
    "suggest_corners",
    "auto_correct",
    "cancel_auto_correct",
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
    "share_export",
    "save_export",
];

fn main() {
    tauri_plugin::Builder::new(COMMANDS)
        .android_path("android")
        .try_build()
        .expect("failed to build tauri-plugin-capture");
}
