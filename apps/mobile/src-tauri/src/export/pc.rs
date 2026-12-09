//! R8 PC export (S8): a readable per-batch zip («para la PC»).
//!
//! Same content rules as the package-v1 path (only interviews with
//! consent «granted» travel; unconfirmed capture date/place travel as
//! empty and flagged), but laid out for a computer: one folder per item
//! named by its ficha title, the edited JPEG next to its original,
//! interviews as AAC, a human-readable `ficha.txt` per item, plus
//! `fichas.csv` (UTF-8 with BOM, injection-guarded) and `LEEME.txt` at
//! the root. Payload files stream with a 1 MiB buffer, STORED + Zip64,
//! with the same fs2 free-space check as the package path. The zip is
//! never recorded in the exports table and never touches package-v1.

use std::collections::HashSet;
use std::fs::File;
use std::io::{BufReader, Read, Write};
use std::path::{Path, PathBuf};

use super::{
    CHUNK, FREE_MARGIN_BYTES, MAX_ENTRIES, MAX_FILE_BYTES, MAX_TOTAL_BYTES, available_space,
    format_bytes, sanitize_export_stem,
};
use crate::store::Store;

#[derive(Debug)]
pub struct BuiltPcPackage {
    pub zip_path: PathBuf,
    /// `export/<name>.pc.zip` relative to the cache dir.
    pub zip_rel: String,
    pub size_bytes: u64,
    pub payload_bytes: u64,
    pub payload_files: usize,
}

fn is_en(lang: &str) -> bool {
    lang == "en"
}

/// `<sanitized lote>-<yyyymmdd-hhmm>.pc.zip` with an explicit stamp.
/// Split out so tests pin the format without depending on the clock.
pub fn pc_zip_name_with_stamp(batch_name: &str, fallback_id: &str, stamp: &str) -> String {
    let mut stem = sanitize_export_stem(batch_name);
    if stem.is_empty() {
        stem = sanitize_export_stem(fallback_id);
    }
    if stem.is_empty() {
        stem = "lote".to_string();
    }
    format!("{stem}-{stamp}.pc.zip")
}

/// `<sanitized lote>-<yyyymmdd-hhmm>.pc.zip`, falling back to the batch id.
pub fn pc_zip_name(batch_name: &str, fallback_id: &str) -> String {
    let stamp = chrono::Local::now().format("%Y%m%d-%H%M").to_string();
    pc_zip_name_with_stamp(batch_name, fallback_id, &stamp)
}

/// Free path inside `export_dir` for `<stem>-<stamp>.pc.zip`: `-2`, `-3`, …
/// keep every export in its own file when the timestamped name is taken.
fn unique_pc_zip_path(export_dir: &Path, stem: &str, stamp: &str) -> PathBuf {
    let mut candidate = export_dir.join(format!("{stem}-{stamp}.pc.zip"));
    let mut n: u32 = 2;
    while candidate.exists() {
        candidate = export_dir.join(format!("{stem}-{stamp}-{n}.pc.zip"));
        n = n.saturating_add(1);
        if n > 100_000 {
            break;
        }
    }
    candidate
}

/// Root folder of the zip: the sanitized batch name (never empty).
fn batch_root(batch_name: &str, fallback_id: &str) -> String {
    let mut root = sanitize_export_stem(batch_name);
    if root.is_empty() {
        root = sanitize_export_stem(fallback_id);
    }
    if root.is_empty() {
        root = "lote".to_string();
    }
    root
}

fn fallback_title(item_type: &str, lang: &str) -> String {
    if is_en(lang) {
        return match item_type {
            "document" => "Document without title",
            "photo" => "Photo without title",
            _ => "Interview without title",
        }
        .to_string();
    }
    match item_type {
        "document" => "Documento sin título",
        "photo" => "Foto sin título",
        _ => "Entrevista sin título",
    }
    .to_string()
}

/// Folder name for one item: its ficha title, sanitized; short enough for
/// long Windows paths; never empty.
fn item_dir_base(title: &str, item_type: &str, lang: &str) -> String {
    let mut base = sanitize_export_stem(title);
    if base.is_empty() {
        base = sanitize_export_stem(&fallback_title(item_type, lang));
    }
    if base.is_empty() {
        base = "item".to_string();
    }
    let short: String = base.chars().take(80).collect();
    let short = short.trim().to_string();
    if short.is_empty() {
        "item".to_string()
    } else {
        short
    }
}

