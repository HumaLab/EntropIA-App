-- Schema v3: MIGRATION_V1 plus the v2 `files.filter` column (the
-- edited-output filter, `original` by default) plus the v3
-- `items.provisional_json` column (capture-sourced ficha fields pending
-- user review, `[]` by default). A v3 database has `schema_version` rows
-- 1, 2 and 3 and no `edit_state` table: opening it with the current
-- Store must migrate to v4 on real data.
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
    created_at TEXT NOT NULL,
    provisional_json TEXT NOT NULL DEFAULT '[]'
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
    created_at TEXT NOT NULL,
    filter TEXT NOT NULL DEFAULT 'original'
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
