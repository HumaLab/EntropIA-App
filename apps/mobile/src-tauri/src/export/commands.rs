//! Tauri commands for T6 export: plan summary + package build.

use tauri::{AppHandle, Emitter, Manager, State};

use crate::export::{build_package, build_plan, BuiltPackage};
use crate::store::Store;

fn store(app: &AppHandle<tauri::Wry>) -> Result<State<'_, Store>, String> {
    app.try_state::<Store>()
        .ok_or_else(|| "store is not initialized".to_string())
}

fn cache_dir(app: &AppHandle<tauri::Wry>) -> Result<std::path::PathBuf, String> {
    app.path()
        .app_cache_dir()
        .map_err(|e| format!("no se pudo abrir la caché: {e}"))
}

fn ensure_cache(store: &Store, dir: &std::path::Path) {
    store.set_cache_dir(dir);
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportDone {
    pub export_id: String,
    pub zip_rel_path: String,
    pub fingerprint: String,
    pub expected_receipt: String,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PcExportDone {
    pub zip_rel_path: String,
    pub size_bytes: u64,
}

#[tauri::command(rename_all = "snake_case")]
pub fn export_pc_build(
    app: AppHandle<tauri::Wry>,
    batch_id: String,
    lang: Option<String>,
) -> Result<PcExportDone, String> {
    let cache = cache_dir(&app)?;
    {
        let st = store(&app)?;
        ensure_cache(&st, &cache);
    }
    let _ = app.emit("export-progress", serde_json::json!({ "current": 0, "total": 1 }));
    let built = {
        let st = store(&app)?;
        let lang = lang.unwrap_or_else(|| "es".to_string());
        crate::export::pc::build_pc_package(&st, &batch_id, &cache, None, &lang)?
    };
    let _ = app.emit("export-progress", serde_json::json!({ "current": 1, "total": 1 }));
    Ok(PcExportDone {
        zip_rel_path: built.zip_rel,
        size_bytes: built.size_bytes,
    })
}

#[tauri::command(rename_all = "snake_case")]
pub fn export_plan(
    app: AppHandle<tauri::Wry>,
    batch_id: String,
) -> Result<crate::export::ExportPlan, String> {
    let cache = cache_dir(&app)?;
    let st = store(&app)?;
    ensure_cache(&st, &cache);
    let free = fs2::available_space(&cache).unwrap_or(0);
    build_plan(&st, &batch_id, free)
}

#[tauri::command(rename_all = "snake_case")]
pub fn export_build(
    app: AppHandle<tauri::Wry>,
    batch_id: String,
) -> Result<ExportDone, String> {
    let cache = cache_dir(&app)?;
    {
        let st = store(&app)?;
        ensure_cache(&st, &cache);
    }
    let _ = app.emit("export-progress", serde_json::json!({ "current": 0, "total": 1 }));
    let built: BuiltPackage = {
        let st = store(&app)?;
        build_package(&st, &batch_id, &cache, None)?
    };
    let _ = app.emit("export-progress", serde_json::json!({ "current": 1, "total": 1 }));

    // Record with the live revisions (T1 `record_export` snapshots them).
    // The zip lives in cache/export; the store was told the cache dir above
    // so the existence check and space accounting find it.
    let ids: Vec<String> = {
        let st = store(&app)?;
        let plan = build_plan(&st, &batch_id, u64::MAX)?;
        plan.to_export.iter().map(|i| i.id.clone()).collect()
    };
    let st = store(&app)?;
    let record = st.record_export(&built.zip_rel, &built.fingerprint, ids)?;
    Ok(ExportDone {
        export_id: record.id,
        zip_rel_path: built.zip_rel,
        fingerprint: built.fingerprint,
        expected_receipt: built.expected_receipt,
        size_bytes: built.size_bytes,
    })
}
