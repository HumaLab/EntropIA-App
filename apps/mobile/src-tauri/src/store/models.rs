//! Local data model (T1): batches, items, pages, files, consent,
//! markers, exports and settings, backed by SQLite in the app data dir.
//!
//! Every mutation of an item, its pages, files, ficha, consent or markers
//! bumps `items.revision` by exactly one, so Lite/Pro can combine revisions.
//! Originals and audio are immutable: this module exposes no command that
//! changes the bytes or path of an existing file row.

use serde::{Deserialize, Serialize};

/// Current schema version. Migrations in `db.rs` bring older DBs here.
/// v2 adds `files.filter`: the edited-output filter (`original` by
/// default, `enhanced` or `bw` for document page edits, T8 S6a).
/// v3 adds `items.provisional_json`: capture-sourced ficha fields
/// (date/place) pending user review (R6 S6c).
/// v4 adds `edit_state`: the phone-local edit params (rotation,
/// straighten, crop/quad, filter) per page or photo item, so reopening
/// the editor restores its state (R7a S7). Never exported.
/// v5 adds `ocr_text`: the phone-local recognized text per page
/// (documents) or per item (photos) with the recognizing model
/// (T41 S6). T45 S6 exports it as optional `recognized_text` in the
/// package manifest and as a .txt sibling in the PC export.
/// v6 adds `transcripts`: one phone-local interview transcript per
/// interview item (T4 S5). Segments carry start/end ms, text and an
/// optional speaker label; models list every model used; diarized flags
/// speaker separation. Exported as optional `transcript` (package v1,
/// digest-excluded) and as `transcripción.txt` (PC export).
pub const SCHEMA_VERSION: i64 = 6;

/// Expected receipt code: first 8 hex chars of the sha256 over the sorted
/// `item.id` + `revision` list. Serialization (contract): one line per item,
/// `"{id}:{revision}\n"`, sorted by `id` ascending (byte order).
pub fn expected_receipt(item_revisions: &[(String, i64)]) -> String {
    let mut sorted = item_revisions.to_vec();
    sorted.sort_by(|a, b| a.0.cmp(&b.0));
    let mut joined = String::new();
    for (id, revision) in &sorted {
        joined.push_str(id);
        joined.push(':');
        joined.push_str(&revision.to_string());
        joined.push('\n');
    }
    use sha2::{Digest, Sha256};
    let digest = Sha256::digest(joined.as_bytes());
    hex_of(&digest[..])[..8].to_string()
}

