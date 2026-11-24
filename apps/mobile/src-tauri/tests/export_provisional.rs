//! R6 S6c export rules: unconfirmed marked values are omitted from the
//! manifest metadata (field absent, as if empty), marks never leak into
//! the manifest, and the plan counts items pending review.

use std::io::Read;
use std::path::{Path, PathBuf};

use entropia_app_lib::export::{build_package, build_plan};
use entropia_app_lib::store::Store;

fn tmp_base(tag: &str) -> PathBuf {
    let base = std::env::temp_dir().join(format!(
        "entropia-provisional-test-{}-{}-{}",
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

fn read_manifest(zip_path: &Path) -> serde_json::Value {
    let file = std::fs::File::open(zip_path).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let mut entry = zip.by_name("data/entropia-package.json").unwrap();
    let mut buf = Vec::new();
    entry.read_to_end(&mut buf).unwrap();
    serde_json::from_slice(&buf).unwrap()
}

#[test]
fn unconfirmed_marked_values_are_omitted_from_the_manifest() {
    let f = Fixture::new();
    let batch = f.store.create_batch("Caja 12").unwrap();

    // Document with both capture fields pending review.
    let doc = f
        .store
        .create_item(
            &batch.id,
            "document",
            "2026-11-24T10:20:00-03:00",
            r#"{"title":"Carta","date":"2026-11-24 10:20","coverage":"-34.90, -56.16","source":"AGN"}"#,
            None,
            Some(r#"["date","coverage"]"#),
        )
        .unwrap();
    let p1 = f.capture("doc-p1.jpg", &jpeg_bytes(8, 8, 0x11));
    f.store.add_page(&doc.id, &p1).unwrap();

    // Photo with only the date pending review: the place (from Ajustes)
    // travels, the capture date does not.
    let photo = f
        .store
        .create_item(
            &batch.id,
            "photo",
            "2026-11-24T10:21:00-03:00",
            r#"{"title":"Foto","date":"2026-11-24 10:21","coverage":"Museo"}"#,
            None,
            Some(r#"["date"]"#),
        )
        .unwrap();
    let ph = f.capture("photo.jpg", &jpeg_bytes(8, 8, 0x44));
    f.store.register_file(&photo.id, None, "original", &ph, None).unwrap();

    let built = build_package(&f.store, &batch.id, &f.cache_dir, Some(u64::MAX)).unwrap();
    let manifest = read_manifest(&built.zip_path);
    let items = manifest["items"].as_array().unwrap();
    assert_eq!(items.len(), 2);

    let doc_meta = items
        .iter()
        .find(|i| i["id"] == doc.id)
        .map(|i| &i["metadata"])
        .unwrap();
    assert_eq!(doc_meta["title"], "Carta");
    assert_eq!(doc_meta["source"], "AGN");
    assert!(doc_meta.get("date").is_none(), "unconfirmed date must be absent, got: {doc_meta}");
    assert!(
        doc_meta.get("coverage").is_none(),
        "unconfirmed place must be absent, got: {doc_meta}"
    );

    let photo_meta = items
        .iter()
        .find(|i| i["id"] == photo.id)
        .map(|i| &i["metadata"])
        .unwrap();
    assert!(photo_meta.get("date").is_none());
    assert_eq!(photo_meta["coverage"], "Museo");

    // The plan counts both items as pending review.
    let plan = build_plan(&f.store, &batch.id, u64::MAX).unwrap();
    assert_eq!(plan.to_export.len(), 2);
    assert_eq!(plan.unreviewed_count, 2);
}

#[test]
fn confirmed_fields_travel_and_marks_never_leak() {
    let f = Fixture::new();
    let batch = f.store.create_batch("Caja 12").unwrap();

    let doc = f
        .store
        .create_item(
            &batch.id,
            "document",
            "2026-11-24T10:20:00-03:00",
            r#"{"title":"Carta","date":"2026-11-24 10:20","coverage":"-34.90, -56.16"}"#,
            None,
            Some(r#"["date","coverage"]"#),
        )
        .unwrap();
    let p1 = f.capture("doc-p1.jpg", &jpeg_bytes(8, 8, 0x11));
    f.store.add_page(&doc.id, &p1).unwrap();

    // Confirm the place without editing: it travels; the date stays out.
    f.store.update_ficha(&doc.id, None, None, Some(r#"["coverage"]"#)).unwrap();

    let built = build_package(&f.store, &batch.id, &f.cache_dir, Some(u64::MAX)).unwrap();
    let manifest = read_manifest(&built.zip_path);
    let text = serde_json::to_string(&manifest).unwrap();
    assert!(!text.contains("provisional"), "marks must never reach the manifest");
    let meta = &manifest["items"].as_array().unwrap()[0]["metadata"];
    assert_eq!(meta["coverage"], "-34.90, -56.16");
    assert!(meta.get("date").is_none());

    let plan = build_plan(&f.store, &batch.id, u64::MAX).unwrap();
    assert_eq!(plan.unreviewed_count, 1);
}
