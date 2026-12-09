//! Migration R7a S7: real v3 file databases built from
//! `tests/fixtures/schema_v3.sql` (MIGRATION_V1 plus `files.filter` and
//! `items.provisional_json`, `schema_version` 1-3) must open cleanly with
//! the new `Store`, keep every row, gain the v4 `edit_state` table for the
//! phone-local edit params, and stay idempotent. The stored params never
//! reach the exported manifest.

use std::collections::BTreeMap;
use std::io::Read;
use std::path::{Path, PathBuf};

use entropia_app_lib::export::build_package;
use entropia_app_lib::store::Store;

const FIXTURE_V3: &str = include_str!("fixtures/schema_v3.sql");

const TABLES: &[&str] = &[
    "batches",
    "items",
    "pages",
    "files",
    "consent",
    "markers",
    "exports",
    "export_items",
    "settings",
    "schema_version",
];

fn tmp_base(tag: &str) -> PathBuf {
    let base = std::env::temp_dir().join(format!(
        "entropia-migration-test-{}-{}-{}",
        std::process::id(),
        tag,
        uuid::Uuid::new_v4()
    ));
    std::fs::create_dir_all(&base).unwrap();
    base
}

struct Db {
    base: PathBuf,
    db_path: PathBuf,
    files_dir: PathBuf,
}

impl Db {
    fn new(tag: &str) -> Self {
        let base = tmp_base(tag);
        let files_dir = base.join("files");
        std::fs::create_dir_all(&files_dir).unwrap();
        Db {
            db_path: base.join("store.db"),
            files_dir,
            base,
        }
    }

    fn conn(&self) -> rusqlite::Connection {
        rusqlite::Connection::open(&self.db_path).unwrap()
    }

    fn seed_v3(&self) {
        let conn = rusqlite::Connection::open(&self.db_path).unwrap();
        conn.execute_batch(FIXTURE_V3).unwrap();
        conn.execute(
            "CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO schema_version (version) VALUES (1), (2), (3)",
            [],
        )
        .unwrap();
        let t = "2026-11-24T10:00:00-03:00";
        conn.execute(
            "INSERT INTO batches (id, name, created_at) VALUES ('b1', 'Caja 12', ?1)",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO items (id, batch_id, type, revision, captured_at, metadata_json, provisional_json, created_at)
             VALUES ('d1', 'b1', 'document', 2, ?1,
                     '{\"title\":\"Carta de 1923\"}', '[]', ?1),
                    ('p1', 'b1', 'photo', 1, ?1, '{\"title\":\"Foto sin título\"}', '[]', ?1)",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO pages (page_id, item_id, position, created_at)
             VALUES ('pg1', 'd1', 0, ?1)",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO files (id, item_id, page_id, role, rel_path, sha256, bytes, created_at, filter)
             VALUES ('f-orig', 'd1', 'pg1', 'original', 'p.jpg', 'aa', 3, ?1, 'original'),
                    ('f-ph', 'p1', NULL, 'original', 'foto.jpg', 'cc', 5, ?1, 'original')",
            [t],
        )
        .unwrap();
        for (key, value) in [
            ("language", "es"),
            ("gps.enabled", "false"),
            ("consent.formula", ""),
            ("consent.formula_version", "1"),
            ("ficha.defaults", "{}"),
        ] {
            conn.execute(
                "INSERT INTO settings (key, value) VALUES (?1, ?2)",
                [key, value],
            )
            .unwrap();
        }
    }

    fn versions(&self) -> Vec<i64> {
        let conn = self.conn();
        let mut stmt = conn
            .prepare("SELECT version FROM schema_version ORDER BY version")
            .unwrap();
        stmt.query_map([], |row| row.get(0))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap()
    }
}

impl Drop for Db {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.base);
    }
}

/// Every user table dumped as sorted `Debug`-formatted cell strings.
fn dump_all(db_path: &Path) -> BTreeMap<String, Vec<String>> {
    let conn = rusqlite::Connection::open(db_path).unwrap();
    let mut out = BTreeMap::new();
    for table in TABLES {
        let cols: Vec<String> = conn
            .prepare(&format!("PRAGMA table_info({table})"))
            .unwrap()
            .query_map([], |row| row.get(1))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        let sql = format!("SELECT {} FROM {table} ORDER BY ROWID", cols.join(", "));
        let rows: Vec<String> = conn
            .prepare(&sql)
            .unwrap()
            .query_map([], |row| {
                let mut cells = Vec::with_capacity(cols.len());
                for i in 0..cols.len() {
                    let v: rusqlite::types::Value = row.get(i)?;
                    cells.push(format!("{v:?}"));
                }
                Ok(cells.join("|"))
            })
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        out.insert(table.to_string(), rows);
    }
    out
}

