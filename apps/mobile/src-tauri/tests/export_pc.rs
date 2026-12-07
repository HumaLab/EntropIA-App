//! R8 RED/GREEN: the «para la PC» zip is readable, complete and safe.
//! Fails until `src/export/pc.rs` exists. Never touches package-v1.

use std::io::Read;
use std::path::{Path, PathBuf};

use entropia_app_lib::export::pc::{build_pc_package, pc_zip_name};
use entropia_app_lib::store::{ConsentUpdate, Store};

fn tmp_base(tag: &str) -> PathBuf {
    let base = std::env::temp_dir().join(format!(
        "entropia-pc-test-{}-{}-{}",
        std::process::id(),
        tag,
        uuid::Uuid::new_v4()
    ));
    std::fs::create_dir_all(&base).unwrap();
    base
}

struct Fixture {
    base: PathBuf,
    files_dir: PathBuf,
    cache_dir: PathBuf,
    store: Store,
}

impl Fixture {
    fn new() -> Self {
        let base = tmp_base("pc");
        let files_dir = base.join("files");
        let cache_dir = base.join("cache");
        std::fs::create_dir_all(&files_dir).unwrap();
        std::fs::create_dir_all(&cache_dir).unwrap();
        let store = Store::open_in_memory(&files_dir).unwrap();
        store.set_cache_dir(&cache_dir);
        Fixture {
            base,
            files_dir,
            cache_dir,
            store,
        }
    }

    fn capture(&self, name: &str, bytes: &[u8]) -> String {
        let path = self.files_dir.join(name);
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent).unwrap();
        }
        std::fs::write(&path, bytes).unwrap();
        path.to_string_lossy().to_string()
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.base);
    }
}

const DQT_LUMA: [u8; 64] = [
    16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56,
    14, 17, 22, 29, 51, 87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104,
    113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99,
];

fn jpeg_bytes(width: u16, height: u16, seed: u8) -> Vec<u8> {
    let seed = if seed == 0xFF { 0x0E } else { seed };
    let mut out = Vec::new();
    out.extend_from_slice(b"\xff\xd8");
    out.extend_from_slice(&[0xFF, 0xE0, 0x00, 0x10]);
    out.extend_from_slice(b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00");
    out.extend_from_slice(&[0xFF, 0xDB, 0x00, 0x43, 0x00]);
    out.extend_from_slice(&DQT_LUMA);
    out.extend_from_slice(&[
        0xFF, 0xC0, 0x00, 0x0B, 0x08, (height >> 8) as u8, (height & 0xFF) as u8,
        (width >> 8) as u8, (width & 0xFF) as u8, 0x01, 0x01, 0x11, 0x00,
    ]);
    let li: [u8; 16] = {
        let mut a = [0u8; 16];
        a[0] = 0;
        a[1] = 1;
        a
    };
    out.extend_from_slice(&[0xFF, 0xC4, 0x00, 0x14, 0x00]);
    out.extend_from_slice(&li);
    out.push(0x00);
    out.extend_from_slice(&[0xFF, 0xC4, 0x00, 0x14, 0x10]);
    out.extend_from_slice(&li);
    out.push(0x00);
    out.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00]);
    out.push(seed);
    out.extend_from_slice(b"\xff\xd9");
    out
}

fn adts_frame(payload_len: usize) -> Vec<u8> {
    let frame_length = 7 + payload_len;
    let mut h = [0u8; 7];
    h[0] = 0xFF;
    h[1] = 0xF1;
    h[2] = (1 << 6) | (3 << 2);
    h[3] = ((frame_length >> 11) & 0x03) as u8 | (1 << 6);
    h[4] = ((frame_length >> 3) & 0xFF) as u8;
    h[5] = (((frame_length & 0x07) << 5) | 0x1F) as u8;
    h[6] = 0xFC;
    let mut out = h.to_vec();
    out.extend(std::iter::repeat_n(0u8, payload_len));
    out
}