pub(crate) fn hex_of(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Batch {
    pub id: String,
    pub name: String,
    pub created_at: String,
    pub renamed_at: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BatchSummary {
    pub id: String,
    pub name: String,
    pub created_at: String,
    pub renamed_at: Option<String>,
    pub item_count: i64,
    /// Bytes of non-deleted item files plus any export zips touching the batch.
    pub space_bytes: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ItemSummary {
    pub id: String,
    pub batch_id: String,
    pub item_type: String,
    pub revision: i64,
    pub captured_at: String,
    pub title: String,
    pub consent_status: Option<String>,
    pub files_bytes: u64,
    pub exportable: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PageDetail {
    pub page_id: String,
    pub position: i64,
    pub created_at: String,
    pub files: Vec<FileRow>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileRow {
    pub id: String,
    pub page_id: Option<String>,
    pub role: String,
    pub rel_path: String,
    pub sha256: String,
    pub bytes: u64,
    pub duration_ms: Option<i64>,
    pub created_at: String,
    /// Edited-output filter (T8 S6a): `original` unless the page edit
    /// chose `enhanced` or `bw`. Originals and audio always read `original`.
    pub filter: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConsentState {
    pub status: String,
    pub start_ms: i64,
    pub end_ms: Option<i64>,
    pub marked_later: bool,
    pub marked_by: Option<String>,
    pub marked_at: Option<String>,
    pub formula: String,
    pub formula_version: i64,
    pub allow_transcription_service: bool,
    pub allow_cloud_storage: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Marker {
    pub id: i64,
    pub ms: i64,
    pub text: String,
}

/// T32 S6 outcome of the shared-audio repair (`repair_interview_audio`).
/// `detached` tells the caller whether ITS row was removed; `shared_with`
/// lists the other items referencing the same bytes; `kept_by` names the
/// row holder proven to be the only possible recorder (created no later
/// than the file's last write), if any. Bytes on disk are never touched.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AudioRepairReport {
    pub detached: bool,
    pub shared_with: Vec<String>,
    pub kept_by: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
/// Phone-local OCR result for one page (documents) or one photo item
/// (T41 S6): the recognized text plus the model that produced it, so the
/// UI can show what was recognized with which model and re-recognize on
/// demand. Never enters the export manifest.
pub struct OcrText {
    pub target_id: String,
    pub text: String,
    pub model_id: String,
    pub model_version: String,
    pub model_sha256: String,
    pub updated_at: String,
}

/// R13 S7 bulk read for the «Texto» chip: one page id (documents) or
/// photo item id per row that has recognized text, with the model that
/// produced it. Read-only projection of `ocr_text`, never exported.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OcrTarget {
    pub target_id: String,
    pub model_id: String,
}

/// T4 S5 phone-local interview transcript: one row per interview item.
/// Segments are sorted by start time and never overlap; speaker labels
/// appear on every segment when `diarized` is true and on none when it
/// is false. `models` lists every model used (transcriber, VAD,
/// diarization). Phone-local like `ocr_text`: storing or clearing it
/// never bumps the item revision and never enters the item digest.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptSegment {
    pub start_ms: i64,
    pub end_ms: i64,
    pub text: String,
    pub speaker: Option<String>,
}

/// One model that produced (part of) a transcript: id, version and the
/// sha256 of its weights file(s) in catalog file order, `+`-joined when
/// the model ships several files (Moonshine ships 6). Same shape as
/// `recognized_text` `model_sha256`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TranscriptModel {
    pub model_id: String,
    pub model_version: String,
    pub model_sha256: String,
}

/// Stored transcript row for one interview item.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Transcript {
    pub item_id: String,
    pub segments: Vec<TranscriptSegment>,
    pub models: Vec<TranscriptModel>,
    pub diarized: bool,
    pub created_at: String,
    pub updated_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ItemDetail {
    pub id: String,
    pub batch_id: String,
    pub item_type: String,
    pub revision: i64,
    pub captured_at: String,
    pub metadata: serde_json::Value,
    pub participants: serde_json::Value,
    pub deleted: bool,
    pub pages: Vec<PageDetail>,
    pub files: Vec<FileRow>,
    pub consent: Option<ConsentState>,
    pub markers: Vec<Marker>,
    pub exportable: bool,
    /// Capture-sourced ficha fields (`date`/`coverage`) the user has not
    /// reviewed yet (R6 S6c). Phone-local only: never enters the manifest.
    pub provisional_fields: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportRecord {
    pub id: String,
    pub created_at: String,
    pub zip_rel_path: String,
    pub fingerprint: String,
    pub expected_receipt: String,
    pub confirmed_at: Option<String>,
    pub items: Vec<ExportItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportItem {
    pub item_id: String,
    pub revision: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BulkCandidate {
    pub item_id: String,
    pub revision: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportListEntry {
    pub id: String,
    pub created_at: String,
    pub zip_rel_path: String,
    pub fingerprint: String,
    pub expected_receipt: String,
    pub confirmed_at: Option<String>,
    /// On-disk bytes of the zip (0 when the file is already gone).
    pub size_bytes: u64,
    pub item_count: i64,
    pub items: Vec<ExportItem>,
}

/// Consent formula template in Ajustes plus its version, which bumps once
/// per text change (S2h). Interviews snapshot both when the consent is
/// granted, so the package carries the exact text that was read on site.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConsentFormula {
    pub formula: String,
    pub formula_version: i64,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn receipt_matches_fixed_example() {
        // `printf 'item-001:3\nitem-002:1\nitem-010:2\n' | sha256sum`
        // = 4b4303930d833df9549d5c61671661795ad61e9ec073c9627d7888968789ca64
        let items = vec![
            ("item-010".to_string(), 2),
            ("item-001".to_string(), 3),
            ("item-002".to_string(), 1),
        ];
        assert_eq!(expected_receipt(&items), "4b430393");
    }

    #[test]
    fn receipt_sorts_by_id() {
        let a = vec![("b".to_string(), 2), ("a".to_string(), 1)];
        let b = vec![("a".to_string(), 1), ("b".to_string(), 2)];
        assert_eq!(expected_receipt(&a), expected_receipt(&b));
        // `printf 'a:1\nb:2\n' | sha256sum` = 6408fdc5…
        assert_eq!(expected_receipt(&a), "6408fdc5");
    }
}
