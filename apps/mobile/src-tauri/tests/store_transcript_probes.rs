//! T4 S5/S7 transcript probes (verifier advisories): boundaries, joined
//! model hashes, NULL audio duration, rejected-set atomicity, replace
//! metadata, per-item sweep, migration resume/refusal, and PC line shape.

use std::path::PathBuf;

use entropia_app_lib::store::Store;
use entropia_app_lib::store::models::{TranscriptModel, TranscriptSegment};

fn tmp_base(tag: &str) -> PathBuf {
    let base = std::env::temp_dir().join(format!(
        "entropia-transcript-probe-{}-{}-{}",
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
    store: Store,
}

impl Fixture {
    fn new() -> Self {
        let base = tmp_base("mem");
        let files_dir = base.join("files");
        std::fs::create_dir_all(&files_dir).unwrap();
        let store = Store::open_in_memory(&files_dir).unwrap();
        Fixture {
            base,
            files_dir,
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

    fn batch(&self, name: &str) -> String {
        self.store.create_batch(name).unwrap().id
    }

    fn interview(&self, batch_id: &str) -> String {
        self.store
            .create_item(
                batch_id,
                "interview",
                "2026-11-23T11:05:00-03:00",
                r#"{"title":"Entrevista","language":"es"}"#,
                Some(r#"[{"name":"Ana","role":"interviewer"}]"#),
                None,
            )
            .unwrap()
            .id
    }

    fn interview_with_audio(&self, batch_id: &str, duration_ms: i64, tag: &str) -> String {
        let iv = self.interview(batch_id);
        let audio = self.capture(&format!("iv-{tag}.aac"), &[1, 2, 3, 4]);
        self.store
            .register_file(&iv, None, "audio", &audio, Some(duration_ms))
            .unwrap();
        iv
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.base);
    }
}

fn plain_segments() -> Vec<TranscriptSegment> {
    vec![
        TranscriptSegment {
            start_ms: 0,
            end_ms: 1000,
            text: "hola".to_string(),
            speaker: None,
        },
        TranscriptSegment {
            start_ms: 1000,
            end_ms: 2000,
            text: "mundo".to_string(),
            speaker: None,
        },
    ]
}

fn single_model() -> Vec<TranscriptModel> {
    vec![TranscriptModel {
        model_id: "moonshine-tiny-es".to_string(),
        model_version: "2026.01".to_string(),
        model_sha256: "a".repeat(64),
    }]
}

fn joined_model() -> Vec<TranscriptModel> {
    vec![TranscriptModel {
        model_id: "moonshine-tiny-es".to_string(),
        model_version: "2026.01".to_string(),
        model_sha256: format!("{}+{}", "a".repeat(64), "b".repeat(64)),
    }]
}

fn six_part_model() -> Vec<TranscriptModel> {
    vec![TranscriptModel {
        model_id: "moonshine-tiny-es".to_string(),
        model_version: "2026.01".to_string(),
        model_sha256: ["b", "c", "d", "e", "f", "0"]
            .iter()
            .map(|c| c.repeat(64))
            .collect::<Vec<_>>()
            .join("+"),
    }]
}

// --- Fix 1: joined model hashes (catalog file order) ------------------------

#[test]
fn joined_sha_ok_single_and_six_part() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&f.batch("x"), 60_000, "joined-ok");
    let _ = batch;
    assert!(f
        .store
        .set_transcript(&iv, plain_segments(), joined_model(), false)
        .is_ok());
    assert!(f
        .store
        .set_transcript(&iv, plain_segments(), six_part_model(), false)
        .is_ok());
}

#[test]
fn malformed_sha_rejected_63_65_uppercase_trailing_plus() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "bad-sha");
    for bad in [
        "a".repeat(63),
        "a".repeat(65),
        "A".repeat(64),
        format!("{}+", "a".repeat(64)),
        format!("{}++{}", "a".repeat(64), "b".repeat(64)),
        format!("{}+{}", "a".repeat(64), "B".repeat(64)),
        String::new(),
    ] {
        let models = vec![TranscriptModel {
            model_id: "m".to_string(),
            model_version: "v".to_string(),
            model_sha256: bad.clone(),
        }];
        assert!(
            f.store
                .set_transcript(&iv, plain_segments(), models, false)
                .is_err(),
            "sha rejected: {bad:?}"
        );
    }
}

// --- Fix 2: NULL audio duration is a clear error ----------------------------

