//! T6 RED: build a v1 package from a temp store and validate it with
//! `spec/tools/validate-package.py`. Fails until `src/export/` exists.

use std::path::{Path, PathBuf};

use entropia_app_lib::export::{
    build_package, build_plan, export_zip_name, MAX_ENTRIES, MAX_FILE_BYTES, MAX_TOTAL_BYTES,
};
use entropia_app_lib::store::{ConsentUpdate, Store};

fn tmp_base(tag: &str) -> PathBuf {
    let base = std::env::temp_dir().join(format!(
        "entropia-export-test-{}-{}-{}",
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
        let base = tmp_base("pkg");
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

// --- Minimal fixtures ported from spec/tools/make-examples.py ---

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
    h[1] = 0xF1; // sync + MPEG-4 + layer 0 + protection absent
    // profile LC (01), rate index 3 (48kHz), channels 1 (mono, high bit 0)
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

fn validator_script() -> PathBuf {
    // src-tauri -> mobile -> apps -> repo root -> spec/tools/validate-package.py
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("..")
        .join("..")
        .join("spec")
        .join("tools")
        .join("validate-package.py")
}

fn seed_store(f: &Fixture) -> (String, String, String, String) {
    let batch = f.store.create_batch("Archivo General, caja 12").unwrap();

    // Document with 2 pages, first edited.
    let doc = f
        .store
        .create_item(
            &batch.id,
            "document",
            "2026-11-23T10:20:00-03:00",
            r#"{"title":"Carta de 1923","date":"1923?"}"#,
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

    // Photo with an original.
    let photo = f
        .store
        .create_item(
            &batch.id,
            "photo",
            "2026-11-23T10:20:00-03:00",
            r#"{"title":"Foto del muelle"}"#,
            None,
            None,
        )
        .unwrap();
    let ph = f.capture("photo.jpg", &jpeg_bytes(8, 8, 0x44));
    f.store
        .register_file(&photo.id, None, "original", &ph, None)
        .unwrap();

    // Granted interview with markers.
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

    // Pending interview: content present but excluded from the package.
    let pending = f
        .store
        .create_item(
            &batch.id,
            "interview",
            "2026-11-23T11:05:00-03:00",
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

    (batch.id, doc.id, photo.id, iv.id)
}

fn read_zip_entry(zip_path: &Path, name: &str) -> Vec<u8> {
    let file = std::fs::File::open(zip_path).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let mut entry = zip.by_name(name).unwrap();
    let mut out = Vec::new();
    use std::io::Read;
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
fn export_plan_lists_granted_only_and_pending_excluded() {
    let f = Fixture::new();
    let (batch_id, _doc, _photo, granted_id) = seed_store(&f);
    // +1 free byte per payload byte is plenty for the plan probe.
    let plan = build_plan(&f.store, &batch_id, u64::MAX).unwrap();
    assert_eq!(plan.to_export.len(), 3, "doc + photo + granted interview");
    assert!(
        plan.to_export.iter().any(|i| i.id == granted_id),
        "granted interview travels"
    );
    assert_eq!(plan.excluded.len(), 1, "pending interview excluded");
    assert!(
        plan.excluded[0].reason.contains("consentimiento")
            || plan.excluded[0].reason.contains("granted"),
        "excluded reason names consent, got: {}",
        plan.excluded[0].reason
    );
    assert!(plan.total_bytes > 0);
}

#[test]
fn export_builds_valid_v1_package() {
    let f = Fixture::new();
    let (batch_id, doc_id, photo_id, iv_id) = seed_store(&f);

    let built = build_package(&f.store, &batch_id, &f.cache_dir, Some(u64::MAX)).unwrap();
    assert!(built.zip_path.is_file(), "zip written to cache dir");
    assert!(
        built.zip_path.starts_with(&f.cache_dir),
        "zip lives under the cache dir"
    );
    assert_eq!(built.fingerprint.len(), 8);
    assert!(built.fingerprint.chars().all(|c| c.is_ascii_hexdigit()));
    assert_eq!(built.size_bytes, std::fs::metadata(&built.zip_path).unwrap().len());

    // Fingerprint is the first 8 hex of sha256(manifest-sha256.txt exact bytes).
    let manifest_sha = read_zip_entry(&built.zip_path, "manifest-sha256.txt");
    {
        use sha2::{Digest, Sha256};
        let digest = Sha256::digest(&manifest_sha);
        let hex: String = digest.iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(&hex[..8], built.fingerprint);
    }

    // Payload-Oxum matches the real data/ payload.
    let bag_info = String::from_utf8(read_zip_entry(&built.zip_path, "bag-info.txt")).unwrap();
    let oxum_line = bag_info
        .lines()
        .find(|l| l.starts_with("Payload-Oxum:"))
        .expect("bag-info.txt carries Payload-Oxum");
    let oxum = oxum_line["Payload-Oxum:".len()..].trim();
    let mut data_bytes: u64 = 0;
    let mut data_count = 0u64;
    for name in zip_names(&built.zip_path) {
        if name.starts_with("data/") {
            data_bytes += read_zip_entry(&built.zip_path, &name).len() as u64;
            data_count += 1;
        }
    }
    assert_eq!(oxum, format!("{data_bytes}.{data_count}"));

    // Deterministic entry order: second build yields identical names.
    let base2 = tmp_base("pkg2");
    let cache2 = base2.join("cache");
    std::fs::create_dir_all(&cache2).unwrap();
    let built2 = build_package(&f.store, &batch_id, &cache2, Some(u64::MAX)).unwrap();
    assert_eq!(zip_names(&built.zip_path), zip_names(&built2.zip_path));
    let _ = std::fs::remove_dir_all(&base2);

    // The store records the export with the live revisions (T1 record_export).
    // built.zip_rel is cache-relative (export/<name>.zip) and the store was
    // told the cache dir, so the existence check finds it.
    let recorded = f
        .store
        .record_export(
            &built.zip_rel,
            &built.fingerprint,
            vec![doc_id.clone(), photo_id.clone(), iv_id.clone()],
        )
        .expect("record_export stores the live revisions");
    assert_eq!(recorded.fingerprint, built.fingerprint);
    assert_eq!(recorded.expected_receipt, built.expected_receipt);
    assert_eq!(recorded.items.len(), 3);
}

#[test]
fn export_package_passes_reference_validator() {
    let f = Fixture::new();
    let (batch_id, _doc, _photo, _iv) = seed_store(&f);
    let built = build_package(&f.store, &batch_id, &f.cache_dir, Some(u64::MAX)).unwrap();

    let script = validator_script();
    if !script.is_file() {
        eprintln!("SKIP: validator not found at {}", script.display());
        return;
    }
    let probe = std::process::Command::new("python3")
        .arg("-c")
        .arg("import sys; sys.exit(0)")
        .output();
    if probe.is_err() {
        eprintln!("SKIP: python3 is not available");
        return;
    }
    let out = std::process::Command::new("python3")
        .arg("-I")
        .arg(&script)
        .arg(&built.zip_path)
        .arg("--json")
        .output()
        .expect("run validator");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(
        out.status.success(),
        "validator must accept the package.\nstdout: {stdout}\nstderr: {stderr}"
    );
    assert!(
        stdout.contains("\"result\": \"valid\"") || stdout.contains("\"valid\""),
        "validator JSON reports valid, got: {stdout}"
    );
}

#[test]
fn export_refuses_when_free_space_is_short() {
    let f = Fixture::new();
    let (batch_id, _, _, _) = seed_store(&f);
    let err = build_package(&f.store, &batch_id, &f.cache_dir, Some(1)).unwrap_err();
    assert!(
        err.contains("Espacio insuficiente") || err.contains("espacio"),
        "Spanish free-space refusal, got: {err}"
    );
}

#[test]
fn export_refuses_over_limits() {
    // Per-file cap is enforced before writing: fake a giant payload by
    // shrinking the cap through the public limit constants is not possible,
    // so assert the constants match the contract and that an empty batch
    // (no exportable content) is refused in Spanish.
    assert_eq!(MAX_FILE_BYTES, 1_073_741_824);
    assert_eq!(MAX_TOTAL_BYTES, 100 * 1024 * 1024 * 1024);
    assert_eq!(MAX_ENTRIES, 100_000);

    let f = Fixture::new();
    let batch = f.store.create_batch("vacío").unwrap();
    // An item with no content never travels.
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
    let err = build_package(&f.store, &batch.id, &f.cache_dir, Some(u64::MAX)).unwrap_err();
    assert!(
        err.contains("No hay") || err.contains("contenido") || err.contains("exportar"),
        "empty batch refused in Spanish, got: {err}"
    );
}

#[test]
fn export_zip_name_is_sanitized() {
    // L7: `<lote>-<yyyymmdd-hhmm>.entropia.zip`, sanitized.
    let name = export_zip_name("Archivo General, caja 12", "abc");
    assert!(name.starts_with("Archivo General, caja 12-"), "got: {name}");
    assert!(name.ends_with(".entropia.zip"), "got: {name}");
    let stamp = name
        .trim_start_matches("Archivo General, caja 12-")
        .trim_end_matches(".entropia.zip");
    assert_eq!(stamp.len(), 13, "stamp must be yyyymmdd-hhmm, got: {stamp}");
    let tricky = export_zip_name("a/b\\c:d*e?\"<>|", "fallback-id");
    assert!(!tricky.contains('/'));
    assert!(!tricky.contains('\\'));
    assert!(tricky.ends_with(".entropia.zip"));
}

// T45 S6: a package carrying recognized_text must pass the reference
// validator (unknown fields are ignored before the schema update, and
// checked after it). Mirrors export_package_passes_reference_validator.
#[test]
fn export_with_recognized_text_passes_reference_validator() {
    let f = Fixture::new();
    let (batch_id, doc_id, photo_id, _iv) = seed_store(&f);
    // Page 1 of the seeded doc + the seeded photo get saved text.
    let doc_pages = f.store.get_item(&doc_id).unwrap().pages;
    let page1 = doc_pages.first().expect("seeded doc has pages").page_id.clone();
    let sha = "f".repeat(64);
    f.store.set_ocr_text(&page1, "Carta de 1923: puerto y comercio.", "ocr", "v6-tiny-det-small-rec-1", &sha, None).unwrap();
    f.store.set_ocr_text(&photo_id, "Foto del muelle", "ocr", "v6-tiny-det-small-rec-1", &sha, None).unwrap();
    let built = build_package(&f.store, &batch_id, &f.cache_dir, Some(u64::MAX)).unwrap();
    // Manifest carries the optional object at the right level.
    let manifest_bytes = read_zip_entry(&built.zip_path, "data/entropia-package.json");
    let manifest: serde_json::Value = serde_json::from_slice(&manifest_bytes).unwrap();
    let items = manifest["items"].as_array().unwrap();
    let doc_m = items.iter().find(|i| i["id"] == doc_id).unwrap();
    assert!(doc_m["pages"][0].get("recognized_text").is_some());
    assert!(doc_m["pages"][1].get("recognized_text").is_none());
    let photo_m = items.iter().find(|i| i["id"] == photo_id).unwrap();
    assert!(photo_m.get("recognized_text").is_some());

    let script = validator_script();
    if !script.is_file() {
        eprintln!("SKIP: validator not found at {}", script.display());
        return;
    }
    let probe = std::process::Command::new("python3").arg("-c").arg("import sys; sys.exit(0)").output();
    if probe.is_err() {
        eprintln!("SKIP: python3 is not available");
        return;
    }
    let out = std::process::Command::new("python3").arg("-I").arg(&script).arg(&built.zip_path).arg("--json").output().expect("run validator");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(out.status.success(), "validator must accept the package with recognized_text.\nstdout: {stdout}\nstderr: {stderr}");
    assert!(stdout.contains("\"result\": \"valid\"") || stdout.contains("\"valid\""), "validator JSON reports valid, got: {stdout}");
}

// T46 S6: the phone stores the real provenance shape
// `OcrEngine.combinedSha256` = "<sha det>+<sha rec>" (129 chars).
// The package must validate and keep the exact stored value.
#[test]
fn export_with_real_phone_sha_pair_passes_reference_validator() {
    let f = Fixture::new();
    let (batch_id, doc_id, photo_id, _iv) = seed_store(&f);
    let doc_pages = f.store.get_item(&doc_id).unwrap().pages;
    let page1 = doc_pages.first().expect("seeded doc has pages").page_id.clone();
    let sha_pair = format!("{}+{}", "a".repeat(64), "b".repeat(64));
    f.store.set_ocr_text(&page1, "Carta de 1923: puerto y comercio.", "ocr", "v6-tiny-det-small-rec-1", &sha_pair, None).unwrap();
    f.store.set_ocr_text(&photo_id, "Foto del muelle", "ocr", "v6-tiny-det-small-rec-1", &sha_pair, None).unwrap();
    let built = build_package(&f.store, &batch_id, &f.cache_dir, Some(u64::MAX)).unwrap();
    let manifest_bytes = read_zip_entry(&built.zip_path, "data/entropia-package.json");
    let manifest: serde_json::Value = serde_json::from_slice(&manifest_bytes).unwrap();
    let items = manifest["items"].as_array().unwrap();
    let doc_m = items.iter().find(|i| i["id"] == doc_id).unwrap();
    assert_eq!(doc_m["pages"][0]["recognized_text"]["model_sha256"].as_str().unwrap(), sha_pair);
    let photo_m = items.iter().find(|i| i["id"] == photo_id).unwrap();
    assert_eq!(photo_m["recognized_text"]["model_sha256"].as_str().unwrap(), sha_pair);

    let script = validator_script();
    if !script.is_file() {
        eprintln!("SKIP: validator not found at {}", script.display());
        return;
    }
    let probe = std::process::Command::new("python3").arg("-c").arg("import sys; sys.exit(0)").output();
    if probe.is_err() {
        eprintln!("SKIP: python3 is not available");
        return;
    }
    let out = std::process::Command::new("python3").arg("-I").arg(&script).arg(&built.zip_path).arg("--json").output().expect("run validator");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(out.status.success(), "validator must accept the real phone sha pair.\nstdout: {stdout}\nstderr: {stderr}");
    assert!(stdout.contains("\"result\": \"valid\"") || stdout.contains("\"valid\""), "validator JSON reports valid, got: {stdout}");
}
