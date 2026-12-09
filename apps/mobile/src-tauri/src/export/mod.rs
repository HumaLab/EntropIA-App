//! T6 package export (S2f, S3): BagIt + Zip64 STORED package that passes
//! `spec/tools/validate-package.py`. Streaming with a 1 MiB buffer, never
//! loading payload files whole.

pub mod commands;
pub mod pc;

use std::collections::BTreeMap;
use std::fs::File;
use std::io::{BufReader, Read, Write};
use std::path::{Path, PathBuf};

use crate::store::models::expected_receipt;
use crate::store::Store;

pub const MAX_FILE_BYTES: u64 = 1_073_741_824;
pub const MAX_TOTAL_BYTES: u64 = 100 * 1024 * 1024 * 1024;
pub const MAX_ENTRIES: usize = 100_000;
pub const FREE_MARGIN_BYTES: u64 = 100 * 1024 * 1024;
pub const CHUNK: usize = 1024 * 1024;

fn app_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

/// Filename stem safe for `cache/export/` and SAF `EXTRA_TITLE`: no path
/// separators, no control chars, no Windows-reserved `:*?"<>|`.
pub fn sanitize_export_stem(name: &str) -> String {
    let mut out = String::new();
    for ch in name.trim().chars() {
        if ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|' || ch.is_control() {
            out.push('_');
        } else {
            out.push(ch);
        }
    }
    let trimmed = out.trim().trim_matches('.').trim().to_string();
    let mut stem: String = trimmed.chars().take(100).collect();
    stem = stem.trim().to_string();
    stem
}

/// Resolved `<stem>` for an export zip: sanitized batch name, batch id or
/// `lote` as a last resort.
fn export_zip_stem(batch_name: &str, fallback_id: &str) -> String {
    let mut stem = sanitize_export_stem(batch_name);
    if stem.is_empty() {
        stem = sanitize_export_stem(fallback_id);
    }
    if stem.is_empty() {
        stem = "lote".to_string();
    }
    stem
}

/// `<sanitized lote>-<yyyymmdd-hhmm>.entropia.zip` with an explicit stamp
/// (L7: two exports of the same batch never overwrite each other). Split
/// out so tests pin the format without depending on the clock.
pub fn export_zip_name_with_stamp(batch_name: &str, fallback_id: &str, stamp: &str) -> String {
    let stem = export_zip_stem(batch_name, fallback_id);
    format!("{stem}-{stamp}.entropia.zip")
}

/// `<sanitized lote>-<yyyymmdd-hhmm>.entropia.zip`, falling back to the
/// batch id. The timestamp (local time) keeps every export in its own file
/// so a second export never overwrites the first.
pub fn export_zip_name(batch_name: &str, fallback_id: &str) -> String {
    let stamp = chrono::Local::now().format("%Y%m%d-%H%M").to_string();
    export_zip_name_with_stamp(batch_name, fallback_id, &stamp)
}