#[test]
fn null_audio_duration_is_a_clear_error_not_a_sqlite_type_error() {
    let base = tmp_base("null-dur");
    let files_dir = base.join("files");
    let db_path = base.join("store.db");
    std::fs::create_dir_all(&files_dir).unwrap();
    let (batch_id, item_id) = {
        let store = Store::open(&db_path, &files_dir).unwrap();
        let batch = store.create_batch("caja").unwrap();
        let iv = store
            .create_item(
                &batch.id,
                "interview",
                "2026-11-23T11:05:00-03:00",
                r#"{"title":"Entrevista","language":"es"}"#,
                Some(r#"[{"name":"Ana","role":"interviewer"}]"#),
                None,
            )
            .unwrap();
        let src = files_dir.join("iv.aac");
        std::fs::write(&src, [1, 2, 3, 4]).unwrap();
        store
            .register_file(&iv.id, None, "audio", &src.to_string_lossy(), Some(60_000))
            .unwrap();
        (batch.id, iv.id)
    };
    assert!(!batch_id.is_empty());
    {
        let conn = rusqlite::Connection::open(&db_path).unwrap();
        conn.execute(
            "UPDATE files SET duration_ms = NULL WHERE item_id = ?1 AND role = 'audio'",
            rusqlite::params![item_id],
        )
        .unwrap();
    }
    let store = Store::open(&db_path, &files_dir).unwrap();
    let err = store
        .set_transcript(&item_id, plain_segments(), single_model(), false)
        .unwrap_err();
    assert!(
        err == "interview has no audio" || err == "audio duration unknown",
        "clear error, got: {err}"
    );
    assert!(
        !err.contains("Invalid column type") && !err.contains("Null at index"),
        "no raw SQLite type error, got: {err}"
    );
    let _ = std::fs::remove_dir_all(&base);
}

// --- Boundaries -------------------------------------------------------------

#[test]
fn duration_tolerance_plus_1500_ok_plus_1501_err() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 5_000, "tol");
    let ok = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 6_500,
        text: "x".to_string(),
        speaker: None,
    }];
    assert!(f
        .store
        .set_transcript(&iv, ok, single_model(), false)
        .is_ok());
    let bad = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 6_501,
        text: "x".to_string(),
        speaker: None,
    }];
    assert!(f
        .store
        .set_transcript(&iv, bad, single_model(), false)
        .is_err());
}

#[test]
fn touching_ok_overlapping_err() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "touch");
    let touching = vec![
        TranscriptSegment {
            start_ms: 0,
            end_ms: 1000,
            text: "a".to_string(),
            speaker: None,
        },
        TranscriptSegment {
            start_ms: 1000,
            end_ms: 2000,
            text: "b".to_string(),
            speaker: None,
        },
    ];
    assert!(f
        .store
        .set_transcript(&iv, touching, single_model(), false)
        .is_ok());
    let overlapping = vec![
        TranscriptSegment {
            start_ms: 0,
            end_ms: 1500,
            text: "a".to_string(),
            speaker: None,
        },
        TranscriptSegment {
            start_ms: 1000,
            end_ms: 2000,
            text: "b".to_string(),
            speaker: None,
        },
    ];
    assert!(f
        .store
        .set_transcript(&iv, overlapping, single_model(), false)
        .is_err());
}

#[test]
fn text_5000_enye_ok_5001_err() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "txtlen");
    let ok = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 100,
        text: "ñ".repeat(5000),
        speaker: None,
    }];
    assert!(f
        .store
        .set_transcript(&iv, ok, single_model(), false)
        .is_ok());
    let bad = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 100,
        text: "ñ".repeat(5001),
        speaker: None,
    }];
    assert!(f
        .store
        .set_transcript(&iv, bad, single_model(), false)
        .is_err());
}

// --- Atomicity: rejected set leaves the table unchanged ---------------------

