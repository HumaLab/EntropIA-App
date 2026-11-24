const COMMANDS: &[&str] = &[
    "start_recording",
    "pause_recording",
    "resume_recording",
    "stop_recording",
    "recording_status",
    "list_recordings",
    "recovery_report",
    "resume_interrupted",
    "capture_camerax",
    "capture_system_camera",
    "capture_mlkit_scanner",
    "inspect_photo",
    "list_photos",
    "delete_photo",
];

fn main() {
    tauri_plugin::Builder::new(COMMANDS)
        .android_path("android")
        .try_build()
        .expect("failed to build tauri-plugin-capture");
}
