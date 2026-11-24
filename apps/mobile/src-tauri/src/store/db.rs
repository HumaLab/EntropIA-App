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

const SEED_SETTINGS: &[(&str, &str)] = &[
    ("language", "es"),
    ("gps.enabled", "false"),
    ("consent.formula", ""),
    ("consent.formula_version", "1"),
    ("ficha.defaults", "{}"),
];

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