/// Unique folder name: on collision (case-insensitive, Windows reads them
/// as the same folder) append ` (2)`, ` (3)`, …
fn unique_dir(used: &mut HashSet<String>, base: &str) -> String {
    let mut candidate = base.to_string();
    let mut n: u32 = 2;
    while used.contains(&candidate.to_lowercase()) {
        candidate = format!("{base} ({n})");
        n = n.saturating_add(1);
    }
    used.insert(candidate.to_lowercase());
    candidate
}

/// CSV-injection guard: cells starting with `=`, `+`, `-` or `@` read as
/// formulas in Excel; an apostrophe prefix keeps them plain text.
fn csv_guard(cell: &str) -> String {
    if matches!(cell.chars().next(), Some('=' | '+' | '-' | '@')) {
        format!("'{cell}")
    } else {
        cell.to_string()
    }
}

/// One CSV field: injection-guarded, then RFC-4180 quoted when needed.
fn csv_field(cell: &str) -> String {
    let guarded = csv_guard(cell);
    if guarded.contains(['"', ',', '\n', '\r']) {
        format!("\"{}\"", guarded.replace('"', "\"\""))
    } else {
        guarded
    }
}

fn meta_str(meta: &serde_json::Value, key: &str) -> String {
    meta.get(key)
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_string()
}

