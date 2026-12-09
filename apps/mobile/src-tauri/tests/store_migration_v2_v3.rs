//! Migration R6 S6c: real v2 file databases built from
//! `tests/fixtures/schema_v2.sql` (MIGRATION_V1 plus the v2 `files.filter`
//! column, `schema_version` 1 and 2) must open cleanly with the new `Store`,
//! keep every row, gain the v3 `items.provisional_json` column defaulting
//! to `[]`, resume a half-applied v3, and stay idempotent.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use entropia_app_lib::store::Store;

const FIXTURE_V2: &str = include_str!("fixtures/schema_v2.sql");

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

    /// A populated v2 database: batch, document with an edited page
    /// (filter `bw`, proving v3 keeps v2 values), photo, interview with
    /// audio + consent + marker, and export rows.
    fn seed_v2(&self) {
        let conn = rusqlite::Connection::open(&self.db_path).unwrap();
        conn.execute_batch(FIXTURE_V2).unwrap();
        conn.execute(
            "CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO schema_version (version) VALUES (1), (2)",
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
            "INSERT INTO items (id, batch_id, type, revision, captured_at, metadata_json, created_at)
             VALUES ('d1', 'b1', 'document', 2, ?1,
                     '{\"title\":\"Carta de 1923\",\"date\":\"1923?\",\"coverage\":\"AGN\"}', ?1),
                    ('p1', 'b1', 'photo', 1, ?1, '{\"title\":\"Foto sin título\"}', ?1),
                    ('i1', 'b1', 'interview', 3, ?1, '{\"title\":\"Entrevista sin título\"}', ?1)",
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
                    ('f-ed', 'd1', 'pg1', 'edited', 'p-edited.jpg', 'bb', 4, ?1, 'bw'),
                    ('f-ph', 'p1', NULL, 'original', 'foto.jpg', 'cc', 5, ?1, 'original'),
                    ('f-aud', 'i1', NULL, 'audio', 'rec.aac', 'dd', 1024, ?1, 'original')",
            [t],
        )
        .unwrap();
        conn.execute(
            "UPDATE files SET duration_ms = 60000 WHERE id = 'f-aud'",
            [],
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
             VALUES ('e1', 'd1', 2), ('e1', 'i1', 3)",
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

#[test]
fn v2_file_database_migrates_with_every_row_intact() {
    let db = Db::new("full");
    db.seed_v2();
    let before = dump_all(&db.db_path);

    let store = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);

    // Every v2 row survived: metadata, filters (incl. the v2 `bw` edit),
    // revisions, consent, markers, exports and settings.
    let d1 = store.get_item("d1").unwrap();
    assert_eq!(d1.metadata["title"], "Carta de 1923");
    assert_eq!(d1.metadata["coverage"], "AGN");
    assert_eq!(d1.revision, 2);
    assert!(d1.provisional_fields.is_empty());
    let edited_filter = d1
        .pages
        .iter()
        .find(|p| p.page_id == "pg1")
        .unwrap()
        .files
        .iter()
        .find(|x| x.role == "edited")
        .unwrap()
        .filter
        .clone();
    assert_eq!(edited_filter, "bw");
    assert_eq!(store.get_item("i1").unwrap().markers.len(), 1);

    let mut expected = before.clone();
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

    // New captures on the migrated phone start numbering at 00001 with
    // no provisional marks; the v3 clear path works on old rows too.
    let fresh = again
        .create_item(
            "b1",
            "document",
            "2026-11-24T11:00:00-03:00",
            "{}",
            None,
            Some(r#"["date"]"#),
        )
        .unwrap();
    assert_eq!(again.get_item(&fresh.id).unwrap().metadata["title"], "Documento 00001");
    assert_eq!(
        again.get_item(&fresh.id).unwrap().provisional_fields,
        vec!["date".to_string()]
    );
    let cleared = again
        .update_ficha(&fresh.id, None, None, Some(r#"["date"]"#))
        .unwrap();
    assert!(cleared.provisional_fields.is_empty());
}

#[test]
fn newer_schema_version_is_refused_without_touching_the_file() {
    // A database migrated by a newer build (version row 7) must not
    // open here, and the failed open must leave every byte untouched.
    let db = Db::new("newer");
    db.seed_v2();
    db.conn()
        .execute("INSERT INTO schema_version (version) VALUES (7)", [])
        .unwrap();
    assert_eq!(db.versions(), vec![1, 2, 7]);
    let before = std::fs::read(&db.db_path).unwrap();
    let err = match Store::open(&db.db_path, &db.files_dir) {
        Ok(_) => panic!("a newer schema version must be refused"),
        Err(err) => err,
    };
    assert!(
        err.contains("newer than supported"),
        "unexpected error: {err}"
    );
    assert_eq!(std::fs::read(&db.db_path).unwrap(), before);
}

#[test]
fn half_applied_v3_migration_resumes_instead_of_failing() {
    // Simulates a crash between the v3 ALTER and the version insert: the
    // `provisional_json` column exists but schema_version still says 2.
    // Opening must resume the migration, not fail with a duplicate column.
    let db = Db::new("crash");
    db.seed_v2();
    db.conn()
        .execute_batch(
            "ALTER TABLE items ADD COLUMN provisional_json TEXT NOT NULL DEFAULT '[]';",
        )
        .unwrap();
    assert_eq!(db.versions(), vec![1, 2]);

    let store = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
    // Every seeded row survived the resumed migration.
    assert_eq!(store.get_item("d1").unwrap().revision, 2);
    assert_eq!(store.get_item("i1").unwrap().revision, 3);
    assert!(store.get_item("d1").unwrap().provisional_fields.is_empty());

    // Reopening stays idempotent.
    drop(store);
    let _ = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
}