#[test]
fn v3_file_database_migrates_with_every_row_intact() {
    let db = Db::new("v3v4");
    db.seed_v3();
    let before = dump_all(&db.db_path);

    let store = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);

    // Every pre-existing row survives the migration untouched; only the
    // version row grows by the v4 and v5 entries.
    let mut expected = before.clone();
    expected.insert(
        "schema_version".to_string(),
        vec![
            "Integer(1)".to_string(),
            "Integer(2)".to_string(),
            "Integer(3)".to_string(),
            "Integer(4)".to_string(),
            "Integer(5)".to_string(),
            "Integer(6)".to_string(),
        ],
    );
    assert_eq!(dump_all(&db.db_path), expected);
    // The document page and its original are readable through the store.
    let doc = store.get_item("d1").unwrap();
    assert_eq!(doc.revision, 2);
    assert_eq!(doc.pages.len(), 1);

    // The v4 table stores the phone-local edit params for the page.
    let params = r#"{"quarterTurns":1,"straighten":2.5,"useCrop":true,"crop":{"x":0.1,"y":0.1,"width":0.5,"height":0.5},"mode":"rectangle","quad":[{"x":0.03,"y":0.03},{"x":0.97,"y":0.03},{"x":0.97,"y":0.97},{"x":0.03,"y":0.97}],"filter":"bw"}"#;
    store.set_edit_state("pg1", params).unwrap();
    assert_eq!(store.get_edit_state("pg1").unwrap().as_deref(), Some(params));
    // Storing params is UI state: the item revision does not move.
    assert_eq!(store.get_item("d1").unwrap().revision, 2);

    // migrate() stays idempotent on the migrated database.
    drop(store);
    let again = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
    assert_eq!(dump_all(&db.db_path), expected);
    assert_eq!(
        again.get_edit_state("pg1").unwrap().as_deref(),
        Some(params)
    );
}

#[test]
fn edit_params_never_reach_the_exported_manifest() {
    let base = tmp_base("edit-manifest");
    let files_dir = base.join("files");
    let cache_dir = base.join("cache");
    std::fs::create_dir_all(&files_dir).unwrap();
    std::fs::create_dir_all(&cache_dir).unwrap();
    let store = Store::open_in_memory(&files_dir).unwrap();
    store.set_cache_dir(&cache_dir);
    let batch = store.create_batch("Caja 12").unwrap();
    let doc = store
        .create_item(
            &batch.id,
            "document",
            "2026-11-24T10:00:00-03:00",
            r#"{"title":"Carta de 1923"}"#,
            None,
            None,
        )
        .unwrap();
    let orig = files_dir.join("p.jpg");
    std::fs::write(&orig, [1, 2, 3, 4]).unwrap();
    let page = store
        .add_page(&doc.id, &orig.to_string_lossy())
        .unwrap();
    // A marker string that must never appear in the exported zip.
    let marker = "PARAMS-MARCADOR-NUNCA-EXPORTAR-9417";
    store
        .set_edit_state(
            &page.page_id,
            &format!(r#"{{"note":"{marker}","quarterTurns":1}}"#),
        )
        .unwrap();

    let built = build_package(&store, &batch.id, &cache_dir, Some(u64::MAX)).unwrap();
    let file = std::fs::File::open(&built.zip_path).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let mut manifest = String::new();
    zip.by_name("data/entropia-package.json")
        .unwrap()
        .read_to_string(&mut manifest)
        .unwrap();
    assert!(
        !manifest.contains(marker),
        "edit params leaked into the manifest"
    );
    let names: Vec<String> = (0..zip.len())
        .map(|i| zip.by_index(i).unwrap().name().to_string())
        .collect();
    assert!(
        !names.iter().any(|n| n.contains("edit")),
        "no edit-state entry travels in the zip: {names:?}"
    );
    let _ = std::fs::remove_dir_all(&base);
}