#[test]
fn rejected_set_leaves_table_unchanged() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "atomic");
    f.store
        .set_transcript(&iv, plain_segments(), single_model(), false)
        .unwrap();
    let before = f.store.get_transcript(&iv).unwrap().expect("stored");
    let bad = vec![
        TranscriptSegment {
            start_ms: 0,
            end_ms: 1500,
            text: "a".to_string(),
            speaker: None,
        },
        TranscriptSegment {
            start_ms: 1000,
            end_ms: 2000,
            text: "b".to_string(),
            speaker: None,
        },
    ];
    assert!(f
        .store
        .set_transcript(&iv, bad, single_model(), false)
        .is_err());
    let after = f.store.get_transcript(&iv).unwrap().expect("still stored");
    assert_eq!(after.segments.len(), before.segments.len());
    assert_eq!(after.segments[0].text, before.segments[0].text);
    assert_eq!(after.models[0].model_sha256, before.models[0].model_sha256);
    assert_eq!(after.created_at, before.created_at);
}

// --- Replace keeps created_at and never bumps the item revision ------------

#[test]
fn replace_keeps_created_at_and_revision() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "replace");
    let rev = f.store.get_item(&iv).unwrap().revision;
    let first = f
        .store
        .set_transcript(&iv, plain_segments(), single_model(), false)
        .unwrap();
    let replacement = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 500,
        text: "nuevo".to_string(),
        speaker: None,
    }];
    let second = f
        .store
        .set_transcript(&iv, replacement, single_model(), false)
        .unwrap();
    assert_eq!(second.created_at, first.created_at);
    assert_eq!(second.segments[0].text, "nuevo");
    assert_eq!(f.store.get_item(&iv).unwrap().revision, rev);
}

// --- Sweep: delete paths remove only their own transcripts ------------------

#[test]
fn delete_item_removes_only_its_own_transcript() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv1 = f.interview_with_audio(&batch, 60_000, "sweep1");
    let iv2 = f.interview_with_audio(&batch, 60_000, "sweep2");
    f.store
        .set_transcript(&iv1, plain_segments(), single_model(), false)
        .unwrap();
    f.store
        .set_transcript(&iv2, plain_segments(), single_model(), false)
        .unwrap();
    f.store.delete_item(&iv1).unwrap();
    assert!(f.store.get_transcript(&iv1).unwrap().is_none());
    assert!(f.store.get_transcript(&iv2).unwrap().is_some());
}

#[test]
fn delete_batch_purges_only_its_own_transcripts() {
    let f = Fixture::new();
    let batch_a = f.batch("lote A");
    let batch_b = f.batch("lote B");
    let iv_a = f.interview_with_audio(&batch_a, 60_000, "batch-a");
    let iv_b = f.interview_with_audio(&batch_b, 60_000, "batch-b");
    f.store
        .set_transcript(&iv_a, plain_segments(), single_model(), false)
        .unwrap();
    f.store
        .set_transcript(&iv_b, plain_segments(), single_model(), false)
        .unwrap();
    // Empty batch A through tombstones, then purge it; B survives.
    f.store.delete_item(&iv_a).unwrap();
    assert!(f.store.get_transcript(&iv_a).unwrap().is_none());
    f.store.delete_batch(&batch_a).unwrap();
    assert!(f.store.get_transcript(&iv_a).unwrap().is_none());
    assert!(f.store.get_transcript(&iv_b).unwrap().is_some());
}

// --- Migration: resume after missing version row 6 keeps the transcript -----

