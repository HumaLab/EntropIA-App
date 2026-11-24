const COMMANDS: &[&str] = &[
    "start_recording",
    "pause_recording",
    "resume_recording",
    "stop_recording",
    "recording_status",
    "list_recordings",
    "recovery_report",
    "resume_interrupted",
];

fn main() {
    tauri_plugin::Builder::new(COMMANDS)
        .android_path("android")
        .try_build()
        .expect("failed to build tauri-plugin-capture");
}
