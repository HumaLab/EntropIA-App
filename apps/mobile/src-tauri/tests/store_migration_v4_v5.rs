//! Migration T41 S6: real v4 file databases built from
//! `tests/fixtures/schema_v3.sql` plus the v4 `edit_state` table
//! (`schema_version` 1-4) must open cleanly with the new `Store`, keep
//! every row, gain the v5 `ocr_text` table empty, and stay idempotent.
//! T45 S6 exports that text as `recognized_text` (package) and .txt (PC).

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use entropia_app_lib::store::Store;

const FIXTURE_V3: &str = include_str!("fixtures/schema_v3.sql");

// v4 adds exactly this table (see MIGRATION_V4 in `store/db.rs`): the
// seed stays on the checked-in v3 file plus this DDL so the test pins
// the real v4 shape without a second fixture copy drifting from it.
const EDIT_STATE_DDL: &str = r#"
CREATE TABLE IF NOT EXISTS edit_state (
    target_id TEXT PRIMARY KEY,
    edit_json TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
"#;

const TABLES: &[&str] = &[
    "batches",
    "items",
    "pages",
    "files",
    "edit_state",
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

    fn seed_v4(&self) {
        let conn = rusqlite::Connection::open(&self.db_path).unwrap();
        conn.execute_batch(FIXTURE_V3).unwrap();
        conn.execute_batch(EDIT_STATE_DDL).unwrap();
        conn.execute(
            "CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO schema_version (version) VALUES (1), (2), (3), (4)",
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
                    ('f-edit', 'd1', 'pg1', 'edited', 'e.jpg', 'bb', 4, ?1, 'bw'),
                    ('f-ph', 'p1', NULL, 'original', 'foto.jpg', 'cc', 5, ?1, 'original')",
            [t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO edit_state (target_id, edit_json, updated_at)
             VALUES ('pg1', '{\"quarterTurns\":1}', ?1),
                    ('p1', '{\"quarterTurns\":0}', ?1)",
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

    fn ocr_row_count(&self) -> i64 {
        // Fails with NoSuchTable when the v5 migration never ran, which
        // is exactly the regression this test pins.
        self.conn()
            .query_row("SELECT COUNT(*) FROM ocr_text", [], |row| row.get(0))
            .unwrap()
    }
}

impl Drop for Db {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.base);
    }
}

/// Every pre-v5 table dumped as sorted `Debug`-formatted cell strings.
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
fn v4_file_database_migrates_with_every_row_intact() {
    let db = Db::new("v4v5");
    db.seed_v4();
    let before = dump_all(&db.db_path);

    let store = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);

    // Every pre-existing row survives the migration untouched; only the
    // version row grows by the v5 entry.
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
    // The v5 table exists and starts empty: the migration only adds.
    assert_eq!(db.ocr_row_count(), 0);
    // The document page and its files are readable through the store.
    let doc = store.get_item("d1").unwrap();
    assert_eq!(doc.revision, 2);
    assert_eq!(doc.pages.len(), 1);
    assert_eq!(doc.files.len(), 2);

    // The v5 table stores the phone-local recognized text for the page.
    store
        .set_ocr_text("pg1", "hola mundo", "ocr", "v1", &"a".repeat(64), None)
        .unwrap();
    assert_eq!(
        store
            .get_ocr_text("pg1")
            .unwrap()
            .expect("stored")
            .text,
        "hola mundo"
    );
    assert_eq!(db.ocr_row_count(), 1);
    // Storing text is UI state: the item revision does not move.
    assert_eq!(store.get_item("d1").unwrap().revision, 2);

    // migrate() stays idempotent on the migrated database.
    drop(store);
    let again = Store::open(&db.db_path, &db.files_dir).unwrap();
    assert_eq!(db.versions(), vec![1, 2, 3, 4, 5, 6]);
    assert_eq!(dump_all(&db.db_path), expected);
    assert_eq!(db.ocr_row_count(), 1);
    assert_eq!(
        again
            .get_ocr_text("pg1")
            .unwrap()
            .expect("survives reopen")
            .text,
        "hola mundo"
    );
}