#[test]
fn resume_after_missing_version_row_6_keeps_transcript() {
    let base = tmp_base("resume6");
    let files_dir = base.join("files");
    let db_path = base.join("store.db");
    std::fs::create_dir_all(&files_dir).unwrap();
    {
        let mut conn = rusqlite::Connection::open(&db_path).unwrap();
        entropia_app_lib::store::db::migrate(&mut conn).unwrap();
        let t = "2026-11-24T10:00:00-03:00";
        conn.execute(
            "INSERT INTO batches (id, name, created_at) VALUES ('b1', 'Caja', ?1)",
            rusqlite::params![t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO items (id, batch_id, type, revision, captured_at, metadata_json, participants_json, provisional_json, deleted, created_at)
             VALUES ('e1', 'b1', 'interview', 1, ?1, '{\"title\":\"E\"}', '[]', '[]', 0, ?1)",
            rusqlite::params![t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO files (id, item_id, page_id, role, rel_path, sha256, bytes, duration_ms, created_at, filter)
             VALUES ('f1', 'e1', NULL, 'audio', 'a.aac', 'bb', 4, 60000, ?1, 'original')",
            rusqlite::params![t],
        )
        .unwrap();
        conn.execute(
            "INSERT INTO transcripts (item_id, segments_json, models_json, diarized, created_at, updated_at)
             VALUES ('e1', '[{\"startMs\":0,\"endMs\":100,\"text\":\"hola\"}]',
                     '[{\"modelId\":\"m\",\"modelVersion\":\"v\",\"modelSha256\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"}]',
                     0, ?1, ?1)",
            rusqlite::params![t],
        )
        .unwrap();
        // Half-applied v6: table + rows exist, version row 6 missing.
        conn.execute("DELETE FROM schema_version WHERE version = 6", [])
            .unwrap();
    }
    let store = Store::open(&db_path, &files_dir).unwrap();
    let kept = store.get_transcript("e1").unwrap().expect("kept");
    assert_eq!(kept.segments[0].text, "hola");
    let conn = rusqlite::Connection::open(&db_path).unwrap();
    let versions: Vec<i64> = conn
        .prepare("SELECT version FROM schema_version ORDER BY version")
        .unwrap()
        .query_map([], |row| row.get(0))
        .unwrap()
        .collect::<Result<_, _>>()
        .unwrap();
    assert_eq!(versions, vec![1, 2, 3, 4, 5, 6]);
    let _ = std::fs::remove_dir_all(&base);
}

#[test]
fn version_7_refused_with_bytes_unchanged() {
    let base = tmp_base("v7");
    let files_dir = base.join("files");
    let db_path = base.join("store.db");
    std::fs::create_dir_all(&files_dir).unwrap();
    {
        let store = Store::open(&db_path, &files_dir).unwrap();
        let _ = store.create_batch("caja").unwrap();
    }
    {
        let conn = rusqlite::Connection::open(&db_path).unwrap();
        conn.execute(
            "INSERT OR IGNORE INTO schema_version (version) VALUES (7)",
            [],
        )
        .unwrap();
    }
    let before = std::fs::read(&db_path).unwrap();
    let err = match Store::open(&db_path, &files_dir) {
        Ok(_) => panic!("version 7 must be refused"),
        Err(e) => e,
    };
    assert!(
        err.contains("newer"),
        "version 7 refused as newer, got: {err}"
    );
    let after = std::fs::read(&db_path).unwrap();
    assert_eq!(before, after, "refused open leaves bytes unchanged");
    let _ = std::fs::remove_dir_all(&base);
}

// --- R1-001: speaker labels with control chars are rejected ---------------

#[test]
fn speaker_control_chars_rejected() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "ctl");
    // Cc anywhere in the label (C0, DEL, C1) must not reach storage:
    // old rows with these labels are what R1-001 found in transcripción.txt.
    // Border Cc that trim() already eats (e.g. NEL, which is White_Space)
    // needs no rejection; interior ones do.
    for label in [
        "1\u{0}",
        "2\u{7}",
        "3\u{1f}",
        "4\u{7f}",
        "5\u{9f}",
        "6a\u{85}b",
    ] {
        let segs = vec![TranscriptSegment {
            start_ms: 0,
            end_ms: 100,
            text: "hola".to_string(),
            speaker: Some(label.to_string()),
        }];
        assert!(
            f.store
                .set_transcript(&iv, segs, single_model(), true)
                .is_err(),
            "control label rejected: {label:?}"
        );
    }
    assert!(f.store.get_transcript(&iv).unwrap().is_none());
}

// --- R3-001: the count and string bounds pinned at both sides -------------

#[test]
fn transcript_count_bounds_reject_and_accept_at_max() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "bounds");
    // 10 001 segments rejected, 10 000 accepted.
    let many: Vec<TranscriptSegment> = (0..10_001i64)
        .map(|i| TranscriptSegment {
            start_ms: i,
            end_ms: i + 1,
            text: "x".to_string(),
            speaker: None,
        })
        .collect();
    assert!(f
        .store
        .set_transcript(&iv, many, single_model(), false)
        .is_err());
    let max: Vec<TranscriptSegment> = (0..10_000i64)
        .map(|i| TranscriptSegment {
            start_ms: i,
            end_ms: i + 1,
            text: "x".to_string(),
            speaker: None,
        })
        .collect();
    assert!(f
        .store
        .set_transcript(&iv, max, single_model(), false)
        .is_ok());
    // 11 models rejected, 10 accepted; the rejected set changes nothing.
    let eleven: Vec<TranscriptModel> = (0..11)
        .map(|_| TranscriptModel {
            model_id: "m".to_string(),
            model_version: "v".to_string(),
            model_sha256: "a".repeat(64),
        })
        .collect();
    assert!(f
        .store
        .set_transcript(&iv, plain_segments(), eleven, false)
        .is_err());
    let ten: Vec<TranscriptModel> = (0..10)
        .map(|_| TranscriptModel {
            model_id: "m".to_string(),
            model_version: "v".to_string(),
            model_sha256: "a".repeat(64),
        })
        .collect();
    assert!(f
        .store
        .set_transcript(&iv, plain_segments(), ten, false)
        .is_ok());
    let kept = f.store.get_transcript(&iv).unwrap().expect("stored");
    assert_eq!(kept.models.len(), 10);
}