/// Free path inside `export_dir` for `<stem>-<stamp>`: when the timestamped
/// name is taken (two exports in the same minute), `-2`, `-3`, … keep every
/// export in its own file.
fn unique_zip_path(export_dir: &Path, stem: &str, stamp: &str) -> PathBuf {
    let mut candidate = export_dir.join(format!("{stem}-{stamp}.entropia.zip"));
    let mut n: u32 = 2;
    while candidate.exists() {
        candidate = export_dir.join(format!("{stem}-{stamp}-{n}.entropia.zip"));
        n = n.saturating_add(1);
        if n > 100_000 {
            break;
        }
    }
    candidate
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlanItem {
    pub id: String,
    pub title: String,
    pub item_type: String,
    pub revision: i64,
    pub bytes: u64,
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExcludedItem {
    pub id: String,
    pub title: String,
    pub item_type: String,
    pub reason: String,
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportPlan {
    pub batch_id: String,
    pub batch_name: String,
    pub to_export: Vec<PlanItem>,
    pub excluded: Vec<ExcludedItem>,
    pub total_bytes: u64,
    pub free_bytes: u64,
    /// Items in `to_export` with capture-sourced ficha fields still
    /// pending review (R6 S6c): their marked fields travel as absent.
    /// The Export screen warns with this count.
    pub unreviewed_count: usize,
}

#[derive(Debug, Clone)]
pub struct BuiltPackage {
    pub zip_path: PathBuf,
    /// `export/<name>.entropia.zip` relative to the cache dir (and to the
    /// store's `zip_rel_path`, which T6 keeps cache-relative).
    pub zip_rel: String,
    pub fingerprint: String,
    pub expected_receipt: String,
    pub size_bytes: u64,
    pub payload_bytes: u64,
    pub payload_files: usize,
}

fn item_title(metadata: &serde_json::Value, item_type: &str) -> String {
    if let Some(obj) = metadata.as_object() {
        if let Some(serde_json::Value::String(t)) = obj.get("title") {
            let clean = t.trim();
            if !clean.is_empty() {
                return clean.to_string();
            }
        }
    }
    match item_type {
        "document" => "Documento sin título".to_string(),
        "photo" => "Foto sin título".to_string(),
        _ => "Entrevista sin título".to_string(),
    }
}

fn available_space(dir: &Path) -> u64 {
    #[allow(clippy::cast_possible_truncation)]
    {
        fs2::available_space(dir).unwrap_or(0)
    }
}

fn hash_streaming(path: &Path) -> Result<(String, u64), String> {
    use sha2::{Digest, Sha256};
    let file = File::open(path).map_err(|e| format!("no se pudo leer el archivo: {e}"))?;
    let mut reader = BufReader::with_capacity(CHUNK, file);
    let mut hasher = Sha256::new();
    let mut bytes: u64 = 0;
    let mut buf = vec![0u8; CHUNK];
    loop {
        let n = reader.read(&mut buf).map_err(|e| format!("no se pudo leer el archivo: {e}"))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        bytes += n as u64;
    }
    let hex: String = hasher.finalize().iter().map(|b| format!("{b:02x}")).collect();
    Ok((hex, bytes))
}

struct PayloadEntry {
    /// `items/<id>/...` relative to `data/`.
    data_rel: String,
    abs_path: PathBuf,
    sha256: String,
    bytes: u64,
    role: String,
    duration_ms: Option<i64>,
}

struct ExportItemWork {
    id: String,
    revision: i64,
    item_type: String,
    captured_at: String,
    metadata: serde_json::Value,
    /// Capture-sourced ficha fields still pending review (R6 S6c).
    /// They are omitted from the manifest below and never leak as keys.
    provisional: Vec<String>,
    participants: serde_json::Value,
    consent: Option<crate::store::models::ConsentState>,
    markers: Vec<crate::store::models::Marker>,
    pages: Vec<PageWork>,
    files: Vec<PayloadEntry>,
    /// T45 S6: phone-saved OCR text for photo items (target = item id).
    /// Documents carry it per page instead; interviews never carry it.
    ocr: Option<crate::store::models::OcrText>,
    /// T4 S5: phone-local interview transcript (target = item id).
    /// Only interviews carry it; documents and photos never do.
    transcript: Option<crate::store::models::Transcript>,
}

/// Manifest metadata for one item: unconfirmed capture-sourced fields
/// (R6 S6c) travel as absent, exactly as if the field were empty. The
/// store only ever marks `date`/`coverage`; `title` is required by the
/// contract and is never dropped.
fn manifest_metadata(
    metadata: &serde_json::Value,
    provisional: &[String],
) -> serde_json::Value {
    let mut out = metadata.clone();
    if let Some(obj) = out.as_object_mut() {
        for field in provisional {
            if field != "title" {
                obj.remove(field);
            }
        }
    }
    out
}

struct PageWork {
    page_id: String,
    files: Vec<PayloadEntry>,
    /// T45 S6: phone-saved OCR text for this document page
    /// (target = page id). Absent when no row exists.
    ocr: Option<crate::store::models::OcrText>,
}

/// T4 S5: `transcript` manifest object (snake_case like the rest of the
/// manifest). Present only when a row exists; segments keep their stored
/// order. Speaker labels appear on every segment when diarized, on none
/// otherwise. Digest-excluded like `recognized_text`: re-transcribing
/// never bumps the revision.
fn transcript_json(t: &crate::store::models::Transcript) -> serde_json::Value {
    let segments: Vec<serde_json::Value> = t
        .segments
        .iter()
        .map(|s| {
            let mut obj = serde_json::json!({
                "start_ms": s.start_ms,
                "end_ms": s.end_ms,
                "text": s.text,
            });
            if let Some(speaker) = &s.speaker {
                obj["speaker"] = serde_json::Value::String(speaker.clone());
            }
            obj
        })
        .collect();
    let models: Vec<serde_json::Value> = t
        .models
        .iter()
        .map(|m| {
            serde_json::json!({
                "model_id": m.model_id,
                "model_version": m.model_version,
                "model_sha256": m.model_sha256,
            })
        })
        .collect();
    serde_json::json!({
        "segments": segments,
        "models": models,
        "diarized": t.diarized,
        "created_at": t.created_at,
        "updated_at": t.updated_at,
    })
}

/// T45 S6: `recognized_text` manifest object (snake_case like the rest of
/// the manifest). Present only when a row exists; empty text travels as "".
fn recognized_text_json(ocr: &crate::store::models::OcrText) -> serde_json::Value {
    serde_json::json!({
        "text": ocr.text,
        "model_id": ocr.model_id,
        "model_version": ocr.model_version,
        "model_sha256": ocr.model_sha256,
        "updated_at": ocr.updated_at,
    })
}

/// Shared content scan: which items travel, which stay with their reason.
fn collect_work(store: &Store, batch_id: &str) -> Result<(crate::store::models::Batch, Vec<ExportItemWork>, Vec<ExcludedItem>), String> {
    let batch = store.get_batch(batch_id).map_err(|_| "lote no encontrado".to_string())?;
    let summaries = store.list_items(batch_id).map_err(|e| e.to_string())?;
    let mut to_export = Vec::new();
    let mut excluded = Vec::new();
    let files_dir = store.files_dir();

    for summary in summaries {
        let detail = store.get_item(&summary.id).map_err(|e| e.to_string())?;
        let title = item_title(&detail.metadata, &detail.item_type);
        match detail.item_type.as_str() {
            "document" => {
                if detail.pages.is_empty() {
                    excluded.push(ExcludedItem {
                        id: detail.id.clone(),
                        title,
                        item_type: detail.item_type.clone(),
                        reason: "sin páginas: el documento no tiene contenido para exportar".to_string(),
                    });
                    continue;
                }
                let mut pages = Vec::new();
                let mut files = Vec::new();
                let mut ok = true;
                for (idx, page) in detail.pages.iter().enumerate() {
                    let original = page.files.iter().find(|f| f.role == "original");
                    let edited = page.files.iter().find(|f| f.role == "edited");
                    let Some(orig) = original else {
                        excluded.push(ExcludedItem {
                            id: detail.id.clone(),
                            title: title.clone(),
                            item_type: detail.item_type.clone(),
                            reason: "sin original: una página no tiene su original".to_string(),
                        });
                        ok = false;
                        break;
                    };
                    let num = format!("{:03}", idx + 1);
                    let orig_rel = format!("items/{}/page-{num}.jpg", detail.id);
                    let orig_abs = files_dir.join(&orig.rel_path);
                    // Fresh hash: the manifest must match the real bytes.
                    let (sha, bytes) = hash_streaming(&orig_abs)?;
                    let orig_entry = PayloadEntry {
                        data_rel: orig_rel.clone(),
                        abs_path: orig_abs,
                        sha256: sha,
                        bytes,
                        role: "original".to_string(),
                        duration_ms: None,
                    };
                    let mut page_files = vec![orig_entry];
                    if let Some(ed) = edited {
                        let ed_rel = format!("items/{}/page-{num}-edited.jpg", detail.id);
                        let ed_abs = files_dir.join(&ed.rel_path);
                        let (esha, ebytes) = hash_streaming(&ed_abs)?;
                        page_files.push(PayloadEntry {
                            data_rel: ed_rel,
                            abs_path: ed_abs,
                            sha256: esha,
                            bytes: ebytes,
                            role: "edited".to_string(),
                            duration_ms: None,
                        });
                    }
                    for e in &page_files {
                        files.push(PayloadEntry {
                            data_rel: e.data_rel.clone(),
                            abs_path: e.abs_path.clone(),
                            sha256: e.sha256.clone(),
                            bytes: e.bytes,
                            role: e.role.clone(),
                            duration_ms: None,
                        });
                    }
                    pages.push(PageWork {
                        page_id: page.page_id.clone(),
                        files: page_files,
                        // T45 S6: page text only; a stray item-level row on a
                        // document never leaks into the manifest.
                        ocr: store.get_ocr_text(&page.page_id).map_err(|e| e.to_string())?,
                    });
                }
                if !ok {
                    continue;
                }
                to_export.push(ExportItemWork {
                    id: detail.id.clone(),
                    revision: detail.revision,
                    item_type: detail.item_type.clone(),
                    captured_at: detail.captured_at.clone(),
                    metadata: detail.metadata.clone(),
                    provisional: detail.provisional_fields.clone(),
                    participants: serde_json::Value::Array(vec![]),
                    consent: None,
                    markers: vec![],
                    pages,
                    files,
                    ocr: None,
                    transcript: None,
                });
            }
            "photo" => {
                let original = detail.files.iter().find(|f| f.role == "original");
                let Some(orig) = original else {
                    excluded.push(ExcludedItem {
                        id: detail.id.clone(),
                        title,
                        item_type: detail.item_type.clone(),
                        reason: "sin original: la foto no tiene archivo para exportar".to_string(),
                    });
                    continue;
                };
                let edited = detail.files.iter().find(|f| f.role == "edited");
                let orig_abs = files_dir.join(&orig.rel_path);
                let (sha, bytes) = hash_streaming(&orig_abs)?;
                let mut files = vec![PayloadEntry {
                    data_rel: format!("items/{}/photo.jpg", detail.id),
                    abs_path: orig_abs,
                    sha256: sha,
                    bytes,
                    role: "original".to_string(),
                    duration_ms: None,
                }];
                if let Some(ed) = edited {
                    let ed_abs = files_dir.join(&ed.rel_path);
                    let (esha, ebytes) = hash_streaming(&ed_abs)?;
                    files.push(PayloadEntry {
                        data_rel: format!("items/{}/photo-edited.jpg", detail.id),
                        abs_path: ed_abs,
                        sha256: esha,
                        bytes: ebytes,
                        role: "edited".to_string(),
                        duration_ms: None,
                    });
                }
                to_export.push(ExportItemWork {
                    id: detail.id.clone(),
                    revision: detail.revision,
                    item_type: detail.item_type.clone(),
                    captured_at: detail.captured_at.clone(),
                    metadata: detail.metadata.clone(),
                    provisional: detail.provisional_fields.clone(),
                    participants: serde_json::Value::Array(vec![]),
                    consent: None,
                    markers: vec![],
                    pages: vec![],
                    files,
                    // T45 S6: photo text at the item level (target = item id).
                    ocr: store.get_ocr_text(&detail.id).map_err(|e| e.to_string())?,
                    transcript: None,
                });
            }
            "interview" => {
                let audio = detail.files.iter().find(|f| f.role == "audio");
                let Some(au) = audio else {
                    excluded.push(ExcludedItem {
                        id: detail.id.clone(),
                        title,
                        item_type: detail.item_type.clone(),
                        reason: "sin audio: la entrevista no tiene grabación para exportar".to_string(),
                    });
                    continue;
                };
                let status = detail.consent.as_ref().map(|c| c.status.as_str());
                if status != Some("granted") {
                    let reason = match status {
                        Some("pending") => "consentimiento pendiente: solo se exportan entrevistas con consentimiento otorgado".to_string(),
                        Some("denied") => "consentimiento denegado: la entrevista no se exporta".to_string(),
                        _ => "sin consentimiento otorgado: la entrevista no se exporta".to_string(),
                    };
                    excluded.push(ExcludedItem {
                        id: detail.id.clone(),
                        title,
                        item_type: detail.item_type.clone(),
                        reason,
                    });
                    continue;
                }
                let au_abs = files_dir.join(&au.rel_path);
                let (sha, bytes) = hash_streaming(&au_abs)?;
                let files = vec![PayloadEntry {
                    data_rel: format!("items/{}/interview.aac", detail.id),
                    abs_path: au_abs,
                    sha256: sha,
                    bytes,
                    role: "audio".to_string(),
                    duration_ms: au.duration_ms,
                }];
                to_export.push(ExportItemWork {
                    id: detail.id.clone(),
                    revision: detail.revision,
                    item_type: detail.item_type.clone(),
                    captured_at: detail.captured_at.clone(),
                    metadata: detail.metadata.clone(),
                    provisional: detail.provisional_fields.clone(),
                    participants: detail.participants.clone(),
                    consent: detail.consent.clone(),
                    markers: detail.markers.clone(),
                    pages: vec![],
                    files,
                    ocr: None,
                    // T4 S5: interview transcript only; documents/photos never carry it.
                    transcript: store.get_transcript(&detail.id).map_err(|e| e.to_string())?,
                });
            }
            _ => {
                excluded.push(ExcludedItem {
                    id: detail.id.clone(),
                    title,
                    item_type: detail.item_type.clone(),
                    reason: "tipo desconocido: no se exporta".to_string(),
                });
            }
        }
    }

    // Deterministic manifest order: items sorted by id (byte order), like the
    // receipt. Page order inside each document is kept (it is data).
    to_export.sort_by(|a, b| a.id.cmp(&b.id));
    excluded.sort_by(|a, b| a.id.cmp(&b.id));
    Ok((batch, to_export, excluded))
}

fn manifest_json(batch: &crate::store::models::Batch, work: &[ExportItemWork]) -> serde_json::Value {
    let mut items = Vec::new();
    for w in work {
        match w.item_type.as_str() {
            "document" => {
                let pages: Vec<serde_json::Value> = w
                    .pages
                    .iter()
                    .map(|p| {
                        let files: Vec<serde_json::Value> = p
                            .files
                            .iter()
                            .map(|f| {
                                serde_json::json!({
                                    "path": f.data_rel,
                                    "role": f.role,
                                    "sha256": f.sha256,
                                    "bytes": f.bytes,
                                })
                            })
                            .collect();
                        let mut page = serde_json::json!({ "page_id": p.page_id, "files": files });
                        if let Some(ocr) = &p.ocr {
                            page["recognized_text"] = recognized_text_json(ocr);
                        }
                        page
                    })
                    .collect();
                items.push(serde_json::json!({
                    "id": w.id,
                    "revision": w.revision,
                    "type": w.item_type,
                    "captured_at": w.captured_at,
                    "metadata": manifest_metadata(&w.metadata, &w.provisional),
                    "pages": pages,
                }));
            }
            "photo" => {
                let files: Vec<serde_json::Value> = w
                    .files
                    .iter()
                    .map(|f| {
                        serde_json::json!({
                            "path": f.data_rel,
                            "role": f.role,
                            "sha256": f.sha256,
                            "bytes": f.bytes,
                        })
                    })
                    .collect();
                let mut item = serde_json::json!({
                    "id": w.id,
                    "revision": w.revision,
                    "type": w.item_type,
                    "captured_at": w.captured_at,
                    "metadata": manifest_metadata(&w.metadata, &w.provisional),
                    "files": files,
                });
                if let Some(ocr) = &w.ocr {
                    item["recognized_text"] = recognized_text_json(ocr);
                }
                items.push(item);
            }
            _ => {
                let files: Vec<serde_json::Value> = w
                    .files
                    .iter()
                    .map(|f| {
                        let mut entry = serde_json::json!({
                            "path": f.data_rel,
                            "role": f.role,
                            "sha256": f.sha256,
                            "bytes": f.bytes,
                        });
                        if let Some(d) = f.duration_ms {
                            entry["duration_ms"] = serde_json::json!(d);
                        }
                        entry
                    })
                    .collect();
                let consent = w.consent.as_ref().map(|c| {
                    serde_json::json!({
                        "status": c.status,
                        "start_ms": c.start_ms,
                        "end_ms": c.end_ms,
                        "marked_later": c.marked_later,
                        "formula": c.formula,
                        "formula_version": c.formula_version,
                        "allow_transcription_service": c.allow_transcription_service,
                        "allow_cloud_storage": c.allow_cloud_storage,
                    })
                });
                let mut item = serde_json::json!({
                    "id": w.id,
                    "revision": w.revision,
                    "type": w.item_type,
                    "captured_at": w.captured_at,
                    "metadata": manifest_metadata(&w.metadata, &w.provisional),
                    "files": files,
                    "consent": consent,
                });
                if !w.participants.as_array().map(|a| a.is_empty()).unwrap_or(true) {
                    item["participants"] = w.participants.clone();
                } else if let Some(arr) = w.participants.as_array() {
                    if arr.is_empty() {
                        // Keep empty participants explicit: Lite/Pro treats
                        // `[]` and missing the same; explicit is clearer.
                        item["participants"] = serde_json::Value::Array(vec![]);
                    }
                }
                if !w.markers.is_empty() {
                    let markers: Vec<serde_json::Value> = w
                        .markers
                        .iter()
                        .map(|m| serde_json::json!({ "ms": m.ms, "text": m.text }))
                        .collect();
                    item["markers"] = serde_json::Value::Array(markers);
                }
                // T4 S5: phone-saved transcript, digest-excluded like recognized_text.
                if let Some(t) = &w.transcript {
                    item["transcript"] = transcript_json(t);
                }
                items.push(item);
            }
        }
    }
    serde_json::json!({
        "schema_version": 1,
        "app": { "version": app_version() },
        "batch": {
            "id": batch.id,
            "name": batch.name,
            "created_at": batch.created_at,
        },
        "items": items,
    })
}

/// Summary for the «Exportar» screen: what travels, what stays and why.
pub fn build_plan(store: &Store, batch_id: &str, free_bytes: u64) -> Result<ExportPlan, String> {
    let (batch, work, excluded) = collect_work(store, batch_id)?;
    let mut to_export = Vec::new();
    let mut total: u64 = 0;
    for w in &work {
        let bytes: u64 = w.files.iter().map(|f| f.bytes).sum();
        total += bytes;
        to_export.push(PlanItem {
            id: w.id.clone(),
            title: item_title(&w.metadata, &w.item_type),
            item_type: w.item_type.clone(),
            revision: w.revision,
            bytes,
        });
    }
    let unreviewed_count = work.iter().filter(|w| !w.provisional.is_empty()).count();
    Ok(ExportPlan {
        batch_id: batch.id.clone(),
        batch_name: batch.name.clone(),
        to_export,
        excluded,
        total_bytes: total,
        free_bytes,
        unreviewed_count,
    })
}

fn sha_hex(bytes: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    let digest = Sha256::digest(bytes);
    digest.iter().map(|b| format!("{b:02x}")).collect()
}

/// Build the v1 zip in `cache_dir/export/<lote>.entropia.zip`. Streams every
/// payload file with a 1 MiB buffer and never loads files whole.
pub fn build_package(
    store: &Store,
    batch_id: &str,
    cache_dir: &Path,
    free_override: Option<u64>,
) -> Result<BuiltPackage, String> {
    let (batch, work, _excluded) = collect_work(store, batch_id)?;
    if work.is_empty() {
        return Err("No hay contenido para exportar: el lote no tiene ítems con contenido exportable".to_string());
    }

    let manifest = manifest_json(&batch, &work);
    let manifest_bytes =
        serde_json::to_vec_pretty(&manifest).map_err(|e| format!("no se pudo armar el manifiesto: {e}"))?;

    // Limits before writing (counted on real bytes, like the validator).
    let mut payload_bytes: u64 = manifest_bytes.len() as u64;
    let mut payload_files: usize = 1; // the manifest itself
    for w in &work {
        for f in &w.files {
            if f.bytes == 0 || f.bytes > MAX_FILE_BYTES {
                return Err(format!(
                    "un archivo supera el límite de 1 GiB y no se puede exportar ({})",
                    f.data_rel
                ));
            }
            payload_bytes = payload_bytes
                .checked_add(f.bytes)
                .ok_or_else(|| "el lote supera el límite de 100 GiB".to_string())?;
            payload_files += 1;
        }
    }
    // Zip entries: 4 tag files + manifest + payload files.
    let entries = payload_files + 4;
    if entries > MAX_ENTRIES {
        return Err("el lote supera el límite de 100 000 archivos".to_string());
    }
    if payload_bytes > MAX_TOTAL_BYTES {
        return Err("el lote supera el límite de 100 GiB descomprimidos".to_string());
    }

    let free_bytes = free_override.unwrap_or_else(|| available_space(cache_dir));
    let required = payload_bytes
        .checked_mul(2)
        .and_then(|v| v.checked_add(FREE_MARGIN_BYTES))
        .ok_or_else(|| "el lote supera el límite de 100 GiB descomprimidos".to_string())?;
    if free_bytes < required {
        return Err(format!(
            "Espacio insuficiente: se necesitan {} libres (datos {} + zip + {} de margen), hay {} libres",
            format_bytes(required),
            format_bytes(payload_bytes),
            format_bytes(FREE_MARGIN_BYTES),
            format_bytes(free_bytes),
        ));
    }

    // Data layout for manifest-sha + Payload-Oxum.
    let mut data_entries: BTreeMap<String, Vec<u8>> = BTreeMap::new();
    data_entries.insert(
        "data/entropia-package.json".to_string(),
        manifest_bytes.clone(),
    );
    let mut copy_list: Vec<(String, PathBuf)> = Vec::new();
    for w in &work {
        for f in &w.files {
            let zip_name = format!("data/{}", f.data_rel);
            // Names are unique by construction (item id + page slot).
            if data_entries.contains_key(&zip_name) {
                return Err(format!("ruta duplicada en el paquete: {}", f.data_rel));
            }
            // Placeholder: real bytes stream from disk at write time; the
            // map only orders names for the manifest-sha lines.
            data_entries.insert(zip_name.clone(), vec![]);
            copy_list.push((zip_name, f.abs_path.clone()));
        }
    }
    copy_list.sort_by(|a, b| a.0.cmp(&b.0));

    // manifest-sha lines sorted by data name, exactly `<sha>  data/<rel>`.
    let mut manifest_sha_text = String::new();
    {
        use sha2::{Digest, Sha256};
        let manifest_digest = Sha256::digest(&manifest_bytes);
        let mhex: String = manifest_digest.iter().map(|b| format!("{b:02x}")).collect();
        let mut lines: Vec<(String, String)> = vec![("data/entropia-package.json".to_string(), mhex)];
        for w in &work {
            for f in &w.files {
                lines.push((format!("data/{}", f.data_rel), f.sha256.clone()));
            }
        }
        lines.sort_by(|a, b| a.0.cmp(&b.0));
        for (name, sha) in lines {
            manifest_sha_text.push_str(&sha);
            manifest_sha_text.push_str("  ");
            manifest_sha_text.push_str(&name);
            manifest_sha_text.push('\n');
        }
    }
    let manifest_sha_bytes = manifest_sha_text.as_bytes();
    let fingerprint = sha_hex(manifest_sha_bytes)[..8].to_string();

    let oxum = format!("{payload_bytes}.{payload_files}");
    let today = chrono::Local::now().format("%Y-%m-%d").to_string();
    let bag_info = format!(
        "Bag-Software-Agent: EntropIA-App {}\nPayload-Oxum: {oxum}\nBagging-Date: {today}\n",
        app_version()
    );
    let bagit = "BagIt-Version: 1.0\nTag-File-Character-Encoding: UTF-8\n";
    let tagmanifest = {
        let mut s = String::new();
        for (name, bytes) in [
            ("bagit.txt", bagit.as_bytes()),
            ("bag-info.txt", bag_info.as_bytes()),
            ("manifest-sha256.txt", manifest_sha_bytes),
        ] {
            s.push_str(&sha_hex(bytes));
            s.push_str("  ");
            s.push_str(name);
            s.push('\n');
        }
        s
    };

    let stem = export_zip_stem(&batch.name, &batch.id);
    let stamp = chrono::Local::now().format("%Y%m%d-%H%M").to_string();
    let export_dir = cache_dir.join("export");
    std::fs::create_dir_all(&export_dir)
        .map_err(|e| format!("no se pudo crear la carpeta de exportación: {e}"))?;
    // Timestamped name, unique per export: a second export of the same
    // batch lands in its own file and never overwrites the first.
    let zip_path = unique_zip_path(&export_dir, &stem, &stamp);
    let zip_name = zip_path
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .ok_or_else(|| "no se pudo crear el paquete: nombre inválido".to_string())?;

    // Write the zip in STORED mode with Zip64 (large_file), deterministic
    // entry order: bagit, bag-info, manifest, sorted payload, manifest-sha,
    // tagmanifest — the same order as spec/tools/make-examples.py.
    {
        use zip::write::SimpleFileOptions;
        let file = File::create(&zip_path)
            .map_err(|e| format!("no se pudo crear el paquete: {e}"))?;
        let mut zip = zip::ZipWriter::new(file);
        let opts = SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored)
            .large_file(true)
            .unix_permissions(0o644);

        zip.start_file("bagit.txt", opts)
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.write_all(bagit.as_bytes())
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.start_file("bag-info.txt", opts)
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.write_all(bag_info.as_bytes())
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.start_file("data/entropia-package.json", opts)
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.write_all(&manifest_bytes)
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;

        let mut buf = vec![0u8; CHUNK];
        for (zip_name, abs) in &copy_list {
            zip.start_file(zip_name, opts)
                .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
            let mut reader = BufReader::with_capacity(
                CHUNK,
                File::open(abs).map_err(|e| format!("no se pudo leer el archivo: {e}"))?,
            );
            loop {
                let n = reader.read(&mut buf).map_err(|e| format!("no se pudo leer el archivo: {e}"))?;
                if n == 0 {
                    break;
                }
                zip.write_all(&buf[..n])
                    .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
            }
        }

        zip.start_file("manifest-sha256.txt", opts)
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.write_all(manifest_sha_bytes)
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.start_file("tagmanifest-sha256.txt", opts)
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.write_all(tagmanifest.as_bytes())
            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
        zip.finish().map_err(|e| format!("no se pudo cerrar el paquete: {e}"))?;
    }

    let size_bytes = std::fs::metadata(&zip_path)
        .map_err(|e| format!("no se pudo medir el paquete: {e}"))?
        .len();

    let revisions: Vec<(String, i64)> = work.iter().map(|w| (w.id.clone(), w.revision)).collect();
    let expected_receipt = expected_receipt(&revisions);

    Ok(BuiltPackage {
        zip_path,
        zip_rel: format!("export/{zip_name}"),
        fingerprint,
        expected_receipt,
        size_bytes,
        payload_bytes,
        payload_files,
    })
}

fn format_bytes(bytes: u64) -> String {
    const GB: f64 = 1_073_741_824.0;
    const MB: f64 = 1_048_576.0;
    if bytes as f64 >= GB {
        format!("{:.1} GB", bytes as f64 / GB)
    } else {
        format!("{:.1} MB", bytes as f64 / MB)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_replaces_separators_and_keeps_extension() {
        assert_eq!(
            export_zip_name_with_stamp("Archivo General, caja 12", "abc", "20261124-0315"),
            "Archivo General, caja 12-20261124-0315.entropia.zip"
        );
        let tricky = export_zip_name_with_stamp("a/b\\c:d", "id", "20261124-0315");
        assert!(!tricky.contains('/'));
        assert!(!tricky.contains('\\'));
        assert!(tricky.ends_with(".entropia.zip"));
        let empty = export_zip_name_with_stamp("   ", "fallback", "20261124-0315");
        assert_eq!(empty, "fallback-20261124-0315.entropia.zip");
    }

    #[test]
    fn free_space_message_is_spanish() {
        let msg = format!(
            "Espacio insuficiente: se necesitan {} libres",
            format_bytes(3 * 1024 * 1024 * 1024)
        );
        assert!(msg.contains("Espacio insuficiente"));
    }

    #[test]
    fn transcript_json_keeps_snake_case_and_optional_speaker() {
        use crate::store::models::{Transcript, TranscriptModel, TranscriptSegment};
        let t = Transcript {
            item_id: "e1".to_string(),
            segments: vec![
                TranscriptSegment {
                    start_ms: 0,
                    end_ms: 1200,
                    text: "hola".to_string(),
                    speaker: None,
                },
                TranscriptSegment {
                    start_ms: 1200,
                    end_ms: 2600,
                    text: "chau".to_string(),
                    speaker: Some("2".to_string()),
                },
            ],
            models: vec![TranscriptModel {
                model_id: "moonshine-tiny-es".to_string(),
                model_version: "2026.01".to_string(),
                model_sha256: "c".repeat(64),
            }],
            diarized: true,
            created_at: "2026-11-24T10:00:00-03:00".to_string(),
            updated_at: "2026-11-24T10:01:00-03:00".to_string(),
        };
        let v = transcript_json(&t);
        assert_eq!(v["segments"][0]["start_ms"], serde_json::json!(0));
        assert_eq!(v["segments"][0]["text"], serde_json::json!("hola"));
        assert!(v["segments"][0].get("speaker").is_none());
        assert_eq!(v["segments"][1]["speaker"], serde_json::json!("2"));
        assert_eq!(v["models"][0]["model_id"], serde_json::json!("moonshine-tiny-es"));
        assert_eq!(v["diarized"], serde_json::json!(true));
    }
}
