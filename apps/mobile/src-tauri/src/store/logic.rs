//! Business logic over the SQLite store (T1). Every public mutation bumps
//! `items.revision` exactly once. Originals and audio are immutable: there is
//! deliberately no `update_file` — bytes or path of an existing file row can
//! only disappear with its page/item.

use std::collections::HashSet;
use std::fs::File;
use std::io::{BufReader, Read};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use rusqlite::{Connection, OptionalExtension};

use super::db;
use super::models::*;

/// Max chars of the consent formula template (matches the package contract).
const MAX_FORMULA_CHARS: usize = 2000;

/// F3 tolerance: a wall-clock marker ms can exceed the frame-based audio
/// duration by a few ms (final pause vs. ADTS frame count); clamp it back
/// instead of rejecting, so exports never trip `marker_out_of_bounds`.
const MARKER_OVERRUN_TOLERANCE_MS: i64 = 1_500;

/// T4 S5 transcript bounds: at most 10 000 segments (24 h of 30 s chunks
/// is 2 880; VAD splits stay far below this), each text 1–5 000 chars,
/// each speaker label 1–200 chars like a participant name, 1–10 models.
/// Segments must arrive sorted by start (then end) and never overlap
/// (`next.start >= prev.end`); speaker labels appear on every segment
/// when `diarized` is true and on none when it is false.
const MAX_TRANSCRIPT_SEGMENTS: usize = 10_000;
const MAX_TRANSCRIPT_TEXT_CHARS: usize = 5_000;
const MAX_TRANSCRIPT_SPEAKER_CHARS: usize = 200;
const MAX_TRANSCRIPT_MODELS: usize = 10;

/// T32 S6 per-interview pointer prefixes. The key bodies live in the
/// frontend (`interviewRecordingKey` / `interview.join.<id>` in
/// `interview.ts` / `InterviewScreen.svelte`). They are never ownership
/// proof; the repair only drops a detached item's pointers that name the
/// shared file.
const INTERVIEW_RECORDING_SETTING_PREFIX: &str = "interview.recording.";
const INTERVIEW_JOIN_SETTING_PREFIX: &str = "interview.join.";
/// T32 S6: a shared-audio holder counts as "created after the recording"
/// only beyond this margin past the file's last write (clock corrections).
const REPAIR_CLOCK_MARGIN_SECS: i64 = 120;

/// Clamp `ms` onto `duration_ms` when the excess fits the tolerance.
/// Returns `None` when the marker stays out of bounds (keeps rejecting).
fn clamp_marker_ms(ms: i64, duration_ms: i64) -> Option<i64> {
    if ms <= duration_ms {
        Some(ms)
    } else if ms - duration_ms <= MARKER_OVERRUN_TOLERANCE_MS {
        Some(duration_ms)
    } else {
        None
    }
}

pub type StoreResult<T> = Result<T, String>;

/// Partial update for `set_consent`. `None` keeps the current value, except
/// `end_ms`, which needs `clear_end_ms` to be nulled (granted always keeps
/// one; pending/denied keep none).
#[derive(Debug, Clone, Default)]
pub struct ConsentUpdate {
    pub status: Option<String>,
    pub start_ms: Option<i64>,
    pub end_ms: Option<i64>,
    pub clear_end_ms: bool,
    pub marked_later: Option<bool>,
    pub marked_by: Option<String>,
    pub formula: Option<String>,
    pub formula_version: Option<i64>,
    pub allow_transcription_service: Option<bool>,
    pub allow_cloud_storage: Option<bool>,
    /// Recovered audio length after a crash. Required to downgrade
    /// granted → pending (only valid while it cuts the consent segment).
    pub recovered_duration_ms: Option<i64>,
    /// The user listened to the whole segment before marking later.
    pub listened_fully: Option<bool>,
}

pub struct Store {
    conn: Mutex<Connection>,
    files_dir: PathBuf,
    cache_dir: Mutex<Option<PathBuf>>,
}

fn now_rfc3339() -> String {
    chrono::Local::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, false)
}

fn lock_err(e: impl std::fmt::Display) -> String {
    format!("store lock poisoned: {e}")
}

/// Edited-output filter (T8 S6a): missing means `original` (the pre-filter
/// pipeline); anything else unknown is rejected before touching the disk.
fn normalize_edit_filter(filter: Option<String>) -> StoreResult<String> {
    match filter {
        None => Ok("original".to_string()),
        Some(f) if f == "original" || f == "enhanced" || f == "bw" => Ok(f),
        _ => Err("filter must be original|enhanced|bw".to_string()),
    }
}

/// RFC 3339 with a time zone offset is required (the capture clock stamps it).
fn check_captured_at(value: &str) -> StoreResult<()> {
    chrono::DateTime::parse_from_rfc3339(value)
        .map(|_| ())
        .map_err(|_| "captured_at must be RFC 3339 with a time zone offset".to_string())
}

fn check_metadata(value: &serde_json::Value) -> StoreResult<()> {
    let obj = value
        .as_object()
        .ok_or_else(|| "metadata must be a JSON object".to_string())?;
    match obj.get("title") {
        Some(serde_json::Value::String(t)) if !t.is_empty() && t.chars().count() <= 500 => Ok(()),
        _ => Err("metadata.title is required (1-500 chars)".to_string()),
    }
}

/// R6 S6a title base per item type in the app language at creation
/// (settings `language`; anything but `en` reads Spanish).
fn numbered_title_base(item_type: &str, lang: &str) -> &'static str {
    if lang == "en" {
        return match item_type {
            "document" => "Document",
            "photo" => "Photo",
            _ => "Interview",
        };
    }
    match item_type {
        "document" => "Documento",
        "photo" => "Foto",
        _ => "Entrevista",
    }
}

/// R6 S6a per-type counter key: global on the phone, never reused.
fn title_counter_key(item_type: &str) -> String {
    format!("title.counter.{item_type}")
}

/// True for the store-managed counter keys, which `set_setting` must
/// refuse (A1): a stray write would restart numbering and duplicate titles.
fn is_title_counter_key(key: &str) -> bool {
    key == "title.counter" || key.starts_with("title.counter.")
}

/// Highest `n` among existing `{base} {n}` titles of one item type
/// (A1, robust read). Includes deleted tombstones — numbers are never
/// reused — and user-supplied numbered titles, which count as taken.
/// The suffix must be pure digits; anything else is not a numbered title.
/// Numbered titles never use more than nine digits, so a hand-typed title
/// with a huge number can't push the counter towards overflow.
const MAX_TITLE_NUMBER_DIGITS: usize = 9;
const MAX_TITLE_NUMBER: i64 = 999_999_999;

fn highest_numbered_title(tx: &rusqlite::Transaction, item_type: &str, base: &str) -> StoreResult<i64> {
    let prefix = format!("{base} ");
    let mut stmt = tx
        .prepare("SELECT metadata_json FROM items WHERE type = ?1")
        .map_err(|e| e.to_string())?;
    let raws: Vec<String> = stmt
        .query_map(rusqlite::params![item_type], |row| row.get(0))
        .map_err(|e| e.to_string())?
        .collect::<Result<_, _>>()
        .map_err(|e| e.to_string())?;
    let mut highest = 0i64;
    for raw in raws {
        let number = serde_json::from_str::<serde_json::Value>(&raw)
            .ok()
            .and_then(|value| value.get("title").and_then(|t| t.as_str()).map(str::to_string))
            .and_then(|title| title.strip_prefix(&prefix).map(str::to_string))
            .filter(|rest| {
                !rest.is_empty() && rest.len() <= MAX_TITLE_NUMBER_DIGITS && rest.bytes().all(|b| b.is_ascii_digit())
            })
            .and_then(|rest| rest.parse::<i64>().ok());
        if let Some(n) = number {
            highest = highest.max(n);
        }
    }
    Ok(highest)
}

/// Only `date`/`coverage` may be provisional (R6 S6c); interviews never
/// carry marks. Returns the fields sorted and deduplicated.
fn check_provisional(item_type: &str, fields: &[String]) -> StoreResult<Vec<String>> {
    let mut clean: Vec<String> = Vec::with_capacity(fields.len());
    for field in fields {
        if field != "date" && field != "coverage" {
            return Err("provisional fields are date|coverage only".to_string());
        }
        if !clean.contains(field) {
            clean.push(field.clone());
        }
    }
    clean.sort();
    if !clean.is_empty() && item_type == "interview" {
        return Err("interviews carry no provisional fields".to_string());
    }
    Ok(clean)
}

/// Parses the optional JSON array of provisional fields (`None`/`[]` =
/// nothing pending review). Anything else is rejected.
fn parse_provisional(raw: Option<&str>) -> StoreResult<Vec<String>> {
    match raw {
        None => Ok(Vec::new()),
        Some(s) => {
            let value: serde_json::Value = serde_json::from_str(s)
                .map_err(|_| "provisional must be a JSON array".to_string())?;
            let arr = value
                .as_array()
                .ok_or_else(|| "provisional must be a JSON array".to_string())?;
            let mut out = Vec::with_capacity(arr.len());
            for entry in arr {
                match entry.as_str() {
                    Some(field) => out.push(field.to_string()),
                    None => return Err("provisional must be a JSON array".to_string()),
                }
            }
            Ok(out)
        }
    }
}

/// Reads the stored provisional marks of one item (lenient: anything
/// unreadable or outside `date`/`coverage` reads as unmarked).
fn provisional_of(raw: &str) -> Vec<String> {
    let value: serde_json::Value = match serde_json::from_str(raw) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let mut out = Vec::new();
    if let Some(arr) = value.as_array() {
        for entry in arr {
            if let Some(field @ ("date" | "coverage")) = entry.as_str() {
                if !out.contains(&field.to_string()) {
                    out.push(field.to_string());
                }
            }
        }
    }
    out.sort();
    out
}

fn check_participants(value: &serde_json::Value) -> StoreResult<()> {
    let arr = value
        .as_array()
        .ok_or_else(|| "participants must be a JSON array".to_string())?;
    for p in arr {
        let name = p
            .get("name")
            .and_then(|v| v.as_str())
            .ok_or_else(|| "participant.name is required".to_string())?;
        let count = name.chars().count();
        if !(1..=200).contains(&count) {
            return Err("participant.name must be 1-200 chars".to_string());
        }
        match p.get("role").and_then(|v| v.as_str()) {
            Some("interviewer") | Some("interviewee") => {}
            _ => return Err("participant.role must be interviewer|interviewee".to_string()),
        }
    }
    Ok(())
}

fn parse_metadata(raw: &str) -> StoreResult<serde_json::Value> {
    let value: serde_json::Value =
        serde_json::from_str(raw).map_err(|_| "metadata must be valid JSON".to_string())?;
    check_metadata(&value)?;
    Ok(value)
}

fn parse_participants(raw: Option<&str>) -> StoreResult<serde_json::Value> {
    match raw {
        None => Ok(serde_json::Value::Array(vec![])),
        Some(s) => {
            let value: serde_json::Value =
                serde_json::from_str(s).map_err(|_| "participants must be valid JSON".to_string())?;
            check_participants(&value)?;
            Ok(value)
        }
    }
}

/// Relative path inside the app files dir. Never absolute, never escaping.
fn check_rel_path(value: &str) -> StoreResult<()> {
    if value.is_empty() {
        return Err("path must not be empty".to_string());
    }
    let path = Path::new(value);
    if path.is_absolute() || value.contains('\\') || value.starts_with('/') {
        return Err("path must be relative to the app files dir".to_string());
    }
    if path
        .components()
        .any(|c| matches!(c, std::path::Component::ParentDir | std::path::Component::RootDir))
    {
        return Err("path must not escape the app files dir".to_string());
    }
    Ok(())
}

/// Resolves a captured/zip path (absolute or files-dir-relative) to
/// `(absolute, rel_with_forward_slashes)`, refusing anything outside the
/// canonical files dir.
fn resolve_inside(files_dir: &Path, input: &str) -> StoreResult<(PathBuf, String)> {
    let base = files_dir
        .canonicalize()
        .map_err(|e| format!("files dir unavailable: {e}"))?;
    let candidate = if Path::new(input).is_absolute() {
        PathBuf::from(input)
    } else {
        if input.contains('\\') {
            return Err("path must be relative to the app files dir".to_string());
        }
        base.join(input)
    };
    let abs = candidate
        .canonicalize()
        .map_err(|_| "file not found inside the app files dir".to_string())?;
    let rel = abs
        .strip_prefix(&base)
        .map_err(|_| "file is outside the app files dir".to_string())?;
    let rel_str = rel
        .components()
        .map(|c| c.as_os_str().to_string_lossy().into_owned())
        .collect::<Vec<_>>()
        .join("/");
    check_rel_path(&rel_str)?;
    Ok((abs, rel_str))
}

/// Streams a file: returns `(sha256 hex, bytes)`. Never loads it whole.
fn hash_streaming(path: &Path) -> StoreResult<(String, u64)> {
    use sha2::{Digest, Sha256};
    let file = File::open(path).map_err(|e| format!("cannot read file: {e}"))?;
    let mut reader = BufReader::with_capacity(64 * 1024, file);
    let mut hasher = Sha256::new();
    let mut bytes: u64 = 0;
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = reader.read(&mut buf).map_err(|e| format!("cannot read file: {e}"))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        bytes += n as u64;
    }
    Ok((hex_of(&hasher.finalize()), bytes))
}