#[test]
fn transcript_string_bounds_reject_and_accept_at_max() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "strbounds");
    // 201-char speaker label rejected, 200 accepted.
    let bad_speaker = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 100,
        text: "hola".to_string(),
        speaker: Some("s".repeat(201)),
    }];
    assert!(f
        .store
        .set_transcript(&iv, bad_speaker, single_model(), true)
        .is_err());
    let max_speaker = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 100,
        text: "hola".to_string(),
        speaker: Some("s".repeat(200)),
    }];
    assert!(f
        .store
        .set_transcript(&iv, max_speaker, single_model(), true)
        .is_ok());
    // 201-char model id/version rejected, 200 accepted.
    for models in [
        vec![TranscriptModel {
            model_id: "m".repeat(201),
            model_version: "v".to_string(),
            model_sha256: "a".repeat(64),
        }],
        vec![TranscriptModel {
            model_id: "m".to_string(),
            model_version: "v".repeat(201),
            model_sha256: "a".repeat(64),
        }],
    ] {
        assert!(f
            .store
            .set_transcript(&iv, plain_segments(), models, false)
            .is_err());
    }
    let max_models = vec![TranscriptModel {
        model_id: "m".repeat(200),
        model_version: "v".repeat(200),
        model_sha256: "a".repeat(64),
    }];
    assert!(f
        .store
        .set_transcript(&iv, plain_segments(), max_models, false)
        .is_ok());
}

// --- R3-002: the 5000-char bound counts after trimming border blanks ------

#[test]
fn bordered_5000_char_text_accepted_after_trim() {
    let f = Fixture::new();
    let batch = f.batch("caja");
    let iv = f.interview_with_audio(&batch, 60_000, "bordered");
    let bordered = vec![TranscriptSegment {
        start_ms: 0,
        end_ms: 100,
        text: format!("  {}  ", "ñ".repeat(5000)),
        speaker: None,
    }];
    let saved = f
        .store
        .set_transcript(&iv, bordered, single_model(), false)
        .expect("5000 chars with border blanks fit the bound");
    assert_eq!(saved.segments[0].text.chars().count(), 5000);
}

// --- PC: every line keeps its [hh:mm:ss] prefix ------------------------------

#[test]
fn pc_transcripcion_txt_collapses_newlines_and_tabs() {
    use entropia_app_lib::export::pc::build_pc_package;
    let f = Fixture::new();
    let cache = f.base.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    f.store.set_cache_dir(&cache);
    let batch = f.batch("Lote txt");
    let iv = f.interview_with_audio(&batch, 60_000, "pc-nl");
    f.store
        .set_consent(
            &iv,
            entropia_app_lib::store::ConsentUpdate {
                status: Some("granted".to_string()),
                end_ms: Some(10_000),
                formula: Some("Soy Ana, del proyecto. ¿Aceptás?".to_string()),
                ..Default::default()
            },
        )
        .unwrap();
    let segments = vec![
        TranscriptSegment {
            start_ms: 0,
            end_ms: 1000,
            text: "hola\nmundo\thola\r\nfin".to_string(),
            speaker: None,
        },
        TranscriptSegment {
            start_ms: 1000,
            end_ms: 2000,
            text: "segunda".to_string(),
            speaker: None,
        },
    ];
    f.store
        .set_transcript(&iv, segments, single_model(), false)
        .unwrap();
    let built = build_pc_package(&f.store, &batch, &cache, Some(u64::MAX), "es").unwrap();
    let file = std::fs::File::open(cache.join(&built.zip_rel)).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let name = (0..zip.len())
        .map(|i| zip.by_index(i).unwrap().name().to_string())
        .find(|n| n.ends_with("/transcripción.txt"))
        .expect("transcript txt travels");
    let mut text = String::new();
    use std::io::Read;
    zip.by_name(&name).unwrap().read_to_string(&mut text).unwrap();
    let body = text.splitn(2, "---\n").nth(1).expect("body after header");
    for line in body.lines() {
        assert!(
            line.starts_with('[') && line.contains("] "),
            "every body line keeps its [hh:mm:ss] prefix, got: {line:?}"
        );
    }
    assert!(
        text.contains("hola mundo hola fin"),
        "embedded breaks collapse to single spaces, got: {text}"
    );
    assert!(!body.contains('\t'), "no raw tabs survive, got: {text}");
}

