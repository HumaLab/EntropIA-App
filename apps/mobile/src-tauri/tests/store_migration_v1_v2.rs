//! Migration regression (verification fix): real v1 file databases built
//! from `tests/fixtures/schema_v1.sql` — byte-identical to `MIGRATION_V1`
//! at commit 4ac6351, i.e. before the v2 `files.filter` column — must open
//! cleanly with the new `Store`, keep every row, resume a half-applied v2,
//! and refuse a newer schema.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use entropia_app_lib::store::Store;

const FIXTURE_V1: &str = include_str!("fixtures/schema_v1.sql");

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

    /// A populated v1 database: batch, 2 items (document + interview),
    /// page, original + edited + audio files, consent, marker, export,
    /// export items and all five seed settings.
    fn seed_v1(&self) {
        let conn = rusqlite::Connection::open(&self.db_path).unwrap();
        conn.execute_batch(FIXTURE_V1).unwrap();
        conn.execute(
            "CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)",
            [],
        )
        .unwrap();
        conn.execute("INSERT INTO schema_version (version) VALUES (1)", [])
            .unwrap();
        let t = "2026-11-24T10:00:00-03:00";
        conn.execute(
            "INSERT INTO batches (id, name, created_at) VALUES ('b1', 'Caja 12', ?1)",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO items (id, batch_id, type, revision, captured_at, created_at)
             VALUES ('d1', 'b1', 'document', 1, ?1, ?1),
                    ('i1', 'b1', 'interview', 3, ?1, ?1)",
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
            "INSERT INTO files (id, item_id, page_id, role, rel_path, sha256, bytes, duration_ms, created_at)
             VALUES ('f-orig', 'd1', 'pg1', 'original', 'p.jpg', 'aa', 3, NULL, ?1),
                    ('f-ed', 'd1', 'pg1', 'edited', 'p-edited.jpg', 'bb', 4, NULL, ?1),
                    ('f-aud', 'i1', NULL, 'audio', 'rec.aac', 'cc', 1024, 60000, ?1)",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO consent (item_id, status, start_ms, formula, formula_version)
             VALUES ('i1', 'pending', 0, '', 1)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO markers (item_id, ms, text) VALUES ('i1', 1000, 'nota')",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO exports (id, created_at, zip_rel_path, fingerprint, expected_receipt)
             VALUES ('e1', ?1, 'export/a.zip', '00112233', 'abcd1234')",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO export_items (export_id, item_id, revision)
             VALUES ('e1', 'd1', 1), ('e1', 'i1', 3)",
            [],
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

fn filters_of(db: &Db) -> Vec<String> {
    let conn = db.conn();
    let mut stmt = conn
        .prepare("SELECT filter FROM files ORDER BY id")
        .unwrap();
    stmt.query_map([], |row| row.get(0))
        .unwrap()
        .collect::<Result<_, _>>()
        .unwrap()
}

#[test]
fn v1_file_database_migrates_with_every_row_intact() {
    let db = Db::new("full");
    db.seed_v1();
    let before = dump_all(&db.db_path);

    let store = Store::open(&db.db_path, &db.files_dir).unwrap();
    // Store opens at the current schema (v6): the v1 database gains the
    // v2 `filter` and v3 `provisional_json` columns plus the v4
    // `edit_state` and v5 `ocr_text` tables, with every seeded row intact.
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
    // Old rows read back as `original` through the column default.
    assert_eq!(filters_of(&db), vec!["original", "original", "original"]);
    // Old rows carry no provisional marks: nothing pending review.
    assert!(store.get_item("d1").unwrap().provisional_fields.is_empty());

    let mut expected = before.clone();
    for row in expected.get_mut("files").unwrap() {
        row.push_str("|Text(\"original\")");
    }
    for row in expected.get_mut("items").unwrap() {
        row.push_str("|Text(\"[]\")");
    }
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

    // Reopening is idempotent: same rows, same versions.
    drop(store);
    let again = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
    assert_eq!(dump_all(&db.db_path), expected);

    // New edits persist their filter with the usual single revision bump.
    let rev_before = again.get_item("d1").unwrap().revision;
    let src = db.files_dir.join("p-edited-2.jpg");
    std::fs::write(&src, [7u8, 8, 9]).unwrap();
    let row = store_add_edited(&again, "pg1", &src, Some("bw"));
    assert_eq!(row.filter, "bw");
    assert_eq!(again.get_item("d1").unwrap().revision, rev_before + 1);
    let edited: Vec<_> = again
        .get_item("d1")
        .unwrap()
        .pages
        .into_iter()
        .find(|p| p.page_id == "pg1")
        .unwrap()
        .files
        .into_iter()
        .filter(|f| f.role == "edited")
        .collect();
    assert_eq!(edited.len(), 1);
    assert_eq!(edited[0].filter, "bw");
}

fn store_add_edited(
    store: &Store,
    page_id: &str,
    src: &Path,
    filter: Option<&str>,
) -> entropia_app_lib::store::models::FileRow {
    store
        .add_edited(
            page_id,
            &src.to_string_lossy(),
            filter.map(|f| f.to_string()),
        )
        .unwrap()
}

#[test]
fn half_applied_v2_migration_resumes_instead_of_failing() {
    // Simulates a crash between the v2 ALTER and the version insert: the
    // `filter` column exists but schema_version still says 1. Opening must
    // resume the migration, not fail with "duplicate column name".
    let db = Db::new("crash");
    db.seed_v1();
    db.conn()
        .execute_batch("ALTER TABLE files ADD COLUMN filter TEXT NOT NULL DEFAULT 'original';")
        .unwrap();
    assert_eq!(db.versions(), vec![1]);

    let store = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
    assert_eq!(filters_of(&db), vec!["original", "original", "original"]);
    // Every seeded row survived the resumed migration.
    assert_eq!(store.get_item("d1").unwrap().revision, 1);
    assert_eq!(store.get_item("i1").unwrap().revision, 3);
}

#[test]
fn newer_schema_version_is_refused() {
    let db = Db::new("newer");
    db.seed_v1();
    db.conn()
        .execute("INSERT INTO schema_version (version) VALUES (99)", [])
        .unwrap();
    let err = match Store::open(&db.db_path, &db.files_dir) {
        Ok(_) => panic!("a newer schema version must be refused"),
        Err(err) => err,
    };
    assert!(
        err.contains("newer than supported"),
        "unexpected error: {err}"
    );
}
