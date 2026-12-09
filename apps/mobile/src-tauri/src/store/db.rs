//! SQLite open + migrations. Version table `schema_version` tracks the
//! applied migration; `migrate` runs at startup and is idempotent.

use rusqlite::Connection;

use super::models::SCHEMA_VERSION;

const MIGRATION_V1: &str = r#"
CREATE TABLE IF NOT EXISTS batches (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at TEXT NOT NULL,
    renamed_at TEXT
);
CREATE TABLE IF NOT EXISTS items (
    id TEXT PRIMARY KEY,
    batch_id TEXT NOT NULL REFERENCES batches(id),
    type TEXT NOT NULL CHECK (type IN ('document','photo','interview')),
    revision INTEGER NOT NULL DEFAULT 1,
    captured_at TEXT NOT NULL,
    metadata_json TEXT NOT NULL DEFAULT '{}',
    participants_json TEXT NOT NULL DEFAULT '[]',
    deleted INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_items_batch ON items(batch_id);
CREATE TABLE IF NOT EXISTS pages (
    page_id TEXT PRIMARY KEY,
    item_id TEXT NOT NULL REFERENCES items(id),
    position INTEGER NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_pages_item ON pages(item_id);
CREATE TABLE IF NOT EXISTS files (
    id TEXT PRIMARY KEY,
    item_id TEXT NOT NULL REFERENCES items(id),
    page_id TEXT REFERENCES pages(page_id),
    role TEXT NOT NULL CHECK (role IN ('original','edited','audio')),
    rel_path TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    bytes INTEGER NOT NULL,
    duration_ms INTEGER,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_files_item ON files(item_id);
CREATE INDEX IF NOT EXISTS idx_files_page ON files(page_id);
CREATE TABLE IF NOT EXISTS consent (
    item_id TEXT PRIMARY KEY REFERENCES items(id),
    status TEXT NOT NULL CHECK (status IN ('pending','granted','denied')),
    start_ms INTEGER NOT NULL DEFAULT 0,
    end_ms INTEGER,
    marked_later INTEGER NOT NULL DEFAULT 0,
    marked_by TEXT,
    marked_at TEXT,
    formula TEXT NOT NULL DEFAULT '',
    formula_version INTEGER NOT NULL DEFAULT 1,
    allow_transcription_service INTEGER NOT NULL DEFAULT 0,
    allow_cloud_storage INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS markers (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    item_id TEXT NOT NULL REFERENCES items(id),
    ms INTEGER NOT NULL,
    text TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_markers_item ON markers(item_id);
CREATE TABLE IF NOT EXISTS exports (
    id TEXT PRIMARY KEY,
    created_at TEXT NOT NULL,
    zip_rel_path TEXT NOT NULL,
    fingerprint TEXT NOT NULL DEFAULT '',
    expected_receipt TEXT NOT NULL,
    confirmed_at TEXT
);
CREATE TABLE IF NOT EXISTS export_items (
    export_id TEXT NOT NULL REFERENCES exports(id),
    item_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    PRIMARY KEY (export_id, item_id)
);
CREATE TABLE IF NOT EXISTS settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"#;

const MIGRATION_V2: &str = r#"
ALTER TABLE files ADD COLUMN filter TEXT NOT NULL DEFAULT 'original';
"#;

const MIGRATION_V3: &str = r#"
ALTER TABLE items ADD COLUMN provisional_json TEXT NOT NULL DEFAULT '[]';
"#;

const MIGRATION_V4: &str = r#"
CREATE TABLE IF NOT EXISTS edit_state (
    target_id TEXT PRIMARY KEY,
    edit_json TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
"#;

// T41 S6: `ocr_text`, the phone-local recognized text per page (documents)
// or per item (photos), with the model that produced it. Additive only:
// no existing table is touched. T45 S6 reads it in the export manifest
// (`recognized_text`) and the PC export (.txt siblings).
const MIGRATION_V5: &str = r#"
CREATE TABLE IF NOT EXISTS ocr_text (
    target_id TEXT PRIMARY KEY,
    text TEXT NOT NULL,
    model_id TEXT NOT NULL,
    model_version TEXT NOT NULL,
    model_sha256 TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
"#;

// T4 S5: `transcripts`, one phone-local interview transcript per
// interview item. Additive only: no existing table is touched. The
// segments and models travel as canonical JSON blobs; the export
// manifest (`transcript`) and the PC export (`transcripción.txt`) read
// this table. `CREATE TABLE IF NOT EXISTS` resumes a half-applied
// migration on its own, like v4/v5.
const MIGRATION_V6: &str = r#"
CREATE TABLE IF NOT EXISTS transcripts (
    item_id TEXT PRIMARY KEY,
    segments_json TEXT NOT NULL,
    models_json TEXT NOT NULL,
    diarized INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
"#;

const SEED_SETTINGS: &[(&str, &str)] = &[
    ("language", "es"),
    ("gps.enabled", "false"),
    ("consent.formula", ""),
    ("consent.formula_version", "1"),
    ("ficha.defaults", "{}"),
];

/// True when `table` already has `column` (PRAGMA read; both names are
/// crate literals, never user input).
fn has_column(conn: &Connection, table: &str, column: &str) -> Result<bool, String> {
    let mut stmt = conn
        .prepare(&format!("PRAGMA table_info({table})"))
        .map_err(|e| e.to_string())?;
    let cols: Vec<String> = stmt
        .query_map([], |row| row.get::<_, String>(1))
        .map_err(|e| e.to_string())?
        .collect::<Result<_, _>>()
        .map_err(|e| e.to_string())?;
    Ok(cols.iter().any(|c| c == column))
}

/// Current schema version stored in the version table (0 = fresh DB).
pub fn stored_version(conn: &Connection) -> Result<i64, String> {
    conn.execute(
        "CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)",
        [],
    )
    .map_err(|e| e.to_string())?;
    let version: Option<i64> = conn
        .query_row("SELECT MAX(version) FROM schema_version", [], |row| {
            row.get(0)
        })
        .map_err(|e| e.to_string())?;
    Ok(version.unwrap_or(0))
}

/// Applies pending migrations. Idempotent; safe to run at every startup.
pub fn migrate(conn: &mut Connection) -> Result<(), String> {
    let version = stored_version(conn)?;
    if version < 1 {
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute_batch(MIGRATION_V1)
            .map_err(|e| e.to_string())?;
        for (key, value) in SEED_SETTINGS {
            tx.execute(
                "INSERT OR IGNORE INTO settings (key, value) VALUES (?1, ?2)",
                rusqlite::params![key, value],
            )
            .map_err(|e| e.to_string())?;
        }
        tx.execute("INSERT OR IGNORE INTO schema_version (version) VALUES (1)", [])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
    }
    // v2 (T8 S6a): `files.filter`, the edited-output filter. Old rows
    // keep the pre-filter pipeline through the `original` default. The
    // column check resumes a half-applied migration (ALTER through,
    // version row missing after a crash) instead of failing on it.
    if version < 2 {
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        if !has_column(&tx, "files", "filter")? {
            tx.execute_batch(MIGRATION_V2)
                .map_err(|e| e.to_string())?;
        }
        tx.execute("INSERT OR IGNORE INTO schema_version (version) VALUES (2)", [])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
    }
    // v3 (R6 S6c): `items.provisional_json`, the capture-sourced ficha
    // fields (date/place) pending user review. Old rows default to `[]`
    // (nothing pending). Same half-applied resume pattern as v2.
    if version < 3 {
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        if !has_column(&tx, "items", "provisional_json")? {
            tx.execute_batch(MIGRATION_V3)
                .map_err(|e| e.to_string())?;
        }
        tx.execute("INSERT OR IGNORE INTO schema_version (version) VALUES (3)", [])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
    }
    // v4 (R7a S7): `edit_state`, the phone-local edit params per page
    // (documents) or per item (photos) so reopening the editor restores
    // rotation, straighten, crop/quad and filter. `CREATE TABLE IF NOT
    // EXISTS` resumes a half-applied migration on its own; the table is
    // never read by the export manifest.
    if version < 4 {
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute_batch(MIGRATION_V4)
            .map_err(|e| e.to_string())?;
        tx.execute("INSERT OR IGNORE INTO schema_version (version) VALUES (4)", [])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
    }
    // v5 (T41 S6): `ocr_text`, the phone-local OCR text per page or photo
    // item plus the recognizing model (id, version, sha256). Same
    // `CREATE TABLE IF NOT EXISTS` resume pattern as v4; existing data is
    // untouched. T45 S6 reads the table in both export paths.
    if version < 5 {
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute_batch(MIGRATION_V5)
            .map_err(|e| e.to_string())?;
        tx.execute("INSERT OR IGNORE INTO schema_version (version) VALUES (5)", [])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
    }
    // v6 (T4 S5): `transcripts`, one phone-local transcript per interview
    // item. Same additive resume pattern as v4/v5; existing rows are
    // untouched. The package-v1 (`transcript`) and PC (`transcripción.txt`)
    // exports read this table.
    if version < 6 {
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        tx.execute_batch(MIGRATION_V6)
            .map_err(|e| e.to_string())?;
        tx.execute("INSERT OR IGNORE INTO schema_version (version) VALUES (6)", [])
            .map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// Fails when the DB schema is newer than this build understands.
pub fn check_not_newer(conn: &Connection) -> Result<(), String> {
    let version = stored_version(conn)?;
    if version > SCHEMA_VERSION {
        return Err(format!(
            "database schema version {version} is newer than supported {}",
            SCHEMA_VERSION
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v1_conn() -> rusqlite::Connection {
        let conn = rusqlite::Connection::open_in_memory().unwrap();
        stored_version(&conn).unwrap();
        conn.execute_batch(MIGRATION_V1).unwrap();
        conn.execute("INSERT INTO schema_version (version) VALUES (1)", [])
            .unwrap();
        conn
    }

    #[test]
    fn fresh_migrate_reaches_schema_v6_with_filter_provisional_edit_state_ocr_and_transcripts() {
        let mut conn = rusqlite::Connection::open_in_memory().unwrap();
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), SCHEMA_VERSION);
        assert_eq!(SCHEMA_VERSION, 6);
        let cols: Vec<String> = conn
            .prepare("PRAGMA table_info(files)")
            .unwrap()
            .query_map([], |row| row.get::<_, String>(1))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert!(cols.contains(&"filter".to_string()), "files cols: {cols:?}");
        let item_cols: Vec<String> = conn
            .prepare("PRAGMA table_info(items)")
            .unwrap()
            .query_map([], |row| row.get::<_, String>(1))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert!(
            item_cols.contains(&"provisional_json".to_string()),
            "items cols: {item_cols:?}"
        );
        let tables: Vec<String> = conn
            .prepare("SELECT name FROM sqlite_master WHERE type = 'table'")
            .unwrap()
            .query_map([], |row| row.get::<_, String>(0))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert!(tables.contains(&"edit_state".to_string()), "tables: {tables:?}");
        // The v5 table exists on a fresh database too.
        assert!(tables.contains(&"ocr_text".to_string()), "tables: {tables:?}");
        // The v6 table exists on a fresh database too.
        assert!(tables.contains(&"transcripts".to_string()), "tables: {tables:?}");
    }

    #[test]
    fn v1_database_gains_filter_default_original() {
        // A v1 database (no filter column) migrates to v2 and the old rows
        // read back as `original`.
        let mut conn = v1_conn();
        conn.execute(
            "INSERT INTO batches (id, name, created_at) VALUES ('b1', 'caja', '2026-11-24T10:00:00-03:00')",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO items (id, batch_id, type, revision, captured_at, created_at)
             VALUES ('i1', 'b1', 'document', 1, '2026-11-24T10:00:00-03:00', '2026-11-24T10:00:00-03:00')",
            [],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO files (id, item_id, role, rel_path, sha256, bytes, created_at)
             VALUES ('f1', 'i1', 'original', 'p.jpg', 'aa', 3, '2026-11-24T10:00:00-03:00')",
            [],
        )
        .unwrap();
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
        let filter: String = conn
            .query_row("SELECT filter FROM files WHERE id = 'f1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(filter, "original");
        // v1 rows gain no provisional marks: nothing pending review.
        let provisional: String = conn
            .query_row("SELECT provisional_json FROM items WHERE id = 'i1'", [], |row| {
                row.get(0)
            })
            .unwrap();
        assert_eq!(provisional, "[]");
        // The v4 table exists even when migrating from v1.
        let tables: Vec<String> = conn
            .prepare("SELECT name FROM sqlite_master WHERE type = 'table'")
            .unwrap()
            .query_map([], |row| row.get::<_, String>(0))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert!(tables.contains(&"edit_state".to_string()), "tables: {tables:?}");
        // The v5 table exists even when migrating from v1.
        assert!(tables.contains(&"ocr_text".to_string()), "tables: {tables:?}");
        // The v6 table exists even when migrating from v1.
        assert!(tables.contains(&"transcripts".to_string()), "tables: {tables:?}");
        // migrate() stays idempotent on the migrated database.
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
    }

    #[test]
    fn fresh_migrate_creates_ocr_text_table() {
        // T41 S6: fresh databases land on v5 with the additive ocr_text table.
        let mut conn = rusqlite::Connection::open_in_memory().unwrap();
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
        assert_eq!(SCHEMA_VERSION, 6);
        let cols: Vec<String> = conn
            .prepare("PRAGMA table_info(ocr_text)")
            .unwrap()
            .query_map([], |row| row.get::<_, String>(1))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert_eq!(
            cols,
            vec![
                "target_id".to_string(),
                "text".to_string(),
                "model_id".to_string(),
                "model_version".to_string(),
                "model_sha256".to_string(),
                "updated_at".to_string(),
            ],
            "ocr_text cols: {cols:?}"
        );
    }

    #[test]
    fn v4_database_gains_ocr_text_keeping_all_data() {
        // A v4 database (with edit_state rows) migrates to v5: every row
        // survives and the new table starts empty.
        let mut conn = rusqlite::Connection::open_in_memory().unwrap();
        // A fresh database has no schema rows yet (stored_version creates the table).
        assert_eq!(stored_version(&conn).unwrap(), 0);
        conn.execute_batch(MIGRATION_V1).unwrap();
        conn.execute_batch(MIGRATION_V4).unwrap();
        conn.execute("INSERT INTO batches (id, name, created_at) VALUES ('b1', 'caja', '2026-11-24T10:00:00-03:00')", []).unwrap();
        conn.execute(
            "INSERT INTO items (id, batch_id, type, revision, captured_at, created_at)
             VALUES ('i1', 'b1', 'document', 7, '2026-11-24T10:00:00-03:00', '2026-11-24T10:00:00-03:00')",
            [],
        ).unwrap();
        conn.execute(
            "INSERT INTO pages (page_id, item_id, position, created_at)
             VALUES ('p1', 'i1', 0, '2026-11-24T10:00:00-03:00')",
            [],
        ).unwrap();
        conn.execute(
            "INSERT INTO edit_state (target_id, edit_json, updated_at)
             VALUES ('p1', '{\"quarterTurns\":1}', '2026-11-24T10:00:00-03:00')",
            [],
        ).unwrap();
        conn.execute("INSERT INTO schema_version (version) VALUES (4)", []).unwrap();
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
        let title: String = conn
            .query_row("SELECT name FROM batches WHERE id = 'b1'", [], |row| row.get(0))
            .unwrap();
        assert_eq!(title, "caja");
        let revision: i64 = conn
            .query_row("SELECT revision FROM items WHERE id = 'i1'", [], |row| row.get(0))
            .unwrap();
        assert_eq!(revision, 7);
        let edit: String = conn
            .query_row("SELECT edit_json FROM edit_state WHERE target_id = 'p1'", [], |row| row.get(0))
            .unwrap();
        assert_eq!(edit, "{\"quarterTurns\":1}");
        let ocr_count: i64 = conn
            .query_row("SELECT COUNT(*) FROM ocr_text", [], |row| row.get(0))
            .unwrap();
        assert_eq!(ocr_count, 0);
        let transcript_count: i64 = conn
            .query_row("SELECT COUNT(*) FROM transcripts", [], |row| row.get(0))
            .unwrap();
        assert_eq!(transcript_count, 0);
        // migrate() stays idempotent on the migrated database.
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
    }

    #[test]
    fn v5_database_gains_transcripts_keeping_all_data() {
        // A v5 database (with ocr rows) migrates to v6: every row survives
        // and the new table starts empty.
        let mut conn = rusqlite::Connection::open_in_memory().unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 0);
        conn.execute_batch(MIGRATION_V1).unwrap();
        conn.execute_batch(MIGRATION_V5).unwrap();
        conn.execute("INSERT INTO batches (id, name, created_at) VALUES ('b1', 'caja', '2026-11-24T10:00:00-03:00')", []).unwrap();
        conn.execute(
            "INSERT INTO items (id, batch_id, type, revision, captured_at, created_at)
             VALUES ('i1', 'b1', 'interview', 3, '2026-11-24T10:00:00-03:00', '2026-11-24T10:00:00-03:00')",
            [],
        ).unwrap();
        conn.execute(
            "INSERT INTO ocr_text (target_id, text, model_id, model_version, model_sha256, updated_at)
             VALUES ('i1', 'hola', 'ocr', 'v1', 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', '2026-11-24T10:00:00-03:00')",
            [],
        ).unwrap();
        conn.execute("INSERT INTO schema_version (version) VALUES (1), (2), (3), (4), (5)", []).unwrap();
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
        let revision: i64 = conn
            .query_row("SELECT revision FROM items WHERE id = 'i1'", [], |row| row.get(0))
            .unwrap();
        assert_eq!(revision, 3);
        let ocr: String = conn
            .query_row("SELECT text FROM ocr_text WHERE target_id = 'i1'", [], |row| row.get(0))
            .unwrap();
        assert_eq!(ocr, "hola");
        let count: i64 = conn
            .query_row("SELECT COUNT(*) FROM transcripts", [], |row| row.get(0))
            .unwrap();
        assert_eq!(count, 0);
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
    }

    #[test]
    fn fresh_migrate_creates_transcripts_table() {
        // T4 S5: fresh databases land on v6 with the additive transcripts table.
        let mut conn = rusqlite::Connection::open_in_memory().unwrap();
        migrate(&mut conn).unwrap();
        assert_eq!(stored_version(&conn).unwrap(), 6);
        let cols: Vec<String> = conn
            .prepare("PRAGMA table_info(transcripts)")
            .unwrap()
            .query_map([], |row| row.get::<_, String>(1))
            .unwrap()
            .collect::<Result<_, _>>()
            .unwrap();
        assert_eq!(
            cols,
            vec![
                "item_id".to_string(),
                "segments_json".to_string(),
                "models_json".to_string(),
                "diarized".to_string(),
                "created_at".to_string(),
                "updated_at".to_string(),
            ],
            "transcripts cols: {cols:?}"
        );
    }
}