fn is_hex8(s: &str) -> bool {
    s.len() == 8 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

impl Store {
    pub fn open(db_path: &Path, files_dir: &Path) -> StoreResult<Self> {
        if let Some(parent) = db_path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|e| format!("cannot create data dir: {e}"))?;
        }
        std::fs::create_dir_all(files_dir)
            .map_err(|e| format!("cannot create files dir: {e}"))?;
        let mut conn = Connection::open(db_path).map_err(|e| format!("cannot open db: {e}"))?;
        conn.execute_batch("PRAGMA foreign_keys = ON")
            .map_err(|e| e.to_string())?;
        db::migrate(&mut conn)?;
        db::check_not_newer(&conn)?;
        Ok(Store {
            conn: Mutex::new(conn),
            files_dir: files_dir.to_path_buf(),
            cache_dir: Mutex::new(None),
        })
    }

    #[cfg(any(test, debug_assertions))]
    pub fn open_in_memory(files_dir: &Path) -> StoreResult<Self> {
        std::fs::create_dir_all(files_dir)
            .map_err(|e| format!("cannot create files dir: {e}"))?;
        let mut conn = Connection::open_in_memory().map_err(|e| format!("cannot open db: {e}"))?;
        conn.execute_batch("PRAGMA foreign_keys = ON")
            .map_err(|e| e.to_string())?;
        db::migrate(&mut conn)?;
        Ok(Store {
            conn: Mutex::new(conn),
            files_dir: files_dir.to_path_buf(),
            cache_dir: Mutex::new(None),
        })
    }

    /// Directory for export zips (`cache/export`). The store keeps it only
    /// to validate `record_export` and to count export zips in space used:
    /// T6 writes the package to the app cache dir, not to `files_dir`.
    pub fn set_cache_dir(&self, dir: &Path) {
        if let Ok(mut guard) = self.cache_dir.lock() {
            *guard = Some(dir.to_path_buf());
        }
    }

    pub fn files_dir(&self) -> PathBuf {
        self.files_dir.clone()
    }

    pub fn cache_dir(&self) -> Option<PathBuf> {
        self.cache_dir.lock().map(|g| g.clone()).unwrap_or(None)
    }

    pub fn get_batch(&self, id: &str) -> StoreResult<Batch> {
        let conn = self.conn.lock().map_err(lock_err)?;
        self.get_batch_locked(&conn, id)
    }

    // -- batches --------------------------------------------------------

    pub fn create_batch(&self, name: &str) -> StoreResult<Batch> {
        check_batch_name(name)?;
        let conn = self.conn.lock().map_err(lock_err)?;
        let batch = Batch {
            id: uuid::Uuid::new_v4().to_string(),
            name: name.to_string(),
            created_at: now_rfc3339(),
            renamed_at: None,
        };
        conn.execute(
            "INSERT INTO batches (id, name, created_at, renamed_at) VALUES (?1, ?2, ?3, NULL)",
            rusqlite::params![batch.id, batch.name, batch.created_at],
        )
        .map_err(|e| e.to_string())?;
        Ok(batch)
    }

    pub fn rename_batch(&self, id: &str, name: &str) -> StoreResult<Batch> {
        check_batch_name(name)?;
        let conn = self.conn.lock().map_err(lock_err)?;
        let renamed_at = now_rfc3339();
        let changed = conn
            .execute(
                "UPDATE batches SET name = ?1, renamed_at = ?2 WHERE id = ?3",
                rusqlite::params![name, renamed_at, id],
            )
            .map_err(|e| e.to_string())?;
        if changed == 0 {
            return Err("batch not found".to_string());
        }
        self.get_batch_locked(&conn, id)
    }

    pub fn list_batches(&self) -> StoreResult<Vec<BatchSummary>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let mut stmt = conn
            .prepare("SELECT id, name, created_at, renamed_at FROM batches ORDER BY created_at")
            .map_err(|e| e.to_string())?;
        let batches: Vec<Batch> = stmt
            .query_map([], |row| {
                Ok(Batch {
                    id: row.get(0)?,
                    name: row.get(1)?,
                    created_at: row.get(2)?,
                    renamed_at: row.get(3)?,
                })
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        let mut out = Vec::with_capacity(batches.len());
        for b in batches {
            let item_count: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM items WHERE batch_id = ?1 AND deleted = 0",
                    rusqlite::params![b.id],
                    |row| row.get(0),
                )
                .map_err(|e| e.to_string())?;
            let files_bytes: Option<i64> = conn
                .query_row(
                    "SELECT SUM(bytes) FROM files JOIN items ON items.id = files.item_id
                     WHERE items.batch_id = ?1 AND items.deleted = 0",
                    rusqlite::params![b.id],
                    |row| row.get(0),
                )
                .map_err(|e| e.to_string())?;
            let mut space = files_bytes.unwrap_or(0).max(0) as u64;
            // Export zips touching this batch count towards its space, so the
            // user sees what the batch really pins on disk.
            let mut stmt = conn
                .prepare(
                    "SELECT DISTINCT e.zip_rel_path FROM exports e
                     JOIN export_items ei ON ei.export_id = e.id
                     JOIN items i ON i.id = ei.item_id
                     WHERE i.batch_id = ?1",
                )
                .map_err(|e| e.to_string())?;
            let zips: Vec<String> = stmt
                .query_map(rusqlite::params![b.id], |row| row.get(0))
                .map_err(|e| e.to_string())?
                .collect::<Result<_, _>>()
                .map_err(|e| e.to_string())?;
            for zip in zips {
                let abs = self.files_dir.join(&zip);
                if let Ok(meta) = std::fs::metadata(&abs) {
                    space += meta.len();
                    continue;
                }
                // T6 packages live in cache/export; they pin the batch too.
                if let Some(cache) = self.cache_dir.lock().map(|g| g.clone()).unwrap_or(None) {
                    let cabs = cache.join(&zip);
                    if let Ok(meta) = std::fs::metadata(&cabs) {
                        space += meta.len();
                    }
                }
            }
            out.push(BatchSummary {
                id: b.id,
                name: b.name,
                created_at: b.created_at,
                renamed_at: b.renamed_at,
                item_count,
                space_bytes: space,
            });
        }
        Ok(out)
    }

    pub fn delete_batch(&self, id: &str) -> StoreResult<()> {
        // R7c R3-007: the tombstones go in one transaction, edit_state
        // and ocr_text rows included, so none outlive their batch.
        let mut conn = self.conn.lock().map_err(lock_err)?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        let exists: Option<String> = tx
            .query_row("SELECT id FROM batches WHERE id = ?1", rusqlite::params![id], |row| {
                row.get(0)
            })
            .optional()
            .map_err(|e| e.to_string())?;
        if exists.is_none() {
            return Err("batch not found".to_string());
        }
        let remaining: i64 = tx
            .query_row(
                "SELECT COUNT(*) FROM items WHERE batch_id = ?1 AND deleted = 0",
                rusqlite::params![id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?;
        if remaining > 0 {
            return Err("batch is not empty".to_string());
        }
        // Only tombstones remain: purge them (export rows keep their own
        // history via export_items, which reference item ids as plain text).
        tx.execute(
            "DELETE FROM markers WHERE item_id IN (SELECT id FROM items WHERE batch_id = ?1)",
            rusqlite::params![id],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM consent WHERE item_id IN (SELECT id FROM items WHERE batch_id = ?1)",
            rusqlite::params![id],
        )
        .map_err(|e| e.to_string())?;
        // Before the items go: every item-level row of this batch, plus
        // any row whose target is already gone (R7c R3-007). Page rows of
        // tombstoned items are unattributable — delete_item removed their
        // pages — so dangling pre-R7c rows are swept by reference: a
        // target named by no item and no page is garbage by definition.
        // T41 S6: the ocr_text sweep mirrors the edit_state sweep exactly.
        tx.execute(
            "DELETE FROM edit_state
             WHERE target_id IN (SELECT id FROM items WHERE batch_id = ?1)
             OR (target_id NOT IN (SELECT id FROM items)
                 AND target_id NOT IN (SELECT page_id FROM pages))",
            rusqlite::params![id],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM ocr_text
             WHERE target_id IN (SELECT id FROM items WHERE batch_id = ?1)
             OR (target_id NOT IN (SELECT id FROM items)
                 AND target_id NOT IN (SELECT page_id FROM pages))",
            rusqlite::params![id],
        )
        .map_err(|e| e.to_string())?;
        // T4 S5: transcripts die with their interview items.
        tx.execute(
            "DELETE FROM transcripts WHERE item_id IN (SELECT id FROM items WHERE batch_id = ?1)",
            rusqlite::params![id],
        )
        .map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM items WHERE batch_id = ?1", rusqlite::params![id])
            .map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM batches WHERE id = ?1", rusqlite::params![id])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    // -- items ----------------------------------------------------------

    #[allow(clippy::too_many_arguments)]
    pub fn create_item(
        &self,
        batch_id: &str,
        item_type: &str,
        captured_at: &str,
        metadata_json: &str,
        participants_json: Option<&str>,
        provisional_json: Option<&str>,
    ) -> StoreResult<ItemDetail> {
        if !matches!(item_type, "document" | "photo" | "interview") {
            return Err("type must be document|photo|interview".to_string());
        }
        check_captured_at(captured_at)?;
        let provisional = check_provisional(item_type, &parse_provisional(provisional_json)?)?;
        if !matches!(item_type, "interview") {
            if let Some(raw) = participants_json {
                let value: serde_json::Value = serde_json::from_str(raw)
                    .map_err(|_| "participants must be valid JSON".to_string())?;
                match value {
                    serde_json::Value::Array(ref items) if items.is_empty() => {}
                    _ => return Err("participants are interview-only".to_string()),
                }
            }
        }
        let participants = parse_participants(participants_json)?;
        if matches!(item_type, "interview") {
            check_participants(&participants)?;
        }
        // The counter, the insert and the interview consent row move in one
        // transaction: a numbered title is never assigned twice and a crash
        // never leaves a consumed number without its item (R6 S6a).
        let mut conn = self.conn.lock().map_err(lock_err)?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        let batch: Option<String> = tx
            .query_row(
                "SELECT id FROM batches WHERE id = ?1",
                rusqlite::params![batch_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if batch.is_none() {
            return Err("batch not found".to_string());
        }
        let mut metadata: serde_json::Value = serde_json::from_str(metadata_json)
            .map_err(|_| "metadata must be valid JSON".to_string())?;
        let obj = metadata
            .as_object_mut()
            .ok_or_else(|| "metadata must be a JSON object".to_string())?;
        let missing_title = match obj.get("title") {
            Some(serde_json::Value::String(t)) => t.trim().is_empty(),
            _ => true,
        };
        if missing_title {
            // A new capture starts with a numbered title so the user can
            // shoot first and fill the ficha later; the manifest still
            // gets a title. The per-type counter is global on the phone
            // and never reused, even when items are deleted.
            let lang: String = tx
                .query_row("SELECT value FROM settings WHERE key = 'language'", [], |row| {
                    row.get(0)
                })
                .optional()
                .map_err(|e| e.to_string())?
                .unwrap_or_else(|| "es".to_string());
            let key = title_counter_key(item_type);
            // A1 robust read: a non-numeric stored value (legacy/corrupt
            // row) parses to 0, and the highest existing numbered title
            // of this type wins over a stale counter either way.
            let base = numbered_title_base(item_type, &lang);
            let stored: Option<String> = tx
                .query_row(
                    "SELECT value FROM settings WHERE key = ?1",
                    rusqlite::params![key],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            let counter = stored
                .as_deref()
                .and_then(|raw| raw.trim().parse::<i64>().ok())
                .unwrap_or(0)
                .clamp(0, MAX_TITLE_NUMBER);
            let existing = highest_numbered_title(&tx, item_type, base)?;
            let next = counter
                .max(existing)
                .checked_add(1)
                .filter(|n| *n <= MAX_TITLE_NUMBER)
                .ok_or_else(|| "title counter exhausted".to_string())?;
            tx.execute(
                "INSERT INTO settings (key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                rusqlite::params![key, next.to_string()],
            )
            .map_err(|e| e.to_string())?;
            obj.insert(
                "title".to_string(),
                serde_json::Value::String(format!("{} {:05}", base, next)),
            );
        }
        check_metadata(&metadata)?;
        let id = uuid::Uuid::new_v4().to_string();
        let created_at = now_rfc3339();
        let provisional_json = serde_json::to_string(&provisional).map_err(|e| e.to_string())?;
        tx.execute(
            "INSERT INTO items (id, batch_id, type, revision, captured_at, metadata_json,
                                participants_json, provisional_json, deleted, created_at)
             VALUES (?1, ?2, ?3, 1, ?4, ?5, ?6, ?7, 0, ?8)",
            rusqlite::params![
                id,
                batch_id,
                item_type,
                captured_at,
                metadata.to_string(),
                participants.to_string(),
                provisional_json,
                created_at
            ],
        )
        .map_err(|e| e.to_string())?;
        if matches!(item_type, "interview") {
            // Snapshot the current consent formula so the package carries the
            // exact text that was read on site, even if Ajustes change later.
            let formula: String = tx
                .query_row(
                    "SELECT value FROM settings WHERE key = 'consent.formula'",
                    [],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?
                .unwrap_or_default();
            let formula_version: i64 = tx
                .query_row(
                    "SELECT CAST(value AS INTEGER) FROM settings WHERE key = 'consent.formula_version'",
                    [],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?
                .unwrap_or(1);
            tx.execute(
                "INSERT INTO consent (item_id, status, start_ms, end_ms, marked_later,
                                      marked_by, marked_at, formula, formula_version,
                                      allow_transcription_service, allow_cloud_storage)
                 VALUES (?1, 'pending', 0, NULL, 0, NULL, NULL, ?2, ?3, 0, 0)",
                rusqlite::params![id, formula, formula_version.max(1)],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        drop(conn);
        self.get_item(&id)
    }

    pub fn get_item(&self, id: &str) -> StoreResult<ItemDetail> {
        let conn = self.conn.lock().map_err(lock_err)?;
        self.get_item_locked(&conn, id)
    }

    pub fn list_items(&self, batch_id: &str) -> StoreResult<Vec<ItemSummary>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let batch: Option<String> = conn
            .query_row(
                "SELECT id FROM batches WHERE id = ?1",
                rusqlite::params![batch_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if batch.is_none() {
            return Err("batch not found".to_string());
        }
        let mut stmt = conn
            .prepare(
                "SELECT id, type, revision, captured_at, metadata_json FROM items
                 WHERE batch_id = ?1 AND deleted = 0 ORDER BY captured_at",
            )
            .map_err(|e| e.to_string())?;
        let rows: Vec<(String, String, i64, String, String)> = stmt
            .query_map(rusqlite::params![batch_id], |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?))
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        let mut out = Vec::with_capacity(rows.len());
        for (id, item_type, revision, captured_at, metadata_json) in rows {
            let title = title_of(&metadata_json);
            let consent_status: Option<String> = conn
                .query_row(
                    "SELECT status FROM consent WHERE item_id = ?1",
                    rusqlite::params![id],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            let files_bytes: Option<i64> = conn
                .query_row(
                    "SELECT SUM(bytes) FROM files WHERE item_id = ?1",
                    rusqlite::params![id],
                    |row| row.get(0),
                )
                .map_err(|e| e.to_string())?;
            let exportable = is_exportable(&item_type, consent_status.as_deref());
            out.push(ItemSummary {
                id: id.clone(),
                batch_id: batch_id.to_string(),
                item_type,
                revision,
                captured_at,
                title,
                consent_status,
                files_bytes: files_bytes.unwrap_or(0).max(0) as u64,
                exportable,
            });
        }
        Ok(out)
    }

    pub fn update_ficha(
        &self,
        item_id: &str,
        metadata_json: Option<&str>,
        participants_json: Option<&str>,
        clear_provisional_json: Option<&str>,
    ) -> StoreResult<ItemDetail> {
        if metadata_json.is_none()
            && participants_json.is_none()
            && clear_provisional_json.is_none()
        {
            return Err("nothing to update".to_string());
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        let (item_type, deleted, stored_metadata, stored_provisional): (String, i64, String, String) =
            conn.query_row(
                "SELECT type, deleted, metadata_json, provisional_json FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        let mut provisional = provisional_of(&stored_provisional);
        // Explicit confirms («Confirmar» without editing): the value stays,
        // the mark goes (R6 S6c).
        let clear = check_provisional(&item_type, &parse_provisional(clear_provisional_json)?)?;
        if let Some(raw) = metadata_json {
            let value = parse_metadata(raw)?;
            // Editing a marked field clears its mark too: compare against
            // the stored ficha so the UI cannot forget the confirm path.
            let stored: serde_json::Value = serde_json::from_str(&stored_metadata)
                .unwrap_or(serde_json::Value::Null);
            let edited: Vec<String> = provisional
                .iter()
                .filter(|field| stored.get(field) != value.get(field))
                .cloned()
                .collect();
            for field in edited.into_iter().chain(clear.clone()) {
                provisional.retain(|marked| marked != &field);
            }
            let provisional_json =
                serde_json::to_string(&provisional).map_err(|e| e.to_string())?;
            conn.execute(
                "UPDATE items SET metadata_json = ?1, provisional_json = ?2 WHERE id = ?3",
                rusqlite::params![value.to_string(), provisional_json, item_id],
            )
            .map_err(|e| e.to_string())?;
        } else if !clear.is_empty() {
            for field in &clear {
                provisional.retain(|marked| marked != field);
            }
            let provisional_json =
                serde_json::to_string(&provisional).map_err(|e| e.to_string())?;
            conn.execute(
                "UPDATE items SET provisional_json = ?1 WHERE id = ?2",
                rusqlite::params![provisional_json, item_id],
            )
            .map_err(|e| e.to_string())?;
        }
        if let Some(raw) = participants_json {
            if !matches!(item_type.as_str(), "interview") {
                return Err("participants are interview-only".to_string());
            }
            let value = parse_participants(Some(raw))?;
            conn.execute(
                "UPDATE items SET participants_json = ?1 WHERE id = ?2",
                rusqlite::params![value.to_string(), item_id],
            )
            .map_err(|e| e.to_string())?;
        }
        bump_revision(&conn, item_id)?;
        drop(conn);
        self.get_item(item_id)
    }

    pub fn delete_item(&self, item_id: &str) -> StoreResult<()> {
        // R7c R3-007: files, pages and every edit_state and ocr_text row of
        // the item (their own plus their pages') go in one transaction, so
        // no edit_state or ocr_text row ever outlives its item.
        let mut conn = self.conn.lock().map_err(lock_err)?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        let deleted: Option<i64> = tx
            .query_row(
                "SELECT deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if deleted.is_none() {
            return Err("item not found".to_string());
        }
        // Remove the bytes from disk (best effort) with their rows.
        let rels: Vec<String> = tx
            .prepare("SELECT rel_path FROM files WHERE item_id = ?1")
            .map_err(|e| e.to_string())?
            .query_map(rusqlite::params![item_id], |row| row.get(0))
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        for rel in &rels {
            // T32 S6 (JD-A-009): never unlink bytes another item's row
            // still references (a wrongly shared interview recording).
            let shared: i64 = tx
                .query_row(
                    "SELECT COUNT(*) FROM files WHERE rel_path = ?1 AND item_id != ?2",
                    rusqlite::params![rel, item_id],
                    |row| row.get(0),
                )
                .map_err(|e| e.to_string())?;
            if shared > 0 {
                continue;
            }
            let abs = self.files_dir.join(rel);
            if abs.is_file() {
                let _ = std::fs::remove_file(&abs);
            }
        }
        tx.execute("DELETE FROM files WHERE item_id = ?1", rusqlite::params![item_id])
            .map_err(|e| e.to_string())?;
        // Before the pages go: the item-level row plus every page row.
        // T41 S6: the ocr_text sweep mirrors the edit_state sweep exactly.
        tx.execute(
            "DELETE FROM edit_state WHERE target_id = ?1
             OR target_id IN (SELECT page_id FROM pages WHERE item_id = ?1)",
            rusqlite::params![item_id],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM ocr_text WHERE target_id = ?1
             OR target_id IN (SELECT page_id FROM pages WHERE item_id = ?1)",
            rusqlite::params![item_id],
        )
        .map_err(|e| e.to_string())?;
        // T4 S5: the interview transcript dies with its item.
        tx.execute(
            "DELETE FROM transcripts WHERE item_id = ?1",
            rusqlite::params![item_id],
        )
        .map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM pages WHERE item_id = ?1", rusqlite::params![item_id])
            .map_err(|e| e.to_string())?;
        tx.execute(
            "UPDATE items SET deleted = 1 WHERE id = ?1",
            rusqlite::params![item_id],
        )
        .map_err(|e| e.to_string())?;
        bump_revision(&tx, item_id)?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    /// R10 S10 «Mover a otro lote»: reassigns the item to another batch.
    /// Only `items.batch_id` changes, in one transaction with the revision
    /// bump, so a failure leaves the item exactly where it was.
    ///
    /// Storage layout decision: file paths are NOT batch-scoped. Every
    /// `files.rel_path` is relative to the app files dir root (see
    /// `resolve_inside`), with no batch prefix anywhere, and pages/files
    /// rows key to `item_id`/`page_id` — never to the batch. The rows
    /// therefore move with the item untouched: no bytes are copied and
    /// nothing on disk changes. Export history is keyed by `item_id`
    /// (`export_items`), so it follows the item automatically; `list_exports`
    /// resolves the batch through the item's current `batch_id`, which
    /// means the record now shows under the target batch. The revision
    /// bump keeps `bulk_delete_candidates` consistent: an item exported
    /// before the move no longer sits at the exported revision.
    pub fn move_item(&self, item_id: &str, target_batch_id: &str) -> StoreResult<ItemDetail> {
        let mut conn = self.conn.lock().map_err(lock_err)?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        let (batch_id, deleted): (String, i64) = tx
            .query_row(
                "SELECT batch_id, deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        let target: Option<String> = tx
            .query_row(
                "SELECT id FROM batches WHERE id = ?1",
                rusqlite::params![target_batch_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if target.is_none() {
            return Err("batch not found".to_string());
        }
        if batch_id == target_batch_id {
            return Err("item is already in that batch".to_string());
        }
        tx.execute(
            "UPDATE items SET batch_id = ?1 WHERE id = ?2",
            rusqlite::params![target_batch_id, item_id],
        )
        .map_err(|e| e.to_string())?;
        bump_revision(&tx, item_id)?;
        tx.commit().map_err(|e| e.to_string())?;
        drop(conn);
        self.get_item(item_id)
    }

    // -- pages ----------------------------------------------------------

    pub fn add_page(&self, item_id: &str, original_src_path: &str) -> StoreResult<PageDetail> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let (item_type, deleted): (String, i64) = conn
            .query_row(
                "SELECT type, deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        if item_type != "document" {
            return Err("only documents take pages".to_string());
        }
        let position: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM pages WHERE item_id = ?1",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?;
        let page_id = uuid::Uuid::new_v4().to_string();
        let created_at = now_rfc3339();
        conn.execute(
            "INSERT INTO pages (page_id, item_id, position, created_at) VALUES (?1, ?2, ?3, ?4)",
            rusqlite::params![page_id, item_id, position, created_at],
        )
        .map_err(|e| e.to_string())?;
        self.register_original_locked(&conn, item_id, &page_id, original_src_path, None)?;
        bump_revision(&conn, item_id)?;
        self.get_page_locked(&conn, &page_id)
    }

    pub fn add_edited(
        &self,
        page_id: &str,
        edited_src_path: &str,
        filter: Option<String>,
    ) -> StoreResult<FileRow> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let (item_id, deleted): (String, i64) = conn
            .query_row(
                "SELECT items.id, items.deleted FROM pages JOIN items ON items.id = pages.item_id
                 WHERE pages.page_id = ?1",
                rusqlite::params![page_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "page not found".to_string())?;
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        let filter = normalize_edit_filter(filter)?;
        let row = self.register_edited_locked(&conn, &item_id, page_id, edited_src_path, &filter)?;
        bump_revision(&conn, &item_id)?;
        Ok(row)
    }

    pub fn reorder_pages(
        &self,
        item_id: &str,
        ordered_page_ids: Vec<String>,
    ) -> StoreResult<Vec<PageDetail>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let exists: Option<i64> = conn
            .query_row(
                "SELECT deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        match exists {
            None => return Err("item not found".to_string()),
            Some(1) => return Err("item is deleted".to_string()),
            _ => {}
        }
        let mut stmt = conn
            .prepare("SELECT page_id FROM pages WHERE item_id = ?1 ORDER BY position")
            .map_err(|e| e.to_string())?;
        let current: Vec<String> = stmt
            .query_map(rusqlite::params![item_id], |row| row.get(0))
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        if current.is_empty() {
            return Err("item has no pages".to_string());
        }
        let current_set: HashSet<&str> = current.iter().map(|s| s.as_str()).collect();
        let given_set: HashSet<&str> = ordered_page_ids.iter().map(|s| s.as_str()).collect();
        if current_set != given_set || ordered_page_ids.len() != current.len() {
            return Err("reorder must list every page exactly once".to_string());
        }
        for (position, page_id) in ordered_page_ids.iter().enumerate() {
            conn.execute(
                "UPDATE pages SET position = ?1 WHERE page_id = ?2",
                rusqlite::params![position as i64, page_id],
            )
            .map_err(|e| e.to_string())?;
        }
        bump_revision(&conn, item_id)?;
        self.list_pages_locked(&conn, item_id)
    }

    pub fn delete_page(&self, page_id: &str) -> StoreResult<()> {
        // R7c R3-007: the page, its files and its edit_state and ocr_text
        // rows go in one transaction, so no edit_state or ocr_text row
        // ever outlives its page.
        let mut conn = self.conn.lock().map_err(lock_err)?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        let (item_id, deleted): (String, i64) = tx
            .query_row(
                "SELECT items.id, items.deleted FROM pages JOIN items ON items.id = pages.item_id
                 WHERE pages.page_id = ?1",
                rusqlite::params![page_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "page not found".to_string())?;
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        let remaining: i64 = tx
            .query_row(
                "SELECT COUNT(*) FROM pages WHERE item_id = ?1",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?;
        if remaining <= 1 {
            return Err("a document keeps at least one page".to_string());
        }
        self.remove_page_files_locked(&tx, page_id)?;
        // T41 S6: the ocr_text row dies with its page, like edit_state.
        tx.execute(
            "DELETE FROM edit_state WHERE target_id = ?1",
            rusqlite::params![page_id],
        )
        .map_err(|e| e.to_string())?;
        tx.execute(
            "DELETE FROM ocr_text WHERE target_id = ?1",
            rusqlite::params![page_id],
        )
        .map_err(|e| e.to_string())?;
        tx.execute("DELETE FROM pages WHERE page_id = ?1", rusqlite::params![page_id])
            .map_err(|e| e.to_string())?;
        densify_positions(&tx, &item_id)?;
        bump_revision(&tx, &item_id)?;
        tx.commit().map_err(|e| e.to_string())?;
        Ok(())
    }

    // -- edit state (R7a S7) --------------------------------------------
    // Phone-local edit params for one page (documents) or one photo item:
    // the JSON the editor was last saved with, so reopening restores the
    // rotation, straighten, crop/quad and filter. Never enters the export
    // manifest, so storing or clearing it never bumps the item revision.
    pub fn set_edit_state(&self, target_id: &str, edit_json: &str) -> StoreResult<()> {
        if target_id.trim().is_empty() {
            return Err("edit state needs its target".to_string());
        }
        let parsed: serde_json::Value = serde_json::from_str(edit_json)
            .map_err(|_| "edit params must be a JSON object".to_string())?;
        if !parsed.is_object() {
            return Err("edit params must be a JSON object".to_string());
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.execute(
            "INSERT INTO edit_state (target_id, edit_json, updated_at) VALUES (?1, ?2, ?3)
             ON CONFLICT(target_id) DO UPDATE SET edit_json = excluded.edit_json,
             updated_at = excluded.updated_at",
            rusqlite::params![target_id, edit_json, now_rfc3339()],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn get_edit_state(&self, target_id: &str) -> StoreResult<Option<String>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.query_row(
            "SELECT edit_json FROM edit_state WHERE target_id = ?1",
            rusqlite::params![target_id],
            |row| row.get(0),
        )
        .optional()
        .map_err(|e| e.to_string())
    }

    pub fn clear_edit_state(&self, target_id: &str) -> StoreResult<()> {
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.execute(
            "DELETE FROM edit_state WHERE target_id = ?1",
            rusqlite::params![target_id],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // -- OCR text (T41 S6, export T45 S6) -------------------------------
    // Phone-local recognized text for one page (documents) or one photo
    // item: the text plus the model that produced it, so the UI can show
    // the text with its model and re-recognize on demand. T45 S6 exports
    // it as optional `recognized_text` (package) and .txt siblings (PC),
    // so storing or clearing it still never bumps the item revision, and
    // the row dies with its page/item/batch.
    // Boundary validation mirrors the existing commands: an empty
    // target or model field is rejected. The text itself has no length
    // cap (a page holds arbitrary content — the edit_json precedent has
    // none either) and may be empty (a blank page recognizes nothing).
    pub fn set_ocr_text(
        &self,
        target_id: &str,
        text: &str,
        model_id: &str,
        model_version: &str,
        model_sha256: &str,
        keep_model_id: Option<&str>,
    ) -> StoreResult<bool> {
        if target_id.trim().is_empty() {
            return Err("ocr text needs its target".to_string());
        }
        if model_id.trim().is_empty() {
            return Err("ocr model id is required".to_string());
        }
        if model_version.trim().is_empty() {
            return Err("ocr model version is required".to_string());
        }
        if model_sha256.trim().is_empty() {
            return Err("ocr model sha256 is required".to_string());
        }
        if let Some(keep) = keep_model_id {
            if keep.trim().is_empty() {
                return Err("ocr keep model id is required".to_string());
            }
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        if let Some(keep) = keep_model_id {
            // B1 S6 conditional + atomic: only auto writes pass keep="ocr".
            // New rows insert; existing rows update unless their model is
            // the kept one. changes()==0 means "skipped by keep".
            let changed = conn.execute(
                "INSERT INTO ocr_text (target_id, text, model_id, model_version, model_sha256, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(target_id) DO UPDATE SET text = excluded.text,
             model_id = excluded.model_id, model_version = excluded.model_version,
             model_sha256 = excluded.model_sha256, updated_at = excluded.updated_at
             WHERE ocr_text.model_id <> ?7",
                rusqlite::params![target_id, text, model_id, model_version, model_sha256, now_rfc3339(), keep],
            )
            .map_err(|e| e.to_string())?;
            Ok(changed > 0)
        } else {
            conn.execute(
                "INSERT INTO ocr_text (target_id, text, model_id, model_version, model_sha256, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(target_id) DO UPDATE SET text = excluded.text,
             model_id = excluded.model_id, model_version = excluded.model_version,
             model_sha256 = excluded.model_sha256, updated_at = excluded.updated_at",
                rusqlite::params![target_id, text, model_id, model_version, model_sha256, now_rfc3339()],
            )
            .map_err(|e| e.to_string())?;
            Ok(true)
        }
    }

    pub fn get_ocr_text(&self, target_id: &str) -> StoreResult<Option<OcrText>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.query_row(
            "SELECT target_id, text, model_id, model_version, model_sha256, updated_at
             FROM ocr_text WHERE target_id = ?1",
            rusqlite::params![target_id],
            |row| {
                Ok(OcrText {
                    target_id: row.get(0)?,
                    text: row.get(1)?,
                    model_id: row.get(2)?,
                    model_version: row.get(3)?,
                    model_sha256: row.get(4)?,
                    updated_at: row.get(5)?,
                })
            },
        )
        .optional()
        .map_err(|e| e.to_string())
    }

    pub fn clear_ocr_text(&self, target_id: &str) -> StoreResult<()> {
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.execute(
            "DELETE FROM ocr_text WHERE target_id = ?1",
            rusqlite::params![target_id],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    /// R13 S7 bulk read for the «Texto» chip: every page id of the
    /// batch's document items plus every photo item id that has an
    /// `ocr_text` row, with the recognizing model. Read-only (no
    /// revision bump), one query: `pages` join their items for the
    /// document side, photo items match by id. Deleted items never
    /// match; a stray item-level row on a document matches neither
    /// side and stays invisible, like in the export manifest.
    pub fn list_ocr_targets(&self, batch_id: &str) -> StoreResult<Vec<OcrTarget>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let batch: Option<String> = conn
            .query_row(
                "SELECT id FROM batches WHERE id = ?1",
                rusqlite::params![batch_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if batch.is_none() {
            return Err("batch not found".to_string());
        }
        let mut stmt = conn
            .prepare(
                "SELECT target_id, model_id FROM ocr_text
                 WHERE EXISTS (
                     SELECT 1 FROM pages JOIN items ON items.id = pages.item_id
                     WHERE pages.page_id = ocr_text.target_id
                     AND items.batch_id = ?1 AND items.deleted = 0 AND items.type = 'document'
                 ) OR EXISTS (
                     SELECT 1 FROM items
                     WHERE items.id = ocr_text.target_id
                     AND items.batch_id = ?1 AND items.deleted = 0 AND items.type = 'photo'
                 )
                 ORDER BY target_id",
            )
            .map_err(|e| e.to_string())?;
        let rows: Vec<OcrTarget> = stmt
            .query_map(rusqlite::params![batch_id], |row| {
                Ok(OcrTarget {
                    target_id: row.get(0)?,
                    model_id: row.get(1)?,
                })
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        Ok(rows)
    }

    // -- Interview transcripts (T4 S5, export S7) ------------------------
    // One phone-local transcript per interview item: sorted, non-overlapping
    // segments plus every model used, whether speakers were separated, and
    // timestamps. Like `ocr_text`, storing or clearing it never bumps the
    // item revision and never enters the item digest; the row dies with
    // its item/batch. `set` replaces atomically (keeping the first
    // `created_at`, refreshing `updated_at`). Bounds mirror the existing
    // audio rules: 0 <= start < end <= duration + MARKER_OVERRUN tolerance.
    // T4 S5: one sha256 per model file, `+`-joined in catalog file order
    // (Moonshine ships 6 files). Same shape as `recognized_text`
    // `model_sha256`: `^[0-9a-f]{64}(\+[0-9a-f]{64})*$`.
    fn check_transcript_sha256(sha: &str) -> bool {
        if sha.is_empty() {
            return false;
        }
        sha.split('+').all(|part| {
            part.len() == 64
                && part.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
        })
    }

    fn validate_transcript_segments(
        segments: &[TranscriptSegment],
        models: &[TranscriptModel],
        diarized: bool,
        duration_ms: i64,
    ) -> StoreResult<(Vec<TranscriptSegment>, Vec<TranscriptModel>)> {
        if segments.is_empty() {
            return Err("transcript needs at least one segment".to_string());
        }
        if segments.len() > MAX_TRANSCRIPT_SEGMENTS {
            return Err("transcript has too many segments".to_string());
        }
        if models.is_empty() {
            return Err("transcript needs at least one model".to_string());
        }
        if models.len() > MAX_TRANSCRIPT_MODELS {
            return Err("transcript has too many models".to_string());
        }
        let limit = duration_ms + MARKER_OVERRUN_TOLERANCE_MS;
        let mut clean_segments = Vec::with_capacity(segments.len());
        for seg in segments {
            if seg.start_ms < 0 || seg.end_ms <= seg.start_ms {
                return Err("transcript segment needs 0 <= start < end".to_string());
            }
            if seg.start_ms > limit || seg.end_ms > limit {
                return Err("transcript segment is past the audio".to_string());
            }
            let text = seg.text.trim();
            if text.is_empty() {
                return Err("transcript segment text is required".to_string());
            }
            if text.chars().count() > MAX_TRANSCRIPT_TEXT_CHARS {
                return Err("transcript segment text is too long".to_string());
            }
            let speaker = match &seg.speaker {
                Some(raw) => {
                    let label = raw.trim();
                    if label.is_empty() {
                        return Err("transcript speaker is empty".to_string());
                    }
                    if label.chars().count() > MAX_TRANSCRIPT_SPEAKER_CHARS {
                        return Err("transcript speaker is too long".to_string());
                    }
                    // R1-001: control characters (Cc) in a speaker label
                    // used to reach storage and transcripción.txt verbatim;
                    // reject them at the door (the PC export still sanitizes
                    // whatever old rows hold).
                    if label.chars().any(|c| c.is_control()) {
                        return Err(
                            "transcript speaker has control characters".to_string()
                        );
                    }
                    Some(label.to_string())
                }
                None => None,
            };
            if !diarized && speaker.is_some() {
                return Err("transcript speaker needs diarized".to_string());
            }
            if diarized && speaker.is_none() {
                return Err("transcript speaker is required when diarized".to_string());
            }
            clean_segments.push(TranscriptSegment {
                start_ms: seg.start_ms,
                end_ms: seg.end_ms,
                text: text.to_string(),
                speaker,
            });
        }
        // Sorted by start (then end) and non-overlapping in that order.
        for i in 1..clean_segments.len() {
            let prev = &clean_segments[i - 1];
            let cur = &clean_segments[i];
            let ordered = cur.start_ms > prev.start_ms
                || (cur.start_ms == prev.start_ms && cur.end_ms > prev.end_ms);
            if !ordered {
                return Err("transcript segments must be sorted".to_string());
            }
            if cur.start_ms < prev.end_ms {
                return Err("transcript segments must not overlap".to_string());
            }
        }
        let mut clean_models = Vec::with_capacity(models.len());
        for m in models {
            let id = m.model_id.trim();
            if id.is_empty() {
                return Err("transcript model id is required".to_string());
            }
            if id.chars().count() > 200 {
                return Err("transcript model id is too long".to_string());
            }
            let version = m.model_version.trim();
            if version.is_empty() {
                return Err("transcript model version is required".to_string());
            }
            if version.chars().count() > 200 {
                return Err("transcript model version is too long".to_string());
            }
            let sha = m.model_sha256.trim();
            if !Self::check_transcript_sha256(sha) {
                return Err(
                    "transcript model sha256 must be 64 lowercase hex (+-joined)".to_string(),
                );
            }
            clean_models.push(TranscriptModel {
                model_id: id.to_string(),
                model_version: version.to_string(),
                model_sha256: sha.to_string(),
            });
        }
        Ok((clean_segments, clean_models))
    }

    pub fn set_transcript(
        &self,
        item_id: &str,
        segments: Vec<TranscriptSegment>,
        models: Vec<TranscriptModel>,
        diarized: bool,
    ) -> StoreResult<Transcript> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let (item_type, deleted): (String, i64) = conn
            .query_row(
                "SELECT type, deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        if item_type != "interview" {
            return Err("transcript is interview-only".to_string());
        }
        let duration_opt: Option<Option<i64>> = conn
            .query_row(
                "SELECT duration_ms FROM files WHERE item_id = ?1 AND role = 'audio'",
                rusqlite::params![item_id],
                |row| row.get::<_, Option<i64>>(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        let duration = match duration_opt {
            None => return Err("interview has no audio".to_string()),
            Some(None) => return Err("audio duration unknown".to_string()),
            Some(Some(d)) => d,
        };
        let (clean_segments, clean_models) =
            Self::validate_transcript_segments(&segments, &models, diarized, duration)?;
        let segments_json =
            serde_json::to_string(&clean_segments).map_err(|e| e.to_string())?;
        let models_json = serde_json::to_string(&clean_models).map_err(|e| e.to_string())?;
        let existing_created: Option<String> = conn
            .query_row(
                "SELECT created_at FROM transcripts WHERE item_id = ?1",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        let now = now_rfc3339();
        let created = existing_created.unwrap_or_else(|| now.clone());
        conn.execute(
            "INSERT INTO transcripts (item_id, segments_json, models_json, diarized, created_at, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6)
             ON CONFLICT(item_id) DO UPDATE SET segments_json = excluded.segments_json,
             models_json = excluded.models_json, diarized = excluded.diarized,
             updated_at = excluded.updated_at",
            rusqlite::params![item_id, segments_json, models_json, diarized as i64, created, now],
        )
        .map_err(|e| e.to_string())?;
        Ok(Transcript {
            item_id: item_id.to_string(),
            segments: clean_segments,
            models: clean_models,
            diarized,
            created_at: created,
            updated_at: now,
        })
    }

    pub fn get_transcript(&self, item_id: &str) -> StoreResult<Option<Transcript>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let row: Option<(String, String, i64, String, String)> = conn
            .query_row(
                "SELECT segments_json, models_json, diarized, created_at, updated_at
                 FROM transcripts WHERE item_id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        let Some((segments_json, models_json, diarized, created_at, updated_at)) = row else {
            return Ok(None);
        };
        let segments: Vec<TranscriptSegment> =
            serde_json::from_str(&segments_json).map_err(|e| e.to_string())?;
        let models: Vec<TranscriptModel> =
            serde_json::from_str(&models_json).map_err(|e| e.to_string())?;
        Ok(Some(Transcript {
            item_id: item_id.to_string(),
            segments,
            models,
            diarized: diarized != 0,
            created_at,
            updated_at,
        }))
    }

    pub fn clear_transcript(&self, item_id: &str) -> StoreResult<()> {
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.execute(
            "DELETE FROM transcripts WHERE item_id = ?1",
            rusqlite::params![item_id],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    /// «Restablecer» for a document page: drops the page's edited file
    /// with its bytes and its stored params, leaving the original
    /// untouched. Bumps the revision exactly once, and only when an
    /// edited file actually existed; without one it still clears the
    /// params and reports `false`.
    ///
    /// R7c R3-006: the row deletes, the `edit_state` clear and the
    /// revision bump commit in ONE transaction; the files unlink only
    /// after the commit. An orphan file on disk is safer than a row
    /// pointing at a missing file, so unlink errors are logged and
    /// ignored — they never fail the reset.
    pub fn remove_page_edited(&self, page_id: &str) -> StoreResult<bool> {
        let (rels, removed) = {
            let mut conn = self.conn.lock().map_err(lock_err)?;
            let tx = conn.transaction().map_err(|e| e.to_string())?;
            let (item_id, deleted): (String, i64) = tx
                .query_row(
                    "SELECT items.id, items.deleted FROM pages JOIN items ON items.id = pages.item_id
                     WHERE pages.page_id = ?1",
                    rusqlite::params![page_id],
                    |row| Ok((row.get(0)?, row.get(1)?)),
                )
                .optional()
                .map_err(|e| e.to_string())?
                .ok_or_else(|| "page not found".to_string())?;
            if deleted != 0 {
                return Err("item is deleted".to_string());
            }
            let rels: Vec<String> = tx
                .prepare("SELECT rel_path FROM files WHERE page_id = ?1 AND role = 'edited'")
                .map_err(|e| e.to_string())?
                .query_map(rusqlite::params![page_id], |row| row.get(0))
                .map_err(|e| e.to_string())?
                .collect::<Result<_, _>>()
                .map_err(|e| e.to_string())?;
            let removed = tx
                .execute(
                    "DELETE FROM files WHERE page_id = ?1 AND role = 'edited'",
                    rusqlite::params![page_id],
                )
                .map_err(|e| e.to_string())?;
            tx.execute(
                "DELETE FROM edit_state WHERE target_id = ?1",
                rusqlite::params![page_id],
            )
            .map_err(|e| e.to_string())?;
            if removed > 0 {
                bump_revision(&tx, &item_id)?;
            }
            tx.commit().map_err(|e| e.to_string())?;
            (rels, removed)
        };
        for rel in &rels {
            let abs = self.files_dir.join(rel);
            if abs.is_file() {
                if let Err(e) = std::fs::remove_file(&abs) {
                    eprintln!("remove_page_edited: cannot unlink {rel}: {e}");
                }
            }
        }
        Ok(removed > 0)
    }

    /// «Restablecer» for a photo item: same contract as
    /// `remove_page_edited`, scoped to the item-level edited file
    /// (`page_id IS NULL`). Document pages are never touched here.
    /// Same R7c R3-006 ordering: rows + revision commit first, files
    /// unlink after; unlink errors are logged and ignored.
    pub fn remove_photo_edited(&self, item_id: &str) -> StoreResult<bool> {
        let (rels, removed) = {
            let mut conn = self.conn.lock().map_err(lock_err)?;
            let tx = conn.transaction().map_err(|e| e.to_string())?;
            let deleted: i64 = tx
                .query_row(
                    "SELECT deleted FROM items WHERE id = ?1",
                    rusqlite::params![item_id],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?
                .ok_or_else(|| "item not found".to_string())?;
            if deleted != 0 {
                return Err("item is deleted".to_string());
            }
            let rels: Vec<String> = tx
                .prepare(
                    "SELECT rel_path FROM files WHERE item_id = ?1 AND page_id IS NULL AND role = 'edited'"
                )
                .map_err(|e| e.to_string())?
                .query_map(rusqlite::params![item_id], |row| row.get(0))
                .map_err(|e| e.to_string())?
                .collect::<Result<_, _>>()
                .map_err(|e| e.to_string())?;
            let removed = tx
                .execute(
                    "DELETE FROM files WHERE item_id = ?1 AND page_id IS NULL AND role = 'edited'",
                    rusqlite::params![item_id],
                )
                .map_err(|e| e.to_string())?;
            tx.execute(
                "DELETE FROM edit_state WHERE target_id = ?1",
                rusqlite::params![item_id],
            )
            .map_err(|e| e.to_string())?;
            if removed > 0 {
                bump_revision(&tx, item_id)?;
            }
            tx.commit().map_err(|e| e.to_string())?;
            (rels, removed)
        };
        for rel in &rels {
            let abs = self.files_dir.join(rel);
            if abs.is_file() {
                if let Err(e) = std::fs::remove_file(&abs) {
                    eprintln!("remove_photo_edited: cannot unlink {rel}: {e}");
                }
            }
        }
        Ok(removed > 0)
    }

    // -- files ----------------------------------------------------------

    pub fn register_file(
        &self,
        item_id: &str,
        page_id: Option<&str>,
        role: &str,
        src_path: &str,
        duration_ms: Option<i64>,
    ) -> StoreResult<FileRow> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let (item_type, deleted): (String, i64) = conn
            .query_row(
                "SELECT type, deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        let row = match role {
            "original" => {
                if duration_ms.is_some() {
                    return Err("duration_ms is audio-only".to_string());
                }
                match item_type.as_str() {
                    "document" => {
                        let page = page_id.ok_or_else(|| "documents need a page".to_string())?;
                        self.assert_page_of(&conn, item_id, page)?;
                        self.register_original_locked(&conn, item_id, page, src_path, duration_ms)?
                    }
                    "photo" => {
                        if page_id.is_some() {
                            return Err("photos take no pages".to_string());
                        }
                        self.register_original_locked(&conn, item_id, "", src_path, duration_ms)?
                    }
                    _ => return Err("interviews take audio, not originals".to_string()),
                }
            }
            "edited" => {
                if duration_ms.is_some() {
                    return Err("duration_ms is audio-only".to_string());
                }
                match item_type.as_str() {
                    "document" => {
                        let page =
                            page_id.ok_or_else(|| "edited needs its page".to_string())?;
                        self.assert_page_of(&conn, item_id, page)?;
                        self.register_edited_locked(&conn, item_id, page, src_path, "original")?
                    }
                    "photo" => {
                        if page_id.is_some() {
                            return Err("photos take no pages".to_string());
                        }
                        self.register_edited_locked(&conn, item_id, "", src_path, "original")?
                    }
                    _ => return Err("interviews take audio, not edited images".to_string()),
                }
            }
            "audio" => {
                if item_type != "interview" {
                    return Err("audio is interview-only".to_string());
                }
                if page_id.is_some() {
                    return Err("audio takes no page".to_string());
                }
                let duration = duration_ms
                    .ok_or_else(|| "audio needs duration_ms".to_string())?;
                if !(1..=86_400_000).contains(&duration) {
                    return Err("duration_ms must be 1-86400000".to_string());
                }
                self.register_audio_locked(&conn, item_id, src_path, duration)?
            }
            _ => return Err("role must be original|edited|audio".to_string()),
        };
        bump_revision(&conn, item_id)?;
        Ok(row)
    }

    /// T32 S6 conservative repair for interviews sharing one audio file.
    ///
    /// When a stale screen registered interview A's finished file into
    /// interview B, several live `files` rows reference the same
    /// `rel_path`. Claim settings (`interview.recording.<id>`) are NOT
    /// proof of ownership: adoption wrote them too. The only fact used is
    /// independent of the app's own pointers: an item created after the
    /// file's last write cannot have recorded it. To survive device clock
    /// corrections, a holder is excluded only when created more than
    /// `REPAIR_CLOCK_MARGIN_SECS` after that write, and the kept owner must
    /// have been created at or before it. When
    /// exactly ONE row holder could have recorded the file, every other
    /// holder is detached; otherwise (zero or several plausible holders,
    /// unreadable mtime) nothing changes and the caller warns.
    ///
    /// Detaching deletes that item's audio ROW and only those claim/join
    /// pointers that name the shared file (a pointer to the item's own
    /// interrupted recording survives), and bumps its revision. Bytes on
    /// disk are never touched; consent and markers stay as they were.
    pub fn repair_interview_audio(&self, item_id: &str) -> StoreResult<AudioRepairReport> {
        let mut conn = self.conn.lock().map_err(lock_err)?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        let untouched = |shared_with: Vec<String>| AudioRepairReport {
            detached: false,
            shared_with,
            kept_by: None,
        };
        let own_rel: Option<String> = tx
            .query_row(
                "SELECT rel_path FROM files WHERE item_id = ?1 AND role = 'audio'",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        let own_rel = match own_rel {
            Some(rel) => rel,
            None => return Ok(untouched(Vec::new())),
        };
        // Every live holder of the same bytes, with its creation time.
        let mut holders: Vec<(String, String)> = tx
            .prepare(
                "SELECT DISTINCT f.item_id, i.created_at FROM files f
                 JOIN items i ON i.id = f.item_id
                 WHERE f.role = 'audio' AND f.rel_path = ?1 AND i.deleted = 0",
            )
            .map_err(|e| e.to_string())?
            .query_map(rusqlite::params![own_rel], |row| Ok((row.get(0)?, row.get(1)?)))
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        holders.sort();
        let others: Vec<String> = holders
            .iter()
            .map(|(id, _)| id.clone())
            .filter(|id| id != item_id)
            .collect();
        if others.is_empty() {
            return Ok(untouched(Vec::new()));
        }
        let last_write_secs: Option<i64> = std::fs::metadata(self.files_dir.join(&own_rel))
            .and_then(|meta| meta.modified())
            .ok()
            .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
            .and_then(|d| i64::try_from(d.as_secs()).ok());
        let last_write_secs = match last_write_secs {
            Some(secs) => secs,
            None => return Ok(untouched(others)),
        };
        // A holder is excluded only when created more than the margin
        // after the last write, so a small backwards clock correction can
        // never flip ownership (JD-A-006). An unparsable creation time is
        // never excluded (conservative).
        let created_secs = |created: &str| {
            chrono::DateTime::parse_from_rfc3339(created)
                .ok()
                .map(|at| at.timestamp())
        };
        let plausible: Vec<&(String, String)> = holders
            .iter()
            .filter(|(_, created)| match created_secs(created) {
                Some(at) => at <= last_write_secs + REPAIR_CLOCK_MARGIN_SECS,
                None => true,
            })
            .collect();
        if plausible.len() != 1 {
            return Ok(untouched(others));
        }
        // The kept owner must itself predate the last write outright.
        let (owner, owner_created) = plausible[0].clone();
        match created_secs(&owner_created) {
            Some(at) if at <= last_write_secs => {}
            _ => return Ok(untouched(others)),
        }
        for (id, _) in &holders {
            if *id == owner {
                continue;
            }
            tx.execute(
                "DELETE FROM files WHERE item_id = ?1 AND role = 'audio' AND rel_path = ?2",
                rusqlite::params![id, own_rel],
            )
            .map_err(|e| e.to_string())?;
            // Drop the pointers only when they name the shared file, so a
            // later open cannot re-adopt it here; a pointer to this item's
            // own interrupted recording keeps its resume path (JD-A-008).
            let rec_key = format!("{INTERVIEW_RECORDING_SETTING_PREFIX}{id}");
            let pointer: Option<String> = tx
                .query_row(
                    "SELECT value FROM settings WHERE key = ?1",
                    rusqlite::params![rec_key],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            let names_shared = pointer
                .as_deref()
                .and_then(|value| resolve_inside(&self.files_dir, value).ok())
                .map(|(_, rel)| rel == own_rel)
                .unwrap_or(false);
            if names_shared {
                tx.execute("DELETE FROM settings WHERE key = ?1", rusqlite::params![rec_key])
                    .map_err(|e| e.to_string())?;
                tx.execute(
                    "DELETE FROM settings WHERE key = ?1",
                    rusqlite::params![format!("{INTERVIEW_JOIN_SETTING_PREFIX}{id}")],
                )
                .map_err(|e| e.to_string())?;
            }
            bump_revision(&tx, id)?;
        }
        tx.commit().map_err(|e| e.to_string())?;
        Ok(AudioRepairReport {
            detached: item_id != owner,
            shared_with: others,
            kept_by: Some(owner),
        })
    }

    /// Test-only: pins an item's creation time (the T32 ownership fact).
    #[cfg(test)]
    pub(crate) fn set_created_at_for_test(&self, item_id: &str, created_at: &str) -> StoreResult<()> {
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.execute(
            "UPDATE items SET created_at = ?1 WHERE id = ?2",
            rusqlite::params![created_at, item_id],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    /// T15 S6 read-only absolute path of a file registered to one item.
    /// Reuses `resolve_inside` confinement so the result can never escape
    /// the app files dir; rejects unknown files and rows owned by another
    /// item. Never touches stored rows, bytes or revisions (S6).
    pub fn resolve_file(&self, item_id: &str, rel_path: &str) -> StoreResult<String> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let known: Option<String> = conn
            .query_row(
                "SELECT rel_path FROM files WHERE item_id = ?1 AND rel_path = ?2",
                rusqlite::params![item_id, rel_path],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if known.is_none() {
            return Err("file is not registered to this item".to_string());
        }
        let (abs, _) = resolve_inside(&self.files_dir, rel_path)?;
        Ok(abs.to_string_lossy().to_string())
    }

    // -- consent --------------------------------------------------------

    pub fn set_consent(&self, item_id: &str, upd: ConsentUpdate) -> StoreResult<ConsentState> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let (item_type, deleted): (String, i64) = conn
            .query_row(
                "SELECT type, deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        if item_type != "interview" {
            return Err("consent is interview-only".to_string());
        }
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        let current = self.consent_locked(&conn, item_id)?;
        let new_status = upd.status.clone().unwrap_or_else(|| current.status.clone());
        if !matches!(new_status.as_str(), "pending" | "granted" | "denied") {
            return Err("status must be pending|granted|denied".to_string());
        }
        if let Some(s) = upd.start_ms {
            if s < 0 {
                return Err("start_ms must be >= 0".to_string());
            }
        }
        if let Some(e) = upd.end_ms {
            if e < 1 {
                return Err("end_ms must be >= 1".to_string());
            }
        }
        if let Some(v) = upd.formula_version {
            if v < 1 {
                return Err("formula_version must be >= 1".to_string());
            }
        }
        let duration = self.audio_duration_locked(&conn, item_id)?;

        let new_start = upd.start_ms.unwrap_or(current.start_ms);
        let mut new_end = if upd.clear_end_ms {
            None
        } else {
            upd.end_ms.or(current.end_ms)
        };
        let new_formula = upd.formula.clone().unwrap_or_else(|| current.formula.clone());
        let new_version = upd.formula_version.unwrap_or(current.formula_version);
        let new_transcription =
            upd.allow_transcription_service.unwrap_or(current.allow_transcription_service);
        let new_cloud = upd.allow_cloud_storage.unwrap_or(current.allow_cloud_storage);

        let check_bounds = |start: i64, end: i64| -> StoreResult<()> {
            if start >= end {
                return Err("consent needs 0 <= start_ms < end_ms".to_string());
            }
            if let Some(d) = duration {
                if end > d {
                    return Err("consent end_ms is past the recovered audio".to_string());
                }
            }
            Ok(())
        };

        let (mut marked_later, mut marked_by, mut marked_at): (bool, Option<String>, Option<String>) =
            (current.marked_later, current.marked_by.clone(), current.marked_at.clone());
        let mut pruned_markers = false;

        match (current.status.as_str(), new_status.as_str()) {
            (_, _) if current.status == "denied" && new_status != "denied" => {
                return Err("denied is terminal: delete the recording".to_string());
            }
            ("pending", "granted") => {
                let end = new_end.ok_or_else(|| "granted needs end_ms".to_string())?;
                check_bounds(new_start, end)?;
                if new_formula.trim().is_empty() || new_formula.chars().count() > 2000 {
                    return Err("granted needs formula text (1-2000 chars)".to_string());
                }
                if upd.marked_later.unwrap_or(false) {
                    if upd.listened_fully != Some(true) {
                        return Err("marked_later needs the whole segment listened".to_string());
                    }
                    let by = upd
                        .marked_by
                        .clone()
                        .filter(|s| !s.trim().is_empty())
                        .ok_or_else(|| "marked_later needs marked_by".to_string())?;
                    marked_later = true;
                    marked_by = Some(by);
                    marked_at = Some(now_rfc3339());
                } else if upd.marked_by.is_some() {
                    return Err("marked_by only applies to marked_later".to_string());
                } else {
                    marked_later = false;
                    marked_by = None;
                    marked_at = None;
                }
            }
            ("pending", "pending") => {
                if upd.marked_later == Some(true) {
                    return Err("marked_later only applies when granting".to_string());
                }
                if let Some(end) = new_end {
                    check_bounds(new_start, end)?;
                }
                if upd.listened_fully.is_some() || upd.marked_by.is_some() {
                    return Err("marked_* only applies when granting".to_string());
                }
            }
            ("pending", "denied") => {
                new_end = None;
                if upd.marked_later == Some(true) {
                    return Err("marked_later only applies when granting".to_string());
                }
                marked_later = false;
                marked_by = None;
                marked_at = None;
            }
            ("granted", "granted") => {
                let end = new_end.ok_or_else(|| "granted needs end_ms".to_string())?;
                check_bounds(new_start, end)?;
                if upd.marked_later == Some(true) && !current.marked_later {
                    return Err("marked_later only applies when granting".to_string());
                }
                new_end = Some(end);
            }
            ("granted", "denied") => {
                // More restrictive: applies at once.
                new_end = None;
            }
            ("granted", "pending") => {
                // Crash recovery (PLAN «Consentimiento oral» 5): only while the
                // recovered audio lost the consent segment.
                let recovered = upd.recovered_duration_ms.ok_or_else(|| {
                    "granted returns to pending only past the recovered duration".to_string()
                })?;
                let end = current.end_ms.ok_or_else(|| {
                    "granted returns to pending only past the recovered duration".to_string()
                })?;
                if end <= recovered {
                    return Err(
                        "granted returns to pending only past the recovered duration".to_string(),
                    );
                }
                if let Some(d) = duration {
                    if recovered > d {
                        return Err("recovered duration is past the audio".to_string());
                    }
                }
                new_end = None;
                marked_later = false;
                marked_by = None;
                marked_at = None;
                conn.execute(
                    "DELETE FROM markers WHERE item_id = ?1 AND ms > ?2",
                    rusqlite::params![item_id, recovered],
                )
                .map_err(|e| e.to_string())?;
                pruned_markers = true;
            }
            ("denied", "denied") => {
                new_end = None;
            }
            _ => return Err("consent transition not allowed".to_string()),
        }
        let _ = pruned_markers;

        conn.execute(
            "UPDATE consent SET status = ?1, start_ms = ?2, end_ms = ?3, marked_later = ?4,
                              marked_by = ?5, marked_at = ?6, formula = ?7, formula_version = ?8,
                              allow_transcription_service = ?9, allow_cloud_storage = ?10
             WHERE item_id = ?11",
            rusqlite::params![
                new_status,
                new_start,
                new_end,
                if marked_later { 1 } else { 0 },
                marked_by,
                marked_at,
                new_formula,
                new_version,
                if new_transcription { 1 } else { 0 },
                if new_cloud { 1 } else { 0 },
                item_id,
            ],
        )
        .map_err(|e| e.to_string())?;
        bump_revision(&conn, item_id)?;
        self.consent_locked(&conn, item_id)
    }

    // -- markers --------------------------------------------------------

    pub fn add_marker(&self, item_id: &str, mut ms: i64, text: &str) -> StoreResult<Marker> {
        if ms < 0 {
            return Err("ms must be >= 0".to_string());
        }
        let count = text.chars().count();
        if !(1..=500).contains(&count) {
            return Err("marker text must be 1-500 chars".to_string());
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        let (item_type, deleted): (String, i64) = conn
            .query_row(
                "SELECT type, deleted FROM items WHERE id = ?1",
                rusqlite::params![item_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        if item_type != "interview" {
            return Err("markers are interview-only".to_string());
        }
        if deleted != 0 {
            return Err("item is deleted".to_string());
        }
        // F3: clamp a few-ms overrun onto the duration at insert time.
        if let Some(d) = self.audio_duration_locked(&conn, item_id)? {
            ms = clamp_marker_ms(ms, d).ok_or_else(|| "marker ms is past the audio".to_string())?;
        }
        conn.execute(
            "INSERT INTO markers (item_id, ms, text) VALUES (?1, ?2, ?3)",
            rusqlite::params![item_id, ms, text],
        )
        .map_err(|e| e.to_string())?;
        let id = conn.last_insert_rowid();
        bump_revision(&conn, item_id)?;
        Ok(Marker { id, ms, text: text.to_string() })
    }

    pub fn list_markers(&self, item_id: &str) -> StoreResult<Vec<Marker>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let exists: Option<String> = conn
            .query_row("SELECT id FROM items WHERE id = ?1", rusqlite::params![item_id], |row| {
                row.get(0)
            })
            .optional()
            .map_err(|e| e.to_string())?;
        if exists.is_none() {
            return Err("item not found".to_string());
        }
        self.list_markers_locked(&conn, item_id)
    }

    // -- settings -------------------------------------------------------

    pub fn get_setting(&self, key: &str) -> StoreResult<Option<String>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.query_row("SELECT value FROM settings WHERE key = ?1", rusqlite::params![key], |row| {
            row.get(0)
        })
        .optional()
        .map_err(|e| e.to_string())
    }

    pub fn set_setting(&self, key: &str, value: &str) -> StoreResult<()> {
        if key.trim().is_empty() {
            return Err("setting key must not be empty".to_string());
        }
        // A1: the numbered-title counters are managed by the store, in the
        // same transaction that creates the item. A stray write would
        // restart numbering and duplicate titles.
        if is_title_counter_key(key) {
            return Err("title counters are managed by the store".to_string());
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.execute(
            "INSERT INTO settings (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            rusqlite::params![key, value],
        )
        .map_err(|e| e.to_string())?;
        Ok(())
    }

    // -- exports --------------------------------------------------------

    pub fn record_export(
        &self,
        zip_rel_path: &str,
        fingerprint: &str,
        item_ids: Vec<String>,
    ) -> StoreResult<ExportRecord> {
        check_rel_path(zip_rel_path)?;
        if !is_hex8(&fingerprint.to_lowercase()) {
            return Err("fingerprint must be 8 hex chars".to_string());
        }
        if item_ids.is_empty() {
            return Err("an export carries at least one item".to_string());
        }
        let mut unique: Vec<String> = item_ids;
        unique.sort();
        unique.dedup();
        // The zip the exporter just wrote must already sit in the files dir
        // (T1) or in the cache export dir (T6 packages live in cache/export).
        let zip_abs = self.files_dir.join(zip_rel_path);
        let in_files = zip_abs.is_file();
        let in_cache = self
            .cache_dir
            .lock()
            .map(|g| g.clone())
            .unwrap_or(None)
            .map(|cache| cache.join(zip_rel_path).is_file())
            .unwrap_or(false);
        if !in_files && !in_cache {
            return Err("export zip is missing from the app files dir".to_string());
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        let mut snapshot: Vec<(String, i64)> = Vec::with_capacity(unique.len());
        for item_id in &unique {
            let row: Option<(String, i64, i64)> = conn
                .query_row(
                    "SELECT type, revision, deleted FROM items WHERE id = ?1",
                    rusqlite::params![item_id],
                    |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            let (item_type, revision, deleted) =
                row.ok_or_else(|| format!("item not found: {item_id}"))?;
            if deleted != 0 {
                return Err(format!("item is deleted: {item_id}"));
            }
            let consent_status: Option<String> = conn
                .query_row(
                    "SELECT status FROM consent WHERE item_id = ?1",
                    rusqlite::params![item_id],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            if !is_exportable(&item_type, consent_status.as_deref()) {
                return Err(format!("item is not exportable: {item_id}"));
            }
            snapshot.push((item_id.clone(), revision));
        }
        let expected = expected_receipt(&snapshot);
        let id = uuid::Uuid::new_v4().to_string();
        let created_at = now_rfc3339();
        conn.execute(
            "INSERT INTO exports (id, created_at, zip_rel_path, fingerprint, expected_receipt, confirmed_at)
             VALUES (?1, ?2, ?3, ?4, ?5, NULL)",
            rusqlite::params![id, created_at, zip_rel_path, fingerprint.to_lowercase(), expected],
        )
        .map_err(|e| e.to_string())?;
        for (item_id, revision) in &snapshot {
            conn.execute(
                "INSERT INTO export_items (export_id, item_id, revision) VALUES (?1, ?2, ?3)",
                rusqlite::params![id, item_id, revision],
            )
            .map_err(|e| e.to_string())?;
        }
        drop(conn);
        self.get_export(&id)
    }

    pub fn get_export(&self, export_id: &str) -> StoreResult<ExportRecord> {
        let conn = self.conn.lock().map_err(lock_err)?;
        self.get_export_locked(&conn, export_id)
    }

    pub fn confirm_receipt(&self, export_id: &str, code: &str) -> StoreResult<ExportRecord> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let expected: Option<String> = conn
            .query_row(
                "SELECT expected_receipt FROM exports WHERE id = ?1",
                rusqlite::params![export_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        let expected = expected.ok_or_else(|| "export not found".to_string())?;
        if code.trim().to_lowercase() != expected {
            return Err("receipt code does not match".to_string());
        }
        let confirmed_at = now_rfc3339();
        conn.execute(
            "UPDATE exports SET confirmed_at = ?1 WHERE id = ?2",
            rusqlite::params![confirmed_at, export_id],
        )
        .map_err(|e| e.to_string())?;
        drop(conn);
        self.get_export(export_id)
    }

    /// T28 S6/S7 «Anular confirmación»: returns a confirmed package to
    /// unconfirmed so «Borrar lo que viajó» is no longer offered for it.
    /// It only clears `confirmed_at`: it never deletes items, files, the
    /// zip or the export rows themselves.
    pub fn unconfirm_receipt(&self, export_id: &str) -> StoreResult<ExportRecord> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let exists: Option<String> = conn
            .query_row(
                "SELECT id FROM exports WHERE id = ?1",
                rusqlite::params![export_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        if exists.is_none() {
            return Err("export not found".to_string());
        }
        conn.execute(
            "UPDATE exports SET confirmed_at = NULL WHERE id = ?1",
            rusqlite::params![export_id],
        )
        .map_err(|e| e.to_string())?;
        drop(conn);
        self.get_export(export_id)
    }

    /// Items that may go in a bulk delete for one export: the export receipt
    /// was confirmed, the item still sits at the exported revision, it is not
    /// deleted, and (for interviews) consent is still `granted`. Anything
    /// else — changed after exporting, never confirmed, pending/denied —
    /// stays out and is deleted by hand, if at all.
    pub fn bulk_delete_candidates(&self, export_id: &str) -> StoreResult<Vec<BulkCandidate>> {
        let conn = self.conn.lock().map_err(lock_err)?;
        let confirmed: Option<Option<String>> = conn
            .query_row(
                "SELECT confirmed_at FROM exports WHERE id = ?1",
                rusqlite::params![export_id],
                |row| row.get::<_, Option<String>>(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        match confirmed {
            None => return Err("export not found".to_string()),
            Some(None) => return Ok(vec![]),
            _ => {}
        }
        Self::candidates_locked(&conn, export_id)
    }

    /// Shared eligibility for the preview (`bulk_delete_candidates`) and the
    /// real thing (`bulk_delete`): the receipt was confirmed, the item still
    /// sits at the exported revision, it is not deleted, and (for
    /// interviews) consent is still `granted`.
    fn candidates_locked(conn: &Connection, export_id: &str) -> StoreResult<Vec<BulkCandidate>> {
        let mut stmt = conn
            .prepare(
                "SELECT ei.item_id, ei.revision, i.type, i.revision, i.deleted
                 FROM export_items ei JOIN items i ON i.id = ei.item_id
                 WHERE ei.export_id = ?1",
            )
            .map_err(|e| e.to_string())?;
        let rows: Vec<(String, i64, String, i64, i64)> = stmt
            .query_map(rusqlite::params![export_id], |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?))
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        let mut out = Vec::new();
        for (item_id, exported_revision, item_type, current_revision, deleted) in rows {
            if deleted != 0 || current_revision != exported_revision {
                continue;
            }
            let consent_status: Option<String> = conn
                .query_row(
                    "SELECT status FROM consent WHERE item_id = ?1",
                    rusqlite::params![item_id],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            if !is_exportable(&item_type, consent_status.as_deref()) {
                continue;
            }
            out.push(BulkCandidate {
                item_id,
                revision: exported_revision,
            });
        }
        Ok(out)
    }

    /// Every package touching this batch, newest last: date, fingerprint,
    /// size, expected receipt and confirmation. The store keeps one row per
    /// export; the zip bytes are measured on disk (files dir or cache) so a
    /// deleted zip reads as 0 without hiding the record.
    pub fn list_exports(&self, batch_id: &str) -> StoreResult<Vec<ExportListEntry>> {
        let ids: Vec<String> = {
            let conn = self.conn.lock().map_err(lock_err)?;
            let exists: Option<String> = conn
                .query_row(
                    "SELECT id FROM batches WHERE id = ?1",
                    rusqlite::params![batch_id],
                    |row| row.get(0),
                )
                .optional()
                .map_err(|e| e.to_string())?;
            if exists.is_none() {
                return Err("batch not found".to_string());
            }
            let mut stmt = conn
                .prepare(
                    "SELECT DISTINCT e.id, e.created_at FROM exports e
                     JOIN export_items ei ON ei.export_id = e.id
                     JOIN items i ON i.id = ei.item_id
                     WHERE i.batch_id = ?1 ORDER BY e.created_at",
                )
                .map_err(|e| e.to_string())?;
            let rows: Vec<String> = stmt
                .query_map(rusqlite::params![batch_id], |row| row.get(0))
                .map_err(|e| e.to_string())?
                .collect::<Result<_, _>>()
                .map_err(|e| e.to_string())?;
            rows
        };
        let mut out = Vec::with_capacity(ids.len());
        for id in ids {
            out.push(self.export_list_entry(&id)?);
        }
        Ok(out)
    }

    /// Bulk delete for one export (S2g): receipt confirmed, then delete
    /// exactly the candidates — exported items still sitting at the exported
    /// revision — plus their files, and finally the export zip itself. The
    /// export rows go with the zip; anything else (changed after export,
    /// never exported, pending/denied) stays for a manual delete. Never
    /// automatic: the UI asks for an explicit tap before calling this.
    pub fn bulk_delete(&self, export_id: &str) -> StoreResult<Vec<String>> {
        let confirmed: Option<String> = {
            let conn = self.conn.lock().map_err(lock_err)?;
            conn.query_row(
                "SELECT confirmed_at FROM exports WHERE id = ?1",
                rusqlite::params![export_id],
                |row| row.get::<_, Option<String>>(0),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "export not found".to_string())?
        };
        if confirmed.is_none() {
            return Err("export is not confirmed".to_string());
        }
        let candidates = self.bulk_delete_candidates(export_id)?;
        let ids: Vec<String> = candidates.into_iter().map(|c| c.item_id).collect();
        for id in &ids {
            self.delete_item(id)?;
        }
        self.remove_export_and_zip(export_id)?;
        Ok(ids)
    }

    /// «Borrar paquete»: deletes only the export zip file (and its rows),
    /// never the items. The UI asks for an explicit confirmation first.
    pub fn delete_export(&self, export_id: &str) -> StoreResult<()> {
        self.remove_export_and_zip(export_id)
    }

    /// Consent formula template for Ajustes (S2h): stores the text and
    /// auto-increments the version exactly when the text changes. Same text
    /// keeps the version; anything over 2000 chars is rejected.
    pub fn set_consent_formula(&self, formula: &str) -> StoreResult<ConsentFormula> {
        if formula.chars().count() > MAX_FORMULA_CHARS {
            return Err("formula is too long (max 2000 chars)".to_string());
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        let current: String = conn
            .query_row("SELECT value FROM settings WHERE key = 'consent.formula'", [], |row| {
                row.get(0)
            })
            .optional()
            .map_err(|e| e.to_string())?
            .unwrap_or_default();
        let version: i64 = conn
            .query_row(
                "SELECT CAST(value AS INTEGER) FROM settings WHERE key = 'consent.formula_version'",
                [],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .unwrap_or(1);
        let version = version.max(1);
        if current == formula {
            return Ok(ConsentFormula {
                formula: current,
                formula_version: version,
            });
        }
        let next = version + 1;
        conn.execute(
            "INSERT INTO settings (key, value) VALUES ('consent.formula', ?1)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            rusqlite::params![formula],
        )
        .map_err(|e| e.to_string())?;
        conn.execute(
            "INSERT INTO settings (key, value) VALUES ('consent.formula_version', ?1)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            rusqlite::params![next.to_string()],
        )
        .map_err(|e| e.to_string())?;
        Ok(ConsentFormula {
            formula: formula.to_string(),
            formula_version: next,
        })
    }

    // -- private helpers ------------------------------------------------

    fn get_batch_locked(&self, conn: &Connection, id: &str) -> StoreResult<Batch> {
        conn.query_row(
            "SELECT id, name, created_at, renamed_at FROM batches WHERE id = ?1",
            rusqlite::params![id],
            |row| {
                Ok(Batch {
                    id: row.get(0)?,
                    name: row.get(1)?,
                    created_at: row.get(2)?,
                    renamed_at: row.get(3)?,
                })
            },
        )
        .optional()
        .map_err(|e| e.to_string())?
        .ok_or_else(|| "batch not found".to_string())
    }

    fn get_item_locked(&self, conn: &Connection, id: &str) -> StoreResult<ItemDetail> {
        let (batch_id, item_type, revision, captured_at, metadata_raw, participants_raw, provisional_raw, deleted): (
            String,
            String,
            i64,
            String,
            String,
            String,
            String,
            i64,
        ) = conn
            .query_row(
                "SELECT batch_id, type, revision, captured_at, metadata_json, participants_json, provisional_json, deleted
                 FROM items WHERE id = ?1",
                rusqlite::params![id],
                |row| {
                    Ok((
                        row.get(0)?,
                        row.get(1)?,
                        row.get(2)?,
                        row.get(3)?,
                        row.get(4)?,
                        row.get(5)?,
                        row.get(6)?,
                        row.get(7)?,
                    ))
                },
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "item not found".to_string())?;
        let metadata: serde_json::Value =
            serde_json::from_str(&metadata_raw).unwrap_or(serde_json::Value::Null);
        let participants: serde_json::Value =
            serde_json::from_str(&participants_raw).unwrap_or(serde_json::Value::Null);
        let pages = self.list_pages_locked(conn, id)?;
        let mut stmt = conn
            .prepare(
                "SELECT id, page_id, role, rel_path, sha256, bytes, duration_ms, created_at, filter
                 FROM files WHERE item_id = ?1 ORDER BY created_at",
            )
            .map_err(|e| e.to_string())?;
        let files: Vec<FileRow> = stmt
            .query_map(rusqlite::params![id], |row| {
                Ok(FileRow {
                    id: row.get(0)?,
                    page_id: row.get(1)?,
                    role: row.get(2)?,
                    rel_path: row.get(3)?,
                    sha256: row.get(4)?,
                    bytes: row.get::<_, i64>(5)? as u64,
                    duration_ms: row.get(6)?,
                    created_at: row.get(7)?,
                    filter: row.get(8)?,
                })
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        let consent = if item_type == "interview" {
            Some(self.consent_locked(conn, id)?)
        } else {
            None
        };
        let markers = self.list_markers_locked(conn, id)?;
        let exportable = deleted == 0
            && is_exportable(
                &item_type,
                consent.as_ref().map(|c| c.status.as_str()),
            );
        Ok(ItemDetail {
            id: id.to_string(),
            batch_id,
            item_type,
            revision,
            captured_at,
            metadata,
            participants,
            deleted: deleted != 0,
            pages,
            files,
            consent,
            markers,
            exportable,
            provisional_fields: provisional_of(&provisional_raw),
        })
    }

    fn list_pages_locked(&self, conn: &Connection, item_id: &str) -> StoreResult<Vec<PageDetail>> {
        let mut stmt = conn
            .prepare("SELECT page_id, position, created_at FROM pages WHERE item_id = ?1 ORDER BY position")
            .map_err(|e| e.to_string())?;
        let metas: Vec<(String, i64, String)> = stmt
            .query_map(rusqlite::params![item_id], |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?))
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        let mut out = Vec::with_capacity(metas.len());
        for (page_id, position, created_at) in metas {
            out.push(self.get_page_locked(conn, &page_id).map(|mut p| {
                p.position = position;
                p.created_at = created_at.clone();
                p
            })?);
        }
        Ok(out)
    }

    fn get_page_locked(&self, conn: &Connection, page_id: &str) -> StoreResult<PageDetail> {
        let (item_id, position, created_at): (String, i64, String) = conn
            .query_row(
                "SELECT item_id, position, created_at FROM pages WHERE page_id = ?1",
                rusqlite::params![page_id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "page not found".to_string())?;
        let mut stmt = conn
            .prepare(
                "SELECT id, page_id, role, rel_path, sha256, bytes, duration_ms, created_at, filter
                 FROM files WHERE page_id = ?1 ORDER BY role",
            )
            .map_err(|e| e.to_string())?;
        let files: Vec<FileRow> = stmt
            .query_map(rusqlite::params![page_id], |row| {
                Ok(FileRow {
                    id: row.get(0)?,
                    page_id: row.get(1)?,
                    role: row.get(2)?,
                    rel_path: row.get(3)?,
                    sha256: row.get(4)?,
                    bytes: row.get::<_, i64>(5)? as u64,
                    duration_ms: row.get(6)?,
                    created_at: row.get(7)?,
                    filter: row.get(8)?,
                })
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        let _ = item_id;
        Ok(PageDetail {
            page_id: page_id.to_string(),
            position,
            created_at,
            files,
        })
    }

    fn consent_locked(&self, conn: &Connection, item_id: &str) -> StoreResult<ConsentState> {
        conn.query_row(
            "SELECT status, start_ms, end_ms, marked_later, marked_by, marked_at,
                    formula, formula_version, allow_transcription_service, allow_cloud_storage
             FROM consent WHERE item_id = ?1",
            rusqlite::params![item_id],
            |row| {
                let marked: i64 = row.get(3)?;
                let transcription: i64 = row.get(8)?;
                let cloud: i64 = row.get(9)?;
                Ok(ConsentState {
                    status: row.get(0)?,
                    start_ms: row.get(1)?,
                    end_ms: row.get(2)?,
                    marked_later: marked != 0,
                    marked_by: row.get(4)?,
                    marked_at: row.get(5)?,
                    formula: row.get(6)?,
                    formula_version: row.get(7)?,
                    allow_transcription_service: transcription != 0,
                    allow_cloud_storage: cloud != 0,
                })
            },
        )
        .optional()
        .map_err(|e| e.to_string())?
        .ok_or_else(|| "consent not found".to_string())
    }

    fn list_markers_locked(&self, conn: &Connection, item_id: &str) -> StoreResult<Vec<Marker>> {
        let mut stmt = conn
            .prepare("SELECT id, ms, text FROM markers WHERE item_id = ?1 ORDER BY ms, id")
            .map_err(|e| e.to_string())?;
        let rows: Vec<Marker> = stmt
            .query_map(rusqlite::params![item_id], |row| {
                Ok(Marker {
                    id: row.get(0)?,
                    ms: row.get(1)?,
                    text: row.get(2)?,
                })
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        Ok(rows)
    }

    fn audio_duration_locked(&self, conn: &Connection, item_id: &str) -> StoreResult<Option<i64>> {
        conn.query_row(
            "SELECT duration_ms FROM files WHERE item_id = ?1 AND role = 'audio'",
            rusqlite::params![item_id],
            |row| row.get(0),
        )
        .optional()
        .map_err(|e| e.to_string())
    }

    fn assert_page_of(&self, conn: &Connection, item_id: &str, page_id: &str) -> StoreResult<()> {
        let owner: Option<String> = conn
            .query_row(
                "SELECT item_id FROM pages WHERE page_id = ?1",
                rusqlite::params![page_id],
                |row| row.get(0),
            )
            .optional()
            .map_err(|e| e.to_string())?;
        match owner {
            Some(owner) if owner == item_id => Ok(()),
            Some(_) => Err("page belongs to another item".to_string()),
            None => Err("page not found".to_string()),
        }
    }

    /// Inserts an `original` row for a document page (or a photo). Hashes the
    /// captured file by streaming; the file stays where capture left it.
    fn register_original_locked(
        &self,
        conn: &Connection,
        item_id: &str,
        page_id: &str,
        src_path: &str,
        duration_ms: Option<i64>,
    ) -> StoreResult<FileRow> {
        if duration_ms.is_some() {
            return Err("duration_ms is audio-only".to_string());
        }
        let existing: i64 = if page_id.is_empty() {
            conn.query_row(
                "SELECT COUNT(*) FROM files WHERE item_id = ?1 AND role = 'original'",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?
        } else {
            conn.query_row(
                "SELECT COUNT(*) FROM files WHERE page_id = ?1 AND role = 'original'",
                rusqlite::params![page_id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?
        };
        if existing > 0 {
            return Err("page already has its original".to_string());
        }
        let (abs, rel) = resolve_inside(&self.files_dir, src_path)?;
        let (sha256, bytes) = hash_streaming(&abs)?;
        let row = FileRow {
            id: uuid::Uuid::new_v4().to_string(),
            page_id: if page_id.is_empty() { None } else { Some(page_id.to_string()) },
            role: "original".to_string(),
            rel_path: rel,
            sha256,
            bytes,
            duration_ms: None,
            created_at: now_rfc3339(),
            filter: "original".to_string(),
        };
        conn.execute(
            "INSERT INTO files (id, item_id, page_id, role, rel_path, sha256, bytes, duration_ms, created_at)
             VALUES (?1, ?2, ?3, 'original', ?4, ?5, ?6, NULL, ?7)",
            rusqlite::params![row.id, item_id, row.page_id, row.rel_path, row.sha256, row.bytes as i64, row.created_at],
        )
        .map_err(|e| e.to_string())?;
        Ok(row)
    }

    /// Inserts an `edited` row next to its original, replacing any previous
    /// edited version of the same page (or of the photo when `page_id` is
    /// empty). The original row is only read, never written: no command in
    /// this module changes stored bytes. The manifest keeps only the latest
    /// edited per page: superseded edited rows leave with their bytes.
    /// `filter` is the edited-output filter (T8 S6a: `original` default).
    fn register_edited_locked(
        &self,
        conn: &Connection,
        item_id: &str,
        page_id: &str,
        src_path: &str,
        filter: &str,
    ) -> StoreResult<FileRow> {
        // Scope predicate: one document page, or the whole photo item.
        let originals: i64 = if page_id.is_empty() {
            conn.query_row(
                "SELECT COUNT(*) FROM files WHERE item_id = ?1 AND page_id IS NULL AND role = 'original'",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?
        } else {
            conn.query_row(
                "SELECT COUNT(*) FROM files WHERE page_id = ?1 AND role = 'original'",
                rusqlite::params![page_id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?
        };
        if originals == 0 {
            return Err("edited needs its original on the same page".to_string());
        }
        // Drop the superseded edited version, if any, with its bytes.
        let old_rels: Vec<String> = if page_id.is_empty() {
            conn.prepare(
                "SELECT rel_path FROM files WHERE item_id = ?1 AND page_id IS NULL AND role = 'edited'",
            )
            .map_err(|e| e.to_string())?
            .query_map(rusqlite::params![item_id], |row| row.get(0))
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?
        } else {
            conn.prepare("SELECT rel_path FROM files WHERE page_id = ?1 AND role = 'edited'")
                .map_err(|e| e.to_string())?
                .query_map(rusqlite::params![page_id], |row| row.get(0))
                .map_err(|e| e.to_string())?
                .collect::<Result<_, _>>()
                .map_err(|e| e.to_string())?
        };
        for rel in &old_rels {
            let abs = self.files_dir.join(rel);
            if abs.is_file() {
                let _ = std::fs::remove_file(&abs);
            }
        }
        if page_id.is_empty() {
            conn.execute(
                "DELETE FROM files WHERE item_id = ?1 AND page_id IS NULL AND role = 'edited'",
                rusqlite::params![item_id],
            )
            .map_err(|e| e.to_string())?;
        } else {
            conn.execute(
                "DELETE FROM files WHERE page_id = ?1 AND role = 'edited'",
                rusqlite::params![page_id],
            )
            .map_err(|e| e.to_string())?;
        }
        let (abs, rel) = resolve_inside(&self.files_dir, src_path)?;
        let (sha256, bytes) = hash_streaming(&abs)?;
        let row = FileRow {
            id: uuid::Uuid::new_v4().to_string(),
            page_id: if page_id.is_empty() {
                None
            } else {
                Some(page_id.to_string())
            },
            role: "edited".to_string(),
            rel_path: rel,
            sha256,
            bytes,
            duration_ms: None,
            created_at: now_rfc3339(),
            filter: filter.to_string(),
        };
        conn.execute(
            "INSERT INTO files (id, item_id, page_id, role, rel_path, sha256, bytes, duration_ms, created_at, filter)
             VALUES (?1, ?2, ?3, 'edited', ?4, ?5, ?6, NULL, ?7, ?8)",
            rusqlite::params![row.id, item_id, row.page_id, row.rel_path, row.sha256, row.bytes as i64, row.created_at, row.filter],
        )
        .map_err(|e| e.to_string())?;
        Ok(row)
    }

    fn register_audio_locked(
        &self,
        conn: &Connection,
        item_id: &str,
        src_path: &str,
        duration: i64,
    ) -> StoreResult<FileRow> {
        let existing: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM files WHERE item_id = ?1 AND role = 'audio'",
                rusqlite::params![item_id],
                |row| row.get(0),
            )
            .map_err(|e| e.to_string())?;
        if existing > 0 {
            return Err("an interview keeps its single audio file".to_string());
        }
        let (abs, rel) = resolve_inside(&self.files_dir, src_path)?;
        let (sha256, bytes) = hash_streaming(&abs)?;
        let row = FileRow {
            id: uuid::Uuid::new_v4().to_string(),
            page_id: None,
            role: "audio".to_string(),
            rel_path: rel,
            sha256,
            bytes,
            duration_ms: Some(duration),
            created_at: now_rfc3339(),
            filter: "original".to_string(),
        };
        conn.execute(
            "INSERT INTO files (id, item_id, page_id, role, rel_path, sha256, bytes, duration_ms, created_at)
             VALUES (?1, ?2, NULL, 'audio', ?3, ?4, ?5, ?6, ?7)",
            rusqlite::params![row.id, item_id, row.rel_path, row.sha256, row.bytes as i64, duration, row.created_at],
        )
        .map_err(|e| e.to_string())?;
        // F3: markers added before the audio was known clamp onto the fresh
        // duration when the excess fits; a larger excess stays as-is. The
        // register keeps its single revision bump (in `register_file`).
        conn.execute(
            "UPDATE markers SET ms = ?1
             WHERE item_id = ?2 AND ms > ?1 AND ms - ?1 <= ?3",
            rusqlite::params![duration, item_id, MARKER_OVERRUN_TOLERANCE_MS],
        )
        .map_err(|e| e.to_string())?;
        Ok(row)
    }

    /// Deletes a page's file rows and their bytes (best effort on disk).
    fn remove_page_files_locked(&self, conn: &Connection, page_id: &str) -> StoreResult<()> {
        let rels: Vec<String> = conn
            .prepare("SELECT rel_path FROM files WHERE page_id = ?1")
            .map_err(|e| e.to_string())?
            .query_map(rusqlite::params![page_id], |row| row.get(0))
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        for rel in &rels {
            let abs = self.files_dir.join(rel);
            if abs.is_file() {
                let _ = std::fs::remove_file(&abs);
            }
        }
        conn.execute("DELETE FROM files WHERE page_id = ?1", rusqlite::params![page_id])
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    fn get_export_locked(&self, conn: &Connection, export_id: &str) -> StoreResult<ExportRecord> {
        let (created_at, zip_rel_path, fingerprint, expected_receipt, confirmed_at): (
            String,
            String,
            String,
            String,
            Option<String>,
        ) = conn
            .query_row(
                "SELECT created_at, zip_rel_path, fingerprint, expected_receipt, confirmed_at
                 FROM exports WHERE id = ?1",
                rusqlite::params![export_id],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?)),
            )
            .optional()
            .map_err(|e| e.to_string())?
            .ok_or_else(|| "export not found".to_string())?;
        let mut stmt = conn
            .prepare("SELECT item_id, revision FROM export_items WHERE export_id = ?1 ORDER BY item_id")
            .map_err(|e| e.to_string())?;
        let items: Vec<ExportItem> = stmt
            .query_map(rusqlite::params![export_id], |row| {
                Ok(ExportItem {
                    item_id: row.get(0)?,
                    revision: row.get(1)?,
                })
            })
            .map_err(|e| e.to_string())?
            .collect::<Result<_, _>>()
            .map_err(|e| e.to_string())?;
        Ok(ExportRecord {
            id: export_id.to_string(),
            created_at,
            zip_rel_path,
            fingerprint,
            expected_receipt,
            confirmed_at,
            items,
        })
    }

    fn export_list_entry(&self, export_id: &str) -> StoreResult<ExportListEntry> {
        let record = self.get_export(export_id)?;
        Ok(ExportListEntry {
            id: record.id,
            created_at: record.created_at,
            zip_rel_path: record.zip_rel_path.clone(),
            fingerprint: record.fingerprint,
            expected_receipt: record.expected_receipt,
            confirmed_at: record.confirmed_at,
            size_bytes: self.zip_size(&record.zip_rel_path),
            item_count: record.items.len() as i64,
            items: record.items,
        })
    }

    /// On-disk bytes of an export zip (files dir or cache export dir); 0
    /// when the user already deleted the file.
    fn zip_size(&self, zip_rel_path: &str) -> u64 {
        let abs = self.files_dir.join(zip_rel_path);
        if let Ok(meta) = std::fs::metadata(&abs) {
            return meta.len();
        }
        if let Some(cache) = self.cache_dir() {
            if let Ok(meta) = std::fs::metadata(cache.join(zip_rel_path)) {
                return meta.len();
            }
        }
        0
    }

    /// Removes the zip file (best effort: it may already be gone) and then
    /// its `export_items` + `exports` rows. Items are never touched here.
    fn remove_export_and_zip(&self, export_id: &str) -> StoreResult<()> {
        let record = self.get_export(export_id)?;
        let mut bases = vec![self.files_dir()];
        if let Some(cache) = self.cache_dir() {
            bases.push(cache);
        }
        for base in bases {
            let path = base.join(&record.zip_rel_path);
            if path.is_file() {
                let _ = std::fs::remove_file(&path);
            }
        }
        let conn = self.conn.lock().map_err(lock_err)?;
        conn.execute(
            "DELETE FROM export_items WHERE export_id = ?1",
            rusqlite::params![export_id],
        )
        .map_err(|e| e.to_string())?;
        let changed = conn
            .execute("DELETE FROM exports WHERE id = ?1", rusqlite::params![export_id])
            .map_err(|e| e.to_string())?;
        if changed == 0 {
            return Err("export not found".to_string());
        }
        Ok(())
    }
}

fn check_batch_name(name: &str) -> StoreResult<()> {
    let count = name.chars().count();
    if name.trim().is_empty() || count > 200 {
        return Err("batch name must be 1-200 chars".to_string());
    }
    Ok(())
}

fn title_of(metadata_json: &str) -> String {
    serde_json::from_str::<serde_json::Value>(metadata_json)
        .ok()
        .and_then(|v| v.get("title").and_then(|t| t.as_str()).map(|s| s.to_string()))
        .unwrap_or_default()
}

/// Only `granted` interviews (and non-deleted documents/photos) may travel.
fn is_exportable(item_type: &str, consent_status: Option<&str>) -> bool {
    match item_type {
        "interview" => consent_status == Some("granted"),
        "document" | "photo" => true,
        _ => false,
    }
}

fn bump_revision(conn: &Connection, item_id: &str) -> StoreResult<()> {
    let changed = conn
        .execute(
            "UPDATE items SET revision = revision + 1 WHERE id = ?1",
            rusqlite::params![item_id],
        )
        .map_err(|e| e.to_string())?;
    if changed == 0 {
        return Err("item not found".to_string());
    }
    Ok(())
}

fn densify_positions(conn: &Connection, item_id: &str) -> StoreResult<()> {
    let mut stmt = conn
        .prepare("SELECT page_id FROM pages WHERE item_id = ?1 ORDER BY position")
        .map_err(|e| e.to_string())?;
    let ids: Vec<String> = stmt
        .query_map(rusqlite::params![item_id], |row| row.get(0))
        .map_err(|e| e.to_string())?
        .collect::<Result<_, _>>()
        .map_err(|e| e.to_string())?;
    for (position, page_id) in ids.iter().enumerate() {
        conn.execute(
            "UPDATE pages SET position = ?1 WHERE page_id = ?2",
            rusqlite::params![position as i64, page_id],
        )
        .map_err(|e| e.to_string())?;
    }
    Ok(())
}

