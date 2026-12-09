use tauri::Manager;

pub mod export;
pub mod store;

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_capture::init())
        .setup(|app| {
            let app_data = app
                .path()
                .app_data_dir()
                .map_err(|e| e.to_string())
                .expect("app data dir");
            let files_dir = app_data.join("files");
            std::fs::create_dir_all(&files_dir)
                .map_err(|e| e.to_string())
                .expect("files dir");
            let db_path = app_data.join("entropia.db");
            let store = store::Store::open(&db_path, &files_dir).expect("open store");
            if let Ok(cache_dir) = app.path().app_cache_dir() {
                store.set_cache_dir(&cache_dir);
            }
            app.manage(store);
            Ok(())
        })
        // R7c R3-005: the `store_*`/`export_*` app commands need NO
        // capability entries. Tauri enforces the ACL only on `plugin:*`
        // commands (or when the app ships its own permission manifest —
        // this app has no `src-tauri/permissions/` dir, so `has_app_acl`
        // is false and local app commands are always allowed). This is
        // why `capabilities/default.json` lists only `core:default` and
        // `capture:default` while every `store_*` command works. Plugin
        // commands are different: each one needs its `allow-*` entry in
        // the plugin's `permissions/default.toml` (missing it silently
        // denies at runtime — that is how `current_location` shipped
        // without working in R6).
        .invoke_handler(tauri::generate_handler![
            store::commands::store_create_batch,
            store::commands::store_rename_batch,
            store::commands::store_list_batches,
            store::commands::store_delete_batch,
            store::commands::store_create_item,
            store::commands::store_get_item,
            store::commands::store_list_items,
            store::commands::store_update_ficha,
            store::commands::store_delete_item,
            store::commands::store_move_item,
            store::commands::store_add_page,
            store::commands::store_add_edited,
            store::commands::store_reorder_pages,
            store::commands::store_delete_page,
            store::commands::store_set_edit_state,
            store::commands::store_get_edit_state,
            store::commands::store_clear_edit_state,
            store::commands::store_set_ocr_text,
            store::commands::store_get_ocr_text,
            store::commands::store_clear_ocr_text,
            store::commands::store_list_ocr_targets,
            store::commands::store_set_transcript,
            store::commands::store_get_transcript,
            store::commands::store_clear_transcript,
            store::commands::store_remove_page_edited,
            store::commands::store_remove_photo_edited,
            store::commands::store_register_file,
            store::commands::store_resolve_file,
            store::commands::store_repair_interview_audio,
            store::commands::store_set_consent,
            store::commands::store_add_marker,
            store::commands::store_list_markers,
            store::commands::store_get_setting,
            store::commands::store_set_setting,
            store::commands::store_record_export,
            store::commands::store_get_export,
            store::commands::store_confirm_receipt,
            store::commands::store_unconfirm_receipt,
            store::commands::store_bulk_delete_candidates,
            store::commands::store_list_exports,
            store::commands::store_bulk_delete,
            store::commands::store_delete_export,
            store::commands::store_set_consent_formula,
            export::commands::export_plan,
            export::commands::export_build,
            export::commands::export_pc_build,
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
