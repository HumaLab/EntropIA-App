//! Migration T4 S5: real v5 file databases built from
//! `tests/fixtures/schema_v3.sql` plus the v4 `edit_state` and v5
//! `ocr_text` tables (`schema_version` 1-5) must open cleanly with the
//! new `Store`, keep every row, gain the v6 `transcripts` table empty,
//! and stay idempotent. Rollback-free: the migration only adds.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use entropia_app_lib::store::Store;
use entropia_app_lib::store::models::{TranscriptModel, TranscriptSegment};

const FIXTURE_V3: &str = include_str!("fixtures/schema_v3.sql");

const EDIT_STATE_DDL: &str = r#"
CREATE TABLE IF NOT EXISTS edit_state (
    target_id TEXT PRIMARY KEY,
    edit_json TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
"#;

const OCR_TEXT_DDL: &str = r#"
CREATE TABLE IF NOT EXISTS ocr_text (
    target_id TEXT PRIMARY KEY,
    text TEXT NOT NULL,
    model_id TEXT NOT NULL,
    model_version TEXT NOT NULL,
    model_sha256 TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
"#;

const TABLES: &[&str] = &[
    "batches",
    "items",
    "pages",
    "files",
    "edit_state",
    "ocr_text",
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

    fn seed_v5(&self) {
        let conn = rusqlite::Connection::open(&self.db_path).unwrap();
        conn.execute_batch(FIXTURE_V3).unwrap();
        conn.execute_batch(EDIT_STATE_DDL).unwrap();
        conn.execute_batch(OCR_TEXT_DDL).unwrap();
        conn.execute(
            "CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO schema_version (version) VALUES (1), (2), (3), (4), (5)",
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
                    ('e1', 'b1', 'interview', 1, ?1, '{\"title\":\"Entrevista\"}', '[]', ?1)",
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
                    ('f-au', 'e1', NULL, 'audio', 'a.aac', 'bb', 4, ?1, 'original')",
            [t],
        )
        .unwrap();
        conn.execute("UPDATE files SET duration_ms = 60000 WHERE id = 'f-au'", [])
            .unwrap();
        conn.execute(
            "INSERT INTO consent (item_id, status, start_ms, end_ms, marked_later, formula, formula_version, allow_transcription_service, allow_cloud_storage)
             VALUES ('e1', 'granted', 0, 1000, 0, 'formula', 1, 0, 0)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO edit_state (target_id, edit_json, updated_at)
             VALUES ('pg1', '{\"quarterTurns\":1}', ?1)",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO ocr_text (target_id, text, model_id, model_version, model_sha256, updated_at)
             VALUES ('pg1', 'hola', 'ocr', 'v1', 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', ?1)",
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

    fn transcript_row_count(&self) -> i64 {
        // Fails with NoSuchTable when the v6 migration never ran, which
        // is exactly the regression this test pins.
        self.conn()
            .query_row("SELECT COUNT(*) FROM transcripts", [], |row| row.get(0))
            .unwrap()
    }
}

impl Drop for Db {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.base);
    }
}

/// Every pre-v6 table dumped as sorted `Debug`-formatted cell strings.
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
fn v5_file_database_migrates_with_every_row_intact() {
    let db = Db::new("v5v6");
    db.seed_v5();
    let before = dump_all(&db.db_path);

    let store = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);

    // Every pre-existing row survives the migration untouched; only the
    // version row grows by the v6 entry.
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
    // The v6 table exists and starts empty: the migration only adds.
    assert_eq!(db.transcript_row_count(), 0);
    // The interview and its audio are readable through the store.
    let iv = store.get_item("e1").unwrap();
    assert_eq!(iv.revision, 1);
    assert_eq!(iv.files.len(), 1);
    // OCR text survives the v6 migration.
    assert_eq!(
        store.get_ocr_text("pg1").unwrap().expect("ocr").text,
        "hola"
    );

    // The v6 table stores one transcript per interview item.
    store
        .set_transcript(
            "e1",
            vec![
                TranscriptSegment {
                    start_ms: 0,
                    end_ms: 1500,
                    text: "hola mundo".to_string(),
                    speaker: None,
                },
                TranscriptSegment {
                    start_ms: 1500,
                    end_ms: 3000,
                    text: "segundo".to_string(),
                    speaker: None,
                },
            ],
            vec![TranscriptModel {
                model_id: "moonshine-tiny-es".to_string(),
                model_version: "2026.01".to_string(),
                model_sha256: "b".repeat(64),
            }],
            false,
        )
        .unwrap();
    assert_eq!(
        store.get_transcript("e1").unwrap().expect("stored").segments.len(),
        2
    );
    assert_eq!(db.transcript_row_count(), 1);
    // Storing a transcript is UI state: the item revision does not move.
    assert_eq!(store.get_item("e1").unwrap().revision, 1);

    // migrate() stays idempotent on the migrated database.
    drop(store);
    let again = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
    assert_eq!(dump_all(&db.db_path), expected);
    assert_eq!(db.transcript_row_count(), 1);
    assert_eq!(
        again
            .get_transcript("e1")
            .unwrap()
            .expect("survives reopen")
            .segments[0]
            .text,
        "hola mundo"
    );
}