fn adts_bytes(frames: usize) -> Vec<u8> {
    let mut out = Vec::new();
    for _ in 0..frames {
        out.extend(adts_frame(100));
    }
    out
}

fn adts_duration_ms(frames: usize) -> i64 {
    ((frames as u64 * 1024 * 1000) as f64 / 48000.0 + 0.5) as i64
}

fn seed_store(f: &Fixture) -> String {
    let batch = f.store.create_batch("Lote prueba").unwrap();

    // Document with 2 pages, first edited (edited travels as the page,
    // the original stays under originales/).
    let doc = f
        .store
        .create_item(
            &batch.id,
            "document",
            "2026-11-23T10:20:00-03:00",
            r#"{"title":"Carta de 1923","date":"1923?","creator":"J. G.","coverage":"Museo","source":"AGN","language":"es","subject":"cartas; puerto","rights":"uso académico","description":"Carta del puerto"}"#,
            None,
            None,
        )
        .unwrap();
    let p1 = f.capture("doc-p1.jpg", &jpeg_bytes(8, 8, 0x11));
    let page1 = f.store.add_page(&doc.id, &p1).unwrap();
    let p1e = f.capture("doc-p1-edited.jpg", &jpeg_bytes(8, 8, 0x22));
    f.store.add_edited(&page1.page_id, &p1e, None).unwrap();
    let p2 = f.capture("doc-p2.jpg", &jpeg_bytes(8, 8, 0x33));
    f.store.add_page(&doc.id, &p2).unwrap();

    // Same title: the folder gets ` (2)`.
    let clash = f
        .store
        .create_item(
            &batch.id,
            "document",
            "2026-11-23T10:21:00-03:00",
            r#"{"title":"Carta de 1923","date":"1924?"}"#,
            None,
            None,
        )
        .unwrap();
    let cp = f.capture("clash.jpg", &jpeg_bytes(8, 8, 0x55));
    f.store.add_page(&clash.id, &cp).unwrap();

    // Photo whose title starts with `=`: the CSV cell must be guarded.
    let photo = f
        .store
        .create_item(
            &batch.id,
            "photo",
            "2026-11-23T10:22:00-03:00",
            r#"{"title":"=Foto trampa","coverage":"Depósito"}"#,
            None,
            None,
        )
        .unwrap();
    let ph = f.capture("photo.jpg", &jpeg_bytes(8, 8, 0x44));
    f.store
        .register_file(&photo.id, None, "original", &ph, None)
        .unwrap();
    let phe = f.capture("photo-edited.jpg", &jpeg_bytes(8, 8, 0x66));
    f.store
        .register_file(&photo.id, None, "edited", &phe, None)
        .unwrap();

    // Granted interview with participants and markers.
    let iv = f
        .store
        .create_item(
            &batch.id,
            "interview",
            "2026-11-23T11:05:00-03:00",
            r#"{"title":"Entrevista a J. G.","language":"es"}"#,
            Some(r#"[{"name":"Ana","role":"interviewer"},{"name":"J. G.","role":"interviewee"}]"#),
            None,
        )
        .unwrap();
    let audio = adts_bytes(10);
    let duration = adts_duration_ms(10);
    let au = f.capture("iv.aac", &audio);
    f.store
        .register_file(&iv.id, None, "audio", &au, Some(duration))
        .unwrap();
    f.store
        .set_consent(
            &iv.id,
            ConsentUpdate {
                status: Some("granted".to_string()),
                start_ms: Some(0),
                end_ms: Some(100),
                formula: Some(
                    "Soy Ana, del proyecto Puerto. ¿Aceptás que grabe esta entrevista?".to_string(),
                ),
                formula_version: Some(2),
                allow_transcription_service: Some(false),
                allow_cloud_storage: Some(true),
                ..Default::default()
            },
        )
        .unwrap();
    f.store.add_marker(&iv.id, 50, "habla del puerto").unwrap();
    f.store.add_marker(&iv.id, 150, "corte").unwrap();

    // Provisional capture date/place: empty in CSV, flagged in ficha.
    let prov = f
        .store
        .create_item(
            &batch.id,
            "photo",
            "2026-11-23T10:23:00-03:00",
            r#"{"title":"Foto sin revisar","date":"2026-11-23 10:23","coverage":"-34.90, -56.16"}"#,
            None,
            Some(r#"["date","coverage"]"#),
        )
        .unwrap();
    let pph = f.capture("prov.jpg", &jpeg_bytes(8, 8, 0x77));
    f.store
        .register_file(&prov.id, None, "original", &pph, None)
        .unwrap();

    // Pending interview: excluded, listed in LEEME with its reason.
    let pending = f
        .store
        .create_item(
            &batch.id,
            "interview",
            "2026-11-23T11:06:00-03:00",
            r#"{"title":"Entrevista pendiente","language":"es"}"#,
            None,
            None,
        )
        .unwrap();
    let pau = f.capture("pending.aac", &adts_bytes(5));
    f.store
        .register_file(
            &pending.id,
            None,
            "audio",
            &pau,
            Some(adts_duration_ms(5)),
        )
        .unwrap();

    batch.id
}

fn read_zip_entry(zip_path: &Path, name: &str) -> Vec<u8> {
    let file = std::fs::File::open(zip_path).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let mut entry = zip.by_name(name).unwrap();
    let mut out = Vec::new();
    entry.read_to_end(&mut out).unwrap();
    out
}

fn zip_names(zip_path: &Path) -> Vec<String> {
    let file = std::fs::File::open(zip_path).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    (0..zip.len())
        .map(|i| zip.by_index(i).unwrap().name().to_string())
        .collect()
}

#[test]
fn pc_builds_readable_zip_with_folders_ficha_csv_and_leeme() {
    let f = Fixture::new();
    let batch_id = seed_store(&f);

    let built = build_pc_package(&f.store, &batch_id, &f.cache_dir, Some(u64::MAX), "es").unwrap();
    assert!(built.zip_path.is_file(), "zip written to cache dir");
    assert!(built.zip_path.starts_with(&f.cache_dir));
    assert!(built.zip_rel.starts_with("export/"));
    assert!(built.zip_rel.ends_with(".pc.zip"));

    let names = zip_names(&built.zip_path);
    let root = "Lote prueba";
    // Documents: edited page travels as the page, original under originales/.
    // (Work sorts by id, so either «Carta de 1923» folder may hold the edit.)
    let doc_mains: Vec<&String> = names
        .iter()
        .filter(|n| n.ends_with("/página-01.jpg") && !n.contains("originales"))
        .collect();
    assert_eq!(doc_mains.len(), 2, "both docs travel page 1, got: {names:?}");
    let with_orig: Vec<&String> = names
        .iter()
        .filter(|n| n.contains("originales/página-01.jpg"))
        .collect();
    assert_eq!(with_orig.len(), 1, "exactly one edited page, got: {names:?}");
    let edited_folder = with_orig[0]
        .rsplit_once("/originales/")
        .map(|(folder, _)| folder.to_string())
        .unwrap();
    assert!(
        names.contains(&format!("{edited_folder}/página-01.jpg"))
            && names.contains(&format!("{edited_folder}/página-02.jpg")),
        "edited doc keeps both pages, got: {names:?}"
    );
    assert!(!names.iter().any(|n| n.contains("originales/página-02.jpg")));
    // Collision: same title gets ` (2)`.
    let mut doc_folders: Vec<String> = doc_mains
        .iter()
        .map(|n| n.rsplit_once('/').map(|(d, _)| d.to_string()).unwrap())
        .collect();
    doc_folders.sort();
    assert_eq!(doc_folders.len(), 2);
    assert!(
        doc_folders.iter().any(|d| d.ends_with(" (2)"))
            && doc_folders.iter().any(|d| !d.ends_with(" (2)")) && doc_folders[0] != doc_folders[1],
        "colliding title gets a suffix, got: {doc_folders:?}"
    );
    let clash_folder = doc_folders
        .into_iter()
        .find(|d| *d != edited_folder)
        .unwrap();
    assert!(names.contains(&format!("{clash_folder}/página-01.jpg")));
    // Photo: edited travels as foto.jpg, original under originales/.
    assert!(names.contains(&format!("{root}/=Foto trampa/foto.jpg")));
    assert!(names.contains(&format!("{root}/=Foto trampa/originales/foto.jpg")));
    // Interview: single AAC.
    assert!(names.contains(&format!("{root}/Entrevista a J. G/audio.aac")));
    // Provisional photo: no edited version, plain foto.jpg.
    assert!(names.contains(&format!("{root}/Foto sin revisar/foto.jpg")));
    // Every item carries its ficha.
    for dir in names
        .iter()
        .filter(|n| n.ends_with("/ficha.txt"))
        .map(|n| n.rsplit_once('/').map(|(d, _)| d.to_string()).unwrap())
    {
        assert!(dir.starts_with(&format!("{root}/")));
    }
    assert_eq!(
        names.iter().filter(|n| n.ends_with("/ficha.txt")).count(),
        5,
        "one ficha per exported item, got: {names:?}"
    );
    // Root files.
    assert!(names.contains(&format!("{root}/fichas.csv")));
    assert!(names.contains(&format!("{root}/LEEME.txt")));
    // The pending interview travels nowhere.
    assert!(
        !names.iter().any(|n| n.contains("Entrevista pendiente")),
        "pending interview must not travel"
    );

    // STORED like the package path (readable without special tooling).
    {
        let file = std::fs::File::open(&built.zip_path).unwrap();
        let mut zip = zip::ZipArchive::new(file).unwrap();
        for i in 0..zip.len() {
            let entry = zip.by_index(i).unwrap();
            assert_eq!(
                entry.compression(),
                zip::CompressionMethod::Stored,
                "entry {} must be STORED",
                entry.name()
            );
        }
    }

    // The edited page really is the edited bytes (not the original).
    let main = read_zip_entry(&built.zip_path, &format!("{edited_folder}/página-01.jpg"));
    assert_eq!(main, jpeg_bytes(8, 8, 0x22));
    let orig = read_zip_entry(
        &built.zip_path,
        &format!("{edited_folder}/originales/página-01.jpg"),
    );
    assert_eq!(orig, jpeg_bytes(8, 8, 0x11));

    // fichas.csv: BOM for Excel, Spanish header, one row per item.
    let csv = read_zip_entry(&built.zip_path, &format!("{root}/fichas.csv"));
    assert!(csv.starts_with(&[0xEF, 0xBB, 0xBF]), "CSV must start with the UTF-8 BOM");
    let text = String::from_utf8(csv).unwrap();
    let mut lines: Vec<&str> = text.lines().collect();
    assert_eq!(
        lines.remove(0).trim_start_matches('\u{FEFF}'),
        "título,tipo,fecha,lugar,creador,procedencia,idioma,temas,derechos,descripción,participantes,consentimiento,archivos"
    );
    assert_eq!(lines.len(), 5, "one row per exported item, got: {lines:?}");
    let injection = lines.iter().find(|l| l.contains("Foto trampa")).unwrap();
    assert!(
        injection.contains("'=Foto trampa"),
        "cells starting with = must be guarded, got: {injection}"
    );
    let provisional = lines.iter().find(|l| l.contains("Foto sin revisar")).unwrap();
    let cells: Vec<&str> = provisional.split(',').collect();
    // fecha (2) and lugar (3) travel empty while unreviewed.
    assert_eq!(cells[2], "", "unreviewed date stays empty, got: {provisional}");
    assert_eq!(cells[3], "", "unreviewed place stays empty, got: {provisional}");
    let granted = lines.iter().find(|l| l.contains("Entrevista a J")).unwrap();
    assert!(granted.contains("Otorgado"), "consent state travels, got: {granted}");
    assert!(granted.contains("Ana (Entrevistador/a)"), "participants travel, got: {granted}");
    assert!(granted.contains("audio.aac"), "media list travels, got: {granted}");

    // ficha.txt: provisional date/place withheld with a note, never the value.
    let ficha = String::from_utf8(read_zip_entry(
        &built.zip_path,
        &format!("{root}/Foto sin revisar/ficha.txt"),
    ))
    .unwrap();
    assert!(ficha.contains("Título: Foto sin revisar"), "got: {ficha}");
    assert!(ficha.contains("sin revisar, no se exporta"), "withheld note, got: {ficha}");
    assert!(!ficha.contains("2026-11-23 10:23"), "provisional date must not leak, got: {ficha}");
    assert!(!ficha.contains("-34.90"), "provisional place must not leak, got: {ficha}");
    assert!(!ficha.contains("-56.16"), "provisional place must not leak, got: {ficha}");
    assert!(!ficha.contains("Fecha de captura"), "capture line omitted when date provisional, got: {ficha}");
    for name in &names {
        let bytes = read_zip_entry(&built.zip_path, name);
        let hay = String::from_utf8_lossy(&bytes);
        assert!(!hay.contains("2026-11-23 10:23"), "provisional date in {name}");
        assert!(!hay.contains("-34.90"), "provisional place in {name}");
    }
    let interview_ficha = String::from_utf8(read_zip_entry(
        &built.zip_path,
        &format!("{root}/Entrevista a J. G/ficha.txt"),
    ))
    .unwrap();
    assert!(interview_ficha.contains("Participantes: Ana (Entrevistador/a); J. G. (Entrevistado/a)"), "got: {interview_ficha}");
    assert!(interview_ficha.contains("Consentimiento: Otorgado"), "got: {interview_ficha}");
    assert!(interview_ficha.contains("0:00 — habla del puerto"), "markers carry times, got: {interview_ficha}");

    // LEEME hides excluded titles, keeps count and reason, and matches the new note.
    let leeme = String::from_utf8(read_zip_entry(&built.zip_path, &format!("{root}/LEEME.txt"))).unwrap();
    assert!(!leeme.contains("Entrevista pendiente"), "excluded titles must not appear, got: {leeme}");
    assert!(leeme.contains("sin consentimiento otorgado"), "reason travels, got: {leeme}");
    assert!(leeme.contains("página-01.jpg"), "layout described, got: {leeme}");
    assert!(leeme.contains("sin revisar, no se exporta"), "note matches new convention, got: {leeme}");

    // The PC zip is never recorded as an export (no receipt flow).
    let exports = f.store.list_exports(&batch_id).unwrap();
    assert!(exports.is_empty(), "PC zips must not touch the exports table");
}

#[test]
fn pc_uses_app_language_for_ficha_csv_and_leeme() {
    let f = Fixture::new();
    let batch_id = seed_store(&f);

    let built = build_pc_package(&f.store, &batch_id, &f.cache_dir, Some(u64::MAX), "en").unwrap();
    let names = zip_names(&built.zip_path);
    let csv_name = names.iter().find(|n| n.ends_with("fichas.csv")).unwrap().clone();
    let csv = String::from_utf8(read_zip_entry(&built.zip_path, &csv_name)).unwrap();
    assert!(
        csv.contains("title,type,date,place,creator,source,language"),
        "English header, got: {}",
        csv.lines().next().unwrap()
    );
    assert!(csv.contains("Granted"), "English consent, got: {csv}");
    let leeme_name = names.iter().find(|n| n.ends_with("LEEME.txt")).unwrap().clone();
    let leeme = String::from_utf8(read_zip_entry(&built.zip_path, &leeme_name)).unwrap();
    assert!(leeme.contains("files for the PC"), "got: {leeme}");
    let ficha_name = names.iter().find(|n| n.contains("Foto sin revisar")).unwrap().clone();
    let ficha_dir = ficha_name.rsplit_once('/').unwrap().0;
    let root = ficha_dir.rsplit_once('/').map(|(r, _)| r).unwrap_or(ficha_dir);
    let _ = root;
    let ficha = String::from_utf8(read_zip_entry(
        &built.zip_path,
        &format!("{}/Foto sin revisar/ficha.txt", names[0].split('/').next().unwrap()),
    ))
    .unwrap();
    assert!(ficha.contains("Title: Foto sin revisar"), "got: {ficha}");
    assert!(ficha.contains("not reviewed, not exported"), "got: {ficha}");
    assert!(!ficha.contains("2026-11-23 10:23"), "provisional date must not leak, got: {ficha}");
    assert!(!ficha.contains("-34.90"), "provisional place must not leak, got: {ficha}");
    assert!(!ficha.contains("Capture date"), "capture line omitted when date provisional, got: {ficha}");
    assert!(!leeme.contains("Entrevista pendiente"), "excluded titles must not appear, got: {leeme}");
    assert!(leeme.contains("without granted consent"), "got: {leeme}");
    assert!(leeme.contains("not reviewed, not exported"), "got: {leeme}");
}

#[test]
fn pc_refuses_when_free_space_is_short() {
    let f = Fixture::new();
    let batch_id = seed_store(&f);
    let err = build_pc_package(&f.store, &batch_id, &f.cache_dir, Some(1), "es").unwrap_err();
    assert!(
        err.contains("Espacio insuficiente") || err.contains("espacio"),
        "Spanish free-space refusal, got: {err}"
    );
}

#[test]
fn pc_refuses_empty_batches_and_names_the_zip() {
    let f = Fixture::new();
    let batch = f.store.create_batch("vacío").unwrap();
    let _empty = f
        .store
        .create_item(
            &batch.id,
            "document",
            "2026-11-23T10:20:00-03:00",
            r#"{"title":"Sin páginas"}"#,
            None,
            None,
        )
        .unwrap();
    let err = build_pc_package(&f.store, &batch.id, &f.cache_dir, Some(u64::MAX), "es").unwrap_err();
    assert!(
        err.contains("No hay") || err.contains("contenido") || err.contains("exportar"),
        "empty batch refused in Spanish, got: {err}"
    );

    let name = pc_zip_name("Lote prueba", "abc");
    assert!(name.starts_with("Lote prueba-"), "got: {name}");
    assert!(name.ends_with(".pc.zip"), "got: {name}");
    let stamp = name
        .trim_start_matches("Lote prueba-")
        .trim_end_matches(".pc.zip");
    assert_eq!(stamp.len(), 13, "stamp must be yyyymmdd-hhmm, got: {stamp}");
}

// D7 T45 S6: recognized text travels next to its image as UTF-8 .txt
// (same stem + .txt), and LEEME names that layout.
#[test]
fn pc_writes_recognized_text_next_to_the_image() {
    let f = Fixture::new();
    let batch = f.store.create_batch("Lote txt").unwrap();
    let doc = f
        .store
        .create_item(&batch.id, "document", "2026-11-23T10:20:00-03:00", r#"{"title":"Carta"}"#, None, None)
        .unwrap();
    let p1 = f.capture("d1.jpg", &jpeg_bytes(8, 8, 0x11));
    let page1 = f.store.add_page(&doc.id, &p1).unwrap();
    let p2 = f.capture("d2.jpg", &jpeg_bytes(8, 8, 0x22));
    let _page2 = f.store.add_page(&doc.id, &p2).unwrap();
    let photo = f
        .store
        .create_item(&batch.id, "photo", "2026-11-23T10:20:00-03:00", r#"{"title":"Foto"}"#, None, None)
        .unwrap();
    let ph = f.capture("ph.jpg", &jpeg_bytes(8, 8, 0x33));
    f.store.register_file(&photo.id, None, "original", &ph, None).unwrap();
    let photo_plain = f
        .store
        .create_item(&batch.id, "photo", "2026-11-23T10:20:00-03:00", r#"{"title":"Otra"}"#, None, None)
        .unwrap();
    let ph2 = f.capture("ph2.jpg", &jpeg_bytes(8, 8, 0x44));
    f.store.register_file(&photo_plain.id, None, "original", &ph2, None).unwrap();
    let sha = "d".repeat(64);
    f.store.set_ocr_text(&page1.page_id, "hola mundo pa\u{e1}gina 1", "ocr", "v1", &sha, None).unwrap();
    f.store.set_ocr_text(&photo.id, "texto foto", "ocr", "v1", &sha, None).unwrap();

    let built = build_pc_package(&f.store, &batch.id, &f.cache_dir, Some(u64::MAX), "es").unwrap();
    let names = zip_names(&built.zip_path);
    let root = "Lote txt";
    // One doc folder and two photo folders (titles differ, no collision).
    let doc_txt = names.iter().find(|n| n.ends_with("/p\u{e1}gina-01.txt")).expect("page txt travels");
    assert!(doc_txt.starts_with(&format!("{root}/")));
    let doc_dir = doc_txt.rsplit_once('/').unwrap().0;
    assert!(names.contains(&format!("{doc_dir}/p\u{e1}gina-01.jpg")), "txt sits next to its page image");
    assert!(!names.iter().any(|n| n.ends_with("/p\u{e1}gina-02.txt")), "page without text has no txt");
    let foto_txt = names.iter().find(|n| n.ends_with("/foto.txt") && n.contains("/Foto/")).expect("photo txt travels");
    let foto_dir = foto_txt.rsplit_once('/').unwrap().0;
    assert!(names.contains(&format!("{foto_dir}/foto.jpg")));
    assert!(!names.iter().any(|n| n.ends_with("/foto.txt") && n.contains("/Otra/")), "photo without text has no txt");
    // UTF-8 bytes, exact text.
    let txt = read_zip_entry(&built.zip_path, doc_txt);
    assert_eq!(txt, "hola mundo pa\u{e1}gina 1".as_bytes());
    let ftxt = read_zip_entry(&built.zip_path, foto_txt);
    assert_eq!(ftxt, b"texto foto");
    // LEEME lists the layout including the .txt siblings.
    let leeme = String::from_utf8(read_zip_entry(&built.zip_path, &format!("{root}/LEEME.txt"))).unwrap();
    assert!(leeme.contains("p\u{e1}gina-01.txt") || leeme.contains(".txt junto"), "LEEME mentions the txt siblings, got: {leeme}");
    assert!(leeme.contains("foto.txt"), "LEEME mentions foto.txt, got: {leeme}");
    assert!(leeme.contains("p\u{e1}gina-01.jpg"), "LEEME keeps the jpg layout, got: {leeme}");
}

#[test]
fn pc_mentions_txt_siblings_in_english_leeme() {
    let f = Fixture::new();
    let batch = f.store.create_batch("Box txt").unwrap();
    let photo = f
        .store
        .create_item(&batch.id, "photo", "2026-11-23T10:20:00-03:00", r#"{"title":"Shot"}"#, None, None)
        .unwrap();
    let ph = f.capture("s.jpg", &jpeg_bytes(8, 8, 0x55));
    f.store.register_file(&photo.id, None, "original", &ph, None).unwrap();
    f.store.set_ocr_text(&photo.id, "hello", "ocr", "v1", &"e".repeat(64), None).unwrap();
    let built = build_pc_package(&f.store, &batch.id, &f.cache_dir, Some(u64::MAX), "en").unwrap();
    let names = zip_names(&built.zip_path);
    let leeme_name = names.iter().find(|n| n.ends_with("LEEME.txt")).unwrap().clone();
    let leeme = String::from_utf8(read_zip_entry(&built.zip_path, &leeme_name)).unwrap();
    assert!(leeme.contains("foto.txt") || leeme.contains(".txt"), "English LEEME mentions txt, got: {leeme}");
}
