const COMMANDS: &[&str] = &[
    "capture_document_session",
    "capture_photo",
    "thumbnail_photo",
    "edit_photo",
    "start_recording",
    "pause_recording",
    "resume_recording",
    "stop_recording",
    "recording_status",
    "recording_level",
    "list_recordings",
    "recovery_report",
    "resume_interrupted",
    "capture_camerax",
    "capture_system_camera",
    "capture_mlkit_scanner",
    "inspect_photo",
    "list_photos",
    "delete_photo",
    "make_test_payload",
    "build_test_zip",
    "share_test_zip",
    "save_test_zip",
    "delete_test_data",
    "share_export",
    "save_export",
];

fn main() {
    tauri_plugin::Builder::new(COMMANDS)
        .android_path("android")
        .try_build()
        .expect("failed to build tauri-plugin-capture");
}
