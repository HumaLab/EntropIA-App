//! Tauri commands over [`crate::store::Store`]. Thin wrappers: every rule
//! lives in `logic.rs` so the behavior tests cover it without an app handle.

use tauri::{AppHandle, Manager, State};

use crate::store::logic::{ConsentUpdate, Store};
use crate::store::models::{
    Batch, BatchSummary, BulkCandidate, ConsentFormula, ConsentState, ExportListEntry, ExportRecord,
    FileRow, ItemDetail, ItemSummary, Marker, OcrTarget, OcrText, PageDetail, Transcript,
    TranscriptModel, TranscriptSegment,
};

fn store(app: &AppHandle<tauri::Wry>) -> Result<State<'_, Store>, String> {
    app.try_state::<Store>()
        .ok_or_else(|| "store is not initialized".to_string())
}

fn err(e: String) -> String {
    e
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_create_batch(app: AppHandle<tauri::Wry>, name: String) -> Result<Batch, String> {
    store(&app).map_err(err)?.create_batch(&name)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_rename_batch(
    app: AppHandle<tauri::Wry>,
    id: String,
    name: String,
) -> Result<Batch, String> {
    store(&app).map_err(err)?.rename_batch(&id, &name)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_list_batches(app: AppHandle<tauri::Wry>) -> Result<Vec<BatchSummary>, String> {
    store(&app).map_err(err)?.list_batches()
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_delete_batch(app: AppHandle<tauri::Wry>, id: String) -> Result<(), String> {
    store(&app).map_err(err)?.delete_batch(&id)
}

#[tauri::command(rename_all = "snake_case")]
#[allow(clippy::too_many_arguments)]
pub fn store_create_item(
    app: AppHandle<tauri::Wry>,
    batch_id: String,
    item_type: String,
    captured_at: String,
    metadata_json: String,
    participants_json: Option<String>,
    provisional_json: Option<String>,
) -> Result<ItemDetail, String> {
    store(&app).map_err(err)?.create_item(
        &batch_id,
        &item_type,
        &captured_at,
        &metadata_json,
        participants_json.as_deref(),
        provisional_json.as_deref(),
    )
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_get_item(app: AppHandle<tauri::Wry>, id: String) -> Result<ItemDetail, String> {
    store(&app).map_err(err)?.get_item(&id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_list_items(
    app: AppHandle<tauri::Wry>,
    batch_id: String,
) -> Result<Vec<ItemSummary>, String> {
    store(&app).map_err(err)?.list_items(&batch_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_update_ficha(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    metadata_json: Option<String>,
    participants_json: Option<String>,
    clear_provisional_json: Option<String>,
) -> Result<ItemDetail, String> {
    store(&app).map_err(err)?.update_ficha(
        &item_id,
        metadata_json.as_deref(),
        participants_json.as_deref(),
        clear_provisional_json.as_deref(),
    )
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_delete_item(app: AppHandle<tauri::Wry>, item_id: String) -> Result<(), String> {
    store(&app).map_err(err)?.delete_item(&item_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_move_item(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    target_batch_id: String,
) -> Result<ItemDetail, String> {
    store(&app)
        .map_err(err)?
        .move_item(&item_id, &target_batch_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_add_page(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    original_src_path: String,
) -> Result<PageDetail, String> {
    store(&app).map_err(err)?.add_page(&item_id, &original_src_path)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_add_edited(
    app: AppHandle<tauri::Wry>,
    page_id: String,
    edited_src_path: String,
    filter: Option<String>,
) -> Result<FileRow, String> {
    store(&app).map_err(err)?.add_edited(&page_id, &edited_src_path, filter)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_reorder_pages(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    ordered_page_ids: Vec<String>,
) -> Result<Vec<PageDetail>, String> {
    store(&app).map_err(err)?.reorder_pages(&item_id, ordered_page_ids)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_delete_page(app: AppHandle<tauri::Wry>, page_id: String) -> Result<(), String> {
    store(&app).map_err(err)?.delete_page(&page_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_set_edit_state(
    app: AppHandle<tauri::Wry>,
    target_id: String,
    edit_json: String,
) -> Result<(), String> {
    store(&app)
        .map_err(err)?
        .set_edit_state(&target_id, &edit_json)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_get_edit_state(
    app: AppHandle<tauri::Wry>,
    target_id: String,
) -> Result<Option<String>, String> {
    store(&app).map_err(err)?.get_edit_state(&target_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_clear_edit_state(
    app: AppHandle<tauri::Wry>,
    target_id: String,
) -> Result<(), String> {
    store(&app).map_err(err)?.clear_edit_state(&target_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_set_ocr_text(
    app: AppHandle<tauri::Wry>,
    target_id: String,
    text: String,
    model_id: String,
    model_version: String,
    model_sha256: String,
    keep_model_id: Option<String>,
) -> Result<bool, String> {
    store(&app).map_err(err)?.set_ocr_text(
        &target_id,
        &text,
        &model_id,
        &model_version,
        &model_sha256,
        keep_model_id.as_deref(),
    )
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_get_ocr_text(
    app: AppHandle<tauri::Wry>,
    target_id: String,
) -> Result<Option<OcrText>, String> {
    store(&app).map_err(err)?.get_ocr_text(&target_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_clear_ocr_text(
    app: AppHandle<tauri::Wry>,
    target_id: String,
) -> Result<(), String> {
    store(&app).map_err(err)?.clear_ocr_text(&target_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_list_ocr_targets(
    app: AppHandle<tauri::Wry>,
    batch_id: String,
) -> Result<Vec<OcrTarget>, String> {
    store(&app).map_err(err)?.list_ocr_targets(&batch_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_set_transcript(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    segments: Vec<TranscriptSegment>,
    models: Vec<TranscriptModel>,
    diarized: bool,
) -> Result<Transcript, String> {
    store(&app)
        .map_err(err)?
        .set_transcript(&item_id, segments, models, diarized)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_get_transcript(
    app: AppHandle<tauri::Wry>,
    item_id: String,
) -> Result<Option<Transcript>, String> {
    store(&app).map_err(err)?.get_transcript(&item_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_clear_transcript(
    app: AppHandle<tauri::Wry>,
    item_id: String,
) -> Result<(), String> {
    store(&app).map_err(err)?.clear_transcript(&item_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_remove_page_edited(
    app: AppHandle<tauri::Wry>,
    page_id: String,
) -> Result<bool, String> {
    store(&app).map_err(err)?.remove_page_edited(&page_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_remove_photo_edited(
    app: AppHandle<tauri::Wry>,
    item_id: String,
) -> Result<bool, String> {
    store(&app).map_err(err)?.remove_photo_edited(&item_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_register_file(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    page_id: Option<String>,
    role: String,
    src_path: String,
    duration_ms: Option<i64>,
) -> Result<FileRow, String> {
    store(&app).map_err(err)?.register_file(
        &item_id,
        page_id.as_deref(),
        &role,
        &src_path,
        duration_ms,
    )
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_resolve_file(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    rel_path: String,
) -> Result<String, String> {
    store(&app).map_err(err)?.resolve_file(&item_id, &rel_path)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_repair_interview_audio(
    app: AppHandle<tauri::Wry>,
    item_id: String,
) -> Result<crate::store::models::AudioRepairReport, String> {
    store(&app).map_err(err)?.repair_interview_audio(&item_id)
}

#[tauri::command(rename_all = "snake_case")]
#[allow(clippy::too_many_arguments)]
pub fn store_set_consent(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    status: Option<String>,
    start_ms: Option<i64>,
    end_ms: Option<i64>,
    clear_end_ms: Option<bool>,
    marked_later: Option<bool>,
    marked_by: Option<String>,
    formula: Option<String>,
    formula_version: Option<i64>,
    allow_transcription_service: Option<bool>,
    allow_cloud_storage: Option<bool>,
    recovered_duration_ms: Option<i64>,
    listened_fully: Option<bool>,
) -> Result<ConsentState, String> {
    store(&app).map_err(err)?.set_consent(
        &item_id,
        ConsentUpdate {
            status,
            start_ms,
            end_ms,
            clear_end_ms: clear_end_ms.unwrap_or(false),
            marked_later,
            marked_by,
            formula,
            formula_version,
            allow_transcription_service,
            allow_cloud_storage,
            recovered_duration_ms,
            listened_fully,
        },
    )
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_add_marker(
    app: AppHandle<tauri::Wry>,
    item_id: String,
    ms: i64,
    text: String,
) -> Result<Marker, String> {
    store(&app).map_err(err)?.add_marker(&item_id, ms, &text)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_list_markers(
    app: AppHandle<tauri::Wry>,
    item_id: String,
) -> Result<Vec<Marker>, String> {
    store(&app).map_err(err)?.list_markers(&item_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_get_setting(
    app: AppHandle<tauri::Wry>,
    key: String,
) -> Result<Option<String>, String> {
    store(&app).map_err(err)?.get_setting(&key)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_set_setting(
    app: AppHandle<tauri::Wry>,
    key: String,
    value: String,
) -> Result<(), String> {
    store(&app).map_err(err)?.set_setting(&key, &value)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_record_export(
    app: AppHandle<tauri::Wry>,
    zip_rel_path: String,
    fingerprint: String,
    item_ids: Vec<String>,
) -> Result<ExportRecord, String> {
    store(&app)
        .map_err(err)?
        .record_export(&zip_rel_path, &fingerprint, item_ids)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_get_export(
    app: AppHandle<tauri::Wry>,
    export_id: String,
) -> Result<ExportRecord, String> {
    store(&app).map_err(err)?.get_export(&export_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_confirm_receipt(
    app: AppHandle<tauri::Wry>,
    export_id: String,
    code: String,
) -> Result<ExportRecord, String> {
    store(&app).map_err(err)?.confirm_receipt(&export_id, &code)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_unconfirm_receipt(
    app: AppHandle<tauri::Wry>,
    export_id: String,
) -> Result<ExportRecord, String> {
    store(&app).map_err(err)?.unconfirm_receipt(&export_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_bulk_delete_candidates(
    app: AppHandle<tauri::Wry>,
    export_id: String,
) -> Result<Vec<BulkCandidate>, String> {
    store(&app).map_err(err)?.bulk_delete_candidates(&export_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_list_exports(
    app: AppHandle<tauri::Wry>,
    batch_id: String,
) -> Result<Vec<ExportListEntry>, String> {
    store(&app).map_err(err)?.list_exports(&batch_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_bulk_delete(
    app: AppHandle<tauri::Wry>,
    export_id: String,
) -> Result<Vec<String>, String> {
    store(&app).map_err(err)?.bulk_delete(&export_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_delete_export(app: AppHandle<tauri::Wry>, export_id: String) -> Result<(), String> {
    store(&app).map_err(err)?.delete_export(&export_id)
}

#[tauri::command(rename_all = "snake_case")]
pub fn store_set_consent_formula(
    app: AppHandle<tauri::Wry>,
    formula: String,
) -> Result<ConsentFormula, String> {
    store(&app).map_err(err)?.set_consent_formula(&formula)
}