#[test]
fn pc_transcripcion_txt_drops_control_characters() {
    // R1-001: rows stored before the speaker-label rejection may still
    // hold Cc in speaker labels or segment text; the export must sanitize
    // whatever validation can no longer reach, so transcripción.txt stays
    // clean text. Inserted straight via SQL, the way a pre-R1-001 row
    // already sits in the table.
    use entropia_app_lib::export::pc::build_pc_package;
    let base = tmp_base("pc-ctl");
    let files_dir = base.join("files");
    let db_path = base.join("store.db");
    std::fs::create_dir_all(&files_dir).unwrap();
    let cache = base.join("cache");
    std::fs::create_dir_all(&cache).unwrap();
    let store = Store::open(&db_path, &files_dir).unwrap();
    store.set_cache_dir(&cache);
    let batch = store.create_batch("Lote ctl").unwrap();
    let iv = store
        .create_item(
            &batch.id,
            "interview",
            "2026-11-23T11:05:00-03:00",
            r#"{"title":"Entrevista","language":"es"}"#,
            Some(r#"[{"name":"Ana","role":"interviewer"}]"#),
            None,
        )
        .unwrap();
    let src = files_dir.join("a.aac");
    std::fs::write(&src, [1, 2, 3, 4]).unwrap();
    store
        .register_file(&iv.id, None, "audio", &src.to_string_lossy(), Some(60_000))
        .unwrap();
    store
        .set_consent(
            &iv.id,
            entropia_app_lib::store::ConsentUpdate {
                status: Some("granted".to_string()),
                end_ms: Some(10_000),
                formula: Some("Soy Ana, del proyecto. ¿Aceptás?".to_string()),
                ..Default::default()
            },
        )
        .unwrap();
    {
        let conn = rusqlite::Connection::open(&db_path).unwrap();
        // Control chars embedded as JSON escapes; serde restores them.
        let segs_json = "[{\"startMs\":0,\"endMs\":1000,\"text\":\"a\\u0007b\\u0085c\\nd\",\"speaker\":\"1\\u0007\"},{\"startMs\":1000,\"endMs\":2000,\"text\":\"segunda\",\"speaker\":\"\\u0007\"}]";
        let models_json = format!(
            "[{{\"modelId\":\"m\",\"modelVersion\":\"v\",\"modelSha256\":\"{}\"}}]",
            "a".repeat(64)
        );
        conn.execute(
            "INSERT INTO transcripts (item_id, segments_json, models_json, diarized, created_at, updated_at)
             VALUES (?1, ?2, ?3, 1, '2026-11-24T10:00:00-03:00', '2026-11-24T10:01:00-03:00')",
            rusqlite::params![iv.id, segs_json, models_json],
        )
        .unwrap();
    }
    let built = build_pc_package(&store, &batch.id, &cache, Some(u64::MAX), "es").unwrap();
    let file = std::fs::File::open(cache.join(&built.zip_rel)).unwrap();
    let mut zip = zip::ZipArchive::new(file).unwrap();
    let name = (0..zip.len())
        .map(|i| zip.by_index(i).unwrap().name().to_string())
        .find(|n| n.ends_with("/transcripción.txt"))
        .expect("transcript txt travels");
    let mut text = String::new();
    use std::io::Read;
    zip.by_name(&name).unwrap().read_to_string(&mut text).unwrap();
    assert!(
        text.contains("[00:00:00] Hablante 1: abc d"),
        "speaker sanitized, text collapsed: {text:?}"
    );
    assert!(
        text.contains("[00:00:01] segunda"),
        "control-only label leaves no empty speaker slot: {text:?}"
    );
    assert!(
        text.chars().all(|c| c == '\n' || !c.is_control()),
        "no control chars survive except line breaks, got: {text:?}"
    );
    let _ = std::fs::remove_dir_all(&base);
}