fn meta_subject(meta: &serde_json::Value) -> String {
    match meta.get("subject") {
        Some(serde_json::Value::Array(arr)) => arr
            .iter()
            .filter_map(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join("; "),
        Some(serde_json::Value::String(s)) => s.trim().to_string(),
        _ => String::new(),
    }
}

fn type_label(item_type: &str, lang: &str) -> &'static str {
    if is_en(lang) {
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

fn role_label(role: &str, lang: &str) -> &'static str {
    if is_en(lang) {
        return match role {
            "interviewer" => "Interviewer",
            _ => "Interviewee",
        };
    }
    match role {
        "interviewer" => "Entrevistador/a",
        _ => "Entrevistado/a",
    }
}

fn participants_text(parts: &serde_json::Value, lang: &str) -> String {
    let dash = "—".to_string();
    let arr = match parts.as_array() {
        Some(a) => a,
        None => return dash,
    };
    let items: Vec<String> = arr
        .iter()
        .filter_map(|p| {
            let name = p.get("name")?.as_str()?.trim();
            if name.is_empty() {
                return None;
            }
            let role = p.get("role").and_then(|v| v.as_str()).unwrap_or("interviewee");
            Some(format!("{name} ({})", role_label(role, lang)))
        })
        .collect();
    if items.is_empty() {
        dash
    } else {
        items.join("; ")
    }
}

fn consent_status_text(status: Option<&str>, lang: &str) -> String {
    match status {
        Some("granted") => {
            if is_en(lang) {
                "Granted"
            } else {
                "Otorgado"
            }
        }
        Some("pending") => {
            if is_en(lang) {
                "Pending"
            } else {
                "Pendiente"
            }
        }
        Some("denied") => {
            if is_en(lang) {
                "Denied"
            } else {
                "Denegado"
            }
        }
        _ => {
            if is_en(lang) {
                "Not recorded"
            } else {
                "Sin marcar"
            }
        }
    }
    .to_string()
}

/// `ms` as `[hh:mm:ss]` for transcript lines (T4 S5).
fn transcript_time(ms: i64) -> String {
    let total = ms.max(0) / 1000;
    let h = total / 3600;
    let m = (total % 3600) / 60;
    let s = total % 60;
    format!("{h:02}:{m:02}:{s:02}")
}

/// Collapse embedded line breaks/tabs in segment text to single spaces so
/// every body line keeps its `[hh:mm:ss]` prefix. Runs of `\r`, `\n` and
/// `\t` become one space; R1-001 control characters left over from rows
/// stored before the store-side rejection are dropped; other characters
/// pass through untouched.
fn clean_transcript_text(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut pending_space = false;
    for ch in text.chars() {
        if ch == '\r' || ch == '\n' || ch == '\t' {
            pending_space = true;
        } else if ch.is_control() {
            // R1-001 leftover (Cc): drop it, it never renders as text.
        } else {
            if pending_space {
                if !out.ends_with(' ') {
                    out.push(' ');
                }
                pending_space = false;
            }
            out.push(ch);
        }
    }
    if pending_space && !out.ends_with(' ') {
        out.push(' ');
    }
    out
}

/// Drop Unicode control characters (Cc) from a stored speaker label.
/// The store rejects them in new labels (R1-001); old rows may still hold
/// them, and they must not reach `transcripción.txt` verbatim.
fn sanitize_transcript_speaker(label: &str) -> String {
    label.chars().filter(|c| !c.is_control()).collect()
}

/// `transcripción.txt` (T4 S5): one line per segment
/// `[hh:mm:ss] Hablante N: texto` (speaker part omitted when not
/// diarized), plus a short header with the models used. UTF-8.
fn transcript_txt(t: &crate::store::models::Transcript, lang: &str) -> String {
    let en = is_en(lang);
    let models: Vec<String> = t
        .models
        .iter()
        .map(|m| {
            let short: String = m.model_sha256.chars().take(8).collect();
            format!("{} {} ({short})", m.model_id, m.model_version)
        })
        .collect();
    let mut out = String::new();
    if en {
        out.push_str("Local transcription (unreviewed)\n");
        out.push_str(&format!("Models: {}\n", models.join(", ")));
        out.push_str(&format!(
            "Speakers: {}\n",
            if t.diarized { "yes" } else { "no" }
        ));
    } else {
        out.push_str("Transcripción local (sin revisar)\n");
        out.push_str(&format!("Modelos: {}\n", models.join(", ")));
        out.push_str(&format!(
            "Hablantes: {}\n",
            if t.diarized { "sí" } else { "no" }
        ));
    }
    out.push_str("---\n");
    for seg in &t.segments {
        let time = transcript_time(seg.start_ms);
        let text = clean_transcript_text(&seg.text);
        if t.diarized {
            let speaker = seg
                .speaker
                .as_deref()
                .map(sanitize_transcript_speaker)
                .filter(|s| !s.is_empty());
            if let Some(speaker) = speaker {
                if en {
                    out.push_str(&format!("[{time}] Speaker {speaker}: {text}\n"));
                } else {
                    out.push_str(&format!("[{time}] Hablante {speaker}: {text}\n"));
                }
            } else {
                out.push_str(&format!("[{time}] {text}\n"));
            }
        } else {
            out.push_str(&format!("[{time}] {text}\n"));
        }
    }
    out
}

/// `ms` audio time as `m:ss` (or `h:mm:ss` past the hour) for markers.
fn marker_time(ms: i64) -> String {
    let total = ms.max(0) / 1000;
    let h = total / 3600;
    let m = (total % 3600) / 60;
    let s = total % 60;
    if h > 0 {
        format!("{h}:{m:02}:{s:02}")
    } else {
        format!("{m}:{s:02}")
    }
}

fn withheld_note(lang: &str) -> &str {
    if is_en(lang) {
        "not reviewed, not exported"
    } else {
        "sin revisar, no se exporta"
    }
}

/// Human-readable `ficha.txt`: `Campo: valor` lines in the app language.
/// Unconfirmed capture date/place are withheld (empty with a note, never
/// the value); GPS coordinates never appear; the capture line is omitted
/// when the date is provisional.
#[allow(clippy::too_many_arguments)]
fn ficha_txt(
    title: &str,
    item_type: &str,
    captured_at: &str,
    metadata: &serde_json::Value,
    provisional: &[String],
    participants: &serde_json::Value,
    consent: Option<&crate::store::models::ConsentState>,
    markers: &[crate::store::models::Marker],
    media: &[String],
    lang: &str,
) -> String {
    let en = is_en(lang);
    let dash = "—";
    let date_prov = provisional.iter().any(|f| f == "date");
    let place_prov = provisional.iter().any(|f| f == "coverage");
    let date = meta_str(metadata, "date");
    let place = meta_str(metadata, "coverage");
    let withheld = withheld_note(lang);
    let show = |value: &str, unreviewed: bool| -> String {
        if unreviewed {
            withheld.to_string()
        } else if value.is_empty() {
            dash.to_string()
        } else {
            value.to_string()
        }
    };
    let mut lines = Vec::new();
    let field = |es: &str, en_label: &str| -> String {
        if en {
            en_label.to_string()
        } else {
            es.to_string()
        }
    };
    lines.push(format!("{}: {}", field("Título", "Title"), title));
    lines.push(format!(
        "{}: {}",
        field("Tipo", "Type"),
        type_label(item_type, lang)
    ));
    lines.push(format!("{}: {}", field("Fecha", "Date"), show(&date, date_prov)));
    lines.push(format!(
        "{}: {}",
        field("Lugar", "Place"),
        show(&place, place_prov)
    ));
    lines.push(format!(
        "{}: {}",
        field("Creador", "Creator"),
        show(&meta_str(metadata, "creator"), false)
    ));
    lines.push(format!(
        "{}: {}",
        field("Procedencia", "Source"),
        show(&meta_str(metadata, "source"), false)
    ));
    if item_type != "photo" {
        lines.push(format!(
            "{}: {}",
            field("Idioma", "Language"),
            show(&meta_str(metadata, "language"), false)
        ));
    }
    lines.push(format!(
        "{}: {}",
        field("Temas", "Subjects"),
        show(&meta_subject(metadata), false)
    ));
    lines.push(format!(
        "{}: {}",
        field("Derechos", "Rights"),
        show(&meta_str(metadata, "rights"), false)
    ));
    lines.push(format!(
        "{}: {}",
        field("Descripción", "Description"),
        show(&meta_str(metadata, "description"), false)
    ));
    if item_type == "interview" {
        lines.push(format!(
            "{}: {}",
            field("Participantes", "Participants"),
            participants_text(participants, lang)
        ));
        let status = consent.map(|c| c.status.as_str());
        let mut consent_line = consent_status_text(status, lang);
        if consent.map(|c| c.marked_later).unwrap_or(false) {
            consent_line.push_str(if en { " (marked later)" } else { " (marcado después)" });
        }
        lines.push(format!("{}: {consent_line}", field("Consentimiento", "Consent")));
        let marker_lines: Vec<String> = markers
            .iter()
            .map(|m| {
                let text = m.text.trim();
                if text.is_empty() {
                    marker_time(m.ms)
                } else {
                    format!("{} — {text}", marker_time(m.ms))
                }
            })
            .collect();
        lines.push(format!(
            "{}: {}",
            field("Marcadores", "Markers"),
            if marker_lines.is_empty() {
                if en {
                    "No markers".to_string()
                } else {
                    "Sin marcadores".to_string()
                }
            } else {
                marker_lines.join("; ")
            }
        ));
    }
    if !date_prov {
        lines.push(format!(
            "{}: {captured_at}",
            field("Fecha de captura", "Capture date")
        ));
    }
    lines.push(format!(
        "{}: {}",
        field("Archivos", "Files"),
        if media.is_empty() {
            dash.to_string()
        } else {
            media.join("; ")
        }
    ));
    lines.push(String::new());
    lines.join("\n")
}

fn csv_header(lang: &str) -> String {
    if is_en(lang) {
        "title,type,date,place,creator,source,language,subjects,rights,description,participants,consent,files"
            .to_string()
    } else {
        "título,tipo,fecha,lugar,creador,procedencia,idioma,temas,derechos,descripción,participantes,consentimiento,archivos"
            .to_string()
    }
}

/// `LEEME.txt`: short plain description of the layout, the excluded
/// items with their reason, and the unreviewed-fields note.
fn leeme_txt(
    batch_name: &str,
    exported: usize,
    excluded: &[super::ExcludedItem],
    unreviewed: usize,
    lang: &str,
    today: &str,
) -> String {
    let mut out = String::new();
    if is_en(lang) {
        out.push_str(&format!("{batch_name} — files for the PC\n"));
        out.push_str(&format!("Exported: {today}\n"));
        out.push_str("This zip opens on the computer: one folder per item with its record (ficha.txt), document pages and photos as JPG, interviews as AAC, and the fichas.csv spreadsheet (opens in Excel). When recognized text exists, it travels in a .txt next to its page or photo (página-01.txt, foto.txt). When a transcript exists, it travels next to its interview audio (transcripción.txt).\n");
        out.push_str("Folders: documents hold página-01.jpg (the edited version when there is one; the original stays in originales/) and página-01.txt with the recognized text when present, photos hold foto.jpg (same rule) and foto.txt with the recognized text when present, interviews hold audio.aac and transcripción.txt with the transcript when present.\n");
        if excluded.is_empty() {
            out.push_str(&format!("Excluded: none (every captured item travels, {exported} in total).\n"));
        } else {
            let n = excluded.len();
            if n == 1 {
                out.push_str("Not included (1): 1 interview without granted consent is not included.\n");
            } else {
                out.push_str(&format!("Not included ({n}): {n} interviews without granted consent are not included.\n"));
            }
        }
        if unreviewed > 0 {
            out.push_str("Note: \"not reviewed, not exported\" in date or place means it is still unreviewed on the phone and is not exported.\n");
        }
    } else {
        out.push_str(&format!("{batch_name} — archivos para la PC\n"));
        out.push_str(&format!("Exportado: {today}\n"));
        out.push_str("Este zip abre en la computadora: una carpeta por ítem con su ficha (ficha.txt), las páginas y fotos en JPG, las entrevistas en AAC y la planilla fichas.csv (abre en Excel). Cuando hay texto reconocido, viaja en un .txt junto a su página o foto (página-01.txt, foto.txt). Cuando hay transcripción, viaja junto al audio de su entrevista (transcripción.txt).\n");
        out.push_str("Carpetas: los documentos traen página-01.jpg (la versión editada cuando hay; la original queda en originales/) y página-01.txt con el texto reconocido cuando hay; las fotos traen foto.jpg (igual) y foto.txt con el texto reconocido cuando hay; las entrevistas traen audio.aac y transcripción.txt con la transcripción cuando hay.\n");
        if excluded.is_empty() {
            out.push_str(&format!(
                "No incluidos: ninguno (viaja todo lo capturado, {exported} en total).\n"
            ));
        } else {
            let n = excluded.len();
            if n == 1 {
                out.push_str("No incluidos (1): 1 entrevista sin consentimiento otorgado no se incluye.\n");
            } else {
                out.push_str(&format!("No incluidos ({n}): {n} entrevistas sin consentimiento otorgado no se incluyen.\n"));
            }
        }
        if unreviewed > 0 {
            out.push_str("Nota: «sin revisar, no se exporta» en fecha o lugar significa que está sin revisar en el teléfono y no se exporta.\n");
        }
    }
    out
}

enum PcSource {
    File(PathBuf),
    Bytes(Vec<u8>),
}

struct PcEntry {
    name: String,
    source: PcSource,
    bytes: u64,
}

/// Build the PC zip in `cache_dir/export/<lote>-<stamp>.pc.zip`. Streams
/// every payload file with a 1 MiB buffer and never loads files whole.
pub fn build_pc_package(
    store: &Store,
    batch_id: &str,
    cache_dir: &Path,
    free_override: Option<u64>,
    lang: &str,
) -> Result<BuiltPcPackage, String> {
    let (batch, work, excluded) = super::collect_work(store, batch_id)?;
    if work.is_empty() {
        return Err("No hay contenido para exportar: el lote no tiene ítems con contenido exportable".to_string());
    }

    let root = batch_root(&batch.name, &batch.id);
    let mut used_dirs = HashSet::new();
    let mut entries: Vec<PcEntry> = Vec::new();
    // One CSV row per item, in the same deterministic order.
    let mut csv_rows: Vec<String> = Vec::new();

    for w in &work {
        let title = super::item_title(&w.metadata, &w.item_type);
        let dir = unique_dir(&mut used_dirs, &item_dir_base(&title, &w.item_type, lang));
        let mut media: Vec<String> = Vec::new();
        match w.item_type.as_str() {
            "document" => {
                for (idx, page) in w.pages.iter().enumerate() {
                    let num = format!("{:02}", idx + 1);
                    let orig = page
                        .files
                        .iter()
                        .find(|f| f.role == "original")
                        .ok_or_else(|| {
                            format!("sin original: la página {num} no tiene su original")
                        })?;
                    let edited = page.files.iter().find(|f| f.role == "edited");
                    let main = edited.unwrap_or(orig);
                    if main.bytes == 0 || main.bytes > MAX_FILE_BYTES {
                        return Err(format!(
                            "un archivo supera el límite de 1 GiB y no se puede exportar (página-{num}.jpg)"
                        ));
                    }
                    entries.push(PcEntry {
                        name: format!("{root}/{dir}/página-{num}.jpg"),
                        source: PcSource::File(main.abs_path.clone()),
                        bytes: main.bytes,
                    });
                    media.push(format!("página-{num}.jpg"));
                    // D7 T45 S6: recognized text travels next to its page
                    // image (same stem + .txt, UTF-8). Only the main image
                    // gets a sibling; originales/ stays image-only.
                    if let Some(ocr) = &page.ocr {
                        let text_bytes = ocr.text.as_bytes().to_vec();
                        entries.push(PcEntry {
                            bytes: text_bytes.len() as u64,
                            name: format!("{root}/{dir}/página-{num}.txt"),
                            source: PcSource::Bytes(text_bytes),
                        });
                    }
                    if edited.is_some() {
                        if orig.bytes == 0 || orig.bytes > MAX_FILE_BYTES {
                            return Err(
                                "un archivo supera el límite de 1 GiB y no se puede exportar (originales)"
                                    .to_string(),
                            );
                        }
                        entries.push(PcEntry {
                            name: format!("{root}/{dir}/originales/página-{num}.jpg"),
                            source: PcSource::File(orig.abs_path.clone()),
                            bytes: orig.bytes,
                        });
                        media.push(format!("originales/página-{num}.jpg"));
                    }
                }
            }
            "photo" => {
                let orig = w
                    .files
                    .iter()
                    .find(|f| f.role == "original")
                    .ok_or_else(|| "sin original: la foto no tiene archivo para exportar".to_string())?;
                let edited = w.files.iter().find(|f| f.role == "edited");
                let main = edited.unwrap_or(orig);
                if main.bytes == 0 || main.bytes > MAX_FILE_BYTES {
                    return Err(
                        "un archivo supera el límite de 1 GiB y no se puede exportar (foto.jpg)"
                            .to_string(),
                    );
                }
                entries.push(PcEntry {
                    name: format!("{root}/{dir}/foto.jpg"),
                    source: PcSource::File(main.abs_path.clone()),
                    bytes: main.bytes,
                });
                media.push("foto.jpg".to_string());
                // D7 T45 S6: photo text next to its image (foto.txt, UTF-8).
                if let Some(ocr) = &w.ocr {
                    let text_bytes = ocr.text.as_bytes().to_vec();
                    entries.push(PcEntry {
                        bytes: text_bytes.len() as u64,
                        name: format!("{root}/{dir}/foto.txt"),
                        source: PcSource::Bytes(text_bytes),
                    });
                }
                if edited.is_some() {
                    if orig.bytes == 0 || orig.bytes > MAX_FILE_BYTES {
                        return Err(
                            "un archivo supera el límite de 1 GiB y no se puede exportar (originales/foto.jpg)"
                                .to_string(),
                        );
                    }
                    entries.push(PcEntry {
                        name: format!("{root}/{dir}/originales/foto.jpg"),
                        source: PcSource::File(orig.abs_path.clone()),
                        bytes: orig.bytes,
                    });
                    media.push("originales/foto.jpg".to_string());
                }
            }
            _ => {
                let audio = w
                    .files
                    .iter()
                    .find(|f| f.role == "audio")
                    .ok_or_else(|| "sin audio: la entrevista no tiene grabación para exportar".to_string())?;
                if audio.bytes == 0 || audio.bytes > MAX_FILE_BYTES {
                    return Err(
                        "un archivo supera el límite de 1 GiB y no se puede exportar (audio.aac)"
                            .to_string(),
                    );
                }
                entries.push(PcEntry {
                    name: format!("{root}/{dir}/audio.aac"),
                    source: PcSource::File(audio.abs_path.clone()),
                    bytes: audio.bytes,
                });
                media.push("audio.aac".to_string());
                // T4 S5: transcript next to its audio (transcripción.txt, UTF-8).
                if let Some(t) = &w.transcript {
                    let text_bytes = transcript_txt(t, lang).into_bytes();
                    entries.push(PcEntry {
                        bytes: text_bytes.len() as u64,
                        name: format!("{root}/{dir}/transcripción.txt"),
                        source: PcSource::Bytes(text_bytes),
                    });
                    media.push("transcripción.txt".to_string());
                }
            }
        }

        let date_prov = w.provisional.iter().any(|f| f == "date");
        let place_prov = w.provisional.iter().any(|f| f == "coverage");
        let date = if date_prov {
            String::new()
        } else {
            meta_str(&w.metadata, "date")
        };
        let place = if place_prov {
            String::new()
        } else {
            meta_str(&w.metadata, "coverage")
        };
        let consent_cell = match w.item_type.as_str() {
            "interview" => {
                let mut cell =
                    consent_status_text(w.consent.as_ref().map(|c| c.status.as_str()), lang);
                if w.consent.as_ref().map(|c| c.marked_later).unwrap_or(false) {
                    cell.push_str(if is_en(lang) {
                        " (marked later)"
                    } else {
                        " (marcado después)"
                    });
                }
                cell
            }
            _ => String::new(),
        };
        let parts_cell = match w.item_type.as_str() {
            "interview" => {
                let text = participants_text(&w.participants, lang);
                if text == "—" {
                    String::new()
                } else {
                    text
                }
            }
            _ => String::new(),
        };
        let lang_cell = if w.item_type == "photo" {
            String::new()
        } else {
            meta_str(&w.metadata, "language")
        };
        let row = [
            title.clone(),
            type_label(&w.item_type, lang).to_string(),
            date,
            place,
            meta_str(&w.metadata, "creator"),
            meta_str(&w.metadata, "source"),
            lang_cell,
            meta_subject(&w.metadata),
            meta_str(&w.metadata, "rights"),
            meta_str(&w.metadata, "description"),
            parts_cell,
            consent_cell,
            media.join("; "),
        ];
        csv_rows.push(row.iter().map(|c| csv_field(c)).collect::<Vec<_>>().join(","));

        let ficha = ficha_txt(
            &title,
            &w.item_type,
            &w.captured_at,
            &w.metadata,
            &w.provisional,
            &w.participants,
            w.consent.as_ref(),
            &w.markers,
            &media,
            lang,
        );
        let ficha_bytes = ficha.into_bytes();
        entries.push(PcEntry {
            bytes: ficha_bytes.len() as u64,
            name: format!("{root}/{dir}/ficha.txt"),
            source: PcSource::Bytes(ficha_bytes),
        });
    }

    let unreviewed_count = work.iter().filter(|w| !w.provisional.is_empty()).count();
    let today = chrono::Local::now().format("%Y-%m-%d %H:%M").to_string();
    let leeme = leeme_txt(&batch.name, work.len(), &excluded, unreviewed_count, lang, &today);
    let leeme_bytes = leeme.into_bytes();
    let mut csv_text = String::from("\u{FEFF}");
    csv_text.push_str(&csv_header(lang));
    csv_text.push('\n');
    for row in &csv_rows {
        csv_text.push_str(row);
        csv_text.push('\n');
    }
    let csv_bytes = csv_text.into_bytes();
    entries.push(PcEntry {
        bytes: csv_bytes.len() as u64,
        name: format!("{root}/fichas.csv"),
        source: PcSource::Bytes(csv_bytes),
    });
    entries.push(PcEntry {
        bytes: leeme_bytes.len() as u64,
        name: format!("{root}/LEEME.txt"),
        source: PcSource::Bytes(leeme_bytes),
    });

    // Limits before writing (counted on real bytes).
    let mut payload_bytes: u64 = 0;
    for e in &entries {
        payload_bytes = payload_bytes
            .checked_add(e.bytes)
            .ok_or_else(|| "el lote supera el límite de 100 GiB descomprimidos".to_string())?;
    }
    if entries.len() > MAX_ENTRIES {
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

    // Deterministic entry order: sorted by zip name.
    entries.sort_by(|a, b| a.name.cmp(&b.name));

    let stem = sanitize_export_stem(&batch.name);
    let stem = if stem.is_empty() {
        let fallback = sanitize_export_stem(&batch.id);
        if fallback.is_empty() {
            "lote".to_string()
        } else {
            fallback
        }
    } else {
        stem
    };
    let stamp = chrono::Local::now().format("%Y%m%d-%H%M").to_string();
    let export_dir = cache_dir.join("export");
    std::fs::create_dir_all(&export_dir)
        .map_err(|e| format!("no se pudo crear la carpeta de exportación: {e}"))?;
    let zip_path = unique_pc_zip_path(&export_dir, &stem, &stamp);
    let zip_name = zip_path
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .ok_or_else(|| "no se pudo crear el paquete: nombre inválido".to_string())?;

    {
        let file = File::create(&zip_path)
            .map_err(|e| format!("no se pudo crear el paquete: {e}"))?;
        let mut zip = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Stored)
            .large_file(true)
            .unix_permissions(0o644);
        let mut buf = vec![0u8; CHUNK];
        for entry in &entries {
            zip.start_file(&entry.name, opts)
                .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
            match &entry.source {
                PcSource::Bytes(bytes) => {
                    zip.write_all(bytes)
                        .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
                }
                PcSource::File(abs) => {
                    let mut reader = BufReader::with_capacity(
                        CHUNK,
                        File::open(abs).map_err(|e| format!("no se pudo leer el archivo: {e}"))?,
                    );
                    loop {
                        let n = reader
                            .read(&mut buf)
                            .map_err(|e| format!("no se pudo leer el archivo: {e}"))?;
                        if n == 0 {
                            break;
                        }
                        zip.write_all(&buf[..n])
                            .map_err(|e| format!("no se pudo escribir el paquete: {e}"))?;
                    }
                }
            }
        }
        zip.finish().map_err(|e| format!("no se pudo cerrar el paquete: {e}"))?;
    }

    let size_bytes = std::fs::metadata(&zip_path)
        .map_err(|e| format!("no se pudo medir el paquete: {e}"))?
        .len();

    Ok(BuiltPcPackage {
        zip_path,
        zip_rel: format!("export/{zip_name}"),
        size_bytes,
        payload_bytes,
        payload_files: entries.len(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pc_name_uses_pc_suffix_and_stamp() {
        assert_eq!(
            pc_zip_name_with_stamp("Archivo General, caja 12", "abc", "20261124-0315"),
            "Archivo General, caja 12-20261124-0315.pc.zip"
        );
        assert_eq!(
            pc_zip_name_with_stamp("   ", "fallback", "20261124-0315"),
            "fallback-20261124-0315.pc.zip"
        );
        let tricky = pc_zip_name_with_stamp("a/b\\c:d", "id", "20261124-0315");
        assert!(!tricky.contains('/'));
        assert!(!tricky.contains('\\'));
        assert!(tricky.ends_with(".pc.zip"));
    }

    #[test]
    fn csv_guard_prefixes_formula_cells() {
        assert_eq!(csv_guard("=1+1"), "'=1+1");
        assert_eq!(csv_guard("+5"), "'+5");
        assert_eq!(csv_guard("-3"), "'-3");
        assert_eq!(csv_guard("@dato"), "'@dato");
        assert_eq!(csv_guard("1923?"), "1923?");
        assert_eq!(csv_guard("normal"), "normal");
    }

    #[test]
    fn csv_field_quotes_when_needed() {
        assert_eq!(csv_field("a,b"), "\"a,b\"");
        assert_eq!(csv_field("di \"hola\""), "\"di \"\"hola\"\"\"");
        assert_eq!(csv_field("=1+1"), "'=1+1");
        assert_eq!(csv_field("-5, x"), "\"'-5, x\"");
    }

    #[test]
    fn colliding_titles_get_numbered_folders() {
        let mut used = HashSet::new();
        assert_eq!(unique_dir(&mut used, "Entrevista 00001"), "Entrevista 00001");
        assert_eq!(unique_dir(&mut used, "Entrevista 00001"), "Entrevista 00001 (2)");
        assert_eq!(unique_dir(&mut used, "entrevista 00001"), "entrevista 00001 (3)");
    }

    #[test]
    fn marker_time_formats() {
        assert_eq!(marker_time(0), "0:00");
        assert_eq!(marker_time(50_000), "0:50");
        assert_eq!(marker_time(3_661_000), "1:01:01");
    }

    #[test]
    fn transcript_time_formats_hh_mm_ss() {
        assert_eq!(transcript_time(0), "00:00:00");
        assert_eq!(transcript_time(12_000), "00:00:12");
        assert_eq!(transcript_time(3_661_000), "01:01:01");
    }

    #[test]
    fn transcript_txt_renders_header_and_speaker_lines() {
        use crate::store::models::{Transcript, TranscriptModel, TranscriptSegment};
        let diarized = Transcript {
            item_id: "e1".to_string(),
            segments: vec![
                TranscriptSegment {
                    start_ms: 12_000,
                    end_ms: 15_000,
                    text: "hola".to_string(),
                    speaker: Some("1".to_string()),
                },
                TranscriptSegment {
                    start_ms: 15_000,
                    end_ms: 18_000,
                    text: "chau".to_string(),
                    speaker: Some("2".to_string()),
                },
            ],
            models: vec![TranscriptModel {
                model_id: "moonshine-tiny-es".to_string(),
                model_version: "2026.01".to_string(),
                model_sha256: "a".repeat(64),
            }],
            diarized: true,
            created_at: "2026-11-24T10:00:00-03:00".to_string(),
            updated_at: "2026-11-24T10:01:00-03:00".to_string(),
        };
        let es = transcript_txt(&diarized, "es");
        assert!(es.contains("Transcripción local"), "header: {es}");
        assert!(es.contains("moonshine-tiny-es 2026.01 (aaaaaaaa)"), "models: {es}");
        assert!(es.contains("Hablantes: sí"), "diarized flag: {es}");
        assert!(es.contains("[00:00:12] Hablante 1: hola"), "line 1: {es}");
        assert!(es.contains("[00:00:15] Hablante 2: chau"), "line 2: {es}");
        let en = transcript_txt(&diarized, "en");
        assert!(en.contains("[00:00:12] Speaker 1: hola"), "en line: {en}");
        let plain = Transcript { diarized: false, segments: vec![TranscriptSegment {
            start_ms: 0, end_ms: 1000, text: "solo".to_string(), speaker: None,
        }], ..diarized };
        let plain_es = transcript_txt(&plain, "es");
        assert!(plain_es.contains("Hablantes: no"), "plain flag: {plain_es}");
        assert!(plain_es.contains("[00:00:00] solo"), "plain line omits speaker: {plain_es}");
        assert!(!plain_es.contains("Hablante 1"), "no speaker part: {plain_es}");
    }
}
